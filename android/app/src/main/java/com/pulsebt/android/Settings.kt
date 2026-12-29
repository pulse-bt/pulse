package com.pulsebt.android

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import kotlin.concurrent.thread

/** What the person chose in the settings. Compose sees every change. */
object Pref {
    private lateinit var app: Context
    private val prefs get() = file("")
    /** These belong to an account, the rest to the phone */
    private val personal get() = setOf(CALLS, UNSEEN, WHO, STRANGERS, ADDS)
    private fun file(key: String, slot: String = Accounts.slot) = app.getSharedPreferences("pulse_prefs" + if (key in personal) Accounts.suffix(slot) else "", Context.MODE_PRIVATE)
    private var turn by mutableIntStateOf(0)

    const val CALLS = "calls_on"
    const val LOW = "calls_low"
    const val HIDE = "hide_ip"
    const val CALM = "calm"
    const val LOCK = "lock"
    const val CIRCLE = "record_circle"
    const val PREVIEW = "note_text"
    const val UNSEEN = "hide_seen"
    const val SECRET = "no_shots"
    const val DENSE = "dense"
    const val THRIFT = "calls_thrift"
    const val WHO = "calls_who"
    const val STRANGERS = "strangers"
    const val ADDS = "adds"

    fun start(context: Context) { app = context }

    fun text(key: String, slot: String = Accounts.slot): String { turn; return file(key, slot).getString(key, if (key == ADDS) "all" else "chats")!! }
    private fun write(key: String, value: String) { file(key).edit().putString(key, value).apply(); turn++ }

    fun on(key: String, slot: String = Accounts.slot): Boolean {
        turn
        return file(key, slot).getBoolean(key, key == CALLS || key == LOW || key == PREVIEW)
    }

    fun set(key: String, on: Boolean, slot: String = Accounts.slot) {
        file(key, slot).edit().putBoolean(key, on).apply()
        turn++
    }

    var who: String
        get() = text(WHO)
        set(value) = write(WHO, value)

    /** Letters of the messages, in sp */
    var letters: String
        get() { turn; return prefs.getString("letters", "16")!! }
        set(value) { prefs.edit().putString("letters", value).apply(); turn++ }

    /** What happens to a first message of a stranger: chats, ask */
    var strangers: String
        get() = text(STRANGERS)
        set(value) = write(STRANGERS, value)

    /** Who can add me to a group: all, chats */
    var adds: String
        get() = text(ADDS)
        set(value) = write(ADDS, value)

    /** Corners of the messages, in dp */
    var corners: String
        get() { turn; return prefs.getString("corners", "20")!! }
        set(value) { prefs.edit().putString("corners", value).apply(); turn++ }

    /** The reaction of a double tap, empty for none */
    var tap: String
        get() { turn; return prefs.getString("tap", "❤️")!! }
        set(value) { prefs.edit().putString("tap", value).apply(); turn++ }

    /** When files load by themselves: always, wifi, never */
    var loads: String
        get() { turn; return prefs.getString("loads", "always")!! }
        set(value) { prefs.edit().putString("loads", value).apply(); turn++ }

    val loadsNow: Boolean get() = when (loads) {
        "never" -> false
        "wifi" -> !app.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
        else -> true
    }

    /** How long the app may be away before it locks, in minutes */
    var lockAfter: String
        get() { turn; return prefs.getString("lock_after", "0")!! }
        set(value) { prefs.edit().putString("lock_after", value).apply(); turn++ }

    /** Also when animations are off in the settings of the phone */
    val calm: Boolean get() = on(CALM) || Settings.Global.getFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}

object AppLock {
    var locked by mutableStateOf(false)
    private var asking = false

    private var left = 0L

    fun hide() {
        if (!Pref.on(Pref.LOCK) || asking) return
        left = android.os.SystemClock.elapsedRealtime()
        if (Pref.lockAfter == "0") locked = true
    }

    /** The app is on the screen again */
    fun back() {
        if (left > 0 && Pref.on(Pref.LOCK) && android.os.SystemClock.elapsedRealtime() - left >= Pref.lockAfter.toLong() * 60_000) locked = true
        left = 0
    }

    fun possible(context: Context) = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    /** Fingerprint, face or the code of the phone */
    fun check(context: Context, title: String, done: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < 28 || !possible(context)) return done(!possible(context))
        if (asking) return
        asking = true
        val builder = BiometricPrompt.Builder(context).setTitle(title)
        if (Build.VERSION.SDK_INT >= 30) builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        else @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= 29) builder.setDeviceCredentialAllowed(true)
        else builder.setNegativeButton("Отмена", context.mainExecutor) { _, _ -> asking = false; done(false) }
        fun end(ok: Boolean) { asking = false; done(ok) }
        try {
            builder.build().authenticate(CancellationSignal(), context.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = end(true)
                override fun onAuthenticationError(code: Int, text: CharSequence?) = end(false)
            })
        } catch (_: Exception) {
            end(false)
        }
    }
}

