package com.pulsebt.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.RingtoneManager
import android.os.BatteryManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Calls. The two phones agree through signals sealed with the key of the chat, which the server never stores:
 * t (offer, ring, answer, taken, ice, cam, end), sdp, mid, idx, dev, on, why, at. Shared with iOS (Calls.swift).
 * Everything runs on the main thread.
 */
@SuppressLint("StaticFieldLeak") // holds only the application
object Calls {
    enum class Stage { IDLE, CALLING, RINGING, INCOMING, CONNECTING, LIVE, ENDED }

    var stage by mutableStateOf(Stage.IDLE)
        private set
    var user by mutableStateOf("")
        private set
    var ending by mutableStateOf("")
        private set
    var since by mutableStateOf<Long?>(null)
        private set
    var minimised by mutableStateOf(false)
    var muted by mutableStateOf(false)
        private set
    var loud by mutableStateOf(false)
        private set
    var cameraOn by mutableStateOf(false)
        private set
    var peerCameraOn by mutableStateOf(false)
        private set
    var weak by mutableStateOf(false)
        private set
    var localVideo by mutableStateOf<VideoTrack?>(null)
        private set
    var remoteVideo by mutableStateOf<VideoTrack?>(null)
        private set

    private lateinit var app: Context
    /** The account this call belongs to. It may differ from the one on the screen. */
    var store by mutableStateOf<ChatStore?>(null)
        private set
    private val home get() = store!!
    private val main = Handler(Looper.getMainLooper())
    private val device = UUID.randomUUID().toString()
    private val audio by lazy { app.getSystemService(AudioManager::class.java) }
    private val notes by lazy { app.getSystemService(NotificationManager::class.java) }
    val egl: EglBase by lazy { EglBase.create() }
    val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val sound = JavaAudioDeviceModule.builder(app).setUseLowLatency(true).createAudioDeviceModule()
        PeerConnectionFactory.builder().setAudioDeviceModule(sound).setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
            .also { sound.release() } // the factory keeps its own hold on it
    }

    private var call = ""
    private var outgoing = false
    private var reached = false
    private var peerDevice: String? = null
    private var offer: String? = null
    private val waitingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private val finished = ArrayDeque<String>()
    private var timeout: Runnable? = null
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: org.webrtc.AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var capturer: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var tone: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private var near: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    val busy get() = stage != Stage.IDLE && stage != Stage.ENDED
    val barShown get() = busy && minimised || GroupCalls.barShown

    /** Waiting for calls while Pulse is closed costs battery, so only the person can switch it on */
    var background: Boolean
        get() = Pref.on("calls_bg")
        set(value) = Pref.set("calls_bg", value)

    fun setup(context: Context) {
        app = context
        GroupCalls.setup(context)
        notes.createNotificationChannel(NotificationChannel("pulse_calls", "Входящие звонки", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 800, 1200)
        })
        notes.createNotificationChannel(NotificationChannel("pulse_call_live", "Текущий звонок", NotificationManager.IMPORTANCE_LOW))
    }

    fun listen(to: ChatStore) {
        to.relay.onCall = { from, id, payload -> received(to, from, id, payload) }
        to.relay.onCallState = { id, got ->
            // The server answers for each signal; only the offer matters here
            if (to === store && id == call && stage == Stage.CALLING && !reached) { if (got) reached = true else finish("Сейчас не в сети") }
        }
    }

    private fun say(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    private fun allowed(what: String) = ContextCompat.checkSelfPermission(app, what) == PackageManager.PERMISSION_GRANTED

    // Starting and answering. The caller of these functions has asked for the microphone already

    fun start(user: String) {
        if (busy) return
        if (GroupCalls.busy) return say("Сначала заверши текущий звонок")
        store = Accounts.current.store
        if (home.isBlocked(user)) return say("Контакт заблокирован. Сначала разблокируй")
        if (!home.relay.isConnected) return say("Нет связи с сервером")
        if ((home.people[user]?.proto ?: 0) < 3) return say("У собеседника старая версия Pulse, она не умеет звонить")
        (app as PulseApplication).voice.stopPlaying()
        begin(user, UUID.randomUUID().toString(), true, Stage.CALLING)
        CallService.start(app)
        takeSound()
        startTone()
        connect { addTracks(); it.createOffer(described("offer", it), MediaConstraints()) }
        expire(45) { finish("Не отвечает") }
    }

    fun answer() {
        val sdp = offer ?: return
        if (stage != Stage.INCOMING) return
        stage = Stage.CONNECTING
        notes.cancel(CALL_NOTE)
        CallService.start(app)
        takeSound()
        expire(25) { finish("Не удалось соединиться") }
        connect { pc ->
            pc.setRemoteDescription(applied {
                addTracks()
                flushIce()
                pc.createAnswer(described("answer", pc), MediaConstraints())
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    fun hangUp() { if (busy) finish("Звонок завершён") }

    private fun begin(user: String, call: String, outgoing: Boolean, stage: Stage) {
        clean()
        this.user = user
        this.call = call
        this.outgoing = outgoing
        minimised = false
        this.stage = stage
        @Suppress("DEPRECATION") // the Wi-Fi must not doze between the packets
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi = app.getSystemService(WifiManager::class.java)?.createWifiLock(mode, "pulse:call")?.apply { setReferenceCounted(false); acquire() }
    }

    private fun expire(seconds: Int, run: () -> Unit) {
        timeout?.let(main::removeCallbacks)
        val id = call
        timeout = Runnable { if (call == id && busy && stage != Stage.LIVE) run() }.also { main.postDelayed(it, seconds * 1000L) }
    }

    // Signals

    private fun signal(t: String) = JSONObject().put("t", t).put("dev", device)

    fun send(signal: JSONObject, to: String = user, id: String = call, own: ChatStore = home) = own.withPeer(to) { ready, _ ->
        if (ready) own.crypto.encryptOnline(signal.toString().toByteArray(), "online:$to")?.let {
            own.relay.sendCall(to, id, "E2E2:" + Base64.encodeToString(it, Base64.NO_WRAP))
        }
    }

    private fun received(own: ChatStore, from: String, id: String, payload: String) {
        if (own.isBlocked(from)) return
        val cipher = try { Base64.decode(payload.removePrefix("E2E2:"), Base64.DEFAULT) } catch (_: Exception) { return }
        fun open() = own.crypto.decryptOnline(cipher, "online:$from")?.let { try { JSONObject(String(it)) } catch (_: Exception) { null } }
        own.withPeer(from) { _, _ ->
            if (own.isBlocked(from)) return@withPeer
            val signal = open()
            if (signal != null) handle(own, signal, from, id)
            else own.withPeer(from, refresh = true) { _, _ -> if (!own.isBlocked(from)) open()?.let { handle(own, it, from, id) } }
        }
    }

    /** A signal for one account must never touch, or be answered by, a call of another */
    private fun handle(own: ChatStore, signal: JSONObject, from: String, id: String) {
        if (signal.has("g")) { // calls of a group ring only for the account on the screen
            if (own === Accounts.current.store) GroupCalls.handle(signal, from)
            return
        }
        if (own === store) return handle(signal, from, id)
        if (busy) {
            if (signal.optString("t") == "offer") send(signal("end").put("why", "busy"), from, id, own)
            return
        }
        store = own
        handle(signal, from, id)
    }

    private fun handle(signal: JSONObject, from: String, id: String) {
        val dev = signal.str("dev")
        if (signal.optString("t") == "offer") return incoming(signal, from, id)
        if (id != call || from != user || !busy) return
        when (signal.optString("t")) {
            "ring" -> if (stage == Stage.CALLING) stage = Stage.RINGING
            "answer" -> {
                val sdp = signal.str("sdp")
                if (!outgoing || peerDevice != null || sdp == null) return
                peerDevice = dev ?: ""
                send(JSONObject().put("t", "taken").put("dev", peerDevice))
                stopTone()
                stage = Stage.CONNECTING
                expire(25) { finish("Не удалось соединиться") }
                pc?.setRemoteDescription(applied(::flushIce), SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "taken" -> if (!outgoing && dev != device) finish("Ответили на другом устройстве", tell = false)
            "ice" -> {
                val sdp = signal.str("sdp") ?: return
                if (outgoing && peerDevice != null && dev != null && dev != peerDevice) return
                val candidate = IceCandidate(signal.str("mid"), signal.optInt("idx"), sdp)
                if (remoteSet) pc?.addIceCandidate(candidate) else if (waitingIce.size < 200) waitingIce.add(candidate)
            }
            "cam" -> peerCameraOn = signal.optBoolean("on")
            "end" -> {
                // One of several devices declining ends the call; "busy" and "off" only when nobody has answered
                if (peerDevice != null && dev != peerDevice) return
                finish(when (signal.str("why")) { "busy" -> "Занято"; "off" -> "Не принимает звонки"; "declined" -> "Звонок отклонён"; else -> "Звонок завершён" }, tell = false)
            }
        }
    }

    private fun accepts(from: String) = awake(home.slot) && (Pref.text(Pref.WHO, home.slot) == "all" || Pref.text(Pref.WHO, home.slot) == "chats" && home.messages[from].orEmpty().any { it.mine })

    /** Whether this phone may ring now */
    fun awake(slot: String): Boolean {
        if (!Pref.on(Pref.CALLS, slot)) return false
        if (!Accounts.foreground) {
            if (!background) return false
            if (Pref.on(Pref.LOW)) {
                val state = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val plugged = (state?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
                if (!plugged && app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 1..19) return false
            }
        }
        return true
    }

    private fun incoming(signal: JSONObject, from: String, id: String) {
        val sdp = signal.str("sdp")
        if (id in finished || id == call || sdp == null) return
        if (signal.has("at") && abs(System.currentTimeMillis() / 1000.0 - signal.optDouble("at")) > 90) return // an old recorded offer
        fun refuse(why: String) { send(signal("end").put("why", why), from, id) }
        if (!accepts(from)) return refuse("off")
        if (GroupCalls.busy) return refuse("busy")
        if (busy) {
            // Both pressed "call" at once: the smaller id wins on both phones
            if (!outgoing || from != user || peerDevice != null || id >= call) return refuse("busy")
            clean()
        }
        begin(from, id, false, Stage.INCOMING)
        offer = sdp
        send(signal("ring"))
        expire(50) { finish("Пропущенный звонок", tell = false) }
        ring(home.name(user), if (Accounts.list.size > 1) "Звонит на @${home.username}" else "Звонит тебе")
    }

    fun stopRinging() = notes.cancel(CALL_NOTE)

    fun ring(title: String, text: String) {
        val open = PendingIntent.getActivity(app, 20, Intent(app, MainActivity::class.java).setAction("call"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val answer = PendingIntent.getActivity(app, 21, Intent(app, MainActivity::class.java).setAction("call:answer"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val decline = PendingIntent.getBroadcast(app, 22, Intent(app, CallReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = NotificationCompat.Builder(app, "pulse_calls").setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(title).setContentText(text).setCategory(NotificationCompat.CATEGORY_CALL).setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true).setContentIntent(open).setFullScreenIntent(open, true)
            .addAction(0, "Отклонить", decline).addAction(0, "Ответить", answer).build()
        note.flags = note.flags or android.app.Notification.FLAG_INSISTENT // rings until answered
        try { notes.notify(CALL_NOTE, note) } catch (_: SecurityException) {}
    }

    // Connection

    private fun connect(then: (PeerConnection) -> Unit) {
        val id = call
        configuration { config ->
            if (id != call || !busy || pc != null) return@configuration
            if (config == null) return@configuration finish("Скрыть IP сейчас нельзя: сервер для звонков не отвечает")
            val watcher = Watcher()
            val fresh = factory.createPeerConnection(config, watcher) ?: return@configuration finish("Не удалось соединиться")
            watcher.own = fresh
            pc = fresh
            then(fresh)
        }
    }

    /** Nothing when the address has to stay hidden and our relay does not answer */
    fun configuration(done: (PeerConnection.RTCConfiguration?) -> Unit) {
        home.auth.api("GET", "/api/turn") { answer ->
            var relays = false
            val servers = (answer.dict.optJSONArray("servers")?.let { a -> List(a.length()) { a.getJSONObject(it) } } ?: emptyList()).mapNotNull { item ->
                val urls = item.texts("urls").ifEmpty { return@mapNotNull null }
                val builder = PeerConnection.IceServer.builder(urls)
                item.str("username")?.let { relays = true; builder.setUsername(it).setPassword(item.optString("credential")) }
                builder.createIceServer()
            }
            // WebRTC cannot use our proxy, so with a proxy the other side at least never sees this address
            val relayOnly = Pref.on(Pref.HIDE) || Net.settings.active != null
            if (relayOnly && !relays) return@call done(null)
            done(PeerConnection.RTCConfiguration(servers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceTransportsType = if (relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                // After a weak moment catch up instead of staying seconds behind
                audioJitterBufferMaxPackets = 50
                audioJitterBufferFastAccelerate = true
            })
        }
    }

    private class Watcher : PeerConnection.Observer {
        @Volatile var own: PeerConnection? = null
        private fun mine(work: () -> Unit) { main.post { if (own != null && own === pc && busy) work() } }

        override fun onIceCandidate(candidate: IceCandidate) = mine {
            send(signal("ice").put("sdp", candidate.sdp).put("mid", candidate.sdpMid).put("idx", candidate.sdpMLineIndex))
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = mine {
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                    weak = false
                    if (stage != Stage.LIVE) {
                        timeout?.let(main::removeCallbacks)
                        stage = Stage.LIVE
                        since = System.currentTimeMillis()
                        marks = marksOf(pc?.localDescription?.description, pc?.remoteDescription?.description)
                        watchNear()
                        if (cameraOn) send(signal("cam").put("on", true))
                    }
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> weak = true
                PeerConnection.IceConnectionState.FAILED -> finish(if (stage == Stage.LIVE) "Связь прервалась" else "Не удалось соединиться")
                else -> Unit
            }
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            val track = receiver.track() as? VideoTrack ?: return
            mine { remoteVideo = track }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    /** Four pictures made from the keys of both sides. The same on both phones: nobody stands in between */
    var marks by mutableStateOf("")
        private set
    private const val PICTURES = "🐳 🦊 🐼 🐸 🦁 🐙 🦋 🐢 🐝 🦄 🐧 🦉 🐬 🦔 🐌 🦀 🍋 🍒 🍉 🍓 🍍 🥝 🍇 🥕 🌽 🍄 🥐 🧀 🍩 🍪 🍦 🎂 🚀 🚲 🚂 🚁 🛶 🎈 🎁 🎸 🎺 🥁 🎯 🎲 🧩 🏀 🎾 🏆 🌵 🌻 🌙 🌈 🌊 🔔 🔑 💎 🔭 🧲 💡 📎 🧭 ⏰ 🧦 🎩"

    fun marksOf(one: String?, two: String?): String {
        val prints = listOf(one, two).map { sdp -> Regex("a=fingerprint:\\S+ ([0-9A-Fa-f:]+)").find(sdp ?: "")?.groupValues?.get(1)?.uppercase() ?: return "" }.sorted()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(prints.joinToString("|").toByteArray())
        val all = PICTURES.split(" ")
        return (0..3).joinToString(" ") { all[(hash[it].toInt() and 255) % 64] }
    }

    private open class Step : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = failed()
        override fun onSetFailure(error: String?) = failed()
        private val id = call
        private fun failed() { main.post { if (id == call) finish("Не удалось соединиться") } }
    }

    private fun applied(then: () -> Unit) = object : Step() {
        val own = pc
        override fun onSetSuccess() { main.post { if (own != null && own === pc) then() } }
    }

    private fun described(kind: String, own: PeerConnection) = object : Step() {
        override fun onCreateSuccess(sdp: SessionDescription) {
            main.post {
                if (own !== pc) return@post
                // The candidates start right after this, so the description has to leave first
                send(signal(kind).put("sdp", sdp.description).apply { if (kind == "offer") put("at", System.currentTimeMillis() / 1000.0) })
                own.setLocalDescription(applied { if (!cameraOn) videoSender?.setTrack(null, false) }, sdp) // no picture is sent until the camera is on
            }
        }
    }

    private fun flushIce() {
        remoteSet = true
        waitingIce.forEach { pc?.addIceCandidate(it) }
        waitingIce.clear()
    }

    private fun addTracks() {
        val sound = factory.createAudioSource(MediaConstraints())
        audioSource = sound
        audioTrack = factory.createAudioTrack("audio", sound).also { it.setEnabled(!muted); pc?.addTrack(it, listOf("pulse")) }
        val source = factory.createVideoSource(false)
        videoSource = source
        videoTrack = factory.createVideoTrack("video", source).also { videoSender = pc?.addTrack(it, listOf("pulse")) }
    }

    // Controls

    fun toggleMute() {
        muted = !muted
        audioTrack?.setEnabled(!muted)
    }

    fun toggleLoud() = speaker(!loud)

    fun speaker(on: Boolean) {
        loud = on
        if (Build.VERSION.SDK_INT >= 31) {
            val out = if (on) audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } else null
            if (out != null) audio.setCommunicationDevice(out) else audio.clearCommunicationDevice()
        } else @Suppress("DEPRECATION") { audio.isSpeakerphoneOn = on }
        watchNear()
    }

    fun toggleCamera() {
        if (cameraOn) {
            stopCamera()
            videoSender?.setTrack(null, false)
            pc?.setBitrate(30_000, null, 4_000_000)
            cameraOn = false
            localVideo = null
            send(signal("cam").put("on", false))
            watchNear()
            return
        }
        val track = videoTrack ?: return
        if (stage != Stage.LIVE || !startCamera()) return
        videoSender?.setTrack(track, false)
        sharpen()
        cameraOn = true
        localVideo = track
        speaker(true)
        CallService.start(app) // now with the camera
        send(signal("cam").put("on", true))
    }

    /**
     * Without this the picture starts at 300 kbit/s and gets sharp only slowly. Now it starts at full quality and keeps its size:
     * when the network is weak, there are fewer frames, not a blurred picture
     */
    private fun sharpen() {
        pc?.setBitrate(500_000, 2_500_000, 4_000_000)
        val sender = videoSender ?: return
        val now = sender.parameters
        now.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        now.encodings.forEach { it.minBitrateBps = 500_000; it.maxBitrateBps = 3_500_000; it.maxFramerate = 30 }
        sender.parameters = now
    }

    fun flipCamera() { capturer?.switchCamera(null) }

    private fun startCamera(): Boolean {
        val source = videoSource ?: return false
        val cameras = Camera2Enumerator(app)
        val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) } ?: cameras.deviceNames.firstOrNull() ?: return false
        return try {
            val texture = SurfaceTextureHelper.create("camera", egl.eglBaseContext)
            helper = texture
            capturer = cameras.createCapturer(name, null).also { it.initialize(texture, app, source.capturerObserver); it.startCapture(1280, 720, 30) }
            true
        } catch (_: Exception) {
            stopCamera()
            false
        }
    }

    private fun stopCamera() {
        try { capturer?.stopCapture() } catch (_: Exception) {}
        capturer?.dispose()
        capturer = null
        helper?.dispose()
        helper = null
    }

    // Sound

    fun takeSound() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            .also { audio.requestAudioFocus(it) }
    }

    fun giveSound() {
        val old = focus ?: return
        focus = null
        audio.abandonAudioFocusRequest(old)
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else @Suppress("DEPRECATION") { audio.isSpeakerphoneOn = false }
        audio.mode = AudioManager.MODE_NORMAL
    }

    /** The usual dial tone: 425 Hz, one second of sound, four of silence */
    private fun startTone() {
        val rate = 8000
        val wave = ShortArray(rate * 5) { i ->
            val t = i.toDouble() / rate
            if (t >= 1) 0 else (sin(2 * PI * 425 * t) * 0.12 * min(1.0, min(t, 1 - t) / 0.03) * 32767).toInt().toShort()
        }
        tone = try {
            AudioTrack.Builder().setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(wave.size * 2)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).build()
                .apply { write(wave, 0, wave.size); setLoopPoints(0, wave.size, -1); play() }
        } catch (_: Exception) {
            null
        }
    }

    private fun stopTone() {
        tone?.release()
        tone = null
    }

    /** The screen goes dark at the ear, but not on the speaker or with video */
    private fun watchNear() {
        val want = stage == Stage.LIVE && !loud && !cameraOn
        val power = app.getSystemService(PowerManager::class.java)
        if (want && near == null && power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            near = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "pulse:call").apply { acquire(4 * 3600_000L) }
        } else if (!want) {
            near?.let { if (it.isHeld) it.release() }
            near = null
        }
    }

    // End

    private fun finish(text: String, tell: Boolean = true) {
        if (!busy) return
        val seconds = since?.let { (System.currentTimeMillis() - it) / 1000.0 } ?: 0.0
        if (tell) send(signal("end").apply { if (stage == Stage.INCOMING) put("why", "declined") })
        // The caller writes the call into the chat of both, so a phone that was off also learns about it
        if (outgoing) home.logCall(user, seconds)
        finished.addLast(call)
        if (finished.size > 50) finished.removeFirst()
        clean()
        ending = text
        stage = Stage.ENDED
        val id = call
        main.postDelayed({ if (call == id && stage == Stage.ENDED) { stage = Stage.IDLE; minimised = false } }, 1_800)
    }

    private fun clean() {
        timeout?.let(main::removeCallbacks)
        notes.cancel(CALL_NOTE)
        stopTone()
        stopCamera()
        localVideo = null
        remoteVideo = null
        val old = pc
        pc = null
        old?.dispose()
        videoTrack?.dispose()
        audioTrack?.dispose()
        videoSource?.dispose()
        audioSource?.dispose()
        videoTrack = null
        audioTrack = null
        videoSource = null
        audioSource = null
        videoSender = null
        waitingIce.clear()
        remoteSet = false
        offer = null
        peerDevice = null
        reached = false
        since = null
        muted = false
        loud = false
        cameraOn = false
        peerCameraOn = false
        weak = false
        near?.let { if (it.isHeld) it.release() }
        near = null
        wifi?.let { if (it.isHeld) it.release() }
        wifi = null
        giveSound()
        CallService.stop(app)
    }

    private const val CALL_NOTE = 21
}

/** Keeps the microphone working when Pulse is put aside during a call */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 20, Intent(this, MainActivity::class.java).setAction("call"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = NotificationCompat.Builder(this, "pulse_call_live").setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("Идёт звонок").setContentIntent(open).setOngoing(true).setCategory(NotificationCompat.CATEGORY_CALL).build()
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Calls.cameraOn || GroupCalls.cameraOn) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        try { ServiceCompat.startForeground(this, 22, note, type) } catch (_: Exception) { stopSelf() }
        if (!Calls.busy && !GroupCalls.on) stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        fun start(context: Context) = try { ContextCompat.startForegroundService(context, Intent(context, CallService::class.java)); Unit } catch (_: Exception) {}
        fun stop(context: Context) { context.stopService(Intent(context, CallService::class.java)) }
    }
}

/** "Decline" on the notification */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = if (GroupCalls.busy) GroupCalls.leave() else Calls.hangUp()
}

/** Asks for the microphone or the camera, then goes on */
@Composable
fun rememberAccess(what: String, refused: String, then: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val go by rememberUpdatedState(then)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) go() else Toast.makeText(context, refused, Toast.LENGTH_LONG).show()
    }
    return { if (ContextCompat.checkSelfPermission(context, what) == PackageManager.PERMISSION_GRANTED) go() else ask.launch(what) }
}

const val NO_MIC = "Разреши Pulse доступ к микрофону"

@Composable
fun rememberCaller(user: String): () -> Unit = rememberAccess(Manifest.permission.RECORD_AUDIO, NO_MIC) { Calls.start(user) }

@Composable
fun rememberTime(since: Long): String {
    val now by produceState(System.currentTimeMillis(), since) { while (true) { value = System.currentTimeMillis(); delay(500) } }
    val s = maxOf(0, (now - since) / 1000)
    return "%02d:%02d".format(s / 60, s % 60)
}

/** The status bar, unless the bar of a running call already stands below it */
@Composable
fun topInset() = if (Calls.barShown) 0.dp else WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

/** A call is always dark, so the clock and the signal above it are white */
@Composable
fun LightClock() {
    val root = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(root) {
        var context = root.context
        while (context is android.content.ContextWrapper && context !is android.app.Activity) context = context.baseContext
        val bars = (context as? android.app.Activity)?.window?.let { androidx.core.view.WindowCompat.getInsetsController(it, root) }
        val before = bars?.isAppearanceLightStatusBars
        bars?.isAppearanceLightStatusBars = false
        onDispose { if (before != null) bars?.isAppearanceLightStatusBars = before }
    }
}

@Composable
fun CallScreen(store: ChatStore, answerNow: Boolean, onAnswered: () -> Unit) {
    val tone = store.tone(Calls.user)
    val stage = Calls.stage
    val video = Calls.remoteVideo.takeIf { Calls.peerCameraOn }
    val answer = rememberAccess(Manifest.permission.RECORD_AUDIO, NO_MIC) { Calls.answer() }
    val camera = rememberAccess(Manifest.permission.CAMERA, "Разреши Pulse доступ к камере") { Calls.toggleCamera() }
    LightClock()
    LaunchedEffect(answerNow, stage) { if (answerNow && stage == Calls.Stage.INCOMING) { onAnswered(); answer() } }
    // With a picture of the other person nothing stays in front of it for long
    var shown by remember { mutableStateOf(true) }
    val panel = shown || video == null
    val reader = LocalContext.current.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    LaunchedEffect(video != null, shown, Calls.muted, Calls.loud, Calls.cameraOn) {
        if (video == null) shown = true else if (shown && !reader) { delay(4_000); shown = false }
    }

    Box(Modifier.fillMaxSize().background(lerp(tone.fill, Color(0xFF1A191F), 0.72f)).clickable(remember { MutableInteractionSource() }, null, enabled = video != null, onClickLabel = "Показать или убрать кнопки") { shown = !shown }) {
        if (video != null) Surface(video, Modifier.fillMaxSize())
        if (panel) {
            if (video != null) {
                Box(Modifier.fillMaxWidth().height(130.dp).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent))))
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(170.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f)))))
            }
            Column(
                Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 14.dp).padding(top = if (video != null) 10.dp else 80.dp, bottom = if (video != null) 14.dp else 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(if (video != null) 0.dp else 6.dp)
            ) {
                if (video == null) Box(Modifier.padding(bottom = 24.dp), contentAlignment = Alignment.Center) {
                    Waves(Calls.busy)
                    Avatar(store.name(Calls.user), tone, store.people[Calls.user]?.photo, 118.dp)
                }
                Text(store.name(Calls.user), Modifier.padding(horizontal = if (video != null) 52.dp else 0.dp), color = Color.White, fontSize = if (video != null) 17.sp else 32.sp, lineHeight = if (video != null) 22.sp else 38.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val since = Calls.since
                Text(
                    if (since != null) rememberTime(since) + (if (video != null) "" else ", зашифрован") else when (stage) {
                        Calls.Stage.CALLING -> "Вызываем…"
                        Calls.Stage.RINGING -> "Звоним…"
                        Calls.Stage.INCOMING -> "Звонок Pulse"
                        Calls.Stage.CONNECTING -> "Соединяем…"
                        Calls.Stage.ENDED -> Calls.ending
                        else -> ""
                    }, color = Color.White.copy(alpha = 0.85f), fontSize = if (video != null) 14.sp else 16.sp, textAlign = TextAlign.Center
                )
                if (video == null && since != null && Calls.marks.isNotEmpty()) {
                    Text(Calls.marks, Modifier.padding(top = 10.dp), fontSize = 24.sp)
                    Text("Сравните голосом: одинаковые, значит никто не подслушивает", Modifier.widthIn(max = 280.dp), color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.Center)
                }
                if (Calls.weak) Text("Плохая связь", color = Color.White.copy(alpha = 0.85f), fontSize = if (video != null) 13.sp else 15.sp)
                if (Calls.muted && video == null) Text("Микрофон выключен, тебя не слышно", Modifier.padding(top = 10.dp).background(Color.White.copy(alpha = 0.14f), CircleShape).padding(horizontal = 18.dp, vertical = 10.dp), color = Color.White, fontSize = 15.sp)
                Spacer(Modifier.weight(1f))
                Row(Modifier.widthIn(max = if (video != null) 300.dp else 600.dp).fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    val small = video != null
                    if (stage == Calls.Stage.INCOMING) {
                        Round(Icons.Rounded.CallEnd, "Отклонить", Color(0xFFC8433A)) { Calls.hangUp() }
                        Round(Icons.Rounded.Call, "Ответить", Color(0xFF2F8D55)) { answer() }
                    } else if (Calls.busy) {
                        Round(if (Calls.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (Calls.muted) "Включить микрофон" else "Выключить микрофон", on = Calls.muted, small = small) { Calls.toggleMute() }
                        Round(Icons.AutoMirrored.Rounded.VolumeUp, "Громкая связь", on = Calls.loud, small = small) { Calls.toggleLoud() }
                        Round(Icons.Rounded.Videocam, "Камера", on = Calls.cameraOn, enabled = stage == Calls.Stage.LIVE, small = small) { camera() }
                        Round(Icons.Rounded.CallEnd, "Завершить", Color(0xFFC8433A), small = small) { Calls.hangUp() }
                    }
                }
            }
        }
        Calls.localVideo?.let { MyPicture(it, panel, video != null) }
        if (panel && stage != Calls.Stage.INCOMING) Box(Modifier.systemBarsPadding().padding(10.dp).size(48.dp).clip(CircleShape).clickable { Calls.minimised = true }, contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.KeyboardArrowDown, "Свернуть звонок", Modifier.size(30.dp), tint = Color.White)
        }
    }
}

