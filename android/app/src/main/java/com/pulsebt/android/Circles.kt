package com.pulsebt.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.File

private const val LIMIT_MS = 60_000L

@SuppressLint("MissingPermission")
@OptIn(ExperimentalPersistentRecording::class)
@Composable
fun CircleRecorder(tone: Tone, hold: CircleHold, onClose: () -> Unit, onDone: (File) -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    var allowed by remember { mutableStateOf(needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) }
    var problem by remember { mutableStateOf<String?>(null) }
    var front by remember { mutableStateOf(true) }
    var millis by remember { mutableLongStateOf(0L) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var finished by remember { mutableStateOf(false) } // the minute is over, the circle can still be sent
    var sending by remember { mutableStateOf(false) }
    val gone = remember { booleanArrayOf(false) }
    val file = remember { VideoMaker.temp(context) }
    val screen = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE // a TextureView, so it can be round
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val capture = remember {
        VideoCapture.withOutput(
            Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.SD, FallbackStrategy.higherQualityOrLowerThan(Quality.SD)))
                .setTargetVideoEncodingBitRate(1_500_000).build()
        )
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answer ->
        allowed = answer.values.all { it }
        if (!allowed) problem = "Разреши Pulse доступ к камере и микрофону в настройках телефона"
    }

    val shown = remember { arrayOfNulls<Preview>(1) }
    val boundAt = remember { longArrayOf(0L) }
    val later = remember { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate) } // outlives the screen by a moment
    /** CameraX crashes when a recording stops while the camera is still starting or changing, so that is waited for */
    fun stop(then: () -> Unit = {}) {
        val current = recording
        later.launch {
            withTimeoutOrNull(4_000) {
                while (screen.previewStreamState.value != PreviewView.StreamState.STREAMING || android.os.SystemClock.elapsedRealtime() - boundAt[0] < 700) delay(50)
            }
            current?.stop()
            then()
        }
    }

    fun close() {
        gone[0] = true
        stop()
        if (recording == null) file.delete()
        onClose()
    }

    fun send() {
        if (millis < 500) close() else {
            sending = true
            if (finished) onDone(file) else stop()
        }
    }
    LaunchedEffect(hold.state) {
        if (hold.state == CircleHold.State.CANCEL) close()
        if (hold.state == CircleHold.State.SEND && problem == null && !sending) send()
    }

    LaunchedEffect(Unit) {
        if (!allowed) ask.launch(needed)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try { provider = future.get() } catch (_: Exception) { problem = "Камера сейчас недоступна" }
        }, ContextCompat.getMainExecutor(context))
    }
    LaunchedEffect(provider, front, allowed) {
        val cameras = provider ?: return@LaunchedEffect
        if (!allowed) return@LaunchedEffect
        try {
            cameras.unbindAll()
            boundAt[0] = android.os.SystemClock.elapsedRealtime()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(screen.surfaceProvider) }
            shown[0] = preview
            cameras.bindToLifecycle(owner, if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
            if (recording == null && !finished) {
                val options = FileOutputOptions.Builder(file).setDurationLimitMillis(LIMIT_MS).build()
                // Persistent: goes on when the camera is changed
                recording = capture.output.prepareRecording(context, options).withAudioEnabled().asPersistentRecording()
                    .start(ContextCompat.getMainExecutor(context)) { event ->
                        when (event) {
                            is VideoRecordEvent.Status -> millis = event.recordingStats.recordedDurationNanos / 1_000_000
                            is VideoRecordEvent.Finalize -> {
                                recording = null
                                val full = event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                                when {
                                    gone[0] -> file.delete()
                                    event.hasError() && !full -> problem = "Не получилось записать кружок"
                                    sending -> onDone(file)
                                    else -> finished = true
                                }
                            }
                            else -> Unit
                        }
                    }
            }
        } catch (_: Exception) {
            if (recording != null) front = !front else problem = "Камера сейчас недоступна"
        }
    }
    DisposableEffect(owner) {
        val watcher = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP && !sending) close() }
        owner.lifecycle.addObserver(watcher)
        onDispose {
            owner.lifecycle.removeObserver(watcher)
            gone[0] = gone[0] || !sending
            val cameras = provider
            val view = shown[0]
            stop { if (view != null) cameras?.unbind(view, capture) else cameras?.unbind(capture) }
        }
    }

    Dialog({ close() }, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(
            Modifier.fillMaxSize().background(soft.paper).systemBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(300.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(284.dp).clip(CircleShape).background(soft.card)) { AndroidView({ screen }, Modifier.fillMaxSize()) }
                CircularProgressIndicator({ millis / LIMIT_MS.toFloat() }, Modifier.fillMaxSize(), color = tone.fill, strokeWidth = 5.dp, trackColor = Color.Transparent)
            }
            Text(
                problem ?: if (sending) "Готовим…" else "%d:%02d".format(millis / 60_000, millis / 1000 % 60),
                color = soft.ink, fontSize = if (problem == null) 20.sp else 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center
            )
            Spacer(Modifier.weight(1f))
            if (hold.state == CircleHold.State.HELD && problem == null) Column(
                Modifier.fillMaxWidth().height(92.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Turning("lock", hold.rise >= 1f, null, if (hold.rise >= 1f) tone.text() else soft.ink, 28.dp)
                Text(holdHint(hold.rise, hold.aside), color = if (hold.aside) soft.danger else soft.quiet, fontSize = 13.sp)
            } else Row(Modifier.fillMaxWidth().height(92.dp)) {
                RoundAction("Отмена", Icons.Rounded.Close, soft.card, soft.ink, true, Modifier.weight(1f)) { close() }
                if (problem == null) {
                    RoundAction("Сменить", Icons.Outlined.Cameraswitch, soft.card, soft.ink, recording != null && !sending, Modifier.weight(1f)) { front = !front }
                    RoundAction("Отправить", Icons.Rounded.ArrowUpward, tone.fill, Color.White, !sending && (recording != null || finished), Modifier.weight(1f)) { send() }
                }
            }
        }
    }
}

