package app.fastdoc.viewer

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.max
import kotlin.math.min

/**
 * Reads CSV/TSV into the same grid as Excel files. Detects the delimiter (comma, semicolon, tab or
 * bar) and the encoding (UTF-8/16 with BOM, UTF-8, else Windows-1251, common for Cyrillic files).
 * Values stay exactly as typed: no number conversion, so IDs and phone numbers keep leading zeros.
 */
class CsvReader(private val ch: FileChannel, private val name: String?) : SheetSource {

    private val defaultStyle = CellStyle(
        numFmt = "General",
        font = Font(11f * 4f / 3f, false, false, false, false, 0xFF000000.toInt()),
        fill = 0, borders = null, hAlign = HAlign.GENERAL, vAlign = VAlign.BOTTOM, wrap = false, indent = 0,
    )

    override fun readWorkbook(): Workbook {
        val title = name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Sheet1"
        return Workbook(listOf(SheetRef(title, "")), arrayOf(defaultStyle), false, 0)
    }

    override fun readSheet(index: Int, emit: (SheetChunk) -> Boolean) {
        val text = decode(readBytes())
        val delimiter = detectDelimiter(text)
        val rows = ArrayList<Row>()
        val widths = IntArray(MAX_AUTO_COLS)
        var maxCols = 0
        var headerSent = false
        val rb = RowBuilder()
        var r = 0

        fun flush(done: Boolean): Boolean {
            val header = if (headerSent) null else {
                // Fit columns to the first rows' content, as a reader would resize them by hand.
                val ranges = (0 until min(maxCols, MAX_AUTO_COLS)).map { c ->
                    ColRange(c, c, (widths[c] * 7.5f + 12f).coerceIn(48f, 360f))
                }
                SheetHeader(64f, 20f, ranges, 0, 0, true, 0, maxCols)
            }
            headerSent = true
            val ok = emit(SheetChunk(header, ArrayList(rows), if (done) emptyList() else null, done))
            rows.clear()
            return ok
        }

        val field = StringBuilder()
        var col = 0
        var i = 0
        val n = text.length
        var inQuotes = false
        fun endField() {
            val v = field.toString()
            if (v.isNotEmpty()) {
                val numeric = NUMBER.matches(v.trim())
                rb.add(col, if (numeric) CellType.NUMERIC_TEXT else CellType.STRING, 0.0, v, 0)
                if (r < 300 && col < MAX_AUTO_COLS) widths[col] = max(widths[col], min(v.length, 48))
            }
            field.setLength(0)
            col++
        }
        fun endRow(): Boolean {
            endField()
            maxCols = max(maxCols, col)
            if (rb.size > 0) rows += rb.build(r, Float.NaN)
            rb.clear()
            col = 0
            r++
            val limit = if (headerSent) 2000 else 60
            return if (rows.size >= limit) flush(false) else true
        }

        while (i < n) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text[i + 1] == '"') { field.append('"'); i++ } else inQuotes = false
                } else if (c != '\r') field.append(c)
            } else when (c) {
                '"' -> if (field.isEmpty()) inQuotes = true else field.append(c)
                delimiter -> endField()
                '\r' -> {}
                '\n' -> if (!endRow()) return
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || col > 0) endRow()
        flush(true)
    }

    private fun readBytes(): ByteArray {
        val size = min(ch.size(), MAX_BYTES).toInt()
        val buf = ByteBuffer.allocate(size)
        while (buf.hasRemaining()) if (ch.read(buf, buf.position().toLong()) <= 0) break
        return buf.array()
    }

    private fun decode(b: ByteArray): String {
        fun bom(vararg x: Int) = b.size >= x.size && x.indices.all { b[it] == x[it].toByte() }
        return when {
            bom(0xEF, 0xBB, 0xBF) -> String(b, 3, b.size - 3, Charsets.UTF_8)
            bom(0xFF, 0xFE) -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
            bom(0xFE, 0xFF) -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
            else -> try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString()
            } catch (e: Exception) {
                String(b, Charset.forName("windows-1251"))
            }
        }
    }

    /** Picks the candidate that splits the first lines into the most, and most consistent, fields. */
    private fun detectDelimiter(text: String): Char {
        val lines = text.lineSequence().filter { it.isNotBlank() }.take(10).toList()
        if (lines.isEmpty()) return ','
        return listOf(',', ';', '\t', '|').maxByOrNull { d ->
            val counts = lines.map { line -> countOutsideQuotes(line, d) }
            val first = counts.first()
            if (first == 0) -1 else counts.count { it == first } * 100 + first
        } ?: ','
    }

    private fun countOutsideQuotes(line: String, d: Char): Int {
        var q = false
        var n = 0
        for (c in line) {
            if (c == '"') q = !q else if (c == d && !q) n++
        }
        return n
    }

    private companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
        const val MAX_AUTO_COLS = 512
        val NUMBER = Regex("""[-+]?[\d\s .,']*\d[\d\s .,']*%?""")
    }
}
