package com.pulsebt.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun memberCount(n: Int): String {
    val tens = n % 100
    val ones = n % 10
    return "$n " + if (ones == 1 && tens != 11) "участник" else if (ones in 2..4 && tens !in 12..14) "участника" else "участников"
}

@Composable
private fun Sheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = LocalSoft.current.paper) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 18.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }

@Composable
private fun Title(text: String) = Text(text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)

/** People to choose from: everybody there is a chat with, or anybody by name */
@Composable
private fun PeoplePicker(store: ChatStore, chosen: List<String>, hidden: List<String>, onChange: (List<String>) -> Unit) {
    val soft = LocalSoft.current
    var query by remember { mutableStateOf("") }
    val q = OnlineRelayManager.clean(query)
    LaunchedEffect(q) { if (q.isNotEmpty()) delay(250); store.relay.searchUsers(q) }
    val known = store.rooms.map { it.user }.filter { it != ChatStore.SAVED && !ChatStore.isGroup(it) }
    val people = (if (q.isEmpty()) known else known.filter { q in it || q in store.name(it).lowercase() } + store.relay.searchResults.map { it.username })
        .distinct().filter { it !in hidden && it != store.username }
    SoftField(query, { query = it }, "Имя или @username")
    if (people.isEmpty()) Text(if (q.isEmpty()) "Найди людей по имени" else "Никого не нашли", Modifier.fillMaxWidth().padding(vertical = 20.dp), color = soft.quiet, textAlign = TextAlign.Center)
    Column {
        people.forEach { user ->
            val person = store.people[user] ?: store.relay.searchResults.firstOrNull { it.username == user }
            val old = person != null && person.proto < 3
            val on = user in chosen
            Row(
                Modifier.fillMaxWidth().heightIn(min = 58.dp).alpha(if (old) 0.55f else 1f).clickable(enabled = !old) { onChange(if (on) chosen - user else chosen + user) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Avatar(person?.name ?: user, Tone.of(user, person?.color), person?.photo, 42.dp)
                Column(Modifier.weight(1f)) {
                    Text(person?.name ?: "@$user", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (old) "Старая версия Pulse, группы не увидит" else "@$user", color = soft.quiet, fontSize = 13.sp)
                }
                Icon(if (on) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, if (on) "Выбран" else null, tint = if (on) soft.brand else soft.quiet)
            }
        }
    }
}

@Composable
fun NewGroupSheet(store: ChatStore, onClose: () -> Unit, onOpen: (String) -> Unit) = Sheet(onClose) {
    var title by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<List<String>>(emptyList()) }
    Title("Новая группа")
    SoftField(title, { title = it.take(60) }, "Название группы")
    BigButton(if (chosen.isEmpty()) "Выбери людей" else "Создать, ${memberCount(chosen.size + 1)}", title.isNotBlank() && chosen.isNotEmpty() && chosen.size < ChatStore.GROUP_LIMIT) {
        val key = store.createGroup(title.trim(), chosen)
        onClose()
        onOpen(key)
    }
    PeoplePicker(store, chosen, emptyList()) { chosen = it }
}

