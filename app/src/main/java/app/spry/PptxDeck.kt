package app.spry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.util.LruCache
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Reads a PowerPoint deck and draws its slides with Android's Canvas. Each slide is prepared once
 * (shapes resolved through layout, master and theme; text laid out) into a list of [Item]s in
 * slide units of 1/4 point, then drawn at any scale. All calls must come from one thread.
 */
class PptxDeck(private val zip: ZipReader) : PagedDoc {

    val slideParts: List<String>
    /** Slide size in units (4 per point). */
    val width: Float
    val height: Float
    override val count get() = slideParts.size
    override val pointsPerUnit = 1f / 4f
    override fun pageWidth(index: Int) = width
    override fun pageHeight(index: Int) = height

    private val presentationPart: String
    private val defaultTextStyle: XNode?
    private val partCache = HashMap<String, XNode?>()
    private val relsCache = HashMap<String, Map<String, Rel>>()
    private val themes = HashMap<String, Theme>()
    private val phCache = HashMap<String, List<PhInfo>>()
    private var tableStyles: XNode? = null
    private var tableStylesRead = false
    private val prepared = LruCache<Int, List<Item>>(12)
    private val res = Res()

    init {
        presentationPart = rels("").values.firstOrNull { it.type == "officeDocument" }?.target ?: "ppt/presentation.xml"
        val pres = read(presentationPart, cache = false) ?: throw IllegalStateException("no presentation")
        val size = pres.child("sldSz")
        width = (size?.float("cx") ?: 9144000f) / EMU
        height = (size?.float("cy") ?: 6858000f) / EMU
        defaultTextStyle = pres.child("defaultTextStyle")
        val pr = rels(presentationPart)
        val list = ArrayList<String>()
        for (id in pres.child("sldIdLst")?.all("sldId").orEmpty()) {
            val target = pr[id.prefixed("id")]?.target ?: continue
            if (!zip.has(target) || isHidden(target)) continue
            list += target
        }
        slideParts = list
    }

    /** The slide's text boxes in reading order, with their boxes in slide units. */
    override fun text(index: Int): List<Pair<RectF, String>> =
        prepare(index).mapNotNull { (it as? TextItem)?.spoken() }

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

    // ================================================================ parts

    class Rel(val type: String, val target: String)

    private fun read(part: String, cache: Boolean = true): XNode? {
        if (cache) partCache[part]?.let { return it }
        val node = try {
            zip.open(part)?.use { XNode.parse(it) }
        } catch (e: Exception) {
            Log.w(TAG, "bad part $part", e)
            null
        }
        if (cache) partCache[part] = node
        return node
    }

    private fun rels(part: String): Map<String, Rel> = relsCache.getOrPut(part) {
        val dir = part.substringBeforeLast('/', "")
        val name = part.substringAfterLast('/')
        val relPart = if (dir.isEmpty()) "_rels/$name.rels" else "$dir/_rels/$name.rels"
        val root = read(relPart, cache = false) ?: return@getOrPut emptyMap()
        val map = HashMap<String, Rel>()
        for (r in root.all("Relationship")) {
            if (r.attr("TargetMode") == "External") continue
            val id = r.attr("Id") ?: continue
            val target = r.attr("Target") ?: continue
            map[id] = Rel(r.attr("Type")?.substringAfterLast('/') ?: "", resolve(dir, target))
        }
        map
    }

    private fun resolve(dir: String, target: String): String {
        if (target.startsWith("/")) return target.substring(1)
        val parts = ArrayList(if (dir.isEmpty()) emptyList() else dir.split('/'))
        for (seg in target.split('/')) when (seg) {
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            ".", "" -> {}
            else -> parts += seg
        }
        return parts.joinToString("/")
    }

    private fun isHidden(part: String): Boolean = try {
        zip.open(part)?.use { input ->
            val p = android.util.Xml.newPullParser()
            p.setInput(input, null)
            while (p.next() != org.xmlpull.v1.XmlPullParser.START_TAG) { /* to the root */ }
            p.attr("show") == "0"
        } ?: false
    } catch (e: Exception) {
        false
    }

    // ================================================================ theme

    class Theme(
        val part: String, val colors: Map<String, Int>, val major: String?, val minor: String?,
        val fills: List<XNode>, val lines: List<XNode>, val bgFills: List<XNode>,
    )

    private fun theme(part: String?): Theme = themes.getOrPut(part ?: "") {
        val te = part?.let { read(it) }?.child("themeElements")
        val colors = HashMap<String, Int>()
        te?.child("clrScheme")?.children?.forEach { c ->
            val el = c.children.firstOrNull() ?: return@forEach
            val v = when (el.name) {
                "srgbClr" -> hex(el.attr("val"))
                "sysClr" -> hex(el.attr("lastClr")) ?: if (el.attr("val") == "window") Color.WHITE else Color.BLACK
                else -> null
            }
            if (v != null) colors[c.name] = v
        }
        val fmt = te?.child("fmtScheme")
        Theme(
            part ?: "", colors,
            te?.path("fontScheme", "majorFont", "latin")?.attr("typeface"),
            te?.path("fontScheme", "minorFont", "latin")?.attr("typeface"),
            fmt?.child("fillStyleLst")?.children.orEmpty(),
            fmt?.child("lnStyleLst")?.children.orEmpty(),
            fmt?.child("bgFillStyleLst")?.children.orEmpty(),
        )
    }

    // ================================================================ placeholders

    class PhInfo(val node: XNode, val type: String, val idx: String?)

    private fun placeholders(part: String?, root: XNode?): List<PhInfo> {
        if (part == null || root == null) return emptyList()
        return phCache.getOrPut(part) {
            val out = ArrayList<PhInfo>()
            fun walk(tree: XNode) {
                for (e in tree.children) {
                    if (e.name == "grpSp") { walk(e); continue }
                    val ph = e.children.firstOrNull { it.name.startsWith("nv") }?.path("nvPr", "ph") ?: continue
                    out += PhInfo(e, ph.attr("type") ?: "obj", ph.attr("idx"))
                }
            }
            root.path("cSld", "spTree")?.let { walk(it) }
            out
        }
    }

    private fun normType(t: String) = when (t) {
        "title", "ctrTitle" -> "title"
        "dt", "ftr", "sldNum", "hdr" -> t
        else -> "body"
    }

    // ================================================================ building a slide

    private enum class Kind { SLIDE, LAYOUT, MASTER, DRAWING }

    private class Src(val kind: Kind, val part: String, val rels: Map<String, Rel>)

    private class Xf(val x: Float, val y: Float, val w: Float, val h: Float, val rot: Float, val flipH: Boolean, val flipV: Boolean)

    private fun prepare(index: Int): List<Item> {
        val t = android.os.SystemClock.uptimeMillis()
        val ctx = Ctx(index)
        try {
            ctx.build()
        } catch (e: Exception) {
            Log.w(TAG, "slide $index failed", e)
        }
        Log.i(TAG, "slide ${index + 1} prepared: ${ctx.items.size} items in ${android.os.SystemClock.uptimeMillis() - t} ms")
        return ctx.items
    }

