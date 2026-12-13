package app.fastdoc.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Shows a reflowable document as one long column at the screen's width. Blocks are laid out
 * lazily: the ones on screen first, the rest a few milliseconds at a time in the background, with
 * estimated heights until then. Pinch changes the text size and reflows; the scroll thumb on the
 * right can be dragged through long documents.
 */
class FlowView(context: Context) : View(context) {

    interface Listener {
        fun onFlowDrawn()
        fun onImageNeeded(part: String, maxWidth: Int)
    }

    var listener: Listener? = null
    private val density = resources.displayMetrics.density
    private val fontScale = resources.configuration.fontScale

    // ---------------- content ----------------
    private val blocks = ArrayList<Block>()
    private val boxes = ArrayList<Box?>()
    private var heights = FloatArray(256)
    private var tops = FloatArray(257)
    private var topsValid = 0
    private var done = false
    private var contentW = 0f
    private var laidWidth = -1f
    private var scanFrom = 0

    // ---------------- view state ----------------
    private var zoom = 1f
    private var anchorIndex = 0
    /** Offset of the screen top from the anchor block's top; negative only in the top padding. */
    private var anchorOffset = 0f
    private var scrollXv = 0f

    // ---------------- accessibility ----------------
    private val a11y = A11y(this, ::a11yItems) { forward ->
        val moved = setScroll(scrollPos() + (if (forward) 1 else -1) * height * 0.8f)
        if (moved) invalidate()
        moved
    }
    private var pendingAnchor: Anchor? = null
    private var drawnReported = false

    /** Side margin; on wide screens it grows so lines stay a readable length. */
    private val margin get() = max(16f * density, (width - MAX_COLUMN_DP * density) / 2f)
    private val padTop = 12f * density
    private val padBottom = 48f * density
    private val pt get() = density * 4f / 3f * zoom * fontScale
    private val dz get() = density * zoom

    // ---------------- paints and caches ----------------
    private val fill = Paint()
    private val line = Paint().apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val images = object : LruCache<String, Bitmap>(max(8 shl 20, (Runtime.getRuntime().maxMemory() / 6).toInt())) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val requested = HashSet<String>()
    private val failed = HashSet<String>()

    // ================================================================ input

    fun clear() {
        blocks.clear()
        boxes.clear()
        topsValid = 0
        done = false
        contentW = 0f
        laidWidth = -1f
        scanFrom = 0
        anchorIndex = 0
        anchorOffset = -padTop
        scrollXv = 0f
        pendingAnchor = null
        drawnReported = false
        images.evictAll()
        requested.clear()
        failed.clear()
        scroller.forceFinished(true)
        removeCallbacks(layoutMore)
        invalidate()
    }

    fun begin(anchor: Anchor?) {
        clear()
        zoom = anchor?.zoom?.coerceIn(MIN_ZOOM, MAX_ZOOM) ?: 1f
        pendingAnchor = anchor
    }

    fun addChunk(chunk: FlowChunk) {
        for (b in chunk.blocks) {
            // No break at the very start, and never two in a row.
            if (b === PageBreak && (blocks.isEmpty() || blocks.last() === PageBreak)) continue
            val i = blocks.size
            blocks += b
            boxes += null
            if (i >= heights.size) {
                heights = heights.copyOf(heights.size * 2)
                tops = tops.copyOf(heights.size + 1)
            }
            heights[i] = if (laidWidth > 0f) estimate(b, laidWidth) else 0f
        }
        if (chunk.done) {
            done = true
            while (blocks.isNotEmpty() && blocks.last() === PageBreak) { blocks.removeAt(blocks.size - 1); boxes.removeAt(boxes.size - 1) }
        }
        applyAnchor()
        scheduleLayout()
        invalidate()
    }

    fun onImage(part: String, width: Int, bitmap: Bitmap?) {
        val key = "$part@$width"
        if (bitmap != null) images.put(key, bitmap) else failed += key
        invalidate()
    }

