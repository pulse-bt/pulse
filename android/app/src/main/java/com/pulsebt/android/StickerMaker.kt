package com.pulsebt.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayOutputStream
import java.io.File

/** Stickers people make themselves: a small PNG with a transparent ground. Shared with iOS (StickerMaker.swift). */
object StickerArt {
    enum class Shape(val title: String) { DROP("Капля"), CIRCLE("Круг"), SQUARE("Квадрат"), WHOLE("Целиком") }

    private const val SIDE = 320
    private const val LIMIT = 600_000L

    /** The other side makes the picture, so nothing about it is trusted */
    fun isSafe(file: File): Boolean {
        if (file.length() !in 1..LIMIT) return false
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        return size.outWidth in 1..1024 && size.outHeight in 1..1024
    }

    private fun scale(picture: Bitmap, shape: Shape, zoom: Float): Float {
        val wide = 1f / picture.width
        val high = 1f / picture.height
        return zoom * if (shape == Shape.WHOLE) minOf(wide, high) else maxOf(wide, high)
    }

    /** How far the picture may move, in parts of the side: inside a shape there is never an empty edge */
    fun reach(picture: Bitmap, shape: Shape, zoom: Float): Pair<Float, Float> {
        if (shape == Shape.WHOLE) return 0.5f to 0.5f
        val by = scale(picture, shape, zoom)
        return (picture.width * by - 1) / 2 to (picture.height * by - 1) / 2
    }

    fun draw(canvas: Canvas, side: Float, picture: Bitmap, shape: Shape, zoom: Float, x: Float, y: Float) {
        val by = scale(picture, shape, zoom) * side
        val place = Matrix().apply {
            setScale(by, by)
            postTranslate(side / 2 + x * side - picture.width * by / 2, side / 2 + y * side - picture.height * by / 2)
        }
        if (shape == Shape.WHOLE) return canvas.drawBitmap(picture, place, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val edge = Path()
        val unit = side / 100
        when (shape) {
            Shape.CIRCLE -> edge.addCircle(side / 2, side / 2, 46 * unit, Path.Direction.CW)
            Shape.SQUARE -> edge.addRoundRect(RectF(5 * unit, 5 * unit, 95 * unit, 95 * unit), 20 * unit, 20 * unit, Path.Direction.CW)
            else -> {
                edge.set(PathParser().parsePathString(Sticker.SHAPE).toPath().asAndroidPath())
                edge.transform(Matrix().apply { setTranslate(-50f, -52f); postScale(1.2f * unit, 1.2f * unit); postTranslate(side / 2, side / 2) })
            }
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = BitmapShader(picture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(place) }
        canvas.drawPath(edge, paint)
        canvas.drawPath(edge, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * unit; color = android.graphics.Color.WHITE })
    }

    fun png(picture: Bitmap, shape: Shape, zoom: Float, x: Float, y: Float): ByteArray {
        val target = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        draw(Canvas(target), SIDE.toFloat(), picture, shape, zoom, x, y)
        return ByteArrayOutputStream().also { target.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StickerMaker(picture: Bitmap, onClose: () -> Unit, onDone: (ByteArray) -> Unit) {
    val soft = LocalSoft.current
    var shape by remember { mutableStateOf(StickerArt.Shape.DROP) }
    var zoom by remember { mutableStateOf(1f) }
    var x by remember { mutableStateOf(0f) }
    var y by remember { mutableStateOf(0f) }
    fun settle() {
        val (wide, high) = StickerArt.reach(picture, shape, zoom)
        x = x.coerceIn(-wide, wide)
        y = y.coerceIn(-high, high)
    }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = soft.paper) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Новый стикер", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            androidx.compose.foundation.Canvas(
                Modifier.size(260.dp).semantics { contentDescription = "Стикер. Двигай и увеличивай пальцами" }.pointerInput(picture) {
                    detectTransformGestures { _, pan, by, _ ->
                        zoom = (zoom * by).coerceIn(1f, 5f)
                        x += pan.x / size.width
                        y += pan.y / size.height
                        settle()
                    }
                }
            ) { drawIntoCanvas { StickerArt.draw(it.nativeCanvas, size.width, picture, shape, zoom, x, y) } }
            Text("Двигай и увеличивай пальцами", color = soft.quiet, fontSize = 15.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StickerArt.Shape.entries.forEach { one ->
                    Text(
                        one.title, Modifier.clip(CircleShape).background(if (one == shape) soft.brand.copy(alpha = 0.14f) else Color.Transparent)
                            .clickable { shape = one; settle() }.padding(horizontal = 12.dp, vertical = 12.dp),
                        color = if (one == shape) soft.brand else soft.quiet, fontSize = 15.sp, fontWeight = FontWeight.Medium
                    )
                }
            }
            BigButton("Добавить") { onDone(StickerArt.png(picture, shape, zoom, x, y)) }
        }
    }
}
