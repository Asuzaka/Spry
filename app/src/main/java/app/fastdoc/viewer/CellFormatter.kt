package app.fastdoc.viewer

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Formats cell values with Excel number format codes: sections and conditions, colours, decimals,
 * thousands, percent, scientific, fractions, dates, times and elapsed time, literal text and
 * currency tags. Decimal and grouping marks follow the phone's language, as Excel follows the
 * computer's. Main thread only (results and parsed formats are cached without locks).
 */
object CellFormatter {

    private const val SHORT_DATE = "\u0001D"
    private const val SHORT_DATE_TIME = "\u0001DT"

    /** Colour of the last [format] result (ARGB), or 0 when the format sets none. */
    var color = 0
        private set

    fun builtin(id: Int): String = when (id) {
        0 -> "General"
        1 -> "0"
        2 -> "0.00"
        3 -> "#,##0"
        4 -> "#,##0.00"
        5 -> "#,##0;-#,##0"
        6 -> "#,##0;[Red]-#,##0"
        7 -> "#,##0.00;-#,##0.00"
        8 -> "#,##0.00;[Red]-#,##0.00"
        9 -> "0%"
        10 -> "0.00%"
        11 -> "0.00E+00"
        12 -> "# ?/?"
        13 -> "# ??/??"
        14, in 27..36, in 50..58 -> SHORT_DATE
        15 -> "d-mmm-yy"
        16 -> "d-mmm"
        17 -> "mmm-yy"
        18 -> "h:mm AM/PM"
        19 -> "h:mm:ss AM/PM"
        20 -> "h:mm"
        21 -> "h:mm:ss"
        22 -> SHORT_DATE_TIME
        37 -> "#,##0 ;(#,##0)"
        38 -> "#,##0 ;[Red](#,##0)"
        39 -> "#,##0.00;(#,##0.00)"
        40 -> "#,##0.00;[Red](#,##0.00)"
        41 -> "_(* #,##0_);_(* (#,##0);_(* \"-\"_);_(@_)"
        42 -> "_(\"$\"* #,##0_);_(\"$\"* (#,##0);_(\"$\"* \"-\"_);_(@_)"
        43 -> "_(* #,##0.00_);_(* (#,##0.00);_(* \"-\"??_);_(@_)"
        44 -> "_(\"$\"* #,##0.00_);_(\"$\"* (#,##0.00);_(\"$\"* \"-\"??_);_(@_)"
        45 -> "mm:ss"
        46 -> "[h]:mm:ss"
        47 -> "mm:ss.0"
        48 -> "##0.0E+0"
        49 -> "@"
        else -> "General"
    }

    // ---------------------------------------------------------------- public API

    fun format(v: Double, fmt: String, date1904: Boolean): String {
        color = 0
        if (v.isNaN() || v.isInfinite()) return "#NUM!"
        if (fmt == "General" || fmt.isEmpty()) return general(v)
        if (fmt == SHORT_DATE || fmt == SHORT_DATE_TIME) return shortDate(v, date1904, fmt == SHORT_DATE_TIME)
        val f = parsed(fmt)
        val (sec, value) = f.pick(v) ?: return general(v)
        color = sec.color
        if (sec.isDate) {
            if (v < 0 || v > 2_958_465) return "#".repeat(8)
            return formatDate(sec, v, date1904)
        }
        val text = formatNumber(sec, abs(value))
        return if (value < 0 && sec.addSign) "-$text" else text
    }

    /** Text cells: only a format's text section (with @) changes them. */
    fun formatText(s: String, fmt: String): String {
        color = 0
        if (fmt == "General" || fmt == "@" || fmt.isEmpty() || fmt.startsWith("\u0001")) return s
        val sec = parsed(fmt).text ?: return s
        color = sec.color
        val sb = StringBuilder()
        for (t in sec.tokens) when (t) {
            is Lit -> sb.append(t.s)
            At -> sb.append(s)
            else -> {}
        }
        return sb.toString()
    }

    fun isDateFormat(fmt: String) = fmt == SHORT_DATE || fmt == SHORT_DATE_TIME ||
        (fmt != "General" && parsed(fmt).sections.firstOrNull()?.isDate == true)

