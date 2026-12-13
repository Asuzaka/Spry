package app.fastdoc.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Draws a spreadsheet the way Excel lays it out: real column widths and row heights, fills, fonts,
 * borders, merged cells, text running over empty neighbours, frozen rows and columns, and fixed
 * column letters and row numbers. One sheet pixel is one dp at 100%. Rows can keep arriving while
 * the sheet is on screen.
 */
class GridView(context: Context) : View(context) {

    interface Listener {
        /** A cell was tapped ([ref] like "B12" and its shown text), or the selection was cleared (nulls). */
        fun onCellTapped(ref: String?, text: String?)
        fun onGridDrawn()
    }

    var listener: Listener? = null
    private val density = resources.displayMetrics.density

    // ---------------- sheet data ----------------
    private var styles: Array<CellStyle> = emptyArray()
    private var date1904 = false
    private var hdr: SheetHeader? = null
    private val rows = ArrayList<Row>()
    private var merges: List<IntArray> = emptyList()
    private var done = false
    private var contentRows = 0
    private var contentCols = 0
    var sheetIndex = 0
        private set

    // ---------------- geometry, in sheet pixels ----------------
    private var defRowH = 20f
    private var defColW = 64f
    /** rowY[i] = top of row i for i in 0..knownRows. */
    private var rowY = FloatArray(256)
    private var knownRows = 0
    /** colX[i] = left of column i for i in 0..colCount. */
    private var colX = FloatArray(1)
    private var colCount = 0
    private var fRows = 0
    private var fCols = 0

    // ---------------- view state ----------------
    private var zoom = 1f
    private var scrollXs = 0f
    private var scrollYs = 0f
    private var pendingAnchor: Anchor? = null
    /** True until the first zoom is picked for a sheet opened without a saved position. */
    private var autoZoom = false
    private var drawnReported = false
    private var selR = -1
    private var selC = -1
    private val s get() = zoom * density

