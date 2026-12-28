package com.pulsebt.android

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.haze

/** One set of managers for the whole app, so rotating the phone does not open second connections. */
class PulseApplication : Application() {
    lateinit var store: ChatStore
        private set
    lateinit var voice: Voice
        private set

    override fun onCreate() {
        super.onCreate()
        val secure = SecureStore(this)
        val crypto = CryptoHelper(secure)
        Pref.start(this)
        Net.start(secure)
        val auth = AuthManager(this, secure, crypto)
        Api.token = { auth.token }
        store = ChatStore(this, crypto, auth, MyProfile(this))
        Calls.setup(this, store)
        AppLock.locked = Pref.on(Pref.LOCK)
        voice = Voice(this)
    }
}

class MainActivity : ComponentActivity() {
    private val pulse get() = application as PulseApplication
    private val store get() = pulse.store
    private val openChat = mutableStateOf<String?>(null)
    private val answerCall = mutableStateOf(false)
    private val version by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val ticker = Handler(Looper.getMainLooper())
    private val checkUpdates = object : Runnable {
        override fun run() {
            UpdateChecker.checkSilently(applicationContext, version, store.username) { id, text ->
                store.my.announce(id, text)
            }
            ticker.postDelayed(this, 30 * 60_000L) // GitHub allows only 60 requests an hour
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ticker.post(checkUpdates)
        if (savedInstanceState == null) {
            openChat.value = intent.getStringExtra("chat")
            answerCall.value = intent.action == "call:answer"
            if (Build.VERSION.SDK_INT >= 33) permissions.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val prefs = getSharedPreferences("pulse_prefs", Context.MODE_PRIVATE)
        setContent {
            var theme by remember { mutableStateOf(prefs.getString("theme", "system") ?: "system") }
            val dark = isDark(theme)
            LaunchedEffect(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(bars, bars)
            }
            PulseTheme(dark) {
                Box(Modifier.fillMaxSize().background(LocalSoft.current.paper)) {
                    val signedIn = store.auth.isAuthenticated.value
                    LaunchedEffect(signedIn) {
                        if (signedIn) ConnectionService.start(applicationContext) else ConnectionService.stop(applicationContext)
                    }
                    val calling = Calls.stage != Calls.Stage.IDLE
                    LaunchedEffect(calling) { if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(calling); setTurnScreenOn(calling) } }
                    Column(Modifier.fillMaxSize()) {
                        if (Calls.barShown) CallBar(Modifier.statusBarsPadding())
                        Box(Modifier.weight(1f).then(if (Calls.barShown) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)) {
                            if (store.auth.isBanned.value) BannedScreen { store.auth.isBanned.value = false }
                            else if (signedIn && store.auth.waitsForLink.value) LinkScreen(store)
                            else if (signedIn) {
                                Root(theme) {
                                    theme = it
                                    prefs.edit().putString("theme", it).apply()
                                }
                            } else {
                                AuthScreen(store)
                            }
                        }
                    }
                    DustLayer()
                    store.linkRequest?.let { if (!AppLock.locked) LetInSheet(store, it) }
                    if (AppLock.locked) LockScreen()
                    if (calling && !Calls.minimised) {
                        BackHandler { if (Calls.stage != Calls.Stage.INCOMING) Calls.minimised = true }
                        CallScreen(store, answerCall.value) { answerCall.value = false }
                    }
                }
            }
        }
    }

    @Composable
    private fun Root(theme: String, onTheme: (String) -> Unit) {
        var tab by remember { mutableIntStateOf(0) }
        var person by remember { mutableStateOf<String?>(null) }
        var proxy by remember { mutableStateOf(false) }
        val chat = openChat.value
        val open = { user: String ->
            store.open(user)
            person = null
            openChat.value = user
        }

        when {
            chat != null -> ChatScreen(store, pulse.voice, chat, onPerson = { person = it }, onBack = { openChat.value = null })
            else -> {
                BackHandler(tab != 0) { tab = 0 }
                val haze = remember { HazeState() }
                val soft = LocalSoft.current
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().haze(haze, HazeStyle(tint = soft.paper.copy(alpha = 0.62f))).background(soft.paper)) {
                        when (tab) {
                            0 -> ChatsScreen(store, open, { person = it }) { proxy = true; tab = 2 }
                            1 -> MyProfileScreen(store)
                            else -> SettingsScreen(store, theme, version, proxy, onTheme) { proxy = false }
                        }
                    }
                    CompositionLocalProvider(LocalHaze provides haze) {
                        Row(
                            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 10.dp).glass(CircleShape).padding(5.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            TabButton("Чаты", Icons.Outlined.ChatBubbleOutline, tab == 0) { tab = 0 }
                            TabButton("Профиль", Icons.Outlined.Person, tab == 1) { tab = 1 }
                            TabButton("Настройки", Icons.Outlined.Settings, tab == 2) { proxy = false; tab = 2 }
                        }
                    }
                }
            }
        }
        person?.let { user -> PersonSheet(store, user, onMessage = { open(user) }, onClose = { person = null }) }
    }

    @Composable
    private fun TabButton(title: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit) {
        val soft = LocalSoft.current
        val color = if (selected) soft.brand else soft.quiet
        Row(
            Modifier.clip(CircleShape).background(if (selected) soft.brand.copy(alpha = 0.12f) else Color.Transparent)
                .clickable(onClick = onClick).height(46.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(icon, null, Modifier.size(20.dp), tint = color)
            Text(title, color = color, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == "call:answer") answerCall.value = true
        if (intent.action?.startsWith("call") == true) Calls.minimised = false
        intent.getStringExtra("chat")?.let {
            store.open(it)
            openChat.value = it
        }
    }

    override fun onStart() {
        super.onStart()
        store.foreground = true
        Dust.visible = true
        store.relay.reconnectIfNeeded()
        store.active?.let { store.markRead(it) }
    }

    override fun onStop() {
        super.onStop()
        store.foreground = false
        Dust.visible = false
        AppLock.hide()
        store.save(now = true)
    }

    override fun onDestroy() {
        ticker.removeCallbacks(checkUpdates)
        super.onDestroy()
    }
}
