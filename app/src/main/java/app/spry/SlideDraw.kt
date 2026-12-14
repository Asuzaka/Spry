package app.spry

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Font names that map to Android's serif and monospace families (shared by DOCX and PPTX). */
internal object FontNames {
    val SERIF = listOf("times", "cambria", "georgia", "garamond", "book antiqua", "palatino", "bookman",
        "century schoolbook", "century", "serif", "baskerville", "constantia", "minion", "pt astra", "liberation serif")
    val MONO = listOf("courier", "consolas", "mono", "lucida console", "menlo")

    /** How wide a document's font is next to the Android face drawn in its place. */
    fun widthFactor(name: String): Float {
        val n = name.lowercase()
        return when {
            n.contains("calibri") -> 0.9f
            n.contains("narrow") || n.contains("condensed") -> 1f
            n.contains("times") || n.contains("liberation serif") -> 0.87f
            n.contains("cambria") -> 0.93f
            n.contains("garamond") || n.contains("book antiqua") || n.contains("palatino") -> 0.9f
            n.contains("verdana") || n.contains("century gothic") || n.contains("montserrat") -> 1.08f
            n.contains("segoe") || n.contains("open sans") -> 1.02f
            else -> 1f
        }
    }
}

// ---------------------------------------------------------------- paints and fills

sealed class Fill
object NoFill : Fill()
/** The enclosing group's fill. */
object GroupFill : Fill()
class SolidFill(val color: Int) : Fill()
class GradFill(val colors: IntArray, val stops: FloatArray, val angle: Float, val radial: Boolean) : Fill()
/** A picture stretched over the shape; [crop] holds left, top, right, bottom fractions. */
class ImageFill(val part: String, val crop: RectF?, val alpha: Float) : Fill()

class LineSpec(
    val color: Int, val width: Float, val dash: String?, val head: String?, val tail: String?,
    val headSize: String?, val tailSize: String?,
)

/** What items need from the deck while drawing. */
interface SlideRes {
    /** Pixels per slide unit for the drawing under way. */
    val scale: Float
    /** The picture at about [px] pixels wide, or null if it can't be decoded. */
    fun image(part: String, px: Int): Bitmap?
}

abstract class Item {
    abstract fun draw(c: Canvas, res: SlideRes)
}

private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

private fun shaderFor(f: GradFill, w: Float, h: Float): Shader {
    if (f.radial) {
        return RadialGradient(w / 2, h / 2, max(1f, hypot(w, h) / 2), f.colors, f.stops, Shader.TileMode.CLAMP)
    }
    // DrawingML angles run clockwise from the x axis; the gradient spans the box along that line.
    val a = Math.toRadians(f.angle.toDouble())
    val dx = cos(a).toFloat()
    val dy = sin(a).toFloat()
    val half = (kotlin.math.abs(w * dx) + kotlin.math.abs(h * dy)) / 2
    return LinearGradient(w / 2 - dx * half, h / 2 - dy * half, w / 2 + dx * half, h / 2 + dy * half,
        f.colors, f.stops, Shader.TileMode.CLAMP)
}

/** Draws [part] so that its uncropped area fills [w]×[h]; clipped to that box by the caller. */
private fun drawPicture(c: Canvas, res: SlideRes, part: String, crop: RectF?, alpha: Float, w: Float, h: Float, pxScale: Float) {
    val l = crop?.left ?: 0f
    val t = crop?.top ?: 0f
    val r = crop?.right ?: 0f
    val b = crop?.bottom ?: 0f
    val fw = max(0.01f, 1f - l - r)
    val fh = max(0.01f, 1f - t - b)
    val px = (w * pxScale / fw).toInt().coerceIn(16, 4096)
    val bmp = res.image(part, px)
    if (bmp == null) {
        fillPaint.shader = null
        fillPaint.color = 0xFFE8EAED.toInt()
        c.drawRect(0f, 0f, w, h, fillPaint)
        return
    }
    val dst = RectF(-l / fw * w, -t / fh * h, (1f - l) / fw * w, (1f - t) / fh * h)
    c.save()
    c.clipRect(0f, 0f, w, h)
    bitmapPaint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
    c.drawBitmap(bmp, null, dst, bitmapPaint)
    bitmapPaint.alpha = 255
    c.restore()
}

/**
 * A shape: an outline in its own box (0,0)-(w,h), placed by [m]. [open] paths are only stroked;
 * [ends] gives the first and last segment of a line (x0,y0,x1,y1, x2,y2,x3,y3) for arrowheads.
 */