@Composable
fun GroupSheet(store: ChatStore, key: String, onGallery: () -> Unit, onClose: () -> Unit) {
    val soft = LocalSoft.current
    val room = store.room(key) ?: return
    val admin = store.isAdmin(key)
    val muted = store.isMuted(key)
    var walls by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(room.title) }
    var adding by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<List<String>>(emptyList()) }
    var leaving by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val photo = Pictures.forAvatar(context, uri)
            if (photo == null) store.say("Не удалось открыть фото") else store.changeGroup(key) { it.copy(photo = photo) }
        }
    }
    LaunchedEffect(key) { store.peers(key).forEach { store.withPeer(it) } }

    Sheet(onClose) {
        if (adding) {
            Title("Добавить людей")
            BigButton("Добавить", chosen.isNotEmpty() && room.members.size + chosen.size <= ChatStore.GROUP_LIMIT) {
                store.addPeople(key, chosen)
                chosen = emptyList()
                adding = false
            }
            PeoplePicker(store, chosen, room.members) { chosen = it }
            return@Sheet
        }
        if (page.isNotEmpty() && admin) {
            when (page) {
                "about" -> AboutPage(store, room) { page = "" }
                "rights" -> RightsPage(store, room) { page = "" }
                "topics" -> TopicsPage(store, room) { page = "" }
                else -> LinkPage(store, room) { page = "" }
            }
            return@Sheet
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Avatar(room.title, store.tone(key), room.photo, 112.dp)
            Text(room.title, Modifier.padding(top = 8.dp), fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(if (room.left) "Ты больше не в группе" else memberCount(room.members.size), color = soft.quiet)
            if (room.about.isNotEmpty()) Text(room.about, Modifier.padding(top = 4.dp), fontSize = 15.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
        }
        if (admin && room.requests.isNotEmpty()) Requests(store, room)
        if (renaming) {
            SoftField(title, { title = it.take(60) }, "Название")
            BigButton("Сохранить", title.isNotBlank()) { store.changeGroup(key) { it.copy(title = title.trim()) }; renaming = false }
        }
        CardGroup {
            if (admin) {
                CardRow("Изменить название", Icons.Outlined.Edit, onClick = { title = room.title; renaming = !renaming })
                CardRow("Фото группы", Icons.Outlined.PhotoCamera, onClick = { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                if (room.photo != null) CardRow("Убрать фото", Icons.Outlined.Delete, onClick = { store.changeGroup(key) { it.copy(photo = null) } })
                CardRow("Описание", Icons.Outlined.Info, onClick = { page = "about" })
                CardRow("Права участников", Icons.Outlined.Tune, onClick = { page = "rights" })
                CardRow("Темы", Icons.Outlined.Tag, onClick = { page = "topics" })
                CardRow("Ссылка в группу", Icons.Outlined.Link, onClick = { page = "link" })
            }
            if (store.may(key, Rights.ADD)) CardRow("Добавить людей", Icons.Outlined.PersonAdd, onClick = { adding = true })
            CardRow("Фото, видео и файлы", Icons.Outlined.PhotoLibrary, onClick = onGallery)
            CardRow("Фон чата", Icons.Outlined.Wallpaper, onClick = { walls = true })
            CardRow(if (muted) "Включить звук" else "Без звука", if (muted) Icons.Outlined.Notifications else Icons.Outlined.NotificationsOff, onClick = { store.setMuted(key, !muted) })
        }
        if (!room.left) {
            CardGroup {
                room.members.forEach { user ->
                    val me = user == store.username
                    var menu by remember(user) { mutableStateOf(false) }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = admin && !me) { menu = true }.padding(horizontal = 18.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Avatar(store.name(user), if (me) store.myTone else store.tone(user), if (me) store.myPhoto else store.people[user]?.photo, 40.dp)
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(store.name(user), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                store.people[user]?.badge?.let { BadgeView(it, 16.dp) }
                            }
                            Text(if (me) "это ты" else "@$user", color = soft.quiet, fontSize = 13.sp)
                        }
                        if (user in room.admins) Text("админ", color = soft.quiet, fontSize = 13.sp)
                        DropdownMenu(menu, { menu = false }) {
                            if (user in room.admins) DropdownMenuItem({ Text("Снять права админа") }, { menu = false; store.changeGroup(key) { it.copy(admins = it.admins - user) } })
                            else DropdownMenuItem({ Text("Сделать админом") }, { menu = false; store.changeGroup(key) { it.copy(admins = it.admins + user) } })
                            DropdownMenuItem({ Text("Убрать из группы", color = soft.danger) }, { menu = false; store.changeGroup(key) { it.copy(members = it.members - user) } })
                        }
                    }
                }
            }
            CardGroup { CardRow("Выйти из группы", Icons.AutoMirrored.Outlined.Logout, soft.danger, { leaving = true }) }
        }
    }
    if (walls) WallSheet(key, store.tone(key)) { walls = false }
    if (leaving) Ask("Выйти из группы?", "Новые сообщения приходить перестанут, старые останутся.", "Выйти", { leaving = false }) { store.leaveGroup(key); onClose() }
}

@Composable
private fun Requests(store: ChatStore, room: OnlineRoom) = CardGroup {
    val soft = LocalSoft.current
    room.requests.forEach { user ->
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(store.name(user), store.tone(user), store.people[user]?.photo, 40.dp)
            Column(Modifier.weight(1f)) {
                Text(store.name(user), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("хочет в группу", color = soft.quiet, fontSize = 13.sp)
            }
            TextButton({ store.decide(room.user, user, false) }) { Text("Нет", color = soft.quiet) }
            TextButton({ store.decide(room.user, user, true) }) { Text("Принять") }
        }
    }
}

@Composable
private fun AboutPage(store: ChatStore, room: OnlineRoom, onDone: () -> Unit) {
    var about by remember { mutableStateOf(room.about) }
    Title("Описание")
    SoftField(about, { about = it.take(300) }, "О чём эта группа", maxLines = 6)
    BigButton("Сохранить", about.trim() != room.about) { store.changeGroup(room.user) { it.copy(about = about.trim()) }; onDone() }
}

@Composable
private fun RightsPage(store: ChatStore, room: OnlineRoom, onDone: () -> Unit) {
    Title("Права участников")
    CardGroup {
        listOf("Писать" to Rights.WRITE, "Добавлять людей" to Rights.ADD, "Закреплять" to Rights.PIN, "Начинать звонок" to Rights.CALL).forEach { (name, right) ->
            val on = room.rights and right != 0
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { store.changeGroup(room.user) { it.copy(rights = it.rights xor right) } }.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f))
                Switch(on, null)
            }
        }
    }
    Text("Админы могут всё", color = LocalSoft.current.quiet, fontSize = 13.sp)
    Text("Медленный режим", fontWeight = FontWeight.SemiBold)
    CardGroup {
        ChatStore.slowSteps.forEach { step ->
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable { store.changeGroup(room.user) { it.copy(slow = step) } }.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (step == 0) "Выключен" else "Раз в ${store.slowText(step)}", Modifier.weight(1f))
                if (room.slow == step) Icon(Icons.Rounded.CheckCircle, "Выбрано", tint = LocalSoft.current.brand)
            }
        }
    }
    BigButton("Готово", true, onDone)
}