    private inner class Ctx(val index: Int) {
        val items = ArrayList<Item>()
        val slidePart = slideParts[index]
        val slide = read(slidePart, cache = false) ?: throw IllegalStateException("missing $slidePart")
        val slideSrc = Src(Kind.SLIDE, slidePart, rels(slidePart))
        val layoutPart = slideSrc.rels.values.firstOrNull { it.type == "slideLayout" }?.target
        val layout = layoutPart?.let { read(it) }
        val layoutSrc = layoutPart?.let { Src(Kind.LAYOUT, it, rels(it)) }
        val masterPart = layoutSrc?.rels?.values?.firstOrNull { it.type == "slideMaster" }?.target
        val master = masterPart?.let { read(it) }
        val masterSrc = masterPart?.let { Src(Kind.MASTER, it, rels(it)) }
        val theme = theme(masterSrc?.rels?.values?.firstOrNull { it.type == "theme" }?.target)
        val themeRels = rels(theme.part)
        val clrMap = HashMap<String, String>()
        val layoutPhs = placeholders(layoutPart, layout)
        val masterPhs = placeholders(masterPart, master)
        val black get() = scheme("tx1") ?: Color.BLACK

        init {
            for (k in CLR_MAP_KEYS) master?.child("clrMap")?.attr(k)?.let { clrMap[k] = it }
            for (node in listOf(layout, slide)) {
                val o = node?.path("clrMapOvr", "overrideClrMapping") ?: continue
                for (k in CLR_MAP_KEYS) o.attr(k)?.let { clrMap[k] = it }
            }
        }

        fun build() {
            background()
            if (slide.attr("showMasterSp") != "0") {
                if (layout?.attr("showMasterSp") != "0" && masterSrc != null) tree(master?.path("cSld", "spTree"), masterSrc, Matrix(), null)
                if (layoutSrc != null) tree(layout?.path("cSld", "spTree"), layoutSrc, Matrix(), null)
            }
            tree(slide.path("cSld", "spTree"), slideSrc, Matrix(), null)
        }

        // ---------------- colours ----------------

        fun scheme(name: String?): Int? {
            name ?: return null
            val mapped = clrMap[name] ?: name
            return theme.colors[mapped] ?: when (mapped) {
                "dk1", "tx1" -> Color.BLACK
                "lt1", "bg1" -> Color.WHITE
                else -> null
            }
        }

        fun colorIn(n: XNode?, ph: Int? = null): Int? {
            n ?: return null
            for (c in n.children) colorEl(c, ph)?.let { return it }
            return null
        }

        fun colorEl(e: XNode, ph: Int?): Int? {
            val base = when (e.name) {
                "srgbClr" -> hex(e.attr("val"))
                "schemeClr" -> if (e.attr("val") == "phClr") ph else scheme(e.attr("val"))
                "sysClr" -> hex(e.attr("lastClr")) ?: if (e.attr("val") == "window") Color.WHITE else Color.BLACK
                "prstClr" -> PRESET_COLORS[e.attr("val")] ?: Color.BLACK
                "scrgbClr" -> Color.rgb(
                    fromLinear((e.float("r") ?: 0f) / 100000f), fromLinear((e.float("g") ?: 0f) / 100000f), fromLinear((e.float("b") ?: 0f) / 100000f))
                "hslClr" -> hslToRgb((e.float("hue") ?: 0f) / 60000f, (e.float("sat") ?: 0f) / 100000f, (e.float("lum") ?: 0f) / 100000f)
                else -> null
            } ?: return null
            return applyMods(base, e)
        }

        // ---------------- fills and lines ----------------

        fun fillOf(e: XNode, rels: Map<String, Rel>, ph: Int?): Fill? = when (e.name) {
            "noFill" -> NoFill
            "solidFill" -> colorIn(e, ph)?.let { SolidFill(it) }
            "gradFill" -> {
                val stops = e.child("gsLst")?.all("gs").orEmpty()
                    .mapNotNull { gs -> colorIn(gs, ph)?.let { ((gs.float("pos") ?: 0f) / 100000f).coerceIn(0f, 1f) to it } }
                    .sortedBy { it.first }
                when {
                    stops.isEmpty() -> null
                    stops.size == 1 -> SolidFill(stops[0].second)
                    else -> GradFill(
                        IntArray(stops.size) { stops[it].second }, FloatArray(stops.size) { stops[it].first },
                        (e.child("lin")?.float("ang") ?: 5400000f) / 60000f,
                        e.child("path") != null,
                    )
                }
            }
            "blipFill" -> {
                val blip = e.child("blip")
                val part = blip?.prefixed("embed")?.let { rels[it]?.target }
                if (part == null) null else ImageFill(part, crop(e.child("srcRect")), alphaOf(blip))
            }
            "pattFill" -> {
                val fg = colorIn(e.child("fgClr"), ph) ?: Color.BLACK
                val bg = colorIn(e.child("bgClr"), ph) ?: Color.WHITE
                SolidFill(mix(fg, bg, 0.35f))
            }
            "grpFill" -> GroupFill
            else -> null
        }

        fun fillEl(spPr: XNode?): XNode? = spPr?.children?.firstOrNull { it.name in FILL_NAMES }

        fun styleFill(ref: XNode?): Fill? {
            ref ?: return null
            val idx = ref.int("idx") ?: return null
            if (idx == 0) return NoFill
            val el = if (idx >= 1001) theme.bgFills.getOrNull(idx - 1001) else theme.fills.getOrNull(idx - 1)
            return el?.let { fillOf(it, themeRels, colorIn(ref)) }
        }

        fun lineOf(lns: List<XNode>, ref: XNode?): LineSpec? {
            val refLn = ref?.int("idx")?.takeIf { it > 0 }?.let { theme.lines.getOrNull(it - 1) }
            val refColor = colorIn(ref)
            var color: Int? = null
            var decided = false
            for (ln in lns) {
                val f = fillEl(ln) ?: continue
                color = lineColor(f, null)
                decided = true
                break
            }
            if (!decided) color = refLn?.let { fillEl(it) }?.let { lineColor(it, refColor) }
            color ?: return null
            val w = lns.firstNotNullOfOrNull { it.float("w") } ?: refLn?.float("w") ?: 9525f
            fun endOf(name: String, attr: String) = lns.firstNotNullOfOrNull { it.child(name)?.attr(attr) }
            return LineSpec(
                color, w / EMU,
                lns.firstNotNullOfOrNull { it.child("prstDash")?.attr("val") } ?: refLn?.child("prstDash")?.attr("val"),
                endOf("headEnd", "type"), endOf("tailEnd", "type"), endOf("headEnd", "w"), endOf("tailEnd", "w"),
            )
        }

        private fun lineColor(f: XNode, ph: Int?): Int? = when (f.name) {
            "noFill" -> null
            "solidFill" -> colorIn(f, ph)
            "gradFill" -> f.child("gsLst")?.children?.firstOrNull()?.let { colorIn(it, ph) }
            else -> null
        }

        // ---------------- background ----------------

        fun background() {
            val full = Path().apply { addRect(0f, 0f, width, height, Path.Direction.CW) }
            items += ShapeItem(Matrix(), width, height, full, SolidFill(Color.WHITE), null, false, null)
            val sources = listOf(slide to slideSrc, layout to layoutSrc, master to masterSrc)
            for ((node, src) in sources) {
                val bg = node?.path("cSld", "bg") ?: continue
                val fill = bg.child("bgPr")?.let { pr -> fillEl(pr)?.let { fillOf(it, src?.rels ?: emptyMap(), null) } }
                    ?: styleFill(bg.child("bgRef"))
                if (fill != null && fill !is NoFill) items += ShapeItem(Matrix(), width, height, full, fill, null, false, null)
                return
            }
        }

        // ---------------- shape tree ----------------

        fun tree(node: XNode?, src: Src, gm: Matrix, grpFill: Fill?) {
            node ?: return
            for (e in node.children) {
                try {
                    element(e, src, gm, grpFill)
                } catch (ex: Exception) {
                    Log.w(TAG, "skipped ${e.name} on slide ${index + 1}", ex)
                }
            }
        }

        fun element(e: XNode, src: Src, gm: Matrix, grpFill: Fill?) {
            when (e.name) {
                "sp", "cxnSp" -> shape(e, src, gm, grpFill)
                "pic" -> picture(e, src, gm, null)
                "grpSp" -> group(e, src, gm, grpFill)
                "graphicFrame" -> frame(e, src, gm)
                "AlternateContent" -> (e.child("Fallback") ?: e.child("Choice"))?.let { tree(it, src, gm, grpFill) }
            }
        }

        fun hidden(e: XNode) = e.children.firstOrNull { it.name.startsWith("nv") }?.child("cNvPr")?.bool("hidden") == true

        fun inherited(ph: XNode): List<Pair<XNode, Src>> {
            val type = ph.attr("type") ?: "obj"
            val idx = ph.attr("idx")
            val lp = if (normType(type) == "title") layoutPhs.firstOrNull { normType(it.type) == "title" }
            else idx?.let { i -> layoutPhs.firstOrNull { it.idx == i } } ?: layoutPhs.firstOrNull { it.type == type }
            val mType = normType(lp?.type ?: type)
            val mp = masterPhs.firstOrNull { normType(it.type) == mType }
            val out = ArrayList<Pair<XNode, Src>>(2)
            if (lp != null && layoutSrc != null) out += lp.node to layoutSrc
            if (mp != null && masterSrc != null) out += mp.node to masterSrc
            return out
        }

        fun xfrm(e: XNode?): Xf? {
            e ?: return null
            val off = e.child("off")
            val ext = e.child("ext") ?: return null
            return Xf(
                (off?.float("x") ?: 0f) / EMU, (off?.float("y") ?: 0f) / EMU,
                (ext.float("cx") ?: 0f) / EMU, (ext.float("cy") ?: 0f) / EMU,
                (e.float("rot") ?: 0f) / 60000f, e.bool("flipH") == true, e.bool("flipV") == true,
            )
        }

        fun local(gm: Matrix, xf: Xf): Matrix = Matrix(gm).apply {
            preTranslate(xf.x, xf.y)
            if (xf.rot != 0f) preRotate(xf.rot, xf.w / 2, xf.h / 2)
            if (xf.flipH || xf.flipV) preScale(if (xf.flipH) -1f else 1f, if (xf.flipV) -1f else 1f, xf.w / 2, xf.h / 2)
        }

        /** Text keeps reading left to right in flipped shapes; a vertical flip turns it upside down. */
        fun textMatrix(gm: Matrix, xf: Xf): Matrix = Matrix(gm).apply {
            preTranslate(xf.x, xf.y)
            val rot = xf.rot + if (xf.flipV) 180f else 0f
            if (rot != 0f) preRotate(rot, xf.w / 2, xf.h / 2)
        }

        fun geometry(spPr: XNode?, w: Float, h: Float): Geo? {
            spPr ?: return null
            spPr.child("custGeom")?.let { return Geometry.custom(it, w, h) ?: Geometry.preset("rect", w, h, emptyMap()) }
            val prst = spPr.child("prstGeom") ?: return null
            val adj = HashMap<String, Float>()
            prst.child("avLst")?.all("gd")?.forEach { gd ->
                val f = gd.attr("fmla") ?: return@forEach
                if (f.startsWith("val ")) f.substring(4).trim().toFloatOrNull()?.let { adj[gd.attr("name") ?: "adj"] = it }
            }
            return Geometry.preset(prst.attr("prst"), w, h, adj)
        }

        fun shape(e: XNode, src: Src, gm: Matrix, grpFill: Fill?) {
            if (hidden(e)) return
            val ph = e.children.firstOrNull { it.name.startsWith("nv") }?.path("nvPr", "ph")
            if (ph != null && src.kind != Kind.SLIDE) return  // layout and master placeholders are only prompts
            val chain = if (ph != null) inherited(ph) else emptyList()
            val spPr = e.child("spPr")
            val xf = xfrm(spPr?.child("xfrm") ?: chain.firstNotNullOfOrNull { it.first.path("spPr", "xfrm") }) ?: return
            if (xf.w <= 0f && xf.h <= 0f) return
            val m = local(gm, xf)
            val geo = geometry(spPr, xf.w, xf.h)
                ?: chain.firstNotNullOfOrNull { geometry(it.first.child("spPr"), xf.w, xf.h) }
                ?: Geometry.preset("rect", xf.w, xf.h, emptyMap())
            val style = e.child("style")
            var fill = fillEl(spPr)?.let { fillOf(it, src.rels, null) }
                ?: chain.firstNotNullOfOrNull { (n, s) -> fillEl(n.child("spPr"))?.let { fillOf(it, s.rels, null) } }
                ?: styleFill(style?.child("fillRef"))
            if (fill === GroupFill) fill = grpFill
            val lns = listOfNotNull(spPr?.child("ln")) + chain.mapNotNull { it.first.path("spPr", "ln") }
            val line = lineOf(lns, style?.child("lnRef"))
            val visibleFill = fill != null && fill !is NoFill && fill !== GroupFill && !geo.open
            if (visibleFill || line != null) items += ShapeItem(m, xf.w, xf.h, geo.path, if (visibleFill) fill else null, line, geo.open, geo.ends)

            val tx = e.child("txBody") ?: return
            if (tx.all("p").none { p -> p.children.any { (it.name == "r" || it.name == "fld") && !it.child("t")?.text.isNullOrEmpty() } }) return
            // SmartArt drawings give the text its own box.
            val txXf = xfrm(e.child("txXfrm"))
            val tXf = txXf ?: xf
            val rect = if (txXf != null) RectF(0f, 0f, tXf.w, tXf.h) else geo.text
            val type = ph?.attr("type") ?: "obj"
            val base = when {
                ph == null -> defaultTextStyle ?: master?.path("txStyles", "otherStyle")
                normType(type) == "title" -> master?.path("txStyles", "titleStyle")
                normType(type) == "body" -> master?.path("txStyles", "bodyStyle")
                else -> master?.path("txStyles", "otherStyle")
            }
            val fontRef = style?.child("fontRef")?.let { ref ->
                RP().apply {
                    font = if (ref.attr("idx") == "major") "+mj-lt" else "+mn-lt"
                    color = colorIn(ref)
                }
            }
            text(tx, chain.map { it.first.child("txBody") }, base, fontRef, rect, tXf, gm)
        }

        fun picture(e: XNode, src: Src, gm: Matrix, frameXf: Xf?) {
            if (hidden(e)) return
            val ph = e.child("nvPicPr")?.path("nvPr", "ph")
            val chain = if (ph != null && src.kind == Kind.SLIDE) inherited(ph) else emptyList()
            val spPr = e.child("spPr")
            val xf = frameXf ?: xfrm(spPr?.child("xfrm") ?: chain.firstNotNullOfOrNull { it.first.path("spPr", "xfrm") }) ?: return
            val m = local(gm, xf)
            val bf = e.child("blipFill") ?: return
            val blip = bf.child("blip") ?: return
            val part = blip.prefixed("embed")?.let { src.rels[it]?.target } ?: return
            val geo = geometry(spPr, xf.w, xf.h)
            val clip = geo?.takeIf { spPr?.path("prstGeom")?.attr("prst") != "rect" }?.path
            items += PictureItem(m, xf.w, xf.h, part, crop(bf.child("srcRect")), alphaOf(blip), clip)
            lineOf(listOfNotNull(spPr?.child("ln")), e.child("style")?.child("lnRef"))?.let { line ->
                val path = geo?.path ?: Path().apply { addRect(0f, 0f, xf.w, xf.h, Path.Direction.CW) }
                items += ShapeItem(m, xf.w, xf.h, path, null, line, false, null)
            }
        }

        fun group(e: XNode, src: Src, gm: Matrix, grpFill: Fill?) {
            if (hidden(e)) return
            val gp = e.child("grpSpPr")
            val x = gp?.child("xfrm")
            val m = if (x == null) gm else {
                val xf = xfrm(x) ?: return
                local(gm, xf).apply {
                    val chOff = x.child("chOff")
                    val chExt = x.child("chExt")
                    val cw = (chExt?.float("cx") ?: 0f) / EMU
                    val ch = (chExt?.float("cy") ?: 0f) / EMU
                    if (cw > 0f && ch > 0f) preScale(xf.w / cw, xf.h / ch)
                    preTranslate(-(chOff?.float("x") ?: 0f) / EMU, -(chOff?.float("y") ?: 0f) / EMU)
                }
            }
            val fill = fillEl(gp)?.let { fillOf(it, src.rels, null) }?.takeIf { it !== GroupFill } ?: grpFill
            tree(e, src, m, fill)
        }

        fun frame(e: XNode, src: Src, gm: Matrix) {
            if (hidden(e)) return
            val xf = xfrm(e.child("xfrm")) ?: return
            val gd = e.path("graphic", "graphicData") ?: return
            val uri = gd.attr("uri") ?: ""
            val tbl = gd.child("tbl")
            when {
                tbl != null -> table(tbl, xf, gm)
                uri.endsWith("/diagram") -> if (!smartArt(gd, xf, gm, src)) items += PlaceholderItem(local(gm, xf), xf.w, xf.h)
                uri.contains("chart") -> items += PlaceholderItem(local(gm, xf), xf.w, xf.h)
                else -> {
                    val pic = gd.find("pic")
                    if (pic != null) picture(pic, src, gm, xf) else items += PlaceholderItem(local(gm, xf), xf.w, xf.h)
                }
            }
        }

        /** SmartArt: PowerPoint saves a ready-made drawing of the diagram next to its data. */
        fun smartArt(gd: XNode, xf: Xf, gm: Matrix, src: Src): Boolean {
            val dm = gd.child("relIds")?.prefixed("dm") ?: return false
            val dataPart = src.rels[dm]?.target ?: return false
            val relId = read(dataPart, cache = false)?.find("dataModelExt")?.attr("relId")
            val drawingPart = relId?.let { src.rels[it]?.target }
                ?: src.rels.values.firstOrNull { it.type == "diagramDrawing" }?.target
                ?: return false
            val tree = read(drawingPart, cache = false)?.find("spTree") ?: return false
            tree(tree, Src(Kind.DRAWING, drawingPart, rels(drawingPart)), Matrix(gm).apply { preTranslate(xf.x, xf.y) }, null)
            return true
        }

        // ---------------- text ----------------

        fun text(tx: XNode, chainTx: List<XNode?>, base: XNode?, extra: RP?, rect: RectF, xf: Xf, gm: Matrix) {
            val own = tx.child("bodyPr")
            val bps = listOfNotNull(own) + chainTx.mapNotNull { it?.child("bodyPr") }
            fun bp(n: String) = bps.firstNotNullOfOrNull { it.attr(n) }
            fun ins(n: String, def: Float) = (bp(n)?.toFloatOrNull() ?: def) / EMU
            val vert = bp("vert") ?: "horz"
            val rotated = vert == "vert" || vert == "eaVert" || vert == "vert270" || vert == "mongolianVert"
            var m = textMatrix(gm, xf)
            var box = rect
            if (rotated) {
                m = Matrix(m).apply {
                    if (vert == "vert270") { preTranslate(0f, xf.h); preRotate(-90f) } else { preTranslate(xf.w, 0f); preRotate(90f) }
                }
                box = RectF(0f, 0f, xf.h, xf.w)
            }
            val left = box.left + ins("lIns", 91440f)
            val top = box.top + ins("tIns", 45720f)
            val availW = max(1f, box.width() - ins("lIns", 91440f) - ins("rIns", 91440f))
            val availH = box.height() - ins("tIns", 45720f) - ins("bIns", 45720f)
            val fit = bps.firstNotNullOfOrNull { b -> b.children.firstOrNull { it.name == "normAutofit" || it.name == "spAutoFit" || it.name == "noAutofit" } }
            val shrink = fit?.name == "normAutofit"
            var scale = if (shrink) (fit?.float("fontScale") ?: 100000f) / 100000f else 1f
            val lnRed = if (shrink) (fit?.float("lnSpcReduction") ?: 0f) / 100000f else 0f
            val sources = listOfNotNull(base) + chainTx.reversed().mapNotNull { it?.child("lstStyle") } + listOfNotNull(tx.child("lstStyle"))
            val wrap = bp("wrap") != "none"
            var body = layoutBody(tx, sources, extra, scale, lnRed, availW, wrap)
            // Android's fonts are not the deck's; shrink further where PowerPoint would have.
            var tries = 0
            while (shrink && availH > 0f && body.height > availH * 1.04f && tries < 3 && scale > 0.3f) {
                scale *= sqrt(availH / body.height).coerceIn(0.6f, 0.98f)
                body = layoutBody(tx, sources, extra, scale, lnRed, availW, wrap)
                tries++
            }
            items += place(body, left, top, availW, availH, bp("anchor") ?: "t", m)
        }

        fun place(body: Body, left: Float, top: Float, availW: Float, availH: Float, anchor: String, m: Matrix): TextItem {
            var y = top + when (anchor) {
                "ctr" -> (availH - body.height) / 2
                "b" -> availH - body.height
                else -> 0f
            }
            val out = ArrayList<Triple<StaticLayout, Float, Float>>(body.paras.size)
            for ((k, p) in body.paras.withIndex()) {
                if (k > 0) y += p.before
                val x = left + when (p.align) {
                    Layout.Alignment.ALIGN_CENTER -> (availW - p.layout.width) / 2
                    Layout.Alignment.ALIGN_OPPOSITE -> availW - p.layout.width
                    else -> 0f
                }
                out += Triple(p.layout, x, y)
                y += p.layout.height + p.after
            }
            return TextItem(m, out)
        }

        fun layoutBody(tx: XNode, sources: List<XNode>, extra: RP?, scale: Float, lnRed: Float, width: Float, wrap: Boolean): Body {
            val paras = ArrayList<Laid>()
            val numbers = IntArray(9)
            var h = 0f
            for (p in tx.all("p")) {
                val laid = paragraph(p, sources, extra, scale, lnRed, width, wrap, numbers)
                if (paras.isNotEmpty()) h += laid.before
                h += laid.layout.height + laid.after
                paras += laid
            }
            if (paras.isNotEmpty()) h -= paras.last().after
            return Body(paras, h)
        }

        fun paragraph(p: XNode, sources: List<XNode>, extra: RP?, scale: Float, lnRed: Float, width: Float, wrap: Boolean, numbers: IntArray): Laid {
            val pPr = p.child("pPr")
            val lvl = (pPr?.int("lvl") ?: 0).coerceIn(0, 8)
            val pp = PP()
            for ((k, s) in sources.withIndex()) {
                s.child("defPPr")?.let { applyP(pp, it) }
                s.child("lvl${lvl + 1}pPr")?.let { applyP(pp, it) }
                if (k == 0) extra?.let { pp.rp.merge(it) }
            }
            if (sources.isEmpty()) extra?.let { pp.rp.merge(it) }
            pPr?.let { applyP(pp, it) }

            val sb = SpannableStringBuilder()
            var firstRp: RP? = null
            for (c in p.children) when (c.name) {
                "r", "fld" -> {
                    val rp = pp.rp.copy()
                    c.child("rPr")?.let { applyR(rp, it) }
                    var t = c.child("t")?.text ?: ""
                    if (c.name == "fld" && c.attr("type") == "slidenum") t = (index + 1).toString()
                    if (rp.cap == "all") t = t.uppercase()
                    if (t.isNotEmpty() && firstRp == null) firstRp = rp
                    append(sb, t, rp, scale)
                }
                "br" -> append(sb, "\n", pp.rp.copy().also { r -> c.child("rPr")?.let { applyR(r, it) } }, scale)
            }
            val endRp = pp.rp.copy().also { r -> p.child("endParaRPr")?.let { applyR(r, it) } }
            val baseRp = firstRp ?: endRp
            val size = sizeOf(baseRp) * scale
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                textSize = size
                typeface = face(baseRp)
                textScaleX = widthFactor(fontName(baseRp))
                color = baseRp.color ?: black
            }

            // Numbering runs per level; a paragraph without it restarts its level.
            val hasText = sb.any { !it.isWhitespace() }
            var label: String? = null
            if (hasText) {
                if (pp.bu == "auto") {
                    numbers[lvl] = if (numbers[lvl] == 0) (pp.startAt ?: 1) else numbers[lvl] + 1
                    label = autoLabel(pp.autoType, numbers[lvl])
                } else {
                    numbers[lvl] = 0
                    if (pp.bu == "char") label = bulletChar(pp.buChar, pp.buFont)
                }
                for (l in lvl + 1 until 9) numbers[l] = 0
            }
            val marL = pp.marL ?: 0f
            val indent = pp.indent ?: 0f
            val labelX = max(0f, marL + indent)
            var labelPaint: TextPaint? = null
            val first: Float
            if (label != null) {
                val lp = TextPaint(paint)
                lp.textSize = size * (pp.buSz ?: 1f)
                lp.color = pp.buClr ?: paint.color
                val bf = pp.buFont
                if (bf != null && bf != FOLLOW && pp.bu == "char") {
                    lp.typeface = familyFace(resolveFont(bf), false, false)
                    lp.textScaleX = 1f
                }
                labelPaint = lp
                val lw = lp.measureText(label)
                first = if (indent < 0f) max(marL, labelX + lw + size * 0.15f) else labelX + lw + size * 0.3f
            } else {
                first = max(0f, marL + indent)
            }
            if (sb.isNotEmpty() && (label != null || first > 0f || marL > 0f)) {
                sb.setSpan(BulletSpan(label, labelX, labelPaint, first.toInt(), marL.toInt()), 0, sb.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
            val align = when (pp.algn) {
                "ctr" -> Layout.Alignment.ALIGN_CENTER
                "r" -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            var w = max(width, max(first, marL) + size)
            if (!wrap) w = max(w, Layout.getDesiredWidth(sb, paint) + first + 1f)
            val b = StaticLayout.Builder.obtain(sb, 0, sb.length, paint, w.toInt().coerceAtLeast(1))
                .setAlignment(align)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            val lnPts = pp.lnPts
            if (lnPts != null) {
                b.setLineSpacing(lnPts * PT * scale - paint.fontSpacing, 1f)
            } else {
                // PowerPoint's single spacing is 1.2 em; Android's fonts are close to that already.
                b.setLineSpacing(0f, (pp.lnPct ?: 1f) * (1f - lnRed))
            }
            if (pp.algn == "just" || pp.algn == "dist") b.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
            val layout = b.build()
            val before = pp.befPts?.let { it * PT * scale } ?: pp.befPct?.let { it * size * 1.2f } ?: 0f
            val after = pp.aftPts?.let { it * PT * scale } ?: pp.aftPct?.let { it * size * 1.2f } ?: 0f
            // A layout wider than the box is centred or right-aligned within it by [place].
            val placeAlign = if (layout.width > width + 0.5f) align else Layout.Alignment.ALIGN_NORMAL
            return Laid(layout, before, after, placeAlign)
        }

        fun append(sb: SpannableStringBuilder, t: String, rp: RP, scale: Float) {
            if (t.isEmpty()) return
            val start = sb.length
            sb.append(t)
            val end = sb.length
            val baseline = rp.baseline ?: 0f
            var size = sizeOf(rp) * scale
            if (baseline != 0f) size *= 0.67f
            val name = fontName(rp)
            val spacing = rp.spc?.let { it * PT / max(1f, size) } ?: 0f
            sb.setSpan(RunSpan(size, face(rp), widthFactor(name), baseline, spacing), start, end, X)
            sb.setSpan(ForegroundColorSpan(rp.color ?: black), start, end, X)
            if (rp.u == true) sb.setSpan(UnderlineSpan(), start, end, X)
            if (rp.strike == true) sb.setSpan(StrikethroughSpan(), start, end, X)
            rp.highlight?.let { sb.setSpan(BackgroundColorSpan(it), start, end, X) }
        }

        fun applyP(pp: PP, n: XNode) {
            n.attr("algn")?.let { pp.algn = it }
            n.float("marL")?.let { pp.marL = it / EMU }
            n.float("indent")?.let { pp.indent = it / EMU }
            for (c in n.children) when (c.name) {
                "lnSpc" -> {
                    c.child("spcPct")?.float("val")?.let { pp.lnPct = it / 100000f; pp.lnPts = null }
                    c.child("spcPts")?.float("val")?.let { pp.lnPts = it / 100f; pp.lnPct = null }
                }
                "spcBef" -> {
                    c.child("spcPts")?.float("val")?.let { pp.befPts = it / 100f; pp.befPct = null }
                    c.child("spcPct")?.float("val")?.let { pp.befPct = it / 100000f; pp.befPts = null }
                }
                "spcAft" -> {
                    c.child("spcPts")?.float("val")?.let { pp.aftPts = it / 100f; pp.aftPct = null }
                    c.child("spcPct")?.float("val")?.let { pp.aftPct = it / 100000f; pp.aftPts = null }
                }
                "buNone" -> pp.bu = "none"
                "buChar" -> { pp.bu = "char"; pp.buChar = c.attr("char") }
                "buBlip" -> { pp.bu = "char"; pp.buChar = "•"; pp.buFont = null }
                "buAutoNum" -> { pp.bu = "auto"; pp.autoType = c.attr("type"); pp.startAt = c.int("startAt") }
                "buFont" -> pp.buFont = c.attr("typeface")
                "buFontTx" -> pp.buFont = FOLLOW
                "buClr" -> pp.buClr = colorIn(c)
                "buClrTx" -> pp.buClr = null
                "buSzPct" -> pp.buSz = (c.float("val") ?: 100000f) / 100000f
                "buSzTx" -> pp.buSz = null
                "defRPr" -> applyR(pp.rp, c)
            }
        }

        fun applyR(rp: RP, n: XNode) {
            n.float("sz")?.let { rp.sz = it / 100f }
            n.attr("b")?.let { rp.b = it == "1" || it == "true" }
            n.attr("i")?.let { rp.i = it == "1" || it == "true" }
            n.attr("u")?.let { rp.u = it != "none" }
            n.attr("strike")?.let { rp.strike = it != "noStrike" }
            n.float("baseline")?.let { rp.baseline = it / 100000f }
            n.attr("cap")?.let { rp.cap = it }
            n.float("spc")?.let { rp.spc = it / 100f }
            for (c in n.children) when (c.name) {
                "solidFill" -> colorIn(c)?.let { rp.color = it }
                "gradFill" -> c.child("gsLst")?.children?.firstOrNull()?.let { colorIn(it) }?.let { rp.color = it }
                "latin" -> c.attr("typeface")?.let { rp.font = it }
                "highlight" -> rp.highlight = colorIn(c)
            }
        }

        fun resolveFont(name: String?): String = when (name) {
            null, "+mn-lt", "+mn-ea", "+mn-cs" -> theme.minor ?: "Calibri"
            "+mj-lt", "+mj-ea", "+mj-cs" -> theme.major ?: "Calibri Light"
            else -> name
        }

        fun fontName(rp: RP) = resolveFont(rp.font)

        fun face(rp: RP) = familyFace(fontName(rp), rp.b == true, rp.i == true)

        fun sizeOf(rp: RP) = (rp.sz ?: 18f) * PT

        // ---------------- tables ----------------

        fun table(tbl: XNode, xf: Xf, gm: Matrix) {
            val m = Matrix(gm).apply { preTranslate(xf.x, xf.y) }
            val cols = tbl.child("tblGrid")?.all("gridCol").orEmpty().map { (it.float("w") ?: 0f) / EMU }
            if (cols.isEmpty()) return
            val colX = FloatArray(cols.size + 1)
            for (k in cols.indices) colX[k + 1] = colX[k] + cols[k]
            val rows = tbl.all("tr")
            val rowH = FloatArray(rows.size) { (rows[it].float("h") ?: 0f) / EMU }
            val pr = tbl.child("tblPr")
            val look = tableLook(pr)
            val firstRow = pr?.bool("firstRow") == true
            val lastRow = pr?.bool("lastRow") == true
            val firstCol = pr?.bool("firstCol") == true
            val lastCol = pr?.bool("lastCol") == true
            val bandRow = pr?.bool("bandRow") == true
            val bandCol = pr?.bool("bandCol") == true

            class Cell(val r: Int, val c: Int, val rs: Int, val cs: Int, val tc: XNode, val body: Body?, val pad: RectF, val parts: List<CellLook>)
            val cells = ArrayList<Cell>()
            for ((r, row) in rows.withIndex()) {
                for ((c, tc) in row.all("tc").withIndex()) {
                    if (c >= cols.size) break
                    if (tc.bool("hMerge") == true || tc.bool("vMerge") == true) continue
                    val cs = (tc.int("gridSpan") ?: 1).coerceIn(1, cols.size - c)
                    val rs = (tc.int("rowSpan") ?: 1).coerceIn(1, rows.size - r)
                    val tcPr = tc.child("tcPr")
                    val pad = RectF(
                        (tcPr?.float("marL") ?: 91440f) / EMU, (tcPr?.float("marT") ?: 45720f) / EMU,
                        (tcPr?.float("marR") ?: 91440f) / EMU, (tcPr?.float("marB") ?: 45720f) / EMU,
                    )
                    val parts = ArrayList<CellLook>()
                    if (look != null) {
                        look["wholeTbl"]?.let { parts += it }
                        val br = r - if (firstRow) 1 else 0
                        if (bandRow && !(firstRow && r == 0)) look[if (br % 2 == 0) "band1H" else "band2H"]?.let { parts += it }
                        val bc = c - if (firstCol) 1 else 0
                        if (bandCol && !(firstCol && c == 0)) look[if (bc % 2 == 0) "band1V" else "band2V"]?.let { parts += it }
                        if (lastCol && c + cs == cols.size) look["lastCol"]?.let { parts += it }
                        if (firstCol && c == 0) look["firstCol"]?.let { parts += it }
                        if (lastRow && r + rs == rows.size) look["lastRow"]?.let { parts += it }
                        if (firstRow && r == 0) look["firstRow"]?.let { parts += it }
                    }
                    val extra = RP().apply {
                        for (pl in parts) { pl.bold?.let { b = it }; pl.color?.let { color = it } }
                    }
                    val body = tc.child("txBody")?.let { t ->
                        val w = max(1f, colX[c + cs] - colX[c] - pad.left - pad.right)
                        val base = defaultTextStyle ?: master?.path("txStyles", "otherStyle")
                        layoutBody(t, listOfNotNull(base) + listOfNotNull(t.child("lstStyle")), extra, 1f, 0f, w, true)
                    }
                    if (rs == 1 && body != null) rowH[r] = max(rowH[r], body.height + pad.top + pad.bottom)
                    cells += Cell(r, c, rs, cs, tc, body, pad, parts)
                }
            }
            for (cell in cells) if (cell.rs > 1 && cell.body != null) {
                var sum = 0f
                for (k in cell.r until cell.r + cell.rs) sum += rowH[k]
                val need = cell.body.height + cell.pad.top + cell.pad.bottom
                if (need > sum) rowH[cell.r + cell.rs - 1] += need - sum
            }
            val rowY = FloatArray(rows.size + 1)
            for (k in rows.indices) rowY[k + 1] = rowY[k] + rowH[k]

            val texts = ArrayList<Item>()
            val borders = ArrayList<Item>()
            for (cell in cells) {
                val x0 = colX[cell.c]
                val x1 = colX[cell.c + cell.cs]
                val y0 = rowY[cell.r]
                val y1 = rowY[cell.r + cell.rs]
                val tcPr = cell.tc.child("tcPr")
                val fill = fillEl(tcPr)?.let { fillOf(it, slideSrc.rels, null) } ?: cell.parts.lastOrNull { it.fill != null }?.fill
                if (fill != null && fill !is NoFill) {
                    val path = Path().apply { addRect(x0, y0, x1, y1, Path.Direction.CW) }
                    items += ShapeItem(m, x1, y1, path, fill, null, false, null)
                }
                cell.body?.let { body ->
                    texts += place(body, x0 + cell.pad.left, y0 + cell.pad.top, x1 - x0 - cell.pad.left - cell.pad.right,
                        y1 - y0 - cell.pad.top - cell.pad.bottom, tcPr?.attr("anchor") ?: "t", m)
                }
                fun edge(own: String, side: String, inside: String, outer: Boolean, ax: Float, ay: Float, bx: Float, by: Float) {
                    val ownLn = tcPr?.child(own)
                    val spec = if (ownLn != null) lineOf(listOf(ownLn), null) else {
                        var found: LineSpec? = null
                        for (pl in cell.parts.asReversed()) {
                            val key = if (outer) side else inside
                            if (pl.borders.containsKey(key)) { found = pl.borders[key]; break }
                            if (pl !== cell.parts.firstOrNull() && pl.borders.containsKey(side)) { found = pl.borders[side]; break }
                        }
                        found
                    }
                    spec ?: return
                    val path = Path().apply { moveTo(ax, ay); lineTo(bx, by) }
                    borders += ShapeItem(m, 0f, 0f, path, null, spec, true, null)
                }
                edge("lnL", "left", "insideV", cell.c == 0, x0, y0, x0, y1)
                edge("lnR", "right", "insideV", cell.c + cell.cs == cols.size, x1, y0, x1, y1)
                edge("lnT", "top", "insideH", cell.r == 0, x0, y0, x1, y0)
                edge("lnB", "bottom", "insideH", cell.r + cell.rs == rows.size, x0, y1, x1, y1)
            }
            items += texts
            items += borders
        }

        fun tableLook(pr: XNode?): Map<String, CellLook>? {
            val id = pr?.child("tableStyleId")?.text?.trim() ?: return null
            if (!tableStylesRead) {
                tableStylesRead = true
                val part = rels(presentationPart).values.firstOrNull { it.type == "tableStyles" }?.target
                tableStyles = part?.let { read(it, cache = false) }
            }
            val style = tableStyles?.all("tblStyle")?.firstOrNull { it.attr("styleId") == id }
                ?: return defaultLook()
            val out = HashMap<String, CellLook>()
            for (part in style.children) {
                val tcs = part.child("tcStyle")
                val txs = part.child("tcTxStyle")
                val fill = tcs?.child("fill")?.let { f -> fillEl(f)?.let { fillOf(it, themeRels, null) } }
                    ?: tcs?.child("fillRef")?.let { styleFill(it) }
                val borders = HashMap<String, LineSpec?>()
                tcs?.child("tcBdr")?.children?.forEach { side ->
                    val ln = side.child("ln")
                    borders[side.name] = if (ln != null) lineOf(listOf(ln), null) else lineOf(emptyList(), side.child("lnRef"))
                }
                val color = txs?.let { colorIn(it) ?: colorIn(it.child("fontRef")) }
                val bold = txs?.attr("b")?.let { it == "on" }
                out[part.name] = CellLook(fill, bold, color, borders)
            }
            return out
        }

        /** Stands in for PowerPoint's built-in styles, which files name but don't contain. */
        fun defaultLook(): Map<String, CellLook> {
            val accent = scheme("accent1") ?: 0xFF4472C4.toInt()
            val light = scheme("lt1") ?: Color.WHITE
            val white = LineSpec(light, 12700f / EMU, null, null, null, null, null)
            val all = mapOf("left" to white, "right" to white, "top" to white, "bottom" to white, "insideH" to white, "insideV" to white)
            val head = CellLook(SolidFill(accent), true, light, mapOf("bottom" to LineSpec(light, 38100f / EMU, null, null, null, null, null)))
            return mapOf(
                "wholeTbl" to CellLook(SolidFill(tint(accent, 0.2f)), null, black, all),
                "band1H" to CellLook(SolidFill(tint(accent, 0.4f)), null, null, emptyMap()),
                "band1V" to CellLook(SolidFill(tint(accent, 0.4f)), null, null, emptyMap()),
                "firstRow" to head, "lastRow" to head.copyNoBorders(),
                "firstCol" to head.copyNoBorders(), "lastCol" to head.copyNoBorders(),
            )
        }
    }

    // ================================================================ shared helpers

    class CellLook(val fill: Fill?, val bold: Boolean?, val color: Int?, val borders: Map<String, LineSpec?>) {
        fun copyNoBorders() = CellLook(fill, bold, color, emptyMap())
    }

    class Laid(val layout: StaticLayout, val before: Float, val after: Float, val align: Layout.Alignment)

    class Body(val paras: List<Laid>, val height: Float)

    class RP(
        var sz: Float? = null, var b: Boolean? = null, var i: Boolean? = null, var u: Boolean? = null,
        var strike: Boolean? = null, var baseline: Float? = null, var color: Int? = null, var font: String? = null,
        var cap: String? = null, var spc: Float? = null, var highlight: Int? = null,
    ) {
        fun copy() = RP(sz, b, i, u, strike, baseline, color, font, cap, spc, highlight)
        fun merge(o: RP) {
            o.sz?.let { sz = it }; o.b?.let { b = it }; o.i?.let { i = it }; o.u?.let { u = it }
            o.strike?.let { strike = it }; o.baseline?.let { baseline = it }; o.color?.let { color = it }
            o.font?.let { font = it }; o.cap?.let { cap = it }; o.spc?.let { spc = it }; o.highlight?.let { highlight = it }
        }
    }

    class PP {
        var algn: String? = null
        var marL: Float? = null
        var indent: Float? = null
        var lnPct: Float? = null
        var lnPts: Float? = null
        var befPct: Float? = null
        var befPts: Float? = null
        var aftPct: Float? = null
        var aftPts: Float? = null
        var bu: String? = null
        var buChar: String? = null
        var buFont: String? = null
        var buClr: Int? = null
        var buSz: Float? = null
        var autoType: String? = null
        var startAt: Int? = null
        val rp = RP()
    }

    private fun crop(src: XNode?): RectF? {
        src ?: return null
        val l = (src.float("l") ?: 0f) / 100000f
        val t = (src.float("t") ?: 0f) / 100000f
        val r = (src.float("r") ?: 0f) / 100000f
        val b = (src.float("b") ?: 0f) / 100000f
        return if (l == 0f && t == 0f && r == 0f && b == 0f) null else RectF(l, t, r, b)
    }

    private fun alphaOf(blip: XNode?) = (blip?.child("alphaModFix")?.float("amt") ?: 100000f) / 100000f

    private val faces = HashMap<String, Typeface>()

    private fun familyFace(name: String, bold: Boolean, italic: Boolean): Typeface {
        val n = name.lowercase()
        val family = when {
            FontNames.MONO.any { n.contains(it) } -> "monospace"
            FontNames.SERIF.any { n.contains(it) } -> "serif"
            n.contains("narrow") || n.contains("condensed") -> "sans-serif-condensed"
            n.contains("light") || n.contains("thin") -> "sans-serif-light"
            else -> "sans-serif"
        }
        val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
        return faces.getOrPut("$family/$style") { Typeface.create(family, style) }
    }

    /** How wide the deck's font is next to the Android face drawn in its place. */
    private fun widthFactor(name: String): Float {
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

    private fun bulletChar(c: String?, font: String?): String {
        val ch = c?.firstOrNull() ?: return "•"
        val code = ch.code
        val base = if (code in 0xF000..0xF0FF) code - 0xF000 else code
        val f = font?.lowercase() ?: ""
        return when {
            f.contains("wingdings") -> WINGDINGS[base] ?: "▪"
            f.contains("symbol") -> if (base == 0xB7) "•" else SYMBOL[base] ?: "•"
            code in 0xE000..0xF8FF -> "•"
            else -> c
        }
    }

    private fun autoLabel(type: String?, n: Int): String {
        val t = type ?: "arabicPeriod"
        val body = when {
            t.startsWith("romanUc") -> roman(n)
            t.startsWith("romanLc") -> roman(n).lowercase()
            t.startsWith("alphaUc") -> alpha(n)
            t.startsWith("alphaLc") -> alpha(n).lowercase()
            t.startsWith("circleNum") -> if (n in 1..20) (0x2460 + n - 1).toChar().toString() else n.toString()
            else -> n.toString()
        }
        return when {
            t.endsWith("ParenBoth") -> "($body)"
            t.endsWith("ParenR") -> "$body)"
            t.endsWith("Period") -> "$body."
            t.endsWith("Minus") -> "- $body -"
            else -> body
        }
    }

    private fun roman(n: Int): String {
        var v = n.coerceIn(1, 3999)
        val sb = StringBuilder()
        for ((value, s) in ROMAN) while (v >= value) { sb.append(s); v -= value }
        return sb.toString()
    }

    private fun alpha(n: Int): String {
        var v = n
        val sb = StringBuilder()
        while (v > 0) { v--; sb.insert(0, ('A' + v % 26)); v /= 26 }
        return sb.toString()
    }

    // ================================================================ pictures

    private inner class Res : SlideRes {
        override var scale = 1f
        private val cache = object : LruCache<String, Bitmap>(max(16 shl 20, (Runtime.getRuntime().maxMemory() / 8).toInt())) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
        private val sizes = HashMap<String, IntArray>()
        private val bad = HashSet<String>()

        override fun image(part: String, px: Int): Bitmap? {
            if (part in bad) return null
            val dims = sizes[part] ?: run {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.open(part)?.use { BitmapFactory.decodeStream(it, null, o) }
                if (o.outWidth <= 0 || o.outHeight <= 0) { bad += part; return null }
                intArrayOf(o.outWidth, o.outHeight).also { sizes[part] = it }
            }
            var sample = 1
            while (dims[0] / (sample * 2) >= px) sample *= 2
            while (dims[0].toLong() * dims[1] / (sample.toLong() * sample) > MAX_IMAGE_PIXELS) sample *= 2
            // A sharper copy already in memory will do.
            var s = sample
            while (s >= 1) {
                cache.get("$part#$s")?.let { return it }
                s /= 2
            }
            val bmp = try {
                zip.open(part)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            } catch (e: OutOfMemoryError) {
                cache.evictAll()
                null
            }
            if (bmp == null) { bad += part; return null }
            cache.put("$part#$sample", bmp)
            return bmp
        }
    }

    private companion object {
        const val TAG = "Spry"
        /** EMUs per slide unit; a unit is a quarter point. */
        const val EMU = 3175f
        const val PT = 4f
        const val X = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        const val FOLLOW = "\u0000follow"
        const val MAX_IMAGE_PIXELS = 6_000_000L
        val FILL_NAMES = setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill", "grpFill")
        val CLR_MAP_KEYS = listOf("bg1", "tx1", "bg2", "tx2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")
        val ROMAN = listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL",
            10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I")
        val WINGDINGS = mapOf(
            0xA7 to "▪", 0xD8 to "➢", 0xFC to "✔", 0xFB to "✖", 0x71 to "❑", 0x76 to "❖",
            0x6E to "■", 0x6C to "●", 0x9F to "•", 0xE8 to "➔", 0xE0 to "→", 0xF0 to "⇨",
            0x6F to "□", 0x70 to "◻", 0xAA to "✦", 0xA8 to "◻", 0x77 to "⬥", 0x75 to "◆",
            0xDC to "→", 0x4A to "☺", 0xD7 to "▶", 0x34 to "✔",
        )
        val SYMBOL = mapOf(0xB7 to "•", 0x2D to "–", 0xAE to "→", 0xDE to "⇒", 0xA8 to "♦", 0xA7 to "♣")
        val PRESET_COLORS = mapOf(
            "black" to Color.BLACK, "white" to Color.WHITE, "red" to Color.RED, "green" to 0xFF008000.toInt(),
            "blue" to Color.BLUE, "yellow" to Color.YELLOW, "gray" to Color.GRAY, "grey" to Color.GRAY,
            "orange" to 0xFFFFA500.toInt(), "purple" to 0xFF800080.toInt(), "navy" to 0xFF000080.toInt(),
            "lightGray" to 0xFFD3D3D3.toInt(), "darkGray" to 0xFFA9A9A9.toInt(), "cyan" to Color.CYAN, "magenta" to Color.MAGENTA,
        )

        fun hex(v: String?): Int? {
            val h = v?.trim() ?: return null
            if (h.length != 6) return null
            return h.toLongOrNull(16)?.let { (it or 0xFF000000L).toInt() }
        }

        fun toLinear(c: Int): Float {
            val s = c / 255f
            return if (s <= 0.04045f) s / 12.92f else ((s + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }

        fun fromLinear(l: Float): Int {
            val v = l.coerceIn(0f, 1f)
            val s = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f
            return (s * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        fun tint(c: Int, t: Float): Int = Color.argb(Color.alpha(c),
            fromLinear(toLinear(Color.red(c)) * t + (1 - t)), fromLinear(toLinear(Color.green(c)) * t + (1 - t)),
            fromLinear(toLinear(Color.blue(c)) * t + (1 - t)))

        fun shade(c: Int, s: Float): Int = Color.argb(Color.alpha(c),
            fromLinear(toLinear(Color.red(c)) * s), fromLinear(toLinear(Color.green(c)) * s), fromLinear(toLinear(Color.blue(c)) * s))

        fun mix(a: Int, b: Int, t: Float): Int = Color.rgb(
            (Color.red(a) * t + Color.red(b) * (1 - t)).toInt(), (Color.green(a) * t + Color.green(b) * (1 - t)).toInt(),
            (Color.blue(a) * t + Color.blue(b) * (1 - t)).toInt())

        fun rgbToHsl(c: Int): FloatArray {
            val r = Color.red(c) / 255f; val g = Color.green(c) / 255f; val b = Color.blue(c) / 255f
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            val l = (mx + mn) / 2
            var h = 0f; var s = 0f
            val d = mx - mn
            if (d > 1e-6f) {
                s = if (l > 0.5f) d / (2 - mx - mn) else d / (mx + mn)
                h = when (mx) {
                    r -> ((g - b) / d + (if (g < b) 6 else 0)) * 60
                    g -> ((b - r) / d + 2) * 60
                    else -> ((r - g) / d + 4) * 60
                }
            }
            return floatArrayOf(h, s, l)
        }

        fun hslToRgb(h: Float, s: Float, l: Float): Int {
            if (s <= 0f) { val v = (l * 255).toInt().coerceIn(0, 255); return Color.rgb(v, v, v) }
            val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            fun hue(t0: Float): Int {
                var t = t0
                if (t < 0) t += 1f
                if (t > 1) t -= 1f
                val v = when {
                    t < 1f / 6 -> p + (q - p) * 6 * t
                    t < 1f / 2 -> q
                    t < 2f / 3 -> p + (q - p) * (2f / 3 - t) * 6
                    else -> p
                }
                return (v * 255 + 0.5f).toInt().coerceIn(0, 255)
            }
            val hh = ((h % 360f) + 360f) % 360f / 360f
            return Color.rgb(hue(hh + 1f / 3), hue(hh), hue(hh - 1f / 3))
        }

        fun applyMods(base: Int, e: XNode): Int {
            var c = base
            var alpha = Color.alpha(base) / 255f
            for (mod in e.children) {
                val v = (mod.float("val") ?: 0f) / 100000f
                when (mod.name) {
                    "alpha" -> alpha = v
                    "alphaMod" -> alpha *= v
                    "alphaOff" -> alpha += v
                    "tint" -> c = tint(c, v)
                    "shade" -> c = shade(c, v)
                    "lumMod", "lumOff", "satMod", "satOff", "hueOff", "hueMod", "lum", "sat", "hue" -> {
                        val hsl = rgbToHsl(c)
                        when (mod.name) {
                            "lumMod" -> hsl[2] *= v
                            "lumOff" -> hsl[2] += v
                            "lum" -> hsl[2] = v
                            "satMod" -> hsl[1] *= v
                            "satOff" -> hsl[1] += v
                            "sat" -> hsl[1] = v
                            "hueOff" -> hsl[0] += (mod.float("val") ?: 0f) / 60000f
                            "hueMod" -> hsl[0] *= v
                            "hue" -> hsl[0] = (mod.float("val") ?: 0f) / 60000f
                        }
                        c = hslToRgb(hsl[0], hsl[1].coerceIn(0f, 1f), hsl[2].coerceIn(0f, 1f))
                    }
                    "inv" -> c = Color.rgb(255 - Color.red(c), 255 - Color.green(c), 255 - Color.blue(c))
                    "gray" -> { val y = (Color.red(c) * 0.299f + Color.green(c) * 0.587f + Color.blue(c) * 0.114f).toInt(); c = Color.rgb(y, y, y) }
                }
            }
            return (c and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255 + 0.5f).toInt() shl 24)
        }
    }
}
