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
        val next = MediaPlayer()
        try {
            next.setDataSource(source.path)
            next.setOnCompletionListener {
                stopPlaying()
                this.next?.invoke(id)?.let { (more, sound) -> toggle(more, sound) }
            }
            next.prepare()
            next.start()
            if (speed != 1f) next.playbackParams = next.playbackParams.setSpeed(speed)
            player = next
            playingId = id
        } catch (_: Exception) {
            next.release()
        }
    }

    fun nextSpeed() {
        speed = if (speed == 1f) 1.5f else if (speed == 1.5f) 2f else 1f
        try { player?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } } catch (_: Exception) {}
    }

    fun stopPlaying() {
        player?.release()
        player = null
        playingId = null
    }
}