@Composable
private fun TopicsPage(store: ChatStore, room: OnlineRoom, onDone: () -> Unit) {
    var title by remember { mutableStateOf("") }
    val clean = title.trim().replace("|", " ")
    Title("Темы")
    if (room.topics.isEmpty()) Text("Темы делят группу на разговоры: «Дача», «Подарки», «Поездка»", color = LocalSoft.current.quiet)
    else CardGroup {
        room.topics.forEach { topic ->
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(topic.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton({ store.changeGroup(room.user) { it.copy(topics = it.topics.filter { t -> t.id != topic.id }) } }) { Text("Убрать", color = LocalSoft.current.danger) }
            }
        }
    }
    if (room.topics.size < ChatStore.TOPIC_LIMIT) {
        SoftField(title, { title = it.take(40) }, "Новая тема")
        BigButton("Добавить тему", clean.isNotEmpty() && room.topics.none { it.title == clean }) {
            store.changeGroup(room.user) { it.copy(topics = it.topics + Topic(java.util.UUID.randomUUID().toString().take(8), clean)) }
            title = ""
        }
    }
    TextButton(onDone, Modifier.fillMaxWidth()) { Text("Готово") }
}

@Composable
private fun LinkPage(store: ChatStore, room: OnlineRoom, onDone: () -> Unit) {
    val soft = LocalSoft.current
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val link = store.linkOf(room.user)
    Title("Ссылка в группу")
    if (link == null) {
        Text("Работает ${ChatStore.LINK_DAYS} дней. Каждого, кто придёт по ссылке, подтвердит админ", color = soft.quiet)
        BigButton("Создать ссылку", true) { store.newLink(room.user) }
    } else {
        val picture = remember(link) { qr(link) }
        if (picture != null) Box(Modifier.align(Alignment.CenterHorizontally).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(16.dp)) {
            Image(picture, "QR-код группы", Modifier.size(220.dp), filterQuality = FilterQuality.None)
        }
        Text("До ${SimpleDateFormat("d MMMM", Locale("ru")).format(Date(room.linkUntil))}. Вход подтвердит админ", Modifier.fillMaxWidth(), color = soft.quiet, fontSize = 13.sp, textAlign = TextAlign.Center)
        BigButton("Скопировать ссылку", true) { clipboard.setText(AnnotatedString(link)); store.say("Ссылка скопирована") }
        CardGroup {
            CardRow("Поделиться", Icons.Outlined.Link, onClick = {
                context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, link), null))
            })
            CardRow("Отключить ссылку", Icons.Outlined.Delete, soft.danger, { store.endLink(room.user) })
        }
    }
    TextButton(onDone, Modifier.fillMaxWidth()) { Text("Готово") }
}

