package app.spry

/*
 * A word-processing document as a list of blocks, laid out onto fixed pages by [WordPages].
 * Lengths are in layout units of 1/96 inch (Word twips / 15); font sizes are in points.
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

/** A hard page break. */
object PageBreak : Block()

/** Page size and margins, in layout units. */
class PageSetup private constructor(
    val width: Float, val height: Float, val top: Float, val bottom: Float, val left: Float, val right: Float,
) {
    companion object {
        /** A4 with Word's default 2.54 cm margins. */
        val A4 = PageSetup(11906f / 15f, 16838f / 15f, 96f, 96f, 96f, 96f)

        /** A sane setup from a file's values: odd sizes fall back to A4, margins leave room for text. */
        fun of(w: Float, h: Float, top: Float, bottom: Float, left: Float, right: Float): PageSetup {
            if (w !in 96f..4000f || h !in 96f..6000f) return A4
            val l = left.coerceIn(0f, w * 0.4f); val r = right.coerceIn(0f, w * 0.4f)
            val t = top.coerceIn(0f, h * 0.4f); val b = bottom.coerceIn(0f, h * 0.4f)
            return PageSetup(w, h, t, b, l, r)
        }
    }
}

/** The end of a section: the blocks before it (back to the previous one) use [page]. */
class SectionEnd(val page: PageSetup, val newPage: Boolean) : Block()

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
