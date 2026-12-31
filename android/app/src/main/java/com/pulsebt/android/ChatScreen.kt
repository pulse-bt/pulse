package com.pulsebt.android

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallMissed
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FormatStrikethrough
import androidx.compose.material.icons.outlined.FormatItalic
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.FormatBold
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

/** Notes to self have no delivery marks */
private val LocalSaved = compositionLocalOf { false }

@Composable
fun ChatScreen(store: ChatStore, voice: Voice, user: String, onPerson: (String) -> Unit, onBack: () -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haze = remember { HazeState() }
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val tone = store.tone(user)
    val person = store.people[user]
    val group = if (ChatStore.isGroup(user)) store.room(user) else null
    val call = rememberCaller(user)
    val callAll = rememberGroupCaller(user)

    var text by remember { mutableStateOf(store.rooms.firstOrNull { it.user == user }?.draft ?: "") }
    var replyTo by remember { mutableStateOf<OnlineMessage?>(null) }
    var editing by remember { mutableStateOf<OnlineMessage?>(null) }
    var forwarding by remember { mutableStateOf<List<OnlineMessage>>(emptyList()) }
    var deleting by remember { mutableStateOf<List<OnlineMessage>>(emptyList()) }
    var chosen by remember { mutableStateOf<Set<String>>(emptySet()) } // several messages at once
    val clipboard = LocalClipboardManager.current
    var photo by remember { mutableStateOf<OnlineMessage?>(null) }
    var movie by remember { mutableStateOf<OnlineMessage?>(null) }
    var fileCard by remember { mutableStateOf<OnlineMessage?>(null) }
    var polling by remember { mutableStateOf(false) }
    var gallery by remember { mutableStateOf(false) }
    var showGroup by remember { mutableStateOf(false) }
    var circling by remember { mutableStateOf(false) }
    var stickers by remember { mutableStateOf(false) }
    val saved = user == ChatStore.SAVED
    var ttl by remember(user) { mutableStateOf(store.timer(user)) }
    var searching by remember { mutableStateOf(false) }
    var days by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val hold = remember { CircleHold() }
    var photos by remember { mutableStateOf<List<ByteArray>>(emptyList()) } // chosen, waiting for a caption
    var selecting by remember { mutableStateOf<OnlineMessage?>(null) }
    val typed = text.isNotBlank() || photos.isNotEmpty() && editing == null
    var wasTyped by remember { mutableStateOf(typed) } // the microphone and the arrow are one icon that turns
    LaunchedEffect(typed) { wasTyped = typed }
    var composerHeight by remember { mutableIntStateOf(0) }

    val all = store.messages[user].orEmpty()
    // The line above the first message that was not read when the chat opened
    val firstNew = remember(user) {
        val count = store.room(user)?.unread ?: 0
        if (count == 0) null else all.filter { !it.mine && it.kind != "note" }.takeLast(count).firstOrNull()?.id
    }
    val picked = all.filter { it.id in chosen }
    val topic = if (group != null) store.topic(user) else ""
    val shown = remember(all, searching, query, topic) {
        val there = if (topic.isEmpty()) all else all.filter { it.topic == topic }
        (if (searching && query.isNotBlank()) there.filter { it.text.contains(query.trim(), ignoreCase = true) } else there).asReversed()
    }

    var fresh by remember { mutableIntStateOf(0) } // came while older messages were on the screen
    var total by remember { mutableIntStateOf(all.size) }

    DisposableEffect(user) {
        store.active = user
        store.markRead(user)
        store.withPeer(user, refresh = true)
        store.peers(user).forEach { store.withPeer(it) } // names and faces in a group
        onDispose {
            if (store.active == user) store.active = null
            voice.cancel()
            voice.stopPlaying()
            if (editing == null && store.rooms.any { it.user == user }) store.setDraft(user, text)
        }
    }
    LaunchedEffect(all.lastOrNull()?.id) {
        val last = all.lastOrNull() ?: return@LaunchedEffect
        val grew = all.size > total
        total = all.size
        if (store.jump?.first == user) return@LaunchedEffect
        if (last.mine || list.firstVisibleItemIndex < 4) list.animateScrollToItem(0) else if (grew) fresh++
    }
    if (days) {
        val picked = androidx.compose.material3.rememberDatePickerState(System.currentTimeMillis())
        androidx.compose.material3.DatePickerDialog({ days = false }, {
            TextButton({
                days = false
                // The picker speaks in UTC, the day belongs to this phone
                val day = picked.selectedDateMillis?.let { it - java.util.TimeZone.getDefault().getOffset(it) } ?: return@TextButton
                (all.firstOrNull { it.time >= day } ?: all.lastOrNull())?.let { searching = false; query = ""; store.jump = user to it.id }
            }) { Text("Показать") }
        }) { androidx.compose.material3.DatePicker(picked) }
    }
    LaunchedEffect(store.jump) {
        val (chat, id) = store.jump ?: return@LaunchedEffect
        if (chat != user) return@LaunchedEffect
        val at = store.messages[user].orEmpty().asReversed().indexOfFirst { it.id == id }
        if (at >= 0) list.scrollToItem(at)
        store.jump = null
    }
    val away by remember { derivedStateOf { list.firstVisibleItemIndex > 3 } }
    LaunchedEffect(away) { if (!away) fresh = 0 }
    DisposableEffect(voice, user) {
        voice.next = { id ->
            val now = store.messages[user].orEmpty()
            val at = now.indexOfFirst { it.id == id }
            now.getOrNull(at + 1)?.takeIf { at >= 0 && it.kind == "voice" && it.mine == now[at].mine && it.sender == now[at].sender }?.let { it.id to store.mediaFile(it.id) }
        }
        onDispose { voice.next = null }
    }
    LaunchedEffect(Unit) { // keeps "был(а) в сети" current
        while (true) {
            delay(30_000)
            store.withPeer(user, refresh = true)
        }
    }
    BackHandler {
        when {
            photo != null -> photo = null
            movie != null -> movie = null
            chosen.isNotEmpty() -> chosen = emptySet()
            stickers -> stickers = false
            searching -> { searching = false; query = "" }
            else -> onBack()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        scope.launch { for (uri in uris) { // one after another, so the order stays
            val jpeg = Pictures.forMessage(context, uri)
            if (jpeg == null) Toast.makeText(context, "Не удалось открыть фото", Toast.LENGTH_SHORT).show()
            else if (photos.size < 10) photos = photos + jpeg
        } }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) { store.sendVideo(user, uri, ttl.seconds, replyTo); replyTo = null }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { store.sendDocument(user, uri, ttl.seconds, replyTo); replyTo = null }
    }
    var making by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    val stickerPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            making = Pictures.forSticker(context, uri)
            if (making == null) Toast.makeText(context, "Не удалось открыть фото", Toast.LENGTH_SHORT).show()
        }
    }
    var shot by remember { mutableStateOf<Uri?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = shot
        if (ok && uri != null) scope.launch { Pictures.forMessage(context, uri)?.let { photos = photos + it } }
    }
    val takeVideo = rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo()) { ok ->
        val uri = shot
        if (ok && uri != null) { store.sendVideo(user, uri, ttl.seconds, replyTo); replyTo = null }
    }
    var wantsVideo by remember { mutableStateOf(false) }
    fun shoot() {
        val folder = File(context.cacheDir, "shots").apply { mkdirs() }
        folder.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3_600_000 }?.forEach { it.delete() }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", File(folder, "${System.currentTimeMillis()}" + if (wantsVideo) ".mp4" else ".jpg"))
        shot = uri
        try {
            if (wantsVideo) takeVideo.launch(uri) else takePhoto.launch(uri)
        } catch (_: Exception) {
            Toast.makeText(context, "На телефоне нет приложения камеры", Toast.LENGTH_SHORT).show()
        }
    }
    val cameraAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) shoot() else Toast.makeText(context, "Разреши Pulse доступ к камере", Toast.LENGTH_SHORT).show()
    }
    val camera = { video: Boolean ->
        wantsVideo = video
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) shoot()
        else cameraAccess.launch(Manifest.permission.CAMERA)
    }

    CompositionLocalProvider(LocalHaze provides haze, LocalSaved provides saved) {
        Box(Modifier.fillMaxSize().imePadding()) {
            Box(
                Modifier.fillMaxSize().haze(haze, HazeStyle(tint = soft.paper.copy(alpha = 0.62f)))
            ) {
                val wall = Walls.of(context, user)
                WallView(wall, tone, Modifier.fillMaxSize())
                LazyColumn(
                    Modifier.fillMaxSize(), list, reverseLayout = true,
                    contentPadding = PaddingValues(
                        start = 12.dp, end = 12.dp, bottom = with(density) { composerHeight.toDp() } + 4.dp,
                        top = topInset() + (if (searching) 118.dp else 64.dp) + if (group?.topics?.isNotEmpty() == true) 46.dp else 0.dp
                    )
                ) {
                    if (store.typing.containsKey(user)) item(key = "typing") { Box(Modifier.padding(top = 6.dp)) {
                        Box(Modifier.background(soft.card, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 6.dp)) { Looping("typing", "Печатает", tone.text(), 28.dp) }
                    } }
                    itemsIndexed(shown, key = { _, m -> m.id }) { i, msg ->
                        val older = shown.getOrNull(i + 1)
                        // An album is drawn by its first photo, the others take no place
                        fun together(a: OnlineMessage?, b: OnlineMessage) = a != null && a.album.isNotEmpty() && a.album == b.album && a.mine == b.mine && a.sender == b.sender
                        if (together(older, msg)) return@itemsIndexed Spacer(Modifier.height(0.dp))
                        val album = if (msg.album.isEmpty()) listOf(msg) else (i downTo 0).asSequence().map { shown[it] }.takeWhile { together(it, msg) }.toList()
                        val ids = album.map { it.id }.toSet()
                        val newDay = older == null || !When.sameDay(older.time, msg.time)
                        Column(Modifier.fillMaxWidth()) {
                            if (newDay) {
                                Text(When.day(msg.time), Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).background(if (wall.kind == "photo") soft.paper.copy(alpha = 0.8f) else Color.Transparent, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp), color = soft.quiet, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            }
                            if (firstNew in ids) Text("Новые сообщения", Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).background(soft.card, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp), color = tone.text(), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(if (!newDay && !sameAuthor(older, msg)) 10.dp else 3.dp))
                            if (msg.kind == "note") {
                                NoteRow(msg) { store.delete(user, msg, false) }
                                return@Column
                            }
                            // In a group the face stands by the last message of a row from one person
                            val newer = shown.getOrNull(i - album.size)
                            val last = !sameAuthor(newer, msg) || !When.sameDay(newer!!.time, msg.time)
                            Box { Row(if (msg.id in chosen) Modifier.background(tone.wash, RoundedCornerShape(20.dp)) else Modifier, verticalAlignment = Alignment.Bottom) {
                                if (group != null && !msg.mine) Box(Modifier.padding(end = 8.dp).width(34.dp)) {
                                    if (last) Box(Modifier.clip(CircleShape).clickable(onClickLabel = "Профиль") { onPerson(msg.sender) }.semantics { contentDescription = store.name(msg.sender) }) {
                                        ChatAvatar(store, msg.sender, 34.dp)
                                    }
                                }
                                Box(Modifier.weight(1f)) {
                                    Bubble(
                                        store, voice, user, msg, tone,
                                        onReply = { replyTo = msg; editing = null; focus.requestFocus() },
                                        onEdit = { editing = msg; replyTo = null; text = msg.text; focus.requestFocus() },
                                        onForward = { forwarding = album },
                                        onDelete = { deleting = album }, onSelect = { selecting = msg }, onChoose = { chosen = ids },
                                        onPhoto = { photo = it }, album = album,
                                        onCall = call, onUser = { if (it.startsWith("#")) { searching = true; query = it } else if (it != store.username) onPerson(it) }, group = group != null && !(sameAuthor(older, msg) && !newDay),
                                        onOpen = {
                                            if (!store.isHere(msg)) store.download(user, msg.id)
                                            else if (msg.kind == "video") { voice.stopPlaying(); movie = msg }
                                            else fileCard = msg
                                        },
                                        onQuote = { id ->
                                            val at = shown.indexOfFirst { it.id == id }
                                            if (at >= 0) scope.launch { list.animateScrollToItem(at) }
                                        }
                                    )
                                }
                            }
                                // While messages are being chosen a tap only chooses
                                if (chosen.isNotEmpty()) Box(Modifier.matchParentSize().semantics { selected = msg.id in chosen }.clickable(onClickLabel = if (msg.id in chosen) "Снять выбор" else "Выбрать") { chosen = if (msg.id in chosen) chosen - ids else chosen + ids })
                            }
                        }
                    }
                }
                if (shown.isEmpty()) {
                    if (!searching && !saved && group == null) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Waving()
                        Text("Здесь пока пусто", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Text("Помаши, чтобы начать", color = soft.quiet)
                        Box(Modifier.padding(top = 10.dp).height(50.dp).clip(CircleShape).background(tone.fill).clickable { store.sendSticker(user, 0, 0, null) }.padding(horizontal = 28.dp), contentAlignment = Alignment.Center) {
                            Text("Помахать", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else Text(if (searching) "Ничего не нашлось" else if (saved) "Сохраняй сюда заметки, фото и файлы. Они остаются на этом телефоне" else "Напиши первое сообщение", Modifier.align(Alignment.Center).padding(horizontal = 40.dp), color = soft.quiet, textAlign = TextAlign.Center)
                }
            }

            // Header: messages scroll under it
            Column(Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (picked.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassIcon(Icons.Rounded.Close, "Снять выбор", tone.text()) { chosen = emptySet() }
                    Row(Modifier.weight(1f).height(46.dp).glass(CircleShape, tone.text()).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Выбрано: ${picked.size}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    if (picked.any { it.kind == "text" }) GlassIcon(Icons.Outlined.ContentCopy, "Скопировать", tone.text()) {
                        clipboard.setText(AnnotatedString(picked.filter { it.kind == "text" }.joinToString("\n") { it.text }))
                        chosen = emptySet()
                    }
                    if (picked.all { store.canForward(it) }) GlassIcon(Icons.AutoMirrored.Outlined.Forward, "Переслать", tone.text()) { forwarding = picked }
                    GlassIcon(Icons.Outlined.Delete, "Удалить", soft.danger) { deleting = picked }
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад", tone.text(), onBack)
                    Row(
                        Modifier.weight(1f).height(46.dp).glass(CircleShape, tone.text()).clickable(enabled = !saved, onClickLabel = "Профиль", onClick = { if (group != null) showGroup = true else onPerson(user) }).padding(start = 6.dp, end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ChatAvatar(store, user, 34.dp)
                        Column {
                            val typing = store.typing.containsKey(user)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(store.name(user), Modifier.weight(1f, fill = false), fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                person?.badge?.let { BadgeView(it, 16.dp) }
                            }
                            val status = if (typing) "печатает…" else if (saved) "видишь только ты" else if (group != null) (if (group.left) "ты не в группе" else memberCount(group.members.size)) else person?.status
                            if (status != null) Text(status, color = if (typing) tone.text() else soft.quiet, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (!saved && group == null) GlassButton("Позвонить", tone.text(), call) { Turning("call", Calls.busy && Calls.user == user, "Позвонить", it) }
                    if (group != null && store.may(user, Rights.CALL)) GlassButton("Позвонить всем", tone.text(), callAll) { Turning("call", false, "Позвонить всем", it) }
                    GlassButton(if (searching) "Закрыть поиск" else "Поиск в чате", tone.text(), { searching = !searching; query = "" }) {
                        Turning("search", searching, if (searching) "Закрыть поиск" else "Поиск в чате", it)
                    }
                }
                if (group != null) GroupCallBar(store, user)
                if (group != null && group.topics.isNotEmpty()) TopicBar(store, group)
                store.room(user)?.pinnedId?.let { id -> all.firstOrNull { it.id == id } }?.let { msg ->
                    Row(Modifier.fillMaxWidth().height(44.dp).glass(CircleShape).clickable(onClickLabel = "Показать закреплённое") {
                        val at = shown.indexOfFirst { it.id == msg.id }
                        if (at >= 0) scope.launch { list.animateScrollToItem(at) }
                    }.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Playing("pin", 1, null, tone.text(), 18.dp)
                        Text(Marks.plain(msg.text), Modifier.weight(1f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.size(44.dp).clickable { store.pin(user, null) }, contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Close, "Открепить", Modifier.size(17.dp), tint = soft.quiet) }
                    }
                }
                if (searching) GlassField(query, { query = it }, "Искать в чате", Modifier.fillMaxWidth(), 1) {
                    Box(Modifier.size(46.dp).clip(CircleShape).clickable(onClickLabel = "Выбрать день") { days = true }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.CalendarMonth, "Найти по дате", Modifier.size(20.dp), tint = soft.quiet)
                    }
                }
            }

            AnimatedVisibility(away, Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = with(density) { composerHeight.toDp() } + 8.dp), enter = fadeIn(tween(160)), exit = fadeOut(tween(160))) {
                Box(contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.padding(top = 10.dp)) { GlassIcon(Icons.Rounded.KeyboardArrowDown, if (fresh > 0) "Вниз, новых сообщений: $fresh" else "Вниз", tone.text()) { scope.launch { if (list.firstVisibleItemIndex > 30) list.scrollToItem(30); list.animateScrollToItem(0) } } }
                    if (fresh > 0) Box(Modifier.heightIn(min = 20.dp).widthIn(min = 20.dp).background(tone.fill, CircleShape).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) { Text("$fresh", color = Color.White, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold) }
                }
            }

            // Composer
            if (group?.left == true) Text("Ты больше не в этой группе", Modifier.align(Alignment.BottomCenter).onSizeChanged { composerHeight = it.height }.navigationBarsPadding().padding(18.dp), color = soft.quiet)
            else if (group != null && !store.may(user, Rights.WRITE)) Text("Писать могут только админы", Modifier.align(Alignment.BottomCenter).onSizeChanged { composerHeight = it.height }.navigationBarsPadding().padding(18.dp), color = soft.quiet)
            else Column(
                Modifier.align(Alignment.BottomCenter).onSizeChanged { composerHeight = it.height }
                    .windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (group != null) {
                    // The word after "@" that is being typed now
                    val word = text.substringAfterLast(' ').substringAfterLast('\n')
                    val names = if (word.startsWith("@")) group.members.filter { it != store.username && (it.startsWith(word.drop(1).lowercase()) || store.name(it).lowercase().startsWith(word.drop(1).lowercase())) }.take(6) else emptyList()
                    if (names.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        names.forEach { name ->
                            Row(Modifier.height(44.dp).glass(CircleShape).clickable { text = text.dropLast(word.length) + "@$name " }.padding(start = 8.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Avatar(store.name(name), store.tone(name), store.people[name]?.photo, 28.dp)
                                Text(store.name(name), fontSize = 15.sp)
                            }
                        }
                    }
                }
                if (photos.isNotEmpty() && editing == null) Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).horizontalScroll(rememberScrollState()).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    photos.forEach { jpeg ->
                        val small = remember(jpeg) { android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap() }
                        Box(Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(soft.card)) {
                            if (small != null) Image(small, "Фото", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            Box(Modifier.align(Alignment.TopEnd).size(36.dp).clickable(onClickLabel = "Убрать фото") { photos = photos.filter { it !== jpeg } }, contentAlignment = Alignment.Center) {
                                Box(Modifier.size(22.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Close, "Убрать фото", Modifier.size(14.dp), tint = Color.White) }
                            }
                        }
                    }
                }
                (editing ?: replyTo)?.let { msg ->
                    Row(
                        Modifier.fillMaxWidth().height(50.dp).glass(RoundedCornerShape(20.dp)).padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(if (editing != null) Icons.Outlined.Edit else Icons.AutoMirrored.Outlined.Reply, null, Modifier.size(20.dp), tint = tone.text())
                        Column(Modifier.weight(1f)) {
                            Text(if (editing != null) "Изменение" else if (msg.mine) "Ответ себе" else "Ответ: ${if (group != null) msg.author else store.name(user)}", color = tone.text(), fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            Text(Marks.plain(msg.text), color = soft.quiet, fontSize = 13.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(Modifier.size(48.dp).clickable(onClickLabel = "Отмена") {
                            if (editing != null) text = ""
                            editing = null
                            replyTo = null
                        }, contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Close, "Отмена", Modifier.size(20.dp), tint = soft.quiet) }
                    }
                }
                if (store.preparing > 0) {
                    Row(Modifier.height(38.dp).glass(CircleShape).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = tone.text())
                        Text("Готовим к отправке…", fontSize = 13.sp)
                    }
                }
                if (store.room(user)?.asks == true && !store.isBlocked(user)) Column(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(24.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Пока не примешь, человек не узнает, что ты это видишь", color = soft.quiet, fontSize = 15.sp, textAlign = TextAlign.Center)
                    BigButton("Принять") { store.letIn(user) }
                    BigButton("Заблокировать", soft = true, danger = true) { store.setBlocked(user, true); onBack() }
                } else if (store.isBlocked(user)) Column(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(24.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Контакт заблокирован", color = soft.quiet, fontSize = 15.sp)
                    BigButton("Разблокировать", soft = true) { store.setBlocked(user, false) }
                } else Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!voice.recording) {
                        AttachButton(
                            tone, ttl, { ttl = it; store.setTimer(user, it) },
                            onPhoto = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                            onVideo = { videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) },
                            onFile = { filePicker.launch(arrayOf("*/*")) },
                            onCamera = camera, onPoll = if (saved) null else ({ polling = true })
                        )
                        var lastTyping by remember { mutableLongStateOf(0L) }
                        GlassField(
                            text,
                            {
                                text = it
                                val now = System.currentTimeMillis()
                                if (!saved && group == null && it.isNotBlank() && now - lastTyping > 3_000) {
                                    lastTyping = now
                                    store.relay.sendTyping(user)
                                }
                            },
                            if (photos.isNotEmpty()) "Подпись" else if (ttl != TTLOption.OFF) "Исчезнет через ${ttl.label}" else if (saved) "Заметка" else "Сообщение", Modifier.weight(1f).focusRequester(focus), 6
                        ) {
                            if (text.isEmpty() && editing == null) {
                                FieldButton("Стикеры", { stickers = !stickers }) { Turning("smile", stickers, "Стикеры", soft.quiet, 23.dp) }
                            }
                        }
                    }
                    if (typed && !voice.recording) {
                        val label = if (editing != null) "Сохранить" else "Отправить"
                        val send = { hush: Boolean, look: Marks.Kind? ->
                            val body = if (look == null) text else Marks.put(text, look)
                            val old = editing
                            if (old != null) store.edit(user, old, body)
                            else if (photos.isNotEmpty()) {
                                val album = if (photos.size > 1) java.util.UUID.randomUUID().toString() else ""
                                photos.forEachIndexed { i, jpeg -> store.sendPhoto(user, jpeg, ttl.seconds, if (i == 0) replyTo else null, if (i == 0) body.trim() else "", hush, album) }
                                photos = emptyList()
                            } else store.sendText(user, body, ttl.seconds, replyTo, hush)
                            editing = null
                            replyTo = null
                            text = ""
                        }
                        var quietly by remember { mutableStateOf(false) }
                        Box(
                            Modifier.size(46.dp).clip(CircleShape).background(tone.fill)
                                .combinedClickable(onClickLabel = label, onLongClickLabel = "Как отправить", onLongClick = { quietly = true }) { send(false, null) },
                            contentAlignment = Alignment.Center
                        ) {
                            if (editing != null) Icon(Icons.Rounded.Check, label, Modifier.size(21.dp), tint = Color.White) else Turning("send", true, label, Color.White, 24.dp, from = wasTyped)
                            DropdownMenu(quietly, { quietly = false }) {
                                if (editing == null && !saved) DropdownMenuItem({ Text("Без звука") }, { quietly = false; send(true, null) }, leadingIcon = { Icon(Icons.Outlined.NotificationsOff, null) })
                                if (text.isNotBlank()) Marks.Kind.entries.forEach { look ->
                                    DropdownMenuItem({ Text(look.title) }, { quietly = false; send(false, look) }, leadingIcon = { Icon(when (look) {
                                        Marks.Kind.BOLD -> Icons.Outlined.FormatBold
                                        Marks.Kind.ITALIC -> Icons.Outlined.FormatItalic
                                        Marks.Kind.STRUCK -> Icons.Outlined.FormatStrikethrough
                                        Marks.Kind.CODE -> Icons.Outlined.Code
                                        Marks.Kind.HIDDEN -> Icons.Outlined.VisibilityOff
                                    }, null) })
                                }
                            }
                        }
                    } else {
                        Recorder(voice, tone, wasTyped, hold, { stickers = false; voice.stopPlaying(); circling = true }) { clip ->
                            store.sendVoice(user, clip, ttl.seconds, replyTo)
                            replyTo = null
                        }
                    }
                }
                if (stickers && text.isEmpty() && !store.isBlocked(user)) {
                    Column(
                        Modifier.fillMaxWidth().glass(RoundedCornerShape(24.dp)).heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // null: the button that makes a new one
                        (listOf<Any?>(null) + store.ownStickers + Sticker.all.indices).chunked(3).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { one ->
                                    val cell = Modifier.size(92.dp).clip(RoundedCornerShape(20.dp))
                                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                        when (one) {
                                            is File -> {
                                                var menu by remember(one) { mutableStateOf(false) }
                                                OwnSticker(one, cell.combinedClickable(onLongClickLabel = "Удалить стикер", onLongClick = { menu = true }) {
                                                    store.sendSticker(user, one, ttl.seconds, replyTo)
                                                    replyTo = null
                                                    stickers = false
                                                })
                                                DropdownMenu(menu, { menu = false }) {
                                                    DropdownMenuItem({ Text("Удалить", color = soft.danger) }, { menu = false; store.removeSticker(one) }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = soft.danger) })
                                                }
                                            }
                                            is Int -> StickerView(one, cell.clickable {
                                                store.sendSticker(user, one, ttl.seconds, replyTo)
                                                replyTo = null
                                                stickers = false
                                            })
                                            else -> Column(
                                                cell.background(tone.wash).clickable(onClickLabel = "Сделать свой стикер") { stickerPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                                                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
                                            ) {
                                                Icon(Icons.Rounded.Add, null, Modifier.size(28.dp), tint = tone.text())
                                                Text("Свой", color = tone.text(), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            photo?.let { msg -> key(msg.id) { PhotoViewer(msg.id, store.mediaFile(msg.id)) { photo = null } } }
            movie?.let { MovieViewer(store.mediaFile(it.id), it.preview) { movie = null } }
        }
    }

    if (circling) CircleRecorder(tone, hold, { circling = false }) { file ->
        circling = false
        store.sendCircle(user, file, ttl.seconds, replyTo)
        replyTo = null
    }
    making?.let { picture -> StickerMaker(picture, { making = null }) { making = null; store.addSticker(it) } }
    selecting?.let { msg ->
        AlertDialog(
            { selecting = null }, title = { Text("Выдели нужное", fontSize = 17.sp) },
            text = { SelectionContainer { Text(msg.text, Modifier.verticalScroll(rememberScrollState()), color = soft.ink, fontSize = 16.sp, lineHeight = 22.sp) } },
            confirmButton = { TextButton({ selecting = null }) { Text("Готово") } }
        )
    }
    if (polling) PollSheet({ polling = false }) { question, options -> store.sendPoll(user, question, options) }
    if (showGroup) GroupSheet(store, user, { showGroup = false; gallery = true }) { showGroup = false }
    if (gallery) GallerySheet(store, user, { msg ->
        if (msg.kind != "photo" && !store.isHere(msg)) store.download(user, msg.id) else {
            gallery = false
            when (msg.kind) { "photo" -> photo = msg; "video" -> movie = msg; else -> fileCard = msg }
        }
    }) { gallery = false }
    fileCard?.let { FileSheet(store, it) { fileCard = null } }
    if (forwarding.isNotEmpty()) ForwardSheet(store, forwarding, { forwarding = emptyList() }) { chosen = emptySet() }
    if (deleting.isNotEmpty()) {
        val everywhere = deleting.all { it.mine } && !saved || store.isAdmin(user)
        fun remove(forBoth: Boolean) {
            deleting.forEach { store.delete(user, it, forBoth) }
            deleting = emptyList()
            chosen = emptySet()
        }
        AlertDialog(
            onDismissRequest = { deleting = emptyList() },
            title = { Text(if (deleting.size == 1) "Удалить сообщение?" else "Удалить выбранные сообщения: ${deleting.size}?") },
            text = { if (everywhere && group == null) Text("У собеседника тоже исчезнет, если выбрать «У обоих»") },
            confirmButton = {
                Row {
                    TextButton(onClick = { remove(false) }) { Text("У меня", color = soft.danger) }
                    if (everywhere) TextButton(onClick = { remove(true) }) { Text(if (group != null) "У всех" else "У обоих", color = soft.danger) }
                }
            },
            dismissButton = { TextButton(onClick = { deleting = emptyList() }) { Text("Отмена") } }
        )
    }
}

/** Something from another app: which chat gets it */
@Composable
fun ShareSheet(store: ChatStore, onClose: () -> Unit, onChat: (String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose, containerColor = LocalSoft.current.paper) {
        Text("Кому отправить", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
            itemsIndexed(store.rooms.filter { !store.isBlocked(it.user) && !it.left }.sortedByDescending { it.updated }, key = { _, r -> r.user }) { _, room ->
                Row(
                    Modifier.fillMaxWidth().clickable { onChat(room.user) }.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    ChatAvatar(store, room.user, 42.dp)
                    Text(store.name(room.user), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Several messages to several chats */
@Composable
private fun ForwardSheet(store: ChatStore, list: List<OnlineMessage>, onClose: () -> Unit, onSent: () -> Unit) {
    val soft = LocalSoft.current
    var to by remember { mutableStateOf<Set<String>>(emptySet()) }
    var named by remember { mutableStateOf(true) }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = soft.paper) {
        Text("Кому переслать", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            itemsIndexed(store.rooms.filter { !store.isBlocked(it.user) && !it.left }.sortedByDescending { it.updated }, key = { _, r -> r.user }) { _, room ->
                val on = room.user in to
                Row(
                    Modifier.fillMaxWidth().semantics { selected = on }.clickable { to = if (on) to - room.user else to + room.user }.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    ChatAvatar(store, room.user, 42.dp)
                    Text(store.name(room.user), Modifier.weight(1f), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (on) Icon(Icons.Rounded.Check, null, Modifier.size(22.dp), tint = soft.brand)
                }
            }
        }
        Column(Modifier.padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardGroup { SwitchRow("Имя автора", Icons.Outlined.Person, named) { named = it } }
            BigButton("Переслать", to.isNotEmpty()) {
                to.forEach { chat -> list.forEach { store.forward(it, chat, named) } }
                onSent()
                onClose()
            }
        }
    }
}

@Composable
private fun GlassField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier, maxLines: Int, end: @Composable RowScope.() -> Unit = {}) {
    val soft = LocalSoft.current
    BasicTextField(
        value, onChange, modifier, maxLines = maxLines, singleLine = maxLines == 1,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences), cursorBrush = SolidColor(soft.brand),
        textStyle = LocalTextStyle.current.copy(color = soft.ink, fontSize = 16.sp, lineHeight = 21.sp)
    ) { field ->
        Row(Modifier.heightIn(min = 46.dp).glass(RoundedCornerShape(23.dp)), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(hint, color = soft.quiet, fontSize = 16.sp, lineHeight = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
            end()
        }
    }
}

@Composable
private fun FieldButton(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) {
        icon()
    }
}

@Composable
private fun AttachButton(tone: Tone, ttl: TTLOption, onTtl: (TTLOption) -> Unit, onPhoto: () -> Unit, onVideo: () -> Unit, onFile: () -> Unit, onCamera: (video: Boolean) -> Unit, onPoll: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Box {
        GlassButton("Прикрепить", tone.text(), { open = true }) {
            if (ttl == TTLOption.OFF) Turning("plus", open, "Прикрепить", it) else Icon(Icons.Outlined.Timer, "Прикрепить", Modifier.size(21.dp), tint = it)
        }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Фото") }, { open = false; onPhoto() }, leadingIcon = { Icon(Icons.Outlined.Photo, null) })
            DropdownMenuItem({ Text("Видео") }, { open = false; onVideo() }, leadingIcon = { Icon(Icons.Outlined.Videocam, null) })
            DropdownMenuItem({ Text("Файл") }, { open = false; onFile() }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null) })
            if (onPoll != null) DropdownMenuItem({ Text("Опрос") }, { open = false; onPoll() }, leadingIcon = { Icon(Icons.Outlined.BarChart, null) })
            DropdownMenuItem({ Text("Снять фото") }, { open = false; onCamera(false) }, leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) })
            DropdownMenuItem({ Text("Снять видео") }, { open = false; onCamera(true) }, leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) })
            Text("Самоуничтожение", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), color = LocalSoft.current.quiet, fontSize = 13.sp)
            TTLOption.entries.forEach { option ->
                DropdownMenuItem({ Text(option.label) }, { open = false; onTtl(option) }, trailingIcon = { if (option == ttl) Icon(Icons.Rounded.Check, "Выбрано") })
            }
        }
    }
}

private fun clock(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)

/** The finger on the record button also steers the circle recorder, which stands in its own window */
class CircleHold {
    enum class State { FREE, HELD, SEND, CANCEL }
    var state by mutableStateOf(State.FREE)
    var rise by mutableFloatStateOf(0f)
    var aside by mutableStateOf(false)
}

fun holdHint(rise: Float, aside: Boolean) = if (rise >= 1f) "Отпусти: запись закрепится" else if (aside) "Отпусти: запись удалится" else "Влево: отмена, вверх: закрепить"

/**
 * A tap changes the microphone to the camera and back. Hold to record: letting go sends it, on the left deletes it, at the lock leaves it recording.
 * Holding again takes a locked recording off the lock.
 */
@Composable
private fun RowScope.Recorder(voice: Voice, tone: Tone, fromArrow: Boolean, hold: CircleHold, onCircle: () -> Unit, onClip: (VoiceClip) -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val touch = LocalHapticFeedback.current
    val circle = Pref.on(Pref.CIRCLE)
    var turned by remember { mutableStateOf(false) } // the camera has been on the button, so its icon goes on from there
    var locked by remember { mutableStateOf(false) }
    var rise by remember { mutableFloatStateOf(0f) } // 0..1 on the way to the lock
    var aside by remember { mutableStateOf(false) } // far enough to the left to delete
    var bins by remember { mutableIntStateOf(0) } // the lid opens first, then the recording is gone
    val scope = rememberCoroutineScope()
    val send by rememberUpdatedState(onClip)
    val film by rememberUpdatedState(onCircle)
    fun granted(what: String) = ContextCompat.checkSelfPermission(context, what) == PackageManager.PERMISSION_GRANTED
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        Toast.makeText(context, if (ok) "Удерживай микрофон, чтобы записать" else "Без доступа к микрофону голосовое не записать", Toast.LENGTH_SHORT).show()
    }
    fun begin(): Boolean {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return false
        }
        locked = false
        return voice.start()
    }
    fun finish() {
        bins = 0
        locked = false
        voice.finish()?.let { send(it) }
    }
    fun cancel() {
        bins = 0
        locked = false
        voice.cancel()
    }
    /** Without the finger the recorder shows its own buttons */
    fun open(held: Boolean) {
        hold.rise = 0f
        hold.aside = false
        hold.state = if (held) CircleHold.State.HELD else CircleHold.State.FREE
        film()
    }
    fun change() {
        turned = true
        val next = !Pref.on(Pref.CIRCLE)
        Pref.set(Pref.CIRCLE, next)
        Toast.makeText(context, if (next) "Удерживай, чтобы снять кружок" else "Удерживай, чтобы записать голос", Toast.LENGTH_SHORT).show()
    }

    if (voice.recording) {
        if (locked) GlassButton("Удалить запись", soft.danger, { if (bins == 0) { bins++; scope.launch { if (!Pref.calm) delay(620); if (bins > 0) cancel() } } }) { Playing("bin", bins, "Удалить запись", it) }
        Row(Modifier.weight(1f).height(46.dp).glass(CircleShape).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val heard = voice.playingId == Voice.DRAFT
            if (locked) Box(Modifier.size(32.dp).clip(CircleShape).clickable(onClickLabel = "Прослушать запись") { voice.hearDraft() }, contentAlignment = Alignment.Center) { Turning("play", heard, if (heard) "Остановить" else "Прослушать запись", tone.text()) }
            if (voice.draft == null) Box(Modifier.size(8.dp).background(soft.danger, CircleShape))
            Text(clock(voice.seconds), fontSize = 16.sp)
            val clip = voice.draft
            if (clip != null) WaveBars(voice, clip.wave, heard, soft.ink, Modifier.weight(1f)) else Text(
                if (locked) "Удерживай, чтобы открепить" else holdHint(rise, aside), Modifier.weight(1f), textAlign = TextAlign.End,
                color = if (aside) soft.danger else soft.quiet, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (locked && voice.draft == null) Icon(Icons.Rounded.Lock, "Запись закреплена", Modifier.size(16.dp), tint = soft.quiet)
        }
    }
    val kept = voice.recording && locked
    val title = if (kept) "Отправить запись" else if (circle) "Записать кружок" else "Голосовое сообщение"
    Box {
        if (voice.recording && !locked) {
            val caught = rise >= 1f
            Column(
                Modifier.matchParentSize().wrapContentSize(unbounded = true).offset(y = (-82).dp).size(46.dp, 76.dp)
                    .background(if (caught) tone.fill else soft.card, CircleShape).padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween
            ) {
                Turning("lock", caught, null, if (caught) Color.White else soft.ink)
                Icon(Icons.Rounded.KeyboardArrowUp, null, Modifier.size(20.dp).offset(y = (-6 * rise).dp), tint = if (caught) Color.White else soft.quiet)
            }
        }
        Box(
            Modifier.scale(if (voice.recording && !locked) 1.2f else 1f).size(46.dp).background(tone.fill, CircleShape)
                .semantics {
                    contentDescription = title
                    role = Role.Button
                    onClick(title) { if (voice.recording) finish() else if (Pref.on(Pref.CIRCLE)) open(false) else if (begin()) locked = true; true }
                    customActions = listOf(CustomAccessibilityAction(if (circle) "Переключить на голосовое" else "Переключить на кружок") { if (!voice.recording) change(); true })
                }
                .pointerInput(Unit) {
                    val up = with(density) { 60.dp.toPx() }
                    val left = with(density) { 90.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        if (bins > 0) return@awaitEachGesture
                        val again = voice.recording && locked // the finger came back to a locked recording
                        var filming = false
                        var last = down.position
                        var at = down.uptimeMillis
                        /** True when the finger is up, null when the system took it away */
                        suspend fun AwaitPointerEventScope.next(): Boolean? {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return null
                            last = change.position
                            at = change.uptimeMillis
                            val released = change.changedToUp()
                            if (!released && change.isConsumed) return null
                            change.consume()
                            return released
                        }
                        // A short touch is a tap
                        var gone = false
                        val tapped = withTimeoutOrNull(180) {
                            var end = next()
                            while (end == false) end = next()
                            gone = end == null
                            true
                        } == true
                        if (gone) return@awaitEachGesture
                        if (tapped) {
                            if (again) finish() else change()
                            return@awaitEachGesture
                        }
                        rise = 0f
                        aside = false
                        if (again && voice.draft != null) { // already stopped, letting go sends it
                            var end = next()
                            while (end == false) end = next()
                            if (end == true) finish()
                            return@awaitEachGesture
                        }
                        if (again) locked = false
                        else if (Pref.on(Pref.CIRCLE)) {
                            filming = granted(Manifest.permission.CAMERA) && granted(Manifest.permission.RECORD_AUDIO)
                            open(filming)
                            if (!filming) return@awaitEachGesture
                        } else if (!begin()) return@awaitEachGesture
                        touch.performHapticFeedback(HapticFeedbackType.LongPress)
                        while (true) {
                            // The stronger direction wins
                            val high = (down.position.y - last.y) / up
                            val far = (down.position.x - last.x) / left
                            rise = if (high >= far) high.coerceIn(0f, 1f) else 0f
                            aside = far > high && far >= 1f
                            if (filming) { hold.rise = rise; hold.aside = aside }
                            val end = next()
                            if (end == false) continue
                            // A slow phone was late to notice a short tap: the finger itself says how long it was there
                            if (end == true && !again && at - down.uptimeMillis < 180) {
                                if (filming) hold.state = CircleHold.State.CANCEL else cancel()
                                change()
                                rise = 0f
                                aside = false
                                break
                            }
                            // Taken away, for example by a call: the recording is kept
                            val stay = end == null || rise >= 1f
                            if (filming) hold.state = if (stay) CircleHold.State.FREE else if (aside) CircleHold.State.CANCEL else CircleHold.State.SEND
                            else if (stay) locked = voice.recording
                            else if (aside) cancel()
                            else finish()
                            rise = 0f
                            aside = false
                            break
                        }
                    }
                }, contentAlignment = Alignment.Center
        ) {
            // The microphone turns into the arrow on one drawing and into the camera on another. Both begin with the same microphone
            if (kept || !circle && !turned) Turning("send", kept, null, Color.White, 24.dp, from = !turned && !voice.recording && fromArrow)
            else Turning("camera", circle, null, Color.White, 24.dp, from = !turned && circle)
        }
    }
}

private fun sameAuthor(a: OnlineMessage?, b: OnlineMessage) = a != null && a.kind != "note" && a.mine == b.mine && a.sender == b.sender

@Composable
private fun Bubble(
    store: ChatStore, voice: Voice, user: String, msg: OnlineMessage, tone: Tone,
    onReply: () -> Unit, onEdit: () -> Unit, onForward: () -> Unit, onDelete: () -> Unit, onSelect: () -> Unit, onChoose: () -> Unit, onPhoto: (OnlineMessage) -> Unit, album: List<OnlineMessage>, onOpen: () -> Unit, onQuote: (String) -> Unit,
    onCall: () -> Unit, onUser: (String) -> Unit, group: Boolean
) {
    val soft = LocalSoft.current
    val clipboard = LocalClipboardManager.current
    val main = if (msg.mine) Color.White else soft.ink
    val large = remember(msg.text) { msg.largeEmoji }
    val bare = msg.kind == "sticker" || msg.kind == "circle" || large
    val context = LocalContext.current
    var watching by remember(msg.id) { mutableStateOf(false) }
    val quiet = if (msg.mine && !bare) Color.White.copy(alpha = 0.85f) else soft.quiet
    var menu by remember { mutableStateOf(false) }
    var burst by remember { mutableStateOf(false) }
    val counted = msg.mine && msg.kind != "note" && msg.kind != "call" && msg.status >= Status.SENT && ChatStore.isGroup(user)
    var readers by remember { mutableStateOf(false) }
    if (readers) SeenSheet(store, user, msg) { readers = false }
    val love = {
        val emoji = Pref.tap
        burst = emoji == "❤️" && msg.reactions["me"] != emoji && !Pref.calm
        store.react(user, msg, emoji)
    }
    var pull by remember { mutableFloatStateOf(0f) }
    val reach = with(LocalDensity.current) { 64.dp.toPx() }
    val reply by rememberUpdatedState(onReply)

    Box(
        Modifier.arrives(msg).fillMaxWidth().pointerInput(msg.id) {
            detectHorizontalDragGestures(
                onDragEnd = { if (pull < -reach * 0.7f) reply(); pull = 0f },
                onDragCancel = { pull = 0f }
            ) { change, by ->
                val next = (pull + by).coerceIn(-reach, 0f)
                if (next != pull) change.consume()
                pull = next
            }
        }
    ) {
        if (pull < 0) {
            Icon(Icons.AutoMirrored.Outlined.Reply, null, Modifier.align(Alignment.CenterEnd).size(22.dp), tint = tone.text().copy(alpha = -pull / reach))
        }
        Column(
            Modifier.align(if (msg.mine) Alignment.CenterEnd else Alignment.CenterStart).padding(end = if (msg.status == Status.FAILED) 36.dp else 0.dp).offset { IntOffset(pull.roundToInt(), 0) },
            horizontalAlignment = if (msg.mine) Alignment.End else Alignment.Start, verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CompositionLocalProvider(LocalGap provides if (bare) Color.Unspecified else if (msg.mine) tone.fill else soft.card) { Box {
                Column(
                    Modifier.widthIn(max = 300.dp).dusts(msg.id).clip(RoundedCornerShape(if (bare) 4.dp else Pref.corners.toInt().dp)).background(if (bare) Color.Transparent else if (msg.mine) tone.fill else soft.card)
                        .combinedClickable(onClick = {
                            when (msg.kind) {
                                "photo" -> onPhoto(msg)
                                "video", "file" -> onOpen()
                                "call" -> onCall()
                                "text" -> if (counted) readers = true
                                "circle" -> if (store.isHere(msg)) { voice.stopPlaying(); watching = !watching } else store.download(user, msg.id)
                            }
                        }, onLongClick = { menu = true }, onLongClickLabel = "Действия с сообщением",
                            // Media opens on the first tap, so there nothing waits for a second one
                            onDoubleClick = if (msg.kind in listOf("photo", "video", "file", "circle", "call") || Pref.tap.isEmpty()) null else love)
                        .padding(horizontal = if (bare) 2.dp else 13.dp, vertical = if (bare) 2.dp else 9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (group && !msg.mine) Text(store.name(msg.sender), color = store.tone(msg.sender).text(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    msg.forwardedFrom?.let { Text("Переслано: $it", color = quiet, fontSize = 13.sp) }
                    msg.replyText?.let { quote ->
                        Text(
                            quote,
                            Modifier.clip(RoundedCornerShape(12.dp)).background((if (msg.mine) Color.White else tone.fill).copy(alpha = 0.14f))
                                .clickable { msg.replyId?.let(onQuote) }.padding(horizontal = 10.dp, vertical = 6.dp),
                            color = quiet, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                    when (msg.kind) {
                        "photo" -> if (album.size > 1) {
                            Column(Modifier.width(250.dp).clip(RoundedCornerShape(16.dp)), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                // An odd one is wide and comes first
                                val odd = album.size % 2
                                (album.take(odd).chunked(1) + album.drop(odd).chunked(2)).forEach { row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                        row.forEach { one ->
                                            val picture = rememberPhoto(store.mediaFile(one.id))
                                            Box(Modifier.weight(1f).height(if (row.size == 1) 160.dp else 123.dp).onGloballyPositioned { Dust.place("photo-" + one.id, it) }.background(soft.ink.copy(alpha = 0.08f))
                                                .combinedClickable(onClickLabel = "Открыть фото", onLongClick = { menu = true }, onLongClickLabel = "Действия с сообщением") { onPhoto(one) }) {
                                                if (picture != null) Image(picture, "Фото", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                            }
                                        }
                                    }
                                }
                            }
                            msg.caption?.let { LinkText(it, main, 16.sp, 21.sp, Modifier.widthIn(max = 250.dp), onUser) }
                            Footer(album.minBy { it.status }, quiet, Modifier.align(Alignment.End))
                        } else {
                            val picture = rememberPhoto(store.mediaFile(msg.id))
                            val ratio = picture?.let { it.width.toFloat() / it.height } ?: 1f
                            Box(Modifier.onGloballyPositioned { Dust.place("photo-" + msg.id, it) }.width(250.dp).height((250 / ratio).coerceIn(120f, 320f).dp).clip(RoundedCornerShape(16.dp)).background(soft.ink.copy(alpha = 0.08f))) {
                                if (picture != null) Image(picture, "Фото", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            }
                            msg.caption?.let { LinkText(it, main, 16.sp, 21.sp, Modifier.widthIn(max = 250.dp), onUser) }
                            Footer(msg, quiet, Modifier.align(Alignment.End))
                        }
                        "voice" -> VoiceContent(store, voice, msg, tone, main, quiet)
                        "sticker" -> {
                            if (msg.sticker >= 0) StickerView(msg.sticker, Modifier.size(136.dp)) else OwnSticker(store.mediaFile(msg.id), Modifier.size(150.dp))
                            Footer(msg, quiet, Modifier.align(Alignment.End))
                        }
                        "circle" -> {
                            CircleContent(store, msg, watching) { watching = false }
                            Row(Modifier.width(200.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(if (msg.lost) "Больше не хранится" else clock(msg.duration.roundToInt()), color = quiet, fontSize = 12.sp, lineHeight = 15.sp)
                                Footer(msg, quiet)
                            }
                        }
                        "video" -> VideoContent(store, msg, quiet)
                        "file" -> FileContent(store, msg, tone, main, quiet)
                        "poll" -> {
                            PollBody(store, user, msg, main, quiet)
                            Footer(msg, quiet, Modifier.align(Alignment.End))
                        }
                        "call" -> CallContent(msg, tone, main, quiet)
                        else -> if (large) {
                            Text(msg.text, fontSize = 48.sp, lineHeight = 58.sp)
                            Footer(msg, quiet, Modifier.align(Alignment.End))
                        } else TextWithFooter(msg, main, quiet, onUser)
                    }
                }
                if (burst) HeartBurst(Modifier.align(Alignment.BottomEnd).offset(30.dp, 46.dp)) { burst = false }
                DropdownMenu(menu, { menu = false }) {
                    Row(Modifier.padding(horizontal = 6.dp)) {
                        Motion.reactions.forEach { (emoji, film) ->
                            Box(Modifier.size(46.dp).clip(CircleShape).clickable(onClickLabel = emoji) { menu = false; store.react(user, msg, emoji) }, contentAlignment = Alignment.Center) { Playing(film, 1, emoji, null, 38.dp) }
                        }
                    }
                    DropdownMenuItem({ Text("Ответить") }, { menu = false; onReply() }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Reply, null) })
                    if (msg.kind == "text") {
                        DropdownMenuItem({ Text("Скопировать") }, { menu = false; clipboard.setText(AnnotatedString(msg.text)) }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) })
                        DropdownMenuItem({ Text("Выделить текст") }, { menu = false; onSelect() }, leadingIcon = { Icon(Icons.Outlined.TextFields, null) })
                        if (msg.mine && msg.status >= Status.SENT) DropdownMenuItem({ Text("Изменить") }, { menu = false; onEdit() }, leadingIcon = { Icon(Icons.Outlined.Edit, null) })
                    }
                    if (msg.kind == "sticker" && msg.sticker < 0) DropdownMenuItem({ Text("Добавить к своим") }, { menu = false; store.keepSticker(msg) }, leadingIcon = { Icon(Icons.Outlined.EmojiEmotions, null) })
                    if (!LocalSaved.current && (!ChatStore.isGroup(user) || store.may(user, Rights.PIN))) store.room(user)?.let { room ->
                        val pinned = room.pinnedId == msg.id
                        DropdownMenuItem({ Text(if (pinned) "Открепить" else "Закрепить") }, { menu = false; store.pin(user, if (pinned) null else msg) }, leadingIcon = { Icon(Icons.Outlined.PushPin, null) })
                    }
                    if (counted) DropdownMenuItem({ Text("Кто прочитал") }, { menu = false; readers = true }, leadingIcon = { Icon(Icons.Outlined.Person, null) })
                    if (store.isHere(msg)) DropdownMenuItem({ Text("Поделиться") }, { menu = false; shareFile(context, store, msg) }, leadingIcon = { Icon(Icons.Outlined.Share, null) })
                    if (store.canForward(msg)) DropdownMenuItem({ Text("Переслать") }, { menu = false; onForward() }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Forward, null) })
                    DropdownMenuItem({ Text("Выбрать") }, { menu = false; onChoose() }, leadingIcon = { Icon(Icons.Outlined.CheckCircle, null) })
                    DropdownMenuItem({ Text("Удалить", color = soft.danger) }, { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = soft.danger) })
                }
            } }
            if (msg.reactions.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    msg.reactions.toSortedMap().forEach { (who, emoji) ->
                        val film = Motion.reactions[emoji]
                        Box(Modifier.clip(CircleShape).background(soft.card).background(tone.wash).clickable(enabled = who == "me") { store.react(user, msg, emoji) }.padding(horizontal = 8.dp, vertical = 3.dp)) {
                            // Plays when it has just been put, not for every old one on the screen
                            if (film != null) { val turn = remember(emoji) { if (Reacted.fresh(msg.id, who, emoji)) 1 else 0 }; Playing(film, turn, emoji, null, 24.dp) } else Text(emoji, fontSize = 15.sp)
                        }
                    }
                }
            }
            if (msg.status == Status.FAILED) {
                Text("Не доставлено. Повторить", Modifier.clip(CircleShape).clickable { store.retry(user, msg) }.padding(horizontal = 8.dp, vertical = 8.dp), color = soft.danger, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
        if (msg.status == Status.FAILED) {
            Box(
                Modifier.align(Alignment.CenterEnd).size(width = 36.dp, height = 44.dp)
                    .clickable(onClickLabel = "Отправить ещё раз") { store.retry(user, msg) },
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(22.dp).background(Color(0xFFD93A32), CircleShape), contentAlignment = Alignment.Center) {
                    Text("!", color = Color.White, fontSize = 15.sp, lineHeight = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun OwnSticker(file: File, modifier: Modifier) {
    val picture = rememberPhoto(file)
    Box(modifier.semantics { contentDescription = "Свой стикер" }, contentAlignment = Alignment.Center) {
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else if (!file.exists()) Text("Стикер", color = LocalSoft.current.quiet)
    }
}

@Composable
private fun Footer(msg: OnlineMessage, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (msg.ttl > 0) Icon(Icons.Outlined.Timer, "Исчезнет", Modifier.size(12.dp), tint = color)
        Text((if (msg.edited) "изменено " else "") + When.time(msg.time), color = color, fontSize = 12.sp, lineHeight = 15.sp)
        if (msg.mine && msg.status != Status.FAILED && !LocalSaved.current) StatusMark(msg.status, color)
    }
}

/** Short texts share a line with the time, long ones get it underneath. */
@Composable
private fun TextWithFooter(msg: OnlineMessage, main: Color, quiet: Color, onUser: (String) -> Unit) {
    val letters = Pref.letters.toInt()
    val line = (letters * 1.32f).sp
    if (msg.text.length <= 22 && '\n' !in msg.text) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LinkText(msg.text, main, letters.sp, line, Modifier.weight(1f, fill = false), onUser)
            Footer(msg, quiet)
        }
    } else {
        Column(horizontalAlignment = Alignment.End) {
            LinkText(msg.text, main, letters.sp, line, onUser = onUser)
            Footer(msg, quiet)
        }
    }
}

/** The bars of a voice message. While it plays, a finger moves along it */
@Composable
private fun WaveBars(voice: Voice, bars: List<Int>, playing: Boolean, color: Color, modifier: Modifier) {
    var part by remember { mutableFloatStateOf(0f) }
    var finger by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(playing) { while (playing) withFrameNanos { part = voice.position() } }
    Canvas(modifier.height(24.dp).then(if (!playing) Modifier else Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            finger = (down.position.x / size.width).coerceIn(0f, 1f)
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                finger = (change.position.x / size.width).coerceIn(0f, 1f)
                val up = change.changedToUp()
                change.consume()
                if (up) { finger?.let(voice::seek); break }
            }
            finger = null
        }
    })) {
        val wide = 2.5.dp.toPx()
        val step = (size.width - wide) / (bars.size - 1).coerceAtLeast(1)
        val done = finger ?: part
        bars.forEachIndexed { i, level ->
            val high = (4 + 20 * level / 100f).dp.toPx()
            drawRoundRect(
                color.copy(alpha = if (!playing) 0.6f else if ((i + 0.5f) / bars.size <= done) 1f else 0.35f), Offset(i * step, (size.height - high) / 2),
                androidx.compose.ui.geometry.Size(wide, high), androidx.compose.ui.geometry.CornerRadius(wide / 2)
            )
        }
    }
}

@Composable
private fun VoiceContent(store: ChatStore, voice: Voice, msg: OnlineMessage, tone: Tone, main: Color, quiet: Color) {
    val playing = voice.playingId == msg.id
    val seconds = msg.duration.roundToInt()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(if (msg.mine) Color.White else tone.fill)
                .clickable { voice.toggle(msg.id, store.mediaFile(msg.id)) }
                .semantics { contentDescription = if (playing) "Остановить голосовое" else "Слушать голосовое, $seconds секунд" },
            contentAlignment = Alignment.Center
        ) { Turning("play", playing, null, if (msg.mine) tone.fill else Color.White, 24.dp) }
        Column(Modifier.width(168.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            WaveBars(voice, msg.wave.ifEmpty { List(32) { 12 } }, playing, main, Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clock(seconds), color = quiet, fontSize = 12.sp, lineHeight = 15.sp)
                if (playing) Text(if (voice.speed == 1f) "1×" else if (voice.speed == 2f) "2×" else "1,5×", Modifier.clip(CircleShape).background(main.copy(alpha = 0.14f)).clickable(onClickLabel = "Скорость") { voice.nextSpeed() }.padding(horizontal = 8.dp, vertical = 2.dp), color = main, fontSize = 12.sp, lineHeight = 15.sp)
                Footer(msg, quiet)
            }
        }
    }
}

/** Not a message of anyone: a changed key, something that happened in a group */
@Composable
private fun ColumnScope.NoteRow(msg: OnlineMessage, onDelete: () -> Unit) {
    val soft = LocalSoft.current
    Text(
        msg.text, Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 24.dp, vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(soft.card)
            .combinedClickable(onClick = {}, onLongClick = onDelete, onLongClickLabel = "Удалить").padding(horizontal = 16.dp, vertical = 8.dp),
        color = soft.quiet, fontSize = 13.sp, lineHeight = 18.sp, textAlign = TextAlign.Center
    )
}

@Composable
private fun CallContent(msg: OnlineMessage, tone: Tone, main: Color, quiet: Color) {
    val talked = msg.duration > 0
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(44.dp).background(if (msg.mine) Color.White else if (talked) tone.fill else Color(0xFFB3382F), CircleShape), contentAlignment = Alignment.Center) {
            Icon(if (talked || msg.mine) Icons.Rounded.Call else Icons.Rounded.CallMissed, "Перезвонить", Modifier.size(22.dp), tint = if (msg.mine) tone.fill else Color.White)
        }
        Column {
            Text(msg.text, color = main, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (talked) Text(clock(msg.duration.roundToInt()), color = quiet, fontSize = 13.sp, lineHeight = 17.sp)
                Footer(msg, quiet)
            }
        }
    }
}

/** What to do with a file that is already here */
@Composable
private fun FileSheet(store: ChatStore, msg: OnlineMessage, onClose: () -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(uri)!!.use { out -> store.mediaFile(msg.id).inputStream().use { it.copyTo(out) } }
                    true
                } catch (_: Exception) {
                    false
                }
            }
            Toast.makeText(context, if (ok) "Сохранено на телефон" else "Не удалось сохранить", Toast.LENGTH_SHORT).show()
            onClose()
        }
    }
    ModalBottomSheet(onClose, containerColor = soft.paper) {
        Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(msg.text, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(msg.info?.sizeText ?: "", color = soft.quiet)
            BigButton("Сохранить на телефон") { try { save.launch(msg.info?.safeName ?: "file") } catch (_: Exception) { shareFile(context, store, msg) } }
            BigButton("Открыть", soft = true) { onClose(); openFile(context, store, msg) }
            BigButton("Поделиться", soft = true) { onClose(); shareFile(context, store, msg) }
        }
    }
}