class ShapeItem(
    private val m: Matrix, private val w: Float, private val h: Float, private val path: Path,
    private val fill: Fill?, private val line: LineSpec?, private val open: Boolean, private val ends: FloatArray?,
) : Item() {
    private var shader: Shader? = null
    private val pxScale = m.mapRadius(1f)

    override fun draw(c: Canvas, res: SlideRes) {
        c.save()
        c.concat(m)
        if (!open) when (val f = fill) {
            is SolidFill -> {
                fillPaint.shader = null
                fillPaint.color = f.color
                c.drawPath(path, fillPaint)
            }
            is GradFill -> {
                val s = shader ?: shaderFor(f, w, h).also { shader = it }
                fillPaint.shader = s
                fillPaint.color = 0xFF000000.toInt()
                c.drawPath(path, fillPaint)
                fillPaint.shader = null
            }
            is ImageFill -> {
                c.save()
                c.clipPath(path)
                drawPicture(c, res, f.part, f.crop, f.alpha, w, h, pxScale * res.scale)
                c.restore()
            }
            else -> {}
        }
        line?.let { stroke(c, it, res) }
        c.restore()
    }

    private fun stroke(c: Canvas, l: LineSpec, res: SlideRes) {
        // Never thinner than a device pixel, as PowerPoint draws hairlines.
        val minW = 1f / max(0.001f, res.scale * pxScale)
        val sw = max(l.width, minW)
        strokePaint.color = l.color
        strokePaint.strokeWidth = sw
        strokePaint.strokeCap = if (l.dash == "sysDot" || l.dash == "dot") Paint.Cap.ROUND else Paint.Cap.BUTT
        strokePaint.pathEffect = dashFor(l.dash, sw)
        c.drawPath(path, strokePaint)
        strokePaint.pathEffect = null
        val e = ends ?: return
        if (l.head != null && l.head != "none") arrow(c, l.head, l.headSize, sw, e[2], e[3], e[0], e[1], l.color)
        if (l.tail != null && l.tail != "none") arrow(c, l.tail, l.tailSize, sw, e[4], e[5], e[6], e[7], l.color)
    }

    private fun dashFor(d: String?, w: Float): DashPathEffect? = when (d) {
        null, "solid" -> null
        "dot", "sysDot" -> DashPathEffect(floatArrayOf(0.01f, w * 2), 0f)
        "dash", "sysDash" -> DashPathEffect(floatArrayOf(w * 3, w * 3), 0f)
        "lgDash" -> DashPathEffect(floatArrayOf(w * 8, w * 3), 0f)
        "dashDot", "sysDashDot" -> DashPathEffect(floatArrayOf(w * 3, w * 2, 0.01f, w * 2), 0f)
        else -> DashPathEffect(floatArrayOf(w * 6, w * 3), 0f)
    }

    /** An arrowhead at (tx,ty) pointing away from (fx,fy). */
    private fun arrow(c: Canvas, type: String, size: String?, w: Float, fx: Float, fy: Float, tx: Float, ty: Float, color: Int) {
        val k = when (size) { "sm" -> 2f; "lg" -> 5f; else -> 3f }
        val len = max(w * k, 6f)
        val half = len / 2
        val a = atan2(ty - fy, tx - fx)
        val ca = cos(a); val sa = sin(a)
        fun pt(along: Float, across: Float) = floatArrayOf(tx + ca * along - sa * across, ty + sa * along + ca * across)
        val p = Path()
        val tip = pt(0f, 0f); val l = pt(-len, -half); val r = pt(-len, half)
        when (type) {
            "arrow" -> {
                p.moveTo(l[0], l[1]); p.lineTo(tip[0], tip[1]); p.lineTo(r[0], r[1])
                strokePaint.pathEffect = null
                c.drawPath(p, strokePaint)
                return
            }
            "oval" -> { fillPaint.shader = null; fillPaint.color = color; c.drawCircle(tx, ty, half, fillPaint); return }
            "diamond" -> {
                val f = pt(half, 0f); val b = pt(-half, 0f); val u = pt(0f, -half); val d = pt(0f, half)
                p.moveTo(f[0], f[1]); p.lineTo(u[0], u[1]); p.lineTo(b[0], b[1]); p.lineTo(d[0], d[1]); p.close()
            }
            "stealth" -> {
                val n = pt(-len * 0.6f, 0f)
                p.moveTo(tip[0], tip[1]); p.lineTo(l[0], l[1]); p.lineTo(n[0], n[1]); p.lineTo(r[0], r[1]); p.close()
            }
            else -> { p.moveTo(tip[0], tip[1]); p.lineTo(l[0], l[1]); p.lineTo(r[0], r[1]); p.close() }
        }
        fillPaint.shader = null
        fillPaint.color = color
        c.drawPath(p, fillPaint)
    }
}

