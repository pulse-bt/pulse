package com.pulsebt.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class Status { FAILED, SENDING, SENT, DELIVERED, READ }

data class OnlineMessage(
    val id: String,
    val mine: Boolean,
    val author: String,
    val kind: String, // text, photo, voice, video, circle, file, sticker, call, poll, note
    val text: String,
    val time: Long,
    val status: Status,
    val ttl: Int = 0,
    val replyId: String? = null,
    val replyText: String? = null,
    val forwardedFrom: String? = null,
    val edited: Boolean = false,
    val reactions: Map<String, String> = emptyMap(),
    val duration: Double = 0.0,
    val wave: List<Int> = emptyList(),
    val info: MediaInfo? = null,
    val preview: String? = null, // base64 JPEG
    val sticker: Int = -1,
    val readyAt: Long = 0, // for files: when mine was uploaded or theirs downloaded
    val lost: Boolean = false, // the server no longer keeps the file
    val sender: String = "", // username of the author, in groups
    val keep: Boolean = false, // others still need the file on the server
    val options: List<String> = emptyList(), // answers of a poll
    val votes: Map<String, Int> = emptyMap(),
    val hush: Boolean = false, // arrives without a sound
    val album: String = "", // photos sent together have the same one
    val seen: Map<String, Long> = emptyMap(), // who read my message in a group, and when
    val topic: String = ""
) {
    val ready: Boolean get() = info == null || readyAt > 0
    /** Files start the timer only when they are there */
    val expires: Long? get() = if (ttl > 0 && ready) maxOf(time, readyAt) + ttl * 1000L else null
}

data class OnlineRoom(
    val user: String,
    val updated: Long,
    val unread: Int = 0,
    val pinned: Boolean = false,
    val draft: String = "",
    // Only groups have these
    val title: String = "",
    val members: List<String> = emptyList(),
    val admins: List<String> = emptyList(),
    val left: Boolean = false,
    val pinnedId: String? = null,
    val archived: Boolean = false,
    val asks: Boolean = false, // a stranger who was not let in yet
    val about: String = "",
    val photo: String? = null, // base64 JPEG
    val rights: Int = Rights.USUAL, // what people who are not admins may do
    val slow: Int = 0, // seconds between two messages of one person
    val topics: List<Topic> = emptyList(),
    val link: String = "", // the secret of the invitation, known to the members
    val linkUntil: Long = 0,
    val requests: List<String> = emptyList() // came by the link and wait for an admin
)

object Rights {
    const val WRITE = 1
    const val ADD = 2
    const val PIN = 4
    const val CALL = 8
    const val USUAL = WRITE or PIN or CALL
}

data class Topic(val id: String, val title: String)

/** Edits, reactions and read marks that still have to reach the server. With [chat] the text is made from the message "mid" of that chat when it is sent. */
private class OutboxItem(val id: String, val to: String, val envelope: JSONObject, val chat: String? = null)

/**
 * Online chats: storage, encryption and delivery. State lives on the main thread, slow work runs on [io].
 * The encrypted "E2E2:" JSON is shared with iOS (OnlineChat.swift): k, x, d, r, rt, ids, ttl, dur, w, fwd, f, th, s, o, kp, g, m, a, to, mid.
 *
 * Groups live only on the phones of their members: everybody gets an own sealed copy of every message.
 * The key of a group is "#" and a random id, "#" cannot be part of a username. Shared with iOS (Groups.swift).
 */