    fun anchor(): Anchor? {
        if (blocks.isEmpty()) return null
        pendingAnchor?.let { return it }
        val h = heights[anchorIndex]
        return Anchor(anchorIndex, if (h > 0f) (anchorOffset / h).coerceIn(-1f, 1f) else 0f, zoom, 0f)
    }

    private fun applyAnchor() {
        val a = pendingAnchor ?: return
        if (laidWidth <= 0f) return
        if (a.page >= blocks.size && !done) return
        pendingAnchor = null
        if (blocks.isEmpty()) return
        anchorIndex = a.page.coerceIn(0, blocks.size - 1)
        ensureBox(anchorIndex)
        anchorOffset = a.frac * heights[anchorIndex]
    }

    // ================================================================ geometry

    private fun top(i: Int): Float {
        if (i > topsValid) {
            for (j in topsValid until i) tops[j + 1] = tops[j] + heights[j]
            topsValid = i
        }
        return tops[i]
    }

    private fun setHeight(i: Int, h: Float) {
        if (heights[i] != h) {
            heights[i] = h
            if (topsValid > i) topsValid = i
        }
    }

    private fun scrollPos() = padTop + top(anchorIndex) + anchorOffset

    private fun maxScroll() = max(0f, padTop + top(blocks.size) + padBottom - height)