private enum class Page { MAIN, PROXY, DEVICES, BLOCKED, BANS, CALLS, SIZES }

@Composable
fun SettingsScreen(store: ChatStore, theme: String, version: String, openProxy: Boolean, onTheme: (String) -> Unit, onProxyClosed: () -> Unit) {
    var page by remember { mutableStateOf(if (openProxy) Page.PROXY else Page.MAIN) }
    LaunchedEffect(openProxy) { if (openProxy) page = Page.PROXY }
    val back = { page = Page.MAIN; onProxyClosed() }
    if (page != Page.MAIN) BackHandler(onBack = back)
    when (page) {
        Page.MAIN -> Main(store, theme, version, onTheme) { page = it }
        Page.PROXY -> SubPage("Прокси", back) { ProxyPage(store) }
        Page.DEVICES -> SubPage("Устройства", back) { DevicesPage(store) }
        Page.BLOCKED -> SubPage("Заблокированные", back) { BlockedPage(store) }
        Page.BANS -> SubPage("Блокировки", back) { BansPage() }
        Page.CALLS -> SubPage("Звонки", back) { CallsPage(store) }
        Page.SIZES -> SubPage("Память", back) { SizesPage(store) }
    }
}

@Composable
private fun SubPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp).padding(top = 72.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), content = content
        )
        Row(Modifier.statusBarsPadding().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlassIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад", onClick = onBack)
            Row(Modifier.height(46.dp).glass(CircleShape).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Section(title: String) =
    Text(title, Modifier.padding(start = 6.dp, top = 14.dp), color = LocalSoft.current.quiet, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun Hint(text: String, color: Color = LocalSoft.current.quiet) = Text(text, Modifier.padding(horizontal = 18.dp), color = color, fontSize = 13.sp, lineHeight = 18.sp)

@Composable
private fun Main(store: ChatStore, theme: String, version: String, onTheme: (String) -> Unit, onPage: (Page) -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val auth = store.auth
    val signedIn = auth.isAuthenticated.value
    var walls by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf(false) }
    var copyNote by remember { mutableStateOf("") }
    var stay by remember { mutableStateOf(ConnectionService.wanted(context)) }
    var free by remember { mutableStateOf(ConnectionService.unrestricted(context)) }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { free = ConnectionService.unrestricted(context) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp).padding(top = 20.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Настройки", Modifier.padding(start = 6.dp), fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold)
        if (signedIn) {
            Section("Звонки")
            CardGroup {
                CardRow("Список звонков", Icons.Outlined.History, onClick = { onPage(Page.CALLS) }) { Arrow() }
                SwitchRow("Принимать звонки", Icons.Outlined.Call, Pref.on(Pref.CALLS), moving = { Turning("call", !Pref.on(Pref.CALLS), null, soft.ink) }) { Pref.set(Pref.CALLS, it) }
                if (Pref.on(Pref.CALLS)) {
                    SwitchRow("Ждать звонки в фоне", Icons.Outlined.Bedtime, Calls.background, if (Calls.background) "Включено. Тратит батарею" else "Выключено") { if (it) warning = true else Calls.background = false }
                    if (Calls.background) SwitchRow("Выключать при низком заряде", Icons.Outlined.BatteryAlert, Pref.on(Pref.LOW), "Когда останется меньше 20%") { Pref.set(Pref.LOW, it) }
                    SwitchRow("Скрывать мой IP", Icons.Outlined.VisibilityOff, Pref.on(Pref.HIDE), "Звонок пойдёт через сервер Pulse", moving = { Turning("eye", Pref.on(Pref.HIDE), null, soft.ink) }) { Pref.set(Pref.HIDE, it) }
                    SwitchRow("Экономить трафик", Icons.Outlined.DataUsage, Pref.on(Pref.THRIFT), "Видео в групповом звонке меньше и проще") { Pref.set(Pref.THRIFT, it) }
                    ChoiceRow("Кто может звонить", Icons.Outlined.People, Pref.who, listOf("all" to "Все", "chats" to "Мои чаты", "nobody" to "Никто")) { Pref.who = it }
                }
            }
            Section("Сеть")
            CardGroup {
                CardRow("Прокси", Icons.Outlined.Shield, onClick = { onPage(Page.PROXY) }, note = Net.settings.active?.let { "${it.title}, ${it.host}" } ?: "Выключен") { Arrow() }
                SwitchRow("Сообщения в фоне", Icons.Outlined.Sync, stay) { stay = it; ConnectionService.setWanted(context, it) }
                if (stay && !free) CardRow("Не ограничивать в фоне", Icons.Outlined.BatteryAlert, onClick = {
                    try { battery.launch(ConnectionService.batteryIntent(context)) } catch (_: Exception) { battery.launch(ConnectionService.batteryList) }
                })
            }
        }
        Section("Вид")
        CardGroup {
            ChoiceRow("Тема", Icons.Outlined.DarkMode, theme, listOf("system" to "Системная", "light" to "Светлая", "dark" to "Тёмная"), onTheme)
            ChoiceRow("Размер текста", Icons.Outlined.FormatSize, Pref.letters, listOf("14" to "Мелкий", "16" to "Обычный", "18" to "Крупный", "21" to "Очень крупный")) { Pref.letters = it }
            ChoiceRow("Углы сообщений", Icons.Outlined.RoundedCorner, Pref.corners, listOf("12" to "Прямее", "16" to "Мягкие", "20" to "Круглые")) { Pref.corners = it }
            CardRow("Фон чатов", Icons.Outlined.Wallpaper, onClick = { walls = true }) { Arrow() }
            SwitchRow("Плотный список чатов", Icons.Outlined.DensitySmall, Pref.on(Pref.DENSE)) { Pref.set(Pref.DENSE, it) }
            SwitchRow("Меньше движения", Icons.Outlined.Air, Pref.on(Pref.CALM), "Анимации почти выключатся") { Pref.set(Pref.CALM, it) }
        }
        Section("Уведомления")
        CardGroup { SwitchRow("Звук", Icons.Outlined.Notifications, store.my.sound.value, moving = { Turning("bell", !store.my.sound.value, null, soft.ink) }) { store.my.changeSound(it) }
            SwitchRow("Текст в уведомлениях", Icons.Outlined.Visibility, Pref.on(Pref.PREVIEW), "Без него видно только имя") { Pref.set(Pref.PREVIEW, it) }
        }
        Section("Безопасность")
        CardGroup {
            SwitchRow("Вход по отпечатку", Icons.Outlined.Fingerprint, Pref.on(Pref.LOCK), if (AppLock.possible(context)) "Или по коду телефона" else "Сначала поставь на телефон код или отпечаток", AppLock.possible(context) && Build.VERSION.SDK_INT >= 28) { on ->
                AppLock.check(context, if (on) "Включить защиту" else "Выключить защиту") { if (it) Pref.set(Pref.LOCK, on) }
            }
            SwitchRow("Запретить снимки экрана", Icons.Outlined.Screenshot, Pref.on(Pref.SECRET), "И скрыть чаты в списке приложений") { Pref.set(Pref.SECRET, it) }
            if (Pref.on(Pref.LOCK)) ChoiceRow("Блокировать", Icons.Outlined.Lock, Pref.lockAfter, listOf("0" to "Сразу", "1" to "Через минуту", "5" to "Через 5 минут", "60" to "Через час")) { Pref.lockAfter = it }
            if (signedIn) {
                ChoiceRow("Незнакомые", Icons.Outlined.PersonAdd, Pref.strangers, listOf("chats" to "Сразу в чаты", "ask" to "В запросы")) { Pref.strangers = it }
                ChoiceRow("Добавлять в группы", Icons.Outlined.GroupAdd, Pref.adds, listOf("all" to "Все", "chats" to "Мои чаты")) { Pref.adds = it }
                SwitchRow("Скрывать время входа", Icons.Outlined.VisibilityOff, Pref.on(Pref.UNSEEN), "Все увидят «был(а) недавно»") { store.hideSeen(it) }
                CardRow("Устройства", Icons.Outlined.Devices, onClick = { onPage(Page.DEVICES) }, note = if (store.deviceCount > 1) "${store.deviceCount}" else null) { Arrow() }
                CardRow("Заблокированные", Icons.Outlined.Block, onClick = { onPage(Page.BLOCKED) }) { Arrow() }
            }
        }
        if (auth.isAdmin.value) {
            Section("Админ")
            CardGroup { CardRow("Заблокированные аккаунты", Icons.Outlined.PersonOff, onClick = { onPage(Page.BANS) }) { Arrow() } }
        }
        if (signedIn) {
            Section("Чаты")
            CardGroup {
                ChoiceRow("Двойное нажатие", Icons.Outlined.TouchApp, Pref.tap, Motion.reactions.keys.map { it to it } + ("" to "Ничего")) { Pref.tap = it }
                ChoiceRow("Загружать файлы", Icons.Outlined.Download, Pref.loads, listOf("always" to "Всегда", "wifi" to "Только по Wi-Fi", "never" to "По нажатию")) { Pref.loads = it }
                CardRow("Память", Icons.Outlined.Storage, onClick = { onPage(Page.SIZES) }) { Arrow() }
                CardRow("Сохранить копию чатов", Icons.Outlined.CloudUpload, onClick = { copyNote = "Сохраняем…"; store.history { data -> auth.uploadBackup(data) { copyNote = it } } }, note = "Без фото и файлов")
                CardRow("Восстановить чаты", Icons.Outlined.CloudDownload, onClick = { restoring = true })
            }
        }
        if (copyNote.isNotEmpty()) Hint(copyNote)
        var changing by remember { mutableStateOf<Boolean?>(null) } // true: the address
        changing?.let { AccountSheet(auth, it) { changing = null } }
        if (signedIn) {
            Section("Аккаунт")
            CardGroup {
                CardRow("Сменить пароль", Icons.Outlined.Key, onClick = { changing = false }) { Arrow() }
                CardRow("Сменить почту", Icons.Outlined.Mail, onClick = { changing = true }) { Arrow() }
            }
        }
        Spacer(Modifier.height(8.dp))
        CardGroup {
            CardRow(if (signedIn) "Выйти" else "Войти в аккаунт", Icons.AutoMirrored.Outlined.Logout, if (signedIn) soft.danger else soft.ink, { if (signedIn) leaving = true else auth.logout() })
            if (signedIn) CardRow("Удалить аккаунт", Icons.Outlined.Delete, soft.danger, { deleting = true })
        }
        Text("Pulse $version", Modifier.fillMaxWidth(), color = soft.quiet, fontSize = 13.sp, textAlign = TextAlign.Center)
    }

    if (walls) WallSheet(null, store.myTone) { walls = false }
    if (warning) ModalBottomSheet({ warning = false }, containerColor = soft.paper) {
        Column(Modifier.padding(horizontal = 22.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Ждать звонки в фоне", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text("Pulse останется на связи, когда ты его свернёшь, и будет тратить батарею. Некоторые телефоны всё равно закрывают приложения сами, тогда звонок не пройдёт.", color = soft.quiet, textAlign = TextAlign.Center)
            BigButton("Включить") { Calls.background = true; stay = true; ConnectionService.setWanted(context, true); warning = false }
            BigButton("Не сейчас", soft = true) { warning = false }
        }
    }
    if (leaving) Ask("Выйти из аккаунта?", "Чаты останутся на телефоне и откроются, когда ты войдёшь снова.", "Выйти", { leaving = false }) { store.signOut(); auth.signOut(); Accounts.leave(Accounts.current) }
    if (restoring) Ask("Восстановить чаты?", "Чаты на телефоне заменятся сохранённой копией.", "Восстановить", { restoring = false }) {
        copyNote = "Загружаем…"
        auth.loadBackup { data, text -> copyNote = if (data != null && !store.restore(data)) "Эта копия сделана на iPhone, здесь её открыть нельзя" else text }
    }
    if (deleting) DeleteAccount(store) { deleting = false }
}

@Composable
private fun Arrow() = Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp), tint = LocalSoft.current.quiet)

@Composable
fun Ask(title: String, text: String, yes: String, onClose: () -> Unit, onYes: () -> Unit) = AlertDialog(
    onDismissRequest = onClose, title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton(onClick = { onClose(); onYes() }) { Text(yes, color = LocalSoft.current.danger) } },
    dismissButton = { TextButton(onClick = onClose) { Text("Отмена") } }
)

