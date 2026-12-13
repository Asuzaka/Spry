package app.fastdoc.viewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
import kotlin.math.roundToInt

/** Where the reader is: a page, how far down it the top of the screen is, and the zoom. */
data class Anchor(val page: Int, val frac: Float, val zoom: Float, val xFrac: Float)

/**
 * Pages stacked vertically at fit-width, with pinch zoom, double-tap zoom and fling.
 *
 * Each page has a whole-page bitmap at fit-width ("base"). When zoomed in, sharp 512 px tiles
 * are drawn on top of the stretched base; tiles of the previous zoom stay underneath until the
 * new ones arrive, so the picture never goes blank.
 */
class DocumentView(context: Context) : View(context) {

    interface Listener {
        fun onPageChanged(page: Int, count: Int)
        fun onTap()
        fun onFirstDraw(sharp: Boolean)
    }

    var listener: Listener? = null

    private var engine: Engine? = null
    private var gen = 0
    private var count = 0
    private var sizes = FloatArray(0)
    private var pendingSizes: FloatArray? = null
    /** Top of each page in document space (fit-width pixels); one extra entry for the end. */
    private var docTop = FloatArray(1)
    private var docW = 0f

    /** Space kept free for the top bar and the system bars, in screen pixels. */
    private var topMargin = 0f
    private var bottomMargin = 0f
    private val gap = 8 * resources.displayMetrics.density

    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f
    private var level = 0
    private var prevLevel = 0
    private var scaling = false
    private var currentPage = -1
    private var pendingAnchor: Anchor? = null

    private var firstPaintPending = false
    private var reportedFirst = false
    private var reportedSharp = false

    private val maxMem = Runtime.getRuntime().maxMemory()
    private val bases = bitmapCache<Int>((maxMem / 4).toInt())
    private val lowRes = bitmapCache<Int>((maxMem / 32).toInt())
    private val tiles = bitmapCache<TileKey>((maxMem / 6).toInt())

    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pageRect = RectF()
    private val dst = RectF()

    private val scroller = OverScroller(context)
    private var zoomAnimator: ValueAnimator? = null
    private var doubleTapStarted = false
    private var wantedPosted = false

    /**
     * Whole-page bitmaps are capped at this width so that one page always fits in the cache
     * (a 2400 px landscape page would be ~33 MB). Wider views get sharp tiles even at zoom 1.
     */
    private val baseW get() = min(docW, MAX_BASE_WIDTH.toFloat()).toInt()

    // ---------------- public API ----------------

    fun setDocument(engine: Engine, gen: Int, count: Int, sizes: FloatArray, anchor: Anchor?) {
        this.engine = engine
        this.gen = gen
        this.count = count
        this.sizes = sizes
        pendingSizes = null
        clearCaches()
        level = 0; prevLevel = 0
        zoom = 1f; sx = 0f; sy = 0f
        currentPage = -1
        firstPaintPending = true
        reportedFirst = false
        reportedSharp = false
        scroller.forceFinished(true)
        zoomAnimator?.cancel()
        if (width > 0) {
            relayout()
            applyAnchor(anchor ?: Anchor(0, 0f, 1f, 0.5f))
            settleZoom()
        } else {
            pendingAnchor = anchor ?: Anchor(0, 0f, 1f, 0.5f)
        }
        onMoved()
    }

    fun clear() {
        engine = null
        count = 0
        clearCaches()
        invalidate()
    }

    fun updateSizes(newSizes: FloatArray) {
        if (count == 0) return
        if (!scroller.isFinished || scaling) {
            pendingSizes = newSizes  // applied once the fling or pinch ends, so nothing jumps
            return
        }
        applySizes(newSizes)
    }

    fun setMargins(top: Float, bottom: Float) {
        if (top == topMargin && bottom == bottomMargin) return
        val a = if (count > 0 && width > 0) anchor() else null
        topMargin = top
        bottomMargin = bottom
        if (count > 0 && width > 0) {
            relayout()
            a?.let { applyAnchor(it) }
            onMoved()
        }
    }

    fun onRendered(key: TileKey, bitmap: Bitmap) {
        when (key.level) {
            TileKey.LOW_RES -> lowRes.put(key.page, bitmap)
            0 -> bases.put(key.page, bitmap)
            else -> tiles.put(key, bitmap)
        }
        invalidate()
        scheduleWanted()
    }

    // ---------------- accessibility ----------------

