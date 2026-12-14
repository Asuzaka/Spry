package app.spry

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
import android.util.Xml
import org.xmlpull.v1.XmlPullParser

/**
 * Reads .docx into [Block]s for reflowed reading: styles with inheritance, direct formatting,
 * numbered and bulleted lists, tables (borders, shading, merged cells), images, text boxes,
 * footnotes and endnotes, fields (their shown result), tracked changes (as accepted) and equations
 * (as plain text). Headers, footers and comments are left out. Runs on the worker thread.
 */
class DocxReader(private val zip: ZipReader) {

    // ---------------------------------------------------------------- properties

    private class RP {
        var b: Boolean? = null; var i: Boolean? = null; var u: Boolean? = null; var strike: Boolean? = null
        var size: Float? = null; var color: Int? = null; var colorAuto = false
        var highlight: Int? = null; var shd: Int? = null
        var vert: Int? = null; var caps: Boolean? = null; var smallCaps: Boolean? = null; var vanish: Boolean? = null
        var family: Int? = null; var rStyle: String? = null

        fun apply(o: RP?): RP {
            if (o == null) return this
            o.b?.let { b = it }; o.i?.let { i = it }; o.u?.let { u = it }; o.strike?.let { strike = it }
            o.size?.let { size = it }
            if (o.color != null || o.colorAuto) { color = o.color; colorAuto = o.colorAuto }
            o.highlight?.let { highlight = it }; o.shd?.let { shd = it }
            o.vert?.let { vert = it }; o.caps?.let { caps = it }; o.smallCaps?.let { smallCaps = it }
            o.vanish?.let { vanish = it }; o.family?.let { family = it }
            return this
        }

        fun copy() = RP().apply(this)
    }

    private class PP {
        var styleId: String? = null
        var jc: Int? = null; var indL: Float? = null; var indR: Float? = null; var first: Float? = null
        var before: Float? = null; var after: Float? = null; var beforeAuto: Boolean? = null; var afterAuto: Boolean? = null
        var line: Float? = null; var lineRule: String? = null
        var numId: Int? = null; var ilvl: Int? = null
        var shd: Int? = null; var bTop: BorderLine? = null; var bBottom: BorderLine? = null
        var pageBreakBefore: Boolean? = null; var contextual: Boolean? = null
        var markSize: Float? = null
        var sectionBreak = false
        /** Page setup of the section this paragraph ends, if it ends one. */
        var section: PageSetup? = null

        fun apply(o: PP?): PP {
            if (o == null) return this
            o.jc?.let { jc = it }; o.indL?.let { indL = it }; o.indR?.let { indR = it }; o.first?.let { first = it }
            o.before?.let { before = it }; o.after?.let { after = it }
            o.beforeAuto?.let { beforeAuto = it }; o.afterAuto?.let { afterAuto = it }
            o.line?.let { line = it }; o.lineRule?.let { lineRule = it }
            o.numId?.let { numId = it }; o.ilvl?.let { ilvl = it }
            o.shd?.let { shd = it }; o.bTop?.let { bTop = it }; o.bBottom?.let { bBottom = it }
            o.pageBreakBefore?.let { pageBreakBefore = it }; o.contextual?.let { contextual = it }
            o.markSize?.let { markSize = it }
            return this
        }
    }

    private class Style(val id: String, val type: String, val basedOn: String?, val pp: PP, val rp: RP, val borders: TableBorders?)

    private class Lvl(val start: Int, val fmt: String, val text: String, val ind: PP?, val legal: Boolean, val bulletFont: String?)

    // ---------------------------------------------------------------- state

    private val styles = HashMap<String, Style>()
    private var defaultPara: String? = null
    private var defaultTable: String? = null
    private var docRP = RP()
    private var docPP = PP()
    private val resolvedPP = HashMap<String, PP>()
    private val resolvedRP = HashMap<String, RP>()

    private val abstracts = HashMap<Int, Array<Lvl?>>()
    private val nums = HashMap<Int, Pair<Int, Map<Int, Int>>>()
    private val counters = HashMap<Int, IntArray>()
    private val numsStarted = HashSet<Int>()

    private var rels: Map<String, String> = emptyMap()
    private var majorFont = "Calibri Light"
    private var minorFont = "Calibri"

    /** Complex fields: true while in the instruction part (hidden), false in the shown result. */
    private val fields = ArrayList<Boolean>()
    private val noteNumbers = LinkedHashMap<String, Int>()
    /** Paragraph properties of the table styles around the paragraph being read (innermost last). */
    private val tablePP = ArrayList<PP?>()
    private var currentNote = 0

    // ---------------------------------------------------------------- entry