private fun qr(text: String) = try {
    val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    val pixels = IntArray(bits.width * bits.height) { if (bits[it % bits.width, it / bits.width]) 0xFF242226.toInt() else 0xFFFFFFFF.toInt() }
    android.graphics.Bitmap.createBitmap(pixels, bits.width, bits.height, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
} catch (_: Exception) { null }

/** Opened by a link: the name of the group and one button */
@Composable
fun JoinSheet(store: ChatStore, link: String, onClose: () -> Unit, onOpen: (String) -> Unit) = Sheet(onClose) {
    val soft = LocalSoft.current
    val found = remember(link) { store.invitation(link) }
    var asked by remember { mutableStateOf(false) }
    if (found == null || found.until < System.currentTimeMillis()) {
        Title(if (found == null) "Ссылка не подходит" else "Ссылка больше не работает")
        Text("Попроси у админа новую", color = soft.quiet)
        BigButton("Понятно", true, onClose)
        return@Sheet
    }
    val inside = store.room(found.key)?.left == false
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Avatar(found.title, store.tone(found.key), null, 88.dp)
        Text(found.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(if (inside) "Ты уже в этой группе" else if (asked) "Запрос отправлен. Группа появится в чатах, когда админ подтвердит" else "Приглашает @${found.admin}", color = soft.quiet, textAlign = TextAlign.Center)
    }
    if (inside) BigButton("Открыть", true) { onClose(); onOpen(found.key) }
    else if (asked) BigButton("Готово", true, onClose)
    else BigButton("Попроситься в группу", true) { store.ask(found); asked = true }
}

/** Who has read my message in a group */
@Composable
fun SeenSheet(store: ChatStore, key: String, msg: OnlineMessage, onClose: () -> Unit) = Sheet(onClose) {
    val soft = LocalSoft.current
    val others = store.peers(key).filter { it !in msg.seen }
    val clock = remember { SimpleDateFormat("d MMM, HH:mm", Locale("ru")) }
    Title("Кто прочитал")
    if (msg.seen.isNotEmpty()) CardGroup { msg.seen.entries.sortedBy { it.value }.forEach { (user, at) -> SeenRow(store, user, clock.format(Date(at))) } }
    if (others.isNotEmpty()) {
        Text("Ещё не прочитали", color = soft.quiet, fontSize = 13.sp)
        CardGroup { others.forEach { SeenRow(store, it, "") } }
    }
}

@Composable
private fun SeenRow(store: ChatStore, user: String, detail: String) =
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Avatar(store.name(user), store.tone(user), store.people[user]?.photo, 40.dp)
        Text(store.name(user), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, color = LocalSoft.current.quiet, fontSize = 13.sp)
    }

