package app.fastdoc.viewer

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import kotlin.math.max
import kotlin.math.min

/** Something that can produce a [Workbook] and stream its sheets. Runs on the worker thread. */
interface SheetSource {
    fun readWorkbook(): Workbook
    /** Streams one sheet; stops early when [emit] returns false. */
    fun readSheet(index: Int, emit: (SheetChunk) -> Boolean)
}

/**
 * Reads .xlsx files with Android's XML pull parser: workbook, shared strings, styles (fonts, fills,
 * borders, alignment, number formats), theme colours and sheets. Formulas are not evaluated; the
 * value Excel saved with the file is shown, as in any viewer.
 */
class XlsxReader(private val zip: ZipReader) : SheetSource {

    private var shared: Array<String> = emptyArray()
    private var workbook: Workbook? = null

    // ---------------- workbook ----------------

    override fun readWorkbook(): Workbook {
        val rels = readRels("xl/_rels/workbook.xml.rels")
        var date1904 = false
        var activeTab = 0
        class Raw(val name: String, val rid: String?, val hidden: Boolean)
        val raw = ArrayList<Raw>()
        parse("xl/workbook.xml") { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local) {
                    "workbookPr" -> date1904 = p.attr("date1904").isTrue()
                    "workbookView" -> activeTab = p.attr("activeTab")?.toIntOrNull() ?: 0
                    "sheet" -> raw += Raw(p.attr("name") ?: "Sheet", p.attr("id"), p.attr("state").let { it == "hidden" || it == "veryHidden" })
                }
            }
        } ?: throw IllegalStateException("No workbook.xml")

        val sheets = ArrayList<SheetRef>()
        var active = 0
        raw.forEachIndexed { i, r ->
            val target = r.rid?.let { rels[it]?.second } ?: "xl/worksheets/sheet${i + 1}.xml"
            if (!r.hidden && zip.has(target)) {
                if (i == activeTab) active = sheets.size
                sheets += SheetRef(r.name, target)
            }
        }
        if (sheets.isEmpty()) throw IllegalStateException("No visible sheets")

        fun relTarget(typeSuffix: String, fallback: String) =
            rels.values.firstOrNull { it.first.endsWith(typeSuffix) }?.second ?: fallback

        val theme = readTheme(relTarget("/theme", "xl/theme/theme1.xml"))
        shared = readSharedStrings(relTarget("/sharedStrings", "xl/sharedStrings.xml"))
        val styles = readStyles(relTarget("/styles", "xl/styles.xml"), theme)
        return Workbook(sheets, styles, date1904, active).also { workbook = it }
    }

    /** Relationship id -> (type, resolved part name). */
    private fun readRels(name: String): Map<String, Pair<String, String>> {
        val out = HashMap<String, Pair<String, String>>()
        parse(name) { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.local == "Relationship") {
                    val id = p.attr("Id") ?: continue
                    val target = p.attr("Target") ?: continue
                    out[id] = (p.attr("Type") ?: "") to resolve(target)
                }
            }
        }
        return out
    }

    private fun resolve(target: String): String {
        if (target.startsWith("/")) return target.substring(1)
        val parts = ArrayList(listOf("xl"))
        for (seg in target.split('/')) {
            when (seg) {
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                ".", "" -> {}
                else -> parts += seg
            }
        }
        return parts.joinToString("/")
    }

    // ---------------- shared strings ----------------

    private fun readSharedStrings(name: String): Array<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inPhonetic = false
        parse(name) { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local) {
                        "si" -> sb.setLength(0)
                        "rPh" -> inPhonetic = true
                        "t" -> if (!inPhonetic) sb.append(p.nextText())
                    }
                    XmlPullParser.END_TAG -> when (p.local) {
                        "rPh" -> inPhonetic = false
                        "si" -> out += unescape(sb.toString())
                    }
                }
            }
        }
        return out.toTypedArray()
    }

    // ---------------- theme and styles ----------------

    /** Theme colours in Excel's index order: lt1, dk1, lt2, dk2, accent1-6, hlink, folHlink. */
    private fun readTheme(name: String): IntArray {
        val found = HashMap<String, Int>()
        var current: String? = null
        val keys = listOf("dk1", "lt1", "dk2", "lt2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")
        parse(name) { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                val n = p.local
                if (n in keys) current = n
                else if ((n == "srgbClr" || n == "sysClr") && current != null && current !in found) {
                    val hex = if (n == "srgbClr") p.attr("val") else p.attr("lastClr") ?: p.attr("val")?.let { if (it == "window") "FFFFFF" else "000000" }
                    hex?.let { parseRgb(it) }?.let { found[current!!] = it }
                }
            }
        }
        val order = listOf("lt1", "dk1", "lt2", "dk2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")
        val defaults = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFE7E6E6.toInt(), 0xFF44546A.toInt(),
            0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(), 0xFF5B9BD5.toInt(), 0xFF70AD47.toInt(),
            0xFF0563C1.toInt(), 0xFF954F72.toInt())
        return IntArray(order.size) { found[order[it]] ?: defaults[it] }
    }

    private class ColorSpec(val rgb: Int?, val theme: Int?, val indexed: Int?, val tint: Double, val auto: Boolean)

    private fun XmlPullParser.colorSpec() = ColorSpec(
        attr("rgb")?.let { parseRgb(it) },
        attr("theme")?.toIntOrNull(),
        attr("indexed")?.toIntOrNull(),
        attr("tint")?.toDoubleOrNull() ?: 0.0,
        attr("auto").isTrue(),
    )

    private fun readStyles(name: String, theme: IntArray): Array<CellStyle> {
        val numFmts = HashMap<Int, String>()
        val fonts = ArrayList<Font>()
        val fills = ArrayList<Int>()
        val borders = ArrayList<Borders?>()
        var indexed = INDEXED_COLORS
        val customIndexed = ArrayList<Int>()

        fun color(c: ColorSpec?, fallback: Int): Int {
            if (c == null || c.auto) return fallback
            val base = c.rgb
                ?: c.theme?.let { theme.getOrNull(it) }
                ?: c.indexed?.let { i -> when (i) { 64 -> 0xFF000000.toInt(); 65 -> 0xFFFFFFFF.toInt(); else -> indexed.getOrNull(i) } }
                ?: return fallback
            return if (c.tint != 0.0) applyTint(base, c.tint) else base
        }

        class XfRaw(val numFmtId: Int, val fontId: Int, val fillId: Int, val borderId: Int) {
            var h = HAlign.GENERAL; var v = VAlign.BOTTOM; var wrap = false; var indent = 0
        }
        val xfs = ArrayList<XfRaw>()

        // Font being read
        var fSize = 11f; var fB = false; var fI = false; var fU = false; var fS = false; var fColor: ColorSpec? = null
        // Fill being read
        var patternType: String? = null; var fg: ColorSpec? = null; var bg: ColorSpec? = null; var gradient: ColorSpec? = null
        // Border being read
        val sides = HashMap<String, Pair<Int, ColorSpec?>>()
        var side: String? = null
        var section = ""

        parse(name) { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                val n = p.local
                if (p.eventType == XmlPullParser.START_TAG) {
                    if (p.depth == 2) section = n
                    when (section) {
                        "numFmts" -> if (n == "numFmt") {
                            val id = p.attr("numFmtId")?.toIntOrNull()
                            val code = p.attr("formatCode")
                            if (id != null && code != null) numFmts[id] = code
                        }
                        "fonts" -> when (n) {
                            "font" -> { fSize = 11f; fB = false; fI = false; fU = false; fS = false; fColor = null }
                            "b" -> fB = p.attr("val").isTrueOrMissing()
                            "i" -> fI = p.attr("val").isTrueOrMissing()
                            "u" -> fU = p.attr("val") != "none"
                            "strike" -> fS = p.attr("val").isTrueOrMissing()
                            "sz" -> fSize = p.attr("val")?.toFloatOrNull() ?: 11f
                            "color" -> fColor = p.colorSpec()
                        }
                        "fills" -> when (n) {
                            "fill" -> { patternType = null; fg = null; bg = null; gradient = null }
                            "patternFill" -> patternType = p.attr("patternType")
                            "fgColor" -> fg = p.colorSpec()
                            "bgColor" -> bg = p.colorSpec()
                            "color" -> if (gradient == null) gradient = p.colorSpec()
                        }
                        "borders" -> when (n) {
                            "border" -> sides.clear()
                            "left", "right", "top", "bottom", "start", "end" -> {
                                side = when (n) { "start" -> "left"; "end" -> "right"; else -> n }
                                val st = borderStyle(p.attr("style"))
                                if (st != 0) sides[side!!] = st to null
                            }
                            "color" -> side?.let { s -> sides[s]?.let { sides[s] = it.first to p.colorSpec() } }
                        }
                        "cellXfs" -> when (n) {
                            "xf" -> xfs += XfRaw(
                                p.attr("numFmtId")?.toIntOrNull() ?: 0, p.attr("fontId")?.toIntOrNull() ?: 0,
                                p.attr("fillId")?.toIntOrNull() ?: 0, p.attr("borderId")?.toIntOrNull() ?: 0,
                            )
                            "alignment" -> xfs.lastOrNull()?.let { x ->
                                x.h = when (p.attr("horizontal")) {
                                    "left" -> HAlign.LEFT; "center" -> HAlign.CENTER; "right" -> HAlign.RIGHT
                                    "fill" -> HAlign.FILL; "justify", "distributed" -> HAlign.JUSTIFY
                                    "centerContinuous" -> HAlign.CENTER_ACROSS; else -> HAlign.GENERAL
                                }
                                x.v = when (p.attr("vertical")) { "center" -> VAlign.CENTER; "top" -> VAlign.TOP; else -> VAlign.BOTTOM }
                                x.wrap = p.attr("wrapText").isTrue()
                                x.indent = p.attr("indent")?.toIntOrNull() ?: 0
                            }
                        }
                        "colors" -> if (n == "rgbColor") p.attr("rgb")?.let { parseRgb(it) }?.let { customIndexed += it }
                    }
                } else if (p.eventType == XmlPullParser.END_TAG) {
                    when {
                        section == "fonts" && n == "font" ->
                            fonts += Font(fSize * 4f / 3f, fB, fI, fU, fS, color(fColor, 0xFF000000.toInt()))
                        section == "fills" && n == "fill" -> {
                            val c = when {
                                gradient != null -> color(gradient, 0)
                                patternType == null || patternType == "none" -> 0
                                patternType == "solid" -> color(fg ?: bg, 0)
                                else -> color(fg, 0) // patterns are drawn as their foreground colour
                            }
                            fills += c
                        }
                        section == "borders" && n == "border" -> {
                            fun s(k: String) = sides[k]?.let { BorderSide(it.first, color(it.second, 0xFF000000.toInt())) }
                            borders += if (sides.isEmpty()) null else Borders(s("left"), s("right"), s("top"), s("bottom"))
                        }
                        section == "borders" && n in listOf("left", "right", "top", "bottom", "start", "end") -> side = null
                        section == "colors" && n == "indexedColors" ->
                            if (customIndexed.isNotEmpty()) indexed = customIndexed.toIntArray()
                    }
                }
            }
        }

        val defaultFont = fonts.firstOrNull() ?: Font(11f * 4f / 3f, false, false, false, false, 0xFF000000.toInt())
        if (xfs.isEmpty()) xfs += XfRaw(0, 0, 0, 0)
        return Array(xfs.size) { i ->
            val x = xfs[i]
            CellStyle(
                numFmt = numFmts[x.numFmtId] ?: CellFormatter.builtin(x.numFmtId),
                font = fonts.getOrNull(x.fontId) ?: defaultFont,
                fill = fills.getOrNull(x.fillId) ?: 0,
                borders = borders.getOrNull(x.borderId),
                hAlign = x.h, vAlign = x.v, wrap = x.wrap, indent = x.indent,
            )
        }
    }

    // ---------------- sheets ----------------

    override fun readSheet(index: Int, emit: (SheetChunk) -> Boolean) {
        val wb = workbook ?: readWorkbook()
        val part = wb.sheets[index].part

        var defaultRowH = 20f
        var defaultColW = 64f
        val cols = ArrayList<ColRange>()
        var frozenRows = 0
        var frozenCols = 0
        var showGrid = true
        var dimRows = 0
        var dimCols = 0
        var headerSent = false
        val merges = ArrayList<IntArray>()
        var batch = ArrayList<Row>()
        var stopped = false

        fun header() = SheetHeader(defaultColW, defaultRowH, cols, frozenRows, frozenCols, showGrid, dimRows, dimCols)
        fun flush(done: Boolean) {
            if (stopped) return
            val chunk = SheetChunk(if (headerSent) null else header(), batch, if (done) merges else null, done)
            headerSent = true
            batch = ArrayList()
            if (!emit(chunk)) stopped = true
        }

        val rb = RowBuilder()
        var rowIndex = -1
        var rowHeight = Float.NaN
        var col = -1
        var cellStyle = 0
        var cellType: String? = null
        var value: String? = null
        val inline = StringBuilder()
        var inInline = false
        var firstChunkSent = false

        parse(part) { p ->
            loop@ while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (stopped) break@loop
                val n = p.local
                if (p.eventType == XmlPullParser.START_TAG) {
                    when (n) {
                        "dimension" -> p.attr("ref")?.substringAfter(':')?.let { parseCellRef(it) }?.let { (r, c) ->
                            dimRows = max(0, r + 1); dimCols = max(0, c + 1)
                        }
                        "sheetView" -> showGrid = p.attr("showGridLines") != "0" && p.attr("showGridLines") != "false"
                        "pane" -> if (p.attr("state") == "frozen" || p.attr("state") == "frozenSplit") {
                            frozenCols = p.attr("xSplit")?.toFloatOrNull()?.toInt() ?: 0
                            frozenRows = p.attr("ySplit")?.toFloatOrNull()?.toInt() ?: 0
                        }
                        "sheetFormatPr" -> {
                            p.attr("defaultRowHeight")?.toFloatOrNull()?.let { defaultRowH = it * 4f / 3f }
                            val dw = p.attr("defaultColWidth")?.toFloatOrNull()
                            val bw = p.attr("baseColWidth")?.toFloatOrNull()
                            defaultColW = when {
                                dw != null -> charWidthToPx(dw)
                                bw != null -> (kotlin.math.ceil((bw * 7 + 5) / 8.0) * 8).toFloat()
                                else -> 64f
                            }
                        }
                        "col" -> {
                            val first = (p.attr("min")?.toIntOrNull() ?: 1) - 1
                            val last = min((p.attr("max")?.toIntOrNull() ?: 1) - 1, MAX_COLS - 1)
                            val w = if (p.attr("hidden").isTrue()) 0f else p.attr("width")?.toFloatOrNull()?.let { charWidthToPx(it) } ?: defaultColW
                            if (last >= first) cols += ColRange(first, last, w)
                        }
                        "row" -> {
                            rowIndex = p.attr("r")?.toIntOrNull()?.minus(1) ?: (rowIndex + 1)
                            rowHeight = when {
                                p.attr("hidden").isTrue() -> 0f
                                else -> p.attr("ht")?.toFloatOrNull()?.let { it * 4f / 3f } ?: Float.NaN
                            }
                            rb.clear()
                            col = -1
                        }
                        "c" -> {
                            col = p.attr("r")?.let { parseCellRef(it).second }?.takeIf { it >= 0 } ?: (col + 1)
                            cellStyle = p.attr("s")?.toIntOrNull() ?: 0
                            cellType = p.attr("t")
                            value = null
                            inline.setLength(0)
                        }
                        "v" -> value = p.nextText()
                        "f" -> p.nextText()
                        "is" -> inInline = true
                        "rPh" -> if (inInline) p.nextText()
                        "t" -> if (inInline) inline.append(p.nextText())
                        "mergeCell" -> p.attr("ref")?.let { ref ->
                            val a = parseCellRef(ref.substringBefore(':'))
                            val b = parseCellRef(ref.substringAfter(':'))
                            if (a.first >= 0 && a.second >= 0 && b.first >= a.first && b.second >= a.second)
                                merges += intArrayOf(a.first, a.second, b.first, b.second)
                        }
                    }
                } else if (p.eventType == XmlPullParser.END_TAG) {
                    when (n) {
                        "is" -> { inInline = false; value = inline.toString() }
                        "c" -> if (col in 0 until MAX_COLS) addCell(rb, col, cellStyle, cellType, value)
                        "row" -> {
                            if (rowIndex in 0 until MAX_ROWS && (rb.size > 0 || !rowHeight.isNaN())) {
                                batch += rb.build(rowIndex, rowHeight)
                            }
                            val limit = if (firstChunkSent) 1000 else 60
                            if (batch.size >= limit) { firstChunkSent = true; flush(false) }
                        }
                    }
                }
            }
        } ?: throw IllegalStateException("Missing $part")
        flush(true)
    }

    private fun addCell(rb: RowBuilder, col: Int, style: Int, type: String?, v: String?) {
        when (type) {
            "s" -> v?.toIntOrNull()?.let { shared.getOrNull(it) }?.let { rb.add(col, CellType.STRING, 0.0, it, style) }
                ?: if (style != 0) rb.add(col, CellType.EMPTY, 0.0, null, style) else Unit
            "str", "inlineStr", "d" -> if (!v.isNullOrEmpty()) rb.add(col, CellType.STRING, 0.0, unescape(v), style)
                else if (style != 0) rb.add(col, CellType.EMPTY, 0.0, null, style)
            "b" -> rb.add(col, CellType.BOOL, if (v == "1" || v == "true") 1.0 else 0.0, null, style)
            "e" -> rb.add(col, CellType.ERROR, 0.0, v ?: "#N/A", style)
            else -> {
                val d = v?.toDoubleOrNull()
                when {
                    d != null -> rb.add(col, CellType.NUMBER, d, null, style)
                    !v.isNullOrEmpty() -> rb.add(col, CellType.STRING, 0.0, v, style)
                    style != 0 -> rb.add(col, CellType.EMPTY, 0.0, null, style)
                }
            }
        }
    }

    // ---------------- helpers ----------------

    private inline fun <T> parse(name: String, block: (XmlPullParser) -> T): T? {
        val input = zip.open(name) ?: return null
        return input.use {
            val p = Xml.newPullParser()
            p.setInput(it.buffered(64 * 1024), null)
            block(p)
        }
    }

    companion object {
        const val MAX_ROWS = 1_048_576
        const val MAX_COLS = 16_384

        /** Excel stores widths in characters of the default font's widest digit (7 px for Calibri 11). */
        fun charWidthToPx(chars: Float): Float = kotlin.math.floor((256 * chars + 18) / 256 * 7)

        private val ESCAPE = Regex("_x([0-9A-Fa-f]{4})_")
        fun unescape(s: String): String =
            if (!s.contains("_x")) s else ESCAPE.replace(s) { it.groupValues[1].toInt(16).toChar().toString() }

        fun parseRgb(hex: String): Int? {
            val h = hex.trim().removePrefix("#")
            val v = h.toLongOrNull(16) ?: return null
            return when (h.length) {
                8 -> (v or 0xFF000000L).toInt() // Excel often writes alpha 00 but means opaque
                6 -> (v or 0xFF000000L).toInt()
                else -> null
            }
        }

        private fun borderStyle(s: String?): Int = when (s) {
            null, "none" -> 0
            "thin" -> 1
            "medium", "mediumDashed", "mediumDashDot", "mediumDashDotDot", "slantDashDot" -> 2
            "thick" -> 3
            "dashed", "dashDot", "dashDotDot" -> 4
            "dotted" -> 5
            "double" -> 6
            "hair" -> 7
            else -> 1
        }

        /** Excel's tint: moves the colour's HSL lightness toward black (tint < 0) or white (tint > 0). */
        fun applyTint(argb: Int, tint: Double): Int {
            val r = (argb shr 16 and 0xFF) / 255.0
            val g = (argb shr 8 and 0xFF) / 255.0
            val b = (argb and 0xFF) / 255.0
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            var l = (mx + mn) / 2
            val d = mx - mn
            var h = 0.0
            var s = 0.0
            if (d > 1e-9) {
                s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
                h = when (mx) {
                    r -> ((g - b) / d + (if (g < b) 6 else 0))
                    g -> ((b - r) / d + 2)
                    else -> ((r - g) / d + 4)
                } / 6
            }
            l = if (tint < 0) l * (1 + tint) else l * (1 - tint) + tint
            fun hue(p: Double, q: Double, t0: Double): Double {
                var t = t0
                if (t < 0) t += 1.0
                if (t > 1) t -= 1.0
                return when {
                    t < 1.0 / 6 -> p + (q - p) * 6 * t
                    t < 0.5 -> q
                    t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6
                    else -> p
                }
            }
            val (nr, ng, nb) = if (s < 1e-9) Triple(l, l, l) else {
                val q = if (l < 0.5) l * (1 + s) else l + s - l * s
                val pp = 2 * l - q
                Triple(hue(pp, q, h + 1.0 / 3), hue(pp, q, h), hue(pp, q, h - 1.0 / 3))
            }
            fun c(x: Double) = (x.coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
            return (argb and 0xFF000000.toInt()) or (c(nr) shl 16) or (c(ng) shl 8) or c(nb)
        }
    }
}

