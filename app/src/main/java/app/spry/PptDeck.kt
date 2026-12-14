package app.spry

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.util.LruCache
import java.io.IOException
import kotlin.math.max

/**
 * Old PowerPoint presentations (.ppt, PowerPoint 97–2003) as fixed slides: backgrounds, master
 * shapes, preset shapes with fills and outlines, lines, pictures, groups and text with its
 * paragraph and character formatting. Lengths are master units, 576 to the inch.
 */
class PptDeck(private val cfb: Cfb) : PagedDoc {

    private val d: ByteArray = cfb.stream("PowerPoint Document") ?: throw UnsupportedFormatException("ppt")
    private val pictures: ByteArray? by lazy { cfb.stream("Pictures") }

    private val persist = HashMap<Int, Int>()
    private class SlideRef(val persistId: Int, val slideId: Int)
    private val slides: List<SlideRef>
    private val masters = HashMap<Int, Int>()
    /** Text kept outside the drawing (older files): per slide persist id, groups of text records. */
    private val outline = HashMap<Int, ArrayList<ArrayList<Rec>>>()
    private val fonts = ArrayList<String>()
    private val blips = ArrayList<Int>()
    private var defaults = Props()
    private var basePf = PF()
    private var baseCf = CF()
    private val envStyles = HashMap<Int, Array<Pair<PF, CF>>>()

    val width: Float
    val height: Float
    override val count get() = slides.size
    override val pointsPerUnit = 72f / 576f
    override fun pageWidth(index: Int) = width
    override fun pageHeight(index: Int) = height

    private val prepared = LruCache<Int, List<Item>>(12)
    private val res = Res()

    // ================================================================ records

    private fun u8(p: Int) = if (p in d.indices) d[p].toInt() and 0xFF else 0
    private fun u16(p: Int) = u8(p) or (u8(p + 1) shl 8)
    private fun i16(p: Int) = u16(p).toShort().toInt()
    private fun i32(p: Int) = u16(p) or (u16(p + 2) shl 16)

    private class Rec(val type: Int, val inst: Int, val container: Boolean, val body: Int, val len: Int) {
        val end get() = body + len
    }

    private fun rec(p: Int): Rec? {
        if (p < 0 || p + 8 > d.size) return null
        val vi = u16(p)
        val len = i32(p + 4)
        if (len < 0 || p + 8 + len > d.size) return null
        return Rec(u16(p + 2), vi ushr 4, vi and 0xF == 0xF, p + 8, len)
    }

    private fun children(r: Rec): List<Rec> {
        val out = ArrayList<Rec>()
        var p = r.body
        while (p + 8 <= r.end) {
            val c = rec(p) ?: break
            if (c.end > r.end) break
            out += c
            p = c.end
        }
        return out
    }

    private fun child(r: Rec?, type: Int, inst: Int = -1) =
        r?.let { children(it).firstOrNull { c -> c.type == type && (inst < 0 || c.inst == inst) } }

    // ================================================================ document

    init {
        if (cfb.has("EncryptedSummary")) throw ProtectedFileException()
        val cu = cfb.stream("Current User") ?: throw UnsupportedFormatException("ppt: no current user")
        fun cu32(p: Int) = if (p + 4 <= cu.size) (cu[p].toInt() and 0xFF) or ((cu[p + 1].toInt() and 0xFF) shl 8) or
            ((cu[p + 2].toInt() and 0xFF) shl 16) or ((cu[p + 3].toInt() and 0xFF) shl 24) else 0
        var edit = cu32(16)
        var docRef = -1
        val seen = HashSet<Int>()
        while (edit > 0 && seen.add(edit)) {
            val ue = rec(edit)
            if (ue == null || ue.type != 0x0FF5) break
            if (docRef < 0) docRef = i32(ue.body + 16)
            rec(i32(ue.body + 12))?.takeIf { it.type == 0x1772 }?.let { pd ->
                var p = pd.body
                while (p + 4 <= pd.end) {
                    val v = i32(p)
                    val id = v and 0xFFFFF
                    val n = v ushr 20
                    for (k in 0 until n) persist.putIfAbsent(id + k, i32(p + 4 + k * 4))
                    p += 4 + n * 4
                }
            }
            edit = i32(ue.body + 8)
        }
        val doc = persist[docRef]?.let { rec(it) }?.takeIf { it.type == 0x03E8 }
            ?: throw UnsupportedFormatException("ppt: no document")
        val atom = child(doc, 0x03E9)
        width = (atom?.let { i32(it.body) }?.takeIf { it > 0 } ?: 5760).toFloat()
        height = (atom?.let { i32(it.body + 4) }?.takeIf { it > 0 } ?: 4320).toFloat()

        val env = child(doc, 0x03F2)
        child(env, 0x07D5)?.let { fc ->
            for (fe in children(fc)) if (fe.type == 0x0FB7) {
                val sb = StringBuilder()
                for (k in 0 until 32) { val ch = u16(fe.body + k * 2); if (ch == 0) break; sb.append(ch.toChar()) }
                fonts += sb.toString()
            }
        }
        child(env, 0x0FA4)?.let { baseCf = cfException(it.body).first }
        child(env, 0x0FA5)?.let { basePf = pfException(it.body + 2).first }
        for (r in children(env ?: doc)) if (r.type == 0x0FA3) envStyles[r.inst] = masterStyle(r)

        child(child(doc, 0x040B), 0xF000)?.let { dgg ->
            child(dgg, 0xF00B)?.let { defaults = props(it, null) }
            child(dgg, 0xF001)?.let { store -> for (b in children(store)) blips += if (b.type == 0xF007) i32(b.body + 28) else -1 }
        }

        val list = ArrayList<SlideRef>()
        for (slwt in children(doc)) {
            if (slwt.type != 0x0FF0) continue
            var current: ArrayList<ArrayList<Rec>>? = null
            for (r in children(slwt)) when (r.type) {
                0x03F3 -> {
                    val pid = i32(r.body)
                    val sid = i32(r.body + 12)
                    when (slwt.inst) {
                        0 -> { list += SlideRef(pid, sid); current = ArrayList<ArrayList<Rec>>().also { outline[pid] = it } }
                        1 -> masters[sid] = pid
                    }
                }
                0x0F9F -> current?.add(arrayListOf(r))
                else -> current?.lastOrNull()?.add(r)
            }
        }
        slides = list.filter { s -> !hidden(s) }
        if (slides.isEmpty() && list.isEmpty()) throw IOException("No slides")
    }

