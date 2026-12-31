package com.pulsebt.android

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Needs the throwaway server and the echo bot from test/ (see .github/workflows/test.yml) */
@RunWith(AndroidJUnit4::class)
class ChatTest {
    private val tools = InstrumentationRegistry.getInstrumentation()
    private val app = tools.targetContext.applicationContext as PulseApplication
    private val store get() = app.store
    private val screen = UiDevice.getInstance(tools)
    private val bot = "echobot"

    private fun <T> main(work: () -> T): T {
        var out: Result<T>? = null
        tools.runOnMainSync { out = runCatching(work) }
        return out!!.getOrThrow()
    }

    private fun wait(what: String, seconds: Int = 90, ready: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1000
        while (!main(ready)) {
            if (SystemClock.elapsedRealtime() > end) {
                shot("failed")
                fail("Не дождались: $what")
            }
            Thread.sleep(200)
        }
    }

    private fun back(kind: String) = store.messages[bot].orEmpty().lastOrNull { !it.mine && it.kind == kind }
    private fun shot(name: String) { screen.executeShellCommand("screencap -p /sdcard/Download/$name.png") }
    private fun film(name: String) = File(app.cacheDir, "$name.mp4").also { target ->
        tools.context.assets.open("$name.mp4").use { input -> target.outputStream().use { input.copyTo(it) } }
    }
    private fun tap(label: String) {
        val button = screen.wait(Until.findObject(By.desc(label)), 10_000)
        if (button == null) shot("failed")
        assertNotNull("Нет кнопки: $label", button)
        button.click()
    }

    /** A short tap on a slow emulator may last long enough to count as holding, so it is repeated */
    private fun turned(from: String, to: String): android.graphics.Point {
        val seen = StringBuilder()
        repeat(4) {
            val button = screen.wait(Until.findObject(By.desc(from)), 5_000)
            button?.click()
            Thread.sleep(700)
            seen.append(" нажал=${button != null} кружок=${Pref.on(Pref.CIRCLE)}")
            screen.wait(Until.findObject(By.desc(to)), 5_000)?.let { return it.visibleCenter }
        }
        shot("failed")
        throw AssertionError("Кнопка записи не сменилась: $to.$seen")
    }

    /** Waits by the recorder's own clock: a slow emulator opens the camera late */
    private fun recorded(clock: String) {
        val seen = screen.wait(Until.hasObject(By.text(java.util.regex.Pattern.compile(clock))), 40_000)
        if (seen != true) shot("failed")
        assertTrue("Запись не дошла до $clock", seen == true)
    }

    /** Two accounts on one phone, both on the line, and nothing of one is ever seen in the other */
    private fun accounts(phone: (String) -> org.json.JSONObject) {
        val bot = "helper" // the first bot has another name by now
        val a = main { Accounts.current }
        fun mine(who: Account, chat: String, text: String) = who.store.messages[chat].orEmpty().count { it.mine && it.text == text }
        fun theirs(who: Account, chat: String, text: String) = who.store.messages[chat].orEmpty().count { !it.mine && it.text == text }
        fun signUp(mail: String, name: String): Account {
            main { Accounts.add() }
            assertTrue(main { !Accounts.current.signedIn && Accounts.current.store.rooms.isEmpty() })
            main { Accounts.homeFor(mail)!!.let { it.auth.register(mail, "secret1", "", name, "Вторая", it.store::signedIn) } }
            wait("вход $name") { Accounts.current.store.username == name && Accounts.current.store.relay.isConnected }
            return main { Accounts.current }
        }
        main {
            a.store.sendText(bot, "первый", 0, null)
            a.store.setBlocked("nobody", true)
            a.store.setMuted(bot, true)
            a.store.setNick(bot, "Робот")
            Pref.strangers = "ask"
            Walls.set(app, bot, Wall("dots"))
        }
        wait("ответ первому") { theirs(a, bot, "первый") == 1 }
        val b = signUp("android2@x.test", "androidtwo")

        // A clean account, and the first one is still on the line
        main {
            assertTrue(a.store.relay.isConnected && a.signedIn)
            assertEquals(listOf(ChatStore.SAVED), b.store.rooms.map { it.user })
            assertTrue(!b.store.isBlocked("nobody") && !b.store.isMuted(bot) && b.store.name(bot) != "Робот")
            assertEquals("chats", Pref.strangers)
            assertEquals("ask", Pref.text(Pref.STRANGERS, a.slot))
            assertTrue(Walls.own(app, bot) == null)
            assertTrue(a.auth.token != b.auth.token && a.store.crypto.publicKeyBase64 != b.store.crypto.publicKeyBase64)
        }
        shot("accounts-second")

        // Answers come to the one who asked
        main { b.store.sendText(bot, "второй", 0, null) }
        wait("ответ второму") { theirs(b, bot, "второй") == 1 }
        main { assertEquals(0, theirs(a, bot, "второй") + mine(a, bot, "второй") + theirs(b, bot, "первый")) }

        // Both write at once while the screen jumps between them
        repeat(12) { n -> main { Accounts.select(if (n % 2 == 0) a else b); a.store.sendText(bot, "а$n", 0, null); b.store.sendText(bot, "б$n", 0, null) } }
        wait("все ответы обоим") { (0 until 12).all { theirs(a, bot, "а$it") == 1 && theirs(b, bot, "б$it") == 1 } }
        main {
            assertTrue(a.store.messages.values.flatten().none { it.text.startsWith("б") && it.text.length <= 3 })
            assertTrue(b.store.messages.values.flatten().none { it.text.startsWith("а") && it.text.length <= 3 })
        }

        // A message for the hidden account arrives at once, only there, and an answer from the notification leaves from it
        main { Accounts.select(b); a.store.sendText("echobot3", "жду", 0, null) }
        wait("бот ответил первому") { theirs(a, "echobot3", "жду") == 1 }
        val before = main { a.store.messages["echobot3"].orEmpty().size }
        phone("write/androiduser")
        wait("сообщение скрытому аккаунту") { a.store.messages["echobot3"].orEmpty().size > before }
        assertTrue(main { b.store.room("echobot3") == null })
        val answer = Intent(app, NoteReceiver::class.java).putExtra("chat", "echobot3").putExtra("slot", a.slot)
        androidx.core.app.RemoteInput.addResultsToIntent(arrayOf(androidx.core.app.RemoteInput.Builder("text").build()), answer, android.os.Bundle().apply { putCharSequence("text", "из шторки") })
        main { NoteReceiver().onReceive(app, answer) }
        wait("ответ из шторки") { theirs(a, "echobot3", "из шторки") == 1 }
        assertTrue(main { b.store.room("echobot3") == null })

        // A chat of one account does not open in the other
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("chat", bot).putExtra("slot", a.slot))
        wait("уведомление открыло первый аккаунт") { Accounts.current === a }
        Thread.sleep(1_500)
        main { Accounts.select(b) }
        Thread.sleep(1_500)
        assertTrue("Чат первого остался на экране", screen.findObject(By.desc("Стикеры")) == null)

