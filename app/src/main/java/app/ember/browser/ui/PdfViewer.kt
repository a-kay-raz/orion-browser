package app.ember.browser.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import app.ember.browser.R
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight inline PDF viewer backed by Android's built-in [PdfRenderer] (zero extra APK bloat).
 * Pages render lazily off the UI thread, support pinch-to-zoom, and show a subtle page counter.
 */
class PdfViewer(
    act: Activity,
    host: ScreenHost,
    private val file: File?,
    private val contentUri: Uri?,
    private val title: String,
    private val onAction: ((String) -> Unit)? = null,
) : Screen(act, host) {

    companion object {
        const val MAX_RENDER_WIDTH = 1440
        const val MAX_RENDER_HEIGHT = 4096
        const val MAX_RENDER_PIXELS = 8_000_000L
        const val MAX_EAGER_RATIO_PAGES = 50

        /** Compute bounded ARGB_8888 output dimensions so extreme aspect ratios cannot OOM. */
        internal fun computeRenderSize(pageW: Int, pageH: Int, targetW: Int): Pair<Int, Int> {
            val safeW = pageW.coerceAtLeast(1)
            val safeH = pageH.coerceAtLeast(1)
            val baseW = targetW.coerceIn(320, MAX_RENDER_WIDTH)
            var scale = baseW.toDouble() / safeW.toDouble()
            if (safeH * scale > MAX_RENDER_HEIGHT) {
                scale = MAX_RENDER_HEIGHT.toDouble() / safeH.toDouble()
            }
            val estPixels = (safeW * scale) * (safeH * scale)
            if (estPixels > MAX_RENDER_PIXELS.toDouble()) {
                scale *= kotlin.math.sqrt(MAX_RENDER_PIXELS.toDouble() / estPixels)
            }
            return (safeW * scale).toInt().coerceAtLeast(1) to (safeH * scale).toInt().coerceAtLeast(1)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val renderLock = Any()
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pageCount = 0
    private var pageRatios = FloatArray(0)
    private var closed = false

    private data class SearchHit(
        val pageIndex: Int,
        val rects: List<RectF>,
        val pageW: Float,
        val pageH: Float,
    )

    private val searchGen = AtomicInteger(0)
    private var searchHits: List<SearchHit> = emptyList()
    private var hitsByPage: Map<Int, List<Pair<Int, SearchHit>>> = emptyMap()
    private var activeHitIdx = -1
    private val searchDebounce = Runnable { startPdfSearch(searchInput?.text?.toString().orEmpty()) }

    private val cache = object : LruCache<Int, Bitmap>(16 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount / 1024
    }
    private val inFlight = HashSet<Int>()

    private lateinit var c: Kit.Colors
    private lateinit var list: ListView
    private lateinit var adapter: BaseAdapter
    private lateinit var badge: TextView
    private lateinit var emptyText: TextView
    private var searchBar: LinearLayout? = null
    private var searchInput: EditText? = null
    private var searchCount: TextView? = null
    private var searchBtn: FrameLayout? = null

    private var zoom = 1f
    private var panX = 0f
    private lateinit var scaleDetector: ScaleGestureDetector
    private var lastTouchX = 0f
    private var dragging = false

    override fun create() {
        c = Kit.Colors(this)
        val root = FrameLayout(this).apply { background = c.background() }

        list = object : ListView(this) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                scaleDetector.onTouchEvent(ev)
                if (scaleDetector.isInProgress || zoom > 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (zoom > 1.02f) {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { lastTouchX = ev.x; dragging = true }
                        MotionEvent.ACTION_MOVE -> if (dragging && !scaleDetector.isInProgress) {
                            val maxPan = (width * (zoom - 1f)) * 0.5f
                            panX = (panX + (ev.x - lastTouchX)).coerceIn(-maxPan, maxPan)
                            lastTouchX = ev.x
                            applyZoomTransform()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
                    }
                }
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            divider = null
            dividerHeight = dpi(10f)
            isVerticalScrollBarEnabled = true
            setPadding(dpi(10f), dpi(56f), dpi(10f), dpi(Screen.PILL_ROOM + 24f))
            clipToPadding = false
            selector = rounded(Color.TRANSPARENT, 0f)
        }

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoom = (zoom * detector.scaleFactor).coerceIn(1f, 3f)
                    val maxPan = (list.width * (zoom - 1f)) * 0.5f
                    panX = if (zoom <= 1.02f) 0f else panX.coerceIn(-maxPan, maxPan)
                    applyZoomTransform()
                    return true
                }
            },
        )

        adapter = object : BaseAdapter() {
            override fun getCount() = pageCount
            override fun getItem(p: Int) = p
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                val frame = (cv as? FrameLayout) ?: FrameLayout(this@PdfViewer).apply {
                    background = rounded(Color.WHITE, dp(10f))
                    elevation = dp(2f)
                    clipToOutline = true
                    addView(ImageView(this@PdfViewer).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setBackgroundColor(Color.WHITE)
                    }, FrameLayout.LayoutParams(-1, -1))
                    addView(HighlightOverlay(this@PdfViewer), FrameLayout.LayoutParams(-1, -1))
                }
                val contentW = (parent.width - list.paddingLeft - list.paddingRight).coerceAtLeast(dpi(240f))
                val ratio = pageRatios.getOrNull(p)?.takeIf { it > 0f } ?: 1.414f
                val h = (contentW * ratio).toInt().coerceAtLeast(dpi(120f))
                val lp = frame.layoutParams
                if (lp == null || lp.height != h) {
                    frame.layoutParams = AbsListView.LayoutParams(-1, h)
                }
                val img = frame.getChildAt(0) as ImageView
                img.tag = p
                val overlay = frame.getChildAt(1) as HighlightOverlay
                overlay.update(hitsByPage[p], activeHitIdx)
                val cached = cache.get(p)
                if (cached != null && !cached.isRecycled) {
                    img.setImageBitmap(cached)
                } else {
                    img.setImageDrawable(null)
                    requestRender(p, contentW)
                }
                return frame
            }
        }
        list.adapter = adapter
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
            override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {
                if (pageCount > 0) badge.text = "${(first + 1).coerceIn(1, pageCount)} / $pageCount"
            }
        })
        root.addView(list, FrameLayout.LayoutParams(-1, -1))

        emptyText = Kit.text(this, "Opening PDF…", 15f, c.soft, Kit.MEDIUM).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(24f), dpi(24f), dpi(24f), dpi(24f))
        }
        root.addView(emptyText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(14f), dpi(10f), dpi(10f), dpi(8f))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf((c.bg and 0x00FFFFFF) or 0xE6000000.toInt(), Color.TRANSPARENT),
            )
            addView(
                Kit.text(context, title.ifBlank { "PDF" }, 14f, c.ink, Kit.FUNKY).apply {
                    setSingleLine()
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            badge = Kit.text(context, "", 12f, c.ink, Kit.BOLD).apply {
                setPadding(dpi(10f), dpi(5f), dpi(10f), dpi(5f))
                background = rounded(c.raised, dp(14f))
                contentDescription = "Go to page"
                Kit.pressable(this)
                setOnClickListener {
                    Haptics.tap(it)
                    if (pageCount > 1) promptGoToPage()
                }
                visibility = View.GONE
            }
            addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(8f) })
            if (Build.VERSION.SDK_INT >= 35) {
                searchBtn = FrameLayout(context).apply {
                    contentDescription = "Search PDF"
                    background = rounded(c.raised, dp(16f))
                    visibility = View.GONE
                    Kit.pressable(this)
                    addView(Kit.icon(context, R.drawable.ic_search, c.ink, 16f), FrameLayout.LayoutParams(dpi(16f), dpi(16f), Gravity.CENTER))
                    setOnClickListener {
                        Haptics.tap(it)
                        openSearchBar()
                    }
                }
                addView(searchBtn, LinearLayout.LayoutParams(dpi(32f), dpi(32f)).apply { marginStart = dpi(6f) })
            }
            if (onAction != null) {
                val more = FrameLayout(context).apply {
                    contentDescription = "PDF actions"
                    background = rounded(c.raised, dp(16f))
                    Kit.pressable(this)
                    addView(Kit.icon(context, R.drawable.ic_more, c.ink, 16f), FrameLayout.LayoutParams(dpi(16f), dpi(16f), Gravity.CENTER))
                    setOnClickListener {
                        Haptics.tap(it)
                        val s = Sheet(act, title.ifBlank { "PDF" }, if (pageCount > 0) "$pageCount pages" else null)
                        if (pageCount > 1) {
                            s.option("Go to page…", "Jump between 1 and $pageCount", R.drawable.ic_tabs) { promptGoToPage() }
                        }
                        s.option("Save to Downloads", null, R.drawable.ic_download) { onAction.invoke("save") }
                        s.option("Share", null, R.drawable.ic_share) { onAction.invoke("share") }
                        s.option("Open in another app", null, R.drawable.ic_external) { onAction.invoke("external") }
                        s.show()
                    }
                }
                addView(more, LinearLayout.LayoutParams(dpi(32f), dpi(32f)).apply { marginStart = dpi(6f) })
            }
        }
        root.addView(bar, FrameLayout.LayoutParams(-1, dpi(52f), Gravity.TOP))

        if (Build.VERSION.SDK_INT >= 35) {
            searchBar = buildSearchBar().also {
                root.addView(it, FrameLayout.LayoutParams(-1, dpi(46f), Gravity.TOP).apply {
                    topMargin = dpi(54f)
                    marginStart = dpi(10f)
                    marginEnd = dpi(10f)
                })
            }
        }

        setContentView(root)
        openRenderer()
    }

    private fun buildSearchBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(8f)
            background = GradientDrawable().apply {
                cornerRadius = dp(23f)
                setColor(c.card)
                setStroke(dpi(1f).coerceAtLeast(1), c.line)
            }
            setPadding(dpi(14f), dpi(4f), dpi(6f), dpi(4f))
        }
        searchInput = EditText(this).apply {
            hint = "Search PDF…"
            setTextColor(c.ink)
            setHintTextColor(c.soft)
            background = null
            isSingleLine = true
            textSize = 14f
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) {
                    if (searchHits.isNotEmpty()) stepMatch(1)
                    else {
                        main.removeCallbacks(searchDebounce)
                        startPdfSearch(text?.toString().orEmpty())
                    }
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    main.removeCallbacks(searchDebounce)
                    val q = s?.toString().orEmpty()
                    if (q.isBlank()) {
                        searchGen.incrementAndGet()
                        clearSearchHighlights()
                        searchCount?.text = ""
                    } else {
                        main.postDelayed(searchDebounce, 220L)
                    }
                }
            })
        }
        bar.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f))
        searchCount = Kit.text(this, "", 12f, c.soft, Kit.BOLD).apply {
            setPadding(dpi(6f), 0, dpi(4f), 0)
        }
        bar.addView(searchCount)
        bar.addView(searchIconBtn(R.drawable.ic_chevron_down, 180f, "Previous match") { stepMatch(-1) })
        bar.addView(searchIconBtn(R.drawable.ic_chevron_down, 0f, "Next match") { stepMatch(1) })
        bar.addView(searchIconBtn(R.drawable.ic_close, 0f, "Close search") { closeSearchIfOpen() })
        return bar
    }

    private fun searchIconBtn(iconRes: Int, rotationDeg: Float, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            rotation = rotationDeg
            setColorFilter(c.ink)
            contentDescription = desc
            setPadding(dpi(7f), dpi(7f), dpi(7f), dpi(7f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
            layoutParams = LinearLayout.LayoutParams(dpi(34f), dpi(34f))
        }

    private fun openSearchBar() {
        val sb = searchBar ?: return
        sb.visibility = View.VISIBLE
        searchInput?.let { inp ->
            inp.requestFocus()
            act.getSystemService(InputMethodManager::class.java)?.showSoftInput(inp, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Closes the PDF search bar if visible; returns true when consumed. */
    fun closeSearchIfOpen(): Boolean {
        val sb = searchBar ?: return false
        if (sb.visibility != View.VISIBLE) return false
        sb.visibility = View.GONE
        main.removeCallbacks(searchDebounce)
        searchGen.incrementAndGet()
        searchInput?.let { inp ->
            act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(inp.windowToken, 0)
            inp.clearFocus()
        }
        clearSearchHighlights()
        searchCount?.text = ""
        return true
    }

    private fun promptGoToPage() {
        if (pageCount <= 0) return
        val s = Sheet(act, "Go to page", "1 – $pageCount")
        val input = EditText(act).apply {
            hint = "Page number"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(c.ink)
            setHintTextColor(c.soft)
            background = rounded(c.raised, dp(14f))
            setPadding(dpi(14f), dpi(12f), dpi(14f), dpi(12f))
            isSingleLine = true
            setText("${(list.firstVisiblePosition + 1).coerceIn(1, pageCount)}")
            selectAll()
        }
        s.add(input, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = dpi(16f); marginEnd = dpi(16f); topMargin = dpi(4f); bottomMargin = dpi(8f)
        })
        s.buttons("Cancel", "Jump") {
            val target = input.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, pageCount) ?: return@buttons
            list.setSelection(target - 1)
            badge.text = "$target / $pageCount"
        }
        s.show()
    }

    private fun startPdfSearch(rawQuery: String) {
        if (Build.VERSION.SDK_INT < 35) return
        val q = rawQuery.trim()
        if (q.isEmpty()) { clearSearchHighlights(); searchCount?.text = ""; return }
        val gen = searchGen.incrementAndGet()
        searchCount?.text = "…"
        io.execute {
            val found = ArrayList<SearchHit>()
            synchronized(renderLock) {
                val r = renderer ?: return@synchronized
                for (i in 0 until r.pageCount) {
                    if (closed || searchGen.get() != gen) return@synchronized
                    runCatching {
                        r.openPage(i).use { p ->
                            val matches = p.searchText(q)
                            val pw = p.width.toFloat().coerceAtLeast(1f)
                            val ph = p.height.toFloat().coerceAtLeast(1f)
                            for (m in matches) {
                                val rects = m.bounds
                                if (rects.isNotEmpty()) found += SearchHit(i, rects, pw, ph)
                            }
                        }
                    }
                }
            }
            main.post {
                if (closed || act.isDestroyed || searchGen.get() != gen) return@post
                searchHits = found
                hitsByPage = found.mapIndexed { idx, h -> idx to h }.groupBy { it.second.pageIndex }
                if (found.isEmpty()) {
                    activeHitIdx = -1
                    searchCount?.text = "0/0"
                    refreshVisibleOverlays()
                } else {
                    activeHitIdx = 0
                    jumpToActiveHit()
                }
            }
        }
    }

    private fun stepMatch(delta: Int) {
        if (searchHits.isEmpty()) return
        activeHitIdx = (activeHitIdx + delta + searchHits.size) % searchHits.size
        jumpToActiveHit()
    }

    private fun jumpToActiveHit() {
        val hit = searchHits.getOrNull(activeHitIdx) ?: return
        searchCount?.text = "${activeHitIdx + 1}/${searchHits.size} · p.${hit.pageIndex + 1}"
        list.setSelection(hit.pageIndex)
        refreshVisibleOverlays()
    }

    private fun clearSearchHighlights() {
        searchHits = emptyList()
        hitsByPage = emptyMap()
        activeHitIdx = -1
        refreshVisibleOverlays()
    }

    private fun refreshVisibleOverlays() {
        for (i in 0 until list.childCount) {
            val frame = list.getChildAt(i) as? FrameLayout ?: continue
            val img = frame.getChildAt(0) as? ImageView ?: continue
            val pageIdx = img.tag as? Int ?: continue
            val overlay = frame.getChildAt(1) as? HighlightOverlay ?: continue
            overlay.update(hitsByPage[pageIdx], activeHitIdx)
        }
    }

    /** Lightweight overlay drawing translucent PDF search match rects without copying page bitmaps. */
    private class HighlightOverlay(ctx: android.content.Context) : View(ctx) {
        private val normalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFD60A }
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FF9F0A.toInt() }
        private val activeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF7A00.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private var hits: List<Pair<Int, SearchHit>>? = null
        private var activeIdx = -1
        private val tmp = RectF()

        fun update(pageHits: List<Pair<Int, SearchHit>>?, active: Int) {
            hits = pageHits
            activeIdx = active
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val list = hits ?: return
            if (list.isEmpty() || width <= 0 || height <= 0) return
            for ((idx, hit) in list) {
                val sx = width.toFloat() / hit.pageW
                val sy = height.toFloat() / hit.pageH
                val isActive = idx == activeIdx
                val paint = if (isActive) activePaint else normalPaint
                for (r in hit.rects) {
                    tmp.set(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
                    canvas.drawRoundRect(tmp, 4f, 4f, paint)
                    if (isActive) canvas.drawRoundRect(tmp, 4f, 4f, activeStroke)
                }
            }
        }
    }

    private fun applyZoomTransform() {
        list.scaleX = zoom
        list.scaleY = zoom
        list.translationX = panX
    }

    private fun openRenderer() {
        io.execute {
            val result = runCatching {
                val fd = when {
                    file != null && file.exists() -> ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    contentUri != null -> contentResolver.openFileDescriptor(contentUri, "r") ?: error("cannot open uri")
                    else -> error("no pdf source")
                }
                val r = PdfRenderer(fd)
                val probeCount = minOf(r.pageCount, MAX_EAGER_RATIO_PAGES)
                val ratios = FloatArray(r.pageCount) { i ->
                    if (i < probeCount) {
                        r.openPage(i).use { p ->
                            if (p.width > 0) p.height.toFloat() / p.width.toFloat() else 1.414f
                        }
                    } else 1.414f
                }
                Triple(fd, r, ratios)
            }
            main.post {
                if (closed || act.isDestroyed) {
                    result.getOrNull()?.let { (fd, r, _) ->
                        runCatching { r.close() }
                        runCatching { fd.close() }
                    }
                    return@post
                }
                result.onSuccess { (fd, r, ratios) ->
                    synchronized(renderLock) {
                        pfd = fd
                        renderer = r
                    }
                    pageCount = r.pageCount
                    pageRatios = ratios
                    if (pageCount == 0) {
                        emptyText.text = "This PDF has no pages."
                    } else {
                        emptyText.visibility = View.GONE
                        badge.visibility = View.VISIBLE
                        badge.text = "1 / $pageCount"
                        searchBtn?.visibility = View.VISIBLE
                        adapter.notifyDataSetChanged()
                    }
                }.onFailure {
                    emptyText.text = "Couldn't open this PDF.\nTap ⋯ to try another app."
                }
            }
        }
    }

    private fun requestRender(index: Int, targetW: Int) {
        synchronized(inFlight) {
            if (!inFlight.add(index)) return
        }
        val maxW = targetW.coerceIn(320, MAX_RENDER_WIDTH)
        io.execute {
            val bmp = runCatching {
                synchronized(renderLock) {
                    val r = renderer ?: return@synchronized null
                    if (closed || index < 0 || index >= r.pageCount) return@synchronized null
                    r.openPage(index).use { p ->
                        if (p.width > 0 && index < pageRatios.size) {
                            pageRatios[index] = p.height.toFloat() / p.width.toFloat()
                        }
                        val (w, h) = computeRenderSize(p.width, p.height, maxW)
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                            b.eraseColor(Color.WHITE)
                            p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            }.getOrNull()
            main.post {
                synchronized(inFlight) { inFlight.remove(index) }
                if (closed || act.isDestroyed) {
                    bmp?.recycle()
                    return@post
                }
                if (bmp != null) {
                    cache.put(index, bmp)
                    for (i in 0 until list.childCount) {
                        val child = list.getChildAt(i) as? FrameLayout ?: continue
                        val img = child.getChildAt(0) as? ImageView ?: continue
                        if (img.tag == index) {
                            img.setImageBitmap(bmp)
                            break
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        closed = true
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        synchronized(renderLock) {
            runCatching { renderer?.close() }
            renderer = null
            runCatching { pfd?.close() }
            pfd = null
        }
        cache.evictAll()
        super.onDestroy()
    }

    private fun dpi(v: Float) = dp(v).toInt()
}
