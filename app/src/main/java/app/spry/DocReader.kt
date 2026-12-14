package app.spry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import java.io.IOException

/**
 * Reads old Word documents (.doc, Word 97–2003) into the same blocks as [DocxReader], for
 * [WordPages]: text with character formatting, paragraph styles, alignment, indents and spacing,
 * numbered and bulleted lists, tables, fields' shown results, footnotes, inline pictures and each
 * section's page size and margins. Headers, footers and floating shapes are not shown.
 */
class DocReader(private val cfb: Cfb) {

    private val wd: ByteArray = cfb.stream("WordDocument") ?: throw IOException("No WordDocument stream")
    private lateinit var tbl: ByteArray
    private val dataStream: ByteArray? by lazy { cfb.stream("Data") }

    // ================================================================ low level

    private fun u8(b: ByteArray, p: Int) = if (p in b.indices) b[p].toInt() and 0xFF else 0
    private fun u16(b: ByteArray, p: Int) = u8(b, p) or (u8(b, p + 1) shl 8)
    private fun i16(b: ByteArray, p: Int) = u16(b, p).toShort().toInt()
    private fun i32(b: ByteArray, p: Int) = u16(b, p) or (u16(b, p + 2) shl 16)

    /** Calls [f] with (opcode, operand position, operand length) for each property in a grpprl. */
    private inline fun sprms(b: ByteArray, start: Int, end: Int, f: (Int, Int, Int) -> Unit) {
        var i = start
        val stop = minOf(end, b.size)
        while (i + 2 <= stop) {
            val op = u16(b, i)
            var p = i + 2
            val len = when (op ushr 13) {
                0, 1 -> 1
                2, 4, 5 -> 2
                3 -> 4
                7 -> 3
                else -> when (op) {
                    0xD608, 0xD606 -> { val n = u16(b, p); p += 2; n - 1 }
                    else -> { val n = u8(b, p); p += 1; n }
                }
            }
            if (len < 0 || p + len > stop) break
            f(op, p, len)
            i = p + len
        }
    }

    // ================================================================ file structure

    private var ccpText = 0
    private var ccpFtn = 0
    private val fcLcb = IntArray(2 * 93)
    private fun fc(i: Int) = fcLcb[i * 2]
    private fun lcb(i: Int) = fcLcb[i * 2 + 1]

    private lateinit var text: CharArray
    private lateinit var fcs: IntArray

    private class Run(val fcStart: Int, val fcEnd: Int, val grpprl: ByteArray?)
    private val chpx = ArrayList<Run>()
    private val papx = ArrayList<Run>()

    private fun readFib() {
        if (u16(wd, 0) != 0xA5EC) throw IOException("Not a Word document")
        val nFib = u16(wd, 2)
        val flags = u16(wd, 0x0A)
        if (flags and 0x0100 != 0) throw ProtectedFileException()
        // Word 6 and 95 files use an older layout.
        if (nFib < 0x00C1) throw UnsupportedFormatException("word $nFib")
        tbl = cfb.stream(if (flags and 0x0200 != 0) "1Table" else "0Table") ?: throw IOException("No table stream")
        var p = 32
        val csw = u16(wd, p); p += 2 + csw * 2
        val cslw = u16(wd, p); p += 2
        ccpText = i32(wd, p + 3 * 4)
        ccpFtn = i32(wd, p + 4 * 4)
        p += cslw * 4
        val cb = u16(wd, p); p += 2
        for (k in 0 until minOf(cb, 93) * 2) fcLcb[k] = i32(wd, p + k * 4)
    }

    /** The piece table: where each run of characters lives in the WordDocument stream. */
    private fun readText() {
        var p = fc(33)
        val end = p + lcb(33)
        var total = ccpText + ccpFtn
        while (p < end) {
            when (u8(tbl, p)) {
                1 -> p += 3 + i16(tbl, p + 1)
                2 -> {
                    val size = i32(tbl, p + 1)
                    val n = (size - 4) / 12
                    val cps = p + 5
                    val pcds = cps + (n + 1) * 4
                    total = minOf(total, i32(tbl, cps + n * 4)).coerceAtLeast(0)
                    text = CharArray(total)
                    fcs = IntArray(total)
                    for (k in 0 until n) {
                        val a = i32(tbl, cps + k * 4)
                        val b = minOf(i32(tbl, cps + (k + 1) * 4), total)
                        val raw = i32(tbl, pcds + k * 8 + 2)
                        val compressed = raw and 0x40000000 != 0
                        var f = if (compressed) (raw and 0x3FFFFFFF) / 2 else raw
                        for (cp in a until b) {
                            if (cp !in 0 until total) continue
                            fcs[cp] = f
                            text[cp] = if (compressed) CP1252[u8(wd, f)] else u16(wd, f).toChar()
                            f += if (compressed) 1 else 2
                        }
                    }
                    return
                }
                else -> break
            }
        }
        throw IOException("No piece table")
    }

    /** Character and paragraph property runs from the formatted disk pages. */
    private fun readFkps() {
        fun bins(i: Int): IntArray {
            val n = (lcb(i) - 4) / 8
            return IntArray(maxOf(n, 0)) { i32(tbl, fc(i) + (n + 1) * 4 + it * 4) and 0x3FFFFF }
        }
        for (pn in bins(12)) {
            val o = pn * 512
            val crun = u8(wd, o + 511)
            for (k in 0 until crun) {
                val off = u8(wd, o + (crun + 1) * 4 + k) * 2
                val g = if (off == 0) null else { val cb = u8(wd, o + off); wd.copyOfRange(o + off + 1, minOf(o + off + 1 + cb, wd.size)) }
                chpx += Run(i32(wd, o + k * 4), i32(wd, o + (k + 1) * 4), g)
            }
        }
        for (pn in bins(13)) {
            val o = pn * 512
            val crun = u8(wd, o + 511)
            for (k in 0 until crun) {
                val off = u8(wd, o + (crun + 1) * 4 + k * 13) * 2
                var g: ByteArray? = null
                if (off != 0) {
                    var cb = u8(wd, o + off) * 2 - 1
                    var s = o + off + 1
                    if (cb < 0) { cb = u8(wd, o + off + 1) * 2; s++ }
                    g = wd.copyOfRange(s, minOf(s + cb, wd.size))
                }
                papx += Run(i32(wd, o + k * 4), i32(wd, o + (k + 1) * 4), g)
            }
        }
        chpx.sortBy { it.fcStart }
        papx.sortBy { it.fcStart }
    }