@Composable
private fun RoundAction(title: String, icon: ImageVector, back: Color, tint: Color, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.alpha(if (enabled) 1f else 0.4f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(back).clickable(enabled = enabled, onClickLabel = title, onClick = onClick), contentAlignment = Alignment.Center) {
            Icon(icon, title, Modifier.size(26.dp), tint = tint)
        }
        Text(title, color = LocalSoft.current.quiet, fontSize = 13.sp)
    }
}

/** Percent while something is sent or loaded, otherwise an icon */
@Composable
fun TransferMark(part: Float?, here: Boolean, lost: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(54.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape), contentAlignment = Alignment.Center) {
        if (part != null) {
            CircularProgressIndicator({ maxOf(0.03f, part) }, Modifier.fillMaxSize().padding(3.dp), color = Color.White, strokeWidth = 3.dp, trackColor = Color.Transparent)
            Text("${(part * 100).toInt()}%", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        } else {
            Icon(if (here) Icons.Rounded.PlayArrow else if (lost) Icons.Rounded.Close else Icons.Rounded.ArrowDownward, null, Modifier.size(26.dp), tint = Color.White)
        }
    }
}

@Composable
fun CircleContent(store: ChatStore, msg: OnlineMessage, playing: Boolean, onEnd: () -> Unit) {
    val picture = msg.preview?.let { Pictures.avatar(it) }
    val here = store.isHere(msg)
    Box(
        Modifier.size(210.dp).clip(CircleShape).background(LocalSoft.current.card)
            .semantics { contentDescription = if (msg.lost) "Кружок больше не хранится" else if (playing) "Остановить кружок" else "Смотреть кружок" },
        contentAlignment = Alignment.Center
    ) {
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (playing && here) RoundFilm(msg.id, store.mediaFile(msg.id), onEnd) else TransferMark(store.transfers[msg.id], here, msg.lost)
    }
}

@Composable
private fun RoundFilm(id: String, file: File, onEnd: () -> Unit) {
    val end by rememberUpdatedState(onEnd)
    val player = remember(file) { MediaPlayer() }
    DisposableEffect(player) { onDispose { player.release(); Dust.film(id, null) } }
    AndroidView({ context ->
        TextureView(context).apply {
            Dust.film(id, this)
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    try {
                        player.setSurface(Surface(texture))
                        player.setDataSource(file.path)
                        player.setOnVideoSizeChangedListener { _, w, h ->
                            if (w > 0 && h > 0) setTransform(Matrix().apply {
                                setScale(maxOf(1f, w.toFloat() / h), maxOf(1f, h.toFloat() / w), width / 2f, height / 2f)
                            })
                        }
                        player.setOnCompletionListener { end() }
                        player.setOnErrorListener { _, _, _ -> end(); true }
                        player.setOnPreparedListener { it.start() }
                        player.prepareAsync()
                    } catch (_: Exception) {
                        end()
                    }
                }

                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
            }
        }
    }, Modifier.fillMaxSize())
}