class PictureItem(
    private val m: Matrix, private val w: Float, private val h: Float, private val part: String,
    private val crop: RectF?, private val alpha: Float, private val clip: Path?,
) : Item() {
    private val pxScale = m.mapRadius(1f)

    override fun draw(c: Canvas, res: SlideRes) {
        c.save()
        c.concat(m)
        clip?.let { c.clipPath(it) }
        drawPicture(c, res, part, crop, alpha, w, h, pxScale * res.scale)
        c.restore()
    }
}

/** A frame for content that isn't drawn (charts, unknown objects): a pale box with a bar glyph. */
class PlaceholderItem(private val m: Matrix, private val w: Float, private val h: Float) : Item() {
    override fun draw(c: Canvas, res: SlideRes) {
        c.save()
        c.concat(m)
        fillPaint.shader = null
        fillPaint.color = 0xFFF1F3F4.toInt()
        c.drawRect(0f, 0f, w, h, fillPaint)
        val s = min(w, h) * 0.25f
        val x0 = w / 2 - s / 2
        val y1 = h / 2 + s / 2
        fillPaint.color = 0xFFBDC1C6.toInt()
        val bw = s / 4
        for ((k, frac) in floatArrayOf(0.5f, 1f, 0.75f).withIndex()) {
            val x = x0 + k * bw * 1.5f
            c.drawRect(x, y1 - s * frac, x + bw, y1, fillPaint)
        }
        c.restore()
    }
}

/** Laid-out text: each layout at its own offset, placed by [m]. */
class TextItem(private val m: Matrix, private val lines: List<Triple<StaticLayout, Float, Float>>) : Item() {
    /** The text, and its box in slide units, for screen readers. */
    fun spoken(): Pair<RectF, String>? {
        val text = lines.joinToString("\n") { it.first.text.toString().trim() }.trim()
        if (text.isEmpty()) return null
        val box = RectF()
        for ((layout, x, y) in lines) box.union(x, y, x + layout.width, y + layout.height)
        m.mapRect(box)
        return box to text
    }

    override fun draw(c: Canvas, res: SlideRes) {
        c.save()
        c.concat(m)
        for ((layout, x, y) in lines) {
            c.save()
            c.translate(x, y)
            layout.draw(c)
            c.restore()
        }
        c.restore()
    }
}

// ---------------------------------------------------------------- text spans

/** Size, face, width and baseline of one run, all in slide units. */
class RunSpan(
    private val size: Float, private val face: Typeface, private val scaleX: Float, private val shift: Float, private val spacing: Float,
) : MetricAffectingSpan() {
    override fun updateMeasureState(p: TextPaint) = apply(p)
    override fun updateDrawState(p: TextPaint) = apply(p)
    private fun apply(p: TextPaint) {
        p.textSize = size
        p.typeface = face
        p.textScaleX = scaleX
        p.letterSpacing = spacing
        if (shift != 0f) p.baselineShift += (-size * shift).toInt()
    }
}

/** First-line and following margins, with a bullet or number drawn at [labelX] on the first line. */
class BulletSpan(
    private val label: String?, private val labelX: Float, private val paint: TextPaint?,
    private val first: Int, private val rest: Int,
) : LeadingMarginSpan {
    override fun getLeadingMargin(isFirst: Boolean) = if (isFirst) first else rest
    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, isFirst: Boolean, layout: Layout?,
    ) {
        if (label == null || paint == null || !isFirst || (text as Spanned).getSpanStart(this) != start) return
        c.drawText(label, x + labelX, baseline.toFloat(), paint)
    }
}

// ---------------------------------------------------------------- geometry

class Geo(val path: Path, val open: Boolean, val ends: FloatArray?, val text: RectF)