    /** Streams the document's blocks; stops when [emit] returns false. */
    fun read(emit: (FlowChunk) -> Boolean) {
        val main = mainPart()
        val dir = main.substringBeforeLast('/', "")
        rels = readRels("$dir/_rels/${main.substringAfterLast('/')}.rels", dir)
        readTheme()
        readStyles()
        readNumbering()

        val out = ArrayList<Block>()
        var firstSent = false
        var stopped = false
        val sink: (Block) -> Unit = { b ->
            if (!stopped) {
                out += b
                if (out.size >= (if (firstSent) 400 else 40)) {
                    firstSent = true
                    if (!emit(FlowChunk(ArrayList(out), false))) stopped = true
                    out.clear()
                }
            }
        }
        parse(main) { p ->
            while (!stopped && p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.local == "body") {
                    parseBlocks(p, sink)
                    break
                }
            }
        } ?: throw IllegalStateException("No word/document.xml")
        if (stopped) return
        if (noteNumbers.isNotEmpty()) readNotes(sink)
        emit(FlowChunk(out, true))
    }

    // ---------------------------------------------------------------- parts

    /** The main document part, from the package relationships (almost always word/document.xml). */
    private fun mainPart(): String {
        var found: String? = null
        parse("_rels/.rels") { p ->
            while (found == null && p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.local == "Relationship" &&
                    p.attr("Type")?.endsWith("/officeDocument") == true) {
                    found = p.attr("Target")?.let { resolve("", it) }
                }
            }
        }
        return found?.takeIf { zip.has(it) } ?: "word/document.xml"
    }

    private fun readRels(name: String, base: String): Map<String, String> {
        val out = HashMap<String, String>()
        parse(name) { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.local == "Relationship") {
                    val id = p.attr("Id") ?: continue
                    val target = p.attr("Target") ?: continue
                    if (p.attr("TargetMode") == "External") continue
                    out[id] = resolve(base, target)
                }
            }
        }
        return out
    }

    private fun resolve(base: String, target: String): String {
        if (target.startsWith("/")) return target.substring(1)
        val parts = ArrayList(base.split('/').filter { it.isNotEmpty() })
        for (seg in target.split('/')) when (seg) {
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            ".", "" -> {}
            else -> parts += seg
        }
        return parts.joinToString("/")
    }

    private fun readTheme() {
        var section = ""
        parse("word/theme/theme1.xml") { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local) {
                    "majorFont", "minorFont" -> section = p.local
                    "latin" -> p.attr("typeface")?.takeIf { it.isNotEmpty() }?.let {
                        if (section == "majorFont") majorFont = it else if (section == "minorFont") minorFont = it
                        section = ""
                    }
                }
            }
        }
    }

    private fun readStyles() {
        parse("word/styles.xml") { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local) {
                    "rPrDefault" -> readUntil(p) { if (p.local == "rPr") docRP = readRPr(p) }
                    "pPrDefault" -> readUntil(p) { if (p.local == "pPr") docPP = readPPr(p) }
                    "style" -> readStyle(p)
                }
            }
        }
        if (docRP.size == null) docRP.size = 10f // Word's built-in default when styles.xml says nothing
    }

    private fun readStyle(p: XmlPullParser) {
        val type = p.attr("type") ?: "paragraph"
        val id = p.attr("styleId") ?: run { skip(p); return }
        val isDefault = p.attr("default").isTrue()
        var basedOn: String? = null
        var pp = PP()
        var rp = RP()
        var borders: TableBorders? = null
        readUntil(p) {
            when (p.local) {
                "basedOn" -> basedOn = p.attr("val")
                "pPr" -> pp = readPPr(p)
                "rPr" -> rp = readRPr(p)
                "tblPr" -> readUntil(p) { if (p.local == "tblBorders") borders = readTableBorders(p) else skip(p) }
                "tblStylePr", "trPr", "tcPr" -> skip(p)
                else -> skip(p)
            }
        }
        styles[id] = Style(id, type, basedOn, pp, rp, borders)
        if (isDefault && type == "paragraph") defaultPara = id
        if (isDefault && type == "table") defaultTable = id
    }

    private fun stylePP(id: String?, depth: Int = 0): PP? {
        if (id == null || depth > 20) return null
        resolvedPP[id]?.let { return it }
        val s = styles[id] ?: return null
        val pp = PP().apply(stylePP(s.basedOn, depth + 1)).apply(s.pp)
        resolvedPP[id] = pp
        return pp
    }

    private fun styleRP(id: String?, depth: Int = 0): RP? {
        if (id == null || depth > 20) return null
        resolvedRP[id]?.let { return it }
        val s = styles[id] ?: return null
        val rp = RP().apply(styleRP(s.basedOn, depth + 1)).apply(s.rp)
        resolvedRP[id] = rp
        return rp
    }

    private fun tableStyleBorders(id: String?, depth: Int = 0): TableBorders? {
        if (id == null || depth > 20) return null
        val s = styles[id] ?: return null
        return s.borders ?: tableStyleBorders(s.basedOn, depth + 1)
    }

    private fun readNumbering() {
        parse("word/numbering.xml") { p ->
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType != XmlPullParser.START_TAG) continue
                when (p.local) {
                    "abstractNum" -> {
                        val id = p.attr("abstractNumId")?.toIntOrNull() ?: continue
                        val lvls = arrayOfNulls<Lvl>(9)
                        readUntil(p) {
                            if (p.local == "lvl") {
                                val ilvl = p.attr("ilvl")?.toIntOrNull() ?: 0
                                var start = 1; var fmt = "decimal"; var text = ""; var ind: PP? = null
                                var legal = false; var font: String? = null
                                readUntil(p) {
                                    when (p.local) {
                                        "start" -> start = p.attr("val")?.toIntOrNull() ?: 1
                                        "numFmt" -> fmt = p.attr("val") ?: "decimal"
                                        "lvlText" -> text = p.attr("val") ?: ""
                                        "isLgl" -> legal = true
                                        "pPr" -> ind = readPPr(p)
                                        "rPr" -> readUntil(p) { if (p.local == "rFonts") font = p.attr("ascii") ?: p.attr("hAnsi"); skip(p) }
                                        else -> skip(p)
                                    }
                                }
                                if (ilvl in 0..8) lvls[ilvl] = Lvl(start, fmt, text, ind, legal, font)
                            } else skip(p)
                        }
                        abstracts[id] = lvls
                    }
                    "num" -> {
                        val id = p.attr("numId")?.toIntOrNull() ?: continue
                        var abs = -1
                        val overrides = HashMap<Int, Int>()
                        readUntil(p) {
                            when (p.local) {
                                "abstractNumId" -> abs = p.attr("val")?.toIntOrNull() ?: -1
                                "lvlOverride" -> {
                                    val l = p.attr("ilvl")?.toIntOrNull() ?: 0
                                    readUntil(p) { if (p.local == "startOverride") p.attr("val")?.toIntOrNull()?.let { overrides[l] = it }; skip(p) }
                                }
                                else -> skip(p)
                            }
                        }
                        if (abs >= 0) nums[id] = abs to overrides
                    }
                }
            }
        }
    }

    /** Advances the list counter and returns (label, level). */
    private fun nextLabel(numId: Int, ilvl: Int): Pair<String, Lvl>? {
        val (absId, overrides) = nums[numId] ?: return null
        val lvls = abstracts[absId] ?: return null
        val lvl = lvls.getOrNull(ilvl) ?: return null
        val c = counters.getOrPut(absId) { IntArray(9) { Int.MIN_VALUE } }
        if (numsStarted.add(numId)) overrides.forEach { (l, s) -> if (l in 0..8) c[l] = s - 1 }
        c[ilvl] = if (c[ilvl] == Int.MIN_VALUE) lvl.start else c[ilvl] + 1
        for (d in ilvl + 1 until 9) c[d] = Int.MIN_VALUE
        if (lvl.fmt == "bullet") return bullet(lvl.text, lvl.bulletFont) to lvl
        if (lvl.fmt == "none") return "" to lvl
        val sb = StringBuilder()
        var k = 0
        val t = lvl.text
        while (k < t.length) {
            val ch = t[k]
            if (ch == '%' && k + 1 < t.length && t[k + 1] in '1'..'9') {
                val l = t[k + 1] - '1'
                val ll = lvls.getOrNull(l)
                val v = if (c[l] == Int.MIN_VALUE) (ll?.start ?: 1) else c[l]
                sb.append(formatNumber(v, if (lvl.legal) "decimal" else ll?.fmt ?: "decimal"))
                k += 2
            } else {
                sb.append(ch); k++
            }
        }
        return sb.toString() to lvl
    }

    private fun bullet(text: String, font: String?): String {
        if (text.isEmpty()) return "•"
        val ch = text[0]
        if (ch == 'o' && font?.contains("Courier", true) == true) return "◦"
        if (ch.code in 0xF000..0xF0FF || font?.let { it.contains("Symbol", true) || it.contains("Wingdings", true) } == true) {
            return when (ch.code and 0xFF) {
                0xA7 -> "▪"; 0xD8 -> "➢"; 0xFC -> "✓"; 0x76 -> "❖"; 0x6E -> "■"; 0x71 -> "❑"; 0xA8 -> "□"
                0x2D -> "–"; 0x6F -> "◦"
                else -> "•"
            }
        }
        return text
    }

    private fun formatNumber(n: Int, fmt: String): String = when (fmt) {
        "decimalZero" -> if (n < 10) "0$n" else n.toString()
        "upperRoman" -> roman(n)
        "lowerRoman" -> roman(n).lowercase()
        "upperLetter" -> letters(n, ('A'..'Z').joinToString(""))
        "lowerLetter" -> letters(n, ('a'..'z').joinToString(""))
        "russianLower" -> letters(n, RUSSIAN)
        "russianUpper" -> letters(n, RUSSIAN.uppercase())
        "ordinal" -> "$n."
        else -> n.toString()
    }

    private fun roman(n0: Int): String {
        if (n0 <= 0 || n0 > 3999) return n0.toString()
        val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var n = n0
        val sb = StringBuilder()
        for (k in v.indices) while (n >= v[k]) { sb.append(s[k]); n -= v[k] }
        return sb.toString()
    }

    /** Word repeats the letter: a..z, aa..zz, aaa... */
    private fun letters(n: Int, alphabet: String): String {
        if (n <= 0) return n.toString()
        val ch = alphabet[(n - 1) % alphabet.length]
        return ch.toString().repeat((n - 1) / alphabet.length + 1)
    }

    // ---------------------------------------------------------------- property readers

    private fun readRPr(p: XmlPullParser): RP {
        val rp = RP()
        readUntil(p) {
            val v = p.attr("val")
            fun flag() = v == null || v == "1" || v == "true" || v == "on"
            when (p.local) {
                "rStyle" -> rp.rStyle = v
                "b" -> rp.b = flag()
                "i" -> rp.i = flag()
                "u" -> rp.u = v != null && v != "none" && v != "0" || v == null
                "strike", "dstrike" -> rp.strike = flag()
                "sz" -> v?.toFloatOrNull()?.let { rp.size = it / 2f }
                "color" -> if (v == null || v == "auto") rp.colorAuto = true else rgb(v)?.let { rp.color = it }
                "highlight" -> rp.highlight = highlightColor(v)
                "shd" -> shading(p)?.let { rp.shd = it }
                "vertAlign" -> rp.vert = when (v) { "superscript" -> 1; "subscript" -> 2; else -> 0 }
                "caps" -> rp.caps = flag()
                "smallCaps" -> rp.smallCaps = flag()
                "vanish", "specVanish" -> rp.vanish = flag()
                "webHidden" -> {}
                "rFonts" -> fontFamily(p)?.let { rp.family = it }
            }
            skip(p)
        }
        return rp
    }

    private fun fontFamily(p: XmlPullParser): Int? {
        val name = p.attr("ascii") ?: p.attr("hAnsi")
            ?: (p.attr("asciiTheme") ?: p.attr("hAnsiTheme"))?.let { if (it.startsWith("major")) majorFont else minorFont }
            ?: return null
        return familyOf(name)
    }

    private fun familyOf(name: String): Int {
        val n = name.lowercase()
        return when {
            MONO_FONTS.any { n.contains(it) } -> Family.MONO
            n.contains("sans") -> Family.SANS
            SERIF_FONTS.any { n.contains(it) } -> Family.SERIF
            else -> Family.SANS
        }
    }

    private fun readPPr(p: XmlPullParser): PP {
        val pp = PP()
        readUntil(p) {
            val v = p.attr("val")
            when (p.local) {
                "pStyle" -> { pp.styleId = v; skip(p) }
                "jc" -> {
                    pp.jc = when (v) {
                        "center" -> Align.CENTER; "right", "end" -> Align.RIGHT
                        "both", "distribute", "thaiDistribute", "lowKashida", "mediumKashida", "highKashida" -> Align.JUSTIFY
                        else -> Align.LEFT
                    }
                    skip(p)
                }
                "ind" -> {
                    (p.attr("left") ?: p.attr("start"))?.toFloatOrNull()?.let { pp.indL = it / 15f }
                    (p.attr("right") ?: p.attr("end"))?.toFloatOrNull()?.let { pp.indR = it / 15f }
                    p.attr("firstLine")?.toFloatOrNull()?.let { pp.first = it / 15f }
                    p.attr("hanging")?.toFloatOrNull()?.let { pp.first = -it / 15f }
                    skip(p)
                }
                "spacing" -> {
                    p.attr("before")?.toFloatOrNull()?.let { pp.before = it / 15f }
                    p.attr("after")?.toFloatOrNull()?.let { pp.after = it / 15f }
                    p.attr("beforeAutospacing")?.let { pp.beforeAuto = it.isTrue() }
                    p.attr("afterAutospacing")?.let { pp.afterAuto = it.isTrue() }
                    p.attr("line")?.toFloatOrNull()?.let { pp.line = it }
                    p.attr("lineRule")?.let { pp.lineRule = it }
                    skip(p)
                }
                "numPr" -> readUntil(p) {
                    when (p.local) {
                        "numId" -> pp.numId = p.attr("val")?.toIntOrNull()
                        "ilvl" -> pp.ilvl = p.attr("val")?.toIntOrNull()
                    }
                    skip(p)
                }
                "shd" -> { shading(p)?.let { pp.shd = it }; skip(p) }
                "pBdr" -> readUntil(p) {
                    when (p.local) {
                        "top" -> pp.bTop = borderLine(p)
                        "bottom" -> pp.bBottom = borderLine(p)
                    }
                    skip(p)
                }
                "pageBreakBefore" -> { pp.pageBreakBefore = v == null || v.isTrue() || v == "on"; skip(p) }
                "contextualSpacing" -> { pp.contextual = v == null || v.isTrue() || v == "on"; skip(p) }
                "rPr" -> { pp.markSize = readRPr(p).size }
                "sectPr" -> {
                    val (setup, type) = readSection(p)
                    pp.section = setup
                    pp.sectionBreak = type != "continuous"
                }
                else -> skip(p)
            }
        }
        return pp
    }

    /** A section's page size and margins (in layout units), and how it breaks from the next. */
    private fun readSection(p: XmlPullParser): Pair<PageSetup, String> {
        val d = PageSetup.A4
        var w = d.width; var h = d.height
        var top = d.top; var bottom = d.bottom; var left = d.left; var right = d.right
        var type = "nextPage"
        fun len(name: String) = p.attr(name)?.toFloatOrNull()?.let { it / 15f }
        readUntil(p) {
            when (p.local) {
                "type" -> type = p.attr("val") ?: type
                "pgSz" -> { len("w")?.let { w = it }; len("h")?.let { h = it } }
                "pgMar" -> {
                    len("top")?.let { top = kotlin.math.abs(it) }; len("bottom")?.let { bottom = kotlin.math.abs(it) }
                    (len("left") ?: len("start"))?.let { left = it }; (len("right") ?: len("end"))?.let { right = it }
                }
            }
            skip(p)
        }
        return PageSetup.of(w, h, top, bottom, left, right) to type
    }

    private fun borderLine(p: XmlPullParser): BorderLine? {
        val v = p.attr("val") ?: return null
        if (v == "nil" || v == "none") return BorderLine(0f, 0)
        val sz = (p.attr("sz")?.toFloatOrNull() ?: 4f) / 8f
        val color = p.attr("color")?.let { if (it == "auto") null else rgb(it) } ?: 0xFF000000.toInt()
        return BorderLine(sz.coerceAtLeast(0.25f), color, v == "double" || v.startsWith("thinThick") || v.startsWith("thickThin"))
    }

    private fun readTableBorders(p: XmlPullParser): TableBorders {
        var top: BorderLine? = null; var left: BorderLine? = null; var bottom: BorderLine? = null; var right: BorderLine? = null
        var ih: BorderLine? = null; var iv: BorderLine? = null
        readUntil(p) {
            when (p.local) {
                "top" -> top = borderLine(p)
                "left", "start" -> left = borderLine(p)
                "bottom" -> bottom = borderLine(p)
                "right", "end" -> right = borderLine(p)
                "insideH" -> ih = borderLine(p)
                "insideV" -> iv = borderLine(p)
            }
            skip(p)
        }
        return TableBorders(top, left, bottom, right, ih, iv)
    }

    private fun shading(p: XmlPullParser): Int? {
        val fill = p.attr("fill")
        if (fill != null && fill != "auto") return rgb(fill)
        val v = p.attr("val")
        if (v == "solid") return p.attr("color")?.let { if (it == "auto") 0xFF000000.toInt() else rgb(it) }
        return null
    }

    // ---------------------------------------------------------------- body

    /** Reads block-level children of the element the parser is on, until its end tag. */
    private fun parseBlocks(p: XmlPullParser, sink: (Block) -> Unit) {
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) return
            if (ev == XmlPullParser.END_TAG && p.depth == depth) return
            if (ev == XmlPullParser.START_TAG) blockElement(p, sink)
        }
    }

    private fun blockElement(p: XmlPullParser, sink: (Block) -> Unit) {
        when (p.local) {
            "p" -> parseParagraph(p, sink)
            "tbl" -> parseTable(p)?.let(sink)
            "sectPr" -> sink(SectionEnd(readSection(p).first, false))
            "sdt", "sdtContent", "customXml", "ins", "moveTo", "AlternateContent", "Choice", "oMathPara" -> parseBlocks(p, sink)
            else -> skip(p)
        }
    }

    private inner class ParaState(val sink: (Block) -> Unit) {
        var pp = PP()
        var baseRP = RP()
        var label: String? = null
        var ready = false
        val sb = SpannableStringBuilder()
        /** (start, end, sizePt, family) per run, applied when the part is emitted. */
        val segs = ArrayList<FloatArray>()
        var parts = 0
        var hadImage = false
        val extras = ArrayList<Block>()

        fun setup(direct: PP?) {
            if (ready) return
            ready = true
            val styleId = direct?.styleId ?: defaultPara
            val stylePp = stylePP(styleId)
            val numId = direct?.numId ?: stylePp?.numId
            val ilvl = direct?.ilvl ?: stylePp?.ilvl ?: 0
            var lvlInd: PP? = null
            if (numId != null && numId != 0) nextLabel(numId, ilvl)?.let { (l, lvl) -> label = l.ifEmpty { null }; lvlInd = lvl.ind }
            pp = PP().apply(docPP).apply(tablePP.lastOrNull()).apply(stylePp).apply(lvlInd).apply(direct)
            pp.styleId = styleId
            direct?.let { pp.sectionBreak = it.sectionBreak; pp.section = it.section }
            baseRP = RP().apply(docRP).apply(styleRP(styleId))
            if (pp.pageBreakBefore == true) sink(PageBreak)
        }

        fun runProps(direct: RP?): RP {
            val rp = baseRP.copy()
            (direct?.rStyle)?.let { rp.apply(styleRP(it)) }
            return rp.apply(direct)
        }

        fun append(s: String, rp: RP) {
            if (rp.vanish == true || fields.any { it }) return
            if (s.isEmpty()) return
            var t = s
            if (rp.caps == true || rp.smallCaps == true) t = t.uppercase()
            val start = sb.length
            sb.append(t)
            val end = sb.length
            val bold = rp.b == true
            val italic = rp.i == true
            if (bold || italic) sb.setSpan(StyleSpan(if (bold && italic) Typeface.BOLD_ITALIC else if (bold) Typeface.BOLD else Typeface.ITALIC), start, end, X)
            if (rp.u == true) sb.setSpan(UnderlineSpan(), start, end, X)
            if (rp.strike == true) sb.setSpan(StrikethroughSpan(), start, end, X)
            rp.color?.let { if (it != 0xFF000000.toInt()) sb.setSpan(ForegroundColorSpan(it), start, end, X) }
            (rp.highlight ?: rp.shd)?.let { if (it != 0xFFFFFFFF.toInt()) sb.setSpan(BackgroundColorSpan(it), start, end, X) }
            when (rp.vert) {
                1 -> { sb.setSpan(SuperscriptSpan(), start, end, X); sb.setSpan(RelativeSizeSpan(0.65f), start, end, X) }
                2 -> { sb.setSpan(SubscriptSpan(), start, end, X); sb.setSpan(RelativeSizeSpan(0.65f), start, end, X) }
            }
            var size = rp.size ?: 11f
            if (rp.smallCaps == true && rp.caps != true) size *= 0.8f
            segs += floatArrayOf(start.toFloat(), end.toFloat(), size, (rp.family ?: Family.SANS).toFloat())
        }

        fun emitPart(final: Boolean) {
            setup(null)
            if (sb.isEmpty() && (!final || hadImage)) return
            val first = parts == 0
            // The first run sets the paragraph's base size and family; others are relative to it.
            val base = segs.firstOrNull()
            val sizePt = base?.get(2) ?: pp.markSize ?: baseRP.size ?: 11f
            val family = base?.get(3)?.toInt() ?: baseRP.family ?: Family.SANS
            for (s in segs) {
                val a = s[0].toInt(); val b = s[1].toInt()
                if (s[2] != sizePt) sb.setSpan(RelativeSizeSpan(s[2] / sizePt), a, b, X)
                val f = s[3].toInt()
                if (f != family) sb.setSpan(TypefaceSpan(FAMILY_NAMES[f]), a, b, X)
            }
            val line = pp.line
            val mult = when (pp.lineRule) {
                null, "auto" -> (line ?: 240f) / 240f
                "atLeast" -> maxOf(1f, (line ?: 0f) / (sizePt * 20f * 1.17f))
                else -> ((line ?: 0f) / (sizePt * 20f * 1.17f))
            }.coerceIn(0.7f, 3f)
            sink(
                Para(
                    text = SpannableStringBuilder(sb),
                    align = pp.jc ?: Align.LEFT,
                    indLeft = pp.indL ?: 0f,
                    indRight = pp.indR ?: 0f,
                    firstLine = if (first) pp.first ?: 0f else 0f,
                    before = if (!first) 0f else if (pp.beforeAuto == true) AUTO_SPACING else pp.before ?: 0f,
                    after = if (!final) 0f else if (pp.afterAuto == true) AUTO_SPACING else pp.after ?: 0f,
                    lineMult = mult,
                    sizePt = sizePt,
                    family = family,
                    label = if (first) label else null,
                    shading = pp.shd ?: 0,
                    borderTop = pp.bTop?.takeIf { it.widthPt > 0f },
                    borderBottom = pp.bBottom?.takeIf { it.widthPt > 0f },
                    styleId = pp.styleId,
                    contextual = pp.contextual == true,
                ),
            )
            parts++
            sb.clear()
            sb.clearSpans()
            segs.clear()
        }
    }

    private fun parseParagraph(p: XmlPullParser, sink: (Block) -> Unit) {
        val st = ParaState(sink)
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "pPr" -> st.setup(readPPr(p))
                "r" -> { st.setup(null); parseRun(p, st) }
                "del", "moveFrom", "sdtPr", "Fallback", "pPrChange", "rPrChange", "commentReference", "proofErr" -> skip(p)
                "fldSimple", "hyperlink", "ins", "moveTo", "smartTag", "customXml", "sdt", "sdtContent",
                "AlternateContent", "Choice", "oMath", "oMathPara", "bdo", "dir" -> {} // walk into
                "t" -> { st.setup(null); st.append(p.nextText(), st.baseRP) } // bare m:t in equations
                else -> if (p.local in MATH_CONTAINERS) {} else skip(p)
            }
        }
        st.emitPart(final = true)
        st.extras.forEach(sink)
        st.pp.section?.let { sink(SectionEnd(it, st.pp.sectionBreak)) }
    }

    private fun parseRun(p: XmlPullParser, st: ParaState) {
        val depth = p.depth
        var direct: RP? = null
        var rp: RP? = null
        fun props(): RP = rp ?: st.runProps(direct).also { rp = it }
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) return
            if (ev == XmlPullParser.END_TAG && p.depth == depth) return
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "rPr" -> { direct = readRPr(p); rp = null }
                "t" -> st.append(p.nextText(), props())
                // Tab stops aren't modelled: a wide gap reads well in reflowed text.
                "tab", "ptab" -> { st.append("  ", props()); skip(p) }
                "br" -> {
                    val type = p.attr("type")
                    skip(p)
                    if (type == "page") {
                        st.emitPart(final = false)
                        st.sink(PageBreak)
                    } else st.append("\n", props())
                }
                "cr" -> { st.append("\n", props()); skip(p) }
                "noBreakHyphen" -> { st.append("‑", props()); skip(p) }
                "softHyphen" -> { st.append("­", props()); skip(p) }
                "sym" -> {
                    val code = p.attr("char")?.toIntOrNull(16)
                    skip(p)
                    if (code != null) st.append(if (code < 0xF000) String(Character.toChars(code)) else bullet(code.toChar().toString(), "Symbol"), props())
                }
                "fldChar" -> {
                    when (p.attr("fldCharType")) {
                        "begin" -> fields += true
                        "separate" -> if (fields.isNotEmpty()) fields[fields.size - 1] = false
                        "end" -> if (fields.isNotEmpty()) fields.removeAt(fields.size - 1)
                    }
                    skip(p)
                }
                "footnoteReference", "endnoteReference" -> {
                    val id = (if (p.local == "footnoteReference") "f" else "e") + (p.attr("id") ?: "")
                    skip(p)
                    val n = noteNumbers.getOrPut(id) { noteNumbers.size + 1 }
                    st.append(n.toString(), props().copy().also { it.vert = 1 })
                }
                "footnoteRef", "endnoteRef" -> { skip(p); st.append(currentNote.toString(), props().copy().also { it.vert = 1 }) }
                "drawing" -> parseDrawing(p, st)
                "pict", "object" -> parseVml(p, st)
                "AlternateContent", "Choice" -> {} // walk into
                "instrText", "delText", "delInstrText", "Fallback", "rPrChange", "lastRenderedPageBreak" -> skip(p)
                else -> skip(p)
            }
        }
    }

    private fun parseDrawing(p: XmlPullParser, st: ParaState) {
        val depth = p.depth
        var cx = 0L
        var cy = 0L
        var embed: String? = null
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "extent" -> if (cx == 0L) {
                    cx = p.attr("cx")?.toLongOrNull() ?: 0L
                    cy = p.attr("cy")?.toLongOrNull() ?: 0L
                }
                "blip" -> if (embed == null) embed = p.attr("embed")
                "txbxContent" -> parseBlocks(p) { st.extras += it }
                "Fallback" -> skip(p)
            }
        }
        addImage(st, embed, cx / 9525f, cy / 9525f)
    }

    private fun parseVml(p: XmlPullParser, st: ParaState) {
        val depth = p.depth
        var w = 0f
        var h = 0f
        var id: String? = null
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "shape", "rect", "roundrect" -> p.attr("style")?.let { style ->
                    for (part in style.split(';')) {
                        val k = part.substringBefore(':').trim()
                        val v = cssLength(part.substringAfter(':', "").trim())
                        if (k == "width" && v != null) w = v
                        if (k == "height" && v != null) h = v
                    }
                }
                "imagedata" -> if (id == null) id = p.attr("id") ?: p.attr("embed")
                "txbxContent" -> parseBlocks(p) { st.extras += it }
            }
        }
        addImage(st, id, w, h)
    }

    private fun addImage(st: ParaState, relId: String?, wDp: Float, hDp: Float) {
        val part = relId?.let { rels[it] } ?: return
        if (wDp <= 1f || hDp <= 1f) return
        st.emitPart(final = false)
        st.hadImage = true
        st.sink(ImageBlock(part, wDp, hDp, st.pp.jc ?: Align.LEFT))
    }

    private fun cssLength(v: String): Float? {
        val num = v.takeWhile { it.isDigit() || it == '.' || it == '-' }.toFloatOrNull() ?: return null
        return when {
            v.endsWith("pt") -> num * 4f / 3f
            v.endsWith("in") -> num * 96f
            v.endsWith("cm") -> num * 96f / 2.54f
            v.endsWith("mm") -> num * 96f / 25.4f
            v.endsWith("px") -> num
            else -> num * 4f / 3f
        }
    }

    // ---------------------------------------------------------------- tables

    private fun parseTable(p: XmlPullParser): Table? {
        val depth = p.depth
        tablePP += stylePP(defaultTable)
        try {
            return parseTableBody(p, depth)
        } finally {
            tablePP.removeAt(tablePP.size - 1)
        }
    }

    private fun parseTableBody(p: XmlPullParser, depth: Int): Table? {
        val grid = ArrayList<Float>()
        val rows = ArrayList<TRow>()
        var styleId: String? = null
        var direct: TableBorders? = null
        var jc = Align.LEFT
        var indent = 0f
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "tblPr" -> readUntil(p) {
                    when (p.local) {
                        "tblStyle" -> {
                            styleId = p.attr("val")
                            tablePP[tablePP.size - 1] = stylePP(styleId)
                            skip(p)
                        }
                        "tblBorders" -> direct = readTableBorders(p)
                        "jc" -> { jc = when (p.attr("val")) { "center" -> Align.CENTER; "right", "end" -> Align.RIGHT; else -> Align.LEFT }; skip(p) }
                        "tblInd" -> { if (p.attr("type") != "pct") indent = (p.attr("w")?.toFloatOrNull() ?: 0f) / 15f; skip(p) }
                        else -> skip(p)
                    }
                }
                "gridCol" -> { grid += (p.attr("w")?.toFloatOrNull() ?: 0f) / 15f; skip(p) }
                "tr" -> rows += parseRow(p)
                "tblGrid", "sdt", "sdtContent", "customXml", "ins" -> {}
                else -> skip(p)
            }
        }
        if (rows.isEmpty()) return null
        val cols = rows.maxOf { r -> r.gridBefore + r.cells.sumOf { it.gridSpan } }
        while (grid.size < cols) grid += 0f
        val known = grid.filter { it > 0f }
        val fallback = if (known.isEmpty()) 100f else known.average().toFloat()
        val g = FloatArray(grid.size) { if (grid[it] > 0f) grid[it] else fallback }
        val borders = direct ?: tableStyleBorders(styleId ?: defaultTable)
        return Table(g, rows, jc, indent, borders)
    }

    private fun parseRow(p: XmlPullParser): TRow {
        val depth = p.depth
        val cells = ArrayList<TCell>()
        var minH = 0f
        var exact = false
        var gridBefore = 0
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            when (p.local) {
                "trPr" -> readUntil(p) {
                    when (p.local) {
                        "trHeight" -> { minH = (p.attr("val")?.toFloatOrNull() ?: 0f) / 15f; exact = p.attr("hRule") == "exact" }
                        "gridBefore" -> gridBefore = p.attr("val")?.toIntOrNull() ?: 0
                    }
                    skip(p)
                }
                "tc" -> cells += parseCell(p)
                "sdt", "sdtContent", "customXml", "ins" -> {}
                else -> skip(p)
            }
        }
        return TRow(cells, minH, exact, gridBefore)
    }

    private fun parseCell(p: XmlPullParser): TCell {
        val depth = p.depth
        val blocks = ArrayList<Block>()
        var span = 1
        var vMerge = 0
        var fill = 0
        var top: BorderLine? = null; var left: BorderLine? = null; var bottom: BorderLine? = null; var right: BorderLine? = null
        var vAlign = 0
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.END_TAG && p.depth == depth) break
            if (ev != XmlPullParser.START_TAG) continue
            if (p.local == "tcPr") {
                readUntil(p) {
                    when (p.local) {
                        "gridSpan" -> { span = p.attr("val")?.toIntOrNull()?.coerceAtLeast(1) ?: 1; skip(p) }
                        "vMerge" -> { vMerge = if (p.attr("val") == "restart") 1 else 2; skip(p) }
                        "shd" -> { fill = shading(p) ?: 0; skip(p) }
                        "vAlign" -> { vAlign = when (p.attr("val")) { "center" -> 1; "bottom" -> 2; else -> 0 }; skip(p) }
                        "tcBorders" -> readUntil(p) {
                            when (p.local) {
                                "top" -> top = borderLine(p)
                                "left", "start" -> left = borderLine(p)
                                "bottom" -> bottom = borderLine(p)
                                "right", "end" -> right = borderLine(p)
                            }
                            skip(p)
                        }
                        else -> skip(p)
                    }
                }
            } else blockElement(p) { blocks += it }
        }
        return TCell(blocks, span, vMerge, fill, top, left, bottom, right, vAlign)
    }

    // ---------------------------------------------------------------- notes

    private fun readNotes(sink: (Block) -> Unit) {
        val collected = HashMap<Int, List<Block>>()
        for ((file, prefix) in listOf("word/footnotes.xml" to "f", "word/endnotes.xml" to "e")) {
            parse(file) { p ->
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    if (p.eventType != XmlPullParser.START_TAG || (p.local != "footnote" && p.local != "endnote")) continue
                    val n = noteNumbers[prefix + (p.attr("id") ?: "")]
                    if (n == null) { skip(p); continue }
                    currentNote = n
                    val blocks = ArrayList<Block>()
                    fields.clear()
                    parseBlocks(p) { blocks += it }
                    collected[n] = blocks
                }
            }
        }
        if (collected.isEmpty()) return
        sink(Para("", Align.LEFT, 0f, 0f, 0f, 16f, 4f, 1f, 10f, Family.SANS, null, 0,
            BorderLine(0.75f, 0xFF9AA0A6.toInt()), null, null, false))
        collected.keys.sorted().forEach { k -> collected[k]?.forEach(sink) }
    }

    // ---------------------------------------------------------------- xml helpers

    private inline fun <T> parse(name: String, block: (XmlPullParser) -> T): T? {
        val input = zip.open(name) ?: return null
        return input.use {
            val p = Xml.newPullParser()
            p.setInput(it.buffered(64 * 1024), null)
            block(p)
        }
    }

    /** Calls [onChild] for each child start tag of the current element; [onChild] must consume it. */
    private inline fun readUntil(p: XmlPullParser, onChild: () -> Unit) {
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) return
            if (ev == XmlPullParser.END_TAG && p.depth == depth) return
            if (ev == XmlPullParser.START_TAG) {
                val d = p.depth
                onChild()
                // If the handler left the parser inside the child, finish it.
                if (p.depth >= d && !(p.eventType == XmlPullParser.END_TAG && p.depth == d)) skipTo(p, d)
            }
        }
    }

    private fun skipTo(p: XmlPullParser, depth: Int) {
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) return
            if (ev == XmlPullParser.END_TAG && p.depth == depth) return
        }
    }

    /** Skips the element the parser is on (start tag) including its children. */
    private fun skip(p: XmlPullParser) {
        if (p.eventType != XmlPullParser.START_TAG) return
        skipTo(p, p.depth)
    }

    private companion object {
        const val X = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        const val AUTO_SPACING = 280f / 15f
        const val RUSSIAN = "абвгдежзиклмнопрстуфхцчшщэюя"
        val FAMILY_NAMES = arrayOf("sans-serif", "serif", "monospace")
        val SERIF_FONTS = FontNames.SERIF
        val MONO_FONTS = FontNames.MONO
        val MATH_CONTAINERS = setOf("r", "e", "num", "den", "sup", "sub", "f", "rad", "deg", "nary", "d", "func",
            "fName", "sSup", "sSub", "sSubSup", "acc", "bar", "box", "limLow", "limUpp", "lim", "m", "mr", "eqArr",
            "groupChr", "borderBox", "sPre", "phant")

        fun rgb(hex: String): Int? {
            val h = hex.trim().removePrefix("#")
            if (h.length != 6) return null
            return h.toLongOrNull(16)?.let { (it or 0xFF000000L).toInt() }
        }

        fun highlightColor(name: String?): Int? = when (name) {
            "yellow" -> 0xFFFFFF00.toInt(); "green" -> 0xFF00FF00.toInt(); "cyan" -> 0xFF00FFFF.toInt()
            "magenta" -> 0xFFFF00FF.toInt(); "blue" -> 0xFF0000FF.toInt(); "red" -> 0xFFFF0000.toInt()
            "darkBlue" -> 0xFF000080.toInt(); "darkCyan" -> 0xFF008080.toInt(); "darkGreen" -> 0xFF008000.toInt()
            "darkMagenta" -> 0xFF800080.toInt(); "darkRed" -> 0xFF800000.toInt(); "darkYellow" -> 0xFF808000.toInt()
            "darkGray" -> 0xFF808080.toInt(); "lightGray" -> 0xFFC0C0C0.toInt(); "black" -> 0xFF000000.toInt()
            else -> null
        }
    }
}
