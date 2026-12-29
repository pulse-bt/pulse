package com.pulsebt.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import org.webrtc.*
import java.util.UUID
import kotlin.math.abs

/**
 * A call of a whole group. There is no server in the middle: every phone is connected with every other one, so sound and
 * picture stay sealed the same way as in a call of two. Shared with iOS (GroupCalls.swift).
 * A group has one call at most, so the id of the group is also the id of the call. Signals travel like those of a call of two:
 * here (I am in the call, repeated every 15 seconds), bye, goffer, ganswer, gice. Of two phones the one with the smaller `dev` makes the offer.
 * Everything runs on the main thread.
 */
@SuppressLint("StaticFieldLeak") // holds only the application
object GroupCalls {
    enum class Stage { IDLE, INCOMING, ON }

    /** One phone in a call */
    data class Seat(
        val id: String, val user: String, val camera: Boolean = false, val muted: Boolean = false, val live: Boolean = false,
        val video: VideoTrack? = null, val since: Long = 0, val seen: Long = 0
    )

    const val LIMIT = 8
    const val ME = "me"

    var stage by mutableStateOf(Stage.IDLE)
        private set
    var key by mutableStateOf("")
        private set
    var since by mutableLongStateOf(0L)
        private set
    /** Who sits in the calls of my groups, also in those I have not joined */
    val running = mutableStateMapOf<String, List<Seat>>()
    var speaking by mutableStateOf<Set<String>>(emptySet())
        private set
    var muted by mutableStateOf(false)
        private set
    var cameraOn by mutableStateOf(false)
        private set
    var localVideo by mutableStateOf<VideoTrack?>(null)
        private set
    var minimised by mutableStateOf(false)

    val on get() = stage == Stage.ON
    val busy get() = stage != Stage.IDLE
    val barShown get() = on && minimised
    val seats: List<Seat> get() = running[key].orEmpty()
    val title: String get() = store.room(key)?.title ?: ""

    private lateinit var app: Context
    /** Always the account on the screen: it cannot be changed during a call */
    private val store get() = Accounts.current.store
    private val main = Handler(Looper.getMainLooper())
    val device: String = UUID.randomUUID().toString()
    private val links = HashMap<String, Link>()
    private var config: PeerConnection.RTCConfiguration? = null
    private var ticking = false
    private var beats = 0
    private var ringUntil = 0L
    private var turn = 0 // grows with every call, so late answers know they are late
    private val declined = HashMap<String, Long>() // group -> when the declined call began
    private val noted = HashMap<String, Long>()
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null

    fun setup(context: Context) { app = context }