    // ---------------------------------------------------------------- locale

    private var cachedLocale: Locale? = null
    private var decimalSep = '.'
    private var groupSep = ','

    private fun symbols() {
        val loc = Locale.getDefault()
        if (loc == cachedLocale) return
        cachedLocale = loc
        val s = DecimalFormatSymbols.getInstance(loc)
        decimalSep = s.decimalSeparator
        groupSep = s.groupingSeparator.let { if (it == ' ') ' ' else it }
        cache.clear()
    }

    // ---------------------------------------------------------------- General

    fun general(v: Double): String {
        symbols()
        if (v == 0.0) return "0"
        val a = abs(v)
        val body = if (a >= 1e11 || a < 1e-9) {
            var exp = floor(log10(a)).toInt()
            var m = BigDecimal.valueOf(a / 10.0.pow(exp)).setScale(5, RoundingMode.HALF_UP)
            if (m >= BigDecimal.TEN) { m = m.divide(BigDecimal.TEN).setScale(5, RoundingMode.HALF_UP); exp++ }
            val ms = m.stripTrailingZeros().toPlainString().replace('.', decimalSep)
            ms + "E" + (if (exp < 0) "-" else "+") + abs(exp).toString().padStart(2, '0')
        } else {
            val intDigits = floor(log10(a)).toInt() + 1
            val dec = (10 - maxOf(intDigits, 1)).coerceAtLeast(0)
            BigDecimal.valueOf(a).setScale(dec, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().replace('.', decimalSep)
        }
        return if (v < 0) "-$body" else body
    }

    // ---------------------------------------------------------------- parsing

    private sealed class Tok
    private class Lit(val s: String) : Tok()
    private class Ph(val c: Char) : Tok() // '0', '#', '?'
    private class Digit(val c: Char) : Tok() // fixed fraction denominators
    private object Dot : Tok()
    private object Comma : Tok()
    private object Percent : Tok()
    private class Exp(val plus: Boolean) : Tok()
    private object Slash : Tok()
    private object At : Tok()
    private object GeneralTok : Tok()
    /** kind: y M(month) d h m(minute) s f(fraction of second, n digits) a(AM/PM, n=0 "AM/PM", 1 "am/pm", 2 "A/P", 3 "a/p") */
    private class DatePart(var kind: Char, val n: Int) : Tok()
    private class Elapsed(val kind: Char, val n: Int) : Tok()

    private class Section(
        val tokens: List<Tok>,
        val color: Int,
        val cond: ((Double) -> Boolean)?,
        val isDate: Boolean,
        val locale: Locale,
        val ampm: Boolean,
        /** False when the section is chosen for negatives and so shows its own sign or brackets. */
        var addSign: Boolean = true,
    )

    private class Parsed(val sections: List<Section>, val text: Section?) {
        fun pick(v: Double): Pair<Section, Double>? {
            if (sections.isEmpty()) return null
            if (sections.any { it.cond != null }) {
                for (s in sections) if (s.cond == null || s.cond.invoke(v)) return s to v
                return null
            }
            return when (sections.size) {
                1 -> sections[0] to v
                2 -> if (v >= 0) sections[0] to v else sections[1].also { it.addSign = false } to v
                else -> when {
                    v > 0 -> sections[0] to v
                    v < 0 -> sections[1].also { it.addSign = false } to v
                    else -> sections[2] to v
                }
            }
        }
    }

    private val cache = HashMap<String, Parsed>()

    private fun parsed(fmt: String): Parsed {
        symbols()
        cache[fmt]?.let { return it }
        val parts = splitSections(fmt)
        val secs = parts.map { parseSection(it) }
        val numeric = ArrayList<Section>()
        var text: Section? = null
        secs.forEachIndexed { i, s ->
            val hasAt = s.tokens.any { it === At }
            when {
                i == 3 -> text = s
                hasAt && secs.size == 1 -> text = s
                hasAt -> if (text == null) text = s
                else -> numeric += s
            }
        }
        if (numeric.isEmpty() && text == null) numeric += parseSection("General")
        return Parsed(numeric, text).also { if (cache.size > 2000) cache.clear(); cache[fmt] = it }
    }

    private fun splitSections(fmt: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < fmt.length) {
            val c = fmt[i]
            when (c) {
                '"' -> { val j = fmt.indexOf('"', i + 1).let { if (it < 0) fmt.length - 1 else it }; sb.append(fmt, i, j + 1); i = j }
                '\\' -> { sb.append(c); if (i + 1 < fmt.length) sb.append(fmt[++i]) }
                '[' -> { val j = fmt.indexOf(']', i).let { if (it < 0) fmt.length - 1 else it }; sb.append(fmt, i, j + 1); i = j }
                ';' -> { out += sb.toString(); sb.setLength(0) }
                else -> sb.append(c)
            }
            i++
        }
        out += sb.toString()
        return out
    }