private fun transferText(store: ChatStore, msg: OnlineMessage): String? =
    if (msg.lost) "Больше не хранится" else store.transfers[msg.id]?.let { "${if (msg.mine && !msg.ready) "Отправляем" else "Скачиваем"}, ${(it * 100).toInt()}%" }

@Composable
private fun ColumnScope.VideoContent(store: ChatStore, msg: OnlineMessage, quiet: Color) {
    val here = store.isHere(msg)
    val picture = msg.preview?.let { Pictures.avatar(it) }
    val ratio = msg.info?.let { if (it.w > 0 && it.h > 0) it.w.toFloat() / it.h else null } ?: 1f
    Box(
        Modifier.width(250.dp).height((250 / ratio).coerceIn(120f, 320f).dp).clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.25f)),
        contentAlignment = Alignment.Center
    ) {
        if (picture != null) Image(picture, "Видео", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        TransferMark(store.transfers[msg.id], here, msg.lost)
        Text(
            transferText(store, msg) ?: if (here) clock(msg.duration.roundToInt()) else msg.info?.sizeText ?: "",
            Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
            color = Color.White, fontSize = 12.sp, lineHeight = 15.sp
        )
    }
    Footer(msg, quiet, Modifier.align(Alignment.End))
}

@Composable
private fun ColumnScope.FileContent(store: ChatStore, msg: OnlineMessage, tone: Tone, main: Color, quiet: Color) {
    val here = store.isHere(msg)
    val waits = !here && !msg.lost && msg.id !in store.transfers
    val before = remember(msg.id) { here }
    var arrived by remember(msg.id) { mutableStateOf(false) }
    LaunchedEffect(here) { if (here && !before && !msg.mine) { arrived = true; delay(1_400); arrived = false } }
    Row(Modifier.widthIn(min = 190.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(44.dp).background(if (msg.mine) Color.White else tone.fill, CircleShape), contentAlignment = Alignment.Center) {
            val part = store.transfers[msg.id]
            if (waits || part != null || arrived) LoadMotion(part, arrived, if (msg.mine) tone.fill else Color.White, 30.dp)
            else Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null, Modifier.size(22.dp), tint = if (msg.mine) tone.fill else Color.White)
        }
        Column {
            Text(msg.text, color = main, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(transferText(store, msg) ?: msg.info?.sizeText ?: "", color = quiet, fontSize = 13.sp, lineHeight = 17.sp)
        }
    }
    Footer(msg, quiet, Modifier.align(Alignment.End))
}