    private val pageTexts = LruCache<Int, List<PageText>>(16)
    private val textAsked = HashSet<Int>()
    private val a11y = A11y(this, ::a11yItems) { forward ->
        val before = sy
        sy += (if (forward) 1 else -1) * (height - topMargin - bottomMargin) * 0.85f
        clamp()
        onMoved()
        sy != before
    }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    override fun dispatchHoverEvent(e: MotionEvent) = a11y.hover(e) || super.dispatchHoverEvent(e)

    fun onPageText(page: Int, text: List<PageText>) {
        pageTexts.put(page, text)
        textAsked.remove(page)
        a11y.contentChanged()
    }

    /**
     * For each page on screen: "Page 3 of 120", then its text blocks. Text is fetched from the
     * engine the first time a page is shown while a screen reader is on.
     * Ids: page * 4096 + block, and page * 4096 + 4095 for the page itself.
     */
    private fun a11yItems(): List<A11y.Item> {
        val out = ArrayList<A11y.Item>()
        if (count == 0 || docW <= 0f) return out
        val (first, last) = visibleRange()
        for (i in first..last) {
            val top = docTop[i] * zoom - sy
            val k = docW * zoom / max(1f, sizes[2 * i])
            val pageBox = android.graphics.Rect((-sx).toInt(), top.toInt(), (-sx + docW * zoom).toInt(), (top + pageH(i) * zoom).toInt())
            val text = pageTexts.get(i)
            if (text == null && textAsked.add(i)) engine?.loadText(gen, i)
            val label = context.getString(if (text != null && text.isEmpty()) R.string.a11y_page_no_text else R.string.a11y_page, i + 1, count)
            out += A11y.Item(i * 4096 + 4095, label, android.graphics.Rect(pageBox.left, max(pageBox.top, 0), pageBox.right, min(pageBox.bottom, max(pageBox.top, 0) + (24 * resources.displayMetrics.density).toInt())))
            text?.forEachIndexed { b, t ->
                if (b >= 4095) return@forEachIndexed
                val r = android.graphics.Rect(
                    (-sx + t.bounds.left * k).toInt(), (top + t.bounds.top * k).toInt(),
                    (-sx + t.bounds.right * k).toInt(), (top + t.bounds.bottom * k).toInt(),
                )
                if (r.bottom > 0 && r.top < height) out += A11y.Item(i * 4096 + b, t.text, r)
            }
        }
        return out
    }

    fun goToPage(page: Int) {
        if (count == 0) return
        scroller.forceFinished(true)
        sy = docTop[page.coerceIn(0, count - 1)] * zoom - topMargin
        clamp()
        onMoved()
    }

    fun anchor(): Anchor? {
        if (count == 0 || docW <= 0f) return pendingAnchor
        val docY = (sy + topMargin) / zoom
        val p = pageAt(docY)
        val frac = ((docY - docTop[p]) / pageH(p)).coerceIn(0f, 1f)
        val xFrac = ((sx + width / 2f) / (docW * zoom)).coerceIn(0f, 1f)
        return Anchor(p, frac, zoom, xFrac)
    }

    /** Frees everything that isn't on screen. */
    fun trim() {
        tiles.evictAll()
        lowRes.evictAll()
        val (first, last) = visibleRange()
        bases.snapshot().keys.filter { it < first || it > last }.forEach { bases.remove(it) }
    }

