package com.pulsebt.android

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Patterns
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.draw
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// Crumbling messages

/** Knows where the messages on the screen are, and turns a deleted one into dust of its own pixels. */
object Dust {
    private class Spot { var place: LayoutCoordinates? = null; var film: TextureView? = null }
    private val spots = mutableMapOf<String, Spot>()
    /** The next drawing of these messages also goes into a picture */
    val wanted = mutableStateMapOf<String, (Bitmap?) -> Unit>()
    val clouds = mutableStateListOf<Cloud>()
    private val main = Handler(Looper.getMainLooper())
    var visible = false
    /** Only the test changes it, to photograph the dust in the air */
    var speed = 1f

    fun place(id: String, at: LayoutCoordinates?) {
        if (at == null) { if (spots[id]?.film == null) spots.remove(id) else spots[id]?.place = null } else spots.getOrPut(id) { Spot() }.place = at
    }
    fun film(id: String, view: TextureView?) { if (view != null) spots.getOrPut(id) { Spot() }.film = view else spots[id]?.film = null }

    fun rect(id: String): Rect? = spots[id]?.place?.takeIf { it.isAttached }?.boundsInRoot()?.takeIf { it.width > 1 && it.height > 1 }

    /** [gone] removes the message: at once, or as soon as its picture is taken */
    fun crumble(id: String, gone: () -> Unit) {
        val rect = rect(id)
        if (!visible || Pref.calm || rect == null || id in wanted) return gone()
        var done = false
        val end = { picture: Bitmap? ->
            if (!done) {
                done = true
                wanted.remove(id)
                if (picture != null) {
                    // The picture was drawn in full, the rect may be cut by the edge of the screen
                    val place = spots[id]?.place?.takeIf { it.isAttached }
                    val corner = place?.localToRoot(Offset.Zero) ?: rect.topLeft
                    clouds.add(Cloud(picture, corner, place?.size?.width ?: rect.width.toInt()))
                }
                gone()
            }
        }
        wanted[id] = { picture ->
            // The playing circle draws outside of Compose
            val frame = spots[id]?.film?.let { film -> try { film.getBitmap(max(1, film.width), max(1, film.height)) } catch (_: Exception) { null } }
            if (picture != null && frame != null) {
                val scale = picture.width.toFloat() / max(1, (rect(id)?.width ?: 1f).toInt())
                val inset = 2 * android.content.res.Resources.getSystem().displayMetrics.density * scale
                val canvas = android.graphics.Canvas(picture)
                val side = frame.width * scale
                canvas.clipPath(android.graphics.Path().apply { addCircle(inset + side / 2, inset + side / 2, side / 2, android.graphics.Path.Direction.CW) })
                canvas.drawBitmap(frame, null, android.graphics.RectF(inset, inset, inset + side, inset + side), null)
            }
            main.post { end(picture) }
        }
        main.postDelayed({ end(null) }, 300)
    }

    class Cloud(picture: Bitmap, val corner: Offset, realWidth: Int) {
        private class Piece(val x: Int, val y: Int, val dx: Float, val dy: Float, val wait: Float)
        private val width = picture.width
        private val height = picture.height
        /** Pixels of the screen in one of ours */
        val zoom = realWidth.toFloat() / width
        private val unit = android.content.res.Resources.getSystem().displayMetrics.density / zoom // ours in one dp
        val pad = (70 * unit).toInt()
        private val wide = width + pad * 2
        private val tall = height + pad * 2
        private val side = max(2, (3 * unit).toInt())
        private val source = IntArray(width * height).also { picture.getPixels(it, 0, width, 0, 0, width, height) }
        private val target = IntArray(wide * tall)
        private val out = Bitmap.createBitmap(wide, tall, Bitmap.Config.ARGB_8888)
        val image = out.asImageBitmap()
        private val pieces = buildList {
            for (y in 0 until height step side) for (x in 0 until width step side) {
                if (source[min(y + side / 2, height - 1) * width + min(x + side / 2, width - 1)] ushr 24 > 8) {
                    add(Piece(x, y, (Random.nextFloat() - 0.15f) * 80 * unit, (Random.nextFloat() - 0.8f) * 90 * unit, x.toFloat() / width * 0.4f + Random.nextFloat() * 0.08f))
                }
            }
        }