    // ---------------- paints ----------------
    private val fill = Paint()
    private val line = Paint().apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fm = Paint.FontMetrics()
    private val headerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        color = HEADER_TEXT
        textAlign = Paint.Align.CENTER
    }
    private val typefaces = arrayOf(
        Typeface.DEFAULT, Typeface.create(Typeface.DEFAULT, Typeface.BOLD),
        Typeface.create(Typeface.DEFAULT, Typeface.ITALIC), Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC),
    )
    private val dashed = DashPathEffect(floatArrayOf(3f * density, 2f * density), 0f)
    private val dotted = DashPathEffect(floatArrayOf(1f * density, 1.5f * density), 0f)
    /** Excel's widths assume Calibri, whose digits are narrower than the phone's font: shrink text to match. */
    private val fontScale: Float = run {
        val p = Paint().apply { textSize = 100f }
        (CALIBRI_DIGIT_EM / (p.measureText("0") / 100f)).coerceIn(0.7f, 1.1f)
    }
    private val colHeaderH = 22f * density
    private var rowHeaderW = 40f * density

    private class FRow(val text: Array<String?>, val color: IntArray)
    private val formatCache = LruCache<Int, FRow>(3000)

    // ================================================================ data in

    fun setWorkbook(wb: Workbook) {
        styles = wb.styles
        date1904 = wb.date1904
    }

    fun clear() {
        resetSheet()
        styles = emptyArray()
        invalidate()
    }

    /** Starts showing sheet [index]; rows follow through [addChunk]. */
    fun beginSheet(index: Int, anchor: Anchor?) {
        resetSheet()
        sheetIndex = index
        zoom = anchor?.zoom?.coerceIn(MIN_ZOOM, MAX_ZOOM) ?: 1f
        pendingAnchor = anchor
        autoZoom = anchor == null
        invalidate()
    }

    private fun resetSheet() {
        animator?.cancel()
        scroller.forceFinished(true)
        hdr = null
        rows.clear()
        merges = emptyList()
        done = false
        contentRows = 0
        contentCols = 0
        knownRows = 0
        rowY[0] = 0f
        colCount = 0
        colX = FloatArray(1)
        fRows = 0
        fCols = 0
        scrollXs = 0f
        scrollYs = 0f
        selR = -1
        selC = -1
        pendingAnchor = null
        drawnReported = false
        formatCache.evictAll()
    }

    fun addChunk(chunk: SheetChunk) {
        chunk.header?.let { h ->
            hdr = h
            defRowH = h.defaultRowH.takeIf { it > 0f } ?: 20f
            defColW = h.defaultColW.takeIf { it > 0f } ?: 64f
        }
        if (hdr == null) return
        var rebuild = false
        for (r in chunk.rows) if (!addRow(r)) rebuild = true
        if (rebuild) rebuildRows()
        chunk.merges?.let { list ->
            merges = list
            for (m in list) {
                contentRows = max(contentRows, m[2] + 1)
                contentCols = max(contentCols, m[3] + 1)
            }
        }
        if (chunk.done) done = true
        rebuildCols()
        updateRowHeader()
        pickZoom()
        updateFrozen()
        applyAnchor()
        clampScroll()
        invalidate()
    }

    /** Returns false when the row arrived out of order and row positions must be rebuilt. */
    private fun addRow(r: Row): Boolean {
        var inOrder = true
        val last = rows.lastOrNull()
        if (last == null || r.index > last.index) {
            rows.add(r)
        } else {
            val at = findRowIndex(r.index)
            if (at >= 0) rows[at] = r else rows.add(-at - 1, r)
            inOrder = false
        }
        var has = false
        for (i in r.cols.indices) {
            val st = styles.getOrNull(r.styles[i])
            if (r.types[i] != CellType.EMPTY || (st != null && (st.fill != 0 || st.borders != null))) {
                contentCols = max(contentCols, r.cols[i] + 1)
                has = true
            }
        }
        if (has) contentRows = max(contentRows, r.index + 1)
        if (inOrder && r.index >= knownRows) extendRows(r.index, heightOf(r)) else return false
        return true
    }

    private fun heightOf(r: Row) = if (r.height.isNaN()) defRowH else r.height

    private fun extendRows(index: Int, h: Float) {
        if (index + 2 > rowY.size) rowY = rowY.copyOf(max(index + 2, rowY.size * 2))
        for (i in knownRows until index) rowY[i + 1] = rowY[i] + defRowH
        rowY[index + 1] = rowY[index] + h
        knownRows = index + 1
    }

    private fun rebuildRows() {
        knownRows = 0
        rowY[0] = 0f
        for (r in rows) extendRows(r.index, heightOf(r))
    }

    private fun rebuildCols() {
        val h = hdr ?: return
        val target = min(XlsxReader.MAX_COLS, max(usedCols, h.frozenCols) + 64)
        if (target == colCount) return
        val widths = FloatArray(target) { defColW }
        for (range in h.colRanges) {
            for (c in max(0, range.first)..min(range.last, target - 1)) widths[c] = range.width
        }
        colX = FloatArray(target + 1)
        for (c in 0 until target) colX[c + 1] = colX[c] + widths[c]
        colCount = target
    }

    private val usedRows get() = if (done) contentRows else max(contentRows, min(hdr?.dimRows ?: 0, XlsxReader.MAX_ROWS))
    private val usedCols get() = if (done) contentCols else max(contentCols, min(hdr?.dimCols ?: 0, 256))

    private fun updateRowHeader() {
        val digits = max(3, (usedRows + 100).toString().length)
        rowHeaderW = headerText.measureText("0".repeat(digits)) + 12f * density
    }

    /** A sheet a little wider than the screen opens zoomed out just enough to fit; wider ones open at 100%. */
    private fun pickZoom() {
        if (!autoZoom || width == 0 || hdr == null) return
        autoZoom = false
        val sheetW = colLeft(max(usedCols, 1)) + 8f
        val fit = (width - rowHeaderW) / density / sheetW
        zoom = if (fit in FIT_MIN_ZOOM..1f) fit else 1f
    }

    /** Frozen panes that would take most of a phone screen are ignored, as Excel's mobile app does. */
    private fun updateFrozen() {
        val h = hdr ?: return
        fRows = h.frozenRows
        fCols = h.frozenCols
        if (width == 0) return
        if (colLeft(fCols) * s > (width - rowHeaderW) * 0.6f) fCols = 0
        if (rowTop(fRows) * s > (height - colHeaderH) * 0.6f) fRows = 0
    }

    // ================================================================ geometry

    private fun rowTop(r: Int): Float =
        if (r <= knownRows) rowY[r] else rowY[knownRows] + (r - knownRows) * defRowH

    private fun rowAt(y: Float): Int {
        if (y <= 0f) return 0
        val end = rowY[knownRows]
        if (y >= end) return knownRows + floor((y - end) / defRowH).toInt()
        var lo = 0
        var hi = knownRows - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (rowY[mid] <= y) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun colLeft(c: Int): Float =
        if (c <= colCount) colX[c] else colX[colCount] + (c - colCount) * defColW

    private fun colAt(x: Float): Int {
        if (x <= 0f) return 0
        val end = colX[colCount]
        if (x >= end) return colCount + floor((x - end) / defColW).toInt()
        var lo = 0
        var hi = colCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (colX[mid] <= x) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun findRowIndex(index: Int): Int {
        var lo = 0
        var hi = rows.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = rows[mid].index
            if (v < index) lo = mid + 1 else if (v > index) hi = mid - 1 else return mid
        }
        return -(lo + 1)
    }

    private fun rowData(r: Int): Row? = findRowIndex(r).let { if (it >= 0) rows[it] else null }

    private fun cellIndex(row: Row, col: Int): Int = java.util.Arrays.binarySearch(row.cols, col)

    private fun maxScrollX(): Float {
        val total = colLeft(max(usedCols, fCols)) + 16f
        return max(0f, total - (width - rowHeaderW) / s)
    }

    private fun maxScrollY(): Float {
        val total = rowTop(max(usedRows, fRows)) + 16f
        return max(0f, total - (height - colHeaderH) / s)
    }

    private fun clampScroll() {
        scrollXs = scrollXs.coerceIn(0f, maxScrollX())
        scrollYs = scrollYs.coerceIn(0f, maxScrollY())
    }

    private fun applyAnchor() {
        val a = pendingAnchor ?: return
        if (width == 0) return
        scrollXs = a.xFrac
        scrollYs = a.frac
        val fits = a.frac <= maxScrollY() && a.xFrac <= maxScrollX()
        if (fits || done) pendingAnchor = null
    }

    fun anchor(): Anchor? = if (hdr == null) null else
        pendingAnchor ?: Anchor(sheetIndex, scrollYs, zoom, scrollXs)

    // ================================================================ drawing

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        pickZoom()
        updateFrozen()
        applyAnchor()
        clampScroll()
    }

    // Visible rows and columns of the area being drawn: index, screen start, screen size.
    private var vr = IntArray(128); private var vry = FloatArray(128); private var vrh = FloatArray(128); private var nvr = 0
    private var vc = IntArray(64); private var vcx = FloatArray(64); private var vcw = FloatArray(64); private var nvc = 0
    private val areaMerges = ArrayList<IntArray>()

    override fun onDraw(c: Canvas) {
        c.drawColor(PAPER)
        if (hdr == null) return
        val x0 = rowHeaderW
        val y0 = colHeaderH
        val w = width.toFloat()
        val h = height.toFloat()
        val fw = colLeft(fCols) * s
        val fh = rowTop(fRows) * s
        val sx = colLeft(fCols) + scrollXs
        val sy = rowTop(fRows) + scrollYs

        drawArea(c, x0 + fw, y0 + fh, w, h, sx, sy, fRows, Int.MAX_VALUE, fCols, Int.MAX_VALUE)
        if (fRows > 0) drawArea(c, x0 + fw, y0, w, y0 + fh, sx, 0f, 0, fRows, fCols, Int.MAX_VALUE)
        if (fCols > 0) drawArea(c, x0, y0 + fh, x0 + fw, h, 0f, sy, fRows, Int.MAX_VALUE, 0, fCols)
        if (fRows > 0 && fCols > 0) drawArea(c, x0, y0, x0 + fw, y0 + fh, 0f, 0f, 0, fRows, 0, fCols)

        line.pathEffect = null
        line.color = FROZEN_LINE
        line.strokeWidth = max(1f, density)
        if (fRows > 0) c.drawLine(x0, y0 + fh, w, y0 + fh, line)
        if (fCols > 0) c.drawLine(x0 + fw, y0, x0 + fw, h, line)

        drawColHeaders(c, x0 + fw, w, sx, fCols, Int.MAX_VALUE)
        if (fCols > 0) drawColHeaders(c, x0, x0 + fw, 0f, 0, fCols)
        drawRowHeaders(c, y0 + fh, h, sy, fRows, Int.MAX_VALUE)
        if (fRows > 0) drawRowHeaders(c, y0, y0 + fh, 0f, 0, fRows)
        fill.color = HEADER_BG
        c.drawRect(0f, 0f, x0, y0, fill)
        line.color = HEADER_LINE
        line.strokeWidth = 1f
        c.drawLine(0f, y0, w, y0, line)
        c.drawLine(x0, 0f, x0, h, line)

        a11y.contentChanged()
        if (!drawnReported && (rows.isNotEmpty() || done)) {
            drawnReported = true
            listener?.onGridDrawn()
        }
    }

    private fun collectArea(top: Float, bottom: Float, left: Float, right: Float, sx0: Float, sy0: Float, rMin: Int, rMax: Int, cMin: Int, cMax: Int) {
        val s = s
        nvr = 0
        var r = max(rMin, rowAt(sy0))
        val yEnd = sy0 + (bottom - top) / s
        while (r < rMax && r < XlsxReader.MAX_ROWS) {
            val t = rowTop(r)
            if (t >= yEnd) break
            if (nvr == vr.size) { vr = vr.copyOf(nvr * 2); vry = vry.copyOf(nvr * 2); vrh = vrh.copyOf(nvr * 2) }
            vr[nvr] = r; vry[nvr] = top + (t - sy0) * s; vrh[nvr] = (rowTop(r + 1) - t) * s
            nvr++; r++
        }
        nvc = 0
        var col = max(cMin, colAt(sx0))
        val xEnd = sx0 + (right - left) / s
        while (col < cMax && col < XlsxReader.MAX_COLS) {
            val l = colLeft(col)
            if (l >= xEnd) break
            if (nvc == vc.size) { vc = vc.copyOf(nvc * 2); vcx = vcx.copyOf(nvc * 2); vcw = vcw.copyOf(nvc * 2) }
            vc[nvc] = col; vcx[nvc] = left + (l - sx0) * s; vcw[nvc] = (colLeft(col + 1) - l) * s
            nvc++; col++
        }
        areaMerges.clear()
        if (nvr > 0 && nvc > 0) {
            val r0 = vr[0]; val r1 = vr[nvr - 1]; val c0 = vc[0]; val c1 = vc[nvc - 1]
            for (m in merges) if (m[0] <= r1 && m[2] >= r0 && m[1] <= c1 && m[3] >= c0) areaMerges += m
        }
    }

    private fun mergeAt(r: Int, col: Int): IntArray? {
        for (m in areaMerges) if (r >= m[0] && r <= m[2] && col >= m[1] && col <= m[3]) return m
        return null
    }

    private fun drawArea(c: Canvas, left: Float, top: Float, right: Float, bottom: Float,
                         sx0: Float, sy0: Float, rMin: Int, rMax: Int, cMin: Int, cMax: Int) {
        if (right <= left || bottom <= top) return
        collectArea(top, bottom, left, right, sx0, sy0, rMin, rMax, cMin, cMax)
        if (nvr == 0 || nvc == 0) return
        val s = s
        c.save()
        c.clipRect(left, top, right, bottom)
        val gridOn = hdr?.showGrid != false
        val firstCol = vc[0]
        val lastCol = vc[nvc - 1]
        fun sxOf(col: Int) = left + (colLeft(col) - sx0) * s
        fun syOf(row: Int) = top + (rowTop(row) - sy0) * s

        // 1. Gridlines
        if (gridOn) {
            line.pathEffect = null
            line.color = GRID
            line.strokeWidth = 1f
            val xr = min(right, vcx[nvc - 1] + vcw[nvc - 1])
            val yb = min(bottom, vry[nvr - 1] + vrh[nvr - 1])
            for (i in 0 until nvr) if (vrh[i] > 0f) c.drawLine(left, vry[i] + vrh[i], xr, vry[i] + vrh[i], line)
            for (i in 0 until nvc) if (vcw[i] > 0f) c.drawLine(vcx[i] + vcw[i], top, vcx[i] + vcw[i], yb, line)
        }

        // 2. Cell fills
        for (i in 0 until nvr) {
            if (vrh[i] <= 0f) continue
            val row = rowData(vr[i]) ?: continue
            var k = cellIndex(row, firstCol).let { if (it < 0) -it - 1 else it }
            while (k < row.cols.size && row.cols[k] <= lastCol) {
                val st = styles.getOrNull(row.styles[k])
                if (st != null && st.fill != 0) {
                    val x = sxOf(row.cols[k])
                    fill.color = st.fill
                    c.drawRect(x, vry[i], sxOf(row.cols[k] + 1), vry[i] + vrh[i], fill)
                }
                k++
            }
        }

        // 3. Merged areas: one fill over the whole area hides the inner gridlines.
        for (m in areaMerges) {
            val st = rowData(m[0])?.let { row -> cellIndex(row, m[1]).takeIf { it >= 0 }?.let { styles.getOrNull(row.styles[it]) } }
            fill.color = st?.fill?.takeIf { it != 0 } ?: PAPER
            c.drawRect(sxOf(m[1]), syOf(m[0]), sxOf(m[3] + 1), syOf(m[2] + 1), fill)
        }

        // 4. Text. Cells left of the view are included so their overflowing text still shows.
        val scanFrom = max(0, firstCol - OVERFLOW_SCAN)
        for (i in 0 until nvr) {
            if (vrh[i] <= 0f) continue
            val r = vr[i]
            val row = rowData(r) ?: continue
            var k = cellIndex(row, scanFrom).let { if (it < 0) -it - 1 else it }
            val fr = formatted(row)
            while (k < row.cols.size && row.cols[k] <= lastCol) {
                val col = row.cols[k]
                if (row.types[k] != CellType.EMPTY && col >= cMin && col < cMax && mergeAt(r, col) == null) {
                    val cx = sxOf(col)
                    val cw = sxOf(col + 1) - cx
                    if (cw > 0f) drawCellText(c, row, k, fr, cx, vry[i], cw, vrh[i], left, right, sx0, cMin, cMax)
                }
                k++
            }
        }
        for (m in areaMerges) {
            val row = rowData(m[0]) ?: continue
            val k = cellIndex(row, m[1])
            if (k < 0 || row.types[k] == CellType.EMPTY) continue
            val x = sxOf(m[1]); val y = syOf(m[0])
            drawCellText(c, row, k, formatted(row), x, y, sxOf(m[3] + 1) - x, syOf(m[2] + 1) - y, x, sxOf(m[3] + 1), sx0, cMin, cMax, merged = true)
        }

        // 5. Borders
        for (i in 0 until nvr) {
            if (vrh[i] <= 0f) continue
            val row = rowData(vr[i]) ?: continue
            var k = cellIndex(row, firstCol).let { if (it < 0) -it - 1 else it }
            while (k < row.cols.size && row.cols[k] <= lastCol) {
                val b = styles.getOrNull(row.styles[k])?.borders
                if (b != null) {
                    val x = sxOf(row.cols[k]); val xr = sxOf(row.cols[k] + 1)
                    val y = vry[i]; val yb = y + vrh[i]
                    if (xr > x) {
                        b.top?.let { drawBorder(c, it, x, y, xr, y, horizontal = true) }
                        b.bottom?.let { drawBorder(c, it, x, yb, xr, yb, horizontal = true) }
                        b.left?.let { drawBorder(c, it, x, y, x, yb, horizontal = false) }
                        b.right?.let { drawBorder(c, it, xr, y, xr, yb, horizontal = false) }
                    }
                }
                k++
            }
        }

        // 6. Selection
        if (selR >= 0) {
            val m = merges.firstOrNull { selR >= it[0] && selR <= it[2] && selC >= it[1] && selC <= it[3] }
            val r0 = m?.get(0) ?: selR; val c0 = m?.get(1) ?: selC
            val r1 = (m?.get(2) ?: selR) + 1; val c1 = (m?.get(3) ?: selC) + 1
            if (r1 > rMin && r0 < rMax && c1 > cMin && c0 < cMax) {
                line.pathEffect = null
                line.color = SELECT
                line.strokeWidth = 2f * density
                c.drawRect(sxOf(c0), syOf(r0), sxOf(c1), syOf(r1), line)
            }
        }
        c.restore()
    }

    private fun drawBorder(c: Canvas, b: BorderSide, x0: Float, y0: Float, x1: Float, y1: Float, horizontal: Boolean) {
        val unit = max(1f, density * zoom * 0.75f)
        line.color = b.color
        line.pathEffect = when (b.style) { 4 -> dashed; 5 -> dotted; else -> null }
        when (b.style) {
            6 -> { // double
                line.strokeWidth = max(1f, unit * 0.7f)
                val g = max(1.5f, unit * 1.2f)
                if (horizontal) { c.drawLine(x0, y0 - g, x1, y1 - g, line); c.drawLine(x0, y0 + g, x1, y1 + g, line) }
                else { c.drawLine(x0 - g, y0, x1 - g, y1, line); c.drawLine(x0 + g, y0, x1 + g, y1, line) }
                return
            }
            7 -> line.strokeWidth = 1f
            2 -> line.strokeWidth = max(2f, unit * 2f)
            3 -> line.strokeWidth = max(3f, unit * 3f)
            else -> line.strokeWidth = unit
        }
        c.drawLine(x0, y0, x1, y1, line)
    }

    private fun drawCellText(
        c: Canvas, row: Row, k: Int, fr: FRow, cx: Float, cy: Float, cw: Float, ch: Float,
        areaLeft: Float, areaRight: Float, sx0: Float, cMin: Int, cMax: Int, merged: Boolean = false,
    ) {
        var t = fr.text[k] ?: return
        if (t.isEmpty()) return
        val s = s
        val st = styles.getOrNull(row.styles[k])
        val font = st?.font
        val size = (font?.sizePx ?: DEFAULT_FONT_PX) * fontScale * s
        if (size < 3f) return
        text.textSize = size
        text.typeface = typefaces[(if (font?.bold == true) 1 else 0) or (if (font?.italic == true) 2 else 0)]
        text.isUnderlineText = font?.underline == true
        text.isStrikeThruText = font?.strike == true
        text.color = fr.color[k].takeIf { it != 0 } ?: font?.color ?: 0xFF000000.toInt()
        text.getFontMetrics(fm)
        val type = row.types[k]
        val isNumber = type == CellType.NUMBER
        val align = when (st?.hAlign ?: HAlign.GENERAL) {
            HAlign.GENERAL -> when (type) {
                CellType.NUMBER, CellType.NUMERIC_TEXT -> HAlign.RIGHT
                CellType.BOOL, CellType.ERROR -> HAlign.CENTER
                else -> HAlign.LEFT
            }
            HAlign.CENTER_ACROSS -> HAlign.CENTER
            HAlign.FILL -> HAlign.LEFT
            else -> st!!.hAlign
        }
        val pad = 2f * s
        val indent = (st?.indent ?: 0) * 9f * s
        val wrap = st?.wrap == true || st?.hAlign == HAlign.JUSTIFY

        if (wrap) {
            val lines = wrapLines(t, cw - 2 * pad - indent, ((ch / (fm.descent - fm.ascent)) + 1).toInt().coerceAtLeast(1))
            val lh = fm.descent - fm.ascent
            val blockH = lines.size * lh
            val startY = when (st?.vAlign ?: VAlign.BOTTOM) {
                VAlign.TOP -> cy + pad
                VAlign.CENTER -> cy + (ch - blockH) / 2
                else -> cy + ch - pad - blockH
            }
            c.save()
            c.clipRect(cx, cy, cx + cw, cy + ch)
            for ((n, ln) in lines.withIndex()) {
                val w = text.measureText(ln)
                val x = when (align) {
                    HAlign.RIGHT -> cx + cw - pad - indent - w
                    HAlign.CENTER -> cx + (cw - w) / 2
                    else -> cx + pad + indent
                }
                c.drawText(ln, x, startY + n * lh - fm.ascent, text)
            }
            c.restore()
            return
        }

        if (t.indexOf('\n') >= 0) t = t.replace('\n', ' ')
        var w = text.measureText(t)
        if (isNumber && w > cw - 2 * pad && !merged) {
            val hw = text.measureText("#")
            val n = ((cw - 2 * pad) / hw).toInt()
            if (n <= 0) return
            t = "#".repeat(n)
            w = hw * n
        }
        val x = when (align) {
            HAlign.RIGHT -> cx + cw - pad - indent - w
            HAlign.CENTER -> cx + (cw - w) / 2
            else -> cx + pad + indent
        }
        // Where the text may run: text spills into empty neighbours; numbers and merged cells don't.
        var clipL = cx
        var clipR = cx + cw
        val spills = !merged && !isNumber && type != CellType.BOOL && type != CellType.ERROR
        if (spills && (x < cx || x + w > cx + cw)) {
            if (x + w > cx + cw) clipR = spillLimit(row, k, +1, cMin, cMax, sx0, areaLeft, areaRight)
            if (x < cx) clipL = spillLimit(row, k, -1, cMin, cMax, sx0, areaLeft, areaRight)
        }
        val baseline = when (st?.vAlign ?: VAlign.BOTTOM) {
            VAlign.TOP -> cy + pad - fm.ascent
            VAlign.CENTER -> cy + ch / 2 - (fm.ascent + fm.descent) / 2
            else -> cy + ch - pad * 0.75f - fm.descent
        }
        val needsClip = x < clipL || x + w > clipR || (fm.descent - fm.ascent) > ch
        if (needsClip) {
            c.save()
            c.clipRect(clipL, cy, clipR, cy + ch)
            c.drawText(t, x, baseline, text)
            c.restore()
        } else {
            c.drawText(t, x, baseline, text)
        }
    }

    /** Screen x up to which a cell's text may run in [dir]: until the next filled or merged cell. */
    private fun spillLimit(row: Row, k: Int, dir: Int, cMin: Int, cMax: Int, sx0: Float, areaLeft: Float, areaRight: Float): Float {
        val s = s
        var j = k + dir
        var stop = if (dir > 0) min(cMax, row.cols[k] + OVERFLOW_SCAN) else max(cMin, row.cols[k] - OVERFLOW_SCAN)
        while (j in row.cols.indices) {
            if (row.types[j] != CellType.EMPTY) {
                stop = if (dir > 0) min(stop, row.cols[j]) else max(stop, row.cols[j] + 1)
                break
            }
            j += dir
        }
        for (m in areaMerges) if (row.index >= m[0] && row.index <= m[2]) {
            if (dir > 0 && m[1] > row.cols[k]) stop = min(stop, m[1])
            if (dir < 0 && m[3] < row.cols[k]) stop = max(stop, m[3] + 1)
        }
        val x = areaLeft + (colLeft(stop) - sx0) * s
        return if (dir > 0) min(x, areaRight) else max(x, areaLeft)
    }

    private fun wrapLines(t: String, maxW: Float, maxLines: Int): List<String> {
        val out = ArrayList<String>()
        if (maxW <= 1f) return listOf(t)
        for (para in t.split('\n')) {
            var start = 0
            if (para.isEmpty()) { out += ""; continue }
            while (start < para.length && out.size < maxLines) {
                var n = text.breakText(para, start, para.length, true, maxW, null)
                if (n <= 0) n = 1
                var end = start + n
                if (end < para.length) {
                    val sp = para.lastIndexOf(' ', end - 1)
                    if (sp > start) end = sp + 1
                }
                out += para.substring(start, end).trimEnd()
                start = end
                while (start < para.length && para[start] == ' ') start++
            }
            if (out.size >= maxLines) break
        }
        return out
    }

    private fun formatted(row: Row): FRow {
        formatCache.get(row.index)?.let { if (it.text.size == row.cols.size) return it }
        val n = row.cols.size
        val texts = arrayOfNulls<String>(n)
        val colors = IntArray(n)
        for (i in 0 until n) {
            val fmt = styles.getOrNull(row.styles[i])?.numFmt ?: "General"
            when (row.types[i]) {
                CellType.NUMBER -> { texts[i] = CellFormatter.format(row.nums[i], fmt, date1904); colors[i] = CellFormatter.color }
                CellType.STRING -> { texts[i] = CellFormatter.formatText(row.strs[i] ?: "", fmt); colors[i] = CellFormatter.color }
                CellType.BOOL -> texts[i] = if (row.nums[i] != 0.0) "TRUE" else "FALSE"
                CellType.ERROR, CellType.NUMERIC_TEXT -> texts[i] = row.strs[i]
            }
        }
        return FRow(texts, colors).also { formatCache.put(row.index, it) }
    }

    private fun drawColHeaders(c: Canvas, left: Float, right: Float, sx0: Float, cMin: Int, cMax: Int) {
        if (right <= left) return
        val s = s
        c.save()
        c.clipRect(left, 0f, right, colHeaderH)
        fill.color = HEADER_BG
        c.drawRect(left, 0f, right, colHeaderH, fill)
        line.pathEffect = null
        line.color = HEADER_LINE
        line.strokeWidth = 1f
        var col = max(cMin, colAt(sx0))
        val textY = colHeaderH / 2 - (headerText.ascent() + headerText.descent()) / 2
        while (col < cMax && col < XlsxReader.MAX_COLS) {
            val x = left + (colLeft(col) - sx0) * s
            if (x >= right) break
            val w = (colLeft(col + 1) - colLeft(col)) * s
            if (w > 0f) {
                if (col == selC) { fill.color = HEADER_SELECTED; c.drawRect(x, 0f, x + w, colHeaderH, fill) }
                c.drawLine(x + w, 0f, x + w, colHeaderH, line)
                val label = columnName(col)
                if (headerText.measureText(label) < w) c.drawText(label, x + w / 2, textY, headerText)
            }
            col++
        }
        c.restore()
    }

    private fun drawRowHeaders(c: Canvas, top: Float, bottom: Float, sy0: Float, rMin: Int, rMax: Int) {
        if (bottom <= top) return
        val s = s
        c.save()
        c.clipRect(0f, top, rowHeaderW, bottom)
        fill.color = HEADER_BG
        c.drawRect(0f, top, rowHeaderW, bottom, fill)
        line.pathEffect = null
        line.color = HEADER_LINE
        line.strokeWidth = 1f
        val half = (headerText.ascent() + headerText.descent()) / 2
        var r = max(rMin, rowAt(sy0))
        while (r < rMax && r < XlsxReader.MAX_ROWS) {
            val y = top + (rowTop(r) - sy0) * s
            if (y >= bottom) break
            val h = (rowTop(r + 1) - rowTop(r)) * s
            if (h > 0f) {
                if (r == selR) { fill.color = HEADER_SELECTED; c.drawRect(0f, y, rowHeaderW, y + h, fill) }
                c.drawLine(0f, y + h, rowHeaderW, y + h, line)
                if (h > headerText.textSize * 0.8f) c.drawText((r + 1).toString(), rowHeaderW / 2, y + h / 2 - half, headerText)
            }
            r++
        }
        c.restore()
    }

    // ================================================================ touch

    private val scroller = OverScroller(context)
    private var lock = 0 // 0 undecided, 1 vertical, 2 horizontal, 3 free
    private var scaling = false
    private var animator: ValueAnimator? = null

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            lock = 0
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling || hdr == null) return false
            if (lock == 0) lock = when {
                abs(dy) > abs(dx) * 1.7f -> 1
                abs(dx) > abs(dy) * 1.7f -> 2
                else -> 3
            }
            scrollBySheet(if (lock == 1) 0f else dx, if (lock == 2) 0f else dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaling || hdr == null) return false
            val s = s
            scroller.fling(
                (scrollXs * s).toInt(), (scrollYs * s).toInt(),
                if (lock == 1) 0 else -vx.toInt(), if (lock == 2) 0 else -vy.toInt(),
                0, (maxScrollX() * s).toInt(), 0, (maxScrollY() * s).toInt(),
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            tap(e.x, e.y)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (hdr == null) return false
            animateZoom(if (zoom < 1.4f) 2f else 1f, e.x, e.y)
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (hdr == null) return false
            scaling = true
            animator?.cancel()
            scroller.forceFinished(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            setZoom(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            refreeze()
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXs = scroller.currX / s
            scrollYs = scroller.currY / s
            postInvalidateOnAnimation()
        }
    }

    // ---------------- accessibility ----------------

    private val a11y = A11y(this, ::a11yItems) { forward ->
        val before = scrollYs
        scrollBySheet(0f, (if (forward) 1 else -1) * (height - colHeaderH) * 0.8f)
        scrollYs != before
    }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    override fun dispatchHoverEvent(e: MotionEvent) = a11y.hover(e) || super.dispatchHoverEvent(e)

    /** Non-empty cells on screen, row by row, read as "B3, text". Ids are row * 1024 + column. */
    private fun a11yItems(): List<A11y.Item> {
        val out = ArrayList<A11y.Item>()
        if (hdr == null || width == 0) return out
        val s = s
        val x0 = rowHeaderW
        val y0 = colHeaderH
        val fw = colLeft(fCols) * s
        val fh = rowTop(fRows) * s
        val sx = colLeft(fCols) + scrollXs
        val sy = rowTop(fRows) + scrollYs
        // Row bands (frozen rows, then the scrolled ones), each with column bands.
        val rowBands = listOf(Triple(y0, y0 + fh, 0f) to (0 until fRows), Triple(y0 + fh, height.toFloat(), sy) to (fRows until Int.MAX_VALUE))
        val colBands = listOf(Triple(x0, x0 + fw, 0f) to (0 until fCols), Triple(x0 + fw, width.toFloat(), sx) to (fCols until Int.MAX_VALUE))
        for ((rb, rRange) in rowBands) {
            if (rRange.isEmpty() || rb.second <= rb.first) continue
            var r = max(rRange.first, rowAt(rb.third))
            while (r <= rRange.last && out.size < 400) {
                val top = rb.first + (rowTop(r) - rb.third) * s
                if (top >= rb.second) break
                val bottom = rb.first + (rowTop(r + 1) - rb.third) * s
                val row = rowData(r)
                if (row != null && bottom > rb.first) {
                    val f = formatted(row)
                    for ((cb, cRange) in colBands) {
                        if (cRange.isEmpty() || cb.second <= cb.first) continue
                        for (k in row.cols.indices) {
                            val col = row.cols[k]
                            if (col !in cRange) continue
                            val t = f.text[k]
                            if (t.isNullOrEmpty()) continue
                            val left = cb.first + (colLeft(col) - cb.third) * s
                            val right = cb.first + (colLeft(col + 1) - cb.third) * s
                            if (right <= cb.first || left >= cb.second) continue
                            val rect = android.graphics.Rect(
                                max(left, cb.first).toInt(), max(top, rb.first).toInt(),
                                min(right, cb.second).toInt(), min(bottom, rb.second).toInt(),
                            )
                            out += A11y.Item(r * 1024 + min(col, 1023), "${columnName(col)}${r + 1}, $t", rect)
                        }
                    }
                }
                r++
            }
        }
        return out
    }

    private fun scrollBySheet(dx: Float, dy: Float) {
        scrollXs += dx / s
        scrollYs += dy / s
        clampScroll()
        invalidate()
    }

    /** Changes zoom keeping the sheet point under (fx, fy) still. */
    private fun setZoom(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (nz == zoom) return
        val old = s
        val sheetX = colLeft(fCols) + scrollXs + (fx - rowHeaderW - colLeft(fCols) * old) / old
        val sheetY = rowTop(fRows) + scrollYs + (fy - colHeaderH - rowTop(fRows) * old) / old
        zoom = nz
        val ns = s
        scrollXs = sheetX - colLeft(fCols) - (fx - rowHeaderW - colLeft(fCols) * ns) / ns
        scrollYs = sheetY - rowTop(fRows) - (fy - colHeaderH - rowTop(fRows) * ns) / ns
        clampScroll()
        invalidate()
    }

    private fun refreeze() {
        val oldR = fRows
        val oldC = fCols
        updateFrozen()
        // Keep the same sheet position on screen when panes turn on or off.
        if (oldC != fCols) scrollXs += colLeft(oldC) - colLeft(fCols)
        if (oldR != fRows) scrollYs += rowTop(oldR) - rowTop(fRows)
        clampScroll()
        invalidate()
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { setZoom(it.animatedValue as Float, fx, fy) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) = refreeze()
            })
            start()
        }
    }

    private fun tap(x: Float, y: Float) {
        if (hdr == null || x < rowHeaderW || y < colHeaderH) return
        val s = s
        val fw = colLeft(fCols) * s
        val fh = rowTop(fRows) * s
        val sheetX = if (fCols > 0 && x < rowHeaderW + fw) (x - rowHeaderW) / s else colLeft(fCols) + scrollXs + (x - rowHeaderW - fw) / s
        val sheetY = if (fRows > 0 && y < colHeaderH + fh) (y - colHeaderH) / s else rowTop(fRows) + scrollYs + (y - colHeaderH - fh) / s
        var r = rowAt(sheetY)
        var col = colAt(sheetX)
        merges.firstOrNull { r >= it[0] && r <= it[2] && col >= it[1] && col <= it[3] }?.let { r = it[0]; col = it[1] }
        if (r == selR && col == selC) {
            selR = -1; selC = -1
            listener?.onCellTapped(null, null)
        } else {
            selR = r; selC = col
            val row = rowData(r)
            val k = row?.let { cellIndex(it, col) } ?: -1
            val shown = if (row != null && k >= 0) formatted(row).text[k] else null
            listener?.onCellTapped(columnName(col) + (r + 1), shown)
        }
        invalidate()
    }

    private companion object {
        const val MIN_ZOOM = 0.3f
        const val MAX_ZOOM = 4f
        const val FIT_MIN_ZOOM = 0.75f
        const val OVERFLOW_SCAN = 40
        const val DEFAULT_FONT_PX = 11f * 4f / 3f
        /** Calibri's digit width as a fraction of its size: 7 px at 11 pt (14.67 px). */
        const val CALIBRI_DIGIT_EM = 7f / (11f * 4f / 3f)
        const val PAPER = 0xFFFFFFFF.toInt()
        const val GRID = 0xFFE1E3E6.toInt()
        const val HEADER_BG = 0xFFF1F3F4.toInt()
        const val HEADER_SELECTED = 0xFFD3E3FD.toInt()
        const val HEADER_LINE = 0xFFC4C7CC.toInt()
        const val HEADER_TEXT = 0xFF5F6368.toInt()
        const val FROZEN_LINE = 0xFF9AA0A6.toInt()
        const val SELECT = 0xFF1A73E8.toInt()
    }
}
