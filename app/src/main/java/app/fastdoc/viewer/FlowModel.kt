package app.fastdoc.viewer

/*
 * A reflowable document (DOCX for now): a list of blocks laid out top to bottom at the screen's
 * width. Lengths are in dp at 100% zoom (Word twips / 15); font sizes are in points.
 */

sealed class Block

object Align { const val LEFT = 0; const val CENTER = 1; const val RIGHT = 2; const val JUSTIFY = 3 }

object Family { const val SANS = 0; const val SERIF = 1; const val MONO = 2 }

/** A border line; [widthPt] 0 means "explicitly none". */
class BorderLine(val widthPt: Float, val color: Int, val double: Boolean = false)

class Para(
    /** Text with character spans; sizes are relative to [sizePt]. */
    val text: CharSequence,
    val align: Int,
    val indLeft: Float,
    val indRight: Float,
    /** Positive: extra indent of the first line. Negative: hanging indent. */
    val firstLine: Float,
    val before: Float,
    val after: Float,
    val lineMult: Float,
    val sizePt: Float,
    val family: Int,
    /** List number or bullet, drawn in the hanging indent. */
    val label: String?,
    val shading: Int,
    val borderTop: BorderLine?,
    val borderBottom: BorderLine?,
    val styleId: String?,
    /** Word's "don't add space between paragraphs of the same style". */
    val contextual: Boolean,
) : Block()

class ImageBlock(val part: String, val widthDp: Float, val heightDp: Float, val align: Int) : Block()

/** A page or section break: drawn as a gap between "pages". */
object PageBreak : Block()

class TableBorders(
    val top: BorderLine?, val left: BorderLine?, val bottom: BorderLine?, val right: BorderLine?,
    val insideH: BorderLine?, val insideV: BorderLine?,
)

class Table(
    /** Column widths in dp. */
    val grid: FloatArray,
    val rows: List<TRow>,
    val align: Int,
    val indent: Float,
    val borders: TableBorders?,
) : Block()

class TRow(val cells: List<TCell>, val minHeight: Float, val exact: Boolean, val gridBefore: Int)

class TCell(
    val blocks: List<Block>,
    val gridSpan: Int,
    /** 0 none, 1 starts a vertical merge, 2 continues the one above. */
    val vMerge: Int,
    val fill: Int,
    /** Per side, null = take the table's. */
    val top: BorderLine?, val left: BorderLine?, val bottom: BorderLine?, val right: BorderLine?,
    /** 0 top, 1 center, 2 bottom. */
    val vAlign: Int,
)

class FlowChunk(val blocks: List<Block>, val done: Boolean)