        fun draw(time: Float) {
            target.fill(0)
            for (piece in pieces) {
                val q = max(0f, time - piece.wait)
                if (q > LIFE) continue
                val u = q / LIFE
                val size = max(1, (side * (1 - u * 0.6f)).toInt())
                val alpha = ((1 - u * u) * 256).toInt()
                val left = pad + piece.x + (piece.dx * q * (1 + q)).toInt()
                val top = pad + piece.y + (piece.dy * q * (1 + q)).toInt()
                if (left < 0 || top < 0 || left + size > wide || top + size > tall) continue
                for (y in 0 until size) {
                    val sy = piece.y + y * side / size
                    if (sy >= height) break
                    for (x in 0 until size) {
                        val sx = piece.x + x * side / size
                        if (sx >= width) break
                        val pixel = source[sy * width + sx]
                        if (pixel != 0) target[(top + y) * wide + left + x] = (((pixel ushr 24) * alpha shr 8) shl 24) or (pixel and 0xFFFFFF)
                    }
                }
            }
            out.setPixels(target, 0, wide, 0, 0, wide, tall)
        }

        companion object { const val LIFE = 0.75f }
    }
}

/** Only this message on a transparent ground, so the dust has its exact shape */
fun Modifier.dusts(id: String): Modifier = onGloballyPositioned { Dust.place(id, it) }.drawWithContent {
    drawContent()
    val take = Dust.wanted[id] ?: return@drawWithContent
    val part = min(1f, 2 / density) // two pixels in a dp are enough for dust
    val picture = try {
        val bitmap = Bitmap.createBitmap(max(1, (size.width * part).toInt()), max(1, (size.height * part).toInt()), Bitmap.Config.ARGB_8888)
        val canvas = androidx.compose.ui.graphics.Canvas(bitmap.asImageBitmap())
        canvas.scale(part, part)
        draw(this, layoutDirection, canvas, size) { this@drawWithContent.drawContent() }
        bitmap
    } catch (_: Exception) { // something in it can only be drawn by the graphics chip
        null
    }
    take(picture)
}

@Composable
fun DustLayer() {
    Dust.clouds.toList().forEach { cloud ->
        key(cloud) {
            var frame by remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) {
                val start = withFrameNanos { it }
                var time = 0f
                while (time < 1.25f) {
                    cloud.draw(time)
                    frame++
                    time = withFrameNanos { it - start } / 1e9f * Dust.speed
                }
                Dust.clouds.remove(cloud)
            }
            Canvas(Modifier.fillMaxSize()) {
                if (frame == 0) return@Canvas
                drawImage(
                    cloud.image, dstOffset = IntOffset((cloud.corner.x - cloud.pad * cloud.zoom).toInt(), (cloud.corner.y - cloud.pad * cloud.zoom).toInt()),
                    dstSize = IntSize((cloud.image.width * cloud.zoom).toInt(), (cloud.image.height * cloud.zoom).toInt()), filterQuality = FilterQuality.None
                )
            }
        }
    }
}

/** The one curve of the interface: quick start, soft stop, no overshoot */
val Ease = androidx.compose.animation.core.CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/** A message sent just now flies up from the input field, an incoming one grows from its corner */
@Composable
fun Modifier.arrives(msg: OnlineMessage): Modifier {
    val here = remember(msg.id) { Animatable(if (Pref.calm || System.currentTimeMillis() - msg.time > 800) 1f else 0f) }
    LaunchedEffect(msg.id) { here.animateTo(1f, tween(320, easing = Ease)) }
    if (here.value == 1f && !here.isRunning) return this
    return graphicsLayer {
        val left = 1 - here.value
        scaleX = 1 - left * 0.18f
        scaleY = 1 - left * 0.18f
        transformOrigin = TransformOrigin(if (msg.mine) 1f else 0f, 1f)
        translationY = left * (if (msg.mine) 70.dp else 18.dp).toPx()
        alpha = here.value.coerceIn(0f, 1f)
    }
}

// Drawn animations

/** Seconds since the drawing appeared, always [rest] when animations are off */
@Composable
fun rememberClock(rest: Float = 0f, moving: Boolean = true): State<Float> {
    val time = remember { mutableFloatStateOf(rest) }
    val still = Pref.calm || !moving
    LaunchedEffect(still) {
        if (still) { time.floatValue = rest; return@LaunchedEffect }
        val start = withFrameNanos { it }
        while (true) withFrameNanos { time.floatValue = (it - start) / 1e9f }
    }
    return time
}