private val secret = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Password)
private val latin = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Uri)

@Composable
private fun DeleteAccount(store: ChatStore, onClose: () -> Unit) {
    val soft = LocalSoft.current
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.imePadding().padding(horizontal = 22.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Удалить аккаунт?", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text("Профиль, копия чатов и все файлы на сервере исчезнут навсегда. Переписка на этом телефоне тоже удалится. Вернуть ничего не получится.", color = soft.quiet)
            SoftField(password, { password = it }, "Пароль", keyboard = secret, visual = PasswordVisualTransformation())
            error?.let { Text(it, color = soft.danger, fontSize = 13.sp) }
            BigButton(if (busy) "Удаляем…" else "Удалить навсегда", password.isNotEmpty() && !busy, danger = true) {
                busy = true
                store.auth.deleteAccount(password) { problem ->
                    busy = false
                    error = problem
                    if (problem == null) { onClose(); store.erase(); store.auth.logout(); Accounts.leave(Accounts.current) }
                }
            }
            BigButton("Отмена", soft = true, onClick = onClose)
        }
    }
}

// Calls and storage

@Composable
private fun CallsPage(store: ChatStore) {
    val soft = LocalSoft.current
    val list = store.rooms.flatMap { room -> store.messages[room.user].orEmpty().filter { it.kind == "call" }.map { room.user to it } }.sortedByDescending { it.second.time }.take(100)
    if (list.isEmpty()) return Hint("Здесь появятся звонки")
    CardGroup {
        list.forEach { (user, msg) ->
            val call = rememberCaller(user)
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Позвонить", onClick = call).padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ChatAvatar(store, user, 42.dp)
                Column(Modifier.weight(1f)) {
                    Text(store.name(user), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val missed = msg.duration <= 0 && !msg.mine
                    Text((if (missed) "Пропущенный" else if (msg.mine) "Исходящий" else "Входящий") + ", " + When.short(msg.time) + (if (When.isToday(msg.time)) "" else " в " + When.time(msg.time)), color = if (missed) soft.danger else soft.quiet, fontSize = 13.sp)
                }
                Icon(Icons.Outlined.Call, null, Modifier.size(20.dp), tint = soft.brand)
            }
        }
    }
}