    private fun say(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    private fun now() = System.currentTimeMillis()

    // Coming and going. The caller of join has asked for the microphone already

    fun join(group: String) {
        val room = store.room(group) ?: return
        if (on || room.left) return
        if (Calls.busy || stage == Stage.INCOMING && key != group) return say("Сначала заверши текущий звонок")
        if (running[group].isNullOrEmpty() && !store.may(group, Rights.CALL)) return say("Начинать звонок могут только админы")
        if (!store.relay.isConnected) return say("Нет связи с сервером")
        if (running[group].orEmpty().size >= LIMIT) return say("В звонке уже $LIMIT человек")
        (app as PulseApplication).voice.stopPlaying()
        Calls.stopRinging()
        val first = running[group].isNullOrEmpty()
        key = group
        since = running[group].orEmpty().minOfOrNull { it.since } ?: now()
        ringUntil = if (first) now() + 30_000 else 0
        minimised = false
        stage = Stage.ON
        val mine = ++turn
        if (first) note(group, "Ты начинаешь звонок", since)
        CallService.start(app)
        Calls.takeSound()
        Calls.speaker(true)
        val factory = Calls.factory
        val sound = factory.createAudioSource(MediaConstraints())
        audioSource = sound
        audioTrack = factory.createAudioTrack("audio", sound)
        val source = factory.createVideoSource(false)
        videoSource = source
        videoTrack = factory.createVideoTrack("video", source)
        startClock()
        Calls.configuration { fresh ->
            if (!on || turn != mine) return@configuration
            if (fresh == null) {
                say("Скрыть IP сейчас нельзя: сервер для звонков не отвечает")
                return@configuration leave()
            }
            config = fresh
            tellAll()
            seats.forEach(::connect)
        }
    }

    /** Leaves or declines */
    fun leave() {
        if (!busy) return
        if (on) sendAll(signal("bye")) else declined[key] = running[key].orEmpty().minOfOrNull { it.since } ?: now()
        val was = on
        val group = key
        stage = Stage.IDLE
        turn++
        Calls.stopRinging()
        localVideo = null
        running[group]?.let { list -> running[group] = list.map { it.copy(live = false, video = null) } }
        links.values.toList().also { links.clear() }.forEach { it.close() }
        stopCamera()
        videoTrack?.dispose()
        audioTrack?.dispose()
        videoSource?.dispose()
        audioSource?.dispose()
        videoTrack = null
        audioTrack = null
        videoSource = null
        audioSource = null
        config = null
        speaking = emptySet()
        muted = false
        cameraOn = false
        minimised = false
        key = ""
        if (was) {
            Calls.speaker(false)
            Calls.giveSound()
            CallService.stop(app)
        }
    }

    // Signals

    private fun signal(t: String) = JSONObject().put("t", t).put("dev", device)
    private fun here(ring: Boolean = false) = signal("here").put("at", now() / 1000.0).put("cam", cameraOn).put("mute", muted).put("since", since / 1000.0).apply { if (ring) put("ring", true) }
    private fun tellAll() { if (config != null) sendAll(here(now() < ringUntil)) }
    private fun sendAll(signal: JSONObject) = store.peers(key).forEach { send(signal, it) }

    /** The server sees a new id each time, so it cannot tell that these signals belong to one call */
    private fun send(signal: JSONObject, to: String) {
        if (!store.isBlocked(to)) Calls.send(signal.put("g", key.drop(1)), to, UUID.randomUUID().toString(), store)
    }

    fun handle(signal: JSONObject, from: String) {
        val group = "#" + signal.optString("g")
        val dev = signal.str("dev") ?: return
        if (dev == device || dev.length > 64 || from !in store.peers(group)) return
        when (signal.optString("t")) {
            "here" -> {
                val at = signal.optDouble("at", 0.0)
                if (abs(now() / 1000.0 - at) > 90) return // an old recorded signal
                val begun = (signal.optDouble("since", at).coerceIn(at - 86_400, at) * 1000).toLong()
                val fresh = sit(dev, from, group, signal, begun)
                val ring = signal.optBoolean("ring") && store.may(group, Rights.CALL, from)
                if (ring) note(group, "${store.name(from)} начинает звонок", begun)
                if (on && key == group) {
                    since = minOf(since, begun)
                    if (fresh && config != null) send(here(), from)
                    seats.firstOrNull { it.id == dev }?.let(::connect)
                } else if (ring) ring(group, begun)
            }
            "bye" -> stand(dev, group)
            "goffer" -> {
                val sdp = signal.str("sdp") ?: return
                val id = signal.str("p") ?: return
                val ready = config ?: return
                if (!on || key != group || signal.str("to") != device || dev >= device) return
                if (seats.none { it.id == dev }) {
                    if (seats.size >= LIMIT - 1) return
                    sit(dev, from, group, signal, since)
                }
                links.remove(dev)?.close()
                val link = Link(dev, from, id).also { if (!it.open(ready)) return }
                links[dev] = link
                link.pc?.setRemoteDescription(link.step {
                    addTracks(link)
                    link.flush()
                    link.pc?.createAnswer(described("ganswer", link), MediaConstraints())
                }, SessionDescription(SessionDescription.Type.OFFER, sdp))
            }
            "ganswer" -> {
                val link = links[dev] ?: return
                val sdp = signal.str("sdp") ?: return
                if (link.user != from || link.id != signal.str("p") || link.answered) return
                link.answered = true
                link.pc?.setRemoteDescription(link.step(link::flush), SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "gice" -> {
                val link = links[dev] ?: return
                if (link.user == from && link.id == signal.str("p")) link.take(IceCandidate(signal.str("mid"), signal.optInt("idx"), signal.str("sdp") ?: return))
            }
        }
    }

    /** Says whether this phone was not there before */
    private fun sit(dev: String, user: String, group: String, signal: JSONObject, begun: Long): Boolean {
        val list = running[group].orEmpty()
        val old = list.firstOrNull { it.id == dev }
        val seat = (old ?: Seat(dev, user)).let {
            it.copy(user = user, camera = signal.optBoolean("cam", it.camera), muted = signal.optBoolean("mute", it.muted), since = begun, seen = now())
        }
        running[group] = (list.filter { it.id != dev } + seat).sortedBy { it.id }
        startClock()
        return old == null
    }

    private fun stand(dev: String, group: String) {
        val left = running[group].orEmpty().filter { it.id != dev }
        if (left.isEmpty()) running.remove(group) else running[group] = left
        if (key == group) { links.remove(dev)?.close(); tune() }
        if (stage == Stage.INCOMING && key == group && left.isEmpty()) leave()
    }

    private fun note(group: String, text: String, begun: Long) {
        if (abs((noted[group] ?: 0) - begun) < 5_000) return
        noted[group] = begun
        store.note(group, text)
    }

    private fun ring(group: String, begun: Long) {
        if (busy || Calls.busy || store.isMuted(group) || Pref.who == "nobody" || !Calls.awake(store.slot)) return
        if (abs((declined[group] ?: 0) - begun) < 5_000) return
        key = group
        minimised = false
        stage = Stage.INCOMING
        val mine = ++turn
        main.postDelayed({ if (stage == Stage.INCOMING && turn == mine) leave() }, 40_000)
        Calls.ring(title, "Звонок в группе")
    }

    // Connections

    private fun connect(seat: Seat) {
        val ready = config ?: return
        if (!on || seat.id in links || device >= seat.id || links.size >= LIMIT - 1) return
        val link = Link(seat.id, seat.user, UUID.randomUUID().toString())
        if (!link.open(ready)) return
        links[seat.id] = link
        addTracks(link)
        link.pc?.createOffer(described("goffer", link), MediaConstraints())
    }

    private fun addTracks(link: Link) {
        audioTrack?.let { link.pc?.addTrack(it, listOf("pulse")) }
        videoTrack?.let { link.sender = link.pc?.addTrack(it, listOf("pulse")) }
    }

    private fun described(kind: String, link: Link) = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {
            main.post {
                if (links[link.dev] !== link) return@post
                // The candidates start right after this, so the description has to leave first
                send(signal(kind).put("sdp", sdp.description).put("to", link.dev).put("p", link.id), link.user)
                link.pc?.setLocalDescription(link.step(::tune), sdp)
            }
        }
        override fun onCreateFailure(error: String?) { main.post { drop(link) } }
        override fun onSetSuccess() = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private fun drop(link: Link) {
        if (links[link.dev] !== link) return
        links.remove(link.dev)
        edit(link.dev) { it.copy(live = false, video = null) }
        link.close()
        tune()
        // The other side heard of it as well. A new attempt a little later
        main.postDelayed({ seats.firstOrNull { it.id == link.dev }?.let(::connect) }, 2_000)
    }

    private fun edit(dev: String, change: (Seat) -> Seat) { running[key]?.let { list -> running[key] = list.map { if (it.id == dev) change(it) else it } } }

    /** The picture goes to each phone separately, so the more people there are, the smaller it has to be */
    private fun tune() {
        val many = links.size
        val thrift = Pref.on(Pref.THRIFT)
        val rate = if (thrift) 150_000 else if (many <= 1) 1_500_000 else if (many <= 3) 600_000 else 250_000
        links.values.forEach { link ->
            val sender = link.sender ?: return@forEach
            sender.setTrack(if (cameraOn) videoTrack else null, false) // nothing is sent until the camera is on
            if (!cameraOn) {
                if (link.pace != 0) { link.pace = 0; link.pc?.setBitrate(30_000, null, 2_000_000) }
                return@forEach
            }
            if (link.pace != rate) { // starts at full quality instead of climbing to it
                link.pace = rate
                link.pc?.setBitrate(rate / 3, rate, rate + 200_000)
            }
            val now = sender.parameters
            now.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            now.encodings.forEach {
                it.minBitrateBps = rate / 3
                it.maxBitrateBps = rate
                it.maxFramerate = if (thrift || many > 3) 15 else 24
                it.scaleResolutionDownBy = if (thrift || many > 3) 2.0 else 1.0
            }
            sender.parameters = now
        }
    }

    // Every second

    private fun startClock() {
        if (ticking) return
        ticking = true
        main.postDelayed(::tick, 1_000)
    }

    private fun tick() {
        beats++
        running.toMap().forEach { (group, list) ->
            val people = store.peers(group)
            list.forEach { if (it.user !in people || !(it.live && group == key) && now() - it.seen > 40_000) stand(it.id, group) }
        }
        if (on) {
            if (store.peers(key).isEmpty()) leave() // removed from the group, or alone in it
            else {
                if (beats % (if (now() < ringUntil) 5 else 15) == 0) tellAll()
                links.values.toList().forEach { link ->
                    if (link.live) link.listen() else if (now() - link.born > 25_000) drop(link)
                }
            }
        }
        if (on || running.isNotEmpty()) main.postDelayed(::tick, 1_000) else ticking = false
    }

    private fun heard(who: String, level: Double) {
        val loud = on && level > 0.02
        if (loud != who in speaking) speaking = if (loud) speaking + who else speaking - who
    }

    // Controls

    fun toggleMute() {
        muted = !muted
        audioTrack?.setEnabled(!muted)
        tellAll()
    }

    fun toggleCamera() {
        if (!on) return
        if (cameraOn) {
            cameraOn = false
            localVideo = null
            tune()
            stopCamera()
        } else {
            if (!startCamera()) return say("Камера не открылась")
            cameraOn = true
            localVideo = videoTrack
            tune()
            CallService.start(app) // now with the camera
        }
        tellAll()
    }

    fun flipCamera() { capturer?.switchCamera(null) }

    private fun startCamera(): Boolean {
        val source = videoSource ?: return false
        val cameras = Camera2Enumerator(app)
        val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) } ?: cameras.deviceNames.firstOrNull() ?: return false
        return try {
            val texture = SurfaceTextureHelper.create("camera", Calls.egl.eglBaseContext)
            helper = texture
            capturer = cameras.createCapturer(name, null).also { it.initialize(texture, app, source.capturerObserver); it.startCapture(640, 480, 24) }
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

    /** One connection */
    private class Link(val dev: String, val user: String, val id: String) : PeerConnection.Observer {
        val born = System.currentTimeMillis()
        var pc: PeerConnection? = null
        var sender: RtpSender? = null
        var live = false
        var answered = false
        var pace = 0 // bits per second the picture was started with
        private var ready = false
        private val early = mutableListOf<IceCandidate>()

        fun open(config: PeerConnection.RTCConfiguration): Boolean {
            pc = Calls.factory.createPeerConnection(config, this)
            return pc != null
        }
        fun take(candidate: IceCandidate) { if (ready) pc?.addIceCandidate(candidate) else if (early.size < 200) early.add(candidate) }
        fun flush() {
            ready = true
            early.forEach { pc?.addIceCandidate(it) }
            early.clear()
        }
        fun close() {
            val old = pc
            pc = null
            sender = null
            old?.dispose()
        }
        private fun mine(work: () -> Unit) { main.post { if (links[dev] === this) work() } }

        fun step(then: () -> Unit) = object : SdpObserver {
            override fun onSetSuccess() = mine(then)
            override fun onSetFailure(error: String?) = mine { drop(this@Link) }
            override fun onCreateSuccess(sdp: SessionDescription) = Unit
            override fun onCreateFailure(error: String?) = Unit
        }

        fun listen() {
            pc?.getStats { report ->
                fun level(type: String) = report.statsMap.values.filter { it.type == type && it.members["kind"] == "audio" }.maxOfOrNull { (it.members["audioLevel"] as? Number)?.toDouble() ?: 0.0 } ?: 0.0
                val theirs = level("inbound-rtp")
                val own = level("media-source")
                mine { heard(dev, theirs); heard(ME, if (muted) 0.0 else own) }
            }
        }

        override fun onIceCandidate(candidate: IceCandidate) = mine {
            send(signal("gice").put("sdp", candidate.sdp).put("mid", candidate.sdpMid).put("idx", candidate.sdpMLineIndex).put("to", dev).put("p", id), user)
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = mine {
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> { live = true; edit(dev) { it.copy(live = true) } }
                PeerConnection.IceConnectionState.DISCONNECTED -> edit(dev) { it.copy(live = false) }
                PeerConnection.IceConnectionState.FAILED -> drop(this)
                else -> Unit
            }
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            val track = receiver.track() as? VideoTrack ?: return
            mine { edit(dev) { it.copy(video = track) } }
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
}

@Composable
fun rememberGroupCaller(key: String): () -> Unit = rememberAccess(Manifest.permission.RECORD_AUDIO, NO_MIC) { GroupCalls.join(key) }

private fun peopleCount(n: Int) = "$n " + if (n % 10 in 2..4 && n % 100 !in 12..14) "человека" else "человек"

@Composable
fun GroupCallScreen(store: ChatStore, answerNow: Boolean, onAnswered: () -> Unit) {
    val answer = rememberGroupCaller(GroupCalls.key)
    val camera = rememberAccess(Manifest.permission.CAMERA, "Разреши Pulse доступ к камере") { GroupCalls.toggleCamera() }
    val incoming = GroupCalls.stage == GroupCalls.Stage.INCOMING
    LightClock()
    LaunchedEffect(answerNow, incoming) { if (answerNow && incoming) { onAnswered(); answer() } }
    var big by remember { mutableStateOf<String?>(null) }
    val tone = store.tone(GroupCalls.key)
    val white = Color.White.copy(alpha = 0.85f)

    Box(Modifier.fillMaxSize().background(lerp(tone.fill, Color(0xFF1A191F), 0.72f)).clickable(enabled = false) {}) {
        if (incoming) Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 14.dp).padding(top = 80.dp, bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Avatar(GroupCalls.title, tone, null, 118.dp)
            Text(GroupCalls.title, Modifier.padding(top = 24.dp), color = Color.White, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Звонок в группе", color = white)
            Text(GroupCalls.seats.map { store.name(it.user) }.distinct().joinToString(), color = white, maxLines = 2, textAlign = TextAlign.Center)
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth()) {
                CallButton(Icons.Rounded.CallEnd, "Отклонить", Color(0xFFC8433A)) { GroupCalls.leave() }
                CallButton(Icons.Rounded.Call, "Ответить", Color(0xFF2F8D55)) { answer() }
            }
        } else Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 12.dp).padding(top = 8.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val all = listOf(GroupCalls.Seat(GroupCalls.ME, store.username, GroupCalls.cameraOn, GroupCalls.muted, true, GroupCalls.localVideo)) + GroupCalls.seats
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clip(CircleShape).clickable { GroupCalls.minimised = true }, contentAlignment = Alignment.Center) { Icon(Icons.Rounded.KeyboardArrowDown, "Свернуть звонок", Modifier.size(30.dp), tint = Color.White) }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(GroupCalls.title, color = Color.White, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (all.size == 1) "Ждём остальных" else rememberTime(GroupCalls.since) + ", " + peopleCount(all.size), color = white, fontSize = 14.sp)
                }
                if (GroupCalls.cameraOn) Box(Modifier.size(48.dp).clip(CircleShape).clickable { GroupCalls.flipCamera() }, contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Cameraswitch, "Перевернуть камеру", tint = Color.White) }
                else Spacer(Modifier.size(48.dp))
            }
            val one = all.firstOrNull { it.id == big }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                (if (one != null) listOf(listOf(one)) else all.chunked(if (all.size > 2) 2 else 1)).forEach { row ->
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { seat -> key(seat.id) { Tile(store, seat, all.size, Modifier.weight(1f).fillMaxHeight()) { big = if (big == null) seat.id else null } } }
                    }
                }
            }
            Row(Modifier.widthIn(max = 300.dp).fillMaxWidth()) {
                CallButton(if (GroupCalls.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (GroupCalls.muted) "Включить микрофон" else "Выключить микрофон", on = GroupCalls.muted) { GroupCalls.toggleMute() }
                CallButton(Icons.AutoMirrored.Rounded.VolumeUp, "Громкая связь", on = Calls.loud) { Calls.toggleLoud() }
                CallButton(Icons.Rounded.Videocam, "Камера", on = GroupCalls.cameraOn) { camera() }
                CallButton(Icons.Rounded.CallEnd, "Выйти из звонка", Color(0xFFC8433A)) { GroupCalls.leave() }
            }
        }
    }
}