private fun swing(x: Float) = sin(x * 2 * PI.toFloat())
private fun DrawScope.disc(color: Color, x: Float, y: Float, rx: Float, ry: Float) = drawOval(color, Offset(x - rx, y - ry), Size(rx * 2, ry * 2))
private fun DrawScope.hundred(work: DrawScope.() -> Unit) = scale(size.minDimension / 100f, Offset.Zero, work)
private fun pen(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Ink = Color(0xFF242226)

private val heart = path("M50 74C22 56 24 30 38 30c8 0 12 8 12 8s4-8 12-8c14 0 16 26-12 44Z")
private val burst = listOf(Color(0xFFD8627F), Color(0xFFE9A23B), Color(0xFF7A58B5))

/** Eight drops around a heart, once */
@Composable
fun HeartBurst(modifier: Modifier, onEnd: () -> Unit) {
    val time by rememberClock()
    val t = min(1f, time / 0.64f)
    LaunchedEffect(t >= 1f) { if (t >= 1f) onEnd() }
    Canvas(modifier.size(120.dp)) {
        hundred {
            repeat(8) { k ->
                val angle = k * PI.toFloat() / 4 + 0.3f
                val far = 12 + 34 * sqrt(t)
                disc(burst[k % 3], 50 + cos(angle) * far, 50 + sin(angle) * far, 5 * (1 - t), 5 * (1 - t))
            }
            scale(max(0.001f, (if (t < 0.4f) t * 2.4f else 1.1f * (1 - t) / 0.6f) * 0.7f), Offset(50f, 50f)) { drawPath(heart, burst[0]) }
        }
    }
}

/** Three drops bouncing one after another */
@Composable
fun TypingDrops(tone: Tone) {
    val color = tone.text()
    val time by rememberClock(0.68f)
    Canvas(Modifier.background(LocalSoft.current.card, RoundedCornerShape(20.dp)).padding(horizontal = 8.dp).size(46.dp).semantics { contentDescription = "Печатает" }) {
        hundred {
            repeat(3) { k ->
                val y = max(0f, swing(time / 0.9f - k * 0.16f))
                disc(color, 26f + k * 24, 54 - y * 16, 8 - y, 8 + y * 1.5f)
            }
        }
    }
}

private val waver = path("M50 20c22 0 32 14 32 34S70 88 50 88 18 74 18 54s10-34 32-34z")
private val shut = path("M36 50h8M56 50h8")
private val eyes = path("M40 47v5M60 47v5")
private val smile = path("M40 63q10 10 20 0")
private val arm = path("M80 56q9-10 7-22")

/** The figure in an empty chat */
@Composable
fun Waving() {
    val time by rememberClock()
    Canvas(Modifier.size(150.dp)) {
        val t = time / 1.5f % 1
        hundred {
            rotate(swing(t) * 4, Offset(50f, 88f)) {
                drawPath(waver, Color(0xFFE9A23B))
                drawPath(waver, Color.White, style = Stroke(4f))
                drawPath(if (t > 0.42f && t < 0.52f) shut else eyes, Ink, style = pen(3.5f))
                drawPath(smile, Ink, style = pen(3.5f))
                rotate(swing(t * 2) * 22, Offset(82f, 56f)) {
                    drawPath(arm, Ink, style = pen(4f))
                    disc(Color(0xFFE9A23B), 87f, 32f, 5f, 5f)
                    drawCircle(Ink, 5f, Offset(87f, 32f), style = Stroke(3f))
                }
            }
        }
    }
}

private val tick = path("M31 51l13 13 25-27")
private fun part(whole: Path, share: Float) = Path().also { out -> PathMeasure().apply { setPath(whole, false); getSegment(0f, length * share, out, true) } }

/** Plays once when a file has arrived */
@Composable
fun DoneMark(modifier: Modifier) {
    val time by rememberClock(1f)
    Canvas(modifier) {
        val t = min(1f, time / 0.62f)
        hundred {
            drawCircle(Color(0xFF2F7D50), if (t < 0.5f) 28 + 36 * t else 46 - 8 * (t - 0.5f), Offset(50f, 50f))
            val share = max(0f, (t - 0.25f) / 0.75f)
            if (share > 0) drawPath(part(tick, share), Color.White, style = pen(8f))
        }
    }
}

/** How the proxy is doing: an arc while connecting, a check that goes away, red after an error */
@Composable
fun ProxyCircle(link: Link, modifier: Modifier = Modifier) {
    var hidden by remember { mutableStateOf(false) }
    LaunchedEffect(link) {
        hidden = false
        if (link == Link.READY) { kotlinx.coroutines.delay(1_800); hidden = true }
    }
    if (hidden) return
    val time by rememberClock(0.6f, link != Link.FAILED)
    val color = when (link) { Link.READY -> Color(0xFF2F7D50); Link.FAILED -> Color(0xFFB3382F); else -> BrandFill }
    val label = when (link) { Link.READY -> "Прокси подключён"; Link.FAILED -> "Прокси не отвечает"; else -> "Прокси подключается" }
    val cross = remember { path("M37 37l26 26M63 37L37 63") }
    Canvas(modifier.size(46.dp).semantics { contentDescription = label }) {
        hundred {
            drawCircle(color, 48f, Offset(50f, 50f))
            when (link) {
                Link.READY -> drawPath(tick, Color.White, style = pen(8f))
                Link.FAILED -> drawPath(cross, Color.White, style = pen(8f))
                else -> drawArc(Color.White, time * 360 % 360, 90f, false, Offset(24f, 24f), Size(52f, 52f), style = pen(7f))
            }
        }
    }
}

/** Every sticker moves in its own way. [number] 1 is the part with a life of its own: a hand, zzz, a tear. */
class StickerMotion(private val index: Int, private val t: Float, private val alive: Boolean) {
    private fun beat(seconds: Float) = if (alive) t / seconds % 1 else 0f
    private fun sway(seconds: Float) = if (alive) swing(beat(seconds)) else 0f

    fun whole(scope: DrawScope, draw: DrawScope.() -> Unit) = with(scope) {
        val feet = Offset(50f, 90f)
        when (index) {
            0 -> rotate(sway(1.6f) * 4, feet, draw)
            1 -> scale(1 + (if (alive && beat(1.1f) < 0.5f) max(0f, sin(beat(1.1f) * 4 * PI.toFloat())) * 0.06f else 0f), feet, draw)
            2 -> { drawContext.canvas.save(); drawContext.canvas.translate(0f, -abs(sway(0.7f)) * 4); rotate(sway(0.35f) * 2, Offset(50f, 60f), draw); drawContext.canvas.restore() }
            3 -> scale(1 + sway(3.4f) * 0.012f, 1 + sway(3.4f) * 0.03f, feet, draw)
            4 -> { val jump = if (alive && beat(2.2f) < 0.18f) sin(beat(2.2f) / 0.18f * PI.toFloat()) else 0f; scale(1 - jump * 0.05f, 1 + jump * 0.08f, feet, draw) }
            else -> rotate(sway(3f) * 2, feet, draw)
        }
    }

    fun part(scope: DrawScope, number: Int, draw: DrawScope.(alpha: Float) -> Unit) = with(scope) {
        if (number != 1 || !alive) return@with draw(1f)
        when (index) {
            0 -> rotate(sway(0.8f) * 14, Offset(84f, 40f)) { draw(1f) }
            3 -> { drawContext.canvas.save(); drawContext.canvas.translate(sway(3.4f) * 2, -beat(3.4f) * 8); draw(1 - beat(3.4f).pow(3)); drawContext.canvas.restore() }
            5 -> { drawContext.canvas.save(); drawContext.canvas.translate(0f, beat(1.8f).pow(2) * 16); draw(1 - beat(1.8f).pow(4)); drawContext.canvas.restore() }
            else -> draw(1f)
        }
    }
}

// Links in texts

/** **bold**, __italic__, ~~struck~~, `code`, ||hidden||. Older versions show the signs as they are */
object Marks {
    enum class Kind(val sign: String, val title: String) { BOLD("**", "Жирным"), ITALIC("__", "Курсивом"), STRUCK("~~", "Зачёркнутым"), CODE("`", "Кодом"), HIDDEN("||", "Спойлером") }
    class Part(val from: Int, val to: Int, val kind: Kind)

    private val rule = Regex("(?<![\\p{L}\\p{N}_/*~|`])(?:\\*\\*(\\S(?:.*?\\S)?)\\*\\*|__(\\S(?:.*?\\S)?)__|~~(\\S(?:.*?\\S)?)~~|`([^`]+)`|\\|\\|(\\S(?:.*?\\S)?)\\|\\|)(?![\\p{L}\\p{N}_])", RegexOption.DOT_MATCHES_ALL)

    fun read(text: String, open: Boolean = false): Pair<String, List<Part>> {
        if (text.length > 4_000) return text to emptyList()
        val parts = ArrayList<Part>()
        val out = StringBuilder()
        var at = 0
        rule.findAll(text).forEach { hit ->
            out.append(text, at, hit.range.first)
            val index = (1..5).first { hit.groups[it] != null }
            val inside = hit.groupValues[index]
            val from = out.length
            val kind = Kind.entries[index - 1]
            out.append(if (kind == Kind.HIDDEN && !open) inside.map { if (it.isWhitespace()) it else '░' }.joinToString("") else inside)
            parts.add(Part(from, out.length, kind))
            at = hit.range.last + 1
        }
        if (parts.isEmpty()) return text to parts
        out.append(text, at, text.length)
        return out.toString() to parts
    }

    /** For lists and notifications, where hidden words stay hidden */
    fun plain(text: String) = read(text).first

    fun put(text: String, kind: Kind) = text.trim().let { if (it.isEmpty()) it else kind.sign + it + kind.sign }
}

object Links {
    private val tag = Regex("(?<![\\p{L}\\p{N}_#/&])#[\\p{L}\\p{N}_]{2,40}")
    private val mention = Regex("(?<![A-Za-z0-9_@./])@([A-Za-z0-9_]{4,32})")
    private fun web(text: String) = Patterns.WEB_URL.toRegex().findAll(text).filter { m ->
        val before = m.range.first == 0 || text[m.range.first - 1] !in "@/."
        before && (m.value.startsWith("http://", true) || m.value.startsWith("https://", true) || m.value.startsWith("www.", true) || Regex("[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(ru|com|org|net|me|io|app|su|dev|info|рф)([/?#].*)?", RegexOption.IGNORE_CASE).matches(m.value))
    }

    fun urls(text: String): List<String> = web(text).map { if (it.value.startsWith("http", true)) it.value else "https://" + it.value }.toList()

    /** Web addresses and @names become links. Everything else stays exactly as written. */
    fun mark(source: String, open: Boolean = false): AnnotatedString = buildAnnotatedString {
        val (text, parts) = Marks.read(source, open)
        append(text)
        parts.forEach { part ->
            when (part.kind) {
                Marks.Kind.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                Marks.Kind.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                Marks.Kind.STRUCK -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                Marks.Kind.CODE -> SpanStyle(fontFamily = FontFamily.Monospace)
                Marks.Kind.HIDDEN -> { if (!open) addStringAnnotation("hidden", "", part.from, part.to); null }
            }?.let { addStyle(it, part.from, part.to) }
        }
        fun link(range: IntRange, kind: String, value: String) {
            addStyle(SpanStyle(textDecoration = TextDecoration.Underline), range.first, range.last + 1)
            addStringAnnotation(kind, value, range.first, range.last + 1)
        }
        val seen = web(text).toList()
        seen.forEach { link(it.range, "url", if (it.value.startsWith("http", true)) it.value else "https://" + it.value) }
        mention.findAll(text).filter { m -> seen.none { m.range.first in it.range } }.forEach { link(it.range, "user", it.groupValues[1].lowercase()) }
        tag.findAll(text).filter { m -> seen.none { m.range.first in it.range } }.forEach { link(it.range, "user", it.value) } // the chat searches for it
    }
}

/** A text whose links can be tapped, while a long press still belongs to the message */
@Composable
fun LinkText(text: String, color: Color, size: TextUnit, line: TextUnit, modifier: Modifier = Modifier, onUser: (String) -> Unit) {
    var shown by remember(text) { mutableStateOf(false) } // the hidden words
    val marked = remember(text, shown) { Links.mark(text, shown) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val context = LocalContext.current
    val open by rememberUpdatedState(onUser)
    Text(marked, modifier.pointerInput(marked) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            val at = layout?.takeIf { up.uptimeMillis - down.uptimeMillis < 400 } ?: return@awaitEachGesture
            val line1 = at.getLineForVerticalPosition(up.position.y)
            if (up.position.x > at.getLineRight(line1)) return@awaitEachGesture
            val hit = marked.getStringAnnotations(at.getOffsetForPosition(up.position), at.getOffsetForPosition(up.position)).firstOrNull() ?: return@awaitEachGesture
            up.consume()
            if (hit.tag == "hidden") shown = true else if (hit.tag == "user") open(hit.item) else if (hit.item.startsWith(ChatStore.LINK)) MainActivity.join.value = hit.item else try {
                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(hit.item)))
            } catch (_: Exception) {
            }
        }
    }, color = color, fontSize = size, lineHeight = line, onTextLayout = { layout = it })
}