    private fun slideRec(s: SlideRef) = persist[s.persistId]?.let { rec(it) }?.takeIf { it.type == 0x03EE }

    private fun hidden(s: SlideRef): Boolean {
        val info = child(slideRec(s), 0x03F9) ?: return false
        return u16(info.body + 10) and 0x4 != 0
    }

    // ================================================================ pages

    override fun text(index: Int): List<Pair<RectF, String>> =
        (prepared.get(index) ?: prepare(index).also { prepared.put(index, it) }).mapNotNull { (it as? TextItem)?.spoken() }

    override fun draw(c: Canvas, index: Int, scale: Float) {
        val items = prepared.get(index) ?: prepare(index).also { prepared.put(index, it) }
        res.scale = scale
        c.save()
        c.scale(scale, scale)
        c.clipRect(0f, 0f, width, height)
        for (item in items) {
            try {
                item.draw(c, res)
            } catch (e: Exception) {
                Log.w(TAG, "draw failed on slide $index", e)
            }
        }
        c.restore()
    }

    /** What one slide's drawing needs: its colours, master text styles and outline text. */
    private inner class Ctx(val scheme: IntArray, val styles: Map<Int, Array<Pair<PF, CF>>>, val texts: List<List<Rec>>, val number: Int) {
        val items = ArrayList<Item>()
        /** The masters' shapes by id: placeholders on a slide take their look from these. */
        val masterShapes = HashMap<Int, Props>()
    }

    private fun collectShapes(r: Rec, into: HashMap<Int, Props>, depth: Int = 0) {
        if (depth > 8) return
        for (c in children(r)) when (c.type) {
            0xF003 -> collectShapes(c, into, depth + 1)
            0xF004 -> child(c, 0xF00A)?.let { into[i32(it.body)] = props(child(c, 0xF00B), child(c, 0xF122)) }
        }
    }

    private fun prepare(index: Int): List<Item> {
        val ref = slides.getOrNull(index) ?: return emptyList()
        val slide = slideRec(ref) ?: return emptyList()
        val flags = child(slide, 0x03EF)?.let { u16(it.body + 20) } ?: 7
        // The chain of masters: a title master (itself a slide) may sit between the slide and the main master.
        val chain = ArrayList<Rec>()
        var cur: Rec? = slide
        while (cur != null && chain.size < 4) {
            val mid = child(cur, 0x03EF)?.let { i32(it.body + 12) } ?: break
            val m = masters[mid]?.let { persist[it] }?.let { rec(it) } ?: break
            if (m.type != 0x03EE && m.type != 0x03F8) break
            chain += m
            cur = if (m.type == 0x03F8) null else m
        }
        val main = chain.lastOrNull { it.type == 0x03F8 }
        val schemeRec = (if (flags and 2 == 0) child(slide, 0x07F0, 1) else null)
            ?: chain.firstNotNullOfOrNull { child(it, 0x07F0, 1) }
        val scheme = IntArray(8) { k ->
            schemeRec?.let { s -> rgb(u8(s.body + k * 4), u8(s.body + k * 4 + 1), u8(s.body + k * 4 + 2)) } ?: DEFAULT_SCHEME[k]
        }
        val styles = HashMap(envStyles)
        main?.let { for (r in children(it)) if (r.type == 0x0FA3) styles[r.inst] = masterStyle(r) }
        val ctx = Ctx(scheme, styles, outline[ref.persistId].orEmpty(), index + 1)
        for (m in chain) child(child(m, 0x040C), 0xF002)?.let { collectShapes(it, ctx.masterShapes) }

        // Background: the slide's own, or the first master's that has one.
        val bgFrom = (if (flags and 4 == 0) listOf(slide) else emptyList()) + chain
        val bg = bgFrom.firstNotNullOfOrNull { background(it) }
        val full = Path().apply { addRect(0f, 0f, width, height, Path.Direction.CW) }
        ctx.items += ShapeItem(Matrix(), width, height, full, SolidFill(scheme[0]), null, false, null)
        bg?.let { fillOf(it, scheme)?.let { f -> ctx.items += ShapeItem(Matrix(), width, height, full, f, null, false, null) } }

        // Master shapes (not their placeholders), main master first.
        if (flags and 1 != 0) {
            for (m in chain.reversed()) {
                val mf = if (m.type == 0x03EE) child(m, 0x03EF)?.let { u16(it.body + 20) } ?: 1 else 1
                if (m.type == 0x03EE && mf and 1 == 0) continue
                drawing(m, ctx, master = true)
            }
        }
        drawing(slide, ctx, master = false)
        return ctx.items
    }