/** My own camera. It moves to any corner, a tap turns the camera around */
@Composable
private fun BoxScope.MyPicture(track: VideoTrack, panel: Boolean, small: Boolean) {
    var right by remember { mutableStateOf(true) }
    var top by remember { mutableStateOf(true) }
    var move by remember { mutableStateOf(Offset.Zero) }
    val reach = with(LocalDensity.current) { 70.dp.toPx() }
    val corner = if (top) { if (right) Alignment.TopEnd else Alignment.TopStart } else if (right) Alignment.BottomEnd else Alignment.BottomStart
    Surface(
        track,
        Modifier.align(corner).systemBarsPadding().padding(14.dp).padding(top = if (top && panel && (small || !right)) 56.dp else 0.dp, bottom = if (!top && panel) 96.dp else 0.dp)
            .offset { IntOffset(move.x.roundToInt(), move.y.roundToInt()) }
            .size(if (small) 90.dp else 108.dp, if (small) 126.dp else 152.dp).clip(RoundedCornerShape(20.dp))
            .pointerInput(Unit) {
                detectDragGestures(onDragEnd = {
                    if (move.x > reach) right = true else if (move.x < -reach) right = false
                    if (move.y > reach) top = false else if (move.y < -reach) top = true
                    move = Offset.Zero
                }, onDragCancel = { move = Offset.Zero }) { change, by -> change.consume(); move += by }
            }
            .clickable(onClickLabel = "Перевернуть камеру") { Calls.flipCamera() }, true
    )
}

