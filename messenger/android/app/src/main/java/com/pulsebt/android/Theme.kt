package com.pulsebt.android

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.hazeChild
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Warm paper in the light theme, warm grey (never pure black) in the dark one. Same values as iOS. */
class Soft(val dark: Boolean) {
    val paper = if (dark) Color(0xFF201E22) else Color(0xFFFBFAF8)
    val card = if (dark) Color(0xFF2C2A2F) else Color(0xFFF0EEEA)
    val ink = if (dark) Color(0xFFECE8E3) else Color(0xFF242226)
    val quiet = if (dark) Color(0xFFA6A1AA) else Color(0xFF6D6972)
    val brand = if (dark) Color(0xFFA3ACE4) else Color(0xFF5A66B0)
    val danger = if (dark) Color(0xFFF08A80) else Color(0xFFB3382F)
}

val BrandFill = Color(0xFF5A66B0)
val OnlineGreen = Color(0xFF3E9A63)

val LocalSoft = compositionLocalOf { Soft(false) }
val LocalHaze = compositionLocalOf<HazeState?> { null }

/** The colour of a person: chosen in the profile, otherwise derived from the username exactly as on iOS. */
class Tone private constructor(val fill: Color) {
    val argb: Int get() = fill.toArgb()
    val wash: Color get() = fill.copy(alpha = 0.11f)

    @Composable
    fun text(): Color = if (LocalSoft.current.dark) lerp(fill, Color.White, 0.5f) else fill

    companion object {
        val palette = listOf("#b0426a", "#3f7d5e", "#7a58b5", "#a85b2c", "#2f739a", "#856517", "#5a66b0", "#2b7878")

        fun color(hex: String) = Color(0xFF000000 or hex.drop(1).toLong(16))

        fun index(username: String, custom: String?): Int {
            val chosen = palette.indexOf(custom?.lowercase())
            if (chosen >= 0) return chosen
            val sum = OnlineRelayManager.clean(username).toByteArray().fold(0) { a, b -> a * 31 + (b.toInt() and 0xFF) }
            return (sum.toLong() and 0xFFFFFFFFL).rem(palette.size).toInt()
        }

        fun of(username: String, custom: String? = null) = Tone(color(palette[index(username, custom)]))
    }
}

/** Frosted glass: a real blur of what is underneath on Android 12+, almost solid paper of the same shape before that. */
@Composable
fun Modifier.glass(shape: Shape, tint: Color? = null): Modifier {
    val soft = LocalSoft.current
    val haze = LocalHaze.current
    val base = if (tint == null) soft.paper else lerp(soft.paper, tint, 0.12f)
    val surface = if (haze != null && Build.VERSION.SDK_INT >= 31) {
        hazeChild(state = haze, shape = shape, style = HazeStyle(tint = base.copy(alpha = 0.62f), blurRadius = 22.dp, noiseFactor = 0.03f))
    } else {
        background(base.copy(alpha = 0.95f), shape)
    }
    return surface.border(0.5.dp, soft.ink.copy(alpha = 0.08f), shape).clip(shape)
}

@Composable
fun isDark(theme: String): Boolean = when (theme) {
    "light" -> false
    "dark" -> true
    else -> isSystemInDarkTheme()
}

@Composable
fun PulseTheme(dark: Boolean, content: @Composable () -> Unit) {
    val soft = Soft(dark)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = soft.brand, onPrimary = if (dark) Color(0xFF201E22) else Color.White,
        secondary = BrandFill, onSecondary = Color.White,
        secondaryContainer = lerp(soft.card, soft.brand, 0.18f), onSecondaryContainer = soft.ink,
        background = soft.paper, onBackground = soft.ink, surface = soft.paper, onSurface = soft.ink,
        surfaceVariant = soft.card, onSurfaceVariant = soft.quiet, outline = soft.quiet, outlineVariant = soft.card,
        surfaceContainerLowest = soft.paper, surfaceContainerLow = soft.paper, surfaceContainer = soft.card,
        surfaceContainerHigh = soft.card, surfaceContainerHighest = soft.card, surfaceTint = soft.card, error = soft.danger
    )
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalSoft provides soft, LocalContentColor provides soft.ink, content = content)
    }
}

object When {
    private val ru = Locale("ru")
    private fun text(time: Long, format: String) = SimpleDateFormat(format, ru).format(Date(time))
    private fun daysAgo(time: Long): Int {
        fun midnight(t: Long) = Calendar.getInstance().apply {
            timeInMillis = t
            set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return Math.round((midnight(System.currentTimeMillis()) - midnight(time)) / 86_400_000.0).toInt()
    }
    private fun thisYear(time: Long) = text(time, "yyyy") == text(System.currentTimeMillis(), "yyyy")

    fun isToday(time: Long) = daysAgo(time) == 0
    fun sameDay(a: Long, b: Long) = daysAgo(a) == daysAgo(b)
    fun time(time: Long): String = text(time, "HH:mm")
    fun short(time: Long): String = when {
        daysAgo(time) == 0 -> time(time)
        daysAgo(time) == 1 -> "вчера"
        else -> text(time, if (thisYear(time)) "d MMM" else "dd.MM.yy")
    }
    fun day(time: Long): String = when {
        daysAgo(time) == 0 -> "Сегодня"
        daysAgo(time) == 1 -> "Вчера"
        else -> text(time, if (thisYear(time)) "d MMMM" else "d MMMM yyyy")
    }
}
