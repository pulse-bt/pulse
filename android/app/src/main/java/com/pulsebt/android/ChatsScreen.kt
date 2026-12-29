package com.pulsebt.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.MarkChatUnread
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.delay

@Composable
fun ChatsScreen(store: ChatStore, onOpen: (String) -> Unit, onPerson: (String) -> Unit, onProxy: () -> Unit) {
    val soft = LocalSoft.current
    val haze = remember { HazeState() }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var groups by remember { mutableIntStateOf(0) }
    var searched by remember { mutableStateOf(false) }
    var grouping by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var folder by remember { mutableStateOf("") } // "archive", "asks" or the usual list
    val archive = folder == "archive"
    val q = OnlineRelayManager.clean(query)

    LaunchedEffect(q) {
        if (q.isNotEmpty()) delay(250)
        store.relay.searchUsers(q)
    }
    LaunchedEffect(Unit) { store.rooms.toList().forEach { store.withPeer(it.user) } }

    val hidden = store.rooms.filter { it.archived }
    val asking = store.rooms.filter { it.asks }
    LaunchedEffect(hidden.isEmpty(), asking.isEmpty()) { if (archive && hidden.isEmpty() || folder == "asks" && asking.isEmpty()) folder = "" }
    androidx.activity.compose.BackHandler(folder.isNotEmpty() && !searching) { folder = "" }
    // A search looks everywhere
    val rooms = store.rooms.filter { if (q.isEmpty()) (if (it.asks) "asks" else if (it.archived) "archive" else "") == folder else it.user.contains(q) || store.name(it.user).lowercase().contains(q) }
        .sortedWith(compareByDescending<OnlineRoom> { it.pinned }.thenByDescending { it.updated })

    // Words inside the messages
    val words = query.trim()
    val found = remember(words, store.rooms.toList()) {
        if (words.length < 2) emptyList() else store.rooms.flatMap { room -> store.messages[room.user].orEmpty().filter { it.kind != "note" && it.text.contains(words, ignoreCase = true) }.map { room.user to it } }
            .sortedByDescending { it.second.time }.take(50)
    }

    CompositionLocalProvider(LocalHaze provides haze) {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize().haze(haze, HazeStyle(tint = soft.paper.copy(alpha = 0.62f))).background(soft.paper),
                contentPadding = PaddingValues(top = topInset() + 64.dp, bottom = 120.dp)
            ) {
                if (q.isEmpty() && folder.isEmpty()) {
                    if (asking.isNotEmpty()) item(key = "asks") { FolderRow("Запросы", Icons.Outlined.PersonAdd, asking.size) { folder = "asks" } }
                    if (hidden.isNotEmpty()) item(key = "archive") { FolderRow("Архив", Icons.Outlined.Archive, hidden.sumOf { it.unread }.takeIf { it > 0 } ?: hidden.size) { folder = "archive" } }
                }
                items(rooms, key = { it.user }) { room ->
                    ChatRow(store, room, onOpen = { onOpen(room.user) }, onDelete = { deleting = room.user })
                }
                if (q.isNotEmpty()) {
                    val people = store.relay.searchResults.filter { it.username != store.username }
                    item(key = "people") { if (people.isEmpty() && rooms.isEmpty() && found.isEmpty()) Column(Modifier.fillMaxWidth().padding(top = 70.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Playing("under", 1, null, null, 132.dp)
                        Text("Никого не нашли", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    } else SectionTitle(if (people.isEmpty()) "Никого не нашли" else "Люди") }
                    items(people, key = { "person:" + it.username }) { person -> PersonRow(person) { onPerson(person.username) } }
                    if (found.isNotEmpty()) item(key = "messages") { SectionTitle("Сообщения") }
                    items(found, key = { (chat, msg) -> "message:$chat:${msg.id}" }) { (chat, msg) -> FoundRow(store, chat, msg, words) { store.jump = chat to msg.id; onOpen(chat) } }
                } else if (folder.isEmpty() && store.rooms.none { it.user != ChatStore.SAVED }) {
                    item(key = "empty") {
                        Column(Modifier.fillMaxWidth().padding(top = 90.dp, start = 40.dp, end = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Playing("friend", 1, null, null, 132.dp)
                            Text("Здесь появятся чаты", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                            Text("Найди человека по @имени и напиши ему", Modifier.padding(top = 8.dp, bottom = 20.dp), color = soft.quiet, textAlign = TextAlign.Center)
                            Box(Modifier.widthIn(max = 240.dp)) { BigButton("Найти человека") { searching = true } }
                        }
                    }
                }
            }

            Row(
                Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (searching) {
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    Row(
                        Modifier.weight(1f).height(46.dp).glass(CircleShape).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = soft.quiet)
                        BasicTextField(
                            query, { query = it }, Modifier.weight(1f).focusRequester(focus), singleLine = true, cursorBrush = SolidColor(soft.brand),
                            textStyle = LocalTextStyle.current.copy(color = soft.ink, fontSize = 16.sp)
                        ) { field ->
                            Box { if (query.isEmpty()) Text("Люди и сообщения", color = soft.quiet, fontSize = 16.sp); field() }
                        }
                    }
                    GlassButton("Закрыть поиск", onClick = { searching = false; query = "" }) { Turning("search", true, "Закрыть поиск", it, from = false) }
                } else {
                    Row(Modifier.height(46.dp).glass(CircleShape).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (folder.isNotEmpty()) Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Назад к чатам", Modifier.padding(end = 10.dp).size(22.dp).clickable { folder = "" }, tint = soft.ink)
                        Text(when (folder) { "archive" -> "Архив"; "asks" -> "Запросы"; else -> "Чаты" }, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        if (store.auth.isAuthenticated.value && !store.relay.isConnected) {
                            CircularProgressIndicator(Modifier.padding(start = 10.dp).size(16.dp), strokeWidth = 2.dp, color = soft.quiet)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (store.auth.isAuthenticated.value) GlassButton("Новая группа", onClick = { groups++; grouping = true }) { Playing("people", groups, "Новая группа", it) }
                    GlassButton("Поиск и новый чат", onClick = { searched = true; searching = true }) { Turning("search", false, "Поиск и новый чат", it, from = searched) }
                }
            }
            if (Net.settings.active != null) ProxyCircle(
                store.relay.link, Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 18.dp, bottom = 84.dp).clip(CircleShape).clickable(onClickLabel = "Настройки прокси", onClick = onProxy)
            )
        }
    }

    if (grouping) NewGroupSheet(store, { grouping = false }, onOpen)
    deleting?.let { user ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (user == ChatStore.SAVED) "Очистить «Избранное»?" else "Удалить чат?") },
            text = { Text(if (user == ChatStore.SAVED) "Всё из «Избранного» исчезнет, копии нигде нет." else if (ChatStore.isGroup(user)) "Ты выйдешь из группы, а переписка исчезнет с этого телефона." else "Переписка с ${store.name(user)} исчезнет с этого телефона.") },
            confirmButton = { TextButton(onClick = { store.deleteRoom(user); deleting = null }) { Text("Удалить", color = soft.danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun FolderRow(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, count: Int, onClick: () -> Unit) {
    val soft = LocalSoft.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(20.dp)).clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(26.dp)
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = soft.quiet)
        Text(title, Modifier.weight(1f), fontSize = 16.sp)
        Text("$count", color = soft.quiet, fontSize = 13.sp)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.padding(start = 20.dp, top = 18.dp, bottom = 6.dp), color = LocalSoft.current.quiet, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
}

@Composable
private fun ChatRow(store: ChatStore, room: OnlineRoom, onOpen: () -> Unit, onDelete: () -> Unit) {
    val soft = LocalSoft.current
    val person = store.people[room.user]
    val tone = store.tone(room.user)
    val last = store.messages[room.user]?.lastOrNull()
    val muted = store.isMuted(room.user)
    var menu by remember { mutableStateOf(false) }
    var quieting by remember { mutableStateOf(false) }

    Box(Modifier.padding(horizontal = 8.dp, vertical = 1.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                .background(if (room.unread > 0) tone.wash else Color.Transparent)
                .combinedClickable(onClick = onOpen, onLongClick = { menu = true }, onLongClickLabel = "Действия с чатом")
                .padding(horizontal = 12.dp, vertical = if (Pref.on(Pref.DENSE)) 4.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            ChatAvatar(store, room.user, if (Pref.on(Pref.DENSE)) 42.dp else 52.dp, person?.online == true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        store.name(room.user), Modifier.weight(1f, fill = false), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (room.unread > 0) FontWeight.SemiBold else FontWeight.Medium
                    )
                    person?.badge?.let { BadgeView(it, 16.dp) }
                    if (muted) Icon(Icons.Outlined.NotificationsOff, "Без звука", Modifier.size(14.dp), tint = soft.quiet)
                    Spacer(Modifier.weight(0.01f))
                    if (last != null) {
                        if (last.mine && last.kind != "note" && room.user != ChatStore.SAVED) StatusMark(last.status, soft.quiet)
                        Text(When.short(last.time), color = soft.quiet, fontSize = 13.sp)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val typing = store.typing.containsKey(room.user)
                    Text(
                        buildAnnotatedString {
                            if (!typing && room.draft.isNotEmpty()) withStyle(SpanStyle(color = soft.danger)) { append("Черновик: ") }
                            append(if (typing) "печатает…" else room.draft.ifEmpty { last?.let { if (ChatStore.isGroup(room.user) && it.kind != "note") "${if (it.mine) "Ты" else store.name(it.sender)}: ${Marks.plain(it.text)}" else Marks.plain(it.text) } ?: if (room.user == ChatStore.SAVED) "Видишь только ты" else "Нет сообщений" })
                        },
                        Modifier.weight(1f), color = if (typing) tone.text() else soft.quiet, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (room.unread > 0) {
                        Box(Modifier.widthIn(min = 22.dp).height(22.dp).background(tone.fill, CircleShape).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                            Text("${room.unread}", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 13.sp)
                        }
                    } else if (room.pinned) Icon(Icons.Outlined.PushPin, "Закреплён", Modifier.size(15.dp), tint = soft.quiet)
                }
            }
        }
        DropdownMenu(quieting, { quieting = false }) {
            listOf("На час" to 1, "На 8 часов" to 8, "На 2 дня" to 48, "Навсегда" to 0).forEach { (title, hours) ->
                DropdownMenuItem({ Text(title) }, { quieting = false; store.setMuted(room.user, true, hours) })
            }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text(if (room.pinned) "Открепить" else "Закрепить") }, { menu = false; store.togglePin(room.user) }, leadingIcon = { Icon(Icons.Outlined.PushPin, null) })
            if (room.user != ChatStore.SAVED) DropdownMenuItem({ Text(if (muted) "Включить звук" else "Без звука") }, { menu = false; if (muted) store.setMuted(room.user, false) else quieting = true }, leadingIcon = { Icon(Icons.Outlined.NotificationsOff, null) })
            if (room.unread > 0) DropdownMenuItem({ Text("Прочитано") }, { menu = false; store.markRead(room.user) }, leadingIcon = { Icon(Icons.Outlined.DoneAll, null) })
            else if (last != null && room.user != ChatStore.SAVED) DropdownMenuItem({ Text("Непрочитанное") }, { menu = false; store.markUnread(room.user) }, leadingIcon = { Icon(Icons.Outlined.MarkChatUnread, null) })
            if (store.rooms.count { it.unread > 0 } > 1) DropdownMenuItem({ Text("Прочитать все") }, { menu = false; store.rooms.filter { it.unread > 0 }.forEach { store.markRead(it.user) } }, leadingIcon = { Icon(Icons.Outlined.DoneAll, null) })
            if (room.user != ChatStore.SAVED) DropdownMenuItem({ Text(if (room.archived) "Вернуть из архива" else "В архив") }, { menu = false; store.archive(room.user, !room.archived) }, leadingIcon = { Icon(Icons.Outlined.Archive, null) })
            DropdownMenuItem({ Text("Удалить", color = soft.danger) }, { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = soft.danger) })
        }
    }
}

/** A message with the words that were looked for, from a little before them */
@Composable
private fun FoundRow(store: ChatStore, chat: String, msg: OnlineMessage, words: String, onClick: () -> Unit) {
    val soft = LocalSoft.current
    val text = Marks.plain(msg.text)
    val at = text.indexOf(words, ignoreCase = true).coerceAtLeast(0)
    val from = if (at > 24) at - 16 else 0
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ChatAvatar(store, chat, 46.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(store.name(chat), Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(When.short(msg.time), color = soft.quiet, fontSize = 13.sp)
            }
            Text(buildAnnotatedString {
                if (from > 0) append("…")
                append(text.substring(from, at))
                withStyle(SpanStyle(color = soft.ink, fontWeight = FontWeight.Medium)) { append(text.substring(at, minOf(text.length, at + words.length))) }
                append(text.substring(minOf(text.length, at + words.length)))
            }, color = soft.quiet, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PersonRow(person: RemoteUser, onClick: () -> Unit) {
    val soft = LocalSoft.current
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Avatar(person.name, Tone.of(person.username, person.color), person.photo, 46.dp, person.online)
        Column {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(person.name, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                if (person.badge != null) BadgeView(person.badge, 16.dp) else if (person.verified) Icon(Icons.Rounded.Verified, "Подтверждён", Modifier.size(16.dp), tint = soft.brand)
            }
            Text("@${person.username}", color = soft.quiet, fontSize = 15.sp)
        }
    }
}