    private fun find(list: List<Run>, f: Int): Run? {
        var lo = 0
        var hi = list.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val r = list[mid]
            when {
                f < r.fcStart -> hi = mid - 1
                f >= r.fcEnd -> lo = mid + 1
                else -> return r
            }
        }
        return null
    }

    // ================================================================ properties

    private class Chp {
        var bold = false; var italic = false; var strike = false; var caps = false; var smallCaps = false
        var vanish = false; var deleted = false; var underline = false; var vert = 0
        var hps = 20; var color: Int? = null; var highlight: Int? = null; var ftc = 0
        var special = false; var picLocation = -1; var istd = 10

        fun copy() = Chp().also {
            it.bold = bold; it.italic = italic; it.strike = strike; it.caps = caps; it.smallCaps = smallCaps
            it.vanish = vanish; it.deleted = deleted; it.underline = underline; it.vert = vert
            it.hps = hps; it.color = color; it.highlight = highlight; it.ftc = ftc
            it.special = special; it.picLocation = picLocation; it.istd = istd
        }
    }

    private class Pap {
        var istd = 0; var jc = Align.LEFT; var left = 0; var right = 0; var first = 0
        var before = 0; var after = 0; var beforeAuto = false; var afterAuto = false
        var line = 240; var lineMult = true; var pageBreakBefore = false; var contextual = false
        var ilfo = 0; var ilvl = 0; var inTable = false; var ttp = false; var itap = 0; var innerTtp = false
        var shading = 0; var borderTop: BorderLine? = null; var borderBottom: BorderLine? = null
        // Table row properties (only on a row's end mark).
        var cellEdges: IntArray? = null; var cellFlags: IntArray? = null; var cellBorders: Array<Array<BorderLine?>>? = null
        var cellFill: IntArray? = null; var tableBorders: Array<BorderLine?>? = null; var rowHeight = 0
        var tableJc = Align.LEFT

        fun copy() = Pap().also {
            it.istd = istd; it.jc = jc; it.left = left; it.right = right; it.first = first
            it.before = before; it.after = after; it.beforeAuto = beforeAuto; it.afterAuto = afterAuto
            it.line = line; it.lineMult = lineMult; it.pageBreakBefore = pageBreakBefore; it.contextual = contextual
            it.ilfo = ilfo; it.ilvl = ilvl; it.inTable = inTable; it.ttp = ttp; it.itap = itap; it.innerTtp = innerTtp
            it.shading = shading; it.borderTop = borderTop; it.borderBottom = borderBottom
        }
    }

    private fun toggle(v: Int, style: Boolean) = when (v) { 0 -> false; 1 -> true; 0x80 -> style; 0x81 -> !style; else -> style }

    private fun applyChp(c: Chp, style: Chp, b: ByteArray, start: Int, end: Int) {
        sprms(b, start, end) { op, p, _ ->
            when (op) {
                0x0835 -> c.bold = toggle(u8(b, p), style.bold)
                0x0836 -> c.italic = toggle(u8(b, p), style.italic)
                0x0837 -> c.strike = toggle(u8(b, p), style.strike)
                0x083A -> c.smallCaps = toggle(u8(b, p), style.smallCaps)
                0x083B -> c.caps = toggle(u8(b, p), style.caps)
                0x083C -> c.vanish = toggle(u8(b, p), style.vanish)
                0x0800 -> c.deleted = u8(b, p) != 0
                0x2A3E -> c.underline = u8(b, p) != 0
                0x4A43 -> c.hps = u16(b, p).coerceIn(2, 3276)
                0x2A42 -> c.color = ICO.getOrNull(u8(b, p))?.takeIf { u8(b, p) != 0 }
                0x6870 -> c.color = colorRef(b, p)
                0x2A0C -> c.highlight = ICO.getOrNull(u8(b, p))?.takeIf { u8(b, p) != 0 }
                0x2A48 -> c.vert = u8(b, p)
                0x4A4F -> c.ftc = u16(b, p)
                0x4A30 -> c.istd = u16(b, p)
                0x0855 -> c.special = u8(b, p) != 0
                0x6A03 -> c.picLocation = i32(b, p)
            }
        }
    }

    private fun applyPap(a: Pap, b: ByteArray, start: Int, end: Int, depth: Int = 0) {
        sprms(b, start, end) { op, p, len ->
            when (op) {
                0x4600 -> a.istd = u16(b, p)
                0x2403, 0x2461 -> a.jc = when (u8(b, p)) { 1 -> Align.CENTER; 2 -> Align.RIGHT; 3, 4, 5 -> Align.JUSTIFY; else -> Align.LEFT }
                0x840F, 0x845E -> a.left = i16(b, p)
                0x840E, 0x845D -> a.right = i16(b, p)
                0x8411, 0x8460 -> a.first = i16(b, p)
                0xA413 -> a.before = u16(b, p)
                0xA414 -> a.after = u16(b, p)
                0x245B -> a.beforeAuto = u8(b, p) != 0
                0x245C -> a.afterAuto = u8(b, p) != 0
                0x6412 -> { a.line = i16(b, p); a.lineMult = i16(b, p + 2) == 1 }
                0x2407 -> a.pageBreakBefore = u8(b, p) != 0
                0x246D -> a.contextual = u8(b, p) != 0
                0x460B -> a.ilfo = u16(b, p)
                0x260A -> a.ilvl = u8(b, p).coerceIn(0, 8)
                0x2416 -> { a.inTable = u8(b, p) != 0; if (a.inTable && a.itap == 0) a.itap = 1 }
                0x2417 -> a.ttp = u8(b, p) != 0
                0x6649 -> { a.itap = i32(b, p); a.inTable = a.itap > 0 }
                0x244C -> a.innerTtp = u8(b, p) != 0
                0x442D -> a.shading = shd80(u16(b, p))
                0xC64D -> if (len >= 10) a.shading = shd(b, p)
                0x6424 -> a.borderTop = brc80(b, p)
                0x6426 -> a.borderBottom = brc80(b, p)
                0xC64E -> if (len >= 8) a.borderTop = brc(b, p)
                0xC650 -> if (len >= 8) a.borderBottom = brc(b, p)
                // Large property sets (wide tables) are kept in the Data stream.
                0x6646 -> if (depth == 0) dataStream?.let { d ->
                    val o = i32(b, p)
                    val cb = u16(d, o)
                    applyPap(a, d, o + 2, o + 2 + cb, 1)
                }
                0xD608 -> defTable(a, b, p, len)
                0xD605 -> a.tableBorders = Array(6) { brc80(b, p + it * 4) }
                0xD613 -> if (len >= 48) a.tableBorders = Array(6) { brc(b, p + it * 8) }
                0xD609 -> a.cellFill = IntArray(len / 2) { shd80(u16(b, p + it * 2)) }
                0xD612 -> a.cellFill = IntArray(len / 10) { shd(b, p + it * 10) }
                0xD620, 0xD62F -> setCellBorders(a, b, p, op == 0xD62F)
                0x9407 -> a.rowHeight = i16(b, p)
                0x5400, 0x548A -> a.tableJc = when (u16(b, p)) { 1 -> Align.CENTER; 2 -> Align.RIGHT; else -> Align.LEFT }
            }
        }
    }

    /** sprmTDefTable: cell edges, then a TC80 per cell (merge flags, vertical alignment, borders). */
    private fun defTable(a: Pap, b: ByteArray, p: Int, len: Int) {
        val n = u8(b, p)
        if (n <= 0 || n > 63) return
        a.cellEdges = IntArray(n + 1) { i16(b, p + 1 + it * 2) }
        val tc = p + 1 + (n + 1) * 2
        val count = ((p + len - tc) / 20).coerceIn(0, n)
        a.cellFlags = IntArray(n) { if (it < count) u16(b, tc + it * 20) else 0 }
        a.cellBorders = Array(n) { k ->
            if (k >= count) arrayOfNulls(4)
            else Array(4) { s -> brc80(b, tc + k * 20 + 4 + s * 4, keepNone = true) } // top, left, bottom, right
        }
    }

    /** sprmTSetBrc80/sprmTSetBrc: borders for a range of cells. */
    private fun setCellBorders(a: Pap, b: ByteArray, p: Int, wide: Boolean) {
        val first = u8(b, p); val lim = u8(b, p + 1); val sides = u8(b, p + 2)
        val line = if (wide) brc(b, p + 3) else brc80(b, p + 3, keepNone = true)
        val cells = a.cellBorders ?: return
        for (k in first until minOf(lim, cells.size)) {
            if (sides and 1 != 0) cells[k][0] = line
            if (sides and 2 != 0) cells[k][1] = line
            if (sides and 4 != 0) cells[k][2] = line
            if (sides and 8 != 0) cells[k][3] = line
        }
    }

    private fun colorRef(b: ByteArray, p: Int): Int? =
        if (u8(b, p + 3) == 0xFF) null else (0xFF shl 24) or (u8(b, p) shl 16) or (u8(b, p + 1) shl 8) or u8(b, p + 2)

    private fun shd80(v: Int): Int {
        val fore = ICO.getOrNull(v and 0x1F); val back = ICO.getOrNull((v shr 5) and 0x1F)
        return when ((v shr 10) and 0x3F) {
            0 -> if ((v shr 5) and 0x1F == 0) 0 else back ?: 0
            1 -> fore ?: 0
            else -> back ?: 0
        }
    }

    private fun shd(b: ByteArray, p: Int): Int = when (u16(b, p + 8)) {
        0 -> colorRef(b, p + 4) ?: 0
        1 -> colorRef(b, p) ?: 0xFF000000.toInt()
        else -> colorRef(b, p + 4) ?: 0
    }

    /** A Brc80: width in eighths of a point, line type, colour index. Null = not set. */
    private fun brc80(b: ByteArray, p: Int, keepNone: Boolean = false): BorderLine? {
        val raw = i32(b, p)
        if (raw == -1) return BorderLine(0f, 0) // explicitly none
        val type = u8(b, p + 1)
        if (type == 0) return if (keepNone) null else null
        val w = u8(b, p) / 8f
        return BorderLine(w.coerceAtLeast(0.25f), ICO.getOrNull(u8(b, p + 2))?.takeIf { u8(b, p + 2) != 0 } ?: 0xFF000000.toInt(), type == 3)
    }

    private fun brc(b: ByteArray, p: Int): BorderLine? {
        val type = u8(b, p + 5)
        if (type == 0) return null
        if (type == 0xFF) return BorderLine(0f, 0)
        return BorderLine((u8(b, p + 4) / 8f).coerceAtLeast(0.25f), colorRef(b, p) ?: 0xFF000000.toInt(), type == 3)
    }

    // ================================================================ styles, fonts, lists

    private class Style(val type: Int, val base: Int, val papx: ByteArray?, val chpx: ByteArray?)
    private var defaultFtc = 0
    private val styles = HashMap<Int, Style>()
    private val stylePap = HashMap<Int, Pap>()
    private val styleChp = HashMap<Int, Chp>()

    private fun readStyles() {
        val o = fc(1)
        if (lcb(1) <= 0) return
        val cbStshi = u16(tbl, o)
        val cstd = u16(tbl, o + 2)
        // The document's default font, used where no style names one.
        if (cbStshi >= 14) defaultFtc = u16(tbl, o + 2 + 12)
        val cbBase = u16(tbl, o + 4).takeIf { it in 10..64 } ?: 10
        var p = o + 2 + cbStshi
        val end = o + lcb(1)
        for (istd in 0 until cstd) {
            if (p + 2 > end) break
            val cb = u16(tbl, p)
            val s = p + 2
            p = s + cb
            if (cb == 0) continue
            val w1 = u16(tbl, s + 2)
            val type = w1 and 0xF
            val base = w1 ushr 4
            val cupx = u16(tbl, s + 4) and 0xF
            var q = s + cbBase
            val cch = u16(tbl, q)
            q += 2 + (cch + 1) * 2
            val upx = ArrayList<ByteArray>()
            for (k in 0 until cupx) {
                if (q + 2 > p) break
                val n = u16(tbl, q)
                upx += tbl.copyOfRange(q + 2, minOf(q + 2 + n, tbl.size))
                q += 2 + n + (n and 1)
            }
            styles[istd] = when (type) {
                1 -> Style(1, base, upx.getOrNull(0), upx.getOrNull(1))
                2 -> Style(2, base, null, upx.getOrNull(0))
                else -> Style(type, base, null, null)
            }
        }
    }

    private fun pap(istd: Int, depth: Int = 0): Pap {
        stylePap[istd]?.let { return it }
        val s = styles[istd]
        val a = if (s == null || depth > 10 || s.base == 0xFFF || s.base == istd) Pap() else pap(s.base, depth + 1).copy()
        s?.papx?.let { if (it.size >= 2) applyPap(a, it, 2, it.size) }
        a.istd = istd
        stylePap[istd] = a
        return a
    }

    private fun chp(istd: Int, depth: Int = 0): Chp {
        styleChp[istd]?.let { return it }
        val s = styles[istd]
        val c = if (s == null || depth > 10 || s.base == 0xFFF || s.base == istd) Chp().also { it.ftc = defaultFtc } else chp(s.base, depth + 1).copy()
        s?.chpx?.let { val base = c.copy(); applyChp(c, base, it, 0, it.size) }
        styleChp[istd] = c
        return c
    }

    private val fontFamilies = ArrayList<Int>()
    private val fontNames = ArrayList<String>()

    private fun readFonts() {
        var p = fc(15)
        if (lcb(15) <= 0) return
        val n = u16(tbl, p)
        p += 4
        for (k in 0 until n) {
            val cch = u8(tbl, p)
            val e = p + 1
            val ff = (u8(tbl, e) shr 4) and 7
            val sb = StringBuilder()
            var q = e + 39
            while (q + 1 < e + cch && u16(tbl, q) != 0) { sb.append(u16(tbl, q).toChar()); q += 2 }
            val name = sb.toString()
            fontNames += name
            fontFamilies += when {
                MONO_FONTS.any { name.contains(it, true) } -> Family.MONO
                SERIF_FONTS.any { name.contains(it, true) } -> Family.SERIF
                SANS_FONTS.any { name.contains(it, true) } -> Family.SANS
                ff == 1 -> Family.SERIF
                ff == 3 -> Family.MONO
                else -> Family.SANS
            }
            p = e + cch
        }
    }

    private class Lvl(val start: Int, val nfc: Int, val text: String, val papx: ByteArray?, val ftc: Int)
    private class Lst(val id: Int, val levels: Array<Lvl?>)
    private val lists = HashMap<Int, Lst>()
    private val lfos = ArrayList<Int>()
    private val counters = HashMap<Int, IntArray>()

    private fun readLists() {
        if (lcb(73) > 0) {
            var p = fc(73)
            val n = i16(tbl, p)
            p += 2
            val ids = IntArray(maxOf(n, 0)); val simple = BooleanArray(maxOf(n, 0))
            for (k in 0 until n) {
                ids[k] = i32(tbl, p + k * 28)
                simple[k] = u8(tbl, p + k * 28 + 26) and 1 != 0
            }
            p += n * 28
            for (k in 0 until n) {
                val levels = arrayOfNulls<Lvl>(9)
                for (l in 0 until if (simple[k]) 1 else 9) {
                    val start = i32(tbl, p)
                    val nfc = u8(tbl, p + 4)
                    val cbChpx = u8(tbl, p + 24)
                    val cbPapx = u8(tbl, p + 25)
                    p += 28
                    val papx = tbl.copyOfRange(p, minOf(p + cbPapx, tbl.size))
                    p += cbPapx
                    var ftc = -1
                    sprms(tbl, p, p + cbChpx) { op, q, _ -> if (op == 0x4A4F) ftc = u16(tbl, q) }
                    p += cbChpx
                    val cch = u16(tbl, p)
                    val sb = StringBuilder()
                    for (c in 0 until cch) sb.append(u16(tbl, p + 2 + c * 2).toChar())
                    p += 2 + cch * 2
                    levels[l] = Lvl(start, nfc, sb.toString(), papx, ftc)
                }
                lists[ids[k]] = Lst(ids[k], levels)
            }
        }
        if (lcb(74) > 0) {
            val p = fc(74)
            val n = i32(tbl, p)
            for (k in 0 until n.coerceIn(0, 32767)) lfos += i32(tbl, p + 4 + k * 16)
        }
    }

    private fun listLevel(ilfo: Int, ilvl: Int): Pair<Lst, Lvl>? {
        val lst = lists[lfos.getOrNull(ilfo - 1) ?: return null] ?: return null
        val lvl = lst.levels.getOrNull(ilvl) ?: lst.levels[0] ?: return null
        return lst to lvl
    }

    private fun nextLabel(lst: Lst, lvl: Lvl, ilvl: Int): String? {
        val c = counters.getOrPut(lst.id) { IntArray(9) { -1 } }
        c[ilvl] = if (c[ilvl] < 0) lvl.start else c[ilvl] + 1
        for (k in ilvl + 1 until 9) c[k] = -1
        if (lvl.nfc == 255) return null
        if (lvl.nfc == 23) return ListLabels.bullet(lvl.text, fontNames.getOrNull(lvl.ftc))
        val sb = StringBuilder()
        for (ch in lvl.text) {
            if (ch.code < 9) {
                val k = ch.code
                val n = if (c[k] < 0) (lst.levels[k]?.start ?: 1) else c[k]
                sb.append(number(n, lst.levels[k]?.nfc ?: 0))
            } else sb.append(ch)
        }
        return sb.toString()
    }

    private fun number(n: Int, nfc: Int): String = when (nfc) {
        1 -> ListLabels.roman(n)
        2 -> ListLabels.roman(n).lowercase()
        3 -> ListLabels.letters(n, ('A'..'Z').joinToString(""))
        4 -> ListLabels.letters(n, ('a'..'z').joinToString(""))
        5 -> "$n."
        22 -> if (n < 10) "0$n" else n.toString()
        else -> n.toString()
    }

    // ================================================================ sections

    private class Section(val cpEnd: Int, val setup: PageSetup, val startsNewPage: Boolean)
    private val sections = ArrayList<Section>()

    private fun readSections() {
        val o = fc(6)
        val n = (lcb(6) - 4) / 16
        for (k in 0 until maxOf(n, 0)) {
            val cpEnd = i32(tbl, o + (k + 1) * 4)
            val sed = o + (n + 1) * 4 + k * 12
            val fcSepx = i32(tbl, sed + 2)
            // Word's defaults: US Letter with 1.25" side and 1" top/bottom margins.
            var w = 12240; var h = 15840; var l = 1800; var r = 1800; var t = 1440; var b = 1440; var bkc = 2
            if (fcSepx in 0 until wd.size - 2) {
                val cb = i16(wd, fcSepx)
                sprms(wd, fcSepx + 2, fcSepx + 2 + cb) { op, p, _ ->
                    when (op) {
                        0xB01F -> w = u16(wd, p); 0xB020 -> h = u16(wd, p)
                        0xB021 -> l = u16(wd, p); 0xB022 -> r = u16(wd, p)
                        0x9023 -> t = kotlin.math.abs(i16(wd, p)); 0x9024 -> b = kotlin.math.abs(i16(wd, p))
                        0x3009 -> bkc = u8(wd, p)
                    }
                }
            }
            sections += Section(cpEnd, PageSetup.of(w / 15f, h / 15f, t / 15f, b / 15f, l / 15f, r / 15f), bkc != 0)
        }
    }

    // ================================================================ entry

    /** Reads the whole document. */
    fun read(): List<Block> {
        readFib()
        readText()
        readFkps()
        readStyles()
        readFonts()
        readLists()
        readSections()
        val out = ArrayList<Block>()
        val main = minOf(ccpText, text.size)
        readStory(0, main, out, footnotes = false)
        if (ccpFtn > 0 && main < text.size) readStory(main, text.size, out, footnotes = true)
        // The last section's setup applies to the end (and to notes appended after it).
        out += SectionEnd(sections.lastOrNull()?.setup ?: PageSetup.A4, false)
        return out
    }

    private var noteNumber = 0
    private var noteRefs = 0

    /** Reads paragraphs from [from] until [to], turning table rows into [Table] blocks. */
    private fun readStory(from: Int, to: Int, out: MutableList<Block>, footnotes: Boolean) {
        var rows = ArrayList<TRow>()
        var rowCells = ArrayList<List<Block>>()
        var cell = ArrayList<Block>()
        var rowPaps = ArrayList<Pap>()
        var lastTablePap: Pap? = null
        fun flushTable() {
            if (rowCells.isNotEmpty() || cell.isNotEmpty()) {
                // A row without its end mark (a damaged file): keep the text.
                rowCells.forEach { out.addAll(it) }
                out.addAll(cell)
                rowCells = ArrayList(); cell = ArrayList()
            }
            if (rows.isNotEmpty()) out += buildTable(rows, rowPaps)
            rows = ArrayList(); rowPaps = ArrayList()
            lastTablePap = null
        }
        var sectionIdx = sections.indexOfFirst { it.cpEnd > from }.coerceAtLeast(0)
        var cp = from
        while (cp < to) {
            var end = cp
            while (end < to && text[end] != '\r' && text[end] != '\u0007') {
                // A section break is also a paragraph end.
                if (text[end] == '\u000C' && sections.any { it.cpEnd == end + 1 }) break
                end++
            }
            val markCp = minOf(end, to - 1)
            val pap = paragraphPap(markCp)
            val sectionEnd = !footnotes && end < to && text[end] == '\u000C'
            if (pap.inTable && pap.itap >= 1) {
                if (pap.ttp && pap.itap == 1) {
                    // Row end: its properties describe the cells collected so far.
                    rows += TRow(rowCells.map { TCell(it, 1, 0, 0, null, null, null, null, 0) }, 0f, false, 0)
                    rowPaps += pap
                    rowCells = ArrayList()
                    lastTablePap = pap
                } else if (!(pap.innerTtp || (pap.ttp && pap.itap > 1))) {
                    paragraph(cp, end, pap, cell, footnotes)
                    if (end < to && text[end] == '\u0007' && pap.itap == 1) { rowCells += cell; cell = ArrayList() }
                }
            } else {
                if (lastTablePap != null || rowCells.isNotEmpty()) flushTable()
                paragraph(cp, end, pap, out, footnotes)
            }
            if (sectionEnd) {
                val s = sections.getOrNull(sectionIdx)
                val next = sections.getOrNull(sectionIdx + 1)
                if (s != null) out += SectionEnd(s.setup, next?.startsNewPage ?: true)
                sectionIdx++
            }
            cp = end + 1
        }
        flushTable()
    }

    /** Paragraph properties for the paragraph whose mark is at [markCp]: style, list level, then direct. */
    private fun paragraphPap(markCp: Int): Pap {
        val run = if (markCp in fcs.indices) find(papx, fcs[markCp]) else null
        val g = run?.grpprl
        val istd = if (g != null && g.size >= 2) u16(g, 0) else 0
        val direct = pap(istd).copy()
        if (g != null && g.size > 2) applyPap(direct, g, 2, g.size)
        if (direct.ilfo <= 0) return direct
        // List indents sit between the style and the paragraph's own properties.
        val (_, lvl) = listLevel(direct.ilfo, direct.ilvl) ?: return direct
        val a = pap(istd).copy()
        lvl.papx?.let { applyPap(a, it, 0, it.size) }
        if (g != null && g.size > 2) applyPap(a, g, 2, g.size)
        a.ilfo = direct.ilfo; a.ilvl = direct.ilvl
        a.istd = istd
        return a
    }

    // ================================================================ paragraphs

    private inner class Builder(val pap: Pap, val sink: MutableList<Block>) {
        val sb = SpannableStringBuilder()
        val segs = ArrayList<FloatArray>()
        var parts = 0
        var label: String? = null
        var markSize = 0f

        fun append(s: String, c: Chp) {
            if (s.isEmpty()) return
            var t = s
            if (c.caps || c.smallCaps) t = t.uppercase()
            val start = sb.length
            sb.append(t)
            val end = sb.length
            if (c.bold || c.italic) sb.setSpan(StyleSpan(if (c.bold && c.italic) Typeface.BOLD_ITALIC else if (c.bold) Typeface.BOLD else Typeface.ITALIC), start, end, X)
            if (c.underline) sb.setSpan(UnderlineSpan(), start, end, X)
            if (c.strike) sb.setSpan(StrikethroughSpan(), start, end, X)
            c.color?.let { if (it != 0xFF000000.toInt()) sb.setSpan(ForegroundColorSpan(it), start, end, X) }
            c.highlight?.let { sb.setSpan(BackgroundColorSpan(it), start, end, X) }
            when (c.vert) {
                1 -> { sb.setSpan(SuperscriptSpan(), start, end, X); sb.setSpan(RelativeSizeSpan(0.65f), start, end, X) }
                2 -> { sb.setSpan(SubscriptSpan(), start, end, X); sb.setSpan(RelativeSizeSpan(0.65f), start, end, X) }
            }
            var size = c.hps / 2f
            if (c.smallCaps && !c.caps) size *= 0.8f
            segs += floatArrayOf(start.toFloat(), end.toFloat(), size, (fontFamilies.getOrNull(c.ftc) ?: Family.SANS).toFloat())
        }

        fun emit(final: Boolean) {
            if (sb.isEmpty() && !final) return
            val first = parts == 0
            val base = segs.firstOrNull()
            val sizePt = base?.get(2) ?: markSize.takeIf { it > 0f } ?: 10f
            val family = base?.get(3)?.toInt() ?: Family.SANS
            for (s in segs) {
                val a = s[0].toInt(); val b = s[1].toInt()
                if (s[2] != sizePt) sb.setSpan(RelativeSizeSpan(s[2] / sizePt), a, b, X)
                val f = s[3].toInt()
                if (f != family) sb.setSpan(TypefaceSpan(FAMILY_NAMES[f]), a, b, X)
            }
            val line = pap.line.toFloat()
            val mult = when {
                pap.lineMult -> line / 240f
                line >= 0f -> maxOf(1f, line / (sizePt * 20f * 1.17f))
                else -> -line / (sizePt * 20f * 1.17f)
            }.coerceIn(0.7f, 3f)
            sink += Para(
                text = SpannableStringBuilder(sb),
                align = pap.jc,
                indLeft = pap.left / 15f,
                indRight = pap.right / 15f,
                firstLine = if (first) pap.first / 15f else 0f,
                before = if (!first) 0f else if (pap.beforeAuto) AUTO_SPACING else pap.before / 15f,
                after = if (!final) 0f else if (pap.afterAuto) AUTO_SPACING else pap.after / 15f,
                lineMult = mult,
                sizePt = sizePt,
                family = family,
                label = if (first) label else null,
                shading = pap.shading,
                borderTop = pap.borderTop?.takeIf { it.widthPt > 0f },
                borderBottom = pap.borderBottom?.takeIf { it.widthPt > 0f },
                styleId = pap.istd.toString(),
                contextual = pap.contextual,
            )
            parts++
            sb.clear(); sb.clearSpans(); segs.clear()
        }
    }

    /** A character's formatting: paragraph style, then its character style, then its own. */
    private fun charProps(cp: Int, styleChp: Chp): Chp {
        val g = (if (cp in fcs.indices) find(chpx, fcs[cp]) else null)?.grpprl
        var base = styleChp
        if (g != null) {
            var cistd = -1
            sprms(g, 0, g.size) { op, p, _ -> if (op == 0x4A30) cistd = u16(g, p) }
            val cs = styles[cistd]
            if (cs != null && cs.type == 2 && cs.chpx != null) base = styleChp.copy().also { applyChp(it, styleChp, cs.chpx, 0, cs.chpx.size) }
        }
        val c = base.copy()
        c.special = false; c.picLocation = -1
        if (g != null) applyChp(c, base, g, 0, g.size)
        return c
    }

    private val fields = ArrayList<Boolean>()

    private fun paragraph(start: Int, end: Int, pap: Pap, sink: MutableList<Block>, footnote: Boolean) {
        val b = Builder(pap, sink)
        if (pap.pageBreakBefore) sink += PageBreak
        val styleChp = chp(pap.istd)
        b.markSize = (if (end in text.indices) charProps(end, styleChp) else styleChp).hps / 2f
        if (pap.ilfo > 0) listLevel(pap.ilfo, pap.ilvl)?.let { (lst, lvl) -> b.label = nextLabel(lst, lvl, pap.ilvl)?.ifEmpty { null } }
        val run = StringBuilder()
        var runChp: Chp? = null
        var runFc = -1
        var runEnd = -1
        fun flush() {
            runChp?.let { if (run.isNotEmpty()) b.append(run.toString(), it) }
            run.setLength(0)
        }
        for (cp in start until end) {
            val ch = text[cp]
            val f = fcs[cp]
            // Formatting only changes at run boundaries: look it up again only when leaving one.
            if (runChp == null || f < runFc || f >= runEnd || ch.code < 0x20) {
                val r = find(chpx, f)
                val c = charProps(cp, styleChp)
                if (runChp == null || ch.code < 0x20 || !sameLook(runChp, c)) { flush(); runChp = c }
                runFc = r?.fcStart ?: f; runEnd = r?.fcEnd ?: (f + 1)
            }
            val c = runChp!!
            when (ch.code) {
                0x13 -> { flush(); fields += true; continue }
                0x14 -> { flush(); if (fields.isNotEmpty()) fields[fields.size - 1] = false; continue }
                0x15 -> { flush(); if (fields.isNotEmpty()) fields.removeAt(fields.size - 1); continue }
            }
            if (fields.any { it } || c.vanish || c.deleted) continue
            when (ch.code) {
                0x01 -> if (c.special && c.picLocation >= 0) {
                    flush()
                    picture(c.picLocation, pap.jc)?.let { img -> b.emit(final = false); sink += img }
                }
                0x02 -> if (c.special) {
                    flush()
                    val n = if (footnote) ++noteNumber else ++noteRefs
                    b.append(n.toString(), c.copy().also { it.vert = 1 })
                    if (footnote) b.append(" ", c)
                }
                0x0B -> run.append('\n')
                0x09 -> run.append("  ")
                0x0C -> { flush(); b.emit(final = false); sink += PageBreak }
                0x0E -> run.append('\n')
                0x1E -> run.append('‑')
                0x1F, 0x08, 0x05, 0x03, 0x04 -> {}
                else -> if (ch.code >= 0x20) run.append(ch)
            }
        }
        flush()
        b.emit(final = true)
    }

    private fun sameLook(a: Chp, b: Chp) = a.bold == b.bold && a.italic == b.italic && a.strike == b.strike &&
        a.caps == b.caps && a.smallCaps == b.smallCaps && a.vanish == b.vanish && a.deleted == b.deleted &&
        a.underline == b.underline && a.vert == b.vert && a.hps == b.hps && a.color == b.color &&
        a.highlight == b.highlight && a.ftc == b.ftc && !a.special && !b.special

    // ================================================================ tables

    private fun buildTable(rows: List<TRow>, paps: List<Pap>): Table {
        // The grid: every cell edge used by any row.
        val xs = sortedSetOf<Int>()
        for (p in paps) p.cellEdges?.forEach { xs += it }
        if (xs.size < 2) {
            val n = rows.maxOf { it.cells.size }.coerceAtLeast(1)
            for (k in 0..n) xs += k * 2000
        }
        val grid = xs.toIntArray()
        val outRows = ArrayList<TRow>()
        for ((r, row) in rows.withIndex()) {
            val p = paps[r]
            val edges = p.cellEdges ?: IntArray(row.cells.size + 1) { grid[minOf(it, grid.size - 1)] }
            val cells = ArrayList<TCell>()
            var gridBefore = grid.indexOf(edges[0]).coerceAtLeast(0)
            for ((k, c) in row.cells.withIndex()) {
                if (k + 1 >= edges.size) break
                val flags = p.cellFlags?.getOrNull(k) ?: 0
                val horz = flags and 3
                val a = grid.indexOf(edges[k]).coerceAtLeast(0)
                val b = grid.indexOf(edges[k + 1]).coerceAtLeast(a + 1)
                if (horz >= 2 && cells.isNotEmpty()) {
                    // Merged into the cell on its left: widen that one.
                    val prev = cells.removeAt(cells.size - 1)
                    cells += TCell(prev.blocks, prev.gridSpan + (b - a), prev.vMerge, prev.fill, prev.top, prev.left, prev.bottom, prev.right, prev.vAlign)
                    continue
                }
                val vert = when ((flags shr 5) and 3) { 3 -> 1; 1 -> 2; else -> 0 }
                val vAlign = (flags shr 7) and 3
                val br = p.cellBorders?.getOrNull(k)
                cells += TCell(c.blocks, b - a, vert, p.cellFill?.getOrNull(k) ?: 0, br?.get(0), br?.get(1), br?.get(2), br?.get(3), vAlign.coerceIn(0, 2))
                if (k == 0) gridBefore = a
            }
            val h = p.rowHeight
            outRows += TRow(cells, kotlin.math.abs(h) / 15f, h < 0, gridBefore)
        }
        val widths = FloatArray(grid.size - 1) { (grid[it + 1] - grid[it]) / 15f }
        val tb = paps.firstNotNullOfOrNull { it.tableBorders }
        val borders = tb?.let { TableBorders(it[0], it[1], it[2], it[3], it[4], it[5]) }
        val first = paps.firstOrNull()
        return Table(widths, outRows, first?.tableJc ?: Align.LEFT, (grid.firstOrNull() ?: 0) / 15f, borders)
    }

    // ================================================================ pictures

    /** An inline picture: its size from the picture header, its bytes found later by [decodeImage]. */
    private fun picture(loc: Int, jc: Int): ImageBlock? {
        val d = dataStream ?: return null
        if (loc !in 0 until d.size - 68) return null
        val dxa = i16(d, loc + 28); val dya = i16(d, loc + 30)
        val mx = u16(d, loc + 32).takeIf { it > 0 } ?: 1000
        val my = u16(d, loc + 34).takeIf { it > 0 } ?: 1000
        val w = dxa * mx / 1000f / 15f
        val h = dya * my / 1000f / 15f
        if (w <= 1f || h <= 1f) return null
        return ImageBlock(loc.toString(), w, h, jc)
    }

    /** Decodes the picture stored at [part] (an offset in the Data stream), about [width] px wide. */
    fun decodeImage(part: String, width: Int): Bitmap? {
        val d = dataStream ?: return null
        val loc = part.toIntOrNull() ?: return null
        val lcb = i32(d, loc)
        val cbHeader = u16(d, loc + 4)
        var p = loc + cbHeader
        if (i16(d, loc + 6) == 0x66) p += 1 + u8(d, p)
        val bytes = findBlip(d, p, minOf(loc + lcb, d.size), 0) ?: return null
        return decodeSampled(bytes.first, bytes.second, width)
    }

    /** Walks OfficeArt records for the first bitmap picture: (data, offset of the image bytes). */
    private fun findBlip(d: ByteArray, start: Int, end: Int, depth: Int): Pair<ByteArray, Int>? {
        var p = start
        while (p + 8 <= end && depth < 8) {
            val verInst = u16(d, p)
            val type = u16(d, p + 2)
            val len = i32(d, p + 4)
            val body = p + 8
            if (len < 0 || body + len > d.size) return null
            val inst = verInst ushr 4
            when {
                verInst and 0xF == 0xF -> findBlip(d, body, body + len, depth + 1)?.let { return it }
                type == 0xF007 -> { // FBSE with the picture inside
                    val cbName = u8(d, body + 33)
                    findBlip(d, body + 36 + cbName, body + len, depth + 1)?.let { return it }
                }
                type in 0xF01D..0xF01F || type == 0xF029 || type == 0xF02A -> {
                    val uids = if (inst and 1 != 0) 32 else 16
                    val at = body + uids + 1
                    if (type == 0xF01F) return dibToBmp(d, at, body + len)?.let { it to 0 }
                    return d to at
                }
            }
            p = body + len
        }
        return null
    }

    /** A DIB has no file header; BitmapFactory needs one. */
    private fun dibToBmp(d: ByteArray, at: Int, end: Int): ByteArray? {
        val n = end - at
        if (n <= 40) return null
        val headerSize = i32(d, at)
        val bpp = u16(d, at + 14)
        val colors = i32(d, at + 32).let { if (it == 0 && bpp <= 8) 1 shl bpp else it }
        val out = ByteArray(14 + n)
        out[0] = 'B'.code.toByte(); out[1] = 'M'.code.toByte()
        fun put(p: Int, v: Int) { for (k in 0 until 4) out[p + k] = (v ushr (8 * k)).toByte() }
        put(2, out.size)
        put(10, 14 + headerSize + colors * 4)
        System.arraycopy(d, at, out, 14, n)
        return out
    }

    private fun decodeSampled(d: ByteArray, at: Int, width: Int): Bitmap? {
        val len = d.size - at
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(d, at, len, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= width || o.outWidth.toLong() * o.outHeight / (sample.toLong() * sample) > 4_000_000L) sample *= 2
        return BitmapFactory.decodeByteArray(d, at, len, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private companion object {
        const val X = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        const val AUTO_SPACING = 280f / 15f
        val FAMILY_NAMES = arrayOf("sans-serif", "serif", "monospace")
        val MONO_FONTS = listOf("Courier", "Consolas", "Lucida Console", "Mono")
        val SERIF_FONTS = listOf("Times", "Cambria", "Georgia", "Garamond", "Book Antiqua", "Palatino", "Serif")
        val SANS_FONTS = listOf("Arial", "Calibri", "Helvetica", "Verdana", "Tahoma", "Segoe", "Sans")
        /** Word's 17 indexed colours (ico). */
        val ICO = intArrayOf(
            0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF0000FF.toInt(), 0xFF00FFFF.toInt(), 0xFF00FF00.toInt(),
            0xFFFF00FF.toInt(), 0xFFFF0000.toInt(), 0xFFFFFF00.toInt(), 0xFFFFFFFF.toInt(), 0xFF000080.toInt(),
            0xFF008080.toInt(), 0xFF008000.toInt(), 0xFF800080.toInt(), 0xFF800000.toInt(), 0xFF808000.toInt(),
            0xFF808080.toInt(), 0xFFC0C0C0.toInt(),
        )
        /** Windows-1252, which 8-bit pieces of text are stored in. */
        val CP1252 = CharArray(256) { i ->
            if (i in 0x80..0x9F) String(byteArrayOf(i.toByte()), charset("windows-1252")).firstOrNull() ?: i.toChar()
            else i.toChar()
        }
    }
}