    // ---------------- layout ----------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (count == 0) return
        val a = if (oldw > 0 && docW > 0f) anchor() else pendingAnchor
        pendingAnchor = null
        relayout()
        if (w != oldw) clearCaches()  // bitmaps were made for the old width
        applyAnchor(a ?: Anchor(0, 0f, 1f, 0.5f))
        settleZoom()
        onMoved()
    }

    private fun relayout() {
        docW = width.toFloat()
        docTop = FloatArray(count + 1)
        var y = topMargin
        for (i in 0 until count) {
            docTop[i] = y
            y += pageH(i) + gap
        }
        docTop[count] = y - gap + bottomMargin
    }

    private fun applySizes(newSizes: FloatArray) {
        val a = anchor()
        sizes = newSizes
        relayout()
        a?.let { applyAnchor(it) }
        onMoved()
    }

    private fun applyAnchor(a: Anchor) {
        zoom = a.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val p = a.page.coerceIn(0, count - 1)
        sy = (docTop[p] + a.frac * pageH(p)) * zoom - topMargin
        sx = a.xFrac * docW * zoom - width / 2f
        clamp()
    }

    private fun pageH(i: Int): Float {
        val w = sizes[2 * i]
        val h = sizes[2 * i + 1]
        return if (w > 0f && h > 0f) docW * h / w else docW * 1.414f
    }

    /** Index of the page at a document y, by binary search. */
    private fun pageAt(docY: Float): Int {
        var lo = 0
        var hi = count - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (docTop[mid] <= docY) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun visibleRange(): Pair<Int, Int> {
        if (count == 0) return 0 to -1
        val first = pageAt(sy / zoom)
        var last = first
        while (last + 1 < count && docTop[last + 1] * zoom - sy < height) last++
        return first to last
    }

    private fun clamp() {
        val contentW = docW * zoom
        sx = if (contentW <= width) (contentW - width) / 2f else sx.coerceIn(0f, contentW - width)
        sy = sy.coerceIn(0f, max(0f, docTop[count] * zoom - height))
    }

    private fun maxSy() = max(0f, docTop[count] * zoom - height)

    private fun onMoved() {
        invalidate()
        scheduleWanted()
        if (count == 0 || docW <= 0f) return
        val page = when {
            sy <= 0f -> 0
            sy >= maxSy() - 1f -> count - 1
            else -> pageAt((sy + height / 2f) / zoom)
        }
        a11y.contentChanged()
        if (page != currentPage) {
            currentPage = page
            listener?.onPageChanged(page, count)
        }
    }

    // ---------------- drawing ----------------

    override fun onDraw(canvas: Canvas) {
        if (count == 0 || docW <= 0f) return
        val (first, last) = visibleRange()
        var drewAny = false
        var drewSharp = false
        for (i in first..last) {
            val top = docTop[i] * zoom - sy
            pageRect.set(-sx, top, -sx + docW * zoom, top + pageH(i) * zoom)
            canvas.drawRect(pageRect, pagePaint)
            val base = bases.get(i)
            val bmp = base ?: lowRes.get(i)
            if (bmp != null) {
                canvas.drawBitmap(bmp, null, pageRect, bitmapPaint)
                drewAny = true
                if (base != null) drewSharp = true
            }
            if (prevLevel > 0) drawTiles(canvas, i, prevLevel)
            if (level > 0) drawTiles(canvas, i, level)
        }
        if (drewAny && !reportedFirst) {
            reportedFirst = true
            post { listener?.onFirstDraw(false) }
        }
        if (drewSharp && !reportedSharp) {
            reportedSharp = true
            firstPaintPending = false
            post { listener?.onFirstDraw(true) }
        }
    }

    private fun drawTiles(canvas: Canvas, page: Int, lvl: Int) {
        val k = pageRect.width() / lvl  // screen pixels per tile pixel
        forEachVisibleTile(page, lvl) { tx, ty ->
            val t = tiles.get(TileKey(page, lvl, tx, ty)) ?: return@forEachVisibleTile
            val left = pageRect.left + tx * TILE * k
            val top = pageRect.top + ty * TILE * k
            dst.set(left, top, left + t.width * k, top + t.height * k)
            canvas.drawBitmap(t, null, dst, bitmapPaint)
        }
    }

    /** Calls [block] for every tile of [page] at [lvl] that is on screen; uses the current [pageRect]. */
    private inline fun forEachVisibleTile(page: Int, lvl: Int, block: (Int, Int) -> Unit) {
        val k = pageRect.width() / lvl
        val pageDevH = lvl * pageH(page) / docW
        val x0 = max(0f, -pageRect.left / k)
        val x1 = min(lvl.toFloat(), (width - pageRect.left) / k)
        val y0 = max(0f, -pageRect.top / k)
        val y1 = min(pageDevH, (height - pageRect.top) / k)
        if (x1 <= x0 || y1 <= y0) return
        for (ty in floor(y0 / TILE).toInt()..floor((y1 - 1) / TILE).toInt()) {
            for (tx in floor(x0 / TILE).toInt()..floor((x1 - 1) / TILE).toInt()) block(tx, ty)
        }
    }

    // ---------------- deciding what to render ----------------

    private fun scheduleWanted() {
        if (wantedPosted || engine == null) return
        wantedPosted = true
        postOnAnimation {
            wantedPosted = false
            computeWanted()
        }
    }

    private fun computeWanted() {
        val eng = engine ?: return
        if (count == 0 || docW <= 0f) return
        val jobs = ArrayList<RenderJob>()
        val (first, last) = visibleRange()
        val w = baseW
        val centerY = (sy + height / 2f) / zoom
        val visible = (first..last).sortedBy { abs(docTop[it] + pageH(it) / 2 - centerY) }

        // 1. On open, a quick low-resolution page so something appears at once.
        if (firstPaintPending) {
            val p = visible.first()
            if (bases.get(p) == null && lowRes.get(p) == null) {
                jobs += RenderJob(TileKey(p, TileKey.LOW_RES, 0, 0), (w * LOW_RES_FACTOR).toInt(), 0, 0, 0, 0, true)
            }
        }
        // 2. Whole pages on screen.
        for (p in visible) if (bases.get(p) == null) jobs += RenderJob(TileKey(p, 0, 0, 0), w, 0, 0, 0, 0, true)
        // 3. Sharp tiles for the zoomed view, nearest the centre first.
        if (level > 0 && !scaling) {
            val tileJobs = ArrayList<Pair<Float, RenderJob>>()
            val cx = width / 2f
            val cy = height / 2f
            for (p in first..last) {
                val top = docTop[p] * zoom - sy
                pageRect.set(-sx, top, -sx + docW * zoom, top + pageH(p) * zoom)
                val k = pageRect.width() / level
                forEachVisibleTile(p, level) { tx, ty ->
                    val key = TileKey(p, level, tx, ty)
                    if (tiles.get(key) == null) {
                        val mx = pageRect.left + (tx + 0.5f) * TILE * k - cx
                        val my = pageRect.top + (ty + 0.5f) * TILE * k - cy
                        tileJobs += (mx * mx + my * my) to RenderJob(key, level, tx * TILE, ty * TILE, TILE, TILE, false)
                    }
                }
            }
            tileJobs.sortBy { it.first }
            tileJobs.mapTo(jobs) { it.second }
        }
        // 4. Neighbouring pages, so scrolling finds them ready.
        for (p in listOf(last + 1, first - 1, last + 2, first - 2)) {
            if (p in 0 until count && bases.get(p) == null) jobs += RenderJob(TileKey(p, 0, 0, 0), w, 0, 0, 0, 0, true)
        }
        eng.setWanted(gen, jobs)
    }

    private fun clearCaches() {
        pageTexts.evictAll()
        textAsked.clear()
        bases.evictAll()
        lowRes.evictAll()
        tiles.evictAll()
    }

    // ---------------- gestures ----------------

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            // GestureDetector calls onDown right after onDoubleTap for the same touch:
            // don't cancel the zoom that the double tap has just started.
            if (doubleTapStarted) doubleTapStarted = false else zoomAnimator?.cancel()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (count == 0) return false
            sx += dx
            sy += dy
            clamp()
            onMoved()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (count == 0 || scaling) return false
            val contentW = docW * zoom
            val minX = if (contentW <= width) sx.toInt() else 0
            val maxX = if (contentW <= width) sx.toInt() else (contentW - width).toInt()
            scroller.fling(sx.toInt(), sy.toInt(), -vx.toInt(), -vy.toInt(), minX, maxX, 0, maxSy().toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (count == 0) return false
            animateZoom(if (zoom < 1.5f) DOUBLE_TAP_ZOOM else 1f, e.x, e.y)
            doubleTapStarted = true
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            listener?.onTap()
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (count == 0) return false
            scaling = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAround(d.focusX, d.focusY, zoom * d.scaleFactor)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            scaling = false
            settleZoom()
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat()
            sy = scroller.currY.toFloat()
            clamp()
            onMoved()
            postInvalidateOnAnimation()
        } else {
            pendingSizes?.let { if (!scaling) { pendingSizes = null; applySizes(it) } }
        }
    }

    private fun zoomAround(fx: Float, fy: Float, newZoom: Float) {
        val z = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val docX = (fx + sx) / zoom
        val docY = (fy + sy) / zoom
        zoom = z
        sx = docX * z - fx
        sy = docY * z - fy
        clamp()
        onMoved()
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        zoomAnimator?.cancel()
        zoomAnimator = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { zoomAround(fx, fy, it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = settleZoom()
            })
            start()
        }
    }

    /** After a pinch or zoom animation: choose the tile level for the new zoom. */
    private fun settleZoom() {
        if (zoom < 1.03f) zoom = 1f
        clamp()
        val newLevel = if (docW * zoom > baseW * 1.05f) (docW * zoom).roundToInt() else 0
        if (newLevel != level) {
            if (level > 0) prevLevel = level
            level = newLevel
        }
        pendingSizes?.let { if (scroller.isFinished) { pendingSizes = null; applySizes(it) } }
        onMoved()
    }

    private fun <K : Any> bitmapCache(bytes: Int) = object : LruCache<K, Bitmap>(max(bytes, 8 shl 20)) {
        override fun sizeOf(key: K, value: Bitmap) = value.byteCount
    }

    private companion object {
        const val TILE = 512
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 6f
        const val DOUBLE_TAP_ZOOM = 2.5f
        const val LOW_RES_FACTOR = 0.35f
        const val MAX_BASE_WIDTH = 1440
    }
}
