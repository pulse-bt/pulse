package com.pulsebt.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Chats without internet: Bluetooth and NFC */
@Composable
fun NearbyScreen(mesh: BleMeshManager, nfcStatus: String, onOpenRoom: (ChatRoom) -> Unit, onBack: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var creating by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
            listOf("Рядом", "Чаты", "Эфир").forEachIndexed { i, title ->
                FilterChip(selected = tab == i, onClick = { tab = i }, label = { Text(title) })
            }
        }
        when (tab) {
            0 -> RadarTab(mesh, nfcStatus, onOpenRoom) { creating = true }
            1 -> NearbyChats(mesh, onOpenRoom) { creating = true }
            else -> NearbyChat(mesh, ChatRoom(id = "global", title = "Общий эфир", avatar = "📡", isGroup = true), null)
        }
    }
    if (creating) {
        CreateGroupDialog(mesh, onDismiss = { creating = false }) {
            creating = false
            onOpenRoom(it)
        }
    }
}

@Composable
fun RadarTab(mesh: BleMeshManager, nfcStatus: String, onOpenRoom: (ChatRoom) -> Unit, onCreateGroup: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Pulse", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
                Text("BLE + NFC (Android ↔ Android / iPhone)", fontSize = 13.sp, color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f))
            }
            IconButton(onClick = onCreateGroup) {
                Icon(Icons.Default.GroupAdd, contentDescription = "Создать группу")
            }
        }

        Spacer(Modifier.height(14.dp))

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Default.Nfc, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(34.dp))
                Spacer(Modifier.height(6.dp))
                Text("NFC активен: приложи телефоны спинками", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (nfcStatus.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(nfcStatus, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        val pulsePeers = mesh.nearbyPeers.filter { it.hasPulseApp }
        val otherPeers = mesh.nearbyPeers.filter { !it.hasPulseApp }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(
                    "С приложением Pulse (${pulsePeers.size})",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (pulsePeers.isEmpty()) {
                item {
                    Text(
                        "Ищем устройства с Pulse рядом...",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f)
                    )
                }
            }
            items(pulsePeers) { peer ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onOpenRoom(mesh.openDirectChat(peer)) }
                ) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(peer.avatar, fontSize = 22.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(peer.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            Text(
                                "🔒 ${peer.transportLabel} • ${if (peer.isConnected) "В сети" else "Рядом"}",
                                fontSize = 12.sp,
                                color = if (peer.isConnected) OnlineGreen else MaterialTheme.colorScheme.primary
                            )
                        }
                        Icon(Icons.Default.ChevronRight, null)
                    }
                }
            }

            if (otherPeers.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Другие Bluetooth рядом (${otherPeers.size})",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f)
                    )
                }
                items(otherPeers) { peer ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(peer.avatar, fontSize = 20.sp)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.name, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                                Text("Нет приложения Pulse", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun NearbyChats(mesh: BleMeshManager, onOpenRoom: (ChatRoom) -> Unit, onCreateGroup: () -> Unit) {
    var showCreateStory by remember { mutableStateOf(false) }
    var viewingStory by remember { mutableStateOf<PulseStory?>(null) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("Чаты", fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = { showCreateStory = true }) {
                Text("+ История")
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = onCreateGroup) {
                Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Группа")
            }
        }
        if (mesh.stories.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                mesh.stories.take(5).forEach { story ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable { viewingStory = story }
                    ) {
                        Box(
                            modifier = Modifier.size(50.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(story.authorAvatar, fontSize = 24.sp)
                        }
                        Text(story.authorName, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(mesh.rooms) { room ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onOpenRoom(room) }
                ) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(room.avatar, fontSize = 24.sp)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(room.title, fontWeight = FontWeight.SemiBold)
                            Text(room.lastMessageText, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 1)
                        }
                    }
                }
            }
        }
    }

    if (showCreateStory) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateStory = false },
            title = { Text("Новая история") },
            text = { OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("Текст истории") }) },
            confirmButton = {
                Button(onClick = { mesh.postStory(text); showCreateStory = false }, enabled = text.isNotBlank()) { Text("Опубликовать") }
            },
            dismissButton = { TextButton(onClick = { showCreateStory = false }) { Text("Отмена") } }
        )
    }

    if (viewingStory != null) {
        val s = viewingStory!!
        AlertDialog(
            onDismissRequest = { viewingStory = null },
            title = { Text("${s.authorAvatar} ${s.authorName}") },
            text = { Text(s.text, fontSize = 17.sp) },
            confirmButton = { TextButton(onClick = { viewingStory = null }) { Text("Закрыть") } }
        )
    }
}