private fun sizeText(bytes: Long) = if (bytes >= 1_000_000) "%.1f МБ".format(bytes / 1_000_000.0) else "${bytes / 1_000 + 1} КБ"

@Composable
private fun SizesPage(store: ChatStore) {
    val soft = LocalSoft.current
    var list by remember { mutableStateOf<List<Pair<String, Long>>?>(null) }
    var dropping by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { store.sizes { list = it } }
    val all = list ?: return
    if (all.isEmpty()) return Hint("Файлов на телефоне нет")
    Text(sizeText(all.sumOf { it.second }), Modifier.padding(start = 6.dp), fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
    CardGroup {
        all.forEach { (user, size) ->
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                ChatAvatar(store, user, 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(store.name(user), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(sizeText(size), color = soft.quiet, fontSize = 13.sp)
                }
                // Files in "Saved" exist only here
                if (user != ChatStore.SAVED) TextButton({ dropping = user }) { Text("Очистить", color = soft.brand) }
            }
        }
    }
    dropping?.let { user ->
        Ask("Удалить видео и файлы?", "Сообщения и фото останутся. Файлы, которых уже нет на сервере, вернуть не получится.", "Удалить", { dropping = null }) { store.dropFiles(user) { store.sizes { list = it } } }
    }
}

// Proxy

@Composable
private fun ProxyPage(store: ChatStore) {
    val soft = LocalSoft.current
    val net = Net.settings
    val link = store.relay.link
    var editing by remember { mutableStateOf<ProxyServer?>(null) }
    CardGroup {
        SwitchRow(
            "Использовать прокси", Icons.Outlined.Shield, net.on,
            if (net.active == null) (if (net.list.isEmpty()) "Сначала добавь прокси" else "Выключен") else when (link) { Link.READY -> "Подключён"; Link.FAILED -> "Не отвечает"; else -> "Подключаемся…" },
            net.list.isNotEmpty()
        ) { on -> Net.update { it.copy(on = on) } }
    }
    if (net.active != null && link == Link.FAILED) Hint("Напрямую Pulse не подключится, пока прокси включён. Выбери другой или выключи.", soft.danger)
    if (net.list.isNotEmpty()) CardGroup {
        net.list.forEach { proxy ->
            CardRow(
                proxy.host, if (net.chosen == proxy.id) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                onClick = { Net.update { it.copy(chosen = proxy.id) } }, note = "${proxy.title}, порт ${proxy.port}"
            ) { Box(Modifier.size(44.dp).clip(CircleShape).clickable { editing = proxy }, contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Edit, "Изменить", Modifier.size(20.dp), tint = soft.quiet) } }
        }
    }
    CardGroup { CardRow("Добавить прокси", Icons.Rounded.Add, soft.brand, { editing = ProxyServer() }) }
    Hint("Через прокси идут чаты и файлы. Звонки его не поддерживают: они пойдут через сервер Pulse, а собеседник не увидит твой IP.")
    editing?.let { ProxySheet(it) { editing = null } }
}