object Geometry {
    /** A preset shape in a w×h box; [adj] holds the file's adjust values (1/100000 units). */
    fun preset(name: String?, w: Float, h: Float, adj: Map<String, Float>): Geo {
        val p = Path()
        val ss = min(w, h)
        fun a(key: String, def: Float) = (adj[key] ?: def) / 100000f
        val full = RectF(0f, 0f, w, h)
        fun poly(vararg xy: Float): Path {
            p.moveTo(xy[0], xy[1])
            var i = 2
            while (i < xy.size) { p.lineTo(xy[i], xy[i + 1]); i += 2 }
            p.close()
            return p
        }
        when (name) {
            null, "rect", "flowChartProcess", "flowChartPredefinedProcess", "flowChartInternalStorage" -> p.addRect(full, Path.Direction.CW)
            "roundRect", "flowChartAlternateProcess" -> {
                val r = ss * a("adj", 16667f)
                p.addRoundRect(full, r, r, Path.Direction.CW)
                val i = r * 0.29289f
                return Geo(p, false, null, RectF(i, i, w - i, h - i))
            }
            "flowChartTerminator" -> { val r = min(h / 2, w / 2); p.addRoundRect(full, r, r, Path.Direction.CW) }
            "ellipse", "flowChartConnector", "donut", "noSmoking", "pie", "chord", "teardrop", "cloud", "flowChartOr", "flowChartSummingJunction" -> {
                p.addOval(full, Path.Direction.CW)
                return Geo(p, false, null, RectF(w * 0.1464f, h * 0.1464f, w * 0.8536f, h * 0.8536f))
            }
            "triangle", "flowChartExtract", "flowChartMerge" -> {
                val x = w * a("adj", 50000f)
                if (name == "flowChartMerge") poly(0f, 0f, w, 0f, w / 2, h) else poly(x, 0f, w, h, 0f, h)
                return Geo(p, false, null, RectF(w / 4, h / 2, w * 3 / 4, h))
            }
            "rtTriangle" -> poly(0f, 0f, w, h, 0f, h)
            "diamond", "flowChartDecision" -> {
                poly(w / 2, 0f, w, h / 2, w / 2, h, 0f, h / 2)
                return Geo(p, false, null, RectF(w / 4, h / 4, w * 3 / 4, h * 3 / 4))
            }
            "parallelogram", "flowChartInputOutput" -> { val x = ss * a("adj", 25000f); poly(x, 0f, w, 0f, w - x, h, 0f, h) }
            "trapezoid" -> { val x = ss * a("adj", 25000f); poly(x, 0f, w - x, 0f, w, h, 0f, h) }
            "pentagon" -> poly(w / 2, 0f, w, h * 0.382f, w * 0.809f, h, w * 0.191f, h, 0f, h * 0.382f)
            "hexagon" -> { val x = ss * a("adj", 25000f); poly(x, 0f, w - x, 0f, w, h / 2, w - x, h, x, h, 0f, h / 2) }
            "octagon" -> { val x = ss * a("adj", 29289f); poly(x, 0f, w - x, 0f, w, x, w, h - x, w - x, h, x, h, 0f, h - x, 0f, x) }
            "homePlate" -> { val x = ss * a("adj", 50000f); poly(0f, 0f, w - x, 0f, w, h / 2, w - x, h, 0f, h) }
            "chevron" -> { val x = ss * a("adj", 50000f); poly(0f, 0f, w - x, 0f, w, h / 2, w - x, h, 0f, h, x, h / 2) }
            "rightArrow", "leftArrow", "upArrow", "downArrow", "leftRightArrow" -> arrowShape(p, name, w, h, ss, adj)
            "plus", "flowChartPunchedCard" -> {
                if (name == "plus") {
                    val x = ss * a("adj", 25000f)
                    poly(x, 0f, w - x, 0f, w - x, x, w, x, w, h - x, w - x, h - x, w - x, h, x, h, x, h - x, 0f, h - x, 0f, x, x, x)
                } else { val x = w * 0.2f; poly(x, 0f, w, 0f, w, h, 0f, h, 0f, h * 0.2f) }
            }
            "snip1Rect" -> { val x = ss * a("adj", 16667f); poly(0f, 0f, w - x, 0f, w, x, w, h, 0f, h) }
            "snip2SameRect" -> { val x = ss * a("adj1", 16667f); poly(x, 0f, w - x, 0f, w, x, w, h, 0f, h, 0f, x) }
            "round1Rect", "round2SameRect", "round2DiagRect" -> {
                val r = ss * a(if (name == "round1Rect") "adj" else "adj1", 16667f)
                val radii = when (name) {
                    "round1Rect" -> floatArrayOf(0f, 0f, r, r, 0f, 0f, 0f, 0f)
                    "round2SameRect" -> floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    else -> floatArrayOf(r, r, 0f, 0f, r, r, 0f, 0f)
                }
                p.addRoundRect(full, radii, Path.Direction.CW)
            }
            "frame" -> {
                val x = ss * a("adj1", 12500f)
                p.fillType = Path.FillType.EVEN_ODD
                p.addRect(full, Path.Direction.CW)
                p.addRect(x, x, w - x, h - x, Path.Direction.CW)
            }
            "star5", "star4", "star6", "star8", "star10", "star12", "star16", "star24", "star7" -> star(p, name.removePrefix("star").toInt(), w, h)
            "wedgeRectCallout", "wedgeRoundRectCallout", "wedgeEllipseCallout", "cloudCallout" -> {
                val body = Path()
                when (name) {
                    "wedgeRectCallout" -> body.addRect(full, Path.Direction.CW)
                    "wedgeRoundRectCallout" -> body.addRoundRect(full, ss * 0.16667f, ss * 0.16667f, Path.Direction.CW)
                    else -> body.addOval(full, Path.Direction.CW)
                }
                val tx = w / 2 + w * a("adj1", -20833f)
                val ty = h / 2 + h * a("adj2", 62500f)
                val tail = Path()
                // A wedge from the centre towards the tip, wide where it leaves the body.
                val ang = atan2(ty - h / 2, tx - w / 2)
                val bw = ss * 0.12f
                tail.moveTo(w / 2 - sin(ang) * bw, h / 2 + cos(ang) * bw)
                tail.lineTo(tx, ty)
                tail.lineTo(w / 2 + sin(ang) * bw, h / 2 - cos(ang) * bw)
                tail.close()
                body.op(tail, Path.Op.UNION)
                p.addPath(body)
            }
            "line", "straightConnector1" -> {
                p.moveTo(0f, 0f); p.lineTo(w, h)
                return Geo(p, true, floatArrayOf(0f, 0f, w, h, 0f, 0f, w, h), full)
            }
            "bentConnector2" -> {
                p.moveTo(0f, 0f); p.lineTo(w, 0f); p.lineTo(w, h)
                return Geo(p, true, floatArrayOf(0f, 0f, w, 0f, w, 0f, w, h), full)
            }
            "bentConnector3", "bentConnector4", "bentConnector5" -> {
                val x = w * a("adj1", 50000f)
                p.moveTo(0f, 0f); p.lineTo(x, 0f); p.lineTo(x, h); p.lineTo(w, h)
                return Geo(p, true, floatArrayOf(0f, 0f, x, 0f, x, h, w, h), full)
            }
            "curvedConnector2", "curvedConnector3", "curvedConnector4", "curvedConnector5" -> {
                val x = w * a("adj1", 50000f)
                p.moveTo(0f, 0f); p.cubicTo(x, 0f, x, h, w, h)
                return Geo(p, true, floatArrayOf(0f, 0f, x, 0f, x, h, w, h), full)
            }
            "arc" -> {
                val st = (adj["adj1"] ?: 16200000f) / 60000f
                val en = (adj["adj2"] ?: 0f) / 60000f
                var sw = en - st
                if (sw <= 0) sw += 360f
                p.addArc(full, st, sw)
                return Geo(p, true, null, full)
            }
            "blockArc" -> {
                val st = (adj["adj1"] ?: 10800000f) / 60000f
                val en = (adj["adj2"] ?: 0f) / 60000f
                var sw = en - st
                if (sw <= 0) sw += 360f
                val t = ss * a("adj3", 25000f)
                p.arcTo(full, st, sw)
                p.arcTo(RectF(t, t, w - t, h - t), st + sw, -sw)
                p.close()
            }
            "leftBracket", "rightBracket", "leftBrace", "rightBrace", "bracketPair", "bracePair" -> {
                val r = min(w, h / 4)
                if (name.startsWith("left") || name.endsWith("Pair")) { p.moveTo(w * 0.5f, 0f); p.quadTo(0f, 0f, 0f, r); p.lineTo(0f, h - r); p.quadTo(0f, h, w * 0.5f, h) }
                if (name.startsWith("right") || name.endsWith("Pair")) { p.moveTo(w * 0.5f, 0f); p.quadTo(w, 0f, w, r); p.lineTo(w, h - r); p.quadTo(w, h, w * 0.5f, h) }
                return Geo(p, true, null, full)
            }
            else -> p.addRect(full, Path.Direction.CW)
        }
        return Geo(p, false, null, full)
    }

