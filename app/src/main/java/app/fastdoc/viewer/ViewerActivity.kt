package app.fastdoc.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The only screen. Opens the file from the intent and shows it either as pages in a
 * [DocumentView] under a thin bar with a page box, or as a spreadsheet in a [GridView] with sheet
 * tabs, and remembers where the reader stopped.
 */
class ViewerActivity : Activity(), Engine.Listener, DocumentView.Listener, GridView.Listener, FlowView.Listener {

    private lateinit var docView: DocumentView
    private lateinit var bar: LinearLayout
    private lateinit var pageInput: EditText
    private lateinit var pageTotal: TextView
    private lateinit var messageBox: LinearLayout
    private lateinit var messageTitle: TextView
    private lateinit var messageBody: TextView

    private lateinit var sheetPane: LinearLayout
    private lateinit var gridView: GridView
    private lateinit var cellStrip: TextView
    private lateinit var tabScroller: HorizontalScrollView
    private lateinit var tabRow: LinearLayout
    private var workbook: Workbook? = null
    private var sheetRequest = 0
    private var sheetLoading = false
    private var cellShown = false

    private lateinit var flowPane: FrameLayout
    private lateinit var flowView: FlowView
    private var isFlow = false

    private val engine = Engine(this)
    private lateinit var positions: PositionStore