        // They write to each other and share a file: removing it in one leaves it in the other
        val data = ByteArray(300_000) { (it * 7).toByte() }
        val file = File(app.cacheDir, "own.bin").apply { writeBytes(data) }
        main { b.store.sendDocument("androiduser", Uri.fromFile(file), 0, null) }
        wait("файл первому") { a.store.messages["androidtwo"].orEmpty().any { it.kind == "file" } }
        assertTrue(main { a.store.room("androidtwo")!!.asks }) // the first one asked strangers to wait
        main { a.store.letIn("androidtwo") }
        val sent = main { a.store.messages["androidtwo"]!!.first { it.kind == "file" } }
        wait("файл открылся") { a.store.isHere(a.store.messages["androidtwo"]!!.first { it.id == sent.id }) && b.store.messages["androiduser"]!!.any { it.id == sent.id && it.status >= Status.DELIVERED } }
        main { b.store.delete("androiduser", b.store.messages["androiduser"]!!.first { it.id == sent.id }, false) }
        Thread.sleep(1_000)
        assertArrayEquals(data, a.store.mediaFile(sent.id).readBytes())

        // A call to the hidden account rings and belongs to it, the screen stays
        phone("call/androiduser")
        wait("звонок скрытому", 30) { Calls.stage == Calls.Stage.INCOMING }
        main { assertTrue(Calls.store === a.store && Accounts.current === b) }
        shot("accounts-call")
        main { Accounts.select(a); assertTrue("Аккаунт сменился во время звонка", Accounts.current === b); Calls.answer() }
        wait("разговор скрытого", 40) { Calls.stage == Calls.Stage.LIVE }
        phone("hang")
        wait("конец звонка", 20) { !Calls.busy }

        // The same account cannot be added twice, and there is a limit
        main { Accounts.add() }
        main { assertTrue(Accounts.homeFor("ANDROID@x.test") == null); assertTrue(Accounts.current === a && Accounts.list.size == 2) }
        val c = signUp("android3@x.test", "androidthree")
        main { Accounts.add(); assertTrue(Accounts.list.size == Accounts.LIMIT && Accounts.current === c) }

        // Signing out of one touches nobody else, and it finds its things again
        main { Accounts.select(b); b.store.setNick(bot, "Железка"); b.store.signOut(); b.auth.signOut(); Accounts.leave(b) }
        main { assertTrue(b !in Accounts.list && a.signedIn && c.signedIn && a.store.name(bot) == "Робот") }
        main { a.store.sendText(bot, "после", 0, null) }
        wait("первый работает") { theirs(a, bot, "после") == 1 }
        main { Accounts.add(); Accounts.homeFor("android2@x.test")!!.let { it.auth.login("android2@x.test", "secret1", it.store::signedIn) } }
        wait("возвращение второго") { Accounts.current.store.username == "androidtwo" && Accounts.current.store.relay.isConnected }
        main {
            val again = Accounts.current
            assertEquals(b.slot, again.slot)
            assertTrue(!again.auth.waitsForLink.value && again.store.name(bot) == "Железка" && mine(again, bot, "второй") == 1)
        }