@Composable
private fun ProxySheet(start: ProxyServer, onClose: () -> Unit) {
    val soft = LocalSoft.current
    val isNew = Net.settings.list.none { it.id == start.id }
    var proxy by remember { mutableStateOf(start) }
    var port by remember { mutableStateOf(if (isNew) "" else "${start.port}") }
    var result by remember { mutableStateOf<String?>(null) }
    var good by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val main = LocalContext.current.mainLooper
    fun ready(): ProxyServer? = proxy.copy(host = proxy.host.trim(), port = port.toIntOrNull() ?: 0).takeIf { it.isValid }.also {
        if (it == null) { good = false; result = "Проверь адрес и порт" }
    }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 20.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (isNew) "Новый прокси" else "Прокси", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth().background(soft.card, CircleShape).padding(4.dp)) {
                ProxyServer.kinds.forEach { kind ->
                    val on = proxy.kind == kind
                    Box(Modifier.weight(1f).height(42.dp).clip(CircleShape).background(if (on) BrandFill else Color.Transparent).clickable { proxy = proxy.copy(kind = kind) }, contentAlignment = Alignment.Center) {
                        Text(kind.uppercase(), color = if (on) Color.White else soft.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftField(proxy.host, { proxy = proxy.copy(host = it) }, "Адрес", Modifier.weight(1f), keyboard = latin)
                SoftField(port, { text -> port = text.filter { it.isDigit() }.take(5) }, "Порт", Modifier.width(108.dp), keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            SoftField(proxy.user, { proxy = proxy.copy(user = it) }, "Логин, если нужен", keyboard = latin)
            SoftField(proxy.password, { proxy = proxy.copy(password = it) }, "Пароль, если нужен", keyboard = secret, visual = PasswordVisualTransformation())
            result?.let { Text(it, color = if (good) OnlineGreen else soft.danger, fontSize = 13.sp) }
            BigButton(if (busy) "Проверяем…" else "Проверить", !busy, soft = true) {
                ready()?.let { test ->
                    busy = true
                    thread {
                        val ms = Net.check(test)
                        android.os.Handler(main).post {
                            busy = false
                            good = ms != null
                            result = if (ms != null) "Работает, ответ за $ms мс" else "Не отвечает. Проверь адрес, порт и протокол"
                        }
                    }
                }
            }
            BigButton(if (isNew) "Добавить и подключить" else "Сохранить") {
                ready()?.let { next ->
                    Net.update { s -> if (isNew) ProxySettings(true, next.id, s.list + next) else s.copy(list = s.list.map { if (it.id == next.id) next else it }) }
                    onClose()
                }
            }
            if (!isNew) BigButton("Удалить", soft = true, danger = true) { Net.update { s -> s.copy(list = s.list.filter { it.id != start.id }) }; onClose() }
        }
    }
}

// Devices

@Composable
private fun DevicesPage(store: ChatStore) {
    val soft = LocalSoft.current
    var list by remember { mutableStateOf<List<JSONObject>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var ending by remember { mutableStateOf<String?>(null) }
    fun load() = Api.call("GET", "/api/sessions") { answer -> error = answer.error; answer.list?.let { list = it; store.countDevices() } }
    LaunchedEffect(store.linkRequest) { load() }
    val all = list
    if (all == null && error == null) CircularProgressIndicator(Modifier.fillMaxWidth().padding(top = 60.dp).wrapContentWidth().size(28.dp), color = soft.brand)
    if (all != null) CardGroup {
        all.forEach { item ->
            val linked = item.optBoolean("linked", true)
            val current = item.optBoolean("current")
            val seen = item.optLong("seen")
            CardRow(
                item.optString("name"), if (item.optString("platform") == "desktop") Icons.Outlined.Computer else Icons.Outlined.Smartphone,
                note = if (current) "Это устройство" else if (!linked) "Ждёт подтверждения" else if (item.optBoolean("online")) "В сети" else "${When.day(seen)}, ${When.time(seen)}"
            ) {
                if (!linked && !item.str("key").isNullOrEmpty()) TextButton({ store.linkRequest = LinkRequest(item.optString("id"), item.optString("name"), item.optString("key")) }) { Text("Открыть") }
                else if (!current) Box(Modifier.size(44.dp).clip(CircleShape).clickable { ending = item.optString("id") }, contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Close, "Выйти на этом устройстве", Modifier.size(20.dp), tint = soft.quiet) }
            }
        }
    }
    if (all != null && all.size > 1) BigButton("Выйти на всех остальных", soft = true, danger = true) { ending = "" }
    error?.let { Hint(it, soft.danger) }
    ending?.let { id ->
        Ask("Выйти на устройстве?", if (id.isEmpty()) "На всех, кроме этого, придётся войти заново." else "Там придётся войти заново.", "Выйти", { ending = null }) {
            Api.call("DELETE", if (id.isEmpty()) "/api/sessions" else "/api/sessions/$id") { answer -> load(); if (!answer.ok) error = answer.error }
        }
    }
}

@Composable
private fun BlockedPage(store: ChatStore) {
    val names = store.blockedNames
    if (names.isEmpty()) return Hint("Здесь пусто. Заблокировать человека можно в его профиле.")
    CardGroup {
        names.forEach { user ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Avatar(store.name(user), store.tone(user), store.people[user]?.photo, 38.dp)
                Text("@$user", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton({ store.setBlocked(user, false) }) { Text("Вернуть") }
            }
        }
    }
}

// Admin. The server checks every action again

@Composable
private fun BansPage() {
    var list by remember { mutableStateOf<List<JSONObject>?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    fun load() = Api.call("GET", "/api/bans") { answer -> if (answer.list != null) list = answer.list else note = answer.error }
    LaunchedEffect(Unit) { load() }
    val all = list ?: emptyList()
    if (list != null && all.isEmpty()) Hint("Никто не заблокирован")
    if (all.isNotEmpty()) CardGroup {
        all.forEach { item ->
            CardRow("@${item.optString("username")}", Icons.Outlined.PersonOff) {
                TextButton({
                    Api.call("DELETE", "/api/bans", JSONObject().put("id", item.optString("id"))) { answer ->
                        note = answer.error ?: "Теперь это @${answer.dict.optString("username")}. Доп. юзы и старое имя, если их заняли, не вернутся"
                        load()
                    }
                }) { Text("Вернуть") }
            }
        }
    }
    note?.let { Hint(it) }
}

@Composable
fun AdminCard(store: ChatStore, person: RemoteUser, onBanned: () -> Unit) {
    val soft = LocalSoft.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var alias by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf(false) }
    fun run(path: String, body: JSONObject, then: () -> Unit = {}) {
        if (busy) return
        busy = true
        Api.call("PUT", path, body) { answer ->
            busy = false
            error = answer.error
            if (answer.ok) { then(); store.withPeer(person.username, refresh = true) }
        }
    }
    val about = { JSONObject().put("username", person.username) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Видно только админу", Modifier.padding(start = 6.dp), color = soft.quiet, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        CardGroup {
            CardRow(if (copied) "Скопировано" else "Айди аккаунта", Icons.Outlined.Tag, onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(person.accountId ?: "")); copied = true }, note = person.accountId)
            Badge.grantable.forEach { badge ->
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    BadgeView(badge, 24.dp)
                    Text(badge.title, Modifier.weight(1f), fontSize = 16.sp)
                    androidx.compose.material3.Switch(badge in person.badges, { on -> run("/api/badges", about().put("badge", badge.key).put("on", on)) })
                }
            }
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                SoftField(alias, { alias = it }, "Выдать доп. юз", Modifier.weight(1f), keyboard = latin)
                if (alias.isNotBlank()) TextButton({ run("/api/aliases", about().put("alias", alias.trim()).put("on", true)) { alias = "" } }) { Text("Выдать") }
            }
            person.extraNames.forEach { name ->
                CardRow("@$name", Icons.Outlined.AlternateEmail) { TextButton({ run("/api/aliases", about().put("alias", name).put("on", false)) }) { Text("Забрать", color = soft.danger) } }
            }
            if (!person.verified) CardRow("Заблокировать аккаунт", Icons.Outlined.PersonOff, soft.danger, { confirming = true })
        }
        error?.let { Hint(it, soft.danger) }
    }
    if (confirming) Ask(
        "Заблокировать @${person.username}?", "Человек сразу вылетит из аккаунта на всех устройствах, его почта больше не подойдёт, а все его юзы станут свободны.",
        "Заблокировать", { confirming = false }
    ) { run("/api/bans", about().put("id", person.accountId ?: ""), onBanned) }
}