    private fun setScroll(s0: Float): Boolean {
        if (blocks.isEmpty()) return false
        val before = scrollPos()
        val s = s0.coerceIn(0f, maxScroll())
        val y = s - padTop
        // Largest i with top(i) <= y.
        top(blocks.size)
        var lo = 0
        var hi = blocks.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (tops[mid] <= y) lo = mid else hi = mid - 1
        }
        anchorIndex = lo
        anchorOffset = y - tops[lo]
        return abs(scrollPos() - before) > 0.5f
    }

    private fun contentWidth() = max(1f, width - 2 * margin)

    // ================================================================ layout

    private abstract class Box {
        var w = 0f
        var h = 0f
        abstract fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float)
    }

    private fun ensureBox(i: Int): Box {
        boxes[i]?.let { return it }
        val b = layoutBlock(blocks[i], laidWidth, blocks.getOrNull(i - 1), blocks.getOrNull(i + 1))
        boxes[i] = b
        setHeight(i, b.h)
        if (b.w > contentW) contentW = b.w
        return b
    }

    private fun relayoutAll() {
        val frac = if (blocks.isNotEmpty() && heights[anchorIndex] > 0f) anchorOffset / heights[anchorIndex] else 0f
        laidWidth = contentWidth()
        contentW = 0f
        for (i in boxes.indices) boxes[i] = null
        for (i in blocks.indices) heights[i] = estimate(blocks[i], laidWidth)
        topsValid = 0
        scanFrom = 0
        if (pendingAnchor != null) applyAnchor()
        else if (blocks.isNotEmpty()) {
            ensureBox(anchorIndex)
            anchorOffset = if (anchorIndex == 0 && frac < 0f) -padTop else frac * heights[anchorIndex]
        }
        scrollXv = 0f
        scheduleLayout()
    }

    private val layoutMore = Runnable { layoutSome() }

    private fun scheduleLayout() {
        removeCallbacks(layoutMore)
        if (laidWidth > 0f) post(layoutMore)
    }

    /** Lays out unlaid blocks for a few milliseconds, then yields to input and drawing. */
    private fun layoutSome() {
        val t0 = SystemClock.uptimeMillis()
        val n = blocks.size
        var i = scanFrom
        while (i < n && boxes[i] != null) i++
        while (i < n && SystemClock.uptimeMillis() - t0 < 6) {
            if (boxes[i] == null) ensureBox(i)
            i++
        }
        scanFrom = i
        if (i < n) post(layoutMore)
        invalidate()
    }

    private fun estimate(b: Block, w: Float): Float = when (b) {
        is Para -> {
            val size = b.sizePt * pt
            val avail = max(size * 8, w - (b.indLeft + b.indRight) * dz)
            val lines = max(1, ceil(b.text.length * size * 0.5f / avail).toInt())
            (b.before + b.after) * dz + lines * size * 1.2f * b.lineMult
        }
        is ImageBlock -> imageSize(b, w).second + 8f * density
        is PageBreak -> BREAK_DP * density
        is Table -> {
            val colW = w / max(1, b.grid.size)
            b.rows.sumOf { r ->
                r.cells.maxOfOrNull { c -> c.blocks.sumOf { estimate(it, colW * c.gridSpan).toDouble() } }?.plus(3.0 * dz) ?: 0.0
            }.toFloat()
        }
    }

    private fun layoutBlock(b: Block, w: Float, prev: Block?, next: Block?): Box = when (b) {
        is Para -> layoutPara(b, w, prev, next)
        is ImageBlock -> {
            val (iw, ih) = imageSize(b, w)
            val dx = when (b.align) { Align.CENTER -> (w - iw) / 2; Align.RIGHT -> w - iw; else -> 0f }
            ImageBox(b.part, iw, ih, dx, 4f * density).also { it.w = iw + dx; it.h = ih + 8f * density }
        }
        is PageBreak -> BreakBox().also { it.h = BREAK_DP * density; it.w = 0f }
        is Table -> layoutTable(b, w)
    }

    private fun imageSize(b: ImageBlock, w: Float): Pair<Float, Float> {
        var iw = b.widthDp * dz
        var ih = b.heightDp * dz
        if (iw > w) { ih *= w / iw; iw = w }
        return iw to ih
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
                c.drawRect(x + bandLeft, ty - 2f * density, x + bandRight, tb + 2f * density, fill)
            }
            para.borderTop?.let { drawLine(c, it, x + bandLeft, ty - 3f * density, x + bandRight, ty - 3f * density) }
            para.borderBottom?.let { drawLine(c, it, x + bandLeft, tb + 3f * density, x + bandRight, tb + 3f * density) }
            c.save()
            c.translate(x + dx, ty)
            layout.draw(c)
            c.restore()
        }
    }

    private fun layoutPara(p: Para, w: Float, prev: Block?, next: Block?): Box {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = p.sizePt * pt
            typeface = TYPEFACES[p.family]
            color = 0xFF000000.toInt()
        }
        // Indents shrink with the width: a page's indents would eat a narrow table cell.
        val dz = dz * min(1f, w / (PHONE_WIDTH_DP * density))
        val left = min(max(0f, p.indLeft * dz), w * 0.45f)
        val right = min(max(0f, p.indRight * dz), w * 0.3f)
        val first = p.firstLine * dz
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
        var before = if (sameStyle(prev)) 0f else p.before * dz
        val after = if (sameStyle(next)) 0f else p.after * dz
        if (p.borderTop != null) before += 6f * density
        val extra = if (p.borderBottom != null) 6f * density else 0f
        return ParaBox(layout, boxLeft, before, p, left - hang, w - right).also {
            it.w = w
            it.h = before + layout.height + after + extra
        }
    }

    // ---------------- images, breaks ----------------

    private inner class ImageBox(val part: String, val iw: Float, val ih: Float, val dx: Float, val dy: Float) : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            val reqW = (ceil(min(iw, 2048f) / 256f) * 256f).toInt().coerceAtLeast(256)
            val key = "$part@$reqW"
            val bmp = images.get(key)
            val rect = RectF(x + dx, y + dy, x + dx + iw, y + dy + ih)
            if (bmp != null) {
                c.drawBitmap(bmp, null, rect, bitmapPaint)
                return
            }
            fill.color = PLACEHOLDER
            c.drawRect(rect, fill)
            if (key !in failed && requested.add(key)) listener?.onImageNeeded(part, reqW)
        }
    }

    private inner class BreakBox : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            fill.color = BREAK_COLOR
            c.drawRect(0f, y + 8f * density, width.toFloat(), y + h - 8f * density, fill)
        }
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

    private inner class TableBox(val cells: List<CellBox>, val pad: Float, val padV: Float) : Box() {
        override fun draw(c: Canvas, x: Float, y: Float, clipTop: Float, clipBottom: Float) {
            for (cb in cells) {
                val cy = y + cb.y
                if (cy > clipBottom || cy + cb.h < clipTop) continue
                if (cb.cell.fill != 0 && cb.cell.fill != PAPER) {
                    fill.color = cb.cell.fill
                    c.drawRect(x + cb.x, cy, x + cb.x + cb.w, cy + cb.h, fill)
                }
                val inner = cb.h - 2 * padV
                val off = when (cb.cell.vAlign) { 1 -> (inner - cb.contentH) / 2; 2 -> inner - cb.contentH; else -> 0f }.coerceAtLeast(0f)
                for ((box, by) in cb.content) {
                    val yy = cy + padV + off + by
                    if (yy > clipBottom || yy + box.h < clipTop) continue
                    box.draw(c, x + cb.x + pad, yy, clipTop, clipBottom)
                }
            }
            for (cb in cells) {
                val cy = y + cb.y
                if (cy > clipBottom || cy + cb.h < clipTop) continue
                val l = x + cb.x; val r = l + cb.w; val b = cy + cb.h
                cb.top?.let { drawLine(c, it, l, cy, r, cy) }
                cb.bottom?.let { drawLine(c, it, l, b, r, b) }
                cb.left?.let { drawLine(c, it, l, cy, l, b) }
                cb.right?.let { drawLine(c, it, r, cy, r, b) }
            }
        }
    }

    /** Lays out a list of blocks (a table cell) top to bottom; returns the boxes with their y. */
    private fun layoutList(list: List<Block>, w: Float): Pair<List<Pair<Box, Float>>, Float> {
        val out = ArrayList<Pair<Box, Float>>(list.size)
        var y = 0f
        for ((k, b) in list.withIndex()) {
            if (b === PageBreak) continue
            val box = layoutBlock(b, w, list.getOrNull(k - 1), list.getOrNull(k + 1))
            out += box to y
            y += box.h
        }
        return out to y
    }

    private fun layoutTable(t: Table, avail: Float): Box {
        val n = t.grid.size
        val dz = dz
        val g = FloatArray(n) { t.grid[it] * dz }
        var total = g.sum()
        val minW = 28f * density
        if (total > avail) {
            val s = avail / total
            for (k in g.indices) g[k] = max(g[k] * s, minW)
            total = g.sum()
        }
        val indent = max(0f, t.indent * dz)
        val x0 = when (t.align) {
            Align.CENTER -> max(0f, (avail - total) / 2)
            Align.RIGHT -> max(0f, avail - total)
            else -> if (total + indent <= avail) indent else 0f
        }
        val colX = FloatArray(n + 1)
        for (k in 0 until n) colX[k + 1] = colX[k] + g[k]
        val pad = 4f * dz
        val padV = 2f * dz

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
            val minH = row.minHeight * dz
            rowH[r] = if (row.exact && minH > 0f) minH else max(max(tallest, minH), 2 * padV + 4f * density)
        }
        // A vertically merged cell taller than its rows stretches the last of them.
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
        return TableBox(cells, pad, padV).also {
            it.w = x0 + total
            it.h = rowY[rows.size] + 6f * density
        }
    }

    private fun drawLine(c: Canvas, b: BorderLine, x0: Float, y0: Float, x1: Float, y1: Float) {
        line.color = b.color
        val wpx = max(1f, b.widthPt * density * 4f / 3f * zoom * 0.75f)
        if (b.double) {
            line.strokeWidth = max(1f, wpx * 0.5f)
            val g = max(1.5f, wpx)
            if (y0 == y1) { c.drawLine(x0, y0 - g, x1, y1 - g, line); c.drawLine(x0, y0 + g, x1, y1 + g, line) }
            else { c.drawLine(x0 - g, y0, x1 - g, y1, line); c.drawLine(x0 + g, y0, x1 + g, y1, line) }
        } else {
            line.strokeWidth = wpx
            c.drawLine(x0, y0, x1, y1, line)
        }
    }

    // ================================================================ drawing

    override fun onDraw(c: Canvas) {
        c.drawColor(PAPER)
        if (width == 0) return
        if (laidWidth != contentWidth()) relayoutAll()
        if (blocks.isEmpty()) return
        if (pinching) {
            c.save()
            c.scale(pinchScale, pinchScale, pinchFx, pinchFy)
        }
        // The anchor block may have changed size since its estimate; keep the screen on it.
        ensureBox(anchorIndex)
        // While pinching out, more of the document shows than the unscaled screen.
        val vTop = if (pinching) pinchFy - pinchFy / pinchScale else 0f
        val vBottom = if (pinching) pinchFy + (height - pinchFy) / pinchScale else height.toFloat()
        val s = scrollPos()
        var i = anchorIndex
        while (i > 0 && padTop + top(i) - s > vTop) i--
        while (i < blocks.size) {
            val box = ensureBox(i)
            val y = padTop + top(i) - s
            if (y > vBottom) break
            if (y + box.h >= vTop) box.draw(c, margin - scrollXv, y, vTop, vBottom)
            i++
        }
        if (pinching) c.restore()
        drawThumb(c)
        a11y.contentChanged()
        if (!drawnReported) {
            drawnReported = true
            listener?.onFlowDrawn()
        }
    }

    // ---------------- scroll thumb ----------------

    private var thumbShownAt = 0L
    private var dragging = false
    private var dragGrab = 0f
    private val thumbMin = 48f * density

    private fun thumbUseful() = done && top(blocks.size) > height * 3f

    private fun thumbRect(): RectF {
        val total = maxScroll()
        val th = max(thumbMin, height * height / (top(blocks.size) + padTop + padBottom))
        val ty = if (total > 0f) scrollPos() / total * (height - th) else 0f
        return RectF(width - 8f * density, ty, width - 2f * density, ty + th)
    }

    private fun drawThumb(c: Canvas) {
        if (!thumbUseful()) return
        val age = SystemClock.uptimeMillis() - thumbShownAt
        if (!dragging && age > THUMB_MS) return
        val alpha = if (dragging) 1f else ((THUMB_MS - age) / 300f).coerceIn(0f, 1f)
        val r = thumbRect()
        if (dragging) r.left -= 4f * density
        fill.color = 0x8A000000.toInt()
        fill.alpha = (0x8A * alpha).toInt()
        c.drawRoundRect(r, 4f * density, 4f * density, fill)
        fill.alpha = 255
        if (!dragging) postInvalidateDelayed(50)
    }

    private fun showThumb() { thumbShownAt = SystemClock.uptimeMillis() }

    // ================================================================ touch

    private val scroller = OverScroller(context)
    private var flingX = 0
    private var flingY = 0
    private var pinching = false
    private var pinchScale = 1f
    private var pinchFx = 0f
    private var pinchFy = 0f

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (pinching) return false
            scrollByPx(dx, dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (pinching) return false
            flingX = 0
            flingY = 0
            scroller.fling(0, 0, -vx.toInt(), -vy.toInt(), Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            setZoom(if (zoom < 1.2f) 1.5f else 1f)
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (blocks.isEmpty()) return false
            pinching = true
            pinchScale = 1f
            pinchFx = d.focusX
            pinchFy = d.focusY
            scroller.forceFinished(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            pinchScale = (pinchScale * d.scaleFactor).coerceIn(MIN_ZOOM / zoom, MAX_ZOOM / zoom)
            invalidate()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            pinching = false
            setZoom(zoom * pinchScale)
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (thumbUseful() && e.x > width - 36f * density) {
                val r = thumbRect()
                if (e.y >= r.top - 24f * density && e.y <= r.bottom + 24f * density) {
                    dragging = true
                    dragGrab = e.y - r.top
                    scroller.forceFinished(true)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val r = thumbRect()
                val track = height - r.height()
                if (track > 0f) setScroll((e.y - dragGrab) / track * maxScroll())
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                showThumb()
                invalidate()
                return true
            }
        }
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val dx = scroller.currX - flingX
            val dy = scroller.currY - flingY
            flingX = scroller.currX
            flingY = scroller.currY
            if (!scrollByPx(dx.toFloat(), dy.toFloat())) scroller.forceFinished(true)
            postInvalidateOnAnimation()
        }
    }

    /** Returns false when nothing moved (an edge was reached). */
    private fun scrollByPx(dx: Float, dy: Float): Boolean {
        if (blocks.isEmpty()) return false
        val maxX = max(0f, contentW - contentWidth())
        val oldX = scrollXv
        scrollXv = (scrollXv + dx).coerceIn(0f, maxX)
        val moved = setScroll(scrollPos() + dy) || abs(scrollXv - oldX) > 0.5f
        if (abs(dy) > 0f) showThumb()
        invalidate()
        return moved
    }

    private fun setZoom(z: Float) {
        val nz = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (abs(nz - zoom) < 0.01f) { invalidate(); return }
        zoom = nz
        relayoutAll()
        invalidate()
    }

    private companion object {
        const val MIN_ZOOM = 0.6f
        const val MAX_ZOOM = 3f
        const val BREAK_DP = 28f
        const val PHONE_WIDTH_DP = 320f
        /** About 100 characters of body text per line. */
        const val MAX_COLUMN_DP = 720f
        const val THUMB_MS = 1500L
        const val PAPER = 0xFFFFFFFF.toInt()
        const val BREAK_COLOR = 0xFFE3E5E8.toInt()
        const val PLACEHOLDER = 0xFFEEEFF1.toInt()
        val TYPEFACES = arrayOf(Typeface.SANS_SERIF, Typeface.SERIF, Typeface.MONOSPACE)
    }

    // ================================================================ accessibility

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    override fun dispatchHoverEvent(e: MotionEvent) = a11y.hover(e) || super.dispatchHoverEvent(e)

    /** The blocks on screen, as TalkBack items; ids are block indexes. */
    private fun a11yItems(): List<A11y.Item> {
        val out = ArrayList<A11y.Item>()
        if (blocks.isEmpty() || width == 0) return out
        val s = scrollPos()
        var i = anchorIndex
        while (i > 0 && padTop + top(i) - s > 0f) i--
        while (i < blocks.size) {
            val y = padTop + top(i) - s
            if (y > height) break
            val h = heights[i]
            if (y + h >= 0f) {
                val text = spoken(blocks[i])
                if (text.isNotBlank()) {
                    val x = (margin - scrollXv).toInt()
                    out += A11y.Item(i, text, android.graphics.Rect(x, y.toInt(), x + max(1f, laidWidth).toInt(), (y + h).toInt()))
                }
            }
            i++
        }
        return out
    }

    private fun spoken(b: Block): String = when (b) {
        is Para -> if (b.label.isNullOrEmpty()) b.text.toString() else "${b.label} ${b.text}"
        is ImageBlock -> context.getString(R.string.a11y_picture)
        is Table -> b.rows.joinToString(".\n") { row ->
            row.cells.filter { it.vMerge != 2 }.joinToString(", ") { cell -> cell.blocks.joinToString(" ") { spoken(it) }.trim() }
        }
        else -> ""
    }
}