internal val XmlPullParser.local: String get() = name?.substringAfter(':') ?: ""

internal fun XmlPullParser.attr(local: String): String? {
    for (i in 0 until attributeCount) {
        val n = getAttributeName(i)
        if (n == local || (n.length > local.length && n.endsWith(local) && n[n.length - local.length - 1] == ':')) {
            return getAttributeValue(i)
        }
    }
    return null
}

internal fun String?.isTrue() = this == "1" || this == "true"
private fun String?.isTrueOrMissing() = this == null || this == "1" || this == "true"

/** Collects one row's cells without boxing. */
class RowBuilder {
    var size = 0
        private set
    private var cols = IntArray(16)
    private var types = ByteArray(16)
    private var nums = DoubleArray(16)
    private var strs = arrayOfNulls<String>(16)
    private var styles = IntArray(16)

    fun clear() { size = 0 }

    fun add(col: Int, type: Byte, num: Double, str: String?, style: Int) {
        if (size == cols.size) {
            val n = size * 2
            cols = cols.copyOf(n); types = types.copyOf(n); nums = nums.copyOf(n); strs = strs.copyOf(n); styles = styles.copyOf(n)
        }
        // Cells normally arrive in column order; keep the arrays sorted if they don't.
        var i = size
        while (i > 0 && cols[i - 1] > col) {
            cols[i] = cols[i - 1]; types[i] = types[i - 1]; nums[i] = nums[i - 1]; strs[i] = strs[i - 1]; styles[i] = styles[i - 1]
            i--
        }
        cols[i] = col; types[i] = type; nums[i] = num; strs[i] = str; styles[i] = style
        size++
    }

    fun build(index: Int, height: Float) = Row(
        index, height, cols.copyOf(size), types.copyOf(size), nums.copyOf(size), strs.copyOf(size), styles.copyOf(size),
    )
}
