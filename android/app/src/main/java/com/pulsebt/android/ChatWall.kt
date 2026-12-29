package com.pulsebt.android

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** The background of a chat. [color] empty: the colour of the person. [photo] is a file name. Same values as iOS. */
data class Wall(val kind: String = "tone", val color: String = "", val dim: Int = 20, val photo: String = "") {
    val text get() = "$kind|$color|$dim|$photo"

    companion object {
        val kinds = listOf("tone" to "Цвет", "clean" to "Чистый", "dots" to "Точки", "waves" to "Волны", "checks" to "Клетка", "faces" to "Рожицы")
        fun from(text: String): Wall? = text.split('|').takeIf { it.size == 4 }?.let { Wall(it[0], it[1], it[2].toIntOrNull()?.coerceIn(0, 70) ?: 20, it[3]) }
    }
}

/** Kept only on this phone. The person on the other side does not see it. */
object Walls {
    private const val ALL = "*"
    private var turn by mutableIntStateOf(0)
    private fun prefs(context: Context, slot: String = Accounts.slot) = context.getSharedPreferences("pulse_walls" + Accounts.suffix(slot), Context.MODE_PRIVATE)
    private fun folder(context: Context, slot: String = Accounts.slot) = File(context.filesDir, "walls" + Accounts.suffix(slot))
    fun file(context: Context, name: String) = File(folder(context).apply { mkdirs() }, name.filter { it.isLetterOrDigit() || it == '-' || it == '.' })

    fun own(context: Context, user: String?): Wall? { turn; return prefs(context).getString(user ?: ALL, null)?.let(Wall::from) }
    fun of(context: Context, user: String?): Wall = own(context, user) ?: own(context, null) ?: Wall()

    /** Null for [user]: for all chats. Null for [wall]: as in the other chats. */
    fun set(context: Context, user: String?, wall: Wall?, slot: String = Accounts.slot) {
        prefs(context, slot).edit().apply { if (wall == null) remove(user ?: ALL) else putString(user ?: ALL, wall.text) }.commit()
        // Photos nobody uses any more
        val used = prefs(context, slot).all.values.mapNotNull { (it as? String)?.let(Wall::from)?.photo }.toSet()
        folder(context, slot).listFiles()?.filter { it.name !in used }?.forEach { it.delete() }
        turn++
    }

    suspend fun keep(context: Context, uri: Uri): String? {
        val jpeg = Pictures.forMessage(context, uri) ?: return null
        val name = UUID.randomUUID().toString() + ".jpg"
        return withContext(Dispatchers.IO) { try { file(context, name).writeBytes(jpeg); name } catch (_: Exception) { null } }
    }

    fun erase(context: Context, slot: String) {
        prefs(context, slot).edit().clear().commit()
        folder(context, slot).deleteRecursively()
        turn++
    }

    /** A person took another name */
    fun move(context: Context, old: String, new: String, slot: String) {
        val own = prefs(context, slot)
        val wall = own.getString(old, null)?.let(Wall::from) ?: return
        if (own.getString(new, null) == null) own.edit().putString(new, wall.text).commit()
        set(context, old, null, slot)
    }
}

private fun DrawScope.pattern(kind: String, color: Color) {
    val line = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round)
    when (kind) {
        "dots" -> {
            val step = 26.dp.toPx()
            for (row in 0..(size.height / step).toInt()) for (col in 0..(size.width / step).toInt())
                drawCircle(color, 2.2.dp.toPx(), Offset(col * step + if (row % 2 == 0) step / 4 else step * 3 / 4, row * step + step / 2))
        }
        "waves" -> {
            val step = 30.dp.toPx()
            for (row in 0..(size.height / step).toInt() + 1) {
                val y = row * step
                val path = Path().apply {
                    moveTo(-step, y)
                    var x = -step
                    while (x < size.width + step) { quadraticBezierTo(x + step / 2, y - step / 2, x + step, y); quadraticBezierTo(x + step * 1.5f, y + step / 2, x + step * 2, y); x += step * 2 }
                }
                drawPath(path, color, style = line)
            }
        }
        "checks" -> {
            val step = 34.dp.toPx()
            for (row in 0..(size.height / step).toInt()) for (col in 0..(size.width / step).toInt())
                if ((row + col) % 2 == 0) drawRect(color.copy(alpha = color.alpha * 0.5f), Offset(col * step, row * step), Size(step, step))
        }
        "faces" -> { // the outline of the Pulse stickers
            val step = 78.dp.toPx()
            val r = 17.dp.toPx()
            for (row in 0..(size.height / step).toInt() + 1) for (col in 0..(size.width / step).toInt() + 1) {
                val c = Offset(col * step + if (row % 2 == 0) step * 0.2f else step * 0.7f, row * step + step * 0.4f)
                rotate(((row * 5 + col * 3) % 7 - 3) * 6f, c) {
                    drawRoundRect(color, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), androidx.compose.ui.geometry.CornerRadius(r * 0.85f), line)
                    val eye = r * 0.32f
                    if ((row + col) % 3 == 0) {
                        drawLine(color, Offset(c.x - eye * 1.6f, c.y - eye * 0.5f), Offset(c.x - eye * 0.6f, c.y - eye * 0.5f), line.width, StrokeCap.Round)
                        drawLine(color, Offset(c.x + eye * 0.6f, c.y - eye * 0.5f), Offset(c.x + eye * 1.6f, c.y - eye * 0.5f), line.width, StrokeCap.Round)
                    } else {
                        drawCircle(color, line.width, Offset(c.x - eye, c.y - eye * 0.5f))
                        drawCircle(color, line.width, Offset(c.x + eye, c.y - eye * 0.5f))
                    }
                    drawArc(color, 20f, 140f, false, Offset(c.x - eye, c.y - eye * 0.3f), Size(eye * 2, eye * 1.8f), style = line)
                }
            }
        }
    }
}