    private fun arrowShape(p: Path, name: String, w: Float, h: Float, ss: Float, adj: Map<String, Float>) {
        val vertical = name == "upArrow" || name == "downArrow"
        // Work in a horizontal frame (length L, thickness T) and swap for vertical arrows.
        val len = if (vertical) h else w
        val th = if (vertical) w else h
        val shaft = th * (adj["adj1"] ?: 50000f) / 100000f
        val head = min(len, ss * (adj["adj2"] ?: 50000f) / 100000f)
        val y0 = (th - shaft) / 2
        val y1 = y0 + shaft
        val pts = when (name) {
            "leftArrow", "upArrow" -> floatArrayOf(0f, th / 2, head, 0f, head, y0, len, y0, len, y1, head, y1, head, th)
            "leftRightArrow" -> floatArrayOf(0f, th / 2, head, 0f, head, y0, len - head, y0, len - head, 0f, len, th / 2,
                len - head, th, len - head, y1, head, y1, head, th)
            else -> floatArrayOf(0f, y0, len - head, y0, len - head, 0f, len, th / 2, len - head, th, len - head, y1, 0f, y1)
        }
        for (i in pts.indices step 2) {
            val x = if (vertical) pts[i + 1] else pts[i]
            val y = if (vertical) pts[i] else pts[i + 1]
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        p.close()
    }

    private fun star(p: Path, n: Int, w: Float, h: Float) {
        val inner = if (n == 5) 0.38f else if (n == 4) 0.25f else 0.5f
        for (i in 0 until n * 2) {
            val r = if (i % 2 == 0) 1f else inner
            val a = Math.PI * i / n - Math.PI / 2
            val x = w / 2 + (w / 2) * r * cos(a).toFloat()
            val y = h / 2 + (h / 2) * r * sin(a).toFloat()
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        p.close()
    }

    /** A custom outline from `a:custGeom`; null when it uses formulas this reader doesn't evaluate. */
    fun custom(cust: XNode, w: Float, h: Float): Geo? {
        val lst = cust.child("pathLst") ?: return null
        val p = Path()
        var anyFill = false
        for (path in lst.all("path")) {
            val pw = path.float("w")?.takeIf { it > 0f } ?: w
            val ph = path.float("h")?.takeIf { it > 0f } ?: h
            val sx = w / pw
            val sy = h / ph
            if (path.attr("fill") != "none") anyFill = true
            var cx = 0f
            var cy = 0f
            for (cmd in path.children) {
                val pts = cmd.all("pt").map { pt ->
                    val x = pt.attr("x")?.toFloatOrNull() ?: return null
                    val y = pt.attr("y")?.toFloatOrNull() ?: return null
                    floatArrayOf(x * sx, y * sy)
                }
                when (cmd.name) {
                    "moveTo" -> pts.firstOrNull()?.let { p.moveTo(it[0], it[1]); cx = it[0]; cy = it[1] }
                    "lnTo" -> pts.firstOrNull()?.let { p.lineTo(it[0], it[1]); cx = it[0]; cy = it[1] }
                    "cubicBezTo" -> if (pts.size == 3) { p.cubicTo(pts[0][0], pts[0][1], pts[1][0], pts[1][1], pts[2][0], pts[2][1]); cx = pts[2][0]; cy = pts[2][1] }
                    "quadBezTo" -> if (pts.size == 2) { p.quadTo(pts[0][0], pts[0][1], pts[1][0], pts[1][1]); cx = pts[1][0]; cy = pts[1][1] }
                    "arcTo" -> {
                        val wr = (cmd.float("wR") ?: return null) * sx
                        val hr = (cmd.float("hR") ?: return null) * sy
                        val st = (cmd.float("stAng") ?: return null) / 60000f
                        val sw = (cmd.float("swAng") ?: return null) / 60000f
                        val rad = Math.toRadians(st.toDouble())
                        val ox = cx - wr * cos(rad).toFloat()
                        val oy = cy - hr * sin(rad).toFloat()
                        p.arcTo(RectF(ox - wr, oy - hr, ox + wr, oy + hr), st, sw)
                        val end = Math.toRadians((st + sw).toDouble())
                        cx = ox + wr * cos(end).toFloat()
                        cy = oy + hr * sin(end).toFloat()
                    }
                    "close" -> p.close()
                }
            }
        }
        return Geo(p, !anyFill, null, RectF(0f, 0f, w, h))
    }
}