    private fun looksLikeDate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            when (val c = s[i]) {
                '"' -> { i = s.indexOf('"', i + 1).let { if (it < 0) s.length else it } }
                '\\', '_', '*' -> i++
                '[' -> {
                    val end = s.indexOf(']', i).let { if (it < 0) s.length else it }
                    val inner = s.substring(i + 1, end).lowercase()
                    if (inner.isNotEmpty() && inner.all { it == 'h' } || inner.isNotEmpty() && inner.all { it == 'm' } || inner.isNotEmpty() && inner.all { it == 's' }) return true
                    i = end
                }
                else -> if (c.lowercaseChar() in "ymdhs") {
                    if (s.regionMatches(i, "General", 0, 7, ignoreCase = true)) i += 6 else return true
                }
            }
            i++
        }
        return false
    }

    private fun parseSection(s: String): Section {
        val isDate = looksLikeDate(s)
        val toks = ArrayList<Tok>()
        var color = 0
        var cond: ((Double) -> Boolean)? = null
        var locale = Locale.getDefault()
        val lit = StringBuilder()
        fun flushLit() { if (lit.isNotEmpty()) { toks += Lit(lit.toString()); lit.setLength(0) } }
        fun add(t: Tok) { flushLit(); toks += t }
        var afterSlash = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val lc = c.lowercaseChar()
            when {
                c == '"' -> {
                    val j = s.indexOf('"', i + 1).let { if (it < 0) s.length else it }
                    lit.append(s, i + 1, j); i = j
                }
                c == '\\' -> { if (i + 1 < s.length) lit.append(s[++i]) }
                c == '_' -> { if (i + 1 < s.length) i++; lit.append(' ') }
                c == '*' -> { if (i + 1 < s.length) i++ }
                c == '[' -> {
                    val j = s.indexOf(']', i).let { if (it < 0) s.length else it }
                    val inner = s.substring(i + 1, j)
                    val low = inner.lowercase()
                    when {
                        low.isNotEmpty() && (low.all { it == 'h' } || low.all { it == 'm' } || low.all { it == 's' }) ->
                            add(Elapsed(low[0], low.length))
                        low.startsWith("$") -> {
                            val sym = inner.substring(1).substringBefore('-')
                            lit.append(sym)
                            inner.substringAfter('-', "").toIntOrNull(16)?.let { lcidLocale(it) }?.let { locale = it }
                        }
                        low.startsWith("color") -> low.removePrefix("color").trim().toIntOrNull()?.let { color = INDEXED_COLORS.getOrNull(it + 7) ?: 0 }
                        low.startsWith("<") || low.startsWith(">") || low.startsWith("=") -> cond = parseCond(low)
                        else -> namedColor(low)?.let { color = it }
                    }
                    i = j
                }
                s.regionMatches(i, "General", 0, 7, ignoreCase = true) -> { add(GeneralTok); i += 6 }
                isDate && (s.regionMatches(i, "AM/PM", 0, 5, ignoreCase = true)) -> {
                    add(DatePart('a', if (c == 'A') 0 else 1)); i += 4
                }
                isDate && (s.regionMatches(i, "A/P", 0, 3, ignoreCase = true)) -> {
                    add(DatePart('a', if (c == 'A') 2 else 3)); i += 2
                }
                isDate && lc in "ymdhse" -> {
                    var j = i
                    while (j < s.length && s[j].lowercaseChar() == lc) j++
                    val kind = when (lc) { 'e' -> 'y'; 'm' -> 'M'; else -> lc }
                    add(DatePart(kind, j - i)); i = j - 1
                }
                isDate && c == '.' && i + 1 < s.length && s[i + 1] == '0' -> {
                    var j = i + 1
                    while (j < s.length && s[j] == '0') j++
                    add(DatePart('f', j - i - 1)); i = j - 1
                }
                isDate -> lit.append(c)
                c == '0' || c == '#' || c == '?' -> add(Ph(c))
                c in '1'..'9' && afterSlash -> add(Digit(c))
                c == '.' -> add(Dot)
                c == ',' -> add(Comma)
                c == '%' -> { add(Percent); lit.append('%'); flushLit() }
                (c == 'E' || c == 'e') && i + 1 < s.length && (s[i + 1] == '+' || s[i + 1] == '-') -> { add(Exp(s[i + 1] == '+')); i++ }
                c == '/' -> { add(Slash); afterSlash = true }
                c == '@' -> add(At)
                else -> lit.append(c)
            }
            i++
        }
        flushLit()
        if (isDate) {
            // "m" means minutes right after hours or right before seconds.
            val parts = toks.filter { it is DatePart || it is Elapsed }
            for ((k, t) in parts.withIndex()) {
                if (t is DatePart && t.kind == 'M' && t.n <= 2) {
                    val prev = parts.getOrNull(k - 1)
                    val next = parts.getOrNull(k + 1)
                    val afterH = (prev is DatePart && prev.kind == 'h') || (prev is Elapsed && prev.kind == 'h')
                    val beforeS = (next is DatePart && next.kind == 's') || (next is Elapsed && next.kind == 's')
                    if (afterH || beforeS) t.kind = 'm'
                }
            }
        }
        val ampm = toks.any { it is DatePart && it.kind == 'a' }
        return Section(toks, color, cond, isDate, locale, ampm)
    }

    private fun parseCond(s: String): ((Double) -> Boolean)? {
        val m = Regex("""^(<=|>=|<>|<|>|=)\s*(-?[\d.]+)$""").find(s.trim()) ?: return null
        val x = m.groupValues[2].toDoubleOrNull() ?: return null
        return when (m.groupValues[1]) {
            "<" -> { v -> v < x }; "<=" -> { v -> v <= x }; ">" -> { v -> v > x }
            ">=" -> { v -> v >= x }; "=" -> { v -> v == x }; else -> { v -> v != x }
        }
    }

    private fun namedColor(s: String): Int? = when (s) {
        "black" -> 0xFF000000.toInt(); "white" -> 0xFFFFFFFF.toInt(); "red" -> 0xFFFF0000.toInt()
        "green" -> 0xFF00FF00.toInt(); "blue" -> 0xFF0000FF.toInt(); "yellow" -> 0xFFFFFF00.toInt()
        "magenta" -> 0xFFFF00FF.toInt(); "cyan" -> 0xFF00FFFF.toInt()
        else -> null
    }

    private fun lcidLocale(lcid: Int): Locale? = when (lcid and 0xFFFF) {
        0x409 -> Locale.US; 0x809 -> Locale.UK; 0x419 -> Locale("ru", "RU"); 0x422 -> Locale("uk", "UA")
        0x423 -> Locale("be", "BY"); 0x43F -> Locale("kk", "KZ"); 0x443 -> Locale("uz", "UZ")
        0x407 -> Locale.GERMANY; 0x40C -> Locale.FRANCE; 0x410 -> Locale.ITALY
        0x40A, 0xC0A -> Locale("es", "ES"); 0x416 -> Locale("pt", "BR"); 0x816 -> Locale("pt", "PT")
        0x413 -> Locale("nl", "NL"); 0x415 -> Locale("pl", "PL"); 0x41F -> Locale("tr", "TR")
        0x411 -> Locale.JAPAN; 0x804 -> Locale.SIMPLIFIED_CHINESE; 0x412 -> Locale.KOREA
        else -> null
    }

    // ---------------------------------------------------------------- numbers

    private fun formatNumber(sec: Section, v0: Double): String {
        val t = sec.tokens
        if (t.any { it === GeneralTok }) {
            val sb = StringBuilder()
            for (x in t) when (x) { is Lit -> sb.append(x.s); GeneralTok -> sb.append(general(v0)); else -> {} }
            return sb.toString()
        }
        var v = v0
        repeat(t.count { it === Percent }) { v *= 100 }
        if (t.any { it === Slash }) return formatFraction(t, v)
        val expAt = t.indexOfFirst { it is Exp }
        if (expAt >= 0) return formatScientific(t, v, expAt)

        val dotAt = t.indexOfFirst { it === Dot }
        val intEnd = if (dotAt >= 0) dotAt else t.size
        var thousands = false
        var scale = 0
        for (k in 0 until intEnd) if (t[k] === Comma) {
            val before = (0 until k).any { t[it] is Ph }
            val after = (k + 1 until intEnd).any { t[it] is Ph }
            if (before && after) thousands = true else if (before) scale++
        }
        if (dotAt >= 0) {
            // Commas right after the decimals also scale ("0.0,," = millions).
            var k = t.size - 1
            while (k > dotAt && t[k] !is Ph) { if (t[k] === Comma) scale++; k-- }
        }
        repeat(scale) { v /= 1000 }

        val intPh = (0 until intEnd).filter { t[it] is Ph }
        val fracPh = if (dotAt >= 0) (dotAt + 1 until t.size).filter { t[it] is Ph } else emptyList()
        val bd = BigDecimal.valueOf(v).setScale(fracPh.size, RoundingMode.HALF_UP)
        var intDigits = bd.toBigInteger().toString()
        if (intDigits == "0") intDigits = ""
        val fracDigits = if (fracPh.isEmpty()) "" else bd.toPlainString().substringAfter('.', "").padEnd(fracPh.size, '0')

        // What each placeholder shows.
        val shown = HashMap<Int, String>()
        if (thousands) {
            val zeros = intPh.count { (t[it] as Ph).c == '0' }
            val digits = intDigits.padStart(zeros, '0')
            val grouped = StringBuilder()
            for ((k, ch) in digits.withIndex()) {
                if (k > 0 && (digits.length - k) % 3 == 0) grouped.append(groupSep)
                grouped.append(ch)
            }
            intPh.forEachIndexed { k, idx -> shown[idx] = if (k == 0) grouped.toString() else "" }
        } else {
            var d = intDigits.length - 1
            for (k in intPh.indices.reversed()) {
                val idx = intPh[k]
                val c = (t[idx] as Ph).c
                shown[idx] = when {
                    d >= 0 -> {
                        if (k == 0) intDigits.substring(0, d + 1).also { d = -1 } else intDigits[d--].toString()
                    }
                    c == '0' -> "0"
                    c == '?' -> " "
                    else -> ""
                }
            }
        }
        // Trailing zeros of optional decimals disappear.
        var keep = fracPh.size
        while (keep > 0 && fracDigits[keep - 1] == '0' && (t[fracPh[keep - 1]] as Ph).c != '0') keep--
        fracPh.forEachIndexed { k, idx ->
            shown[idx] = when {
                k < keep -> fracDigits[k].toString()
                (t[idx] as Ph).c == '?' -> " "
                else -> ""
            }
        }

        val sb = StringBuilder()
        for ((k, x) in t.withIndex()) when (x) {
            is Lit -> sb.append(x.s)
            is Ph -> sb.append(shown[k] ?: "")
            Dot -> { if (intPh.isEmpty()) sb.append(intDigits); sb.append(decimalSep) }
            else -> {}
        }
        return sb.toString()
    }

    private fun formatScientific(t: List<Tok>, v: Double, expAt: Int): String {
        val dotAt = t.indexOfFirst { it === Dot }.let { if (it in 0 until expAt) it else -1 }
        val mantEnd = if (dotAt >= 0) dotAt else expAt
        val intPh = (0 until mantEnd).filter { t[it] is Ph }
        val fracCount = if (dotAt >= 0) (dotAt + 1 until expAt).count { t[it] is Ph } else 0
        val expDigits = (expAt + 1 until t.size).count { t[it] is Ph }.coerceAtLeast(1)
        val step = if (intPh.size > 1 && intPh.any { (t[it] as Ph).c == '#' }) intPh.size else 1
        var exp = if (v == 0.0) 0 else floor(log10(v)).toInt()
        exp = if (step > 1) Math.floorDiv(exp, step) * step else exp - (intPh.size.coerceAtLeast(1) - 1)
        var m = BigDecimal.valueOf(if (v == 0.0) 0.0 else v / 10.0.pow(exp)).setScale(fracCount, RoundingMode.HALF_UP)
        val limit = BigDecimal.TEN.pow(if (step > 1) step else intPh.size.coerceAtLeast(1))
        if (m >= limit) { exp += step; m = BigDecimal.valueOf(v / 10.0.pow(exp)).setScale(fracCount, RoundingMode.HALF_UP) }
        val plus = (t[expAt] as Exp).plus
        val sb = StringBuilder()
        for (k in 0 until intPh.firstOrNull().let { it ?: mantEnd }) (t[k] as? Lit)?.let { sb.append(it.s) }
        sb.append(m.toPlainString().replace('.', decimalSep))
        sb.append('E').append(if (exp < 0) "-" else if (plus) "+" else "")
        sb.append(abs(exp).toString().padStart(expDigits, '0'))
        val lastPh = t.indexOfLast { it is Ph }
        for (k in lastPh + 1 until t.size) (t[k] as? Lit)?.let { sb.append(it.s) }
        return sb.toString()
    }

    private fun formatFraction(t: List<Tok>, v: Double): String {
        val slash = t.indexOfFirst { it === Slash }
        var numStart = slash
        while (numStart > 0 && t[numStart - 1] is Ph) numStart--
        val hasWhole = (0 until numStart).any { t[it] is Ph }
        val denomFixed = (slash + 1 until t.size).filter { t[it] is Digit }
        val denomPh = (slash + 1 until t.size).count { t[it] is Ph }
        var whole = if (hasWhole) floor(v).toLong() else 0L
        val frac = v - whole
        var num: Long
        var den: Long
        if (denomFixed.isNotEmpty()) {
            den = denomFixed.joinToString("") { (t[it] as Digit).c.toString() }.toLong()
            num = (frac * den).roundToLong()
        } else {
            val maxD = (10.0.pow(denomPh.coerceIn(1, 4)) - 1).toLong()
            var best = Double.MAX_VALUE
            num = 0; den = 1
            for (d in 1..maxD) {
                val n = (frac * d).roundToLong()
                val err = abs(frac - n.toDouble() / d)
                if (err < best - 1e-12) { best = err; num = n; den = d }
                if (err == 0.0) break
            }
        }
        if (hasWhole && num == den) { whole++; num = 0 }
        val body = buildString {
            if (hasWhole && (whole != 0L || num == 0L)) append(whole)
            if (num != 0L) { if (isNotEmpty()) append(' '); append(num).append('/').append(den) }
            if (isEmpty()) append('0')
        }
        val first = t.indexOfFirst { it is Ph }
        val last = t.indexOfLast { it is Ph || it is Digit }
        val sb = StringBuilder()
        for (k in 0 until first) (t[k] as? Lit)?.let { sb.append(it.s) }
        sb.append(body)
        for (k in last + 1 until t.size) (t[k] as? Lit)?.let { sb.append(it.s) }
        return sb.toString()
    }

    // ---------------------------------------------------------------- dates

    private fun serialDate(days: Long, date1904: Boolean): LocalDate = when {
        date1904 -> LocalDate.of(1904, 1, 1).plusDays(days)
        days < 61 -> LocalDate.of(1899, 12, 31).plusDays(days) // Excel's phantom 29 Feb 1900
        else -> LocalDate.of(1899, 12, 30).plusDays(days)
    }

    private fun formatDate(sec: Section, v: Double, date1904: Boolean): String {
        val fracDigits = sec.tokens.firstNotNullOfOrNull { (it as? DatePart)?.takeIf { p -> p.kind == 'f' }?.n } ?: 0
        val unitMs = when (fracDigits) { 0 -> 1000L; 1 -> 100L; 2 -> 10L; else -> 1L }
        val totalMs = (v * 86_400_000.0 / unitMs).roundToLong() * unitMs
        val days = Math.floorDiv(totalMs, 86_400_000L)
        val msOfDay = totalMs - days * 86_400_000L
        val date = serialDate(days, date1904)
        val hour = (msOfDay / 3_600_000).toInt()
        val minute = (msOfDay / 60_000 % 60).toInt()
        val second = (msOfDay / 1000 % 60).toInt()
        val millis = (msOfDay % 1000).toInt()
        val loc = sec.locale
        val sb = StringBuilder()
        for (x in sec.tokens) when (x) {
            is Lit -> sb.append(x.s)
            is Elapsed -> {
                val n = when (x.kind) { 'h' -> totalMs / 3_600_000; 'm' -> totalMs / 60_000; else -> totalMs / 1000 }
                sb.append(n.toString().padStart(x.n, '0'))
            }
            is DatePart -> when (x.kind) {
                'y' -> sb.append(if (x.n <= 2) (date.year % 100).toString().padStart(2, '0') else date.year.toString())
                'M' -> when (x.n) {
                    1 -> sb.append(date.monthValue)
                    2 -> sb.append(date.monthValue.toString().padStart(2, '0'))
                    3 -> sb.append(date.month.getDisplayName(TextStyle.SHORT_STANDALONE, loc).trimEnd('.'))
                    5 -> sb.append(date.month.getDisplayName(TextStyle.NARROW_STANDALONE, loc))
                    else -> sb.append(date.month.getDisplayName(TextStyle.FULL_STANDALONE, loc))
                }
                'd' -> when (x.n) {
                    1 -> sb.append(date.dayOfMonth)
                    2 -> sb.append(date.dayOfMonth.toString().padStart(2, '0'))
                    3 -> sb.append(date.dayOfWeek.getDisplayName(TextStyle.SHORT, loc))
                    else -> sb.append(date.dayOfWeek.getDisplayName(TextStyle.FULL, loc))
                }
                'h' -> {
                    val h = if (sec.ampm) (hour % 12).let { if (it == 0) 12 else it } else hour
                    sb.append(if (x.n >= 2) h.toString().padStart(2, '0') else h.toString())
                }
                'm' -> sb.append(if (x.n >= 2) minute.toString().padStart(2, '0') else minute.toString())
                's' -> sb.append(if (x.n >= 2) second.toString().padStart(2, '0') else second.toString())
                'f' -> sb.append(decimalSep).append(millis.toString().padStart(3, '0').substring(0, x.n.coerceAtMost(3)))
                'a' -> {
                    val pm = hour >= 12
                    sb.append(when (x.n) {
                        0 -> ampmText(loc, pm)
                        1 -> ampmText(loc, pm).lowercase()
                        2 -> if (pm) "P" else "A"
                        else -> if (pm) "p" else "a"
                    })
                }
            }
            else -> {}
        }
        return sb.toString()
    }

    private fun ampmText(loc: Locale, pm: Boolean): String {
        val s = DateFormatSymbols.getInstance(loc).amPmStrings
        return (if (pm) s.getOrNull(1) else s.getOrNull(0))?.takeIf { it.isNotBlank() } ?: if (pm) "PM" else "AM"
    }

    private var shortDatePattern: Pair<Locale, DateTimeFormatter>? = null

    /** Built-in format 14: the phone's short date with a four-digit year, as Excel shows it. */
    private fun shortDate(v: Double, date1904: Boolean, withTime: Boolean): String {
        if (v < 0 || v > 2_958_465) return "#".repeat(8)
        val loc = Locale.getDefault()
        val f = shortDatePattern?.takeIf { it.first == loc }?.second ?: run {
            val p = (DateFormat.getDateInstance(DateFormat.SHORT, loc) as? SimpleDateFormat)?.toPattern() ?: "dd.MM.yyyy"
            DateTimeFormatter.ofPattern(p.replace(Regex("y+"), "yyyy"), loc).also { shortDatePattern = loc to it }
        }
        val totalSec = (v * 86_400.0).roundToLong()
        val days = Math.floorDiv(totalSec, 86_400L)
        val s = serialDate(days, date1904).format(f)
        if (!withTime) return s
        val sod = totalSec - days * 86_400
        return "%s %d:%02d".format(s, sod / 3600, sod / 60 % 60)
    }
}