@Composable
fun WallView(wall: Wall, tone: Tone, modifier: Modifier = Modifier) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val own = remember(wall.color) { if (Regex("#[0-9a-f]{6}").matches(wall.color)) Tone.color(wall.color) else null } ?: tone.fill
    Box(modifier.clipToBounds().background(soft.paper)) {
        if (wall.kind == "photo") {
            val picture = rememberPhoto(Walls.file(context, wall.photo))
            if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(soft.paper.copy(alpha = wall.dim / 100f)))
        } else if (wall.kind != "clean") {
            Box(Modifier.fillMaxSize().background(own.copy(alpha = if (wall.kind == "tone" && wall.color.isEmpty()) 0.05f else 0.09f)))
            Canvas(Modifier.fillMaxSize()) { pattern(wall.kind, own.copy(alpha = if (soft.dark) 0.22f else 0.15f)) }
        }
    }
}

/** [user] null: the background of all chats without one of their own */
@Composable
fun WallSheet(user: String?, tone: Tone, onClose: () -> Unit) {
    val soft = LocalSoft.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wall = Walls.of(context, user)
    var dim by remember(wall.photo) { mutableFloatStateOf(wall.dim.toFloat()) }
    val put = { next: Wall -> Walls.set(context, user, next) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val name = Walls.keep(context, uri)
            if (name == null) Toast.makeText(context, "Не удалось открыть фото", Toast.LENGTH_SHORT).show() else put(wall.copy(kind = "photo", photo = name))
        }
    }
    val pick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(if (user == null) "Фон всех чатов" else "Фон этого чата", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text("Виден только тебе", color = soft.quiet, fontSize = 13.sp)
            (Wall.kinds + ("photo" to "Своё фото")).chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { (kind, name) ->
                        val on = wall.kind == kind
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).clickable { if (kind == "photo") pick() else put(wall.copy(kind = kind)) }.semantics { selected = on },
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val shape = RoundedCornerShape(20.dp)
                            Box(Modifier.fillMaxWidth().height(116.dp).clip(shape).border(if (on) 2.dp else 0.5.dp, if (on) soft.brand else soft.ink.copy(alpha = 0.12f), shape), contentAlignment = Alignment.Center) {
                                if (kind == "photo" && !on) {
                                    Box(Modifier.fillMaxSize().background(soft.card))
                                    Icon(Icons.Outlined.Photo, null, tint = soft.quiet)
                                } else {
                                    WallView(wall.copy(kind = kind), tone, Modifier.fillMaxSize())
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Box(Modifier.size(52.dp, 20.dp).background(soft.card, RoundedCornerShape(10.dp)))
                                        Box(Modifier.align(Alignment.End).size(44.dp, 20.dp).background(tone.fill, RoundedCornerShape(10.dp)))
                                    }
                                }
                            }
                            Text(name, Modifier.padding(bottom = 4.dp), color = if (on) soft.brand else soft.ink, fontSize = 13.sp)
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (wall.kind == "photo") {
                Text("Приглушить фото", fontSize = 15.sp)
                Slider(dim, { dim = it }, valueRange = 0f..70f, onValueChangeFinished = { put(wall.copy(dim = dim.toInt())) })
            } else if (wall.kind != "clean") {
                Text("Цвет", fontSize = 15.sp)
                Tone.palette.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        row.forEach { hex -> ColorDot(hex, wall.color == hex, "Цвет ${Tone.palette.indexOf(hex) + 1}") { put(wall.copy(color = hex)) } }
                    }
                }
                if (wall.color.isNotEmpty()) BigButton("Цвет собеседника", soft = true) { put(wall.copy(color = "")) }
            }
            if (Walls.own(context, user) != null) BigButton(if (user == null) "Вернуть обычный" else "Как в остальных чатах", soft = true) { Walls.set(context, user, null) }
            BigButton("Готово", onClick = onClose)
        }
    }
}