/** The topics of a group over its messages */
@Composable
fun TopicBar(store: ChatStore, room: OnlineRoom) {
    val soft = LocalSoft.current
    val open = store.topic(room.user)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        (listOf(Topic("", "Все")) + room.topics).forEach { topic ->
            val on = topic.id == open
            Box(Modifier.height(40.dp).glass(CircleShape).then(if (on) Modifier.background(store.tone(room.user).fill, CircleShape) else Modifier).clickable { store.openTopic(room.user, topic.id) }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                Text(topic.title, color = if (on) Color.White else soft.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}

@Composable
fun PollSheet(onClose: () -> Unit, onSend: (String, List<String>) -> Unit) = Sheet(onClose) {
    var question by remember { mutableStateOf("") }
    val options = remember { mutableStateListOf("", "") }
    val clean = options.map { it.trim() }.filter { it.isNotEmpty() }
    Title("Опрос")
    SoftField(question, { question = it.take(300) }, "Вопрос", maxLines = 4)
    options.forEachIndexed { i, option -> SoftField(option, { options[i] = it.take(100) }, "Ответ ${i + 1}") }
    if (options.size < 10) TextButton({ options.add("") }, Modifier.align(Alignment.CenterHorizontally)) { Text("Ещё ответ") }
    Text("Все видят, кто как проголосовал", color = LocalSoft.current.quiet, fontSize = 13.sp)
    BigButton("Отправить", question.isNotBlank() && clean.size > 1) { onSend(question.trim(), clean); onClose() }
}

@Composable
fun PollBody(store: ChatStore, chat: String, msg: OnlineMessage, main: Color, quiet: Color) {
    val total = msg.votes.size
    Column(Modifier.width(250.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(msg.text, color = main, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
        msg.options.forEachIndexed { i, option ->
            val who = msg.votes.filterValues { it == i }.keys.sorted()
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(main.copy(alpha = 0.07f))
                    .drawBehind { if (total > 0) drawRect(main.copy(alpha = 0.13f), size = Size(size.width * who.size / total, size.height)) }
                    .clickable { store.vote(chat, msg, i) }.heightIn(min = 46.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(if (msg.votes["me"] == i) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, if (msg.votes["me"] == i) "Твой голос" else null, Modifier.size(18.dp), tint = main)
                    Text(option, Modifier.weight(1f), color = main, fontSize = 15.sp, lineHeight = 19.sp)
                    if (total > 0) Text("${who.size}", color = main, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
                if (who.isNotEmpty()) Text(who.joinToString { if (it == "me") "ты" else store.name(it) }, Modifier.padding(start = 26.dp), color = quiet, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 2)
            }
        }
    }
}

/** Everything sent in a chat, without the talk around it */
@Composable
fun GallerySheet(store: ChatStore, chat: String, onOpen: (OnlineMessage) -> Unit, onClose: () -> Unit) = Sheet(onClose) {
    val soft = LocalSoft.current
    val all = store.messages[chat].orEmpty().asReversed()
    val web = LocalUriHandler.current
    var tab by remember { mutableIntStateOf(0) }
    @Composable fun Empty(text: String) = Text(text, Modifier.fillMaxWidth().padding(vertical = 60.dp), color = soft.quiet, textAlign = TextAlign.Center)
    @Composable fun Line(title: String, detail: String, onClick: () -> Unit) = Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(soft.card).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, color = soft.quiet, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Title("Медиа чата")
    Row(Modifier.fillMaxWidth().background(soft.card, CircleShape).padding(4.dp)) {
        listOf("Медиа", "Файлы", "Ссылки").forEachIndexed { i, name ->
            Box(Modifier.weight(1f).height(42.dp).clip(CircleShape).background(if (tab == i) BrandFill else Color.Transparent).clickable { tab = i }, contentAlignment = Alignment.Center) {
                Text(name, color = if (tab == i) Color.White else soft.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
    when (tab) {
        0 -> {
            val media = all.filter { it.kind == "photo" || it.kind == "video" }.take(300)
            if (media.isEmpty()) Empty("Здесь будут фото и видео")
            media.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { msg ->
                        Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(soft.card).clickable { onOpen(msg) }, contentAlignment = Alignment.Center) {
                            val picture = if (msg.kind == "photo") rememberPhoto(store.mediaFile(msg.id)) else msg.preview?.let { Pictures.avatar(it) }
                            if (picture != null) Image(picture, msg.text, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            if (msg.kind == "video") TransferMark(store.transfers[msg.id], store.isHere(msg), msg.lost)
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        1 -> {
            val files = all.filter { it.kind == "file" }.take(300)
            if (files.isEmpty()) Empty("Здесь будут файлы")
            files.forEach { msg -> Line(msg.text, store.transfers[msg.id]?.let { "Скачиваем, ${(it * 100).toInt()}%" } ?: msg.info?.sizeText ?: "") { onOpen(msg) } }
        }
        else -> {
            val links = remember(all) { all.filter { it.kind == "text" }.flatMap { Links.urls(Marks.plain(it.text)) }.take(300) }
            if (links.isEmpty()) Empty("Здесь будут ссылки")
            links.forEach { url -> Line(android.net.Uri.parse(url).host ?: url, url) { try { web.openUri(url) } catch (_: Exception) {} } }
        }
    }
}