private fun fileIntent(context: Context, store: ChatStore, msg: OnlineMessage, action: String): Intent {
    val name = msg.info?.safeName ?: "file"
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", store.mediaFile(msg.id), name)
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    val intent = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return if (action == Intent.ACTION_VIEW) intent.setDataAndType(uri, type)
    else intent.setType(type).putExtra(Intent.EXTRA_STREAM, uri).apply { clipData = android.content.ClipData.newRawUri(name, uri) }
}

private fun openFile(context: Context, store: ChatStore, msg: OnlineMessage) = try {
    context.startActivity(fileIntent(context, store, msg, Intent.ACTION_VIEW))
} catch (_: Exception) {
    shareFile(context, store, msg) // nothing opens this type, so at least let it be saved elsewhere
}

private fun shareFile(context: Context, store: ChatStore, msg: OnlineMessage) = try {
    context.startActivity(Intent.createChooser(fileIntent(context, store, msg, Intent.ACTION_SEND), null))
} catch (_: Exception) {
    Toast.makeText(context, "Не удалось открыть файл", Toast.LENGTH_SHORT).show()
}

@Composable
private fun MovieViewer(file: File, preview: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val open = remember { Animatable(if (Pref.calm) 1f else 0f) }
    LaunchedEffect(Unit) { open.animateTo(1f, tween(240, easing = Ease)) }
    var playing by remember { mutableStateOf(false) } // until the first frame the picture from the chat is shown
    val poster = remember(preview) { preview?.let { Pictures.avatar(it) } }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = open.value }.background(Color.Black).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        AndroidView({ ctx ->
            VideoView(ctx).apply {
                val controls = MediaController(ctx)
                controls.setAnchorView(this)
                setMediaController(controls)
                setOnPreparedListener { start() }
                setOnInfoListener { _, what, _ -> if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) playing = true; false }
                setOnErrorListener { _, _, _ -> Toast.makeText(ctx, "Не удалось открыть видео", Toast.LENGTH_SHORT).show(); onClose(); true }
                setVideoPath(file.path)
            }
        }, onRelease = { it.stopPlayback() })
        if (!playing && poster != null) Image(poster, null, Modifier.fillMaxSize().graphicsLayer { scaleX = 0.92f + 0.08f * open.value; scaleY = scaleX }, contentScale = ContentScale.Fit)
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            GlassIcon(Icons.Rounded.Close, "Закрыть", onClick = onClose)
            if (Build.VERSION.SDK_INT >= 29) GlassIcon(Icons.Outlined.Download, "Сохранить в галерею") {
                Toast.makeText(context, if (saveMedia(context, file, true)) "Сохранено в галерею" else "Не удалось сохранить", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** Grows out of the picture in the chat and goes back into it. Closes by pulling down. */
@Composable
private fun PhotoViewer(id: String, file: File, onClose: () -> Unit) {
    val context = LocalContext.current
    val picture = rememberPhoto(file)
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    val open = remember { Animatable(if (Pref.calm) 1f else 0f) }
    var space by remember { mutableStateOf(Rect.Zero) }
    val from = remember { Dust.rect("photo-$id") }
    val ready = picture != null
    LaunchedEffect(ready) { if (ready) open.animateTo(1f, tween(260, easing = Ease)) }
    val close: () -> Unit = {
        scope.launch {
            if (!Pref.calm) { zoom = 1f; open.animateTo(0f, tween(220, easing = Ease)) }
            onClose()
        }
    }
    BackHandler(onBack = close)
    val dim = open.value * (1f - (shift.y / 900f).coerceIn(0f, 0.7f) * (if (zoom == 1f) 1 else 0))
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { space = Rect(it.localToRoot(Offset.Zero), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
            .background(Color.Black.copy(alpha = dim))
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; shift = Offset.Zero }) }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pan = event.calculatePan()
                        val by = event.calculateZoom()
                        if (by != 1f) zoom = (zoom * by).coerceIn(1f, 5f)
                        shift = if (zoom > 1f) shift + pan else Offset(shift.x + pan.x * 0.4f, maxOf(0f, shift.y + pan.y))
                        if (pan != Offset.Zero || by != 1f) event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    if (zoom == 1f) { if (shift.y > 110.dp.toPx()) close() else shift = Offset.Zero }
                }
            }
    ) {
        if (picture != null) Image(
            picture, "Фото",
            Modifier.fillMaxSize().graphicsLayer {
                val back = 1 - open.value
                // The place in the chat, seen from the middle of the screen
                val fit = minOf(size.width / picture.width, size.height / picture.height) * picture.width
                val small = if (from != null && fit > 0) from.width / fit else 0.7f
                val scale = (1 - back) * zoom * (if (zoom == 1f) 1 - (shift.y / 2600f).coerceIn(0f, 0.25f) else 1f) + back * small
                scaleX = scale
                scaleY = scale
                translationX = shift.x * (1 - back) + if (from != null) back * (from.center.x - space.center.x) else 0f
                translationY = shift.y * (1 - back) + if (from != null) back * (from.center.y - space.center.y) else 0f
                alpha = if (from == null) open.value else minOf(1f, open.value * 4)
            },
            contentScale = ContentScale.Fit
        )
        if (open.value > 0.9f) Row(Modifier.fillMaxWidth().statusBarsPadding().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            GlassIcon(Icons.Rounded.Close, "Закрыть", onClick = close)
            if (Build.VERSION.SDK_INT >= 29) GlassIcon(Icons.Outlined.Download, "Сохранить в галерею") {
                Toast.makeText(context, if (saveMedia(context, file, false)) "Сохранено в галерею" else "Не удалось сохранить", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

private fun saveMedia(context: Context, file: File, video: Boolean): Boolean = try {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "pulse_${System.currentTimeMillis()}" + if (video) ".mp4" else ".jpg")
        put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "image/jpeg")
        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/Pulse" else "Pictures/Pulse")
    }
    val uri = context.contentResolver.insert(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
    context.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
    true
} catch (_: Exception) {
    false
}
