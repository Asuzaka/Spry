package app.spry

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/** The file is encrypted (protected with a password); the app can't decrypt old Office files. */
class ProtectedFileException : IOException("password-protected")

/**
 * Reads old Excel workbooks (.xls, BIFF8 from Excel 97–2003, and BIFF5 from Excel 5/95) into the
 * same model as [XlsxReader]: cell values, number formats, fonts, fills, borders, column widths,
 * row heights, merged cells and frozen panes.
 */
class XlsReader(cfb: Cfb) : SheetSource {

    private val data: ByteArray
    private val biff8: Boolean
    private var codepage: Charset = Charsets.ISO_8859_1
    private var date1904 = false
    private var activeTab = 0

    private class Rec(val type: Int, val start: Int, val len: Int, val next: Int)

    private class Sheet(val name: String, val offset: Int)
    private val sheets = ArrayList<Sheet>()
    private val sst = ArrayList<String>()
    private val formats = HashMap<Int, String>()
    private val fonts = ArrayList<Font>()
    private val palette = INDEXED_COLORS.copyOf()
    private val styles = ArrayList<CellStyle>()

    init {
        val book = cfb.stream("Workbook")
        data = book ?: cfb.stream("Book") ?: throw IOException("No workbook stream")
        biff8 = book != null
        readGlobals()
    }

    override fun readWorkbook(): Workbook {
        val refs = sheets.map { SheetRef(it.name, it.offset.toString()) }
        if (refs.isEmpty()) throw IOException("No sheets")
        return Workbook(refs, styles.toTypedArray(), date1904, activeTab.coerceIn(0, refs.size - 1))
    }

    // ================================================================ records

    private fun u8(p: Int) = data[p].toInt() and 0xFF
    private fun u16(p: Int) = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
    private fun i32(p: Int) = u16(p) or (u16(p + 2) shl 16)
    private fun f64(p: Int) = ByteBuffer.wrap(data, p, 8).order(ByteOrder.LITTLE_ENDIAN).double

    private fun rec(p: Int): Rec? {
        if (p + 4 > data.size) return null
        val len = u16(p + 2)
        val start = p + 4
        if (start + len > data.size) return null
        return Rec(u16(p), start, len, start + len)
    }

    /** A record's body joined with its CONTINUE records, with each part's start for string splits. */
    private class Joined(val bytes: ByteArray, val bounds: IntArray)

    private fun joined(r: Rec): Pair<Joined, Int> {
        val parts = arrayListOf(r)
        var p = r.next
        while (true) {
            val c = rec(p) ?: break
            if (c.type != CONTINUE) break
            parts += c
            p = c.next
        }
        val out = ByteArray(parts.sumOf { it.len })
        val bounds = IntArray(parts.size)
        var o = 0
        for ((i, part) in parts.withIndex()) {
            bounds[i] = o
            System.arraycopy(data, part.start, out, o, part.len)
            o += part.len
        }
        return Joined(out, bounds) to p
    }

    /** Reads Excel's unicode strings, following the restart flags at CONTINUE boundaries. */
    private inner class StrReader(val j: Joined, var pos: Int) {
        fun u8() = j.bytes[pos++].toInt() and 0xFF
        fun u16() = u8() or (u8() shl 8)
        fun i32() = u16() or (u16() shl 16)
        private fun nextBound(): Int {
            val i = java.util.Arrays.binarySearch(j.bounds, pos)
            val next = if (i >= 0) i + 1 else -i - 1
            return if (next < j.bounds.size) j.bounds[next] else Int.MAX_VALUE
        }
        private fun atBound() = pos > 0 && java.util.Arrays.binarySearch(j.bounds, pos) >= 0

        fun string(cch: Int, high0: Boolean): String {
            val sb = StringBuilder(cch)
            var high = high0
            while (sb.length < cch && pos < j.bytes.size) {
                if (sb.isNotEmpty() && atBound()) high = (u8() and 1) != 0
                val end = minOf(nextBound(), j.bytes.size)
                while (sb.length < cch && pos < end) {
                    if (high) { if (pos + 1 >= j.bytes.size) { pos = j.bytes.size; break }; sb.append(u16().toChar()) }
                    else sb.append(u8().toChar())
                }
            }
            return sb.toString()
        }

        /** XLUnicodeRichExtendedString, as in the shared string table. */
        fun rich(): String {
            val cch = u16()
            val flags = u8()
            val runs = if (flags and 8 != 0) u16() else 0
            val ext = if (flags and 4 != 0) i32() else 0
            val s = string(cch, flags and 1 != 0)
            pos += runs * 4 + ext
            return s
        }
    }