// What stands between the person and the chats: a ban, a sign-in that waits for the other device, the app lock

@Composable
fun BannedScreen(onClose: () -> Unit) {
    val soft = LocalSoft.current
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(108.dp).background(soft.danger.copy(alpha = 0.13f), CircleShape), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Block, null, Modifier.size(48.dp), tint = soft.danger) }
        Text("Аккаунт заблокирован", Modifier.padding(top = 10.dp), fontSize = 26.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text("Войти в него больше нельзя, а новый аккаунт на эту почту создать не получится.", color = soft.quiet, textAlign = TextAlign.Center)
        Spacer(Modifier.weight(1f))
        BigButton("Понятно", soft = true, onClick = onClose)
    }
}

@Composable
private fun Signs(text: String?) = Box(Modifier.fillMaxWidth().background(LocalSoft.current.card, androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).padding(vertical = 24.dp, horizontal = 10.dp), contentAlignment = Alignment.Center) {
    Text(text ?: "…", fontSize = 26.sp, lineHeight = 36.sp, textAlign = TextAlign.Center)
}

/** A new password by a code from the mail, or a new address by two codes */
@Composable
private fun AccountSheet(auth: AuthManager, address: Boolean, onClose: () -> Unit) {
    val soft = LocalSoft.current
    var step by remember { mutableIntStateOf(0) }
    var to by remember { mutableStateOf("") }
    var mail by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var fresh by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val digits = KeyboardOptions(keyboardType = KeyboardType.Number)
    val done: (String?) -> Unit = { busy = false; error = it; if (it == null) step = 2 }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.imePadding().padding(horizontal = 22.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (step == 2) (if (address) "Почта изменена" else "Пароль изменён") else if (address) "Сменить почту" else "Сменить пароль", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            when (step) {
                0 -> {
                    Text(if (address) "Отправим код на старую и на новую почту" else "Отправим код на почту аккаунта", color = soft.quiet)
                    if (address) SoftField(mail, { mail = it.trim() }, "Новая почта", keyboard = KeyboardOptions(keyboardType = KeyboardType.Email))
                }
                1 -> {
                    Text(if (address) "Код действует 10 минут" else "Код отправлен на $to и действует 10 минут", color = soft.quiet)
                    SoftField(code, { code = it.filter(Char::isDigit).take(6) }, if (address) "Код с $to" else "Код из письма", keyboard = digits)
                    if (address) SoftField(fresh, { fresh = it.filter(Char::isDigit).take(6) }, "Код с новой почты", keyboard = digits)
                    else {
                        SoftField(password, { password = it }, "Новый пароль, от 6 символов", keyboard = secret, visual = PasswordVisualTransformation())
                        SoftField(again, { again = it }, "Ещё раз", keyboard = secret, visual = PasswordVisualTransformation())
                        if (again.isNotEmpty() && again != password) Text("Пароли не совпадают", color = soft.danger, fontSize = 13.sp)
                    }
                    Text("На других устройствах нужно будет войти заново", color = soft.quiet, fontSize = 13.sp)
                }
                else -> Text("Этот телефон остался в аккаунте, остальные вышли", color = soft.quiet)
            }
            error?.let { Text(it, color = soft.danger, fontSize = 13.sp) }
            when (step) {
                0 -> BigButton("Отправить код", !busy && (!address || "@" in mail)) {
                    busy = true
                    auth.askAccountCode(mail.takeIf { address }) { where, problem -> busy = false; error = problem; if (problem == null) { to = where ?: ""; step = 1 } }
                }
                1 -> BigButton("Сменить", !busy && code.length == 6 && if (address) fresh.length == 6 else password.length >= 6 && password == again) {
                    busy = true
                    if (address) auth.changeEmail(code, fresh, mail, done) else auth.changePassword(code, password, done)
                }
                else -> BigButton("Готово", soft = true, onClick = onClose)
            }
        }
    }
}

