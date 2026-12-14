package app.spry

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.util.LruCache
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Lays a word-processing document out once onto fixed pages, the way Word prints it: each
 * section's own page size and margins (A4 when the file gives none). Zooming only scales the
 * finished pages; the text is never re-wrapped to the screen.
 *
 * Paragraphs split between lines and tables between rows; a block taller than a whole page is cut
 * where the page ends. Units are 1/96 inch.
 */
class WordPages(
    blocks: List<Block>,
    /** Decodes a picture at about the given pixel width; called on the render thread. */
    private val loadImage: (part: String, width: Int) -> Bitmap?,
    private val pictureLabel: String,
) : PagedDoc {

    private class Piece(val box: Box, val from: Float, val to: Float, val x: Float, val y: Float)
    private class Page(val setup: PageSetup, val pieces: List<Piece>)

    private val pages = ArrayList<Page>()

    override val count get() = pages.size
    override val pointsPerUnit = 0.75f
    override fun pageWidth(index: Int) = pages[index].setup.width
    override fun pageHeight(index: Int) = pages[index].setup.height

    private val fill = Paint()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val images = object : LruCache<String, Bitmap>(max(8 shl 20, (Runtime.getRuntime().maxMemory() / 8).toInt())) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failedImages = HashSet<String>()
    /** Pixels per unit of the page being drawn: pictures are decoded for it. */
    private var drawScale = 1f

    init {
        paginate(blocks)
    }

    // ================================================================ pagination

    private fun paginate(blocks: List<Block>) {
        var start = 0
        var forceNew = false
        for (i in 0..blocks.size) {
            val b = blocks.getOrNull(i)
            if (b != null && b !is SectionEnd) continue
            val setup = (b as? SectionEnd)?.page ?: lastSetup(blocks, i)
            paginateSection(blocks.subList(start, i), setup, forceNew || pages.isEmpty())
            forceNew = (b as? SectionEnd)?.newPage ?: true
            start = i + 1
        }
        if (pages.isEmpty()) pages += Page(PageSetup.A4, emptyList())
    }

    /** Setup for blocks after the last section end (notes): the last section's, or A4. */
    private fun lastSetup(blocks: List<Block>, end: Int): PageSetup {
        for (k in end - 1 downTo 0) (blocks[k] as? SectionEnd)?.let { return it.page }
        return PageSetup.A4
    }

    private fun paginateSection(list: List<Block>, setup: PageSetup, newPage: Boolean) {
        val contentW = max(48f, setup.width - setup.left - setup.right)
        val contentH = max(48f, setup.height - setup.top - setup.bottom)
        var pieces = ArrayList<Piece>()
        var y = 0f
        // A continuous section goes on filling the previous page when the size matches.
        if (!newPage && pages.isNotEmpty() && sameSize(pages.last().setup, setup)) {
            val last = pages.removeAt(pages.size - 1)
            pieces = ArrayList(last.pieces)
            y = pieces.maxOfOrNull { it.y + it.to - it.from } ?: 0f
        }
        fun flush() {
            pages += Page(setup, pieces)
            pieces = ArrayList()
            y = 0f
        }
        for ((k, b) in list.withIndex()) {
            if (b === PageBreak) {
                if (pieces.isNotEmpty()) flush()
                continue
            }
            if (b is SectionEnd) continue
            val box = layoutBlock(b, contentW, list.getOrNull(k - 1), list.getOrNull(k + 1), contentH)
            var from = 0f
            while (from < box.h - 0.01f) {
                val room = contentH - y
                val rest = box.h - from
                if (rest <= room + 0.5f) {
                    pieces += Piece(box, from, box.h, 0f, y)
                    y += rest
                    break
                }
                // Largest allowed cut that fits on this page.
                var cut = -1f
                for (bp in box.breaks()) if (bp > from + 0.5f && bp - from <= room) cut = bp
                if (cut < 0f) {
                    if (pieces.isNotEmpty()) { flush(); continue }
                    cut = from + room // taller than a page: cut it where the page ends
                }
                pieces += Piece(box, from, cut, 0f, y)
                from = cut
                flush()
            }
        }
        if (pieces.isNotEmpty() || pages.isEmpty()) flush()
    }

    private fun sameSize(a: PageSetup, b: PageSetup) =
        a.width == b.width && a.height == b.height && a.left == b.left && a.right == b.right && a.top == b.top

    // ================================================================ drawing

    override fun draw(c: Canvas, index: Int, scale: Float) {
        val page = pages[index]
        val s = page.setup
        drawScale = scale
        c.save()
        c.scale(scale, scale)
        c.drawColor(PAPER)
        for (p in page.pieces) {
            c.save()
            val top = s.top + p.y
            // Shading and borders may reach a little outside the box; only a cut edge is clipped.
            val clipTop = if (p.from > 0f) top else top - 8f
            val clipBottom = if (p.to < p.box.h) top + (p.to - p.from) else top + (p.to - p.from) + 8f
            c.clipRect(0f, clipTop, s.width, clipBottom)
            p.box.draw(c, s.left + p.x, top - p.from, p.from, p.to)
            c.restore()
        }
        c.restore()
    }

    override fun text(index: Int): List<Pair<RectF, String>> {
        val page = pages[index]
        val s = page.setup
        val out = ArrayList<Pair<RectF, String>>()
        for (p in page.pieces) {
            val t = p.box.spoken(p.from, p.to).trim()
            if (t.isEmpty()) continue
            val top = s.top + p.y
            out += RectF(s.left + p.x, top, s.left + p.x + p.box.w, top + (p.to - p.from)) to t
        }
        return out
    }

    // ================================================================ boxes

    private abstract class Box {
        var w = 0f
        var h = 0f
        /** Draws with the box's top-left at (x, y); only [clipTop]..[clipBottom] (box y) is visible. */
        abstract fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float)
        /** Heights inside the box where a page may end, ascending. */
        open fun breaks(): FloatArray = EMPTY
        /** Text of the part between [from] and [to]. */
        open fun spoken(from: Float, to: Float): String = ""
    }

    private fun layoutBlock(b: Block, w: Float, prev: Block?, next: Block?, maxH: Float): Box = when (b) {
        is Para -> layoutPara(b, w, prev, next)
        is ImageBlock -> {
            var iw = b.widthDp
            var ih = b.heightDp
            if (iw > w) { ih *= w / iw; iw = w }
            if (ih > maxH - 8f) { iw *= (maxH - 8f) / ih; ih = maxH - 8f }
            val dx = when (b.align) { Align.CENTER -> (w - iw) / 2; Align.RIGHT -> w - iw; else -> 0f }
            ImageBox(b.part, iw, ih, dx, 4f).also { it.w = iw + dx; it.h = ih + 8f }
        }
        is Table -> layoutTable(b, w)
        is PageBreak, is SectionEnd -> EmptyBox()
    }

    private class EmptyBox : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {}
    }

    // ---------------- paragraphs ----------------

    private class LabelSpan(val label: String, val firstMargin: Int, val rest: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean) = if (first) firstMargin else rest
        override fun drawLeadingMargin(
            c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
            text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?,
        ) {
            if (first && (text as Spanned).getSpanStart(this) == start) c.drawText(label, x.toFloat(), baseline.toFloat(), p)
        }
    }

    private inner class ParaBox(
        val layout: StaticLayout, val dx: Float, val textTop: Float, val para: Para, val bandLeft: Float, val bandRight: Float,
    ) : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            val ty = y + textTop
            val tb = ty + layout.height
            if (para.shading != 0) {
                fill.color = para.shading
                c.drawRect(x + bandLeft, ty - 2f, x + bandRight, tb + 2f, fill)
            }
            para.borderTop?.let { drawLine(c, it, x + bandLeft, ty - 3f, x + bandRight, ty - 3f) }
            para.borderBottom?.let { drawLine(c, it, x + bandLeft, tb + 3f, x + bandRight, tb + 3f) }
            c.save()
            c.translate(x + dx, ty)
            layout.draw(c)
            c.restore()
        }

        override fun breaks(): FloatArray {
            val n = layout.lineCount
            return FloatArray(n) { textTop + layout.getLineBottom(it) }
        }

        override fun spoken(from: Float, to: Float): String {
            val a = layout.getLineForVertical(max(0, (from - textTop).toInt() + 1))
            val b = layout.getLineForVertical(max(0, (to - textTop).toInt() - 1))
            val text = layout.text.subSequence(layout.getLineStart(a), layout.getLineEnd(b)).toString()
            return if (a == 0 && !para.label.isNullOrEmpty()) "${para.label} $text" else text
        }
    }

    private fun layoutPara(p: Para, w: Float, prev: Block?, next: Block?): Box {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
            textSize = p.sizePt * PT
            typeface = TYPEFACES[p.family]
            color = 0xFF000000.toInt()
        }
        val left = min(max(0f, p.indLeft), w * 0.45f)
        val right = min(max(0f, p.indRight), w * 0.3f)
        val first = p.firstLine
        val hang = min(max(0f, -first), left)
        val boxLeft = left - hang
        val availW = max(w * 0.3f, w - boxLeft - right).toInt()

        val t = SpannableStringBuilder(p.text)
        val nl = t.indexOf('\n')
        val firstEnd = if (nl < 0) t.length else nl + 1
        val flags = Spanned.SPAN_INCLUSIVE_INCLUSIVE
        when {
            p.label != null -> {
                val lw = paint.measureText(p.label) + paint.textSize * 0.4f
                val fm = if (hang > 0f) max(hang, lw) else lw
                t.setSpan(LabelSpan(p.label, fm.toInt(), hang.toInt()), 0, firstEnd, flags)
                if (firstEnd < t.length) t.setSpan(LeadingMarginSpan.Standard(hang.toInt()), firstEnd, t.length, flags)
            }
            first > 0f -> t.setSpan(LeadingMarginSpan.Standard(min(first, w * 0.3f).toInt(), 0), 0, firstEnd, flags)
            hang > 0f -> {
                t.setSpan(LeadingMarginSpan.Standard(0, hang.toInt()), 0, firstEnd, flags)
                if (firstEnd < t.length) t.setSpan(LeadingMarginSpan.Standard(hang.toInt()), firstEnd, t.length, flags)
            }
        }
        val align = when (p.align) {
            Align.CENTER -> Layout.Alignment.ALIGN_CENTER
            Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }
        val builder = StaticLayout.Builder.obtain(t, 0, t.length, paint, availW)
            .setAlignment(align)
            .setLineSpacing(0f, p.lineMult)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        if (p.align == Align.JUSTIFY) builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        val layout = builder.build()

        val sameStyle = { o: Block? -> o is Para && p.contextual && o.contextual && o.styleId == p.styleId }
        var before = if (sameStyle(prev)) 0f else p.before
        val after = if (sameStyle(next)) 0f else p.after
        if (p.borderTop != null) before += 6f
        val extra = if (p.borderBottom != null) 6f else 0f
        return ParaBox(layout, boxLeft, before, p, left - hang, w - right).also {
            it.w = w
            it.h = before + layout.height + after + extra
        }
    }

    // ---------------- images ----------------

    private inner class ImageBox(val part: String, val iw: Float, val ih: Float, val dx: Float, val dy: Float) : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            val rect = RectF(x + dx, y + dy, x + dx + iw, y + dy + ih)
            val px = min(iw * drawScale, 2048f)
            val reqW = (ceil(px / 256f) * 256f).toInt().coerceAtLeast(256)
            val key = "$part@$reqW"
            var bmp = images.get(key)
            if (bmp == null && key !in failedImages) {
                bmp = runCatching { loadImage(part, reqW) }.getOrNull()
                if (bmp != null) images.put(key, bmp) else failedImages += key
            }
            if (bmp != null) c.drawBitmap(bmp, null, rect, bitmapPaint)
            else {
                fill.color = PLACEHOLDER
                c.drawRect(rect, fill)
            }
        }

        override fun spoken(from: Float, to: Float) = pictureLabel
    }

    // ---------------- tables ----------------

    private class CellBox(
        val x: Float, val w: Float, val row: Int, var rowEnd: Int, val cell: TCell,
        val content: List<Pair<Box, Float>>, val contentH: Float,
    ) {
        var y = 0f
        var h = 0f
        var top: BorderLine? = null; var left: BorderLine? = null; var bottom: BorderLine? = null; var right: BorderLine? = null
    }

    private inner class TableBox(val cells: List<CellBox>, val pad: Float, val padV: Float, val rowY: FloatArray) : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            for (cb in cells) {
                if (cb.y > clipBottom || cb.y + cb.h < clipTop) continue
                val cy = y + cb.y
                if (cb.cell.fill != 0 && cb.cell.fill != PAPER) {
                    fill.color = cb.cell.fill
                    c.drawRect(x + cb.x, cy, x + cb.x + cb.w, cy + cb.h, fill)
                }
                val inner = cb.h - 2 * padV
                val off = when (cb.cell.vAlign) { 1 -> (inner - cb.contentH) / 2; 2 -> inner - cb.contentH; else -> 0f }.coerceAtLeast(0f)
                for ((box, by) in cb.content) {
                    val top = cb.y + padV + off + by
                    if (top > clipBottom || top + box.h < clipTop) continue
                    box.draw(c, x + cb.x + pad, y + top, clipTop - top, clipBottom - top)
                }
            }
            for (cb in cells) {
                if (cb.y > clipBottom || cb.y + cb.h < clipTop) continue
                val cy = y + cb.y
                val l = x + cb.x; val r = l + cb.w; val b = cy + cb.h
                cb.top?.let { drawLine(c, it, l, cy, r, cy) }
                cb.bottom?.let { drawLine(c, it, l, b, r, b) }
                cb.left?.let { drawLine(c, it, l, cy, l, b) }
                cb.right?.let { drawLine(c, it, r, cy, r, b) }
            }
        }

        override fun breaks(): FloatArray = rowY.copyOfRange(1, rowY.size)

        override fun spoken(from: Float, to: Float): String {
            val rows = cells.filter { it.y + it.h > from + 0.5f && it.y < to - 0.5f }.groupBy { it.row }
            return rows.toSortedMap().values.joinToString(".\n") { row ->
                row.joinToString(", ") { cb -> cb.content.joinToString(" ") { it.first.spoken(0f, it.first.h) }.trim() }
            }
        }
    }

    /** Lays out a list of blocks (a table cell) top to bottom; returns the boxes with their y. */
    private fun layoutList(list: List<Block>, w: Float): Pair<List<Pair<Box, Float>>, Float> {
        val out = ArrayList<Pair<Box, Float>>(list.size)
        var y = 0f
        for ((k, b) in list.withIndex()) {
            if (b === PageBreak || b is SectionEnd) continue
            val box = layoutBlock(b, w, list.getOrNull(k - 1), list.getOrNull(k + 1), Float.MAX_VALUE)
            out += box to y
            y += box.h
        }
        return out to y
    }

    private fun layoutTable(t: Table, avail: Float): Box {
        val n = t.grid.size
        val g = t.grid.copyOf()
        var total = g.sum()
        val minW = 20f
        if (total > avail) {
            val s = avail / total
            for (k in g.indices) g[k] = max(g[k] * s, minW)
            total = g.sum()
        }
        val indent = t.indent
        val x0 = when (t.align) {
            Align.CENTER -> max(0f, (avail - total) / 2)
            Align.RIGHT -> max(0f, avail - total)
            // Word lets a table hang a little into the left margin; keep that.
            else -> indent.coerceIn(-48f, max(0f, avail - total).coerceAtLeast(-48f))
        }
        val colX = FloatArray(n + 1)
        for (k in 0 until n) colX[k + 1] = colX[k] + g[k]
        val pad = 7.2f
        val padV = 1f

        val cells = ArrayList<CellBox>()
        val open = arrayOfNulls<CellBox>(n)
        val rows = t.rows
        val rowH = FloatArray(rows.size)
        for ((r, row) in rows.withIndex()) {
            var c = row.gridBefore.coerceIn(0, n)
            var tallest = 0f
            for (cell in row.cells) {
                if (c >= n) break
                val span = min(cell.gridSpan, n - c)
                val owner = open[c]
                if (cell.vMerge == 2 && owner != null) {
                    owner.rowEnd = r
                    c += span
                    continue
                }
                val cw = colX[c + span] - colX[c]
                val (content, ch) = layoutList(cell.blocks, max(8f, cw - 2 * pad))
                val cb = CellBox(x0 + colX[c], cw, r, r, cell, content, ch)
                cells += cb
                open[c] = if (cell.vMerge == 1) cb else null
                if (cell.vMerge != 1) tallest = max(tallest, ch + 2 * padV)
                c += span
            }
            val minH = row.minHeight
            rowH[r] = if (row.exact && minH > 0f) minH else max(max(tallest, minH), 2 * padV + 4f)
        }
        for (cb in cells) if (cb.rowEnd > cb.row || cb.cell.vMerge == 1) {
            var sum = 0f
            for (r in cb.row..cb.rowEnd) sum += rowH[r]
            val need = cb.contentH + 2 * padV
            if (need > sum) rowH[cb.rowEnd] += need - sum
        }
        val rowY = FloatArray(rows.size + 1)
        for (r in rows.indices) rowY[r + 1] = rowY[r] + rowH[r]
        val tb = t.borders
        val lastRow = rows.size - 1
        for (cb in cells) {
            cb.y = rowY[cb.row]
            cb.h = rowY[cb.rowEnd + 1] - cb.y
            val firstCol = cb.x <= x0 + 0.5f
            val lastCol = cb.x + cb.w >= x0 + total - 0.5f
            cb.top = (cb.cell.top ?: if (cb.row == 0) tb?.top else tb?.insideH)?.takeIf { it.widthPt > 0f }
            cb.bottom = (cb.cell.bottom ?: if (cb.rowEnd == lastRow) tb?.bottom else tb?.insideH)?.takeIf { it.widthPt > 0f }
            cb.left = (cb.cell.left ?: if (firstCol) tb?.left else tb?.insideV)?.takeIf { it.widthPt > 0f }
            cb.right = (cb.cell.right ?: if (lastCol) tb?.right else tb?.insideV)?.takeIf { it.widthPt > 0f }
        }
        return TableBox(cells, pad, padV, rowY).also {
            it.w = x0 + total
            it.h = rowY[rows.size] + 6f
        }
    }

    private fun drawLine(c: Canvas, b: BorderLine, x0: Float, y0: Float, x1: Float, y1: Float) {
        line.color = b.color
        // At least one device pixel, so hairlines stay visible when zoomed out.
        val w = max(1f / drawScale, b.widthPt * PT)
        if (b.double) {
            line.strokeWidth = max(1f / drawScale, w * 0.5f)
            val g = max(1f, w)
            if (y0 == y1) { c.drawLine(x0, y0 - g, x1, y1 - g, line); c.drawLine(x0, y0 + g, x1, y1 + g, line) }
            else { c.drawLine(x0 - g, y0, x1 - g, y1, line); c.drawLine(x0 + g, y0, x1 + g, y1, line) }
        } else {
            line.strokeWidth = w
            c.drawLine(x0, y0, x1, y1, line)
        }
    }

    private companion object {
        /** Layout units per point. */
        const val PT = 4f / 3f
        const val PAPER = 0xFFFFFFFF.toInt()
        const val PLACEHOLDER = 0xFFEEEFF1.toInt()
        val EMPTY = FloatArray(0)
        val TYPEFACES = arrayOf(Typeface.SANS_SERIF, Typeface.SERIF, Typeface.MONOSPACE)
    }
}
