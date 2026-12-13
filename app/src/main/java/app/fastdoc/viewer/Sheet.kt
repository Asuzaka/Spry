package app.fastdoc.viewer

/*
 * Spreadsheet model shared by the XLSX and CSV readers and the grid view.
 * All sizes are in "sheet pixels": Excel's 96-dpi pixels. The view maps 1 sheet pixel to 1 dp at 100%.
 */

class Font(
    val sizePx: Float,
    val bold: Boolean,
    val italic: Boolean,
    val underline: Boolean,
    val strike: Boolean,
    /** ARGB. */
    val color: Int,
)

/** [style]: 0 none, 1 thin, 2 medium, 3 thick, 4 dashed, 5 dotted, 6 double, 7 hair. */
class BorderSide(val style: Int, val color: Int)

class Borders(val left: BorderSide?, val right: BorderSide?, val top: BorderSide?, val bottom: BorderSide?)

object HAlign { const val GENERAL = 0; const val LEFT = 1; const val CENTER = 2; const val RIGHT = 3; const val FILL = 4; const val JUSTIFY = 5; const val CENTER_ACROSS = 6 }
object VAlign { const val BOTTOM = 0; const val CENTER = 1; const val TOP = 2 }

class CellStyle(
    /** Excel number format code, or a [CellFormatter] marker for locale-dependent built-ins. */
    val numFmt: String,
    val font: Font,
    /** ARGB, 0 = no fill. */
    val fill: Int,
    val borders: Borders?,
    val hAlign: Int,
    val vAlign: Int,
    val wrap: Boolean,
    val indent: Int,
)

class SheetRef(val name: String, val part: String)

class Workbook(
    val sheets: List<SheetRef>,
    val styles: Array<CellStyle>,
    val date1904: Boolean,
    /** Index into [sheets] of the tab that was open when the file was saved. */
    val activeSheet: Int,
)

object CellType {
    const val EMPTY: Byte = 0
    const val NUMBER: Byte = 1
    const val STRING: Byte = 2
    const val BOOL: Byte = 3
    const val ERROR: Byte = 4
    /** CSV text that looks like a number: shown as typed, but right-aligned. */
    const val NUMERIC_TEXT: Byte = 5
}

/** One row with its non-empty (or styled) cells, sorted by column. */
class Row(
    val index: Int,
    /** Sheet pixels; NaN = sheet default; 0 = hidden. */
    val height: Float,
    val cols: IntArray,
    val types: ByteArray,
    val nums: DoubleArray,
    val strs: Array<String?>,
    val styles: IntArray,
)

/** Columns [first]..[last] (inclusive, 0-based) share [width] sheet pixels; 0 = hidden. */
class ColRange(val first: Int, val last: Int, val width: Float)

class SheetHeader(
    val defaultColW: Float,
    val defaultRowH: Float,
    val colRanges: List<ColRange>,
    val frozenRows: Int,
    val frozenCols: Int,
    val showGrid: Boolean,
    /** From the sheet's dimension tag, so scrolling bounds are known before all rows arrive. */
    val dimRows: Int,
    val dimCols: Int,
)

/** A batch of rows streamed from the reader. The first carries [header]; the last has [done]. */
class SheetChunk(
    val header: SheetHeader?,
    val rows: List<Row>,
    /** Merged ranges as (row0, col0, row1, col1), inclusive; only on the last chunk. */
    val merges: List<IntArray>?,
    val done: Boolean,
)

/** Excel's 64 legacy indexed colours (ARGB). */
val INDEXED_COLORS = intArrayOf(
    0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFF00.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(),
    0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFF00.toInt(), 0xFFFF00FF.toInt(), 0xFF00FFFF.toInt(),
    0xFF800000.toInt(), 0xFF008000.toInt(), 0xFF000080.toInt(), 0xFF808000.toInt(), 0xFF800080.toInt(), 0xFF008080.toInt(), 0xFFC0C0C0.toInt(), 0xFF808080.toInt(),
    0xFF9999FF.toInt(), 0xFF993366.toInt(), 0xFFFFFFCC.toInt(), 0xFFCCFFFF.toInt(), 0xFF660066.toInt(), 0xFFFF8080.toInt(), 0xFF0066CC.toInt(), 0xFFCCCCFF.toInt(),
    0xFF000080.toInt(), 0xFFFF00FF.toInt(), 0xFFFFFF00.toInt(), 0xFF00FFFF.toInt(), 0xFF800080.toInt(), 0xFF800000.toInt(), 0xFF008080.toInt(), 0xFF0000FF.toInt(),
    0xFF00CCFF.toInt(), 0xFFCCFFFF.toInt(), 0xFFCCFFCC.toInt(), 0xFFFFFF99.toInt(), 0xFF99CCFF.toInt(), 0xFFFF99CC.toInt(), 0xFFCC99FF.toInt(), 0xFFFFCC99.toInt(),
    0xFF3366FF.toInt(), 0xFF33CCCC.toInt(), 0xFF99CC00.toInt(), 0xFFFFCC00.toInt(), 0xFFFF9900.toInt(), 0xFFFF6600.toInt(), 0xFF666699.toInt(), 0xFF969696.toInt(),
    0xFF003366.toInt(), 0xFF339966.toInt(), 0xFF003300.toInt(), 0xFF333300.toInt(), 0xFF993300.toInt(), 0xFF993366.toInt(), 0xFF333399.toInt(), 0xFF333333.toInt(),
)

/** "A" -> 0, "AB" -> 27. */
fun columnIndex(letters: CharSequence): Int {
    var n = 0
    for (ch in letters) {
        val c = ch.uppercaseChar()
        if (c !in 'A'..'Z') break
        n = n * 26 + (c - 'A' + 1)
    }
    return n - 1
}

/** 0 -> "A", 27 -> "AB". */
fun columnName(index: Int): String {
    val sb = StringBuilder()
    var n = index + 1
    while (n > 0) {
        val r = (n - 1) % 26
        sb.append('A' + r)
        n = (n - 1) / 26
    }
    return sb.reverse().toString()
}

/** "B12" -> (row 11, col 1); missing parts give -1. */
fun parseCellRef(ref: String): Pair<Int, Int> {
    var i = 0
    while (i < ref.length && ref[i].isLetter()) i++
    val col = if (i > 0) columnIndex(ref.substring(0, i)) else -1
    val row = ref.substring(i).toIntOrNull()?.minus(1) ?: -1
    return row to col
}