    /** A string stored inside one record: 16-bit length (8-bit in [short]) with a flags byte in BIFF8. */
    private fun str(p: Int, short: Boolean = false): Pair<String, Int> {
        val cch = if (short) u8(p) else u16(p)
        var q = p + if (short) 1 else 2
        if (!biff8) {
            val n = minOf(cch, data.size - q)
            return String(data, q, n, codepage) to q + n
        }
        val flags = u8(q++)
        val runs = if (flags and 8 != 0) u16(q).also { q += 2 } else 0
        val ext = if (flags and 4 != 0) i32(q).also { q += 4 } else 0
        val sb = StringBuilder(cch)
        if (flags and 1 != 0) for (k in 0 until cch) { if (q + 1 >= data.size) break; sb.append(u16(q).toChar()); q += 2 }
        else for (k in 0 until cch) { if (q >= data.size) break; sb.append(u8(q).toChar()); q++ }
        return sb.toString() to q + runs * 4 + ext
    }

    // ================================================================ workbook globals

    private class Xf(val font: Int, val fmt: Int, val hAlign: Int, val vAlign: Int, val wrap: Boolean, val indent: Int,
                     val fill: Int, val b: IntArray)

    /** Exact colours Excel 2007+ adds per XF (fill, text, borders left/right/top/bottom); 0 = none. */
    private class XfExt { var fill = 0; var text = 0; val border = IntArray(4) }

