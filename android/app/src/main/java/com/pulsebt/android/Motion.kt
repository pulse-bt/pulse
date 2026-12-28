package com.pulsebt.android

import android.content.Context
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.compose.LottieAnimation
import java.util.Locale
import kotlin.math.abs

/** What lies behind an icon: its cut-out parts take this colour */
val LocalGap = compositionLocalOf { Color.Unspecified }

/** The vector animations of the interface, drawn for Pulse. The files are shared with iOS (Sources/Motion). */
object Motion {
    private const val INK = "[0.141,0.133,0.149,1]"
    private const val GAP = "[1.0,1.0,1.0,1]"
    private val texts = HashMap<String, String>()
    private val ready = LruCache<String, LottieComposition>(120)

    /** Reactions that have a drawing of their own */
    val reactions = mapOf("❤️" to "love", "👍" to "yes", "😂" to "haha", "😮" to "wow2", "😢" to "sad2", "🔥" to "hot")

    private fun rgb(c: Color) = String.format(Locale.US, "[%.3f,%.3f,%.3f,1]", c.red, c.green, c.blue)

    /** Without [tint] the drawing keeps its own colours */
    fun load(context: Context, name: String, tint: Color?, gap: Color): LottieComposition? {
        val key = if (tint == null) name else "$name ${rgb(tint)} ${rgb(gap)}"
        ready.get(key)?.let { return it }
        val text = texts.getOrPut(name) {
            try { context.assets.open("motion/$name.json").use { String(it.readBytes()) } } catch (_: Exception) { return null }
        }
        // Both at once, otherwise a white tint would be replaced again
        val painted = if (tint == null) text else text.replace(GAP, "@gap").replace(INK, rgb(tint)).replace("@gap", rgb(gap))
        return LottieCompositionFactory.fromJsonStringSync(painted, null).value?.also { ready.put(key, it) }
    }
}

/** Reactions put a moment ago: only they move */
object Reacted {
    private val times = HashMap<String, Long>()
    fun now(id: String, who: String, emoji: String) { times["$id $who $emoji"] = System.currentTimeMillis() }
    fun fresh(id: String, who: String, emoji: String) = (times.remove("$id $who $emoji") ?: 0) > System.currentTimeMillis() - 3_000
}

@Composable
private fun Picture(name: String, tint: Color?, size: Dp, label: String?, modifier: Modifier, frame: () -> Float) {
    val context = LocalContext.current
    val gap = LocalGap.current.let { if (it.isSpecified) it else LocalSoft.current.paper }
    val film = remember(name, tint, gap) { Motion.load(context, name, tint, gap) }
    val named = if (label == null) modifier else modifier.semantics { contentDescription = label }
    LottieAnimation(film, { film?.getProgressForFrame(frame())?.coerceIn(0f, 1f) ?: 0f }, named.size(size))
}

private suspend fun Animatable<Float, *>.play(to: Float) {
    if (Pref.calm) snapTo(to) else animateTo(to, tween((abs(to - value) / 60f * 1000).toInt().coerceAtLeast(1), easing = LinearEasing))
}

@Composable
private fun lastFrame(name: String): Float {
    val context = LocalContext.current
    return remember(name) { (Motion.load(context, name, null, Color.White)?.endFrame ?: 1f) - 1f }
}

/** An icon with two states. A quick second tap turns it back from where it is. [from] is the state it first appears in. */
@Composable
fun Turning(name: String, on: Boolean, label: String?, tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier, from: Boolean = on) {
    val end = lastFrame(name)
    val at = remember(name) { Animatable(if (from) end else 0f) }
    LaunchedEffect(name, on) { at.play(if (on) end else 0f) }
    Picture(name, tint, size, label, modifier) { at.value }
}

/** Plays once each time [turn] grows and rests on the last frame. */
@Composable
fun Playing(name: String, turn: Int, label: String?, tint: Color?, size: Dp = 22.dp, modifier: Modifier = Modifier) {
    val end = lastFrame(name)
    val at = remember(name) { Animatable(if (turn > 0 && !Pref.calm) 0f else end) }
    LaunchedEffect(name, turn) {
        if (turn == 0 || Pref.calm) return@LaunchedEffect at.snapTo(end)
        at.snapTo(0f)
        at.play(end)
    }
    Picture(name, tint, size, label, modifier) { at.value }
}

/** Goes round while it is on screen */
@Composable
fun Looping(name: String, label: String?, tint: Color, size: Dp, modifier: Modifier = Modifier) {
    val end = lastFrame(name)
    val at = remember(name) { Animatable(0f) }
    LaunchedEffect(name) { while (!Pref.calm) { at.snapTo(0f); at.play(end) } }
    Picture(name, tint, size, label, modifier) { at.value }
}

/** Clock, tick, tick in a circle, filled circle */
@Composable
fun StatusMotion(status: Status, label: String, color: Color, size: Dp) {
    fun rest(s: Status) = when (s) { Status.SENDING, Status.FAILED -> 0f; Status.SENT -> 75f; Status.DELIVERED -> 91f; Status.READ -> 107f }
    val at = remember { Animatable(rest(status)) }
    LaunchedEffect(status) {
        if (status == Status.SENDING) {
            at.snapTo(0f)
            while (!Pref.calm) { at.play(59f); at.snapTo(0f) }
        } else {
            if (at.value < 60f && rest(status) > 60f && !Pref.calm) at.snapTo(60f)
            at.play(rest(status))
        }
    }
    Picture("status", color, size, label, Modifier) { at.value }
}

/** An arrow, a ring that fills with [progress], a tick. Null: nothing is being loaded. */
@Composable
fun LoadMotion(progress: Float?, done: Boolean, tint: Color, size: Dp) {
    val at = remember { Animatable(if (done) 91f else 0f) }
    LaunchedEffect(progress, done) {
        when {
            done -> { if (at.value < 74f && !Pref.calm) at.snapTo(74f); at.play(91f) }
            progress == null -> at.play(0f)
            else -> { if (at.value < 14f) at.play(14f); at.animateTo(14f + 60f * progress.coerceIn(0f, 1f), tween(if (Pref.calm) 0 else 180, easing = LinearEasing)) }
        }
    }
    Picture("download", tint, size, null, Modifier) { at.value }
}
