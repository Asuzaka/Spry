package app.fastdoc.viewer

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * A piece of a page to render. [level] is 0 for a whole page at fit-width, [LOW_RES] for a quick
 * blurry preview, and otherwise the zoomed page width in pixels that a tile belongs to.
 */
data class TileKey(val page: Int, val level: Int, val tx: Int, val ty: Int) {
    companion object { const val LOW_RES = -1 }
}

/** [pageWidthPx] sets the scale. A full-page job ignores x/y/w/h; a tile is clipped to the page. */
class RenderJob(val key: TileKey, val pageWidthPx: Int, val x: Int, val y: Int, val w: Int, val h: Int, val full: Boolean)

enum class OpenError { LEGACY_OFFICE, NO_ACCESS, DAMAGED }

/** A block of a page's text and where it is, in page points from the page's top left. */
class PageText(val bounds: android.graphics.RectF, val text: String)

class DocInfo(val pageCount: Int, val sizes: FloatArray, val fingerprint: String)

/**
 * Owns the document and runs every MuPDF call on one background thread. Results come back to
 * the main thread through [Listener]; each open gets a generation number so late results from an
 * earlier file are dropped.
 *
 * Rendering is pull-based: the view hands over its whole wish list, most urgent first, each time
 * it changes, and the worker always takes the next item from the newest list.
 */
class Engine(private val listener: Listener) {

    interface Listener {
        fun onOpened(gen: Int, info: DocInfo)
        fun onPasswordNeeded(gen: Int, wrong: Boolean)
        fun onFailed(gen: Int, error: OpenError)
        /** Page sizes in points as (width, height) pairs; some may still be estimates. */
        fun onPageSizes(gen: Int, sizes: FloatArray)
        fun onRendered(gen: Int, key: TileKey, bitmap: Bitmap)
        /** A spreadsheet (XLSX or CSV) opened; its sheets are then streamed with [loadSheet]. */
        fun onSheetsOpened(gen: Int, workbook: Workbook, fingerprint: String)
        fun onSheetChunk(gen: Int, request: Int, chunk: SheetChunk)
        /** A reflowable document (DOCX) opened; its blocks follow through [onFlowChunk]. */
        fun onFlowOpened(gen: Int, fingerprint: String)
        fun onFlowChunk(gen: Int, chunk: FlowChunk)
        fun onImage(gen: Int, part: String, width: Int, bitmap: Bitmap?)
        fun onPageText(gen: Int, page: Int, text: List<PageText>) {}
    }

    private val main = Handler(Looper.getMainLooper())
    // Work queued after shutdown (the activity was destroyed mid-render) is dropped, not thrown.
    private val executor = singleThread("mupdf", Thread.MAX_PRIORITY)
    /** Pictures decode here so they don't wait for a long document to finish parsing. */
    private val imageExecutor = singleThread("images", Thread.NORM_PRIORITY)