@Composable
private fun RowScope.Round(icon: ImageVector, title: String, color: Color? = null, on: Boolean = false, enabled: Boolean = true, small: Boolean = false, run: () -> Unit) {
    Column(Modifier.weight(1f).alpha(if (enabled) 1f else 0.5f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.size(if (small) 54.dp else 64.dp).clip(CircleShape).background(if (on) Color.White else color ?: Color.White.copy(alpha = if (small) 0.26f else 0.17f)).clickable(enabled = enabled, onClickLabel = title, onClick = run),
            contentAlignment = Alignment.Center
        ) { Icon(icon, title, Modifier.size(if (small) 24.dp else 27.dp), tint = if (on) Color(0xFF242226) else Color.White) }
        if (!small) Text(title, color = Color.White, fontSize = 13.sp, lineHeight = 16.sp, textAlign = TextAlign.Center)
    }
}

/** The only animation of a call */
@Composable
private fun Waves(on: Boolean) {
    val calm = Pref.calm
    val time by rememberClock(moving = on)
    if (on && !calm) Canvas(Modifier.size(118.dp)) {
        repeat(3) { i ->
            val part = (time / 2.4f + i / 3f) % 1
            drawCircle(Color.White.copy(alpha = 0.16f * (1 - part)), size.minDimension / 2 * (1 + part * 0.75f))
        }
    }
}