    private var gen = 0
    private var fingerprint: String? = null
    private var pageCount = 0
    private var shownPage = 0
    private var startedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startedAt = SystemClock.uptimeMillis()
        positions = PositionStore(this)
        buildUi()
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        savePosition()
        setIntent(intent)
        startedAt = SystemClock.uptimeMillis()
        handle(intent)
    }

    override fun onPause() {
        savePosition()
        super.onPause()
    }

    override fun onDestroy() {
        engine.shutdown()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) docView.trim()
    }

    private fun handle(intent: Intent) {
        docView.clear()
        gridView.clear()
        flowView.clear()
        flowPane.visibility = View.GONE
        isFlow = false
        workbook = null
        fingerprint = null
        pageCount = 0
        bar.visibility = View.GONE
        sheetPane.visibility = View.GONE
        docView.visibility = View.VISIBLE
        messageBox.visibility = View.GONE
        val uri = intent.data
        if (intent.action != Intent.ACTION_VIEW || uri == null) {
            engine.close()
            showMessage(getString(R.string.app_name), getString(R.string.how_to_use))
            return
        }
        gen = engine.open(contentResolver, uri, intent.type, cacheDir)
    }

    private fun savePosition() {
        val fp = fingerprint ?: return
        val a = when {
            isFlow -> flowView.anchor()
            workbook != null -> gridView.anchor()
            else -> docView.anchor()
        }
        a?.let { positions.put(fp, it) }
    }

    // ---------------- Engine.Listener ----------------

    override fun onOpened(gen: Int, info: DocInfo) {
        if (gen != this.gen) return
        fingerprint = info.fingerprint
        pageCount = info.pageCount
        val saved = positions.get(info.fingerprint)?.takeIf { it.page < info.pageCount }
        pageTotal.text = getString(R.string.page_total, info.pageCount)
        pageTotal.contentDescription = getString(R.string.page_total_description, info.pageCount)
        bar.visibility = View.VISIBLE
        docView.setDocument(engine, gen, info.pageCount, info.sizes, saved)
    }

    override fun onPasswordNeeded(gen: Int, wrong: Boolean) {
        if (gen != this.gen) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (wrong) error = getString(R.string.password_wrong)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.password_title)
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) })
            .setPositiveButton(R.string.open) { _, _ -> engine.authenticate(gen, input.text.toString()) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setCancelable(false)
            .create()
        input.setOnEditorActionListener { _, _, _ ->
            dialog.dismiss()
            engine.authenticate(gen, input.text.toString())
            true
        }
        dialog.show()
        input.requestFocus()
    }

    override fun onFailed(gen: Int, error: OpenError) {
        if (gen != this.gen) return
        val body = when (error) {
            OpenError.LEGACY_OFFICE -> R.string.error_legacy
            OpenError.NO_ACCESS -> R.string.error_no_access
            OpenError.DAMAGED -> R.string.error_damaged
        }
        showMessage(getString(R.string.error_title), getString(body))
    }

    override fun onPageSizes(gen: Int, sizes: FloatArray) {
        if (gen == this.gen) docView.updateSizes(sizes)
    }

    override fun onRendered(gen: Int, key: TileKey, bitmap: Bitmap) {
        if (gen == this.gen) docView.onRendered(key, bitmap)
    }

    override fun onSheetsOpened(gen: Int, workbook: Workbook, fingerprint: String) {
        if (gen != this.gen) return
        this.workbook = workbook
        this.fingerprint = fingerprint
        val saved = positions.get(fingerprint)?.takeIf { it.page in workbook.sheets.indices }
        gridView.setWorkbook(workbook)
        docView.visibility = View.GONE
        sheetPane.visibility = View.VISIBLE
        buildTabs(workbook)
        selectSheet(saved?.page ?: workbook.activeSheet.coerceIn(0, workbook.sheets.size - 1), saved)
    }

    override fun onSheetChunk(gen: Int, request: Int, chunk: SheetChunk) {
        if (gen != this.gen || request != sheetRequest) return
        gridView.addChunk(chunk)
        if (chunk.done) {
            sheetLoading = false
            if (!cellShown) cellStrip.visibility = View.GONE
        }
    }

    override fun onFlowOpened(gen: Int, fingerprint: String) {
        if (gen != this.gen) return
        this.fingerprint = fingerprint
        isFlow = true
        docView.visibility = View.GONE
        flowPane.visibility = View.VISIBLE
        flowView.begin(positions.get(fingerprint))
    }

    override fun onFlowChunk(gen: Int, chunk: FlowChunk) {
        if (gen == this.gen) flowView.addChunk(chunk)
    }

    override fun onPageText(gen: Int, page: Int, text: List<PageText>) {
        if (gen == this.gen) docView.onPageText(page, text)
    }

    override fun onImage(gen: Int, part: String, width: Int, bitmap: Bitmap?) {
        if (gen == this.gen) flowView.onImage(part, width, bitmap)
    }

    // ---------------- FlowView.Listener ----------------

    override fun onFlowDrawn() {
        val now = SystemClock.uptimeMillis()
        Log.i(TAG, "FIRST_TEXT_DRAWN since process start=${now - Process.getStartUptimeMillis()} ms, since onCreate/onNewIntent=${now - startedAt} ms")
        reportFullyDrawn()
    }

    override fun onImageNeeded(part: String, maxWidth: Int) {
        engine.loadImage(gen, part, maxWidth)
    }

    // ---------------- sheets ----------------

    private fun selectSheet(index: Int, anchor: Anchor?) {
        gridView.beginSheet(index, anchor)
        sheetRequest = engine.loadSheet(gen, index)
        sheetLoading = true
        cellShown = false
        cellStrip.text = getString(R.string.loading)
        cellStrip.visibility = View.VISIBLE
        for (i in 0 until tabRow.childCount) styleTab(tabRow.getChildAt(i) as TextView, i == index)
        tabRow.getChildAt(index)?.let { tab -> tabScroller.post { tabScroller.requestChildFocus(tabRow, tab); tabScroller.smoothScrollTo(tab.left - dp(24), 0) } }
    }

    private fun buildTabs(wb: Workbook) {
        tabRow.removeAllViews()
        wb.sheets.forEachIndexed { i, sheet ->
            tabRow.addView(TextView(this).apply {
                text = sheet.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setSingleLine()
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                isClickable = true
                setOnClickListener { if (i != gridView.sheetIndex || sheetLoading) selectSheet(i, null) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(TAB_DP)))
        }
        tabScroller.visibility = if (wb.sheets.size > 1) View.VISIBLE else View.GONE
    }

    private fun styleTab(tab: TextView, selected: Boolean) {
        tab.setTextColor(if (selected) Color.WHITE else 0xB3FFFFFF.toInt())
        tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tab.setBackgroundColor(if (selected) 0x33FFFFFF else 0)
        tab.isSelected = selected
    }

    // ---------------- GridView.Listener ----------------

    override fun onCellTapped(ref: String?, text: String?) {
        cellShown = ref != null
        if (ref == null) {
            if (sheetLoading) cellStrip.text = getString(R.string.loading) else cellStrip.visibility = View.GONE
            return
        }
        cellStrip.text = if (text.isNullOrEmpty()) ref else "$ref   $text"
        cellStrip.visibility = View.VISIBLE
    }

    override fun onGridDrawn() {
        val now = SystemClock.uptimeMillis()
        Log.i(TAG, "FIRST_SHEET_DRAWN since process start=${now - Process.getStartUptimeMillis()} ms, since onCreate/onNewIntent=${now - startedAt} ms")
        reportFullyDrawn()
    }

    // ---------------- DocumentView.Listener ----------------

    override fun onPageChanged(page: Int, count: Int) {
        shownPage = page
        if (!pageInput.hasFocus()) pageInput.setText((page + 1).toString())
    }

    override fun onTap() {
        if (pageInput.hasFocus()) closePageInput()
    }

    override fun onFirstDraw(sharp: Boolean) {
        val now = SystemClock.uptimeMillis()
        Log.i(TAG, "${if (sharp) "SHARP" else "FIRST"}_PAGE_DRAWN since process start=${now - Process.getStartUptimeMillis()} ms, since onCreate/onNewIntent=${now - startedAt} ms")
        if (!sharp) reportFullyDrawn()
    }

    // ---------------- page box ----------------

    private fun jumpToTypedPage() {
        val n = pageInput.text.toString().trim().toIntOrNull()
        if (n != null && pageCount > 0) docView.goToPage(n.coerceIn(1, pageCount) - 1)
        closePageInput()
    }

    private fun closePageInput() {
        docView.requestFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(pageInput.windowToken, 0)
        pageInput.setText((shownPage + 1).toString())
    }

    // ---------------- UI ----------------

    private fun showMessage(title: String, body: String) {
        messageTitle.text = title
        messageBody.text = body
        messageBox.visibility = View.VISIBLE
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        docView = DocumentView(this).apply {
            listener = this@ViewerActivity
            isFocusableInTouchMode = true
        }

        pageInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            background = null
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minEms = 2
            setPadding(dp(8), 0, dp(4), 0)
            contentDescription = getString(R.string.page_input_description)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    jumpToTypedPage(); true
                } else false
            }
        }
        pageTotal = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(BAR_COLOR)
            visibility = View.GONE
            addView(pageInput, LinearLayout.LayoutParams(wrap, dp(BAR_DP)))
            addView(pageTotal, LinearLayout.LayoutParams(wrap, wrap))
        }

        messageTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        messageBody = TextView(this).apply {
            setTextColor(0xDDFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
            setLineSpacing(0f, 1.2f)
        }
        messageBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            addView(messageTitle, LinearLayout.LayoutParams(match, wrap))
            addView(messageBody, LinearLayout.LayoutParams(match, wrap))
        }

        gridView = GridView(this).apply { listener = this@ViewerActivity }
        cellStrip = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow, FrameLayout.LayoutParams(wrap, dp(TAB_DP)))
        }
        sheetPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BAR_SOLID)
            visibility = View.GONE
            addView(gridView, LinearLayout.LayoutParams(match, 0, 1f))
            addView(cellStrip, LinearLayout.LayoutParams(match, wrap))
            addView(tabScroller, LinearLayout.LayoutParams(match, dp(TAB_DP)))
        }

        flowView = FlowView(this).apply { listener = this@ViewerActivity }
        flowPane = FrameLayout(this).apply {
            setBackgroundColor(BAR_SOLID)
            visibility = View.GONE
            addView(flowView, FrameLayout.LayoutParams(match, match))
        }

        root.addView(docView, FrameLayout.LayoutParams(match, match))
        root.addView(flowPane, FrameLayout.LayoutParams(match, match))
        root.addView(sheetPane, FrameLayout.LayoutParams(match, match))
        root.addView(messageBox, FrameLayout.LayoutParams(match, match))
        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        // targetSdk 35+ draws behind the system bars: pad the bar and give the pages room.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                top = bars.top; bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION") run { top = insets.systemWindowInsetTop; bottom = insets.systemWindowInsetBottom }
            }
            bar.setPadding(0, top, 0, 0)
            sheetPane.setPadding(0, top, 0, bottom)
            flowPane.setPadding(0, top, 0, bottom)
            docView.setMargins((top + dp(BAR_DP + 8)).toFloat(), (bottom + dp(8)).toFloat())
            insets
        }
        setContentView(root)
        docView.requestFocus()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "FastDocViewer"
        const val BAR_DP = 48
        const val BAR_COLOR = 0xE6202124.toInt()
        const val BAR_SOLID = 0xFF202124.toInt()
        const val TAB_DP = 48
    }
}