    private fun background(container: Rec): Props? {
        val dg = child(child(container, 0x040C), 0xF002) ?: return null
        val sp = child(dg, 0xF004) ?: return null
        val fsp = child(sp, 0xF00A) ?: return null
        if (i32(fsp.body + 4) and 0x400 == 0) return null
        return props(child(sp, 0xF00B), child(sp, 0xF122))
    }

    private fun drawing(container: Rec, ctx: Ctx, master: Boolean) {
        val dg = child(child(container, 0x040C), 0xF002) ?: return
        child(dg, 0xF003)?.let { group(it, Matrix(), ctx, master, top = true) }
    }

    private fun group(spgr: Rec, parent: Matrix, ctx: Ctx, master: Boolean, top: Boolean) {
        val kids = children(spgr)
        var m = parent
        val first = kids.firstOrNull()
        if (!top && first != null && first.type == 0xF004) {
            // The group's own record maps its children's coordinates onto its box.
            val fspgr = child(first, 0xF009)
            val box = anchor(first)
            if (fspgr != null && box != null) {
                val l = i32(fspgr.body).toFloat(); val t = i32(fspgr.body + 4).toFloat()
                val r = i32(fspgr.body + 8).toFloat(); val b = i32(fspgr.body + 12).toFloat()
                val p = props(child(first, 0xF00B), child(first, 0xF122))
                val fl = child(first, 0xF00A)?.let { i32(it.body + 4) } ?: 0
                val pl = placed(box, p, fl, parent)
                val bx = pl.box
                val local = pl.m
                local.preScale(bx.width() / max(1f, r - l), bx.height() / max(1f, b - t))
                local.preTranslate(-l, -t)
                m = local
            }
        }
        for ((k, c) in kids.withIndex()) {
            if (k == 0 && c.type == 0xF004) continue
            try {
                when (c.type) {
                    0xF004 -> shape(c, m, ctx, master)
                    0xF003 -> group(c, m, ctx, master, top = false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "shape skipped", e)
            }
        }
    }

    private fun anchor(sp: Rec): RectF? {
        child(sp, 0xF010)?.let { a ->
            return if (a.len >= 16) RectF(i32(a.body + 4).toFloat(), i32(a.body).toFloat(), i32(a.body + 8).toFloat(), i32(a.body + 12).toFloat())
            else RectF(i16(a.body + 2).toFloat(), i16(a.body).toFloat(), i16(a.body + 4).toFloat(), i16(a.body + 6).toFloat())
        }
        child(sp, 0xF00F)?.let { a ->
            return RectF(i32(a.body).toFloat(), i32(a.body + 4).toFloat(), i32(a.body + 8).toFloat(), i32(a.body + 12).toFloat())
        }
        return null
    }

    private class Placed(val box: RectF, val m: Matrix, val text: Matrix)

    /**
     * The shape's true box (rotated shapes store a turned box), the matrix placing (0,0,w,h) on the
     * slide, and the one for its text, which is not mirrored by flips.
     */
    private fun placed(box: RectF, p: Props, flags: Int, parent: Matrix): Placed {
        val rot = ((p[4] ?: 0) / 65536f).let { ((it % 360f) + 360f) % 360f }
        var b = RectF(box)
        if (rot in 45f..<135f || rot in 225f..<315f) {
            val cx = box.centerX(); val cy = box.centerY()
            b = RectF(cx - box.height() / 2, cy - box.width() / 2, cx + box.height() / 2, cy + box.width() / 2)
        }
        val m = Matrix(parent)
        m.preTranslate(b.left, b.top)
        val w = b.width(); val h = b.height()
        if (rot != 0f) m.preRotate(rot, w / 2, h / 2)
        val text = Matrix(m)
        if (flags and 0x40 != 0) m.preScale(-1f, 1f, w / 2, h / 2)
        if (flags and 0x80 != 0) m.preScale(1f, -1f, w / 2, h / 2)
        return Placed(b, m, text)
    }

    private fun shape(sp: Rec, parent: Matrix, ctx: Ctx, master: Boolean) {
        val fsp = child(sp, 0xF00A) ?: return
        val spt = fsp.inst
        val flags = i32(fsp.body + 4)
        if (flags and 0x408 != 0) return // deleted, or the background
        val placeholder = child(child(sp, 0xF011), 0x0BC3) != null
        if (master && placeholder) return
        val box = anchor(sp) ?: return
        val own = props(child(sp, 0xF00B), child(sp, 0xF122))
        val p = own[0x301]?.let { ctx.masterShapes[it] }?.let { overlay(it, own) } ?: own
        val pl = placed(box, p, flags, parent)
        val m = pl.m
        val w = pl.box.width(); val h = pl.box.height()
        val items = ctx.items
        val pib = p[0x104]
        when {
            pib != null && pib > 0 -> {
                val crop = RectF((p[0x102] ?: 0) / 65536f, (p[0x100] ?: 0) / 65536f, (p[0x103] ?: 0) / 65536f, (p[0x101] ?: 0) / 65536f)
                items += PictureItem(m, w, h, "pib:$pib", crop.takeIf { !it.isEmpty || it.left != 0f || it.top != 0f }, 1f, null)
                lineOf(p, ctx.scheme, defaultOn = false)?.let { line ->
                    items += ShapeItem(m, w, h, Path().apply { addRect(0f, 0f, w, h, Path.Direction.CW) }, null, line, false, null)
                }
            }
            spt == 20 || spt in 32..40 -> {
                val path = Path().apply { moveTo(0f, 0f); lineTo(w, h) }
                lineOf(p, ctx.scheme, defaultOn = true)?.let { items += ShapeItem(m, w, h, path, null, it, true, floatArrayOf(0f, 0f, w, h, 0f, 0f, w, h)) }
            }
            else -> {
                val geo = Geometry.preset(PRESETS[spt] ?: "rect", w, h, emptyMap())
                val fill = if (geo.open) null else fillOf(p, ctx.scheme)
                val line = lineOf(p, ctx.scheme, defaultOn = spt != 202)
                if (fill != null || line != null) items += ShapeItem(m, w, h, geo.path, fill, line, geo.open, geo.ends)
                // Text keeps its point size inside scaled groups: lay it out in slide units.
                val tm = pl.text
                val v = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
                tm.mapPoints(v)
                val sx = max(1e-4f, Math.hypot((v[2] - v[0]).toDouble(), (v[3] - v[1]).toDouble()).toFloat())
                val sy = max(1e-4f, Math.hypot((v[4] - v[0]).toDouble(), (v[5] - v[1]).toDouble()).toFloat())
                tm.preScale(1f / sx, 1f / sy)
                val area = RectF(geo.text.left * sx, geo.text.top * sy, geo.text.right * sx, geo.text.bottom * sy)
                text(sp, p, area, tm, ctx)?.let { items += it }
            }
        }
    }

    // ================================================================ shape properties

    /** OfficeArt properties; boolean sets keep track of which bits were given. */
    private class Props(val map: HashMap<Int, Int> = HashMap()) {
        operator fun get(pid: Int) = map[pid]
    }

    private fun props(primary: Rec?, tertiary: Rec?): Props {
        val out = Props()
        for (r in listOfNotNull(primary, tertiary)) {
            for (k in 0 until r.inst) {
                val at = r.body + k * 6
                if (at + 6 > r.end) break
                val pid = u16(at) and 0x3FFF
                val v = i32(at + 2)
                val old = out.map[pid]
                out.map[pid] = if (pid and 0x3F == 0x3F && old != null) mergeBools(old, v) else v
            }
        }
        return out
    }

    private fun overlay(base: Props, over: Props): Props {
        val out = Props(HashMap(base.map))
        for ((pid, v) in over.map) {
            val old = out.map[pid]
            out.map[pid] = if (pid and 0x3F == 0x3F && old != null) mergeBools(old, v) else v
        }
        return out
    }

    private fun mergeBools(old: Int, new: Int): Int {
        val use = new ushr 16
        return (old and use.inv()) or (new and use) or (old and (0xFFFF shl 16)) or (new and (0xFFFF shl 16))
    }

    /** A boolean property bit, from the shape or the document's defaults. */
    private fun flag(p: Props, pid: Int, bit: Int, default: Boolean): Boolean {
        for (v in listOf(p[pid], defaults[pid])) if (v != null && v and (bit shl 16) != 0) return v and bit != 0
        return default
    }

    private fun prop(p: Props, pid: Int) = p[pid] ?: defaults[pid]

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun color(v: Int, scheme: IntArray, fallback: Int): Int {
        val f = v ushr 24
        return when {
            f and 0x08 != 0 -> scheme.getOrElse(v and 0xFF) { fallback }
            f and 0x10 != 0 -> fallback
            else -> rgb(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF)
        }
    }

    private fun withAlpha(c: Int, a: Float) = if (a >= 1f) c else (c and 0xFFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    private fun fillOf(p: Props, scheme: IntArray): Fill? {
        if (!flag(p, 0x1BF, 0x10, true)) return null
        val a = (prop(p, 0x182) ?: 65536) / 65536f
        val c = withAlpha(color(prop(p, 0x181) ?: 0xFFFFFF, scheme, scheme[4]), a)
        val back = withAlpha(color(prop(p, 0x183) ?: 0xFFFFFF, scheme, scheme[0]), (prop(p, 0x184) ?: 65536) / 65536f)
        return when (p[0x180] ?: 0) {
            2, 3 -> (p[0x186] ?: 0).takeIf { it > 0 }?.let { ImageFill("pib:$it", null, a) } ?: SolidFill(c)
            4, 5, 6, 7, 8 -> {
                val focus = p[0x18C] ?: 0
                val angle = 90f - (p[0x18B] ?: 0) / 65536f
                // The focus says where along the way the second colour sits.
                val radial = (p[0x180] ?: 0) in 5..6
                when {
                    focus == 50 || focus == -50 -> GradFill(intArrayOf(c, back, c), floatArrayOf(0f, 0.5f, 1f), angle, false)
                    focus >= 100 -> GradFill(intArrayOf(c, back), floatArrayOf(0f, 1f), angle, radial)
                    else -> GradFill(intArrayOf(back, c), floatArrayOf(0f, 1f), angle, radial)
                }
            }
            9 -> null
            else -> SolidFill(c)
        }
    }

    private fun lineOf(p: Props, scheme: IntArray, defaultOn: Boolean): LineSpec? {
        if (!flag(p, 0x1FF, 0x8, defaultOn)) return null
        val c = withAlpha(color(prop(p, 0x1C0) ?: 0, scheme, scheme[1]), (prop(p, 0x1C1) ?: 65536) / 65536f)
        val w = (p[0x1CB] ?: 9525) / EMU
        val dash = when (p[0x1CE] ?: 0) { 0 -> null; 1, 6 -> "dash"; 2, 5 -> "sysDot"; 3, 4, 8 -> "dashDot"; 7, 9, 10 -> "lgDash"; else -> "dash" }
        fun head(v: Int?) = when (v) { 1 -> "triangle"; 2 -> "stealth"; 3 -> "diamond"; 4 -> "oval"; 5 -> "arrow"; else -> null }
        return LineSpec(c, w, dash, head(p[0x1D0]), head(p[0x1D1]), null, null)
    }

    // ================================================================ text styles

    private class PF {
        var bullet: Boolean? = null; var bulletChar: Int? = null; var bulletFont: Int? = null; var bulletSize: Int? = null
        var bulletColor: Int? = null; var align: Int? = null; var lineSpacing: Int? = null; var before: Int? = null
        var after: Int? = null; var margin: Int? = null; var indent: Int? = null

        fun over(o: PF?): PF {
            o ?: return this
            val r = PF()
            r.bullet = o.bullet ?: bullet; r.bulletChar = o.bulletChar ?: bulletChar; r.bulletFont = o.bulletFont ?: bulletFont
            r.bulletSize = o.bulletSize ?: bulletSize; r.bulletColor = o.bulletColor ?: bulletColor; r.align = o.align ?: align
            r.lineSpacing = o.lineSpacing ?: lineSpacing; r.before = o.before ?: before; r.after = o.after ?: after
            r.margin = o.margin ?: margin; r.indent = o.indent ?: indent
            return r
        }
    }

    private class CF {
        var bold: Boolean? = null; var italic: Boolean? = null; var underline: Boolean? = null; var font: Int? = null
        var size: Int? = null; var color: Int? = null; var position: Int? = null

        fun over(o: CF?): CF {
            o ?: return this
            val r = CF()
            r.bold = o.bold ?: bold; r.italic = o.italic ?: italic; r.underline = o.underline ?: underline
            r.font = o.font ?: font; r.size = o.size ?: size; r.color = o.color ?: color; r.position = o.position ?: position
            return r
        }
    }

    private fun pfException(start: Int): Pair<PF, Int> {
        var p = start
        val mask = i32(p); p += 4
        val f = PF()
        if (mask and 0xF != 0) {
            val bits = u16(p); p += 2
            if (mask and 0x1 != 0) f.bullet = bits and 0x1 != 0
        }
        if (mask and 0x80 != 0) { f.bulletChar = u16(p); p += 2 }
        if (mask and 0x10 != 0) { f.bulletFont = u16(p); p += 2 }
        if (mask and 0x40 != 0) { f.bulletSize = i16(p); p += 2 }
        if (mask and 0x20 != 0) { f.bulletColor = i32(p); p += 4 }
        if (mask and 0x800 != 0) { f.align = u16(p); p += 2 }
        if (mask and 0x1000 != 0) { f.lineSpacing = i16(p); p += 2 }
        if (mask and 0x2000 != 0) { f.before = i16(p); p += 2 }
        if (mask and 0x4000 != 0) { f.after = i16(p); p += 2 }
        if (mask and 0x100 != 0) { f.margin = i16(p); p += 2 }
        if (mask and 0x400 != 0) { f.indent = i16(p); p += 2 }
        if (mask and 0x8000 != 0) p += 2
        if (mask and 0x100000 != 0) { val n = u16(p); p += 2 + n * 4 }
        if (mask and 0x10000 != 0) p += 2
        if (mask and 0xE0000 != 0) p += 2
        if (mask and 0x200000 != 0) p += 2
        return f to p
    }

    private fun cfException(start: Int): Pair<CF, Int> {
        var p = start
        val mask = i32(p); p += 4
        val f = CF()
        if (mask and 0xFFFF != 0) {
            val s = u16(p); p += 2
            if (mask and 1 != 0) f.bold = s and 1 != 0
            if (mask and 2 != 0) f.italic = s and 2 != 0
            if (mask and 4 != 0) f.underline = s and 4 != 0
        }
        if (mask and 0x10000 != 0) { f.font = u16(p); p += 2 }
        if (mask and 0x200000 != 0) p += 2
        if (mask and 0x400000 != 0) p += 2
        if (mask and 0x800000 != 0) p += 2
        if (mask and 0x20000 != 0) { f.size = u16(p); p += 2 }
        if (mask and 0x40000 != 0) { f.color = i32(p); p += 4 }
        if (mask and 0x80000 != 0) { f.position = i16(p); p += 2 }
        return f to p
    }

    private fun masterStyle(r: Rec): Array<Pair<PF, CF>> {
        val n = u16(r.body).coerceIn(0, 5)
        var p = r.body + 2
        return Array(n) {
            if (r.inst >= 5) p += 2
            val (pf, a) = pfException(p)
            val (cf, b) = cfException(a)
            p = b
            pf to cf
        }
    }

    // ================================================================ text

    private class Run(val text: String, val cf: CF)
    private class Para(val level: Int, val pf: PF, val runs: List<Run>, val endCf: CF)

    /** The text records of a shape: in its own text box, or in the slide's outline. */
    private fun textRecords(sp: Rec, ctx: Ctx): List<Rec>? {
        val tb = child(sp, 0xF00D) ?: return null
        val recs = children(tb)
        child(tb, 0x0F9E)?.let { ref -> return ctx.texts.getOrNull(i32(ref.body)) }
        return recs
    }

    private fun text(sp: Rec, p: Props, area: RectF, m: Matrix, ctx: Ctx): TextItem? {
        val recs = textRecords(sp, ctx) ?: return null
        val type = recs.firstOrNull { it.type == 0x0F9F }?.let { i32(it.body) } ?: 4
        var raw = recs.firstNotNullOfOrNull { r ->
            when (r.type) {
                0x0FA0 -> String(CharArray(r.len / 2) { u16(r.body + it * 2).toChar() })
                0x0FA8 -> String(CharArray(r.len) { CP1252[u8(r.body + it)] })
                else -> null
            }
        } ?: return null
        recs.firstOrNull { it.type == 0x0FD8 }?.let { mc ->
            val at = i32(mc.body)
            if (at in raw.indices && raw[at] == '*') raw = raw.substring(0, at) + ctx.number + raw.substring(at + 1)
        }
        if (raw.isBlank()) return null

        // Paragraph and character runs.
        val paraRuns = ArrayList<Triple<Int, Int, PF>>()
        val charRuns = ArrayList<Pair<Int, CF>>()
        recs.firstOrNull { it.type == 0x0FA1 }?.let { st ->
            var q = st.body
            var covered = 0
            while (covered < raw.length + 1 && q + 6 <= st.end) {
                val n = i32(q); val lvl = u16(q + 4)
                val (pf, next) = pfException(q + 6)
                paraRuns += Triple(n, lvl, pf); covered += n; q = next
                if (n <= 0) break
            }
            covered = 0
            while (covered < raw.length + 1 && q + 4 <= st.end) {
                val n = i32(q)
                val (cf, next) = cfException(q + 4)
                charRuns += n to cf; covered += n; q = next
                if (n <= 0) break
            }
        }
        val ruler = recs.firstOrNull { it.type == 0x0FA6 }?.let { ruler(it) }

        val base = when (type) { 5, 7, 8 -> 1; 6 -> 0; else -> type }
        val lvls = ctx.styles[base] ?: envStyles[base] ?: ctx.styles[4] ?: envStyles[4]
        val own = if (type != base) ctx.styles[type] else null
        fun style(level: Int): Pair<PF, CF> {
            var pf = basePf; var cf = baseCf
            // Each level only stores what differs from the level above it.
            for (a in listOfNotNull(lvls, own)) for (k in 0..minOf(level, a.size - 1)) { pf = pf.over(a[k].first); cf = cf.over(a[k].second) }
            ruler?.let { r -> r.getOrNull(level)?.let { (mg, ind) -> if (mg != null) pf = pf.over(PF().also { it.margin = mg }); if (ind != null) pf = pf.over(PF().also { it.indent = ind }) } }
            return pf to cf
        }

        val paras = ArrayList<Para>()
        var pos = 0
        var pr = 0; var prLeft = paraRuns.firstOrNull()?.first ?: Int.MAX_VALUE
        var cr = 0; var crLeft = charRuns.firstOrNull()?.first ?: Int.MAX_VALUE
        for (chunk in raw.split('\r')) {
            val lvl = paraRuns.getOrNull(pr)?.second ?: 0
            val (spf, scf) = style(lvl)
            val pf = spf.over(paraRuns.getOrNull(pr)?.third)
            val runs = ArrayList<Run>()
            var i = 0
            while (i < chunk.length) {
                val take = minOf(chunk.length - i, crLeft)
                runs += Run(chunk.substring(i, i + take).replace('\u000B', '\n'), scf.over(charRuns.getOrNull(cr)?.second))
                i += take; crLeft -= take
                if (crLeft <= 0) { cr++; crLeft = charRuns.getOrNull(cr)?.first ?: Int.MAX_VALUE }
            }
            val endCf = scf.over(charRuns.getOrNull(cr)?.second)
            // The paragraph mark.
            crLeft -= 1
            if (crLeft <= 0) { cr++; crLeft = charRuns.getOrNull(cr)?.first ?: Int.MAX_VALUE }
            paras += Para(lvl, pf, runs, endCf)
            pos += chunk.length + 1
            prLeft -= chunk.length + 1
            while (prLeft <= 0 && pr < paraRuns.size) { pr++; prLeft += paraRuns.getOrNull(pr)?.first ?: Int.MAX_VALUE }
        }

        val l = (prop(p, 0x81) ?: 91440) / EMU
        val t = (prop(p, 0x82) ?: 45720) / EMU
        val r = (prop(p, 0x83) ?: 91440) / EMU
        val b = (prop(p, 0x84) ?: 45720) / EMU
        val box = RectF(area.left + l, area.top + t, area.right - r, area.bottom - b)
        val title = type == 0 || type == 6
        return layout(paras, box, prop(p, 0x87) ?: 0, (prop(p, 0x85) ?: 0) != 2, m, ctx.scheme, if (title) ctx.scheme[3] else ctx.scheme[1])
    }

    private fun ruler(r: Rec): Array<Pair<Int?, Int?>> {
        val mask = i32(r.body)
        var p = r.body + 4
        if (mask and 0x2 != 0) p += 2
        if (mask and 0x1 != 0) p += 2
        if (mask and 0x4 != 0) { val n = u16(p); p += 2 + n * 4 }
        return Array(5) { k ->
            var mg: Int? = null; var ind: Int? = null
            if (mask and (0x8 shl k) != 0) { mg = i16(p); p += 2 }
            if (mask and (0x100 shl k) != 0) { ind = i16(p); p += 2 }
            mg to ind
        }
    }

    private fun textColor(v: Int?, scheme: IntArray, fallback: Int): Int {
        v ?: return fallback
        val idx = v ushr 24
        return when {
            idx == 0xFE -> rgb(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF)
            idx < 8 -> scheme[idx]
            else -> fallback
        }
    }

    private fun layout(paras: List<Para>, box: RectF, anchor: Int, wrap: Boolean, m: Matrix, scheme: IntArray, defColor: Int): TextItem {
        val lines = ArrayList<Triple<StaticLayout, Float, Float>>()
        var y = 0f
        val widthPx = max(1f, box.width())
        for ((k, para) in paras.withIndex()) {
            val pf = para.pf
            val endSize = (para.endCf.size ?: 18) * PT
            val sb = SpannableStringBuilder()
            for (run in para.runs) {
                if (run.text.isEmpty()) continue
                val cf = run.cf
                val s = sb.length
                sb.append(run.text)
                val e = sb.length
                val pos = cf.position ?: 0
                val size = (cf.size ?: 18) * PT * (if (pos != 0) 0.67f else 1f)
                val name = fonts.getOrNull(cf.font ?: 0)
                sb.setSpan(RunSpan(size, face(name, cf.bold == true, cf.italic == true), FontNames.widthFactor(name.orEmpty()), pos / 100f, 0f), s, e, X)
                sb.setSpan(ForegroundColorSpan(textColor(cf.color, scheme, defColor)), s, e, X)
                if (cf.underline == true) sb.setSpan(UnderlineSpan(), s, e, X)
            }
            val firstSize = para.runs.firstOrNull { it.text.isNotEmpty() }?.cf?.size?.let { it * PT } ?: endSize
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                textSize = firstSize
                color = defColor
                typeface = face(fonts.getOrNull(para.endCf.font ?: 0), false, false)
                textScaleX = FontNames.widthFactor(fonts.getOrNull(para.endCf.font ?: 0).orEmpty())
            }
            val margin = (pf.margin ?: 0).toFloat()
            val indent = (pf.indent ?: 0).toFloat()
            if (pf.bullet == true && sb.isNotEmpty()) {
                val bfont = fonts.getOrNull(pf.bulletFont ?: -1)
                val label = ListLabels.bullet(pf.bulletChar?.let { it.toChar().toString() } ?: "•", bfont)
                val bp = TextPaint(paint).apply {
                    val firstCf = para.runs.firstOrNull()?.cf ?: para.endCf
                    textSize = firstSize * ((pf.bulletSize ?: 100).takeIf { it > 0 } ?: 100) / 100f
                    color = textColor(pf.bulletColor, scheme, textColor(firstCf.color, scheme, defColor))
                    typeface = if (bfont != null && !bfont.contains("Symbol", true) && !bfont.contains("Wingdings", true)) face(bfont, false, false) else Typeface.DEFAULT
                }
                val first = max(margin, indent + bp.measureText(label) + firstSize * 0.25f)
                sb.setSpan(BulletSpan(label, indent, bp, first.toInt(), margin.toInt()), 0, sb.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            } else if (margin != 0f || indent != 0f) {
                sb.setSpan(BulletSpan(null, 0f, null, indent.toInt(), margin.toInt()), 0, sb.length, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            }
            val lineSize = max(firstSize, endSize)
            val ls = pf.lineSpacing ?: 100
            val mult = if (ls >= 0) (ls / 100f).coerceIn(0.5f, 4f) else (-ls / (lineSize * 1.2f)).coerceIn(0.5f, 4f)
            val w = if (wrap) widthPx else max(widthPx, Layout.getDesiredWidth(sb, paint) + margin + 1f)
            val builder = StaticLayout.Builder.obtain(sb, 0, sb.length, paint, w.toInt().coerceAtLeast(1))
                .setAlignment(when (pf.align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL })
                .setIncludePad(false)
                .setLineSpacing(0f, mult)
            if (pf.align == 3 && Build.VERSION.SDK_INT >= 26) builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
            val layout = builder.build()
            fun spacing(v: Int?) = when {
                v == null -> 0f
                v >= 0 -> v / 100f * lineSize * 1.2f
                else -> -v.toFloat()
            }
            if (k > 0) y += spacing(pf.before)
            val x = if (!wrap && w > widthPx) box.left - when (pf.align) { 1 -> (w - widthPx) / 2; 2 -> w - widthPx; else -> 0f } else box.left
            lines += Triple(layout, x, y)
            y += layout.height + spacing(pf.after)
        }
        val off = when (anchor) {
            1, 4, 7 -> (box.height() - y) / 2
            2, 5, 8 -> box.height() - y
            else -> 0f
        }
        return TextItem(m, lines.map { Triple(it.first, it.second, box.top + off + it.third) })
    }

    private val faces = HashMap<String, Typeface>()

    private fun face(name: String?, bold: Boolean, italic: Boolean): Typeface {
        val n = name?.lowercase().orEmpty()
        val family = when {
            FontNames.MONO.any { n.contains(it) } -> "monospace"
            FontNames.SERIF.any { n.contains(it) } -> "serif"
            n.contains("narrow") || n.contains("condensed") -> "sans-serif-condensed"
            n.contains("light") -> "sans-serif-light"
            else -> "sans-serif"
        }
        val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
        return faces.getOrPut("$family/$style") { Typeface.create(family, style) }
    }

    // ================================================================ pictures

    private inner class Res : SlideRes {
        override var scale = 1f
        private val cache = object : LruCache<String, Bitmap>(max(16 shl 20, (Runtime.getRuntime().maxMemory() / 8).toInt())) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
        private val bad = HashSet<String>()

        override fun image(part: String, px: Int): Bitmap? {
            if (part in bad) return null
            cache.get(part)?.let { if (it.width >= px / 2) return it }
            val n = part.removePrefix("pib:").toIntOrNull() ?: return null
            val off = blips.getOrNull(n - 1) ?: return null
            val pic = pictures
            val found = if (pic != null && off in 0 until pic.size - 8) {
                val len = (pic[off + 4].toInt() and 0xFF) or ((pic[off + 5].toInt() and 0xFF) shl 8) or
                    ((pic[off + 6].toInt() and 0xFF) shl 16) or ((pic[off + 7].toInt() and 0xFF) shl 24)
                OfficeArt.findBitmap(pic, off, minOf(pic.size, off + 8 + max(0, len)))
            } else null
            val bmp = try {
                found?.let { OfficeArt.decode(it.first, it.second, px) }
            } catch (e: OutOfMemoryError) {
                cache.evictAll()
                null
            }
            if (bmp == null) { bad += part; return null }
            cache.put(part, bmp)
            return bmp
        }
    }

    private companion object {
        const val TAG = "Spry"
        const val X = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        /** EMUs in a master unit. */
        const val EMU = 914400f / 576f
        /** Master units in a point. */
        const val PT = 8f
        val DEFAULT_SCHEME = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF808080.toInt(), 0xFF000000.toInt(),
            0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFF0563C1.toInt(), 0xFF954F72.toInt(),
        )
        /** OfficeArt shape types and the preset outlines drawn for them. */
        val PRESETS = mapOf(
            1 to "rect", 2 to "roundRect", 3 to "ellipse", 4 to "diamond", 5 to "triangle", 6 to "rtTriangle",
            7 to "parallelogram", 8 to "trapezoid", 9 to "hexagon", 10 to "octagon", 11 to "plus", 12 to "star5",
            13 to "rightArrow", 15 to "homePlate", 16 to "cube", 21 to "plaque", 22 to "can", 23 to "donut",
            55 to "chevron", 56 to "pentagon", 61 to "wedgeRectCallout", 62 to "wedgeRoundRectCallout",
            63 to "wedgeEllipseCallout", 66 to "leftArrow", 67 to "downArrow", 68 to "upArrow", 69 to "leftRightArrow",
            70 to "upDownArrow", 73 to "lightningBolt", 74 to "heart", 84 to "bevel", 109 to "flowChartProcess",
            110 to "flowChartDecision", 111 to "flowChartInputOutput", 112 to "flowChartPredefinedProcess",
            113 to "flowChartInternalStorage", 114 to "flowChartDocument", 116 to "flowChartTerminator",
            117 to "flowChartPreparation", 118 to "flowChartManualInput", 119 to "flowChartManualOperation",
            120 to "flowChartConnector", 121 to "flowChartPunchedCard", 176 to "flowChartAlternateProcess",
            183 to "sun", 184 to "moon", 187 to "star4", 202 to "rect",
        )
        val CP1252 = CharArray(256) { i ->
            if (i in 0x80..0x9F) String(byteArrayOf(i.toByte()), charset("windows-1252")).firstOrNull() ?: Char(i)
            else Char(i)
        }
    }
}