/** The camera of the other side may close in the very moment its picture appears here */
private fun VideoTrack.show(to: org.webrtc.VideoSink) { try { addSink(to) } catch (_: IllegalStateException) {} }

/** A picture over another picture: only a texture keeps its round corners there */
@SuppressLint("ViewConstructor")
private class SmallVideo(context: Context, private val track: VideoTrack) : TextureView(context), TextureView.SurfaceTextureListener {
    private val drawer = EglRenderer("small")

    init {
        drawer.init(Calls.egl.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        surfaceTextureListener = this
        track.show(drawer)
    }

    fun stop() {
        try { track.removeSink(drawer) } catch (_: Exception) {} // the call may be over already
        drawer.release()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        drawer.setLayoutAspectRatio(width / height.coerceAtLeast(1).toFloat())
        drawer.createEglSurface(texture)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) =
        drawer.setLayoutAspectRatio(width / height.coerceAtLeast(1).toFloat())

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        drawer.releaseEglSurface { texture.release() }
        return false // released above, once nothing draws on it
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
}

@Composable
private fun Surface(track: VideoTrack, modifier: Modifier, small: Boolean = false) = key(track) {
    if (small) AndroidView({ SmallVideo(it, track) }, modifier, onRelease = { it.stop() })
    else AndroidView({ context ->
        SurfaceViewRenderer(context).apply {
            init(Calls.egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setMirror(false)
            track.show(this)
        }
    }, modifier, onRelease = {
        try { track.removeSink(it) } catch (_: Exception) {} // the call may be over already
        it.release()
    })
}

@Composable
fun VideoTile(track: VideoTrack, modifier: Modifier) = Surface(track, modifier, true)

@Composable
fun CallBar(modifier: Modifier = Modifier) {
    val many = GroupCalls.barShown
    Row(
        modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().height(46.dp).clip(CircleShape).background(Color(0xFF2F7D50)).clickable { if (many) GroupCalls.minimised = false else Calls.minimised = false }.padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(if (if (many) GroupCalls.muted else Calls.muted) Icons.Rounded.MicOff else Icons.Rounded.Call, null, Modifier.size(20.dp), tint = Color.White)
        Text("Вернуться к звонку", Modifier.weight(1f), color = Color.White)
        (if (many) GroupCalls.since else Calls.since)?.let { Text(rememberTime(it), color = Color.White, fontWeight = FontWeight.SemiBold) }
    }
}