    private fun readGlobals() {
        val xfs = ArrayList<Xf>()
        val exts = HashMap<Int, XfExt>()
        var p = 0
        var first = true
        while (true) {
            val r = rec(p) ?: break
            if (first && r.type != BOF) throw IOException("Not a BIFF stream")
            first = false
            when (r.type) {
                FILEPASS -> throw ProtectedFileException()
                CODEPAGE -> codepage = charset(u16(r.start))
                DATEMODE -> date1904 = u16(r.start) == 1
                WINDOW1 -> if (r.len >= 12) activeTab = u16(r.start + 10)
                FONT -> {
                    val h = u16(r.start) / 20f
                    val grbit = u16(r.start + 2)
                    val icv = u16(r.start + 4)
                    val bold = u16(r.start + 6) >= 700
                    val ul = u8(r.start + 10) != 0
                    fonts += Font(h.coerceIn(1f, 409f) * 4f / 3f, bold, grbit and 2 != 0, ul, grbit and 8 != 0, icv)
                }
                FORMAT -> {
                    val id = u16(r.start)
                    formats[id] = str(r.start + 2, short = !biff8).first
                }
                PALETTE -> {
                    val n = u16(r.start)
                    for (k in 0 until n) {
                        val q = r.start + 2 + k * 4
                        if (8 + k >= palette.size || q + 3 > r.next) break
                        palette[8 + k] = (0xFF shl 24) or (u8(q) shl 16) or (u8(q + 1) shl 8) or u8(q + 2)
                    }
                }
                XF -> xfs += if (biff8) xf8(r.start) else xf5(r.start)
                XFEXT -> if (r.len >= 20) {
                    val ext = XfExt()
                    var q = r.start + 20
                    for (k in 0 until u16(r.start + 18)) {
                        if (q + 4 > r.next) break
                        val type = u16(q); val cb = u16(q + 2)
                        if (cb < 4 || q + cb > r.next) break
                        if (cb >= 12) fullColor(q + 4)?.let { c ->
                            when (type) {
                                4 -> ext.fill = c
                                13 -> ext.text = c
                                9 -> ext.border[0] = c; 10 -> ext.border[1] = c; 7 -> ext.border[2] = c; 8 -> ext.border[3] = c
                            }
                        }
                        q += cb
                    }
                    exts[u16(r.start + 14)] = ext
                }
                BOUNDSHEET -> {
                    val pos = i32(r.start)
                    val hidden = u8(r.start + 4) != 0
                    val type = u8(r.start + 5)
                    val name = str(r.start + 6, short = true).first
                    if (!hidden && type == 0) sheets += Sheet(name, pos)
                }
                SST -> {
                    val (j, after) = joined(r)
                    val sr = StrReader(j, 8)
                    val n = ByteBuffer.wrap(j.bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    for (k in 0 until n) {
                        if (sr.pos >= j.bytes.size) break
                        sst += try { sr.rich() } catch (e: IndexOutOfBoundsException) { break }
                    }
                    p = after
                    continue
                }
                EOF -> break
            }
            p = r.next
        }
        // Fonts: the colour index was stored in place of the colour until the palette was known.
        val resolved = fonts.map { Font(it.sizePx, it.bold, it.italic, it.underline, it.strike, color(it.color, 0xFF000000.toInt())) }
        val defaultFont = resolved.firstOrNull() ?: Font(10f * 4f / 3f, false, false, false, false, 0xFF000000.toInt())
        for ((i, x) in xfs.withIndex()) {
            val ext = exts[i]
            // Font index 4 doesn't exist in the file: indexes above it are shifted by one.
            val fi = if (x.font >= 4) x.font - 1 else x.font
            var font = resolved.getOrNull(fi) ?: defaultFont
            if (ext != null && ext.text != 0) font = Font(font.sizePx, font.bold, font.italic, font.underline, font.strike, ext.text)
            val b = x.b
            val border = { k: Int ->
                val style = b[k * 2]
                if (style == 0) null
                else BorderSide(BORDER_STYLES.getOrElse(style) { 1 }, ext?.border?.get(k)?.takeIf { it != 0 } ?: color(b[k * 2 + 1], 0xFF000000.toInt()))
            }
            val borders = Borders(border(0), border(1), border(2), border(3))
            styles += CellStyle(
                numFmt = formats[x.fmt] ?: CellFormatter.builtin(x.fmt),
                font = font,
                fill = if (x.fill < 0) 0 else ext?.fill?.takeIf { it != 0 } ?: color(x.fill, 0),
                borders = borders.takeIf { b[0] or b[2] or b[4] or b[6] != 0 },
                hAlign = when (x.hAlign) { 1 -> HAlign.LEFT; 2 -> HAlign.CENTER; 3 -> HAlign.RIGHT; 4 -> HAlign.FILL; 5 -> HAlign.JUSTIFY; 6 -> HAlign.CENTER_ACROSS; else -> HAlign.GENERAL },
                vAlign = when (x.vAlign) { 0 -> VAlign.TOP; 1 -> VAlign.CENTER; else -> VAlign.BOTTOM },
                wrap = x.wrap,
                indent = x.indent,
            )
        }
        if (styles.isEmpty()) styles += CellStyle("General", defaultFont, 0, null, HAlign.GENERAL, VAlign.BOTTOM, false, 0)
    }

    /** BIFF8 XF: borders as (left, right, top, bottom) style/colour pairs. */
    private fun xf8(o: Int): Xf {
        val align = u8(o + 6)
        val ind = u8(o + 8)
        val b1 = i32(o + 10)
        val b2 = i32(o + 14)
        val c = u16(o + 18)
        val pattern = (b2 ushr 26) and 0x3F
        return Xf(
            u16(o), u16(o + 2), align and 7, (align shr 4) and 7, align and 8 != 0, ind and 15,
            if (pattern == 0) -1 else if (pattern == 1) c and 0x7F else c and 0x7F,
            intArrayOf(b1 and 15, (b1 shr 16) and 0x7F, (b1 shr 4) and 15, (b1 shr 23) and 0x7F,
                (b1 shr 8) and 15, b2 and 0x7F, (b1 shr 12) and 15, (b2 shr 7) and 0x7F),
        )
    }

    /** BIFF5 XF: same content, different bit layout. */
    private fun xf5(o: Int): Xf {
        val align = u8(o + 6)
        val f = i32(o + 8)
        val g = i32(o + 12)
        val pattern = (f shr 16) and 0x3F
        return Xf(
            u16(o), u16(o + 2), align and 7, (align shr 4) and 7, align and 8 != 0, 0,
            if (pattern == 0) -1 else f and 0x7F,
            intArrayOf((g shr 3) and 7, (g shr 16) and 0x7F, (g shr 6) and 7, (g shr 23) and 0x7F,
                g and 7, (g shr 9) and 0x7F, (f shr 22) and 7, (f ushr 25) and 0x7F),
        )
    }

    /** FullColorExt: an RGB or theme colour with a tint; null for automatic or indexed ones. */
    private fun fullColor(q: Int): Int? {
        val tint = (u16(q + 2).toShort() / 32767.0)
        val base = when (u16(q)) {
            2 -> (0xFF shl 24) or (u8(q + 4) shl 16) or (u8(q + 5) shl 8) or u8(q + 6)
            3 -> THEME.getOrNull(i32(q + 4)) ?: return null
            else -> return null
        }
        return if (tint != 0.0) XlsxReader.applyTint(base, tint) else base
    }

    private fun color(icv: Int, auto: Int): Int = when {
        icv in palette.indices -> palette[icv]
        else -> auto // 64 = system text colour, 65 = system background, 0x7FFF = automatic
    }

    // ================================================================ sheets

    override fun readSheet(index: Int, emit: (SheetChunk) -> Boolean) {
        val sheet = sheets[index]
        class Cell(val col: Int, val type: Byte, val num: Double, val str: String?, val xf: Int)
        val rows = java.util.TreeMap<Int, ArrayList<Cell>>()
        val heights = HashMap<Int, Float>()
        val cols = ArrayList<ColRange>()
        val merges = ArrayList<IntArray>()
        var defaultColW = 64f
        var defaultRowH = 20f
        var dimRows = 0
        var dimCols = 0
        var frozenRows = 0
        var frozenCols = 0
        var frozen = false
        var showGrid = true
        var pendingFormula: IntArray? = null
        fun add(r: Int, c: Int, cell: Cell) {
            if (r < 0 || r > MAX_ROWS || c < 0 || c >= MAX_COLS) return
            rows.getOrPut(r) { ArrayList() } += cell
        }

        var p = sheet.offset
        var depth = 0
        while (true) {
            val r = rec(p) ?: break
            val o = r.start
            when (r.type) {
                BOF -> depth++
                EOF -> { depth--; if (depth <= 0) break }
            }
            if (depth > 1) { p = r.next; continue } // an embedded chart's substream
            when (r.type) {
                DIMENSION -> if (biff8 && r.len >= 12) { dimRows = i32(o + 4); dimCols = u16(o + 10) }
                    else if (r.len >= 8) { dimRows = u16(o + 2); dimCols = u16(o + 6) }
                DEFCOLWIDTH -> defaultColW = u16(o) * 7f + 5f
                DEFAULTROWHEIGHT -> if (r.len >= 4) defaultRowH = u16(o + 2) / 15f
                COLINFO -> {
                    val first = u16(o); val last = minOf(u16(o + 2), MAX_COLS - 1)
                    val hidden = u16(o + 8) and 1 != 0
                    val w = if (hidden) 0f else XlsxReader.charWidthToPx(u16(o + 4) / 256f)
                    if (first <= last) cols += ColRange(first, last, w)
                }
                ROW -> {
                    val rw = u16(o)
                    val flags = u16(o + 12)
                    val raw = u16(o + 6)
                    when {
                        flags and 0x20 != 0 -> heights[rw] = 0f
                        // Bit 15 set: the row uses the default height.
                        raw and 0x8000 == 0 -> heights[rw] = (raw and 0x7FFF) / 15f
                    }
                }
                NUMBER -> add(u16(o), u16(o + 2), Cell(u16(o + 2), CellType.NUMBER, f64(o + 6), null, u16(o + 4)))
                RK -> add(u16(o), u16(o + 2), Cell(u16(o + 2), CellType.NUMBER, rk(i32(o + 6)), null, u16(o + 4)))
                MULRK -> {
                    val rw = u16(o); var c = u16(o + 2)
                    var q = o + 4
                    while (q + 6 <= r.next - 2) {
                        add(rw, c, Cell(c, CellType.NUMBER, rk(i32(q + 2)), null, u16(q)))
                        q += 6; c++
                    }
                }
                LABELSST -> sst.getOrNull(i32(o + 6))?.let { add(u16(o), u16(o + 2), Cell(u16(o + 2), CellType.STRING, 0.0, it, u16(o + 4))) }
                LABEL, RSTRING -> add(u16(o), u16(o + 2), Cell(u16(o + 2), CellType.STRING, 0.0, str(o + 6).first, u16(o + 4)))
                BLANK -> add(u16(o), u16(o + 2), Cell(u16(o + 2), CellType.EMPTY, 0.0, null, u16(o + 4)))
                MULBLANK -> {
                    val rw = u16(o); var c = u16(o + 2)
                    var q = o + 4
                    while (q + 2 <= r.next - 2) { add(rw, c, Cell(c, CellType.EMPTY, 0.0, null, u16(q))); q += 2; c++ }
                }
                BOOLERR -> {
                    val v = u8(o + 6)
                    val cell = if (u8(o + 7) == 0) Cell(u16(o + 2), CellType.BOOL, if (v != 0) 1.0 else 0.0, null, u16(o + 4))
                        else Cell(u16(o + 2), CellType.ERROR, 0.0, errorText(v), u16(o + 4))
                    add(u16(o), u16(o + 2), cell)
                }
                FORMULA -> {
                    val rw = u16(o); val c = u16(o + 2); val xf = u16(o + 4)
                    if (u16(o + 12) == 0xFFFF) {
                        when (u8(o + 6)) {
                            0 -> pendingFormula = intArrayOf(rw, c, xf) // text follows in a STRING record
                            1 -> add(rw, c, Cell(c, CellType.BOOL, if (u8(o + 8) != 0) 1.0 else 0.0, null, xf))
                            2 -> add(rw, c, Cell(c, CellType.ERROR, 0.0, errorText(u8(o + 8)), xf))
                            else -> add(rw, c, Cell(c, CellType.EMPTY, 0.0, null, xf))
                        }
                    } else add(rw, c, Cell(c, CellType.NUMBER, f64(o + 6), null, xf))
                }
                STRING -> pendingFormula?.let { (rw, c, xf) ->
                    val s = if (biff8) StrReader(joined(r).first, 0).let { sr -> val n = sr.u16(); val f = sr.u8(); sr.string(n, f and 1 != 0) } else str(o).first
                    add(rw, c, Cell(c, CellType.STRING, 0.0, s, xf))
                    pendingFormula = null
                }
                MERGECELLS -> {
                    val n = u16(o)
                    for (k in 0 until n) {
                        val q = o + 2 + k * 8
                        if (q + 8 > r.next) break
                        merges += intArrayOf(u16(q), u16(q + 4), u16(q + 2), minOf(u16(q + 6), MAX_COLS - 1))
                    }
                }
                WINDOW2 -> { val g = u16(o); showGrid = g and 2 != 0; frozen = g and 8 != 0 }
                PANE -> if (frozen) { frozenCols = u16(o); frozenRows = u16(o + 2) }
            }
            p = r.next
        }

        val header = SheetHeader(defaultColW, defaultRowH, cols, frozenRows, frozenCols, showGrid, dimRows, dimCols)
        val keys = (rows.keys + heights.keys).toSortedSet()
        var batch = ArrayList<Row>()
        var sentHeader = false
        for (rw in keys) {
            val cells = rows[rw].orEmpty().sortedBy { it.col }.distinctBy { it.col }
            batch += Row(
                rw, heights[rw] ?: Float.NaN,
                IntArray(cells.size) { cells[it].col },
                ByteArray(cells.size) { cells[it].type },
                DoubleArray(cells.size) { cells[it].num },
                Array(cells.size) { cells[it].str },
                IntArray(cells.size) { cells[it].xf.coerceIn(0, styles.size - 1) },
            )
            if (batch.size >= 400) {
                if (!emit(SheetChunk(if (sentHeader) null else header, batch, null, false))) return
                sentHeader = true
                batch = ArrayList()
            }
        }
        emit(SheetChunk(if (sentHeader) null else header, batch, merges, true))
    }

    private fun rk(v: Int): Double {
        val x = if (v and 2 != 0) (v shr 2).toDouble() else Double.fromBits((v.toLong() and 0xFFFFFFFCL) shl 32)
        return if (v and 1 != 0) x / 100 else x
    }

    private fun errorText(code: Int) = when (code) {
        0x00 -> "#NULL!"; 0x07 -> "#DIV/0!"; 0x0F -> "#VALUE!"; 0x17 -> "#REF!"
        0x1D -> "#NAME?"; 0x24 -> "#NUM!"; else -> "#N/A"
    }

    private fun charset(cp: Int): Charset = when (cp) {
        1200 -> Charsets.UTF_16LE
        0x8000 -> runCatching { Charset.forName("x-MacRoman") }.getOrDefault(Charsets.ISO_8859_1)
        in 0..1199, in 1201..65535 -> runCatching { Charset.forName("windows-$cp") }
            .recoverCatching { Charset.forName("cp$cp") }.getOrDefault(Charsets.ISO_8859_1)
        else -> Charsets.ISO_8859_1
    }

    private companion object {
        const val BOF = 0x0809; const val EOF = 0x000A; const val CONTINUE = 0x003C
        const val FILEPASS = 0x002F; const val CODEPAGE = 0x0042; const val DATEMODE = 0x0022; const val WINDOW1 = 0x003D
        const val FONT = 0x0031; const val FORMAT = 0x041E; const val PALETTE = 0x0092; const val XF = 0x00E0
        const val BOUNDSHEET = 0x0085; const val SST = 0x00FC; const val XFEXT = 0x087D
        const val DIMENSION = 0x0200; const val DEFCOLWIDTH = 0x0055; const val DEFAULTROWHEIGHT = 0x0225
        const val COLINFO = 0x007D; const val ROW = 0x0208
        const val NUMBER = 0x0203; const val RK = 0x027E; const val MULRK = 0x00BD; const val LABELSST = 0x00FD
        const val LABEL = 0x0204; const val RSTRING = 0x00D6; const val BLANK = 0x0201; const val MULBLANK = 0x00BE
        const val BOOLERR = 0x0205; const val FORMULA = 0x0006; const val STRING = 0x0207
        const val MERGECELLS = 0x00E5; const val WINDOW2 = 0x023E; const val PANE = 0x0041
        const val MAX_ROWS = 1_048_575
        const val MAX_COLS = 16_384
        /** BIFF border styles to the model's: thin, medium, dashed, dotted, thick, double, hair, … */
        val BORDER_STYLES = intArrayOf(0, 1, 2, 4, 5, 3, 6, 7, 2, 4, 2, 4, 2, 4)
        /** The default Office theme, in Excel's index order (lt1, dk1, lt2, dk2, accents, links). */
        val THEME = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFE7E6E6.toInt(), 0xFF44546A.toInt(),
            0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(), 0xFF5B9BD5.toInt(), 0xFF70AD47.toInt(),
            0xFF0563C1.toInt(), 0xFF954F72.toInt())
    }
}