@Composable
fun NearbyChat(mesh: BleMeshManager, room: ChatRoom, onBack: (() -> Unit)?) {
    var input by remember { mutableStateOf("") }
    var ttl by remember { mutableStateOf(mesh.defaultTTL.value) }
    val messages = mesh.messagesByChat[room.id].orEmpty()

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
                }
                Text(room.avatar, fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    val fp = mesh.crypto.fingerprint(room.id)
                    Text(if (fp != null) "${room.title} $fp" else room.title, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(if (fp != null) "🔐 ECDH рукопожатие" else if (ttl == TTLOption.OFF) "BLE-чат" else "Таймер: ${ttl.label}", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                IconButton(onClick = {
                    val values = TTLOption.entries
                    ttl = values[(values.indexOf(ttl) + 1) % values.size]
                }) {
                    Icon(Icons.Default.Timer, contentDescription = "Таймер")
                }
                IconButton(onClick = { mesh.clearChat(room.id) }) {
                    Icon(Icons.Default.Delete, contentDescription = "Очистить", tint = Color(0xFFFF6B6B))
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 12.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.isFromMe) Arrangement.End else Arrangement.Start
                ) {
                    Surface(
                        color = if (msg.isFromMe) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant,
                        shape = if (msg.isFromMe) {
                            RoundedCornerShape(topStart = 17.dp, bottomStart = 17.dp, bottomEnd = 6.dp, topEnd = 17.dp)
                        } else {
                            RoundedCornerShape(topStart = 17.dp, bottomStart = 6.dp, bottomEnd = 17.dp, topEnd = 17.dp)
                        },
                        modifier = Modifier.widthIn(max = 280.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            if (!msg.isFromMe) {
                                Text(msg.senderName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Tone.of(msg.senderId).text())
                            }
                            Text(msg.text, fontSize = 16.sp, color = if (msg.isFromMe) Color.White else MaterialTheme.colorScheme.onSurface)
                            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.align(Alignment.End)) {
                                if (msg.ttlSeconds > 0) Text("🔥 ", fontSize = 10.sp)
                                if (msg.isFromMe) {
                                    Text(if (msg.isDelivered) "✓✓" else "✓", fontSize = 11.sp, color = Color.White.copy(alpha = 0.85f))
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Сообщение...") },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(24.dp),
                singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                onClick = {
                    mesh.sendText(input, room.id, ttl)
                    input = ""
                },
                enabled = input.isNotBlank()
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Отправить")
            }
        }
    }
}

@Composable
fun CreateGroupDialog(mesh: BleMeshManager, onDismiss: () -> Unit, onCreated: (ChatRoom) -> Unit) {
    var title by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новая группа") },
        text = {
            Column {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Название группы") })
                Spacer(Modifier.height(10.dp))
                mesh.nearbyPeers.forEach { peer ->
                    val isChecked = selected.contains(peer.id)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (isChecked) selected.remove(peer.id) else selected.add(peer.id)
                        }.padding(vertical = 6.dp)
                    ) {
                        Checkbox(checked = isChecked, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text("${peer.avatar} ${peer.name}")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val members = mesh.nearbyPeers.filter { selected.contains(it.id) }
                    onCreated(mesh.createGroup(title.ifBlank { "Локальная группа" }, members))
                },
                enabled = selected.isNotEmpty()
            ) { Text("Создать") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}