class ChatStore(
    private val app: Context,
    val slot: String,
    val crypto: CryptoHelper,
    val auth: AuthManager,
    val my: MyProfile
) {
    companion object {
        /** Notes to self. They never leave the phone. "~" cannot be part of a username. */
        const val SAVED = "~saved"
        const val GROUP_LIMIT = 30
        const val TOPIC_LIMIT = 20
        const val LINK_DAYS = 7
        const val LINK = "https://pulsebt-chat.duckdns.org/#join="
        private const val PHOTO_LIMIT = 200_000
        val slowSteps = listOf(0, 10, 60)
        /** What a member sends as a message of its own. Everything else belongs to an older message or to the group */
        private val newKinds = setOf("text", "photo", "voice", "video", "circle", "file", "sticker", "poll")
        private val groupRule = Regex("#[0-9a-f-]{36}")
        private val nameRule = Regex("[a-z0-9_]{1,40}")
        fun isGroup(user: String) = user.startsWith("#")
        private const val NEW_VERSION = "Сообщение из новой версии Pulse. Обнови приложение."
        private val fileKinds = setOf("video", "circle", "file")

        fun title(kind: String, info: MediaInfo?, sticker: Int): String = when (kind) {
            "video" -> "Видео"
            "circle" -> "Кружок"
            "file" -> info?.safeName ?: "Файл"
            // -1: made by a person, the picture travels with the message
            else -> Sticker.all.getOrNull(sticker)?.let { "Стикер «${it.name}»" } ?: "Стикер"
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val net = Executors.newFixedThreadPool(3)
    private val scope = MainScope()
    private val prefs = app.getSharedPreferences("pulse_prefs" + Accounts.suffix(slot), Context.MODE_PRIVATE)
    private val media = File(app.filesDir, "media").apply { mkdirs() }
    private val notifications = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    val relay = OnlineRelayManager { auth.token }
    val rooms = mutableStateListOf<OnlineRoom>()
    val messages = mutableStateMapOf<String, List<OnlineMessage>>()
    val people = mutableStateMapOf<String, RemoteUser>()
    val typing = mutableStateMapOf<String, Long>()
    val transfers = mutableStateMapOf<String, Float>() // message id: 0..1
    var linkRequest by mutableStateOf<LinkRequest?>(null)
    var deviceCount by mutableStateOf(1)
        private set
    var badge by mutableStateOf<Badge?>(null)
        private set
    var badges by mutableStateOf<List<Badge>>(emptyList())
        private set
    private val gone get() = prefs.getStringSet("gone_groups_$username", emptySet())!!
    /** Groups whose invitation is still on its way */
    private val held = mutableSetOf<String>()
    private val alive = mutableMapOf<String, AtomicBoolean>()
    var preparing by mutableStateOf(0)
        private set
    var extraNames by mutableStateOf(prefs.getString("extra_names", "")!!.split(',').filter { it.isNotEmpty() })
        private set
    var myColor by mutableStateOf(prefs.getString("color", "") ?: "")
        private set
    /** Made by the owner of this phone or kept from a chat, newest first */
    val ownStickers = mutableStateListOf<File>()
    var myPhoto by mutableStateOf(prefs.getString("photo", null))
        private set
    private val muted = mutableStateMapOf<String, Boolean>()
    private val blocked = mutableStateMapOf<String, Boolean>()
    private val nicks = mutableStateMapOf<String, String>()

    /** The chat on screen, if any */
    var active: String? = null
        set(value) {
            field = value
            if (value == null) main.post(::joinRenamed)
        }
    val foreground get() = Accounts.foreground
    private var closed = false
    fun has(message: String) = message in handled && messages.values.any { list -> list.any { it.id == message } }

    /** This account leaves the phone. The chats stay in their file. */
    fun close() {
        relay.disconnect()
        save(now = true)
        closed = true
        reset()
    }

    private val outbox = mutableListOf<OutboxItem>()
    private val busy = mutableSetOf<String>()
    private val processing = mutableSetOf<String>()
    private val handled = mutableSetOf<String>()
    private val loadedAt = mutableMapOf<String, Long>()
    private val waiters = mutableMapOf<String, MutableList<(Boolean, Boolean) -> Unit>>()

    val username: String get() = OnlineRelayManager.clean(my.username.value)

    init {
        prefs.getStringSet("muted", null)?.forEach { muted[it] = true }
        prefs.all.forEach { (key, value) -> if (key.startsWith("nick_") && value is String) nicks[key.drop(5)] = value }
        prefs.getStringSet("blocked", null)?.forEach { blocked[it] = true }
        notifications.createNotificationChannel(NotificationChannel("pulse_messages", "Сообщения", NotificationManager.IMPORTANCE_HIGH))
        notifications.createNotificationChannel(NotificationChannel("pulse_silent", "Сообщения без звука", NotificationManager.IMPORTANCE_LOW))

        relay.onConnected = {
            auth.refreshSession { upgraded -> if (upgraded) relay.connect() }
            countDevices()
            rooms.filter { isGroup(it.user) }.forEach { room -> messages[room.user]?.filter { it.mine && it.status == Status.SENDING && it.ready }?.forEach { sendToGroup(room.user, it) } }
            (rooms.map { it.user } + outbox.map { it.to }).toSet().forEach(::pump)
            resumeTransfers()
            findRenamed()
        }
        relay.onMessage = ::receive
        relay.onDelivered = { raise(listOf(it), Status.DELIVERED, null) }
        relay.onUndelivered = { id ->
            messages.toMap().forEach { (user, list) ->
                if (list.any { it.id == id && it.mine && it.status == Status.SENT }) change(id, user, true) { it.copy(status = Status.FAILED) }
            }
        }
        relay.onTyping = { if (!isBlocked(it)) typing[it] = System.currentTimeMillis() + 5_000 }
        relay.onSessionEnded = { banned ->
            signOut()
            auth.logout(if (banned) "" else "Сессия закончилась, войди снова")
            auth.isBanned.value = banned
            Accounts.list.firstOrNull { it.store === this }?.let { if (Accounts.current !== it) { say("Сессия одного из аккаунтов закончилась"); Accounts.leave(it) } }
        }
        relay.onLinkRequest = { linkRequest = it }
        relay.onLinked = { auth.refreshSession { if (!auth.waitsForLink.value) relay.connect() } }
        Calls.listen(this)
        load()
        if (auth.isAuthenticated.value) relay.connect()

        main.post(object : Runnable {
            override fun run() {
                if (closed) return
                val now = System.currentTimeMillis()
                typing.filterValues { it < now }.keys.forEach { typing.remove(it) }
                messages.toMap().forEach { (user, list) ->
                    list.filter { m -> m.expires?.let { it <= now } == true }.forEach { remove(it.id, user, null) }
                }
                main.postDelayed(this, 1000)
            }
        })
    }

    // Accounts

    fun signedIn(user: SignedIn) {
        my.update(user.name, user.avatar, user.username, user.bio)
        load()
        relay.connect()
        relay.fetchUser(user.username) { profile, _ ->
            if (profile != null && username == profile.username) saveLook(profile.color ?: "", profile.photo)
        }
    }

    /** The history file stays on the phone and opens again only for the same account. */
    fun signOut() {
        relay.disconnect()
        save(now = true)
        my.update(my.name.value, my.avatar.value, "", "")
        saveLook("", null)
        saveExtraNames(emptyList())
        reset()
        notifications.activeNotifications.filter { it.id == 1 && it.tag?.startsWith("$slot|") == true }.forEach { notifications.cancel(it.tag, 1) }
    }

    /** After the account is deleted nothing of it stays on this phone */
    fun erase() {
        val history = file()
        val stickers = stickerFolder()
        messages.values.flatten().forEach(::forget)
        signOut()
        Walls.erase(app, slot)
        io.execute { history.delete(); stickers.deleteRecursively() }
    }

    fun countDevices() = auth.api("GET", "/api/sessions") { answer ->
        answer.list?.let { list -> deviceCount = list.count { it.optBoolean("linked", true) } }
    }

    fun history(done: (ByteArray) -> Unit) = save(now = true) { ok -> if (ok) io.execute { val data = file().readBytes(); main.post { done(data) } } }

    /** False when it is not a copy made on Android */
    fun restore(data: ByteArray): Boolean {
        try {
            if (JSONObject(String(data)).getJSONArray("rooms").objects().any { !it.has("user") }) return false
        } catch (_: Exception) {
            return false
        }
        val target = file()
        reset()
        io.execute {
            target.writeBytes(data)
            main.post { load(); relay.connect() }
        }
        return true
    }

    fun saveProfile(name: String, newUsername: String, bio: String, color: String, photo: String?, done: (String?) -> Unit) {
        auth.syncProfile(newUsername, name, bio, my.avatar.value, photo, color) { error ->
            if (error == null) {
                val old = file()
                val oldStickers = stickerFolder()
                val oldName = username
                save(now = true)
                my.update(name, my.avatar.value, newUsername, bio)
                saveLook(color, photo)
                val new = file()
                if (new != old) {
                    val stickers = stickerFolder()
                    io.execute {
                        old.renameTo(new)
                        oldStickers.renameTo(stickers)
                        val files = stickers.listFiles().orEmpty().sortedByDescending { it.lastModified() }
                        main.post { if (stickers == stickerFolder()) { ownStickers.clear(); ownStickers.addAll(files) } }
                    }
                    tellGroups(oldName)
                    relay.connect() // the name is part of the session
                }
            }
            done(error)
        }
    }

    /** The server knows which extra names lead to this account */
    fun loadExtraNames() {
        val me = username
        if (me.isEmpty()) return
        relay.fetchUser(me) { profile, _ -> if (profile != null && me == username) {
            saveExtraNames(profile.extraNames)
            badge = profile.badge
            profile.hidesSeen?.let { Pref.set(Pref.UNSEEN, it, slot) }
            badges = profile.badges
        } }
    }

    fun hideSeen(on: Boolean) {
        Pref.set(Pref.UNSEEN, on, slot)
        auth.api("PUT", "/api/profile", JSONObject().put("hide_seen", on)) { answer -> if (!answer.ok) { Pref.set(Pref.UNSEEN, !on, slot); say(answer.error!!) } }
    }

    fun chooseBadge(next: Badge) = auth.api("PUT", "/api/profile", JSONObject().put("badge", next.key)) { answer ->
        if (answer.ok) badge = next else say(answer.error!!)
    }

    private fun saveExtraNames(names: List<String>) {
        extraNames = names
        prefs.edit().putString("extra_names", names.joinToString(",")).apply()
    }

    private fun saveLook(color: String, photo: String?) {
        myColor = color
        myPhoto = photo
        prefs.edit().putString("color", color).putString("photo", photo).apply()
    }

    // Storage

    private fun file() = File(app.filesDir, "online_$username.json")
    fun mediaFile(id: String) = File(media, id.filter { it.isLetterOrDigit() || it == '-' || it == '_' })

    fun isHere(msg: OnlineMessage) = msg.info != null && mediaFile(msg.id).exists()

    private fun ensureSaved() {
        if (rooms.none { it.user == SAVED }) rooms.add(OnlineRoom(SAVED, 0))
    }

    private fun stickerFolder() = File(app.filesDir, "stickers_$username")

    fun addSticker(png: ByteArray) {
        val folder = stickerFolder()
        val file = File(folder, UUID.randomUUID().toString() + ".png")
        io.execute {
            val ok = try { folder.mkdirs(); file.writeBytes(png); true } catch (_: Exception) { file.delete(); false }
            main.post { if (!ok) say("На телефоне не хватает места") else if (folder == stickerFolder()) ownStickers.add(0, file) }
        }
    }

    fun keepSticker(msg: OnlineMessage) {
        val data = try { mediaFile(msg.id).readBytes() } catch (_: Exception) { return }
        addSticker(data)
        say("Стикер добавлен к твоим")
    }

    fun removeSticker(file: File) {
        ownStickers.remove(file)
        io.execute { file.delete() }
    }

    fun sendSticker(user: String, file: File, ttl: Int, replyTo: OnlineMessage?) {
        val msg = outgoing("sticker", title("sticker", null, -1), ttl, replyTo)
        val data = try { file.readBytes() } catch (_: Exception) { return say("Стикер не открывается") }
        storeMedia(msg.id, data) { add(user, msg) }
    }

    private fun reset() {
        ownStickers.clear()
        alive.values.forEach { it.set(false) }
        alive.clear()
        transfers.clear()
        rooms.clear()
        messages.clear()
        people.clear()
        typing.clear()
        outbox.clear()
        busy.clear()
        processing.clear()
        handled.clear()
        loadedAt.clear()
        waiters.clear()
        held.clear()
        active = null
        linkRequest = null
        badge = null
        badges = emptyList()
    }

    private fun load() {
        reset()
        if (username.isEmpty()) return
        ownStickers.addAll(stickerFolder().listFiles().orEmpty().sortedByDescending { it.lastModified() })
        val root = try { JSONObject(file().readText()) } catch (_: Exception) { return ensureSaved() }
        root.optJSONArray("rooms")?.objects()?.forEach {
            rooms.add(OnlineRoom(it.optString("user"), it.optLong("updated"), it.optInt("unread"), it.optBoolean("pinned"), it.optString("draft"),
                it.optString("title"), it.texts("members"), it.texts("admins"), it.optBoolean("left"), it.str("pinnedId"), it.optBoolean("archived"), it.optBoolean("asks"),
                it.optString("about"), it.str("photo"), it.optInt("rights", Rights.USUAL), it.optInt("slow"), topicsFrom(it.texts("topics")),
                it.optString("link"), it.optLong("linkUntil"), it.texts("requests")))
        }
        root.optJSONObject("messages")?.let { all -> all.keys().forEach { user -> messages[user] = all.getJSONArray(user).objects().map(::messageFrom) } }
        root.optJSONObject("people")?.let { all -> all.keys().forEach { people[it] = RemoteUser(all.getJSONObject(it)) } }
        root.optJSONArray("outbox")?.objects()?.forEach { outbox.add(OutboxItem(it.optString("id"), it.optString("to"), it.getJSONObject("env"), it.str("chat"))) }
        messages.values.forEach { list -> list.forEach { handled.add(it.id) } }
        ensureSaved()
    }

    private val saver = Runnable { save(now = true) }

    /** Writes are batched unless [now]. [done] reports, on the main thread, whether the file is on disk. */
    fun save(now: Boolean = false, done: ((Boolean) -> Unit)? = null) {
        main.removeCallbacks(saver)
        if (closed) return
        if (!now) {
            main.postDelayed(saver, 400)
            return
        }
        if (username.isEmpty()) {
            done?.invoke(false)
            return
        }
        val target = file()
        val roomsNow = rooms.toList()
        val messagesNow = messages.toMap()
        val peopleNow = people.toMap()
        val outboxNow = outbox.toList()
        io.execute {
            val saved = try {
                val root = JSONObject()
                root.put("rooms", JSONArray(roomsNow.map {
                    JSONObject().put("user", it.user).put("updated", it.updated).put("unread", it.unread).put("pinned", it.pinned).put("draft", it.draft)
                        .put("title", it.title).put("members", JSONArray(it.members)).put("admins", JSONArray(it.admins)).put("left", it.left).putOpt("pinnedId", it.pinnedId).put("archived", it.archived).put("asks", it.asks)
                        .put("about", it.about).putOpt("photo", it.photo).put("rights", it.rights).put("slow", it.slow).put("topics", topicsJson(it.topics))
                        .put("link", it.link).put("linkUntil", it.linkUntil).put("requests", JSONArray(it.requests))
                }))
                root.put("messages", JSONObject().apply { messagesNow.forEach { (user, list) -> put(user, JSONArray(list.map(::messageJson))) } })
                root.put("people", JSONObject().apply { peopleNow.forEach { (user, p) -> put(user, p.json) } })
                root.put("outbox", JSONArray(outboxNow.map { JSONObject().put("id", it.id).put("to", it.to).put("env", it.envelope).putOpt("chat", it.chat) }))
                val temp = File(target.path + ".tmp")
                temp.outputStream().use { out ->
                    out.write(root.toString().toByteArray())
                    out.fd.sync()
                }
                temp.renameTo(target)
            } catch (_: Exception) {
                false
            }
            if (done != null) main.post { done(saved) }
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

    private fun messageJson(m: OnlineMessage) = JSONObject()
        .put("id", m.id).put("mine", m.mine).put("author", m.author).put("kind", m.kind).put("text", m.text)
        .put("time", m.time).put("status", m.status.name).put("ttl", m.ttl).put("edited", m.edited)
        .putOpt("replyId", m.replyId).putOpt("replyText", m.replyText).putOpt("fwd", m.forwardedFrom)
        .put("reactions", JSONObject(m.reactions)).put("duration", m.duration).put("wave", JSONArray(m.wave))
        .putOpt("info", m.info?.json()).putOpt("preview", m.preview).put("sticker", m.sticker).put("readyAt", m.readyAt).put("lost", m.lost)
        .put("sender", m.sender).put("keep", m.keep).put("options", JSONArray(m.options)).put("votes", JSONObject(m.votes)).put("hush", m.hush).put("album", m.album)
        .put("seen", JSONObject(m.seen)).put("topic", m.topic)

    private fun messageFrom(o: JSONObject) = OnlineMessage(
        id = o.getString("id"), mine = o.optBoolean("mine"), author = o.optString("author"), kind = o.optString("kind", "text"),
        text = o.optString("text"), time = o.optLong("time"),
        status = Status.entries.firstOrNull { it.name == o.optString("status") } ?: Status.SENT,
        ttl = o.optInt("ttl"), replyId = o.str("replyId"), replyText = o.str("replyText"), forwardedFrom = o.str("fwd"),
        edited = o.optBoolean("edited"),
        reactions = o.optJSONObject("reactions")?.let { r -> r.keys().asSequence().associateWith { r.optString(it) } } ?: emptyMap(),
        duration = o.optDouble("duration", 0.0),
        wave = o.optJSONArray("wave")?.let { w -> List(w.length()) { w.optInt(it) } } ?: emptyList(),
        info = o.optJSONObject("info")?.let(MediaInfo::from), preview = o.str("preview"), sticker = o.optInt("sticker", -1),
        readyAt = o.optLong("readyAt"), lost = o.optBoolean("lost"), sender = o.optString("sender"), keep = o.optBoolean("keep"), options = o.texts("options"),
        seen = o.optJSONObject("seen")?.let { s -> s.keys().asSequence().associateWith { s.optLong(it) } } ?: emptyMap(), topic = o.optString("topic"),
        hush = o.optBoolean("hush"), album = o.optString("album"), votes = o.optJSONObject("votes")?.let { v -> v.keys().asSequence().associateWith { v.optInt(it) } } ?: emptyMap()
    )

    // People

    fun room(user: String) = rooms.firstOrNull { it.user == user }
    fun name(user: String): String = when {
        user == SAVED -> "Избранное"
        isGroup(user) -> room(user)?.title ?: "Группа"
        user == username -> my.name.value
        else -> nicks[user] ?: people[user]?.name ?: "@$user"
    }

    /** My own name for a person, seen only here */
    fun nick(user: String) = nicks[user] ?: ""
    fun setNick(user: String, name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) nicks.remove(user) else nicks[user] = clean
        prefs.edit().apply { if (clean.isEmpty()) remove("nick_$user") else putString("nick_$user", clean) }.apply()
    }

    /** The disappearing timer is kept for the chat */
    fun timer(user: String): TTLOption = TTLOption.entries.firstOrNull { it.seconds == prefs.getInt("timer_$user", 0) } ?: TTLOption.OFF
    fun setTimer(user: String, option: TTLOption) = prefs.edit().putInt("timer_$user", option.seconds).apply()
    val blockedNames: List<String> get() = blocked.keys.sorted()
    fun tone(user: String): Tone = Tone.of(user, if (user == SAVED) "#5a66b0" else people[user]?.color)
    val myTone: Tone get() = Tone.of(username, myColor)

    fun isMuted(user: String) = muted[user] == true && prefs.getLong("mute_until_$user", Long.MAX_VALUE) > System.currentTimeMillis()
    fun isBlocked(user: String) = blocked[user] == true
    /** Zero hours: until it is switched back on */
    fun setMuted(user: String, on: Boolean, hours: Int = 0) {
        prefs.edit().apply { if (on && hours > 0) putLong("mute_until_$user", System.currentTimeMillis() + hours * 3_600_000L) else remove("mute_until_$user") }.apply()
        if (on) muted.remove(user) // so that the screen notices a new time
        setFlag("muted", muted, user, on)
    }
    /** Blocks the person, not the name: every name known to have the same key goes together */
    fun setBlocked(user: String, on: Boolean) {
        val key = people[user]?.publicKey
        val same = if (key.isNullOrEmpty()) emptyList() else people.filter { it.value.publicKey == key && it.key != username }.keys.toList()
        (same + user).distinct().forEach { setFlag("blocked", blocked, it, on) }
        if (on) pump(user)
    }

    /** A blocked person who took another name stays blocked */
    private fun keepBlocked(user: String) {
        val key = people[user]?.publicKey
        if (key.isNullOrEmpty() || user == username || isBlocked(user)) return
        if (blocked.keys.any { people[it]?.publicKey == key }) setFlag("blocked", blocked, user, true)
    }

    private fun refused(user: String): Boolean {
        if (isBlocked(user)) say("Контакт заблокирован. Сначала разблокируй")
        return isBlocked(user)
    }
    private fun setFlag(name: String, map: MutableMap<String, Boolean>, user: String, on: Boolean) {
        if (on) map[user] = true else map.remove(user)
        prefs.edit().putStringSet(name, map.keys.toSet()).apply()
    }

    fun fingerprint(user: String): String? = crypto.fingerprint("online:$user")

    /** Loads the person's profile and key. Callers for one person are served in order. */
    fun withPeer(user: String, refresh: Boolean = false, done: (ready: Boolean, reached: Boolean) -> Unit = { _, _ -> }) {
        if (user == SAVED) return done(false, true)
        if (isGroup(user)) return done(true, true)
        val key = "online:$user"
        val fresh = System.currentTimeMillis() - (loadedAt[user] ?: 0) < 300_000
        waiters[user]?.let {
            it.add(done)
            return
        }
        if (!refresh && fresh && crypto.hasKey(key)) return done(true, true)
        val account = username
        waiters[user] = mutableListOf(done)
        relay.fetchUser(user) { profile, reached ->
            if (account != username) return@fetchUser
            if (profile != null) {
                val before = people[user]?.publicKey
                people[user] = profile
                if (!before.isNullOrEmpty() && !profile.publicKey.isNullOrEmpty() && before != profile.publicKey && !messages[user].isNullOrEmpty()) {
                    note(user, "Ключ шифрования сменился: у собеседника новый телефон или это другой человек. Сравни коды в профиле")
                }
                loadedAt[user] = System.currentTimeMillis()
                profile.publicKey?.let { crypto.deriveSharedKey(key, it) }
                keepBlocked(user)
                save()
            }
            waiters.remove(user)?.forEach { it(crypto.hasKey(key), reached) }
            if (profile != null && profile.username != user) joinRenamed()
        }
    }

    /** Two chats with one key may be one person who took another name: ask the server where the names lead */
    private fun findRenamed() = rooms.map { it.user }.filter { it != SAVED && !isGroup(it) && !people[it]?.publicKey.isNullOrEmpty() }
        .groupBy { people[it]!!.publicKey }.values.filter { it.size > 1 }.flatten().forEach { withPeer(it, refresh = true) }

    /** The server says whose the old name was, the key says that it is the same person. Then both chats become one */
    private fun joinRenamed() {
        for (room in rooms.toList()) {
            val old = room.user
            val person = people[old] ?: continue
            val new = person.username
            if (old == SAVED || isGroup(old) || new.isEmpty() || new == old || new == username || person.publicKey.isNullOrEmpty()) continue
            if (people[new]?.publicKey.let { !it.isNullOrEmpty() && it != person.publicKey }) continue
            if (active == old) continue // tried again when the chat closes
            if (old in busy || Calls.busy && Calls.user == old || messages[old].orEmpty().any { it.id in transfers }) {
                main.removeCallbacks(joinLater)
                main.postDelayed(joinLater, 3_000)
                continue
            }
            if (people[new] == null) people[new] = person
            crypto.deriveSharedKey("online:$new", person.publicKey)
            messages[new] = (messages.remove(old).orEmpty() + messages[new].orEmpty()).distinctBy { it.id }.sortedBy { it.time }
            val there = room(new)
            val whole = (there ?: room.copy(user = new)).copy(
                updated = maxOf(room.updated, there?.updated ?: 0), unread = room.unread + (there?.unread ?: 0), pinned = room.pinned || there?.pinned == true,
                asks = room.asks && there?.asks != false, draft = there?.draft?.ifEmpty { null } ?: room.draft, pinnedId = there?.pinnedId ?: room.pinnedId
            )
            rooms.removeAll { it.user == old || it.user == new }
            rooms.add(whole)
            outbox.replaceAll { item ->
                if (item.envelope.str("to") == old) item.envelope.put("to", new)
                OutboxItem(item.id, if (item.to == old) new else item.to, item.envelope, if (item.chat == old) new else item.chat)
            }
            Walls.move(app, old, new, slot)
            if (isMuted(old)) {
                val until = prefs.getLong("mute_until_$old", 0)
                setMuted(old, false)
                setMuted(new, true)
                if (until > 0) prefs.edit().putLong("mute_until_$new", until).apply()
            }
            nicks[old]?.let { setNick(old, ""); setNick(new, it) }
            if (timer(old) != TTLOption.OFF) { setTimer(new, timer(old)); setTimer(old, TTLOption.OFF) }
            if (isBlocked(old)) { setFlag("blocked", blocked, old, false); setFlag("blocked", blocked, new, true) }
            rooms.filter { isGroup(it.user) }.forEach { memberRenamed(old, new, it.user) }
            people.remove(old) // somebody else may take the name one day
            loadedAt.remove(old)
            notifications.cancel("$slot|$old", 1)
            note(new, "@$old теперь @$new")
            save(now = true)
            pump(new)
        }
    }
    private val joinLater = Runnable { joinRenamed() }

    /** A line of the app itself in the middle of a chat */
    fun note(user: String, text: String) = add(user, OnlineMessage(UUID.randomUUID().toString(), false, "", "note", text, System.currentTimeMillis(), Status.READ))

    /** Written by the caller into both chats */
    fun logCall(user: String, seconds: Double) {
        open(user)
        add(user, outgoing("call", if (seconds > 0) "Звонок" else "Звонок без ответа", 0, null).copy(duration = seconds))
    }

    // Sending

    fun open(user: String) {
        if (rooms.none { it.user == user }) rooms.add(OnlineRoom(user, System.currentTimeMillis()))
        save()
    }

    fun sendText(user: String, text: String, ttl: Int, replyTo: OnlineMessage?, hush: Boolean = false) {
        val clean = text.trim()
        if (clean.isNotEmpty()) add(user, outgoing("text", clean, ttl, replyTo).copy(hush = hush))
    }

    fun sendPhoto(user: String, jpeg: ByteArray, ttl: Int, replyTo: OnlineMessage? = null, caption: String = "", hush: Boolean = false, album: String = "") {
        val msg = outgoing("photo", caption.ifBlank { "Фото" }, ttl, replyTo).copy(hush = hush, album = album)
        storeMedia(msg.id, jpeg) { add(user, msg) }
    }

    fun sendVoice(user: String, clip: VoiceClip, ttl: Int, replyTo: OnlineMessage?) {
        val msg = outgoing("voice", "Голосовое сообщение", ttl, replyTo).copy(duration = clip.duration, wave = clip.wave)
        storeMedia(msg.id, clip.data) { add(user, msg) }
    }

    fun canForward(msg: OnlineMessage) = msg.ttl == 0 && msg.kind != "call" && msg.kind != "note" && (msg.info == null || isHere(msg))

    /** A message found by the search, to be shown when its chat opens */
    var jump by mutableStateOf<Pair<String, String>?>(null)

    fun forward(msg: OnlineMessage, to: String, named: Boolean = true) {
        val copy = msg.copy(
            sender = "", keep = false, votes = emptyMap(), id = UUID.randomUUID().toString(), mine = true, author = my.name.value, time = System.currentTimeMillis(),
            status = Status.SENDING, ttl = 0, replyId = null, replyText = null, edited = false, reactions = emptyMap(),
            forwardedFrom = if (named) msg.forwardedFrom ?: msg.author else null, hush = false
        )
        open(to)
        if (msg.kind == "text" || msg.kind == "sticker" && msg.sticker >= 0 || msg.kind == "poll") return io.execute { main.post { add(to, copy) } } // in one line with the photos, so the order stays
        if (msg.info != null) {
            if (!isHere(msg)) return say("Сначала скачай файл")
            scope.launch {
                val temp = VideoMaker.temp(app)
                val ok = withContext(Dispatchers.IO) { try { mediaFile(msg.id).copyTo(temp); true } catch (_: Exception) { temp.delete(); false } }
                if (ok) store(to, copy.copy(info = msg.info.renewed(), readyAt = 0, lost = false), temp) else say("На телефоне не хватает места")
            }
            return
        }
        io.execute {
            val data = try { mediaFile(msg.id).readBytes() } catch (_: Exception) { return@execute }
            main.post { storeMedia(copy.id, data) { add(to, copy) } }
        }
    }

    fun sendSticker(user: String, index: Int, ttl: Int, replyTo: OnlineMessage?) =
        add(user, outgoing("sticker", title("sticker", null, index), ttl, replyTo).copy(sticker = index))

    fun sendVideo(user: String, uri: Uri, ttl: Int, replyTo: OnlineMessage?) = prepare {
        val small = VideoMaker.compress(app, uri) ?: copy(uri) // some phones cannot compress some videos
        if (small != null) sendClip(user, "video", small, ttl, replyTo)
    }

    fun sendCircle(user: String, file: File, ttl: Int, replyTo: OnlineMessage?) = prepare { sendClip(user, "circle", file, ttl, replyTo) }

    fun sendDocument(user: String, uri: Uri, ttl: Int, replyTo: OnlineMessage?) = prepare {
        val name = withContext(Dispatchers.IO) {
            try {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: Exception) {
                null
            }
        } ?: "Файл"
        val file = copy(uri) ?: return@prepare
        val info = MediaInfo.create(file.length(), name)
        store(user, outgoing("file", info.safeName, ttl, replyTo).copy(info = info), file)
    }

    private fun prepare(work: suspend () -> Unit) {
        val account = username
        preparing++
        scope.launch {
            try { if (account == username) work() } finally { preparing-- }
        }
    }

    fun say(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    /** Null when it is too big or cannot be read; the user is told why. */
    private suspend fun copy(uri: Uri): File? {
        val temp = VideoMaker.temp(app)
        val problem = withContext(Dispatchers.IO) {
            try {
                var size = 0L
                app.contentResolver.openInputStream(uri)!!.use { input ->
                    temp.outputStream().use { out ->
                        val piece = ByteArray(1 shl 16)
                        while (size <= FileBox.LIMIT) {
                            val got = input.read(piece)
                            if (got < 0) break
                            out.write(piece, 0, got)
                            size += got
                        }
                    }
                }
                if (size > FileBox.LIMIT) "Больше 100 МБ, такое пока не отправить" else if (size == 0L) "Файл пустой" else null
            } catch (_: Exception) {
                "Не удалось открыть файл"
            }
        } ?: return temp
        temp.delete()
        say(problem)
        return null
    }

    private suspend fun sendClip(user: String, kind: String, file: File, ttl: Int, replyTo: OnlineMessage?) {
        val clip = withContext(Dispatchers.IO) { VideoMaker.describe(file) }
        if (clip == null || file.length() > FileBox.LIMIT) {
            file.delete()
            return say(if (clip == null) "Не удалось подготовить видео" else "Больше 100 МБ, такое пока не отправить")
        }
        val info = MediaInfo.create(file.length(), "$kind.mp4", clip.w, clip.h)
        store(user, outgoing(kind, title(kind, info, -1), ttl, replyTo).copy(info = info, preview = clip.preview, duration = clip.duration), file)
    }

    private suspend fun store(user: String, msg: OnlineMessage, temp: File) {
        val account = username
        val target = mediaFile(msg.id)
        val ok = withContext(Dispatchers.IO) {
            try {
                if (!temp.renameTo(target)) temp.copyTo(target, overwrite = true)
                true
            } catch (_: Exception) {
                target.delete()
                false
            } finally {
                temp.delete()
            }
        }
        if (!ok) return say("На телефоне не хватает места")
        if (account != username) {
            target.delete()
            return
        }
        add(user, msg)
        upload(user, msg.id)
    }

    // Files

    private fun find(user: String, id: String) = messages[user]?.firstOrNull { it.id == id }

    private fun upload(user: String, id: String) {
        val msg = find(user, id) ?: return
        if (user == SAVED || !msg.mine || msg.status != Status.SENDING || msg.ready || msg.info == null) return
        transfer(user, msg) { token, on, progress -> FileBox.upload(mediaFile(id), msg.info, token, on, progress) }
    }

    fun download(user: String, id: String) {
        val msg = find(user, id) ?: return
        if (msg.info == null || msg.lost || isHere(msg)) return
        transfer(user, msg) { token, on, progress ->
            FileBox.download(msg.info, mediaFile(id), token, on, progress)
            if (on() && !msg.mine && !msg.keep) FileBox.delete(msg.info, token)
        }
    }

    private fun transfer(user: String, msg: OnlineMessage, work: (token: String, on: () -> Boolean, progress: (Float) -> Unit) -> Unit) {
        val id = msg.id
        val token = auth.token ?: return
        if (id in alive) return
        val flag = AtomicBoolean(true)
        val sending = msg.mine && !msg.ready
        alive[id] = flag
        transfers[id] = 0f
        net.execute {
            val error = try {
                work(token, flag::get) { part -> main.post { if (flag.get() && id in transfers) transfers[id] = part } }
                null
            } catch (e: Exception) {
                e
            }
            main.post {
                if (!flag.get()) return@post
                alive.remove(id)
                transfers.remove(id)
                when {
                    error == null -> {
                        change(id, user, null) { it.copy(readyAt = System.currentTimeMillis()) }
                        if (sending) transmit(user, id)
                    }
                    error is FileGone -> change(id, user, null) { it.copy(lost = true) }
                    error is FileRefused || error is java.io.FileNotFoundException -> {
                        if (sending) change(id, user, null) { it.copy(status = Status.FAILED) }
                        say((error as? FileRefused)?.message ?: "Файл не найден на телефоне")
                    }
                    // Without a connection nothing is scheduled: resumeTransfers runs on reconnect
                    relay.isConnected -> main.postDelayed({ if (sending) upload(user, id) else download(user, id) }, 5_000)
                }
            }
        }
    }

    private fun resumeTransfers() {
        messages.toMap().forEach { (user, list) ->
            list.filter { it.info != null }.forEach { if (it.mine) upload(user, it.id) else autoDownload(user, it) }
        }
    }

    private fun autoDownload(user: String, msg: OnlineMessage) {
        if (!msg.ready && !msg.mine && msg.info!!.size <= FileBox.AUTO_LIMIT && Pref.loadsNow) download(user, msg.id)
    }

    private fun forget(msg: OnlineMessage) {
        alive.remove(msg.id)?.set(false)
        transfers.remove(msg.id)
        if (msg.kind in listOf("photo", "voice", "video", "circle", "file", "sticker")) if (!Accounts.othersHave(msg.id, this)) io.execute { mediaFile(msg.id).delete() }
    }

    private fun outgoing(kind: String, text: String, ttl: Int, replyTo: OnlineMessage?) = OnlineMessage(
        id = UUID.randomUUID().toString(), mine = true, author = my.name.value, kind = kind, text = text,
        time = System.currentTimeMillis(), status = Status.SENDING, ttl = ttl,
        replyId = replyTo?.id, replyText = replyTo?.text?.let(Marks::plain)?.take(120)
    )

    private fun storeMedia(id: String, data: ByteArray, then: () -> Unit) {
        val account = username
        io.execute {
            val ok = try { mediaFile(id).writeBytes(data); true } catch (_: Exception) { false }
            main.post { if (ok && account == username) then() }
        }
    }

    private fun add(user: String, new: OnlineMessage) {
        if (new.mine && (refused(user) || silent(user))) {
            mediaFile(new.id).delete()
            return
        }
        val msg = if (user == SAVED) new.copy(status = Status.READ, readyAt = new.time) else if (new.mine && isGroup(user)) new.copy(topic = topic(user)) else new
        messages[user] = messages[user].orEmpty() + msg
        editRoom(user) { it.copy(updated = msg.time, asks = it.asks && !msg.mine) } // an answer lets the person in
        save()
        if (msg.mine) transmit(user, msg.id)
    }

    private fun transmit(user: String, id: String) {
        if (isGroup(user)) find(user, id)?.let { sendToGroup(user, it) } else pump(user)
    }

    fun retry(user: String, msg: OnlineMessage) {
        if (refused(user)) return
        loadedAt.remove(user)
        // The server may have dropped the old copy of a file, so send a new one
        change(msg.id, user, null) { it.copy(status = Status.SENDING, info = it.info?.renewed(), readyAt = 0) }
        transmit(user, msg.id)
        upload(user, msg.id)
    }

    /**
     * Sends what waits for this person, strictly one by one, so the order never changes.
     * Ids stay the same on a retry, so the server keeps a single copy.
     */
    private fun pump(user: String) {
        if (user in busy || user == SAVED || isGroup(user)) return
        if (isBlocked(user)) { // what waited for a blocked person is not sent; groups go on, and so does deleting
            messages[user]?.filter { it.mine && it.status == Status.SENDING }?.forEach { m -> change(m.id, user, null) { it.copy(status = Status.FAILED) } }
            outbox.removeAll { it.to == user && !it.envelope.has("g") && it.envelope.optString("k") != "del" }
        }
        val msg = messages[user]?.firstOrNull { it.mine && it.status == Status.SENDING && it.ready }
        val item = if (msg == null) outbox.firstOrNull { it.to == user } else null
        val id = msg?.id ?: item?.id ?: return
        val account = username
        busy.add(user)

        fun next() {
            busy.remove(user)
            pump(user)
        }
        fun drop() {
            if (msg != null) change(id, user, null) { it.copy(status = Status.FAILED) }
            outbox.removeAll { it.id == id && it.to == user }
            val chat = item?.chat
            if (chat != null && outbox.none { it.id == id } && find(chat, id)?.status == Status.SENDING) change(id, chat, null) { it.copy(status = Status.FAILED) }
            save()
            next()
        }
        fun later() {
            busy.remove(user)
            if (relay.isConnected) main.postDelayed({ if (account == username) pump(user) }, 5_000)
        }

        withPeer(user) { ready, reached ->
            if (!ready) return@withPeer if (reached) drop() else later()
            val proto = people[user]?.proto ?: 1
            val source = item?.chat?.let { find(it, item.envelope.optString("mid")) }
            val shared = item?.chat?.let { sharesFile(it) } ?: sharesFile(user)
            io.execute {
                val payload = try {
                    when {
                        msg != null -> payload(msg, user, proto, shared)
                        item!!.chat != null && source == null -> null // deleted meanwhile
                        proto >= (if (item.envelope.has("g")) 3 else 2) -> seal(if (source == null) item.envelope else envelope(source, shared).apply {
                            item.envelope.str("g")?.let { put("g", it) }
                            item.envelope.str("to")?.let { put("to", it).put("mid", source.id) }
                        }, user)
                        else -> null // an old app would show it as gibberish
                    }
                } catch (_: Exception) {
                    null
                }
                main.post {
                    if (account != username) return@post
                    if (payload == null) return@post drop()
                    relay.sendMessage(id, user, payload, msg != null || item?.chat != null && user != username) { result ->
                        if (account != username) return@sendMessage
                        when (result) {
                            SendResult.STORED -> {
                                raise(listOf(id), Status.SENT, item?.chat ?: user)
                                outbox.removeAll { it.id == id && it.to == user }
                                if (msg != null) copyToMine(user, msg)
                                save()
                                next()
                            }
                            SendResult.REJECTED -> drop()
                            SendResult.OFFLINE -> later()
                        }
                    }
                }
            }
        }
    }

    /** Somebody else still has to download it, so nobody may delete it from the server */
    private fun sharesFile(chat: String) = deviceCount > 1 || isGroup(chat)

    // versions before 6.2 show the text
    private fun plainText(m: OnlineMessage) = when {
        m.kind == "call" -> if (m.duration > 0) "Звонок" else "Пропущенный звонок"
        m.info != null || m.kind == "sticker" || m.kind == "poll" -> if (m.kind == "poll") m.text else "${m.text}. Обнови Pulse, чтобы открыть"
        else -> m.text
    }

    private fun payload(m: OnlineMessage, user: String, proto: Int, shared: Boolean): String? {
        if (proto < 2) { // apps before 6.0 only understand these three formats
            val prefix = when (m.kind) { "photo" -> "E2E_PHOTO:"; "voice" -> "E2E_VOICE:"; else -> "E2E:" }
            val data = if (m.kind == "photo" || m.kind == "voice") mediaFile(m.id).readBytes() else plainText(m).toByteArray()
            return crypto.encryptOnline(data, "online:$user")?.let { prefix + b64(it) }
        }
        return seal(envelope(m, shared), user)
    }

    private fun envelope(m: OnlineMessage, shared: Boolean): JSONObject {
        val own = m.kind == "sticker" && m.sticker < 0
        val data = if (m.kind == "photo" || m.kind == "voice" || own) mediaFile(m.id).readBytes() else null
        val env = JSONObject().put("k", m.kind)
        if (data != null) env.put("d", b64(data))
        if (data == null || own) env.put("x", plainText(m))
        if (m.kind == "photo") env.putOpt("x", m.caption)
        if (m.info != null) env.put("f", m.info.json()).putOpt("th", m.preview).put("dur", m.duration)
        if (m.info != null && shared) env.put("kp", 1)
        if (m.kind == "call") env.put("dur", m.duration)
        if (m.kind == "poll") env.put("o", JSONArray(m.options))
        if (m.kind == "sticker") env.put("s", m.sticker)
        if (m.kind == "voice") env.put("dur", m.duration).put("w", JSONArray(m.wave))
        if (m.ttl > 0) env.put("ttl", m.ttl)
        env.putOpt("r", m.replyId).putOpt("rt", m.replyText).putOpt("fwd", m.forwardedFrom)
        if (m.hush) env.put("q", 1)
        if (m.album.isNotEmpty()) env.put("al", m.album)
        if (m.topic.isNotEmpty()) env.put("tc", m.topic)
        return env
    }

    private fun seal(env: JSONObject, user: String): String? =
        crypto.encryptOnline(env.toString().toByteArray(), "online:$user")?.let { "E2E2:" + b64(it) }

    private fun b64(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)

    private fun control(user: String, env: JSONObject) {
        if (user == SAVED || isBlocked(user) && env.optString("k") != "del") return // no read marks for a blocked person either
        val group = isGroup(user)
        if (group) env.put("g", user.drop(1))
        (if (group) peers(user) else listOf(user)).forEach { queue(it, env) }
        if (deviceCount > 1) queue(username, JSONObject(env.toString()).put("to", user))
        save()
        outbox.map { it.to }.toSet().forEach(::pump)
    }

    private fun queue(to: String, env: JSONObject, id: String = UUID.randomUUID().toString(), chat: String? = null) {
        outbox.add(OutboxItem(id, to, env, chat))
    }

    /** What I write here also appears on my other devices, sealed with my own key */
    private fun copyToMine(user: String, msg: OnlineMessage) {
        if (deviceCount < 2 || msg.ttl in 1..59) return
        queue(username, JSONObject().put("to", user).put("mid", msg.id), chat = user)
        pump(username)
    }

    // Groups

    fun peers(key: String): List<String> = room(key)?.takeIf { !it.left }?.members.orEmpty().filter { it != username }
    fun isAdmin(key: String) = room(key)?.let { !it.left && username in it.admins } == true

    private fun setGone(key: String, on: Boolean) {
        prefs.edit().putStringSet("gone_groups_$username", if (on) gone + key else gone - key).apply()
    }

    private fun sendToGroup(key: String, msg: OnlineMessage) {
        if (!msg.mine || !msg.ready || outbox.any { it.id == msg.id }) return
        val people = peers(key)
        if (room(key)?.left != false) return change(msg.id, key, true) { it.copy(status = Status.FAILED) }
        if (people.isEmpty()) raise(listOf(msg.id), Status.SENT, key)
        people.forEach { queue(it, JSONObject().put("g", key.drop(1)).put("mid", msg.id), msg.id, key) }
        copyToMine(key, msg)
        save()
        people.forEach(::pump)
    }

    fun createGroup(title: String, people: List<String>): String {
        val key = "#" + UUID.randomUUID().toString()
        rooms.add(OnlineRoom(key, System.currentTimeMillis(), title = title, members = listOf(username) + people, admins = listOf(username)))
        note(key, "Группа создана")
        sendState(key)
        return key
    }

    /** Changes the group here and tells everybody, also those who are no longer in it */
    fun changeGroup(key: String, edit: (OnlineRoom) -> OnlineRoom) {
        val old = room(key) ?: return
        if (!isAdmin(key)) return
        val new = edit(old).let { r -> r.copy(admins = r.admins.filter { it in r.members }) }
        editRoom(key) { new }
        noteChange(old, new)
        sendState(key, old.members - new.members.toSet())
    }

    private fun sendState(key: String, gone: List<String> = emptyList()) {
        val room = room(key) ?: return
        val state = JSONObject().put("k", "group").put("x", room.title).put("g", key.drop(1)).put("m", JSONArray(room.members)).put("a", JSONArray(room.admins))
            .put("ab", room.about).put("ph", room.photo ?: "").put("rg", room.rights).put("sl", room.slow).put("tp", topicsJson(room.topics)).put("lk", room.link).put("lu", room.linkUntil)
        gone.forEach { queue(it, state) }
        control(key, state)
    }

    fun leaveGroup(key: String) {
        if (room(key)?.left == false) {
            control(key, JSONObject().put("k", "leave"))
            editRoom(key) { it.copy(left = true) }
            note(key, "Ты больше не в группе")
        }
        setGone(key, true)
        save()
    }

    private fun applyGroup(env: JSONObject, key: String, from: String, own: Boolean) {
        val members = env.texts("m").map(OnlineRelayManager::clean).filter(nameRule::matches).distinct().take(100)
        val admins = env.texts("a").filter { it in members }
        val title = (env.str("x") ?: "").trim().take(60)
        if (members.isEmpty() || admins.isEmpty() || title.isEmpty()) return
        val inside = username in members
        val old = room(key)
        if (old != null) {
            if (!own && from !in old.admins) return
            val new = settings(old.copy(title = title, members = members, admins = admins, left = !inside, requests = old.requests - members.toSet()), env)
            editRoom(key) { new }
            if (inside) setGone(key, false)
            if (old.left && inside) note(key, "Ты снова в группе") else if (!old.left && !inside) note(key, "Тебя убрали из группы") else noteChange(old, new)
        } else {
            if (!inside || !own && from !in admins) return
            if (!own && key !in awaited && Pref.text(Pref.ADDS, slot) == "chats" && messages[from].orEmpty().none { it.mine }) return setGone(key, true)
            setGone(key, false)
            val asked = key in awaited
            prefs.edit().putStringSet("awaited_groups_$username", awaited - key).apply()
            rooms.add(settings(OnlineRoom(key, System.currentTimeMillis(), title = title, members = members, admins = admins), env))
            note(key, if (own) "Группа создана" else if (asked) "Тебя приняли в группу" else "${name(from)} добавляет тебя в группу")
            if (!own) notify(key, title, "Тебя добавили в группу")
        }
        members.filter { it != username && it !in people }.forEach { withPeer(it) }
        // Messages that overtook the invitation wait on the server until the next connection
        if (held.remove(key)) main.post { relay.connect() }
    }

    private fun memberLeft(user: String, key: String) {
        val room = room(key) ?: return
        if (user !in room.members) return
        val members = room.members - user
        // Everybody comes to the same answer without asking
        val admins = (room.admins - user).ifEmpty { members.sorted().take(1) }
        editRoom(key) { it.copy(members = members, admins = admins) }
        note(key, "${name(user)} больше не в группе")
    }

    /** A new name is believed only when the encryption key stayed the same */
    private fun memberRenamed(old: String, new: String, key: String) {
        val room = room(key) ?: return
        val known = people[old]?.publicKey
        if (old !in room.members || new in room.members || known.isNullOrEmpty() || known != people[new]?.publicKey) return
        editRoom(key) { r -> r.copy(members = r.members.map { if (it == old) new else it }, admins = r.admins.map { if (it == old) new else it }) }
        note(key, "@$old теперь @$new")
    }

    private fun tellGroups(old: String) = rooms.filter { isGroup(it.user) && !it.left }.forEach { room ->
        editRoom(room.user) { r -> r.copy(members = r.members.map { if (it == old) username else it }, admins = r.admins.map { if (it == old) username else it }) }
        control(room.user, JSONObject().put("k", "renamed").put("x", old))
    }

    private fun noteChange(old: OnlineRoom, new: OnlineRoom) {
        if (old.title != new.title) note(new.user, "Новое название: ${new.title}")
        if (old.photo != new.photo) note(new.user, if (new.photo == null) "Фото группы убрано" else "Новое фото группы")
        if (old.about != new.about) note(new.user, if (new.about.isEmpty()) "Описание группы убрано" else "Новое описание группы")
        if (old.slow != new.slow) note(new.user, if (new.slow == 0) "Медленный режим выключен" else "Медленный режим: одно сообщение в ${slowText(new.slow)}")
        if ((old.rights xor new.rights) and Rights.WRITE != 0) note(new.user, if (new.rights and Rights.WRITE != 0) "Писать могут все" else "Писать могут только админы")
        val came = new.members - old.members.toSet()
        val gone = old.members - new.members.toSet()
        if (came.isNotEmpty()) note(new.user, "В группе теперь ${came.joinToString(transform = ::name)}")
        if (gone.isNotEmpty()) note(new.user, "Больше не в группе: ${gone.joinToString(transform = ::name)}")
    }

    // Rights, topics and the invitation. Admins may do everything, also in versions before 7.1

    private fun topicsJson(list: List<Topic>) = JSONArray(list.map { "${it.id}|${it.title}" })
    private fun topicsFrom(list: List<String>) = list.filter { '|' in it }.map { Topic(it.substringBefore('|').take(40), it.substringAfter('|').trim().take(40)) }
        .filter { it.id.isNotEmpty() && it.title.isNotEmpty() }.distinctBy { it.id }.take(TOPIC_LIMIT)

    /** An admin with an older version does not send these, then they stay */
    private fun settings(room: OnlineRoom, env: JSONObject) = room.copy(
        about = if (env.has("ab")) env.optString("ab").trim().take(300) else room.about,
        photo = if (env.has("ph")) env.str("ph")?.takeIf { it.length in 1..PHOTO_LIMIT } else room.photo,
        rights = if (env.has("rg")) env.optInt("rg") and 15 else room.rights,
        slow = if (env.has("sl")) env.optInt("sl").takeIf { it in slowSteps } ?: 0 else room.slow,
        topics = if (env.has("tp")) topicsFrom(env.texts("tp")) else room.topics,
        link = if (env.has("lk")) env.optString("lk").take(64) else room.link,
        linkUntil = if (env.has("lu")) env.optLong("lu") else room.linkUntil
    )

    fun may(key: String, right: Int, user: String = username) = room(key)?.let { !it.left && (user in it.admins || user in it.members && it.rights and right != 0) } == true
    fun slowText(seconds: Int) = if (seconds < 60) "$seconds с" else "${seconds / 60} мин"

    /** Seconds until I may write to this group again */
    fun wait(key: String, now: Long = System.currentTimeMillis()): Int {
        val room = room(key) ?: return 0
        if (room.slow == 0 || username in room.admins) return 0
        val last = messages[key].orEmpty().lastOrNull { it.mine && it.kind != "note" && it.kind != "call" }?.time ?: return 0
        return ((last + room.slow * 1000L - now + 999) / 1000).toInt().coerceIn(0, room.slow)
    }

    private fun silent(key: String): Boolean {
        if (!isGroup(key)) return false
        if (!may(key, Rights.WRITE)) { say("Писать могут только админы"); return true }
        // The photos of one album and what is sent together go out at once
        val left = wait(key)
        if (left > 0 && messages[key].orEmpty().last { it.mine && it.kind != "note" }.time < System.currentTimeMillis() - 1500) { say("Медленный режим: подожди $left с"); return true }
        return false
    }

    private val openTopics = mutableStateMapOf<String, String>()
    /** The topic that is open in a group, empty for everything */
    fun topic(key: String) = openTopics[key]?.takeIf { id -> room(key)?.topics?.any { it.id == id } == true } ?: ""
    fun openTopic(key: String, id: String) { openTopics[key] = id }

    /** People may be allowed to add others: the phone of an admin does it for them */
    fun addPeople(key: String, people: List<String>) {
        if (isAdmin(key)) return changeGroup(key) { it.copy(members = (it.members + people).distinct().take(GROUP_LIMIT)) }
        if (!may(key, Rights.ADD)) return
        room(key)!!.admins.forEach { queue(it, JSONObject().put("k", "add").put("g", key.drop(1)).put("m", JSONArray(people))) }
        save()
        room(key)!!.admins.forEach(::pump)
        say("Люди появятся в группе, когда админ будет в сети")
    }

    fun newLink(key: String) = changeGroup(key) { it.copy(link = UUID.randomUUID().toString().replace("-", ""), linkUntil = System.currentTimeMillis() + LINK_DAYS * 86_400_000L) }
    fun endLink(key: String) = changeGroup(key) { it.copy(link = "", linkUntil = 0) }
    /** The part after "#" never reaches the server */
    fun linkOf(key: String): String? {
        val room = room(key)?.takeIf { it.link.isNotEmpty() && it.linkUntil > System.currentTimeMillis() } ?: return null
        val admin = if (username in room.admins) username else room.admins.first()
        val text = JSONObject().put("g", key.drop(1)).put("t", room.title).put("u", admin).put("k", room.link).put("e", room.linkUntil).toString()
        return LINK + Base64.encodeToString(text.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    class Invitation(val key: String, val title: String, val admin: String, val secret: String, val until: Long)
    fun invitation(link: String): Invitation? = try {
        val o = JSONObject(String(Base64.decode(link.substringAfter("join=", "").trim(), Base64.URL_SAFE)))
        Invitation("#" + o.getString("g"), o.getString("t").trim().take(60), OnlineRelayManager.clean(o.getString("u")), o.getString("k").take(64), o.optLong("e"))
            .takeIf { groupRule.matches(it.key) && nameRule.matches(it.admin) && it.title.isNotEmpty() && it.secret.isNotEmpty() }
    } catch (_: Exception) { null }

    private val awaited: Set<String> get() = prefs.getStringSet("awaited_groups_$username", null).orEmpty()
    fun ask(invitation: Invitation) {
        prefs.edit().putStringSet("awaited_groups_$username", awaited + invitation.key).apply()
        queue(invitation.admin, JSONObject().put("k", "join").put("g", invitation.key.drop(1)).put("x", invitation.secret))
        save()
        pump(invitation.admin)
    }

    private fun wantsIn(key: String, from: String, secret: String) {
        val room = room(key) ?: return
        if (!isAdmin(key) || room.link.isEmpty() || secret != room.link || room.linkUntil < System.currentTimeMillis()) return
        if (from in room.members) return sendState(key) // the answer got lost
        if (from in room.requests || room.requests.size >= 50) return
        editRoom(key) { it.copy(requests = it.requests + from) }
        withPeer(from)
        notify(key, room.title, "${name(from)} хочет в группу")
    }

    fun decide(key: String, user: String, yes: Boolean) {
        val free = (room(key)?.members?.size ?: return) < GROUP_LIMIT
        if (yes && !free) return say("В группе уже $GROUP_LIMIT человек")
        editRoom(key) { it.copy(requests = it.requests - user) }
        if (yes) changeGroup(key) { it.copy(members = (it.members + user).distinct()) }
        save()
    }

    // Polls and pins

    fun sendPoll(user: String, question: String, options: List<String>) = add(user, outgoing("poll", question, 0, null).copy(options = options))

    fun vote(user: String, msg: OnlineMessage, choice: Int) {
        if (refused(user)) return
        val next = if (msg.votes["me"] == choice) -1 else choice
        change(msg.id, user, null) { it.copy(votes = if (next < 0) it.votes - "me" else it.votes + ("me" to next)) }
        control(user, JSONObject().put("k", "vote").put("r", msg.id).put("s", next))
    }

    fun pin(user: String, msg: OnlineMessage?) {
        if (refused(user)) return
        if (isGroup(user) && !may(user, Rights.PIN)) return say("Закреплять могут только админы")
        editRoom(user) { it.copy(pinnedId = msg?.id) }
        control(user, JSONObject().put("k", "pin").putOpt("r", msg?.id))
        save()
    }

    // Receiving

    private fun receive(id: String, from: String, body: String) {
        if (id in handled || isBlocked(from)) return relay.acknowledge(id)
        if (!processing.add(id)) return
        val account = username
        val kind = body.substringBefore(':', "")
        val cipher = try { Base64.decode(body.substringAfter(':'), Base64.DEFAULT) } catch (_: Exception) { null }
        if (!kind.startsWith("E2E") || cipher == null) {
            return accept(id, from, JSONObject().put("k", "text").put("x", "⚠️ Без шифрования: $body"), 0.0)
        }

        fun attempt(last: Boolean) {
            withPeer(from, refresh = last) { ready, reached ->
                if (isBlocked(from)) { // the key has shown who it is
                    processing.remove(id)
                    return@withPeer relay.acknowledge(id)
                }
                if (last && !reached) {
                    processing.remove(id) // offline: not confirmed, so the server sends it again
                    return@withPeer
                }
                io.execute {
                    var length = 0.0
                    val plain = if (ready) crypto.decryptOnline(cipher, "online:$from") else null
                    val env = plain?.let { open(kind, it) }
                    val ok = env == null || try {
                        env.remove("own")
                        env.str("d")?.let { data ->
                            // A copy from my other device is stored under the id of the original
                            val file = mediaFile(if (from == username) env.str("mid") ?: id else id)
                            file.writeBytes(Base64.decode(data, Base64.DEFAULT))
                            if (env.optString("k") == "voice" && !env.has("dur")) length = voiceLength(file)
                            env.remove("d")
                            if (env.optString("k") == "sticker") { if (StickerArt.isSafe(file)) env.put("own", true) else file.delete() }
                        }
                        true
                    } catch (_: java.io.IOException) {
                        false // no space: leave it on the server
                    } catch (_: Exception) {
                        true
                    }
                    main.post {
                        if (account != username) return@post
                        when {
                            !ok -> processing.remove(id)
                            env != null -> accept(id, from, env, length)
                            // The person may have a new key (new phone or reinstall): load it once more
                            !last && plain == null -> attempt(true)
                            plain == null -> accept(id, from, JSONObject().put("k", "text").put("x", "Не удалось расшифровать сообщение"), 0.0)
                            else -> accept(id, from, JSONObject().put("k", "text").put("x", NEW_VERSION), 0.0)
                        }
                    }
                }
            }
        }
        attempt(false)
    }

    private fun open(kind: String, plain: ByteArray): JSONObject? = when (kind) {
        "E2E" -> JSONObject().put("k", "text").put("x", String(plain))
        "E2E_VOICE" -> JSONObject().put("k", "voice").put("d", b64(plain))
        "E2E_PHOTO" -> JSONObject().put("k", "photo").put("d", b64(plain))
        "E2E2" -> try { JSONObject(String(plain)) } catch (_: Exception) { null }
        else -> null
    }

    private fun voiceLength(file: File): Double {
        val meta = MediaMetadataRetriever()
        return try {
            meta.setDataSource(file.path)
            (meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            meta.release()
        }
    }

    private fun accept(id: String, from: String, env: JSONObject, length: Double) {
        val ref = env.str("r")
        val own = from == username // written on another device of mine
        val key = (if (own) env.str("to") else env.str("g")?.let { "#$it" } ?: from) ?: return finish(id)
        val group = isGroup(key)
        val what = env.optString("k")
        if (group && !groupRule.matches(key)) return finish(id)
        val room = if (group) room(key) else null
        if (group && !own && what == "join") {
            wantsIn(key, from, env.str("x") ?: "")
            return finish(id)
        }
        if (group && what != "group") {
            if (room == null) {
                if (key in gone || own || what == "leave") return finish(id)
                held.add(key) // the invitation is still on its way: the server sends this again later
                processing.remove(id)
                mediaFile(id).delete()
                return
            }
            if (!own && what != "renamed" && what != "leave" && (room.left || from !in room.members)) return finish(id)
            if (!own && what == "pin" && !may(key, Rights.PIN, from)) return finish(id)
            if (!own && what in newKinds && !may(key, Rights.WRITE, from)) {
                mediaFile(id).delete()
                return finish(id)
            }
        }
        /** Only the author changes a message */
        fun written(): OnlineMessage? = ref?.let { find(key, it) }?.takeIf { if (own) it.mine else !it.mine && (!group || it.sender == from) }
        val who = if (own) "me" else from
        when (val kind = what) {
            "read" -> if (own) editRoom(key) { it.copy(unread = 0) } else {
                val ids = env.texts("ids").toSet()
                raise(ids.toList(), Status.READ, key)
                if (group) messages[key] = messages[key].orEmpty().map { if (it.mine && it.id in ids && from !in it.seen) it.copy(seen = it.seen + (from to System.currentTimeMillis())) else it }
            }
            "edit" -> env.str("x")?.let { text -> written()?.let { m -> change(m.id, key, null) { it.copy(text = text, edited = true) } } }
            "del" -> if (written() != null || ref != null && (own || group && from in room!!.admins)) remove(ref!!, key, null)
            "react" -> { env.str("x")?.let { if (ref != null) Reacted.now(ref, who, it) }; change(ref, key, null) { it.copy(reactions = merged(it.reactions, who, env.str("x"))) } }
            "vote" -> change(ref, key, null) { it.copy(votes = env.optInt("s", -1).let { s -> if (s in it.options.indices) it.votes + (who to s) else it.votes - who }) }
            "pin" -> editRoom(key) { it.copy(pinnedId = ref) }
            "clear" -> if (!group) clear(key)
            "group" -> if (group) applyGroup(env, key, from, own)
            "add" -> if (group && !own && isAdmin(key) && may(key, Rights.ADD, from)) addPeople(key, env.texts("m").map(OnlineRelayManager::clean).filter(nameRule::matches))
            "leave" -> if (group) { if (own) editRoom(key) { it.copy(left = true) } else memberLeft(from, key) }
            "renamed" -> if (group) env.str("x")?.let { memberRenamed(it, from, key) }
            else -> {
                typing.remove(from)
                val info = if (kind in fileKinds) env.optJSONObject("f")?.let(MediaInfo::from)?.takeIf { it.isValid } else null
                val sticker = if (kind == "sticker") env.optInt("s", -1) else -1
                val options = if (kind == "poll") env.texts("o").take(10).map { it.take(100) } else emptyList()
                val known = kind == "call" || options.size >= 2 || kind == "text" || kind == "photo" || kind == "voice" || info != null || sticker in Sticker.all.indices || kind == "sticker" && env.optBoolean("own")
                if (!group && room(key) == null) {
                    open(key)
                    if (!own && Pref.text(Pref.STRANGERS, slot) == "ask") editRoom(key) { it.copy(asks = true) }
                    main.post(::findRenamed)
                }
                val msg = OnlineMessage(
                    id = if (own) env.str("mid") ?: id else id, mine = own, author = if (own) my.name.value else people[from]?.name ?: "@$from", sender = from, keep = group || own || env.optInt("kp") == 1, options = options, kind = if (known) kind else "text",
                    text = when (kind) {
                        "photo" -> env.str("x")?.ifBlank { null } ?: "Фото"
                        "voice" -> "Голосовое сообщение"
                        "text" -> env.optString("x")
                        "call" -> if (env.optDouble("dur", 0.0) > 0) "Звонок" else if (own) "Звонок без ответа" else "Пропущенный звонок"
                        "poll" -> (env.str("x") ?: "").removeSuffix(". Обнови Pulse, чтобы открыть").take(300) // older iPhones added it
                        else -> if (known) title(kind, info, sticker) else env.str("x") ?: NEW_VERSION
                    },
                    time = System.currentTimeMillis(), status = if (own) Status.SENT else Status.DELIVERED, ttl = maxOf(0, env.optInt("ttl")),
                    replyId = ref, replyText = env.str("rt"), forwardedFrom = env.str("fwd"), hush = env.optInt("q") == 1, topic = if (group) (env.str("tc") ?: "").take(40) else "", album = if (kind == "photo") (env.str("al") ?: "").take(40) else "",
                    duration = env.optDouble("dur", length),
                    wave = env.optJSONArray("w")?.let { w -> List(minOf(w.length(), 32)) { w.optInt(it).coerceIn(0, 100) } } ?: emptyList(),
                    info = info, preview = if (info != null) env.str("th") else null, sticker = if (sticker in Sticker.all.indices) sticker else -1
                )
                if (find(key, msg.id) == null) {
                    messages[key] = messages[key].orEmpty() + msg
                    editRoom(key) { it.copy(updated = msg.time) }
                    if (info != null) autoDownload(key, msg)
                    if (!own) announce(key, group, msg)
                }
            }
        }
        finish(id)
    }

    private fun announce(key: String, group: Boolean, msg: OnlineMessage) {
        if (foreground && active == key) return sendRead(key, listOf(msg))
        if (room(key)?.asks == true) return editRoom(key) { it.copy(unread = it.unread + 1) } // quietly
        editRoom(key) { it.copy(unread = it.unread + 1, archived = it.archived && isMuted(key)) }
        val calledMe = group && msg.kind == "text" && Regex("@" + Regex.escape(username) + "(?![a-z0-9_])").containsMatchIn(msg.text.lowercase())
        if (!isMuted(key) || calledMe) notify(key, if (group) "${if (msg.mine) msg.author else name(msg.sender)} в «${name(key)}»" else name(key), msg.text, msg.hush)
    }

    /** In a group only the author learns that the message was read */
    private fun sendRead(key: String, list: List<OnlineMessage>) {
        if (room(key)?.asks == true) return // a stranger does not learn that the message was seen
        if (!isGroup(key)) return control(key, JSONObject().put("k", "read").put("ids", JSONArray(list.map { it.id })))
        val inside = peers(key)
        list.groupBy { it.sender }.filterKeys { it in inside }.forEach { (author, own) ->
            queue(author, JSONObject().put("k", "read").put("ids", JSONArray(own.map { it.id })).put("g", key.drop(1)))
            pump(author)
        }
        if (deviceCount > 1) {
            queue(username, JSONObject().put("k", "read").put("to", key))
            pump(username)
        }
        save()
    }

    private fun finish(id: String) {
        handled.add(id)
        // Confirm only after the message is safely on disk
        save(now = true) { saved ->
            processing.remove(id)
            if (saved) relay.acknowledge(id) else handled.remove(id)
        }
    }

    private fun notify(user: String, title: String, text: String, hush: Boolean = false) {
        val intent = Intent(app, MainActivity::class.java).putExtra("chat", user).putExtra("slot", slot).setAction("chat:$slot:$user")
        val tap = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val shown = if (Pref.on(Pref.PREVIEW)) Marks.plain(text) else "Новое сообщение"
        // The last unread ones together, not only the newest
        val lines = messages[user].orEmpty().takeLast(room(user)?.unread?.coerceIn(1, 6) ?: 1).filter { !it.mine && it.kind != "note" }
        val style = NotificationCompat.InboxStyle()
        if (Pref.on(Pref.PREVIEW) && lines.size > 1) lines.forEach { style.addLine(if (isGroup(user)) "${name(it.sender)}: ${Marks.plain(it.text)}" else Marks.plain(it.text)) } else style.addLine(shown)
        fun act(what: String, flag: Int) = PendingIntent.getBroadcast(
            app, 0, Intent(app, NoteReceiver::class.java).setAction("$what:$slot:$user").putExtra("chat", user).putExtra("slot", slot), PendingIntent.FLAG_UPDATE_CURRENT or (if (flag == 0) PendingIntent.FLAG_IMMUTABLE else flag)
        )
        // The typed text comes back inside the intent, so this one has to be mutable. It names our own receiver
        val replyAction = NotificationCompat.Action.Builder(0, "Ответить", act("reply", if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT))
            .addRemoteInput(androidx.core.app.RemoteInput.Builder("text").setLabel("Сообщение").build()).setAuthenticationRequired(true).build()
        val note = NotificationCompat.Builder(app, if (my.sound.value && !hush) "pulse_messages" else "pulse_silent")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setColor(tone(user).argb)
            .setContentTitle(title)
            .setSubText(if (Accounts.list.size > 1) "@$username" else null)
            .setContentText(shown)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setStyle(style)
            .addAction(replyAction)
            .addAction(0, "Прочитано", act("read", 0))
            .build()
        try {
            notifications.notify("$slot|$user", 1, note)
        } catch (_: SecurityException) {
        }
    }

    // Chat actions

    fun markRead(user: String) {
        notifications.cancel("$slot|$user", 1)
        val count = rooms.firstOrNull { it.user == user }?.unread ?: 0
        if (count == 0) return
        editRoom(user) { it.copy(unread = 0) }
        messages[user].orEmpty().filter { !it.mine && it.kind != "note" }.takeLast(count).ifEmpty { null }?.let { sendRead(user, it) }
        save()
    }

    fun edit(user: String, msg: OnlineMessage, text: String) {
        if (refused(user)) return
        val clean = text.trim()
        if (clean.isEmpty() || clean == msg.text) return
        change(msg.id, user, true) { it.copy(text = clean, edited = true) }
        control(user, JSONObject().put("k", "edit").put("x", clean).put("r", msg.id))
    }

    fun delete(user: String, msg: OnlineMessage, forBoth: Boolean) {
        remove(msg.id, user, null)
        if (!forBoth || !msg.mine && !isAdmin(user)) return
        control(user, JSONObject().put("k", "del").put("r", msg.id))
        val token = auth.token
        if (msg.info != null && token != null) net.execute { FileBox.delete(msg.info, token) }
    }

    fun react(user: String, msg: OnlineMessage, emoji: String) {
        if (refused(user)) return
        val next = if (msg.reactions["me"] == emoji) "" else emoji
        Reacted.now(msg.id, "me", next)
        change(msg.id, user, null) { it.copy(reactions = merged(it.reactions, "me", next)) }
        control(user, JSONObject().put("k", "react").put("x", next).put("r", msg.id))
    }

    fun letIn(user: String) {
        editRoom(user) { it.copy(asks = false) }
        save()
    }

    /** An archived chat comes back with the next message, unless it is muted */
    fun archive(user: String, on: Boolean) {
        editRoom(user) { it.copy(archived = on, pinned = it.pinned && !on) }
        save()
    }

    fun markUnread(user: String) {
        editRoom(user) { it.copy(unread = maxOf(1, it.unread)) }
        save()
    }

    fun togglePin(user: String) {
        editRoom(user) { it.copy(pinned = !it.pinned) }
        save()
    }

    fun setDraft(user: String, text: String) {
        editRoom(user) { it.copy(draft = if (text.isBlank()) "" else text) }
        save()
    }

    /** [forBoth]: also on the phone of the other person */
    fun clear(user: String, forBoth: Boolean) {
        clear(user)
        if (forBoth && user != SAVED && !isGroup(user)) control(user, JSONObject().put("k", "clear"))
    }

    /** What the files of each chat take on this phone, the largest first */
    fun sizes(done: (List<Pair<String, Long>>) -> Unit) {
        val all = messages.mapValues { (_, list) -> list.map { it.id } }
        io.execute {
            val sums = all.map { (user, ids) -> user to ids.sumOf { mediaFile(it).length() } }.filter { it.second > 0 }.sortedByDescending { it.second }
            main.post { done(sums) }
        }
    }

    /** Videos, circles and files that came from the server. They can be loaded again while the server keeps them */
    fun dropFiles(user: String, done: () -> Unit) {
        val ids = messages[user].orEmpty().filter { it.info != null && it.ready && it.status != Status.SENDING }.map { it.id }
        io.execute { ids.forEach { mediaFile(it).delete() }; main.post { save(); done() } }
    }

    /** What another app gave to Pulse */
    fun share(user: String, text: String, uris: List<Uri>) {
        if (refused(user)) return
        open(user)
        if (text.isNotBlank()) sendText(user, text, 0, null)
        uris.forEach { uri ->
            val type = app.contentResolver.getType(uri) ?: ""
            when {
                type.startsWith("image/") -> prepare { Pictures.forMessage(app, uri)?.let { sendPhoto(user, it, 0) } ?: say("Не удалось открыть фото") }
                type.startsWith("video/") -> sendVideo(user, uri, 0, null)
                else -> sendDocument(user, uri, 0, null)
            }
        }
    }

    fun clear(user: String) {
        messages[user]?.forEach(::forget)
        messages.remove(user)
        editRoom(user) { it.copy(unread = 0) }
        save()
    }

    fun deleteRoom(user: String) {
        if (isGroup(user)) leaveGroup(user)
        clear(user)
        rooms.removeAll { it.user == user }
        ensureSaved()
        notifications.cancel("$slot|$user", 1)
        save()
    }

    private fun merged(old: Map<String, String>, who: String, emoji: String?) =
        if (emoji.isNullOrEmpty()) old - who else old + (who to emoji.take(12))

    private fun editRoom(user: String, change: (OnlineRoom) -> OnlineRoom) {
        val i = rooms.indexOfFirst { it.user == user }
        if (i >= 0) rooms[i] = change(rooms[i])
    }

    private fun change(id: String?, user: String, mine: Boolean?, edit: (OnlineMessage) -> OnlineMessage) {
        val list = messages[user] ?: return
        messages[user] = list.map { if (it.id == id && (mine == null || it.mine == mine)) edit(it) else it }
        save()
    }

    private fun remove(id: String, user: String, mine: Boolean?) {
        val list = messages[user] ?: return
        if (list.none { it.id == id && (mine == null || it.mine == mine) }) return
        val account = username
        Dust.crumble(id) {
            val gone = find(user, id)
            if (account == username && gone != null) {
                messages[user] = messages[user].orEmpty() - gone
                forget(gone)
                save()
            }
        }
    }

    /** Moves outgoing messages forward only: sending, sent, delivered, read. */
    private fun raise(ids: List<String>, status: Status, user: String?) {
        if (ids.isEmpty()) return
        val wanted = ids.toSet()
        for ((key, list) in messages.toMap()) {
            if (user != null && user != key || list.none { it.id in wanted }) continue
            messages[key] = list.map { if (it.mine && it.id in wanted && it.status < status) it.copy(status = status) else it }
        }
        save()
    }
}

/** The text under a photo. Older versions of Pulse show only the photo */
val OnlineMessage.caption: String? get() = if (kind == "photo" && text.isNotBlank() && text != "Фото") text else null

/** One to three emoji and nothing else are shown large */
val OnlineMessage.largeEmoji: Boolean get() {
    if (kind != "text" || replyText != null || forwardedFrom != null || text.isEmpty() || text.length > 24) return false
    if (!text.codePoints().allMatch { it == 0xFE0F || it == 0x200D || it == 0x20E3 || it >= 0x1F000 || it in 0x2300..0x23FF || it in 0x2600..0x27BF || it in 0x2B00..0x2BFF }) return false
    val parts = android.icu.text.BreakIterator.getCharacterInstance().apply { setText(text) }
    var count = 0
    while (parts.next() != android.icu.text.BreakIterator.DONE) count++
    return count <= 3
}

/** "Reply" and "Read" on a notification */
class NoteReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = Accounts.of(intent.getStringExtra("slot"))?.store ?: return
        val user = intent.getStringExtra("chat") ?: return
        if (store.room(user) == null) return
        androidx.core.app.RemoteInput.getResultsFromIntent(intent)?.getCharSequence("text")?.toString()?.let { store.sendText(user, it, store.timer(user).seconds, null) }
        store.markRead(user)
    }
}
