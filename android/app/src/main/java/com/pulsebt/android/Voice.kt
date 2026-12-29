package com.pulsebt.android

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import kotlin.math.log10

class VoiceClip(val data: ByteArray, val duration: Double, val wave: List<Int>)

class Voice(private val app: Context) {
    companion object { const val DRAFT = "draft" }

    var recording by mutableStateOf(false)
        private set
    var seconds by mutableIntStateOf(0)
        private set
    var speed by mutableStateOf(1f)
        private set
    var playingId by mutableStateOf<String?>(null)
        private set
    /** A stopped recording that can be heard before it is sent */
    var draft by mutableStateOf<VoiceClip?>(null)
        private set
    /** The voice message after this one, it starts by itself */
    var next: ((String) -> Pair<String, File>?)? = null

    private val main = Handler(Looper.getMainLooper())
    private val file = File(app.cacheDir, "voice.m4a")
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var source: File? = null

    // At the ear the voice goes to the small speaker, as in a call
    private var near = false
    private val sensors = app.getSystemService(android.hardware.SensorManager::class.java)
    private val power = app.getSystemService(android.os.PowerManager::class.java)
    private var dark: android.os.PowerManager.WakeLock? = null
    private val ear = object : android.hardware.SensorEventListener {
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            val now = event.values[0] < minOf(event.sensor.maximumRange, 5f)
            if (now == near || playingId == null) return
            near = now
            again()
        }
    }

    private fun listenEar(on: Boolean) {
        sensors.unregisterListener(ear)
        dark?.let { if (it.isHeld) it.release() }
        dark = null
        if (!on) { near = false; return }
        val sensor = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY) ?: return
        val outputs = app.getSystemService(android.media.AudioManager::class.java).getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        if (Calls.busy || GroupCalls.busy || outputs.any { it.type in listOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_USB_HEADSET) }) return
        sensors.registerListener(ear, sensor, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        if (power.isWakeLockLevelSupported(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) dark = power.newWakeLock(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "pulse:voice").apply { acquire(1800_000L) }
    }

    private fun build(file: File) = MediaPlayer().apply {
        setAudioAttributes(android.media.AudioAttributes.Builder().setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(if (near) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_MEDIA).build())
        setDataSource(file.path)
    }

    /** The same place of the same message through the other speaker */
    private fun again() {
        val id = playingId ?: return
        val file = source ?: return
        val at = try { player?.currentPosition ?: 0 } catch (_: Exception) { 0 }
        player?.release()
        player = null
        try { player = begin(id, build(file), at) } catch (_: Exception) { stopPlaying() }
    }

    private fun begin(id: String, made: MediaPlayer, at: Int): MediaPlayer {
        made.setOnCompletionListener {
            stopPlaying()
            next?.invoke(id)?.let { (more, sound) -> toggle(more, sound) }
        }
        made.prepare()
        if (at > 0) made.seekTo(at)
        made.start()
        if (speed != 1f) made.playbackParams = made.playbackParams.setSpeed(speed)
        return made
    }
    private var startedAt = 0L
    private val levels = mutableListOf<Int>()

    private val meter = object : Runnable {
        override fun run() {
            val rec = recorder ?: return
            levels.add(rec.maxAmplitude)
            seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
            main.postDelayed(this, 100)
        }
    }

    /** How much has been played, 0..1 */
    fun position(): Float = try { player?.let { it.currentPosition / it.duration.coerceAtLeast(1).toFloat() } ?: 0f } catch (_: Exception) { 0f }
    fun seek(part: Float) { try { player?.let { it.seekTo((it.duration * part.coerceIn(0f, 0.99f)).toInt()) } } catch (_: Exception) {} }

    /** Stops listening but keeps the recording, so it can be played */
    fun hearDraft() {
        if (draft == null) {
            val duration = minOf(1800.0, (SystemClock.elapsedRealtime() - startedAt) / 1000.0)
            if (!end()) return cancel()
            draft = try { VoiceClip(file.readBytes(), duration, wave()) } catch (_: Exception) { return cancel() }
            recording = true // still waits to be sent
        }
        toggle(DRAFT, file)
    }

    fun start(): Boolean {
        stopPlaying()
        draft = null
        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()
        return try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(44_100)
            rec.setAudioEncodingBitRate(32_000)
            rec.setMaxDuration(1_800_000) // 30 minutes: recording stops, the clip can still be sent
            rec.setOutputFile(file.path)
            rec.prepare()
            rec.start()
            recorder = rec
            startedAt = SystemClock.elapsedRealtime()
            levels.clear()
            seconds = 0
            recording = true
            main.post(meter)
            true
        } catch (_: Exception) {
            rec.release()
            false
        }
    }

    private fun end(): Boolean {
        val rec = recorder ?: return false
        recorder = null
        recording = false
        main.removeCallbacks(meter)
        return try {
            rec.stop()
            true
        } catch (_: RuntimeException) { // nothing was recorded
            false
        } finally {
            rec.release()
        }
    }

    private fun dropDraft() {
        if (playingId == DRAFT) stopPlaying()
        draft = null
        recording = false
    }

    fun cancel() {
        end()
        dropDraft()
        file.delete()
    }

    fun finish(): VoiceClip? {
        draft?.let { clip -> dropDraft(); file.delete(); return clip }
        val duration = minOf(1800.0, (SystemClock.elapsedRealtime() - startedAt) / 1000.0)
        if (!end()) return null
        val clip = try { VoiceClip(file.readBytes(), duration, wave()) } catch (_: Exception) { null }
        file.delete()
        return clip
    }

    /** 32 bars from the measured loudness, 0..100, on the same scale as iOS */
    private fun wave(): List<Int> {
        if (levels.isEmpty()) return emptyList()
        return List(32) { bar ->
            val from = bar * levels.size / 32
            val to = maxOf(from + 1, (bar + 1) * levels.size / 32)
            val peak = levels.subList(from, minOf(to, levels.size)).maxOrNull() ?: 0
            val db = if (peak > 0) 20 * log10(peak / 32767.0) else -50.0
            ((db + 50) / 45 * 100).toInt().coerceIn(0, 100)
        }
    }

    fun toggle(id: String, source: File) {
        val same = playingId == id
        stopPlaying()
        if (same) return
        try {
            this.source = source
            player = begin(id, build(source), 0)
            playingId = id
            listenEar(true)
        } catch (_: Exception) {
            stopPlaying()
        }
    }

    fun nextSpeed() {
        speed = if (speed == 1f) 1.5f else if (speed == 1.5f) 2f else 1f
        try { player?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } } catch (_: Exception) {}
    }

    fun stopPlaying() {
        listenEar(false)
        player?.release()
        player = null
        playingId = null
    }
}