@Composable
private fun Tile(store: ChatStore, seat: GroupCalls.Seat, count: Int, modifier: Modifier, onClick: () -> Unit) {
    val mine = seat.id == GroupCalls.ME
    val name = if (mine) "Ты" else store.name(seat.user)
    val loud = seat.id in GroupCalls.speaking
    val shape = RoundedCornerShape(24.dp)
    val video = seat.video.takeIf { seat.camera }
    Box(
        modifier.clip(shape).background(Color.White.copy(alpha = 0.1f)).clickable(onClick = onClick).clearAndSetSemantics {
            contentDescription = name + (if (seat.muted) ", микрофон выключен" else "") + (if (loud) ", говорит" else "")
            onClick("Увеличить или показать всех") { onClick(); true }
        }, contentAlignment = Alignment.Center
    ) {
        if (video != null) VideoTile(video, Modifier.fillMaxSize())
        else Box(Modifier.alpha(if (seat.live) 1f else 0.5f)) {
            Avatar(if (mine) store.name(store.username) else name, if (mine) store.myTone else store.tone(seat.user), if (mine) store.myPhoto else store.people[seat.user]?.photo, if (count > 4) 56.dp else 76.dp)
        }
        Row(
            Modifier.align(Alignment.BottomStart).padding(6.dp).clip(CircleShape).background(Color.Black.copy(alpha = if (video == null) 0f else 0.4f)).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(if (seat.live) name else "$name, соединяем…", Modifier.weight(1f, fill = false), color = Color.White, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (seat.muted) Icon(Icons.Rounded.MicOff, null, Modifier.size(15.dp), tint = Color.White)
        }
        if (loud) Box(Modifier.fillMaxSize().border(3.dp, Color(0xFF8FD6A8), shape))
    }
}

@Composable
private fun RowScope.CallButton(icon: ImageVector, title: String, color: Color? = null, on: Boolean = false, run: () -> Unit) = Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
    Box(Modifier.size(56.dp).clip(CircleShape).background(if (on) Color.White else color ?: Color.White.copy(alpha = 0.2f)).clickable(onClickLabel = title, onClick = run), contentAlignment = Alignment.Center) {
        Icon(icon, title, Modifier.size(24.dp), tint = if (on) Color(0xFF242226) else Color.White)
    }
}

/** Stands in the chat of a group while others talk */
@Composable
fun GroupCallBar(store: ChatStore, key: String) {
    val seats = GroupCalls.running[key].orEmpty()
    if (seats.isEmpty() || GroupCalls.on && GroupCalls.key == key) return
    val join = rememberGroupCaller(key)
    val names = seats.map { store.name(it.user) }.distinct()
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(CircleShape).background(store.tone(key).fill).clickable(onClick = join).padding(start = 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text("Идёт звонок", color = Color.White, fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            Text(names.take(2).joinToString() + if (names.size > 2) " и ещё ${names.size - 2}" else "", color = Color.White, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.height(40.dp).clip(CircleShape).background(Color.White).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { Text("Войти", color = Color(0xFF242226), fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
    }
}