@Composable
fun LinkScreen(store: ChatStore) {
    val soft = LocalSoft.current
    val auth = store.auth
    var key by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var replacing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { Api.call("GET", "/api/session") { key = it.dict.str("key") } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(horizontal = 24.dp).padding(top = 64.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Подтверди вход", fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold)
        Text("Открой Pulse на другом своём устройстве и нажми «Впустить». Знаки там и здесь должны совпасть.", color = soft.quiet)
        Signs(key?.let(store.crypto::linkCode))
        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = soft.brand)
            Text("Ждём подтверждения", color = soft.quiet)
        }
        if (auth.statusMessage.value.isNotEmpty()) Text(auth.statusMessage.value, color = soft.danger, fontSize = 13.sp)
        if (replacing) {
            Text("Остальные устройства выйдут из аккаунта. Сообщения, которые ещё не дошли, прочитать не получится, а собеседники увидят, что ключ сменился.", color = soft.quiet, fontSize = 13.sp)
            SoftField(password, { password = it }, "Пароль ещё раз", keyboard = secret, visual = PasswordVisualTransformation())
            BigButton("Войти без другого устройства", password.isNotEmpty() && !auth.isLoading.value, danger = true) { auth.startFresh(password) { store.relay.connect() } }
        } else TextButton({ replacing = true }) { Text("Другого устройства нет") }
        TextButton({ store.signOut(); auth.signOut(); Accounts.leave(Accounts.current) }) { Text("Выйти", color = soft.danger) }
    }
}