        // What a restart reads: the list, and a token of its own for each
        main {
            val saved = app.getSharedPreferences("pulse_accounts", android.content.Context.MODE_PRIVATE).getString("slots", "")!!.split(',')
            assertEquals(Accounts.list.map { it.slot }, saved)
            assertEquals(3, saved.map { String(SecureStore(app, it).get("jwt")!!) }.toSet().size)
        }
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        screen.wait(Until.findObject(By.text("Профиль")), 10_000)?.click()
        assertTrue("Нет списка аккаунтов", screen.wait(Until.hasObject(By.text("@androidthree")), 10_000) == true)
        shot("accounts-list")
        main {
            Accounts.list.filter { it !== a }.forEach { it.store.signOut(); it.auth.signOut(); Accounts.leave(it) }
            assertTrue(Accounts.current === a && Accounts.list.size == 1)
            a.store.setBlocked("nobody", false); a.store.setMuted(bot, false); a.store.setNick(bot, ""); Pref.strangers = "chats"
        }
    }

    @Test
    fun everythingComesBack() {
        listOf("CAMERA", "RECORD_AUDIO", "POST_NOTIFICATIONS").forEach {
            screen.executeShellCommand("pm grant ${app.packageName} android.permission.$it")
        }
        main { store.auth.register("android@x.test", "secret1", "", "androiduser", "Марк", store::signedIn) }
        wait("подключение") { store.relay.isConnected }
        main { store.open(bot) }

        // A file of several pieces, the last one incomplete
        val data = ByteArray(2_600_000) { (it * 31 shr 3).toByte() }
        val file = File(app.cacheDir, "plan.bin").apply { writeBytes(data) }
        main { store.sendDocument(bot, Uri.fromFile(file), 0, null) }
        wait("файл назад") { back("file")?.let(store::isHere) == true }
        assertArrayEquals(data, store.mediaFile(main { back("file")!!.id }).readBytes())
        assertTrue(main { store.messages[bot]!!.first().status >= Status.SENT })

        main { store.sendSticker(bot, 0, 0, null); store.sendSticker(bot, 1, 0, null) }
        wait("стикер назад") { store.messages[bot]!!.any { !it.mine && it.sticker == 1 } } // the bot may answer two in any order

        // A sticker of my own goes there and comes back as the same picture
        val photo = android.graphics.Bitmap.createBitmap(900, 600, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(photo).apply { drawColor(0xFFFFC857.toInt()); drawCircle(450f, 300f, 170f, android.graphics.Paint().apply { color = 0xFF2E86AB.toInt() }) }
        val own = StickerArt.png(photo, StickerArt.Shape.DROP, 1.2f, 0f, 0f)
        main { store.addSticker(own); store.addSticker(StickerArt.png(photo, StickerArt.Shape.CIRCLE, 1f, 0f, 0f)) }
        wait("свои стикеры") { store.ownStickers.size == 2 }
        main { store.sendSticker(bot, store.ownStickers.last(), 0, null) }
        wait("свой стикер назад") { back("sticker")?.sticker == -1 }
        assertArrayEquals(own, store.mediaFile(main { back("sticker")!!.id }).readBytes())
        main { store.keepSticker(back("sticker")!!) }
        wait("чужой стикер у себя") { store.ownStickers.size == 3 }
        main { store.removeSticker(store.ownStickers.first()) }

        main { store.sendVideo(bot, Uri.fromFile(film("wide")), 0, null) }
        wait("видео назад") { back("video")?.let(store::isHere) == true }
        val video = main { back("video")!! }
        assertNotNull(video.preview)
        assertEquals(3.0, video.duration, 0.5)

        // Bigger than the automatic limit: waits for a tap
        val big = File(app.cacheDir, "big.bin").apply { outputStream().use { out -> repeat(21) { n -> out.write(ByteArray(1 shl 20) { n.toByte() }) } } }
        main { store.sendDocument(bot, Uri.fromFile(big), 0, null) }
        wait("большой файл назад") { back("file")!!.info!!.size == big.length() }
        assertTrue(main { !back("file")!!.ready })
        main { store.download(bot, back("file")!!.id) }
        wait("большой файл скачан") { store.isHere(back("file")!!) }
        assertArrayEquals(big.readBytes(), store.mediaFile(main { back("file")!!.id }).readBytes())

        // Every vector animation opens, and a chat keeps its own background
        app.assets.list("motion")!!.forEach { assertNotNull("Анимация $it", main { Motion.load(app, it.removeSuffix(".json"), androidx.compose.ui.graphics.Color.Red, androidx.compose.ui.graphics.Color.White) }) }
        main {
            Walls.set(app, bot, Wall("faces"))
            assertEquals("faces", Walls.of(app, bot).kind)
            assertEquals("tone", Walls.of(app, "other").kind)
        }

        // The caption travels with the photo
        val snap = java.io.ByteArrayOutputStream().also { photo.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        main { store.sendPhoto(bot, snap, 0, null, "На даче") }
        wait("подпись назад") { back("photo")?.caption == "На даче" }
        assertTrue(OnlineMessage("e", true, "", "text", "👍🏽🔥", 0, Status.SENT).largeEmoji)
        assertTrue(!OnlineMessage("e", true, "", "text", "Да 🔥", 0, Status.SENT).largeEmoji)

        // Polls, votes, pins and links
        main { store.sendPoll(bot, "Куда идём?", listOf("В кино", "В парк")) }
        wait("опрос назад") { back("poll")?.options?.size == 2 }
        main {
            val poll = back("poll")!!
            store.vote(bot, poll, 1)
            assertEquals(mapOf("me" to 1), store.messages[bot]!!.first { it.id == poll.id }.votes)
            store.pin(bot, poll)
            assertEquals(poll.id, store.room(bot)!!.pinnedId)
        }
        assertEquals(1, Links.urls("Смотри https://example.com и @echobot").size)

        val trip = main { store.createGroup("Тест", listOf(bot)) }
        main { store.sendText(trip, "Привет всем", 0, null) }
        wait("ответ в группе") { store.messages[trip].orEmpty().any { !it.mine && it.sender == bot && it.text == "Привет всем" } }

        // Proxies carry the messages too, and nothing goes around a broken one
        fun used(kind: String) = org.json.JSONObject(java.net.URL("http://10.0.2.2:8083").readText()).getInt(kind)
        for ((kind, port) in listOf("socks5" to 8081, "http" to 8082)) {
            val proxy = ProxyServer(kind = kind, host = "10.0.2.2", port = port, user = "user", password = "pass")
            val before = used(kind)
            assertNotNull(kind, Net.check(proxy))
            main { Net.update { ProxySettings(true, proxy.id, listOf(proxy)) } }
            wait("связь через $kind") { store.relay.link == Link.READY }
            main { store.sendText(bot, "через $kind", 0, null) }
            wait("ответ через $kind") { back("text")?.text == "через $kind" }
            assertTrue("Мимо прокси $kind", used(kind) >= before + 2)
            assertEquals(null, Net.check(proxy.copy(password = "wrong")))
            main { Net.update { it.copy(list = listOf(proxy.copy(password = "wrong"))) } }
            wait("отказ $kind") { store.relay.link == Link.FAILED }
            assertTrue(main { !store.relay.isConnected })
        }
        main { Net.update { it.copy(on = false) } }
        wait("снова напрямую") { store.relay.isConnected }

        // The owner's rights come from the server's command, and a ban works at once
        fun command(path: String) = java.net.URL("http://10.0.2.2:8084/$path").readText()
        fun call(method: String, path: String, body: org.json.JSONObject): Answer {
            var got: Answer? = null
            main { Api.call(method, path, body) { got = it } }
            wait(path) { got != null }
            return got!!
        }
        assertTrue(main { !store.auth.isAdmin.value })
        command("owner/androiduser")
        main { store.auth.refreshSession() }
        wait("права админа") { store.auth.isAdmin.value }
        assertTrue(call("POST", "/api/register", org.json.JSONObject().put("email", "spam@x.test").put("password", "secret1").put("username", "spamer")).ok)
        assertTrue(call("PUT", "/api/bans", org.json.JSONObject().put("username", "spamer").put("id", command("id/spamer"))).ok)
        assertTrue(call("POST", "/api/login", org.json.JSONObject().put("email", "spam@x.test").put("password", "secret1")).banned)

        // Notes stay on the phone
        main { store.sendText(ChatStore.SAVED, "Код от домофона: спросить", 0, null); store.forward(video, ChatStore.SAVED) }
        wait("заметки") { store.messages[ChatStore.SAVED].orEmpty().size == 2 }
        assertTrue(main { store.messages[ChatStore.SAVED]!!.all { it.status == Status.READ && it.ready } })

        // Screens
        fun show(chat: String?) = app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("chat", chat))
        show(bot)
        Thread.sleep(15_000)
        shot("chat")
        tap("Стикеры")
        Thread.sleep(4_000)
        shot("stickers")
        // A tap turns the microphone into the camera. Held up to the lock, the circle goes on without the finger
        val eye = turned("Голосовое сообщение", "Записать кружок")
        val hook = android.graphics.Point(eye.x, eye.y - 400)
        screen.swipe(arrayOf(eye, eye, hook, hook), 50)
        recorded("0:(0[3-9]|[1-5].)")
        shot("circle")
        tap("Сменить")
        recorded("0:(0[6-9]|[1-5].)")
        tap("Отправить")
        wait("кружок назад") { back("circle")?.let(store::isHere) == true }
        assertTrue("${back("circle")!!.duration}", main { back("circle")!!.duration } > 4)
        Thread.sleep(1_500)
        shot("circle-sent")
        // A voice message: up to the lock and back is not locked and is sent, letting go at the lock keeps it recording
        val mic = turned("Записать кружок", "Голосовое сообщение")
        val lock = android.graphics.Point(mic.x, mic.y - 400)
        screen.swipe(arrayOf(mic, mic, lock, lock, mic, mic), 60)
        wait("голосовое назад") { back("voice") != null }
        assertTrue(screen.findObject(By.desc("Отправить запись")) == null)
        fun count() = main { store.messages[bot]!!.count { it.kind == "voice" } }
        fun lockIt() {
            screen.swipe(arrayOf(mic, mic, lock, lock), 60)
            assertTrue("Не закрепилось", screen.wait(Until.hasObject(By.desc("Отправить запись")), 5_000) == true)
        }
        // Held again, a locked recording comes off the lock and is sent when the finger goes
        val first = count()
        lockIt()
        screen.swipe(arrayOf(mic, mic, mic), 80)
        wait("снятое с замочка назад") { store.messages[bot]!!.count { it.kind == "voice" } >= first + 2 }
        val voices = count()
        lockIt()
        shot("voice-locked")
        tap("Удалить запись")
        Thread.sleep(1_500)
        screen.swipe(arrayOf(mic, mic, android.graphics.Point(mic.x - 500, mic.y), android.graphics.Point(mic.x - 500, mic.y)), 60)
        Thread.sleep(2_000)
        assertEquals(voices, count())
        // Photos sent together come back together
        val shotBytes = java.io.ByteArrayOutputStream().also { photo.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        main { repeat(3) { store.sendPhoto(bot, shotBytes, 0, album = "album-1") } }
        wait("альбом назад") { store.messages[bot]!!.count { !it.mine && it.album == "album-1" } == 3 }
        Thread.sleep(1_500)
        shot("album")
        // Without the name of the author, and a message without a sound comes as any other
        main {
            val got = back("sticker")!!
            store.forward(got, ChatStore.SAVED, false)
            store.forward(got, ChatStore.SAVED)
            store.sendText(bot, "тихо", 0, null, true)
        }
        wait("пересланное") { store.messages[ChatStore.SAVED].orEmpty().takeLast(2).map { it.forwardedFrom } == listOf(null, "Аня") }
        wait("тихое назад") { store.messages[bot]!!.any { !it.mine && it.text == "тихо" } }
        // Several messages are chosen by taps
        screen.wait(Until.findObject(By.text("тихо")), 5_000)!!.longClick()
        screen.wait(Until.findObject(By.text("Выбрать")), 5_000)!!.click()
        assertTrue("Нет панели выбора", screen.wait(Until.hasObject(By.text("Выбрано: 1")), 5_000) == true)
        shot("chosen")
        tap("Переслать")
        assertTrue(screen.wait(Until.hasObject(By.text("Имя автора")), 5_000) == true)
        Thread.sleep(1_000)
        shot("forward")
        screen.pressBack()
        Thread.sleep(1_000)
        tap("Снять выбор")
        show(ChatStore.SAVED)
        Thread.sleep(2_000)
        shot("saved")
        tap("Назад")
        assertTrue(screen.wait(Until.hasObject(By.desc("Новая группа")), 15_000) == true)
        Thread.sleep(1_000)
        shot("list")
        show(trip)
        assertTrue("Нет аватарки в группе", screen.wait(Until.hasObject(By.desc(main { store.name(bot) })), 10_000) == true)
        shot("group-faces")
        Thread.sleep(2_500)
        shot("trip")
        tap("Назад")
        Thread.sleep(1_000)
        fun tab(name: String) { screen.wait(Until.findObject(By.text(name)), 10_000)!!.click(); Thread.sleep(1_500) }
        tab("Профиль")
        shot("profile")
        tab("Настройки")
        shot("settings")
        fun swipeTo(name: String) = repeat(8) { if (screen.findObject(By.text(name)) == null) { screen.swipe(540, 1700, 540, 900, 30); Thread.sleep(700) } }
        swipeTo("Заблокированные аккаунты")
        tab("Заблокированные аккаунты")
        shot("admin-bans")
        show(bot)
        Thread.sleep(2_500)
        tab("Аня")
        Thread.sleep(1_500)
        swipeTo("Заблокировать аккаунт")
        shot("admin-card")
        screen.pressBack()
        Thread.sleep(1_000)

        // Calls with a real connection: to the bot and from the bot
        fun phone(path: String) = org.json.JSONObject(java.net.URL("http://10.0.2.2:8085/$path").readText())
        // What the call itself says about its picture and its delay
        fun report(moment: String) {
            val call = Calls::class.java.getDeclaredField("pc").apply { isAccessible = true }.get(Calls) as org.webrtc.PeerConnection
            val told = java.util.concurrent.CountDownLatch(1)
            call.getStats { answer ->
                for (part in answer.statsMap.values) {
                    val want = when (part.type) {
                        "outbound-rtp" -> listOf("kind", "encoderImplementation", "qualityLimitationReason", "qualityLimitationDurations", "frameWidth", "frameHeight", "framesPerSecond", "targetBitrate")
                        "media-source" -> listOf("kind", "width", "height", "framesPerSecond")
                        "candidate-pair" -> listOf("state", "currentRoundTripTime", "availableOutgoingBitrate")
                        "inbound-rtp" -> listOf("kind", "jitter", "jitterBufferDelay", "jitterBufferTargetDelay", "jitterBufferMinimumDelay", "jitterBufferEmittedCount", "concealedSamples", "removedSamplesForAcceleration", "insertedSamplesForDeceleration", "totalSamplesReceived", "packetsReceived", "packetsLost", "packetsDiscarded")
                        else -> continue
                    }
                    android.util.Log.i("TestRunner", "call $moment: ${part.type} " + want.mapNotNull { key -> part.members[key]?.let { "$key=$it" } })
                }
                told.countDown()
            }
            told.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        show(bot)
        Thread.sleep(2_500)
        tap("Позвонить")
        wait("звонит", 20) { Calls.stage == Calls.Stage.RINGING }
        shot("call-ringing")
        wait("разговор", 40) { Calls.stage == Calls.Stage.LIVE }
        val quiet = phone("").getInt("heard")
        Thread.sleep(3_000)
        shot("call-live")
        assertTrue("Бот не слышит телефон", phone("").getInt("heard") > quiet + 50)
        report("after 3 seconds")
        Thread.sleep(8_000)
        report("after 11 seconds")
        tap("Громкая связь")
        tap("Выключить микрофон")
        assertTrue(main { Calls.muted && Calls.loud })
        tap("Камера")
        wait("камера", 20) { Calls.cameraOn }
        // The picture is sharp from the start, not only after a while
        var bytes = phone("").getLong("bytes")
        repeat(6) { half ->
            Thread.sleep(500)
            val now = phone("")
            android.util.Log.i("TestRunner", "start ${(half + 1) * 500} ms: ${now.getInt("width")}x${now.getInt("height")}, ${(now.getLong("bytes") - bytes) * 8 / 500} kbit/s")
            bytes = now.getLong("bytes")
        }
        shot("call-video")
        assertEquals(1, phone("").getInt("camera"))
        Thread.sleep(5_000)
        val film = phone("")
        Thread.sleep(5_000)
        val later = phone("")
        val speed = (later.getLong("bytes") - film.getLong("bytes")) * 8 / 5_000
        android.util.Log.i("TestRunner", "video ${later.getInt("width")}x${later.getInt("height")}, ${(later.getInt("frames") - film.getInt("frames")) / 5} fps, $speed kbit/s")
        report("with the camera")
        assertTrue("Видео не доходит: $later", later.getInt("frames") > film.getInt("frames"))
        phone("film")
        wait("видео бота", 20) { Calls.peerCameraOn && Calls.remoteVideo != null }
        Thread.sleep(1_500)
        shot("call-film")
        Thread.sleep(5_000)
        shot("call-film-clean")
        assertTrue("Кнопки остались на видео", screen.findObject(By.desc("Завершить")) == null)
        screen.click(screen.displayWidth / 2, screen.displayHeight / 2)
        tap("Свернуть звонок")
        Thread.sleep(1_000)
        shot("call-bar")
        main { Calls.hangUp() }
        wait("звонок в чате", 20) { Calls.stage == Calls.Stage.IDLE && store.messages[bot]!!.any { it.mine && it.kind == "call" && it.duration > 0 } }
        phone("call/androiduser")
        wait("входящий", 20) { Calls.stage == Calls.Stage.INCOMING }
        Thread.sleep(1_500)
        shot("call-incoming")
        main { Calls.answer() }
        wait("разговор по входящему", 40) { Calls.stage == Calls.Stage.LIVE }
        phone("hang")
        wait("бот положил трубку", 20) { Calls.stage == Calls.Stage.IDLE }

        // A call of the whole group. The bot comes with several devices: half of them make the offer, half wait for ours
        val gid = trip.drop(1)
        fun crowd(path: String = "state") = phone("group/$path")
        fun sitting() = GroupCalls.running[trip].orEmpty()
        fun together(n: Int) = GroupCalls.on && GroupCalls.seats.size == n && GroupCalls.seats.all { it.live }
        // Recorded signals and groups that are not mine do nothing
        crowd("old/$gid/androiduser")
        crowd("alien/$gid/androiduser")
        Thread.sleep(3_000)
        assertTrue("Старый или чужой сигнал сработал", main { GroupCalls.stage == GroupCalls.Stage.IDLE && GroupCalls.running.isEmpty() })
        // I begin, nobody is there yet
        show(trip)
        Thread.sleep(2_500)
        tap("Позвонить всем")
        wait("мой звонок", 10) { GroupCalls.on }
        Thread.sleep(3_000)
        shot("group-call-alone")
        assertTrue("Сигнал не ушёл или без вызова", crowd().let { it.getInt("here") > 0 && it.getInt("ring") > 0 })
        // While I sit there, a call of two is refused and does not disturb
        phone("call/androiduser")
        Thread.sleep(4_000)
        assertTrue("Обычный звонок влез в групповой", main { !Calls.busy && GroupCalls.on })
        assertEquals("end", phone("").getString("last"))
        // Two come
        crowd("join/$gid/androiduser/2")
        wait("втроём", 45) { together(2) }
        Thread.sleep(3_000)
        shot("group-call-three")
        crowd().let { assertTrue("Кто-то не слышит: $it", it.getJSONArray("each").let { all -> (0 until all.length()).all { i -> all.getInt(i) > 50 } } && it.getString("wrong") == "") }
        wait("видно, кто говорит", 15) { GroupCalls.seats.any { it.id in GroupCalls.speaking } }
        crowd("quiet")
        wait("тихо", 15) { GroupCalls.seats.none { it.id in GroupCalls.speaking } }
        tap("Выключить микрофон")
        Thread.sleep(1_500)
        assertTrue(crowd().getBoolean("mute"))
        tap("Включить микрофон")
        // My camera and theirs
        tap("Камера")
        wait("камера в группе", 20) { GroupCalls.cameraOn }
        Thread.sleep(5_000)
        crowd().let { assertTrue("Видео не доходит: $it", it.getInt("frames") > 5 && it.getBoolean("camera")) }
        crowd("film")
        wait("видео всех", 60) { together(2) && GroupCalls.seats.all { it.camera && it.video != null } }
        Thread.sleep(3_000)
        shot("group-call-video")
        // The connections break and come back by themselves
        crowd("break")
        wait("обрыв замечен", 45) { GroupCalls.seats.any { !it.live } }
        shot("group-call-broken")
        wait("связь вернулась", 90) { together(2) }
        assertEquals(2, crowd().getInt("live"))
        // One leaves
        crowd("one")
        wait("один вышел", 10) { together(1) }
        // Aside and back
        tap("Свернуть звонок")
        Thread.sleep(1_000)
        shot("group-call-bar")
        assertTrue(screen.findObject(By.text("Вернуться к звонку")) != null)
        screen.findObject(By.text("Вернуться к звонку")).click()
        // The other phone dies without a word
        crowd("vanish")
        wait("пропавший убран", 100) { GroupCalls.on && GroupCalls.seats.isEmpty() }
        tap("Выйти из звонка")
        wait("вышли", 10) { !GroupCalls.busy }
        assertTrue(crowd().getInt("bye") > 0)
        // Coming and going many times leaves nothing behind
        crowd("join/$gid/androiduser/2")
        wait("плашка", 10) { sitting().size == 2 }
        Thread.sleep(1_000)
        shot("group-call-join")
        repeat(4) { round ->
            main { GroupCalls.join(trip) }
            if (round % 2 == 0) wait("вход $round", 45) { together(2) } else Thread.sleep(700)
            main { GroupCalls.leave() }
            Thread.sleep(500)
        }
        assertTrue(main { !GroupCalls.busy && sitting().size == 2 })
        crowd("hang")
        wait("звонок кончился", 10) { sitting().isEmpty() }
        // Eight people with pictures
        crowd("join/$gid/androiduser/7")
        wait("семеро", 10) { sitting().size == 7 }
        crowd("film")
        main { GroupCalls.join(trip) }
        wait("восемь человек", 90) { together(7) }
        tap("Камера")
        Thread.sleep(15_000)
        crowd().let { assertTrue("Восемь: $it", it.getInt("live") == 7 && it.getInt("frames") > 20 && it.getString("wrong") == "") }
        assertTrue("Кто-то отвалился", main { together(7) })
        shot("group-call-eight")
        android.util.Log.i("TestRunner", "eight: ${crowd()} memory ${android.os.Debug.getNativeHeapAllocatedSize() / 1048576} MB")
        crowd("hang")
        wait("все вышли", 15) { GroupCalls.seats.isEmpty() }
        main { GroupCalls.leave() }
        // It is full
        crowd("join/$gid/androiduser/8")
        wait("полный звонок", 10) { sitting().size == 8 }
        main { GroupCalls.join(trip) }
        assertTrue("Девятый вошёл", main { !GroupCalls.busy })
        crowd("hang")
        wait("пусто", 10) { sitting().isEmpty() }
        // They call: declined once it is quiet until the next call
        crowd("join/$gid/androiduser/2/ring")
        wait("группа звонит", 10) { GroupCalls.stage == GroupCalls.Stage.INCOMING }
        Thread.sleep(1_500)
        shot("group-call-incoming")
        tap("Отклонить")
        Thread.sleep(7_000)
        assertTrue("Звонит снова после отказа", main { !GroupCalls.busy && sitting().size == 2 })
        crowd("hang")
        Thread.sleep(6_000)
        crowd("join/$gid/androiduser/2/ring")
        wait("второй вызов", 10) { GroupCalls.stage == GroupCalls.Stage.INCOMING }
        tap("Ответить")
        wait("ответили", 45) { together(2) }
        // Removed from the group in the middle of the call
        val before7 = main { store.room(trip)!! }
        main { store.changeGroup(trip) { it.copy(members = it.members - bot) } }
        wait("убранный отключён", 10) { !GroupCalls.busy }
        main { store.changeGroup(trip) { it.copy(members = before7.members) } }
        crowd("hang")
        Thread.sleep(1_000)
        // An ordinary call still works afterwards
        main { Calls.start(bot) }
        wait("обычный звонок после группового", 40) { Calls.stage == Calls.Stage.LIVE }
        main { Calls.hangUp() }
        wait("и он закончен", 20) { Calls.stage == Calls.Stage.IDLE }

        // A deleted message crumbles and takes its file along
        show(bot)
        Thread.sleep(2_500)
        val photos = main { store.messages[bot]!!.count { it.kind == "photo" && !it.mine } }
        main { store.sendPhoto(bot, shotBytes, 0) }
        wait("фото перед удалением") { store.messages[bot]!!.count { it.kind == "photo" && !it.mine } == photos + 1 }
        Thread.sleep(2_500)
        val gone = main { store.messages[bot]!!.last { it.kind == "photo" && !it.mine } } // with its file
        val row = main { store.messages[bot]!!.last { it.kind == "photo" && it.mine } }
        assertTrue(main { store.mediaFile(gone.id).exists() })
        main { Dust.speed = 0.04f; store.delete(bot, gone, false); store.delete(bot, row, false) }
        wait("рассыпание", 5) { Dust.clouds.size == 2 }
        Thread.sleep(8_000)
        shot("dust")
        main { Dust.speed = 1f }
        wait("удаление", 5) { store.messages[bot]!!.none { it.id == gone.id } }
        assertTrue(main { !store.mediaFile(gone.id).exists() })

        // Somebody takes another name: the chat stays one, with everything in it
        tap("Назад")
        val before = main { store.setMuted(bot, true); store.messages[bot]!!.map { it.id } }
        main { store.sendText(bot, "/имя echobot2", 0, null) }
        wait("один чат после смены юза") { store.room(bot) == null && store.messages["echobot2"].orEmpty().any { !it.mine && it.text == "/имя echobot2" } }
        main {
            assertTrue(store.messages["echobot2"]!!.map { it.id }.containsAll(before))
            assertTrue(store.isMuted("echobot2") && !store.isMuted(bot))
            assertTrue("echobot2" in store.room(trip)!!.members && bot !in store.room(trip)!!.members)
            store.sendText("echobot2", "после смены", 0, null)
        }
        wait("ответ под новым юзом") { store.messages["echobot2"]!!.any { !it.mine && it.text == "после смены" } && store.room(bot) == null }
        Thread.sleep(1_000)
        shot("renamed")

        // The archive: a new message brings a chat back, a muted one stays there
        main { store.setMuted("echobot2", false); store.archive("echobot2", true); store.sendText("echobot2", "из архива", 0, null) }
        wait("чат вернулся из архива") { store.room("echobot2")?.archived == false }

        // My own name for a person is shown here and never goes along with a message. Silence for an hour ends by itself
        main {
            store.setNick("echobot2", "Анюта")
            store.sendText("echobot2", "имя", 0, null)
            store.setMuted("echobot2", true, 1)
            assertTrue(store.name("echobot2") == "Анюта" && store.isMuted("echobot2"))
            store.setMuted("echobot2", false)
        }
        wait("ответ с именем") { store.messages["echobot2"]!!.any { !it.mine && it.text == "имя" } }
        assertEquals("Аня", main { store.messages["echobot2"]!!.last { !it.mine && it.text == "имя" }.author })
        main { store.setNick("echobot2", ""); assertEquals("Аня", store.name("echobot2")) }

        // Nothing can be written to a blocked person
        main { store.setBlocked("echobot2", true) }
        show("echobot2")
        assertTrue("Нет кнопки разблокировки", screen.wait(Until.hasObject(By.text("Разблокировать")), 10_000) == true)
        assertTrue("Поле ввода осталось", screen.findObject(By.desc("Стикеры")) == null)
        main { Calls.start("echobot2") }
        assertTrue(main { !Calls.busy })
        shot("blocked")
        main {
            val count = store.messages["echobot2"]!!.size
            store.sendText("echobot2", "заблокированному", 0, null)
            assertTrue("Ушло заблокированному", store.messages["echobot2"]!!.size == count)
        }
        screen.findObject(By.text("Разблокировать")).click()
        assertTrue("Поле ввода не вернулось", screen.wait(Until.hasObject(By.desc("Стикеры")), 10_000) == true)
        assertTrue(main { !store.isBlocked("echobot2") })

        // Another name does not help a blocked person: the answer comes from it and is not shown
        main { store.sendText("echobot2", "/имя echobot3", 0, null) }
        wait("просьба сменить юз ушла") { store.messages["echobot2"]!!.last { it.text == "/имя echobot3" }.status != Status.SENDING }
        main { store.setBlocked("echobot2", true) }
        wait("блок перешёл на новый юз") { store.isBlocked("echobot3") }
        Thread.sleep(3_000)
        assertTrue("Заблокированный дописался", main { store.messages.values.flatten().none { !it.mine && it.text == "/имя echobot3" } })
        main { store.setBlocked("echobot3", false) }
        assertTrue(main { !store.isBlocked("echobot2") && !store.isBlocked("echobot3") })

        // A stranger waits outside until let in
        main {
            store.rooms.map { it.user }.filter { it.startsWith("echobot") }.forEach { store.deleteRoom(it) }
            Pref.strangers = "ask"
        }
        phone("write/androiduser")
        wait("запрос") { store.room("echobot3")?.asks == true }
        main { store.letIn("echobot3"); Pref.strangers = "chats" }

        // Clearing for both comes back from the bot and wipes what was written after it
        main { store.sendText("echobot3", "**важное** и ||тайна||", 0, null) }
        wait("ответ перед очисткой") { store.messages["echobot3"].orEmpty().any { !it.mine && it.text.startsWith("**важное") } }
        show("echobot3")
        assertTrue("Разметка не показана", screen.wait(Until.hasObject(By.text("важное и ░░░░░")), 10_000) == true)
        shot("marks")
        main { store.clear("echobot3", true); store.sendText("echobot3", "исчезнет", 0, null) }
        wait("очистка у обоих") { store.messages["echobot3"].orEmpty().none { it.mine } }

        accounts(::phone)

        assertEquals("важное и ░░░░░ ░░░", Marks.plain("**важное** и ||тайна тут||"))
        assertEquals("тайна", Marks.read("||тайна||", true).first)
        assertEquals("a__b__c 2**3**4 https://x.ru/__a__", Marks.plain("a__b__c 2**3**4 https://x.ru/__a__"))
        assertEquals("🧲 🐬 🍉 🌙", Calls.marksOf("x\r\na=fingerprint:sha-256 bb:02\r\n", "a=fingerprint:sha-256 AA:01"))
    }
}