    private fun singleThread(name: String, priority: Int) = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue(),
        { r -> Thread(r, name).apply { this.priority = priority } },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
    )
    @Volatile private var imageZip: ZipReader? = null

    /** Changed on the main thread, read by the worker. */
    @Volatile private var gen = 0

    /** Bumped for each sheet request; a stream stops as soon as a newer request exists. */
    @Volatile private var sheetReq = 0

    // ---- worker-thread state ----
    private var source: FileSource? = null
    private var session: DocSession? = null
    private var sheets: SheetSource? = null
    private var deck: PptxDeck? = null
    private var sizes = FloatArray(0)
    private var measured = BooleanArray(0)
    private var nextToMeasure = 0
    private var sizesDirty = false
    private val lists = object : LruCache<Int, Pair<DisplayList, Rect>>(6) {
        override fun entryRemoved(evicted: Boolean, key: Int, old: Pair<DisplayList, Rect>, new: Pair<DisplayList, Rect>?) {
            old.first.destroy()
        }
    }

    // ---- shared, guarded by lock ----
    private val lock = Any()
    private var wanted = ArrayDeque<RenderJob>()
    /** Taken by the worker and not yet handed to the view. */
    private val busy = HashSet<TileKey>()
    /** Jobs that threw; never retried for this document. */
    private val failed = HashSet<TileKey>()
    private var pumping = false

    // ---------------- main thread API ----------------

    fun open(cr: ContentResolver, uri: Uri, type: String?, cacheDir: File): Int {
        val g = ++gen
        synchronized(lock) { wanted.clear(); busy.clear(); failed.clear() }
        executor.execute { doOpen(g, cr, uri, type, cacheDir) }
        return g
    }

    fun authenticate(g: Int, password: String) {
        executor.execute {
            val s = session
            if (g != gen || s == null) return@execute
            if (s.doc.authenticatePassword(password)) finishOpen(g, s)
            else post(g) { listener.onPasswordNeeded(g, true) }
        }
    }

    /** Replaces the wish list. The view sends everything it still lacks, most urgent first. */
    fun setWanted(g: Int, jobs: List<RenderJob>) {
        synchronized(lock) {
            if (g != gen) return
            wanted = ArrayDeque(jobs.filter { it.key !in busy && it.key !in failed })
            if (!pumping) {
                pumping = true
                executor.execute(pump)
            }
        }
    }

    /** Streams sheet [index] in chunks to [Listener.onSheetChunk]; returns the request number. */
    fun loadSheet(g: Int, index: Int): Int {
        val req = ++sheetReq
        executor.execute { streamSheet(g, req, index) }
        return req
    }

    /** Decodes a picture from the open document, at most about [width] pixels wide. */
    fun loadImage(g: Int, part: String, width: Int) {
        imageExecutor.execute {
            val zip = imageZip
            if (g != gen || zip == null) return@execute
            val bmp = try { decodeImage(zip, part, width) } catch (e: Throwable) { Log.w(TAG, "image $part", e); null }
            post(g) { listener.onImage(g, part, width, bmp) }
        }
    }

    private fun decodeImage(zip: ZipReader, part: String, width: Int): Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Measuring only: decodeStream returns null here by design and fills in [bounds].
        val input = zip.open(part) ?: return null
        input.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width || bounds.outWidth.toLong() * bounds.outHeight / (sample.toLong() * sample) > 4_000_000L) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return zip.open(part)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Extracts page [page]'s text for screen readers; answers on [Listener.onPageText]. */
    fun loadText(g: Int, page: Int) {
        executor.execute {
            if (g != gen) return@execute
            val t = try { pageText(page) } catch (e: Throwable) { Log.w(TAG, "text $page", e); emptyList() }
            post(g) { listener.onPageText(g, page, t) }
        }
    }

    private fun pageText(page: Int): List<PageText> {
        deck?.let { d ->
            return d.text(page).map { (r, t) -> PageText(android.graphics.RectF(r.left / 4f, r.top / 4f, r.right / 4f, r.bottom / 4f), t) }
        }
        val s = session ?: return emptyList()
        val (list, b) = entry(s, page)
        val st = list.toStructuredText()
        try {
            val out = ArrayList<PageText>()
            for (block in st.blocks ?: emptyArray()) {
                val lines = block.lines ?: continue
                val sb = StringBuilder()
                for (line in lines) {
                    if (sb.isNotEmpty() && !sb.endsWith("-")) sb.append(' ')
                    for (ch in line.chars ?: emptyArray()) sb.appendCodePoint(ch.c)
                }
                val text = sb.toString().trim()
                if (text.isEmpty()) continue
                val r = block.bbox
                out += PageText(android.graphics.RectF(r.x0 - b.x0, r.y0 - b.y0, r.x1 - b.x0, r.y1 - b.y0), text)
            }
            return out
        } finally {
            st.destroy()
        }
    }

    fun close() {
        gen++
        synchronized(lock) { wanted.clear() }
        executor.execute { closeSession() }
    }

    fun shutdown() {
        close()
        executor.shutdown()
        imageExecutor.shutdown()
    }

    // ---------------- worker thread ----------------

    private fun doOpen(g: Int, cr: ContentResolver, uri: Uri, type: String?, cacheDir: File) {
        closeSession()
        if (g != gen) return
        try {
            val t = SystemClock.uptimeMillis()
            val src = FileSource.open(cr, uri, type, cacheDir)
            source = src
            Log.i(TAG, "opened kind=${src.kind} access=${src.access} in ${SystemClock.uptimeMillis() - t} ms")
            val reader: SheetSource? = when (src.kind) {
                Kind.XLSX -> src.zip?.let { XlsxReader(it) }
                Kind.CSV -> CsvReader(src.channel, src.name)
                else -> null
            }
            if (src.kind == Kind.DOCX && src.zip != null) {
                imageZip = src.zip
                post(g) { listener.onFlowOpened(g, src.fingerprint) }
                var first = true
                try {
                    DocxReader(src.zip).read { chunk ->
                        if (g != gen) return@read false
                        if (first) { first = false; Log.i(TAG, "docx first chunk in ${SystemClock.uptimeMillis() - t} ms") }
                        post(g) { listener.onFlowChunk(g, chunk) }
                        true
                    }
                } catch (e: Throwable) {
                    if (first) throw e
                    // Keep what was read rather than replacing it with an error.
                    Log.w(TAG, "docx failed part-way", e)
                    post(g) { listener.onFlowChunk(g, FlowChunk(emptyList(), true)) }
                }
                Log.i(TAG, "docx parsed in ${SystemClock.uptimeMillis() - t} ms")
                return
            }
            if (src.kind == Kind.PPTX && src.zip != null) {
                val d = PptxDeck(src.zip)
                if (d.count == 0) throw IllegalStateException("No slides")
                deck = d
                val pts = floatArrayOf(d.width / 4f, d.height / 4f)
                val info = DocInfo(d.count, FloatArray(d.count * 2) { pts[it % 2] }, src.fingerprint)
                Log.i(TAG, "pptx: ${d.count} slides in ${SystemClock.uptimeMillis() - t} ms")
                post(g) { listener.onOpened(g, info) }
                return
            }
            if (reader != null) {
                val wb = reader.readWorkbook()
                sheets = reader
                Log.i(TAG, "workbook: ${wb.sheets.size} sheets, ${wb.styles.size} styles in ${SystemClock.uptimeMillis() - t} ms")
                post(g) { listener.onSheetsOpened(g, wb, src.fingerprint) }
                return
            }
            val s = DocSession.open(src)
            session = s
            if (s.doc.needsPassword()) post(g) { listener.onPasswordNeeded(g, false) }
            else finishOpen(g, s)
        } catch (e: UnsupportedFormatException) {
            Log.w(TAG, "unsupported: ${e.message}")
            post(g) { listener.onFailed(g, OpenError.LEGACY_OFFICE) }
        } catch (e: SecurityException) {
            Log.w(TAG, "no access", e)
            post(g) { listener.onFailed(g, OpenError.NO_ACCESS) }
        } catch (e: FileNotFoundException) {
            Log.w(TAG, "not found", e)
            post(g) { listener.onFailed(g, OpenError.NO_ACCESS) }
        } catch (e: Throwable) {
            Log.w(TAG, "open failed", e)
            post(g) { listener.onFailed(g, OpenError.DAMAGED) }
        }
    }

    private fun finishOpen(g: Int, s: DocSession) {
        try {
            val t0 = SystemClock.uptimeMillis()
            s.prepareLayout()
            val n = s.doc.countPages()
            if (n <= 0) throw IllegalStateException("No pages")
            // Parse page 1 now: its size seeds the layout and its display list is needed first anyway.
            val first = entry(s, 0)
            val w = first.second.x1 - first.second.x0
            val h = first.second.y1 - first.second.y0
            sizes = FloatArray(n * 2) { if (it % 2 == 0) w else h }
            measured = BooleanArray(n).also { it[0] = true }
            nextToMeasure = 1
            // Laid-out formats give every page the same size.
            if (s.doc.isReflowable) { measured.fill(true); nextToMeasure = n }
            sizesDirty = false
            Log.i(TAG, "layout+count+page1 parse=${SystemClock.uptimeMillis() - t0} ms ($n pages)")
            val info = DocInfo(n, sizes.copyOf(), source?.fingerprint ?: "")
            post(g) { listener.onOpened(g, info) }
        } catch (e: Throwable) {
            Log.w(TAG, "open failed", e)
            post(g) { listener.onFailed(g, OpenError.DAMAGED) }
        }
    }

    private val pump: Runnable = Runnable {
        val g = gen
        val job = synchronized(lock) {
            wanted.removeFirstOrNull()?.also { busy += it.key }
        }
        if (job != null) {
            val bitmap = try {
                render(job)
            } catch (e: Throwable) {
                Log.w(TAG, "render ${job.key} failed", e)
                null
            }
            if (bitmap == null) synchronized(lock) { failed += job.key }
            if (sizesDirty) postSizes(g)
            main.post {
                synchronized(lock) { busy -= job.key }
                if (g == gen && bitmap != null) listener.onRendered(g, job.key, bitmap)
            }
            executor.execute(pump)
            return@Runnable
        }
        // Nothing to draw right now: measure more pages so the scroll layout becomes exact.
        if (g == gen && measureSome(g)) {
            executor.execute(pump)
            return@Runnable
        }
        synchronized(lock) {
            if (wanted.isEmpty()) pumping = false else executor.execute(pump)
        }
    }

    /** Measures a handful of pages; returns true while pages remain. */
    private fun measureSome(g: Int): Boolean {
        val s = session ?: return false
        if (nextToMeasure >= measured.size) return false
        val end = min(measured.size, nextToMeasure + 16)
        for (i in nextToMeasure until end) {
            if (measured[i]) continue
            runCatching { s.pageBounds(i) }.getOrNull()?.let { record(i, it) }
            measured[i] = true
        }
        nextToMeasure = end
        if (sizesDirty) postSizes(g)
        return nextToMeasure < measured.size
    }

    private fun record(i: Int, b: Rect) {
        val w = b.x1 - b.x0
        val h = b.y1 - b.y0
        if (w <= 0f || h <= 0f) return
        if (abs(sizes[2 * i] - w) > 0.5f || abs(sizes[2 * i + 1] - h) > 0.5f) {
            sizes[2 * i] = w
            sizes[2 * i + 1] = h
            sizesDirty = true
        }
    }

    private fun postSizes(g: Int) {
        sizesDirty = false
        val copy = sizes.copyOf()
        post(g) { listener.onPageSizes(g, copy) }
    }

    private fun entry(s: DocSession, page: Int): Pair<DisplayList, Rect> {
        lists.get(page)?.let { return it }
        val e = s.displayList(page)
        lists.put(page, e)
        if (page < measured.size) {
            record(page, e.second)
            measured[page] = true
        }
        return e
    }

    private fun render(job: RenderJob): Bitmap? {
        deck?.let { return renderSlide(it, job) }
        val s = session ?: return null
        val (list, b) = entry(s, job.key.page)
        val pw = b.x1 - b.x0
        val ph = b.y1 - b.y0
        if (pw <= 0f || ph <= 0f || job.pageWidthPx <= 0) return null
        var scale = job.pageWidthPx / pw
        // A whole page never exceeds MAX_PAGE_PIXELS (very tall pages get a smaller preview;
        // zooming in still brings sharp tiles).
        if (job.full && pw * ph * scale * scale > MAX_PAGE_PIXELS) scale = kotlin.math.sqrt(MAX_PAGE_PIXELS / (pw * ph))
        val pageH = ceil(ph * scale).toInt()
        val x = if (job.full) 0 else job.x
        val y = if (job.full) 0 else job.y
        val w = if (job.full) ceil(pw * scale).toInt() else min(job.w, job.pageWidthPx - x)
        val h = if (job.full) pageH else min(job.h, pageH - y)
        if (w <= 0 || h <= 0) return null

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val ctm = Matrix(Matrix.Translate(-b.x0, -b.y0), Matrix.Scale(scale))
        val dev = AndroidDrawDevice(bitmap, x, y)
        try {
            list.run(dev, ctm, Rect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat()), null)
            dev.close()
        } finally {
            dev.destroy()
        }
        return bitmap
    }

    /** Same sizing rules as [render], drawn by the slide renderer instead of MuPDF. */
    private fun renderSlide(d: PptxDeck, job: RenderJob): Bitmap? {
        val pw = d.width
        val ph = d.height
        if (job.pageWidthPx <= 0 || job.key.page !in 0 until d.count) return null
        var scale = job.pageWidthPx / pw
        if (job.full && pw * ph * scale * scale > MAX_PAGE_PIXELS) scale = kotlin.math.sqrt(MAX_PAGE_PIXELS / (pw * ph))
        val pageH = ceil(ph * scale).toInt()
        val x = if (job.full) 0 else job.x
        val y = if (job.full) 0 else job.y
        val w = if (job.full) ceil(pw * scale).toInt() else min(job.w, job.pageWidthPx - x)
        val h = if (job.full) pageH else min(job.h, pageH - y)
        if (w <= 0 || h <= 0) return null
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bitmap)
        c.translate(-x.toFloat(), -y.toFloat())
        d.draw(c, job.key.page, scale)
        return bitmap
    }

    private fun streamSheet(g: Int, req: Int, index: Int) {
        val reader = sheets ?: return
        if (g != gen || req != sheetReq) return
        val t = SystemClock.uptimeMillis()
        var rows = 0
        var first = true
        try {
            reader.readSheet(index) { chunk ->
                if (g != gen || req != sheetReq) return@readSheet false
                rows += chunk.rows.size
                if (first) { first = false; Log.i(TAG, "sheet $index first chunk in ${SystemClock.uptimeMillis() - t} ms") }
                post(g) { listener.onSheetChunk(g, req, chunk) }
                true
            }
            Log.i(TAG, "sheet $index: $rows rows in ${SystemClock.uptimeMillis() - t} ms")
        } catch (e: Throwable) {
            // Show what was read so far rather than nothing.
            Log.w(TAG, "sheet $index failed after $rows rows", e)
            val header = if (first) SheetHeader(64f, 20f, emptyList(), 0, 0, true, 0, 0) else null
            post(g) { listener.onSheetChunk(g, req, SheetChunk(header, emptyList(), emptyList(), true)) }
        }
    }

    private fun closeSession() {
        lists.evictAll()
        session?.close()
        session = null
        sheets = null
        deck = null
        imageZip = null
        source?.close()
        source = null
    }

    private inline fun post(g: Int, crossinline block: () -> Unit) {
        main.post { if (g == gen) block() }
    }

    private companion object {
        const val TAG = "FastDocViewer"
        const val MAX_PAGE_PIXELS = 4_000_000f
    }
}