/** The first device sees this when somebody signs in with the right password */
@Composable
fun LetInSheet(store: ChatStore, request: LinkRequest) {
    val soft = LocalSoft.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val close = { store.linkRequest = null }
    fun run(method: String, action: String, body: JSONObject?) {
        busy = true
        store.auth.api(method, "/api/sessions/${request.id}$action", body) { answer ->
            busy = false
            error = answer.error
            if (answer.ok) { store.countDevices(); close() }
        }
    }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.padding(horizontal = 22.dp).padding(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Новый вход в аккаунт", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(if (Accounts.list.size > 1) "${request.name}, @${store.username}" else request.name, color = soft.quiet)
            Signs(store.crypto.linkCode(request.key))
            Text("Впускай, только если это ты и на том экране такие же знаки. Если это не ты, отклони и смени пароль.", color = soft.quiet, fontSize = 13.sp, textAlign = TextAlign.Center)
            error?.let { Text(it, color = soft.danger, fontSize = 13.sp) }
            BigButton("Впустить", !busy) {
                val box = store.crypto.sealKey(request.key)
                if (box == null) error = "Не удалось передать ключ" else run("POST", "/approve", JSONObject().put("box", box))
            }
            BigButton("Отклонить", !busy, soft = true, danger = true) { run("DELETE", "", null) }
        }
    }
}

@Composable
fun LockScreen() {
    val context = LocalContext.current
    val open = { AppLock.check(context, "Открыть Pulse") { if (it) AppLock.locked = false } }
    LaunchedEffect(Unit) { open() }
    Box(Modifier.fillMaxSize().background(LocalSoft.current.paper).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(Modifier.width(240.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(44.dp), tint = LocalSoft.current.brand)
            BigButton("Открыть Pulse", soft = true) { open() }
        }
    }
}
