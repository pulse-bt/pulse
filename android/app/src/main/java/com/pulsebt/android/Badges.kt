package com.pulsebt.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Badges confirmed by the server. "owner" follows admin access given on the server itself and cannot be granted here. */
enum class Badge(val key: String, val title: String, val about: String, val color: Color) {
    OWNER("owner", "Создатель", "Человек, который сделал Pulse. Такой бейджик один.", Color(0xFF5A66B0)),
    REAL("real", "Проверенный", "Pulse подтвердил, что это действительно тот человек, чьё имя стоит в профиле.", Color(0xFF2F739A)),
    BETA("beta", "Бета-тестер", "Ставит версии раньше всех и находит ошибки до того, как их увидят остальные.", Color(0xFFA85B2C)),
    FIRST("first", "Один из первых", "Пришёл в Pulse, когда здесь ещё почти никого не было.", Color(0xFF856517)),
    HELP("help", "Помощник", "Помогает другим разобраться с Pulse и отвечает на вопросы.", Color(0xFF3F7D5E));

    companion object {
        val grantable = listOf(REAL, BETA, FIRST, HELP)
        fun of(key: String?) = entries.firstOrNull { it.key == key }
    }
}

fun path(text: String): Path = PathParser().parsePathString(text).toPath()

private fun seal(petals: Int, radius: Double, depth: Double) = Path().apply {
    val steps = petals * 12
    for (i in 0..steps) {
        val a = i.toDouble() / steps * 2 * PI - PI / 2
        val r = radius + depth * cos(a * petals + PI / 2 * petals)
        val x = (32 + r * cos(a)).toFloat()
        val y = (32 + r * sin(a)).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

private object Shapes {
    val owner = path("M32 58C14 45 5 35 5 22.5 5 13 12 6 20.5 6 25.5 6 29.5 8.5 32 12.5 34.5 8.5 38.5 6 43.5 6 52 6 59 13 59 22.5 59 35 50 45 32 58Z")
    val pulse = path("M14 29h9l5-10 7 20 5-10h10")
    val real = seal(8, 26.0, 3.0)
    val tick = path("M21 33l8 8 15-17")
    val beta = path("M32 8L53 20v24L32 56 11 44V20Z")
    val flask = path("M27 17h10M29 17v11L20 43q-1.5 4 3 4h18q4.5 0 3-4L35 28V17")
    val liquid = path("M26 37h12l4 7H22Z")
    val first = seal(12, 25.0, 4.0)
    val sun = path("M19 38c0-7.2 5.8-13 13-13s13 5.8 13 13Z")
    val rays = path("M15 44h34M32 15v4M17 21l3 3M47 21l-3 3")
    val ropes = path("M19 19l7 7M45 19l-7 7M19 45l7-7M45 45l-7-7")
}

@Composable
fun BadgeView(badge: Badge, size: Dp = 18.dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size).semantics { contentDescription = badge.title }) {
        fun pen(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        scale(this.size.minDimension / 64f, Offset.Zero) {
            when (badge) {
                Badge.OWNER -> { drawPath(Shapes.owner, badge.color); drawPath(Shapes.pulse, Color.White, style = pen(5f)) }
                Badge.REAL -> { drawPath(Shapes.real, badge.color); drawPath(Shapes.tick, Color.White, style = pen(5f)) }
                Badge.BETA -> {
                    drawPath(Shapes.beta, badge.color)
                    drawPath(Shapes.beta, badge.color, style = pen(8f))
                    drawPath(Shapes.flask, Color.White, style = pen(5f))
                    drawPath(Shapes.liquid, Color.White)
                }
                Badge.FIRST -> { drawPath(Shapes.first, badge.color); drawPath(Shapes.sun, Color.White); drawPath(Shapes.rays, Color.White, style = pen(4f)) }
                Badge.HELP -> {
                    drawRoundRect(badge.color, Offset(5f, 5f), Size(54f, 54f), CornerRadius(19f))
                    drawCircle(Color.White, 15f, Offset(32f, 32f), style = Stroke(9f))
                    drawPath(Shapes.ropes, badge.color, style = Stroke(5f))
                }
            }
        }
    }
}

@Composable
fun BadgeCard(badge: Badge, onClose: () -> Unit) {
    val soft = LocalSoft.current
    ModalBottomSheet(onClose, containerColor = soft.paper) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BadgeView(badge, 112.dp)
            Text(badge.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(badge.about, color = soft.quiet, textAlign = TextAlign.Center)
            Text("Настоящий, подтвердил сервер Pulse", Modifier.background(OnlineGreen.copy(alpha = 0.13f), CircleShape).padding(horizontal = 16.dp, vertical = 10.dp), color = OnlineGreen, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            BigButton("Закрыть", soft = true, onClick = onClose)
        }
    }
}
