package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.webkit.ScriptHandler
import app.ember.browser.BrowserActivity
import app.ember.browser.FileNames
import app.ember.browser.R
import app.ember.browser.adblock.Adblock
import app.ember.browser.ext.ExtMeta
import app.ember.browser.ext.ExtStoreParser
import app.ember.browser.ext.ExtStoreParser.StoreItem
import app.ember.browser.ext.ExtStoreParser.StoreKey
import app.ember.browser.ext.Extensions
import app.ember.browser.ext.WebExtPkg
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orion Extension Store: unifies Greasy Fork, UserStyles, OpenUserJS, GitHub, Firefox Add-ons
 * and Chrome Web Store into clean One UI store cards with instant 6-store search, direct
 * .user.js/.user.css install, and a 1-tap switch to each store's live WebView whenever needed.
 */
@SuppressLint("SetJavaScriptEnabled")
class ExtStoreScreen(
    act: Activity,
    host: ScreenHost,
    initialQuery: String? = null,
    private var initialSiteHost: String? = null,
) : Screen(act, host) {

    private companion object {
        const val TAB_ALL = 0
        val STORES = StoreKey.values() // 0..5 -> tabs 1..6
        val STORE_COUNT = STORES.size
        val TAB_INSTALLED = STORE_COUNT + 1
        const val REQ_IMPORT = 10
    }

    private lateinit var c: Kit.Colors
    private lateinit var viewport: FrameLayout
    private lateinit var webFrame: FrameLayout
    private lateinit var progressBar: View
    private lateinit var search: EditText
    private lateinit var clearSearchBtn: ImageView
    private lateinit var bar: LinearLayout
    private lateinit var storeContent: LinearLayout
    private lateinit var notBakedGate: LinearLayout
    private lateinit var enableExtSwitch: OSwitch
    private var storesLoadedOnce = false
    private lateinit var providerBar: FrameLayout
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipRow: LinearLayout
    private lateinit var tabIndicator: View
    private lateinit var instChip: TextView
    private lateinit var statusStrip: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var modeToggle: LinearLayout
    private lateinit var cardsModeBtn: TextView
    private lateinit var webModeBtn: TextView
    private lateinit var refreshBtn: FrameLayout
    private lateinit var infoBtn: FrameLayout
    private lateinit var feedScroll: ScrollView
    private lateinit var feedCol: LinearLayout
    private lateinit var installedScroll: ScrollView
    private lateinit var installedCol: LinearLayout

    private data class ChipUi(val box: LinearLayout, val dot: View?, val text: TextView, val count: TextView)
    private var indicatorInit = false
    private var lastIndX = -1f
    private var lastIndW = -1f
    private val indWProp = Spring.prop<View>(
        "indW",
        get = { it.layoutParams.width.toFloat() },
        set = { v, w ->
            v.layoutParams = v.layoutParams.apply { width = w.toInt().coerceAtLeast(dpi(12f)) }
        },
    )

    private val storeViews = arrayOfNulls<WebView>(STORE_COUNT)
    private val storeHandlers = arrayOfNulls<ScriptHandler>(STORE_COUNT)
    private val storeProgress = IntArray(STORE_COUNT) { 100 }
    private val storeUrls = arrayOfNulls<String>(STORE_COUNT)
    private val storeItems = Array<List<StoreItem>>(STORE_COUNT) { emptyList() }
    private val storeStatus = Array(STORE_COUNT) { "loading" } // "loading" | "ok" | "challenge" | "error"
    private val storeLoading = BooleanArray(STORE_COUNT) { false }
    private val webMode = BooleanArray(STORE_COUNT) { false }
    private val tabChips = ArrayList<ChipUi>(STORE_COUNT + 1)
    private val skeletonViews = ArrayList<View>()
    private var skeletonAnim: ValueAnimator? = null

    private var activeTab = TAB_ALL
    private var currentQuery: String = initialQuery?.trim().orEmpty()
    private var useSiteMatch = !initialSiteHost.isNullOrBlank() && currentQuery.isBlank()
    private var screenVisible = true
    private val searchGen = AtomicInteger(0)

    private val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    override fun create() {
        c = Kit.Colors(this)
        val outer = FrameLayout(this).apply {
            background = c.background()
            defaultFocusHighlightEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            defaultFocusHighlightEnabled = false
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
        }
        storeContent = root

        // Top One UI header: Extensions title (+ Experimental tag) + Installed pill + Import pill
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), dpi(12f), dpi(14f), dpi(8f))
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(Kit.text(this, "Extensions", 21f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) })
        val expCol = readable(0xFFF59E0B.toInt())
        titleCol.addView(
            Kit.text(this, "EXPERIMENTAL", 9.5f, expCol, Kit.BOLD).apply {
                letterSpacing = 0.08f
                background = rounded((expCol and 0x00FFFFFF) or 0x22000000, dp(6f))
                setPadding(dpi(6f), dpi(1.5f), dpi(6f), dpi(1.5f))
            },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(2f) },
        )
        top.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        instChip = Kit.text(this, installedLabel(), 12.5f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            minimumHeight = dpi(34f)
            setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                selectTab(if (activeTab == TAB_INSTALLED) TAB_ALL else TAB_INSTALLED)
            }
        }
        top.addView(instChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8f) })
        val importBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dpi(34f)
            background = rounded(c.raised, dp(17f))
            setPadding(dpi(11f), dpi(6f), dpi(12f), dpi(6f))
            Kit.pressable(this)
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_plus, c.ink, 14f))
            addView(Kit.text(this@ExtStoreScreen, "Import", 12.5f, c.ink, Kit.BOLD).apply { setPadding(dpi(5f), 0, 0, 0) })
            setOnClickListener {
                Haptics.tap(it)
                startActivityForResult(ExtUi.buildImportIntent(), REQ_IMPORT)
            }
        }
        top.addView(importBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(top)

        // Store provider tabs: anchored editorial strip with sliding store-accent bar & inline counts
        providerBar = FrameLayout(this)
        chipRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), 0, dpi(20f), 0)
        }
        tabChips.clear()
        tabChips += makeTabChip("All", null) { selectTab(TAB_ALL) }
        STORES.forEachIndexed { idx, s ->
            tabChips += makeTabChip(shortTabLabel(s), s.accentRgb) { selectTab(idx + 1) }
        }
        tabChips.forEachIndexed { i, chip ->
            chipRow.addView(chip.box, LinearLayout.LayoutParams(-2, dpi(42f)).apply {
                if (i < tabChips.lastIndex) marginEnd = dpi(18f)
            })
        }
        tabIndicator = View(this).apply {
            alpha = 0f
            background = rounded(c.ink, dp(2f))
        }
        val chipTrack = FrameLayout(this).apply {
            addView(chipRow, FrameLayout.LayoutParams(-2, dpi(42f)))
            addView(tabIndicator, FrameLayout.LayoutParams(dpi(24f), dpi(2.5f).coerceAtLeast(2), Gravity.BOTTOM or Gravity.START))
        }
        chipRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (activeTab in 0..STORE_COUNT) updateTabIndicator(animate = false)
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dpi(24f))
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipTrack, FrameLayout.LayoutParams(-2, -2))
        }
        providerBar.addView(chipScroll, FrameLayout.LayoutParams(-1, -2))
        providerBar.addView(
            View(this).apply { setBackgroundColor(c.line) },
            FrameLayout.LayoutParams(-1, dp(1f).toInt().coerceAtLeast(1), Gravity.BOTTOM),
        )
        root.addView(providerBar)

        // Compact status + help/refresh + Cards/Web mode switcher strip
        statusStrip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), dpi(8f), dpi(14f), dpi(8f))
        }
        statusText = Kit.text(this, "Loading $STORE_COUNT stores…", 12f, c.soft, Kit.MEDIUM)
        statusStrip.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) })

        infoBtn = makeStatusIcon(R.drawable.ic_info, "How the store works") { Haptics.tap(it); showHelpSheet() }
        statusStrip.addView(infoBtn, LinearLayout.LayoutParams(dpi(36f), dpi(36f)).apply { marginEnd = dpi(4f) })

        refreshBtn = makeStatusIcon(R.drawable.ic_reload, "Refresh results") { Haptics.tap(it); loadAllStores() }
        statusStrip.addView(refreshBtn, LinearLayout.LayoutParams(dpi(36f), dpi(36f)).apply { marginEnd = dpi(4f) })

        modeToggle = LinearLayout(this).apply {
            background = rounded(c.raised, dp(14f))
            setPadding(dpi(2f), dpi(2f), dpi(2f), dpi(2f))
            visibility = View.GONE
        }
        cardsModeBtn = makeModeSegment("Cards") { setStoreWebMode(activeTab - 1, false) }
        webModeBtn = makeModeSegment("Web") { setStoreWebMode(activeTab - 1, true) }
        modeToggle.addView(cardsModeBtn, LinearLayout.LayoutParams(-2, dpi(24f)))
        modeToggle.addView(webModeBtn, LinearLayout.LayoutParams(-2, dpi(24f)))
        statusStrip.addView(modeToggle)
        root.addView(statusStrip)

        // Viewport holding native cards feed, live store WebViews, and Installed list
        viewport = FrameLayout(this)

        feedScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dpi(18f))
            setPadding(dpi(12f), 0, dpi(12f), 0)
            clipToPadding = false
            setOnScrollChangeListener { _, _, _, _, _ ->
                if (::search.isInitialized && search.hasFocus()) {
                    search.clearFocus()
                    getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
                }
            }
        }
        feedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpi(2f), 0, dpi(14f))
        }
        feedScroll.addView(feedCol)
        viewport.addView(feedScroll, FrameLayout.LayoutParams(-1, -1))

        webFrame = FrameLayout(this).apply {
            background = rounded(c.card, dp(22f))
            clipToOutline = true
            visibility = View.GONE
        }
        progressBar = View(this).apply {
            setBackgroundColor(c.accent)
            visibility = View.GONE
        }
        webFrame.addView(progressBar, FrameLayout.LayoutParams(-1, dpi(2.5f), Gravity.TOP))
        viewport.addView(webFrame, FrameLayout.LayoutParams(-1, -1).apply {
            marginStart = dpi(10f); marginEnd = dpi(10f)
        })

        installedScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dpi(18f))
            setPadding(dpi(12f), 0, dpi(12f), 0)
            clipToPadding = false
            visibility = View.GONE
        }
        installedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpi(2f), 0, dpi(14f))
        }
        installedScroll.addView(installedCol)
        viewport.addView(installedScroll, FrameLayout.LayoutParams(-1, -1))

        root.addView(viewport, LinearLayout.LayoutParams(-1, 0, 1f))

        // Bottom one-handed search pill (queries all 4 stores at once)
        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass()
            elevation = dp(8f)
            setPadding(dpi(18f), 0, dpi(12f), 0)
        }
        field.addView(Kit.icon(this, R.drawable.ic_search, c.soft, 20f))
        search = EditText(this).apply {
            hint = "Search all $STORE_COUNT stores…"
            setSingleLine()
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { v, ev ->
                if (ev.action == android.view.MotionEvent.ACTION_DOWN && !v.isFocusableInTouchMode) {
                    v.isFocusable = true
                    v.isFocusableInTouchMode = true
                }
                false
            }
            background = null
            setPadding(dpi(10f), 0, dpi(6f), 0)
            textSize = 15.5f
            typeface = Kit.REGULAR
            setTextColor(c.ink)
            setHintTextColor(c.soft)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            val prefill = currentQuery.ifEmpty { initialSiteHost.orEmpty() }
            if (prefill.isNotEmpty()) setText(prefill)
            setOnEditorActionListener { v, actionId, ev ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitSearch(v.text.toString())
                    true
                } else false
            }
        }
        field.addView(search, LinearLayout.LayoutParams(0, -1, 1f))
        clearSearchBtn = Kit.icon(this, R.drawable.ic_close, c.soft, 18f).apply {
            contentDescription = "Clear search"
            visibility = if (search.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            setPadding(dpi(6f), dpi(6f), dpi(6f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                search.setText("")
                submitSearch("")
            }
        }
        field.addView(clearSearchBtn, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clearSearchBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
        })

        val goBtn = FrameLayout(this).apply {
            background = glass()
            elevation = dp(8f)
            contentDescription = "Search all stores"
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_forward, c.ink, 20f), FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); submitSearch(search.text.toString()) }
        }
        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipToPadding = false
            setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(10f))
            addView(field, LinearLayout.LayoutParams(0, dpi(54f), 1f))
            addView(goBtn, LinearLayout.LayoutParams(dpi(54f), dpi(54f)).apply { marginStart = dpi(10f) })
        }
        root.addView(bar)
        root.setPadding(0, 0, 0, dpi(Screen.PILL_ROOM))
        notBakedGate = buildNotBakedGate()
        notBakedGate.setPadding(dpi(24f), dpi(24f), dpi(24f), dpi(Screen.PILL_ROOM + 24f))
        outer.addView(storeContent, FrameLayout.LayoutParams(-1, -1))
        outer.addView(notBakedGate, FrameLayout.LayoutParams(-1, -1))
        setContentView(outer)
        root.post {
            root.requestFocus()
            search.clearFocus()
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
        }

        selectTab(TAB_ALL)
        rebuildInstalled()
        applyExtensionsGate(animate = false)
    }

    private fun buildNotBakedGate(): LinearLayout {
        val gate = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            defaultFocusHighlightEnabled = false
        }
        val warmCol = readable(0xFFF59E0B.toInt())
        gate.addView(
            Kit.tile(this, R.drawable.ic_extensions, (warmCol and 0x00FFFFFF) or 0x22000000, 56f, 18f, warmCol),
            LinearLayout.LayoutParams(dpi(56f), dpi(56f)).apply { bottomMargin = dpi(22f) },
        )
        gate.addView(
            Kit.text(this, "Not Baked", 48f, c.ink, Kit.SERIF_ITALIC).apply {
                gravity = Gravity.CENTER
                letterSpacing = -0.01f
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        gate.addView(
            Kit.text(this, "I'm working on extensions.", 16.5f, c.ink, Kit.BRIC).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(10f) },
        )
        gate.addView(
            Kit.text(
                this,
                "Userscripts, styles and WebExtensions are still being cooked. Turn it on below if you want to try the experimental screen.",
                13.5f, c.soft, Kit.REGULAR, lines = 3,
            ).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(3f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dpi(8f)
                marginStart = dpi(12f)
                marginEnd = dpi(12f)
            },
        )
        val toggleCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(18f)
            setPadding(dpi(18f), dpi(14f), dpi(16f), dpi(14f))
        }
        val labelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labelCol.addView(Kit.text(this, "Enable extensions", 14.5f, c.ink, Kit.BOLD))
        labelCol.addView(
            Kit.text(this, "Off stops every extension and hides the store", 12f, c.soft, Kit.REGULAR),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(2f) },
        )
        toggleCard.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dpi(12f) })
        val sw = OSwitch(this, app.ember.browser.data.Prefs.extensionsEnabled, c)
        enableExtSwitch = sw
        sw.onChange = { on ->
            Haptics.confirm(sw)
            app.ember.browser.data.Prefs.extensionsEnabled = on
            // Master switch, not just the store gate: background hosts, alarms
            // and DNR follow reloadFromDb, open tabs re-attach without (or with)
            // their content scripts.
            Extensions.reloadFromDb()
            (act as? BrowserActivity)?.onExtensionsChanged(null, fromSettings = true)
            applyExtensionsGate(animate = true)
        }
        toggleCard.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> sw.setPressedVisual(true)
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> sw.setPressedVisual(false)
            }
            false
        }
        toggleCard.setOnClickListener { sw.toggle() }
        toggleCard.addView(sw)
        gate.addView(
            toggleCard,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dpi(28f)
                marginStart = dpi(8f)
                marginEnd = dpi(8f)
            },
        )
        return gate
    }

    private fun applyExtensionsGate(animate: Boolean) {
        val enabled = app.ember.browser.data.Prefs.extensionsEnabled
        if (::enableExtSwitch.isInitialized && enableExtSwitch.checked != enabled) {
            enableExtSwitch.set(enabled, false)
        }
        if (enabled && !storesLoadedOnce) {
            storesLoadedOnce = true
            loadAllStores()
        }
        if (!animate) {
            storeContent.visibility = if (enabled) View.VISIBLE else View.GONE
            storeContent.alpha = if (enabled) 1f else 0f
            notBakedGate.visibility = if (enabled) View.GONE else View.VISIBLE
            notBakedGate.alpha = if (enabled) 0f else 1f
            return
        }
        if (enabled) {
            storeContent.alpha = 0f
            storeContent.visibility = View.VISIBLE
            storeContent.animate().alpha(1f).setDuration(220).setInterpolator(Kit.EASE).start()
            notBakedGate.animate().alpha(0f).setDuration(180).withEndAction {
                notBakedGate.visibility = View.GONE
            }.start()
        } else {
            stopSkeletonPulse()
            notBakedGate.alpha = 0f
            notBakedGate.visibility = View.VISIBLE
            notBakedGate.animate().alpha(1f).setDuration(220).setInterpolator(Kit.EASE).start()
            storeContent.animate().alpha(0f).setDuration(180).withEndAction {
                storeContent.visibility = View.GONE
            }.start()
        }
    }

    override fun onShow() {
        screenVisible = true
        if (::search.isInitialized) {
            search.clearFocus()
            search.post {
                search.clearFocus()
                getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(act.window.decorView.windowToken, 0)
            }
        }
        refreshUi()
        storeViews.forEach { it?.onResume() }
        if (skeletonViews.isNotEmpty()) startSkeletonPulse()
    }

    override fun onHide() {
        screenVisible = false
        stopSkeletonPulse()
        storeViews.forEach { it?.onPause() }
    }

    private fun runIo(task: () -> Unit) {
        if (act.isDestroyed || io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    override fun onDestroy() {
        searchGen.incrementAndGet()
        stopSkeletonPulse()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        storeViews.indices.forEach { destroyStoreWebView(it) }
    }

    /** Back exits WebView history -> Cards mode -> All tab -> exits store screen. */
    fun goBackIfPossible(): Boolean {
        if (activeTab == TAB_INSTALLED) {
            selectTab(TAB_ALL)
            return true
        }
        if (activeTab in 1..STORE_COUNT) {
            val sIdx = activeTab - 1
            if (webMode[sIdx]) {
                val w = storeViews[sIdx]
                if (w != null && w.canGoBack()) {
                    w.goBack()
                } else {
                    setStoreWebMode(sIdx, false)
                }
                return true
            }
            selectTab(TAB_ALL)
            return true
        }
        return false
    }

    fun refreshUi() {
        if (::instChip.isInitialized) instChip.text = installedLabel()
        updateInstalledChipStyle()
        rebuildInstalled()
        if (activeTab in 0..STORE_COUNT && !(activeTab in 1..STORE_COUNT && webMode[activeTab - 1])) {
            rebuildFeed()
        }
    }

    fun applyQuery(query: String?, siteHost: String? = null) {
        val clean = query?.trim().orEmpty()
        if (siteHost != null) initialSiteHost = siteHost.takeIf { it.isNotBlank() }
        useSiteMatch = !siteHost.isNullOrBlank() && clean.isBlank()
        currentQuery = clean.ifEmpty { siteHost.orEmpty() }
        if (::search.isInitialized) search.setText(currentQuery)
        loadAllStores()
        if (activeTab == TAB_INSTALLED) selectTab(TAB_ALL)
    }

    private fun submitSearch(raw: String) {
        currentQuery = raw.trim()
        useSiteMatch = false
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
        // A search always means "all stores": return to clean Cards mode on the All tab so the
        // merged results match the search bar's promise, even when started from a single store.
        for (i in 0 until STORE_COUNT) webMode[i] = false
        loadAllStores()
        selectTab(TAB_ALL)
    }

    private fun loadAllStores() {
        val gen = searchGen.incrementAndGet()
        val q = currentQuery.ifEmpty { if (useSiteMatch) initialSiteHost.orEmpty() else "" }
        val site = if (useSiteMatch) initialSiteHost else null
        if (::feedScroll.isInitialized) feedScroll.scrollTo(0, 0)

        for (i in 0 until STORE_COUNT) {
            storeLoading[i] = true
            storeStatus[i] = "loading"
            storeItems[i] = emptyList()
        }

        // Greasy Fork & OpenUserJS: load in WebViews so Cloudflare/site search works cleanly
        for (idx in intArrayOf(StoreKey.GREASYFORK.ordinal, StoreKey.OPENUSERJS.ordinal)) {
            val w = ensureStoreWebView(idx)
            w.onResume()
            val url = urlFor(STORES[idx], q, site)
            storeUrls[idx] = url
            storeProgress[idx] = 15
            w.loadUrl(url)
        }

        // UserStyles: fast direct SSR fetch, falling back to WebView DOM if empty
        val uswIdx = StoreKey.USERSTYLES.ordinal
        val uswUrl = urlFor(StoreKey.USERSTYLES, q, site)
        storeUrls[uswIdx] = uswUrl
        if (webMode[uswIdx]) storeViews[uswIdx]?.loadUrl(uswUrl)
        runIo {
            val html = fetchHttpsText(uswUrl, "text/html,application/xhtml+xml", mobileUa = true)
            val parsed = if (html != null) ExtStoreParser.parseUserStylesHtml(html) else emptyList()
            main.post {
                if (gen != searchGen.get() || act.isFinishing || act.isDestroyed) return@post
                if (parsed.isNotEmpty()) {
                    storeLoading[uswIdx] = false
                    storeItems[uswIdx] = parsed
                    storeStatus[uswIdx] = "ok"
                    storeProgress[uswIdx] = 100
                    updateStoreViewsUi(uswIdx)
                } else {
                    val w = ensureStoreWebView(uswIdx)
                    w.onResume()
                    storeProgress[uswIdx] = 15
                    w.loadUrl(uswUrl)
                }
            }
        }

        // GitHub: fetch via official REST Search API in background (fast, clean JSON)
        val ghIdx = StoreKey.GITHUB.ordinal
        val ghSearchUrl = urlFor(StoreKey.GITHUB, q, site)
        storeUrls[ghIdx] = ghSearchUrl
        if (webMode[ghIdx]) storeViews[ghIdx]?.loadUrl(ghSearchUrl)
        runIo {
            val ghQuery = if (q.isNotEmpty()) "$q userscript" else "userscript"
            val apiUrl = "https://api.github.com/search/repositories?q=${Uri.encode(ghQuery)}&sort=stars&per_page=20"
            val body = fetchHttpsText(apiUrl, "application/vnd.github+json")
            val parsed = if (body != null) ExtStoreParser.parseGitHubJson(body) else emptyList()
            main.post {
                if (gen != searchGen.get() || act.isFinishing || act.isDestroyed) return@post
                storeLoading[ghIdx] = false
                storeItems[ghIdx] = parsed
                storeStatus[ghIdx] = if (body != null) "ok" else "error"
                storeProgress[ghIdx] = 100
                updateStoreViewsUi(ghIdx)
            }
        }

        // Store 4 (Firefox Add-ons / AMO): direct public v5 REST JSON search with 1-tap .xpi install
        val amoPageUrl = urlFor(StoreKey.AMO, q, site)
        storeUrls[4] = amoPageUrl
        if (webMode[4]) storeViews[4]?.loadUrl(amoPageUrl)
        runIo {
            val apiUrl = if (q.isNotEmpty()) {
                "https://addons.mozilla.org/api/v5/addons/search/?q=${Uri.encode(q)}&type=extension&page_size=40&sort=users"
            } else {
                "https://addons.mozilla.org/api/v5/addons/search/?type=extension&page_size=40&sort=users"
            }
            val body = fetchHttpsText(apiUrl, "application/json")
            val parsed = if (body != null) ExtStoreParser.parseAmoJson(body) else emptyList()
            main.post {
                if (gen != searchGen.get()) return@post
                storeLoading[4] = false
                storeItems[4] = parsed
                storeStatus[4] = if (body != null) "ok" else "error"
                storeProgress[4] = 100
                updateStoreViewsUi(4)
            }
        }

        // Store 5 (Chrome Web Store): SSR HTML cards with direct CRX3 install + live WebView fallback
        val cwsUrl = urlFor(StoreKey.CWS, q, site)
        storeUrls[5] = cwsUrl
        if (webMode[5]) storeViews[5]?.loadUrl(cwsUrl)
        runIo {
            val body = fetchHttpsText(cwsUrl, "text/html,application/xhtml+xml", desktopUa = true)
            val parsed = if (body != null) ExtStoreParser.parseCwsHtml(body) else emptyList()
            main.post {
                if (gen != searchGen.get()) return@post
                storeLoading[5] = false
                storeItems[5] = parsed
                storeStatus[5] = if (body != null) "ok" else "error"
                storeProgress[5] = 100
                updateStoreViewsUi(5)
            }
        }

        updateStatusStrip()
        rebuildFeed()
        updateProgress()
    }

    private fun selectTab(tabIdx: Int) {
        if (::search.isInitialized && search.hasFocus()) {
            search.clearFocus()
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        }
        activeTab = tabIdx
        updateTabChips(animateIndicator = true)
        if (tabIdx in 0..STORE_COUNT) {
            chipScroll.post {
                val target = tabChips.getOrNull(tabIdx)?.box ?: return@post
                val x = (target.left - (chipScroll.width - target.width) / 2).coerceAtLeast(0)
                chipScroll.smoothScrollTo(x, 0)
            }
        }
        updateInstalledChipStyle()
        applyViewportMode()
        if (tabIdx == TAB_INSTALLED) {
            installedScroll.scrollTo(0, 0)
            rebuildInstalled()
        } else {
            feedScroll.scrollTo(0, 0)
            rebuildFeed()
        }
    }

    private fun updateTabChips(animateIndicator: Boolean = false) {
        if (!::tabIndicator.isInitialized) return
        val total = storeItems.sumOf { it.size }
        tabChips.forEachIndexed { i, chip ->
            val on = i == activeTab
            chip.text.setTextColor(if (on) c.ink else c.soft)
            chip.text.alpha = if (on) 1f else 0.86f
            if (i == 0) {
                val showCount = total > 0
                chip.count.text = if (showCount) total.toString() else ""
                chip.count.visibility = if (showCount) View.VISIBLE else View.GONE
            } else {
                val sIdx = i - 1
                val store = STORES[sIdx]
                val status = storeStatus[sIdx]
                val n = storeItems[sIdx].size
                val dotCol = when {
                    storeLoading[sIdx] -> (readable(store.accentRgb) and 0x00FFFFFF) or 0x77000000
                    status == "challenge" -> readable(0xFFF59E0B.toInt())
                    status == "error" -> readable(0xFFEF4444.toInt())
                    else -> readable(store.accentRgb)
                }
                chip.dot?.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotCol)
                }
                chip.dot?.alpha = if (on || status == "challenge" || status == "error") 1f else 0.82f
                val showCount = !storeLoading[sIdx] && n > 0
                chip.count.text = if (showCount) n.toString() else ""
                chip.count.visibility = if (showCount) View.VISIBLE else View.GONE
            }
            chip.count.setTextColor(if (on) c.ink else c.soft)
            chip.count.alpha = if (on) 0.72f else 0.75f
        }
        if (activeTab in 0..STORE_COUNT) updateTabIndicator(animate = animateIndicator)
    }

    private fun updateTabIndicator(animate: Boolean) {
        val target = tabChips.getOrNull(activeTab)?.box ?: return
        if (target.width <= 0) {
            target.post { updateTabIndicator(animate) }
            return
        }
        val toX = target.left.toFloat()
        val toW = target.width.toFloat()
        val accentCol = if (activeTab == TAB_ALL) c.ink else readable(STORES[activeTab - 1].accentRgb)
        tabIndicator.background = rounded(accentCol, dp(2f))
        if (!indicatorInit || !animate) {
            tabIndicator.alpha = 1f
            tabIndicator.translationX = toX
            tabIndicator.layoutParams = (tabIndicator.layoutParams as FrameLayout.LayoutParams).apply {
                width = toW.toInt().coerceAtLeast(dpi(12f))
            }
            indicatorInit = true
            lastIndX = toX
            lastIndW = toW
            return
        }
        if (toX == lastIndX && toW == lastIndW) return
        tabIndicator.alpha = 1f
        tabIndicator.spring(Spring.TX, toX, stiffness = Spring.STIFF, damping = Spring.SMOOTH)
        tabIndicator.spring(indWProp, toW, stiffness = Spring.STIFF, damping = Spring.SMOOTH)
        lastIndX = toX
        lastIndW = toW
    }

    private fun updateInstalledChipStyle() {
        val on = activeTab == TAB_INSTALLED
        instChip.background = rounded(if (on) c.accent else c.raised, dp(17f))
        instChip.setTextColor(if (on) c.onAccent else c.ink)
    }

    private fun setStoreWebMode(storeIdx: Int, web: Boolean) {
        if (storeIdx !in 0 until STORE_COUNT) return
        webMode[storeIdx] = web
        if (web) ensureStoreWebView(storeIdx).apply {
            onResume()
            if (url == null) storeUrls[storeIdx]?.let { loadUrl(it) }
        }
        applyViewportMode()
    }

    private fun applyViewportMode() {
        val isInstalled = activeTab == TAB_INSTALLED
        val sIdx = activeTab - 1
        val showWeb = activeTab in 1..STORE_COUNT && webMode[sIdx]
        if (showWeb && sIdx in 0 until STORE_COUNT && storeViews[sIdx] == null) {
            ensureStoreWebView(sIdx).apply {
                onResume()
                storeUrls[sIdx]?.let { loadUrl(it) }
            }
        }

        statusStrip.visibility = if (isInstalled) View.GONE else View.VISIBLE
        providerBar.visibility = if (isInstalled) View.GONE else View.VISIBLE
        bar.visibility = if (isInstalled) View.GONE else View.VISIBLE
        installedScroll.visibility = if (isInstalled) View.VISIBLE else View.GONE
        webFrame.visibility = if (showWeb) View.VISIBLE else View.GONE
        feedScroll.visibility = if (!isInstalled && !showWeb) View.VISIBLE else View.GONE
        refreshBtn.visibility = View.VISIBLE

        if (activeTab in 1..STORE_COUNT) {
            modeToggle.visibility = View.VISIBLE
            paintModeSegment(cardsModeBtn, !showWeb)
            paintModeSegment(webModeBtn, showWeb)
        } else {
            modeToggle.visibility = View.GONE
        }

        storeViews.forEachIndexed { i, w ->
            w?.visibility = if (showWeb && i == sIdx) View.VISIBLE else View.GONE
            if (screenVisible) w?.onResume()
        }
        updateStatusStrip()
        updateProgress()
    }

    private fun updateStatusStrip() {
        updateTabChips(animateIndicator = false)
        if (!::statusText.isInitialized) return
        if (activeTab == TAB_ALL) {
            val loadingCount = storeLoading.count { it }
            val total = storeItems.sumOf { it.size }
            val scope = if (useSiteMatch && !initialSiteHost.isNullOrBlank()) "this site" else "$STORE_COUNT stores"
            statusText.text = when {
                loadingCount > 0 && total == 0 -> "Searching $scope…"
                loadingCount > 0 -> "$total so far · still searching…"
                total > 0 -> "$scope · $total result${if (total == 1) "" else "s"}"
                else -> "No results"
            }
            return
        }
        if (activeTab in 1..STORE_COUNT) {
            val i = activeTab - 1
            val s = STORES[i]
            val n = storeItems[i].size
            statusText.text = when {
                webMode[i] -> "${s.label} · Live web"
                storeLoading[i] -> "Loading ${s.label}…"
                storeStatus[i] == "challenge" -> "${shortTabLabel(s)} · needs verification"
                storeStatus[i] == "error" -> "${shortTabLabel(s)} · couldn't load"
                n > 0 -> "${s.label} · $n result${if (n == 1) "" else "s"}"
                else -> "${s.label} · no results"
            }
        }
    }

    private fun ensureStoreWebView(idx: Int): WebView {
        storeViews[idx]?.let { return it }
        val genAtBind = searchGen.get()
        val store = STORES[idx]
        val w = WebView(act).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                allowFileAccess = false
                allowContentAccess = false
                userAgentString = WebSettings.getDefaultUserAgent(act)
                    .replace("; wv)", ")")
                    .replace(Regex("Version/\\d+\\.\\d+ "), "")
            }
            setBackgroundColor(c.card)
            visibility = if (activeTab == idx + 1 && webMode[idx]) View.VISIBLE else View.GONE
            storeHandlers[idx] = Extensions.attachStoreHelper(this)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    storeUrls[idx] = url
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                    storeUrls[idx] = url
                }

                override fun onPageFinished(view: WebView, url: String) {
                    storeUrls[idx] = url
                    storeProgress[idx] = 100
                    if (activeTab == idx + 1) updateProgress()
                    if (idx < 3 && isListingUrl(store, url)) {
                        scheduleDomExtract(view, idx, searchGen.get(), delayMs = 150L)
                    } else if (idx < 3) {
                        storeLoading[idx] = false
                        updateStoreViewsUi(idx)
                    }
                }

                override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                    if (!req.isForMainFrame) return
                    storeLoading[idx] = false
                    storeStatus[idx] = "error"
                    if (!webMode[idx] && storeViews[idx] === view) destroyStoreWebView(idx)
                    updateStoreViewsUi(idx)
                }

                override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, resp: WebResourceResponse) {
                    if (!req.isForMainFrame || resp.statusCode < 400) return
                    storeLoading[idx] = false
                    storeStatus[idx] = if (resp.statusCode == 403 || resp.statusCode == 503) "challenge" else "error"
                    if (!webMode[idx] && storeViews[idx] === view) destroyStoreWebView(idx)
                    updateStoreViewsUi(idx)
                }

                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    val u = req.url?.toString() ?: return false
                    if (req.isForMainFrame && !u.startsWith("https://", ignoreCase = true)) {
                        return true
                    }
                    if (req.isForMainFrame && (ExtMeta.isUserScriptUrl(u) || WebExtPkg.isPackageName(u))) {
                        if (ExtStoreParser.isAllowedStoreUrl(STORES[idx], u)) {
                            (act as? BrowserActivity)?.installExtensionFromStore(u)
                        } else {
                            toast("Blocked untrusted extension link")
                        }
                        return true
                    }
                    if (req.isForMainFrame && STORES[idx] == StoreKey.CWS) {
                        val cwsId = ExtStoreParser.extractCwsId(u)
                        if (cwsId != null) {
                            val crxUrl = ExtStoreParser.cwsCrxDownloadUrl(cwsId)
                            Sheet(act, "Chrome Web Store Extension", "ID: $cwsId\nInstall directly via CRX3 package or browse the store page?")
                                .buttons("Browse Page", "Install CRX") {
                                    (act as? BrowserActivity)?.installExtensionFromStore(crxUrl, isPackage = true, storeId = cwsId)
                                }.show()
                        }
                    }
                    return false
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (storeViews[idx] === view) {
                        destroyStoreWebView(idx)
                        storeLoading[idx] = false
                        if (webMode[idx]) webMode[idx] = false
                        updateStoreViewsUi(idx)
                    } else {
                        (view.parent as? ViewGroup)?.removeView(view)
                        runCatching { view.destroy() }
                    }
                    return true
                }

                override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                    Adblock.intercept(req, storeUrls[idx])
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    storeProgress[idx] = newProgress
                    if (activeTab == idx + 1) updateProgress()
                }
            }
            setDownloadListener { url, _, cd, mime, _ ->
                val guessed = FileNames.guess(url, cd, mime)
                val pkgUrl = WebExtPkg.isPackageName(url) || WebExtPkg.isPackageName(guessed) ||
                    mime.equals("application/x-chrome-extension", true) || mime.equals("application/x-xpinstall", true)
                if (url.startsWith("https://", ignoreCase = true) &&
                    (ExtMeta.isUserScriptUrl(url) || pkgUrl ||
                        guessed.endsWith(".user.js", true) || guessed.endsWith(".user.css", true))
                ) {
                    // Official: any https .user.js/.user.css in the store page
                    // installs (preview confirm still applies). Packages keep
                    // the allowlist gate.
                    if (!pkgUrl || ExtStoreParser.isAllowedStoreUrl(STORES[idx], url)) {
                        (act as? BrowserActivity)?.installExtensionFromStore(url, isPackage = pkgUrl)
                    } else {
                        toast("Blocked untrusted extension link")
                    }
                }
            }
        }
        val ghIdx = StoreKey.GITHUB.ordinal
        if (idx == ghIdx && genAtBind == searchGen.get()) storeLoading[ghIdx] = false
        storeViews[idx] = w
        webFrame.addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        if (idx != ghIdx) {
            main.postDelayed({
                if (genAtBind == searchGen.get() && storeLoading[idx] && storeViews[idx] === w) {
                    storeLoading[idx] = false
                    storeStatus[idx] = "error"
                    if (!webMode[idx]) destroyStoreWebView(idx)
                    updateStoreViewsUi(idx)
                }
            }, 12_000L)
        }
        return w
    }

    private fun scheduleDomExtract(view: WebView, idx: Int, expectedGen: Int, delayMs: Long) {
        val store = STORES[idx]
        val js = ExtStoreParser.extractorJs(store)
        if (js.isEmpty()) return
        main.postDelayed({
            if (expectedGen != searchGen.get() || storeViews[idx] !== view) return@postDelayed
            view.evaluateJavascript(js) { raw ->
                if (act.isFinishing || act.isDestroyed || expectedGen != searchGen.get()) return@evaluateJavascript
                val res = ExtStoreParser.parseExtractedJson(store, raw)
                storeStatus[idx] = res.status
                storeItems[idx] = res.items
                storeLoading[idx] = false
                if (!webMode[idx] && storeViews[idx] === view) {
                    destroyStoreWebView(idx)
                }
                updateStoreViewsUi(idx)
            }
        }, delayMs)
    }

    private fun destroyStoreWebView(idx: Int) {
        runCatching { storeHandlers[idx]?.remove() }
        storeHandlers[idx] = null
        val w = storeViews[idx] ?: return
        storeViews[idx] = null
        (w.parent as? ViewGroup)?.removeView(w)
        runCatching {
            w.stopLoading()
            w.destroy()
        }
    }

    private fun updateStoreViewsUi(updatedIdx: Int) {
        updateStatusStrip()
        if (activeTab == TAB_ALL || (activeTab == updatedIdx + 1 && !webMode[updatedIdx])) {
            rebuildFeed()
        }
    }

    private fun rebuildFeed() {
        if (!::feedCol.isInitialized) return
        stopSkeletonPulse()
        feedCol.removeAllViews()

        if (activeTab == TAB_ALL) {
            val anyLoading = storeLoading.any { it }
            val merged = ExtStoreParser.roundRobinMerge(storeItems.toList())
            if (merged.isEmpty()) {
                if (anyLoading) {
                    addSkeletonCards(4)
                } else {
                    addChallengeOrEmptyCard(null)
                    STORES.indices.filter { storeStatus[it] == "challenge" }.forEach { idx ->
                        feedCol.addView(buildVerifyBanner("Open ${STORES[idx].label} live view to verify") {
                            selectTab(idx + 1)
                            setStoreWebMode(idx, true)
                        })
                    }
                }
                return
            }
            val installed = Extensions.list()
            merged.forEach { item ->
                feedCol.addView(buildStoreCard(item, installed))
            }
            // Show subtle one-tap link for any store blocked by verification while others succeeded
            val blocked = STORES.indices.filter { storeStatus[it] == "challenge" }
            if (blocked.isNotEmpty()) {
                val names = blocked.joinToString(", ") { STORES[it].label }
                feedCol.addView(buildVerifyBanner("Tap to verify $names in Web view") {
                    val idx = blocked.first()
                    selectTab(idx + 1)
                    setStoreWebMode(idx, true)
                })
            }
            return
        }

        if (activeTab in 1..STORE_COUNT) {
            val sIdx = activeTab - 1
            val items = storeItems[sIdx]
            if (items.isEmpty()) {
                if (storeLoading[sIdx]) {
                    addSkeletonCards(4)
                } else {
                    addChallengeOrEmptyCard(sIdx)
                }
                return
            }
            val installed = Extensions.list()
            items.forEach { item ->
                feedCol.addView(buildStoreCard(item, installed))
            }
        }
    }

    private fun buildStoreCard(item: StoreItem, installed: List<Extensions.LoadedExt>): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(20f)
            setPadding(dpi(16f), dpi(14f), dpi(16f), dpi(14f))
            Kit.pressable(this, 0.985f)
            setOnClickListener {
                Haptics.tap(it)
                openItemInWeb(item)
            }
        }

        // Top row: coloured store pill + JS/CSS chip + metric
        val metaRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val accent = item.store.accentRgb
        val accentInk = readable(accent)
        val tintBg = (accent and 0x00FFFFFF) or 0x24000000
        val storePill = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(tintBg, dp(10f))
            setPadding(dpi(8f), dpi(3f), dpi(9f), dpi(3f))
            addView(View(this@ExtStoreScreen).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
            }, LinearLayout.LayoutParams(dpi(6f), dpi(6f)).apply { marginEnd = dpi(5f) })
            addView(Kit.text(this@ExtStoreScreen, item.store.label, 12f, accentInk, Kit.BRIC))
        }
        metaRow.addView(storePill)

        metaRow.addView(
            Kit.text(this, item.badge, 10.5f, c.soft, Kit.BOLD).apply {
                background = rounded(c.raised, dp(10f))
                setPadding(dpi(8f), dpi(3f), dpi(8f), dpi(3f))
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(6f) },
        )
        when (item.compatHint) {
            "likely", "partial", "blocked" -> {
                val (label, rawCol) = when (item.compatHint) {
                    "likely" -> "Likely" to 0xFF2FBF71.toInt()
                    "partial" -> "Partial" to 0xFFF59E0B.toInt()
                    else -> "Won't work" to 0xFFE5534B.toInt()
                }
                val ink = readable(rawCol)
                metaRow.addView(
                    Kit.text(this, label, 10.5f, ink, Kit.BOLD).apply {
                        background = rounded((ink and 0x00FFFFFF) or 0x22000000, dp(10f))
                        setPadding(dpi(8f), dpi(3f), dpi(8f), dpi(3f))
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(6f) },
                )
            }
        }
        metaRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (item.meta.isNotEmpty()) {
            metaRow.addView(Kit.text(this, item.meta, 11.5f, c.soft, Kit.MEDIUM))
        }
        card.addView(metaRow)

        // Title
        card.addView(
            Kit.text(this, item.title, 17.5f, c.ink, Kit.BRIC, lines = 2).apply {
                ellipsize = TextUtils.TruncateAt.END
                letterSpacing = -0.005f
                setLineSpacing(dp(0.5f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(10f) },
        )

        // Description
        if (item.description.isNotEmpty()) {
            card.addView(
                Kit.text(this, item.description, 13.5f, c.soft, Kit.REGULAR, lines = 3).apply {
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(dp(3f), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(7f) },
            )
        }

        // Bottom row: author + Page button + Install button
        val footer = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val authorLabel = if (item.author.isNotEmpty()) "by ${item.author}" else item.store.label
        footer.addView(
            Kit.text(this, authorLabel, 12.5f, c.soft, Kit.MEDIUM),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) },
        )

        val pageBtn = Kit.text(this, "Page", 12.5f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            minimumHeight = dpi(34f)
            background = rounded(c.raised, dp(17f))
            setPadding(dpi(14f), dpi(6f), dpi(14f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                openItemInWeb(item)
            }
        }
        footer.addView(pageBtn, LinearLayout.LayoutParams(-2, -2))

        val existing = findMatchingInstalled(item, installed)
        val actionLabel = when {
            existing != null -> "Installed"
            item.installUrl != null -> "Install"
            else -> "Get Script"
        }
        val okInk = readable(0xFF2FBF71.toInt())
        val isBlocked = existing == null && item.compatHint == "blocked"
        val installBg = when {
            existing != null -> (okInk and 0x00FFFFFF) or 0x26000000
            isBlocked -> c.raised
            else -> c.accent
        }
        val installFg = when {
            existing != null -> okInk
            isBlocked -> c.soft
            else -> c.onAccent
        }

        val installBtn = Kit.text(this, actionLabel, 12.5f, installFg, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            minimumHeight = dpi(34f)
            background = rounded(installBg, dp(17f))
            setPadding(dpi(16f), dpi(6f), dpi(16f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener { btn ->
                Haptics.tap(btn)
                if (existing != null) {
                    val ba = act as? BrowserActivity
                    ExtUi.openDetailSheet(act, existing, ba?.openTabsSnapshot().orEmpty()) { extId ->
                        refreshUi()
                        ba?.onExtensionsChanged(extId, fromSettings = true)
                    }
                    return@setOnClickListener
                }
                val direct = item.installUrl
                if (direct != null) {
                    if (!ExtStoreParser.isAllowedStoreUrl(item.store, direct)) {
                        toast("Blocked untrusted extension link")
                        return@setOnClickListener
                    }
                    (act as? BrowserActivity)?.installExtensionFromStore(direct, storeId = item.storeId)
                } else {
                    resolveAndInstallGitHub(btn as TextView, item)
                }
            }
        }
        footer.addView(installBtn, LinearLayout.LayoutParams(-2, dpi(34f)).apply { marginStart = dpi(7f) })

        card.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(13f) })
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(10f) }
        }
    }

    /** Grouped card surface with a hairline edge; reads on pure black and on light grey alike. */
    private fun cardBg(radiusDp: Float) = GradientDrawable().apply {
        setColor(c.card)
        cornerRadius = dp(radiusDp)
        setStroke(dp(1f).toInt().coerceAtLeast(1), c.line)
    }

    /** Accent colours need darkening on light paper/white surfaces to stay readable as small text. */
    private fun readable(argb: Int): Int {
        if (c.dark) return argb
        val f = 0.66f
        return Color.rgb(
            (Color.red(argb) * f).toInt(),
            (Color.green(argb) * f).toInt(),
            (Color.blue(argb) * f).toInt(),
        )
    }

    private fun openItemInWeb(item: StoreItem) {
        if (!ExtStoreParser.isAllowedStoreUrl(item.store, item.pageUrl)) {
            toast("Blocked untrusted store URL")
            return
        }
        val sIdx = STORES.indexOf(item.store)
        if (sIdx !in 0 until STORE_COUNT) return
        val w = ensureStoreWebView(sIdx)
        storeUrls[sIdx] = item.pageUrl
        storeProgress[sIdx] = 15
        w.loadUrl(item.pageUrl)
        selectTab(sIdx + 1)
        setStoreWebMode(sIdx, true)
    }

    private fun resolveAndInstallGitHub(btn: TextView, item: StoreItem) {
        if (!ExtStoreParser.isValidGitHubRepo(item.fullName)) {
            openItemInWeb(item)
            return
        }
        btn.isEnabled = false
        btn.text = "Checking…"
        runIo {
            val json = fetchHttpsText(
                "https://api.github.com/repos/${item.fullName}/contents",
                "application/vnd.github+json",
            )
            val dl = json?.let { ExtStoreParser.pickGitHubScriptDownloadUrl(it) }
            main.post {
                if (act.isFinishing || act.isDestroyed) return@post
                btn.isEnabled = true
                btn.text = "Get Script"
                if (dl != null) {
                    (act as? BrowserActivity)?.installExtensionFromStore(dl)
                } else {
                    toast("Open a .user.js file in the repo to install")
                    openItemInWeb(item)
                }
            }
        }
    }

    private fun addSkeletonCards(count: Int) {
        repeat(count) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(20f)
                setPadding(dpi(16f), dpi(15f), dpi(16f), dpi(15f))
            }
            fun barView(wDp: Float, hDp: Float, topDp: Float = 0f) = View(this).apply {
                background = rounded(c.raised, dp(hDp / 2f))
                skeletonViews += this
            }.also { v ->
                card.addView(v, LinearLayout.LayoutParams(if (wDp < 0f) -1 else dpi(wDp), dpi(hDp)).apply {
                    if (topDp > 0f) topMargin = dpi(topDp)
                })
            }
            barView(96f, 18f)
            barView(-1f, 16f, topDp = 12f)
            barView(220f, 13f, topDp = 9f)
            barView(170f, 13f, topDp = 7f)
            // Footer: author bar + two button bars, matching the real card layout
            val foot = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            foot.addView(View(this).apply {
                background = rounded(c.raised, dp(5f))
                skeletonViews += this
            }, LinearLayout.LayoutParams(dpi(58f), dpi(10f)))
            foot.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            foot.addView(View(this).apply {
                background = rounded(c.raised, dp(16f))
                skeletonViews += this
            }, LinearLayout.LayoutParams(dpi(54f), dpi(32f)))
            foot.addView(View(this).apply {
                background = rounded(c.raised, dp(16f))
                skeletonViews += this
            }, LinearLayout.LayoutParams(dpi(68f), dpi(32f)).apply { marginStart = dpi(7f) })
            card.addView(foot, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(14f) })
            feedCol.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(10f) })
        }
        startSkeletonPulse()
    }

    private fun startSkeletonPulse() {
        stopSkeletonPulse()
        if (skeletonViews.isEmpty()) return
        skeletonAnim = ValueAnimator.ofFloat(0.42f, 0.92f).apply {
            duration = 750L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val a = va.animatedValue as Float
                skeletonViews.forEach { it.alpha = a }
            }
            start()
        }
    }

    private fun stopSkeletonPulse() {
        skeletonAnim?.cancel()
        skeletonAnim = null
        skeletonViews.clear()
    }

    private fun addChallengeOrEmptyCard(storeIdx: Int?) {
        val name = storeIdx?.let { STORES[it].label }
        val isChallenge = storeIdx != null && storeStatus[storeIdx] == "challenge"
        val isError = storeIdx != null && storeStatus[storeIdx] == "error"
        val q = currentQuery.trim()
        val title = when {
            isChallenge -> "$name needs a quick verification"
            isError -> "Couldn't load $name"
            storeIdx != null && q.isNotEmpty() -> "No results for \"$q\" on $name"
            storeIdx != null -> "Nothing in $name yet"
            q.isNotEmpty() -> "No results for \"$q\""
            else -> "No scripts found"
        }
        val sub = when {
            isChallenge -> "Open the live web view to pass the browser check, then come back — results load here automatically."
            isError -> "Check your connection, tap refresh above, or open the live web view to browse directly."
            storeIdx != null -> "Try another keyword below, or open the live web view to browse $name directly."
            else -> "Try another keyword, or pick a store above and browse its live web view."
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg(20f)
            setPadding(dpi(22f), dpi(28f), dpi(22f), dpi(26f))
        }
        card.addView(Kit.tile(this, if (isError) R.drawable.ic_alert else R.drawable.ic_globe, c.raised, 46f, 15f, if (isError) readable(0xFFF59E0B.toInt()) else c.accent))
        card.addView(
            Kit.text(this, title, 17f, c.ink, Kit.BRIC, lines = 2).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(14f) },
        )
        card.addView(
            Kit.text(this, sub, 13.5f, c.soft, lines = 3).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(2.5f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(7f) },
        )
        val btnText: String
        val action: () -> Unit
        when {
            storeIdx != null -> {
                btnText = if (isChallenge) "Verify in Web view" else "Open ${name ?: "store"} Web"
                action = { setStoreWebMode(storeIdx, true) }
            }
            q.isNotEmpty() -> {
                btnText = "Clear search"
                action = { search.setText(""); submitSearch("") }
            }
            else -> {
                btnText = "Refresh"
                action = { loadAllStores() }
            }
        }
        val button = pillButton(btnText, primary = true, onClick = action)
        card.addView(button, LinearLayout.LayoutParams(-2, dpi(38f)).apply { topMargin = dpi(18f) })
        feedCol.addView(card)
    }

    private fun pillButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        Kit.text(this, label, 13f, if (primary) c.onAccent else c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            minimumHeight = dpi(38f)
            background = rounded(if (primary) c.accent else c.raised, dp(19f))
            setPadding(dpi(20f), dpi(8f), dpi(20f), dpi(8f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
        }

    private fun buildVerifyBanner(msg: String, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(16f)
            setPadding(dpi(14f), dpi(12f), dpi(14f), dpi(12f))
            Kit.pressable(this)
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_info, c.soft, 18f))
            addView(
                Kit.text(this@ExtStoreScreen, msg, 12.5f, c.ink, Kit.MEDIUM),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dpi(10f); marginEnd = dpi(8f) },
            )
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_chevron_right, c.soft, 16f))
            setOnClickListener { Haptics.tap(it); onClick() }
        }.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(10f) } }

    private fun updateProgress() {
        val showWeb = activeTab in 1..STORE_COUNT && webMode[activeTab - 1]
        val p = if (showWeb) storeProgress[activeTab - 1] else 100
        if (p in 1..99) {
            progressBar.visibility = View.VISIBLE
            progressBar.pivotX = 0f
            progressBar.scaleX = p / 100f
        } else {
            progressBar.visibility = View.GONE
        }
    }

    private fun installedCaption(text: String): View =
        Kit.text(this, text, 12f, c.soft, Kit.MEDIUM).apply {
            setPadding(dpi(8f), dpi(2f), dpi(8f), dpi(9f))
        }

    private fun rebuildInstalled() {
        if (!::installedCol.isInitialized) return
        installedCol.removeAllViews()
        val list = Extensions.list().sortedByDescending { Extensions.config(it.row.id).pinned }
        if (list.isEmpty()) {
            installedCol.addView(installedCaption("Nothing installed yet"))
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = cardBg(20f)
                setPadding(dpi(24f), dpi(32f), dpi(24f), dpi(28f))
            }
            emptyCard.addView(Kit.tile(this, R.drawable.ic_extensions, c.raised, 46f, 15f, c.soft))
            emptyCard.addView(
                Kit.text(this, "Add your first extension", 17.5f, c.ink, Kit.BRIC).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(14f) },
            )
            emptyCard.addView(
                Kit.text(
                    this,
                    "Search six sources for userscripts and userstyles, or import a .user.js, .user.css, .crx or .xpi file from this device.",
                    13.5f, c.soft, lines = 4,
                ).apply {
                    gravity = Gravity.CENTER
                    setLineSpacing(dp(2.5f), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(7f) },
            )
            val actions = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpi(18f), 0, 0)
            }
            actions.addView(pillButton("Browse stores", primary = true) { selectTab(TAB_ALL) }, LinearLayout.LayoutParams(-2, dpi(38f)))
            actions.addView(
                pillButton("Import", primary = false) {
                    startActivityForResult(ExtUi.buildImportIntent(), REQ_IMPORT)
                },
                LinearLayout.LayoutParams(-2, dpi(38f)).apply { marginStart = dpi(8f) },
            )
            emptyCard.addView(actions)
            installedCol.addView(emptyCard)
            return
        }
        val ba = act as? BrowserActivity
        val tabs = ba?.openTabsSnapshot().orEmpty()
        installedCol.addView(installedCaption("${list.size} extension${if (list.size == 1) "" else "s"} · toggles apply to open tabs instantly"))
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(20f)
            setPadding(0, dpi(4f), 0, dpi(4f))
        }
        list.forEachIndexed { idx, ext ->
            if (idx > 0) {
                container.addView(
                    View(this).apply { setBackgroundColor(c.line) },
                    LinearLayout.LayoutParams(-1, 1).apply { marginStart = dpi(66f); marginEnd = dpi(16f) },
                )
            }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpi(64f)
                setPadding(dpi(16f), dpi(8f), dpi(14f), dpi(8f))
                foreground = rippleRounded(this@ExtStoreScreen, c)
            }
            val (iconRes, tint) = kindStyle(ext.kind)
            val tintInk = readable(tint)
            row.addView(
                Kit.tile(this, iconRes, (tint and 0x00FFFFFF) or 0x26000000, 36f, 11f, tintInk),
            )
            val txt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(14f), 0, dpi(10f), 0) }
            txt.addView(Kit.text(this, ext.row.name, 15.5f, c.ink, Kit.MEDIUM))
            val ver = ext.row.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
            val inc = if (ext.row.incognito) " · Incognito" else ""
            txt.addView(Kit.text(this, "$ver${scopeLabel(ext)}$inc", 12.5f, c.soft))
            row.addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
            val sw = OSwitch(this, ext.row.enabled, c).apply {
                onChange = { on ->
                    Extensions.setEnabled(ext.row.id, on)
                    ba?.onExtensionsChanged(ext.row.id, fromSettings = true)
                }
            }
            row.addView(sw)
            row.setOnClickListener {
                Haptics.tap(it)
                ExtUi.openDetailSheet(act, ext, tabs) { extId ->
                    refreshUi()
                    ba?.onExtensionsChanged(extId, fromSettings = true)
                }
            }
            container.addView(row)
        }
        installedCol.addView(container)
        // One obvious way back to browsing without having to notice the header pill toggles.
        val moreRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dpi(14f), 0, dpi(4f))
        }
        moreRow.addView(
            pillButton("Browse stores", primary = false) { selectTab(TAB_ALL) },
            LinearLayout.LayoutParams(-2, dpi(38f)),
        )
        installedCol.addView(moreRow)
    }

    /** Icon + colour for the three kinds of extension the browser can run. */
    private fun kindStyle(kind: String): Pair<Int, Int> = when (kind) {
        "userstyle" -> R.drawable.ic_palette to 0xFF9B6BFF.toInt()
        "webext" -> R.drawable.ic_globe to 0xFF38BDF8.toInt()
        else -> R.drawable.ic_file to 0xFF2FBF71.toInt()
    }

    /** Human-friendly scope: "All sites", the hostnames it applies to, or a rule count. */
    private fun scopeLabel(ext: Extensions.LoadedExt): String {
        val patterns = (ext.matches + ext.includes).map { it.trim() }.filter { it.isNotEmpty() }
        if (patterns.isEmpty()) return "no site rules"
        if (patterns.any { it == "<all_urls>" || it == "*://*/*" || it == "http://*/*" || it == "https://*/*" }) return "All sites"
        val hosts = LinkedHashSet<String>()
        val scheme = Regex("""^[a-z*]+://([^/]+)""", RegexOption.IGNORE_CASE)
        for (p in patterns) {
            val m = scheme.find(p) ?: continue
            val host = m.groupValues[1].substringBefore(':').removePrefix("*.").trim('.')
            if (host.isNotEmpty() && host != "*") hosts += host
        }
        if (hosts.isEmpty()) return "${patterns.size} site rule${if (patterns.size == 1) "" else "s"}"
        return if (hosts.size <= 2) hosts.joinToString(", ") else hosts.take(2).joinToString(", ") + " +${hosts.size - 2}"
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_IMPORT && resultCode == Activity.RESULT_OK) {
            if (io.isShutdown) return
            val uri = data?.data ?: return
            ExtUi.importFromUri(act, io, main, uri, onError = { toast(it) }) { ext ->
                refreshUi()
                toast("${ext.row.name} installed")
                (act as? BrowserActivity)?.onExtensionsChanged(ext.row.id, fromSettings = true)
            }
        }
    }

    private fun findMatchingInstalled(item: StoreItem, list: List<Extensions.LoadedExt>): Extensions.LoadedExt? {
        val wantPkg = item.badge == "XPI" || item.badge == "CRX" ||
            (item.installUrl != null && app.ember.browser.ext.WebExtPkg.isPackageName(item.installUrl))
        val wantCss = item.badge == "CSS" || (item.installUrl?.endsWith(".user.css", true) == true)
        return list.firstOrNull { ext ->
            val kindOk = when {
                wantPkg -> ext.kind == "webext"
                wantCss -> ext.kind == "userstyle"
                else -> ext.kind == "userscript"
            }
            if (!kindOk) false
            else (!item.storeId.isNullOrBlank() && ext.webExt?.storeId == item.storeId) ||
                (item.installUrl != null && ext.row.sourceUrl == item.installUrl) ||
                ext.row.sourceUrl == item.pageUrl ||
                // Official name fallback for scripts/styles: a local import or
                // a resolved-URL source still shows Installed on its card.
                (ext.kind != "webext" && ext.row.name.equals(item.title, ignoreCase = true))
        }
    }

    private fun isListingUrl(s: StoreKey, url: String): Boolean = when (s) {
        StoreKey.GREASYFORK -> url.contains("/scripts") && !url.contains("/code/") && !Regex("/scripts/\\d+").containsMatchIn(url)
        StoreKey.USERSTYLES -> !url.contains("/style/") && !url.contains("/api/")
        StoreKey.OPENUSERJS -> !url.contains("/scripts/") && !url.contains("/install/")
        StoreKey.GITHUB, StoreKey.AMO, StoreKey.CWS -> false
    }

    private fun installedLabel(): String {
        val n = Extensions.list().size
        return if (n == 0) "Installed" else "Installed ($n)"
    }

    private fun urlFor(s: StoreKey, q: String, siteHost: String?): String = when (s) {
        StoreKey.GREASYFORK -> when {
            !siteHost.isNullOrBlank() && q == siteHost -> "https://greasyfork.org/en/scripts/by-site/${Uri.encode(siteHost)}"
            q.isNotEmpty() -> "https://greasyfork.org/en/scripts?q=${Uri.encode(q)}"
            else -> "https://greasyfork.org/en/scripts"
        }
        StoreKey.USERSTYLES -> if (q.isNotEmpty()) "https://userstyles.world/search?q=${Uri.encode(q)}" else "https://userstyles.world/explore"
        StoreKey.OPENUSERJS -> if (q.isNotEmpty()) "https://openuserjs.org/?q=${Uri.encode(q)}" else "https://openuserjs.org/"
        StoreKey.GITHUB -> if (q.isNotEmpty()) "https://github.com/search?q=${Uri.encode("$q userscript")}&type=repositories" else "https://github.com/search?q=userscript&type=repositories"
        StoreKey.AMO -> if (q.isNotEmpty()) "https://addons.mozilla.org/en-US/firefox/search/?q=${Uri.encode(q)}&type=extension" else "https://addons.mozilla.org/en-US/firefox/extensions/"
        StoreKey.CWS -> if (q.isNotEmpty()) "https://chromewebstore.google.com/search/${Uri.encode(q)}?itemTypes=EXTENSION" else "https://chromewebstore.google.com/category/extensions"
    }

    private fun fetchHttpsText(url: String, accept: String, mobileUa: Boolean = false, desktopUa: Boolean = false): String? = runCatching {
        var currentUrl = URL(url)
        var conn: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) return@runCatching null
                val host = currentUrl.host ?: return@runCatching null
                val addrs = java.net.InetAddress.getAllByName(host)
                if (addrs.isEmpty() || addrs.any { ExtMeta.isBlockedIp(it.address) }) return@runCatching null
                val next = (currentUrl.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 7000
                    readTimeout = 7000
                    setRequestProperty("Accept", accept)
                    setRequestProperty(
                        "User-Agent",
                        when {
                            desktopUa -> "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                            mobileUa -> "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                            else -> "Orion-Browser/1.0"
                        },
                    )
                }
                val code = next.responseCode
                if (code in 300..399) {
                    val loc = next.getHeaderField("Location")
                    next.disconnect()
                    if (loc.isNullOrBlank() || ++hops > 5) return@runCatching null
                    val target = URL(currentUrl, loc)
                    if (!target.protocol.equals("https", ignoreCase = true)) return@runCatching null
                    currentUrl = target
                    continue
                }
                conn = next
                if (code !in 200..299) return@runCatching null
                break
            }
            // Listing HTML/JSON only (CWS category pages run past 4 MB); installs use WebExtPkg caps.
            val maxBytes = 16 * 1024 * 1024
            conn.inputStream.use { inp ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn?.disconnect()
        }
    }.getOrNull()

    private fun makeStatusIcon(iconRes: Int, description: String, onClick: (View) -> Unit): FrameLayout =
        FrameLayout(this).apply {
            background = rounded(c.raised, dp(14f))
            contentDescription = description
            addView(Kit.icon(this@ExtStoreScreen, iconRes, c.ink, 15f), FrameLayout.LayoutParams(dpi(15f), dpi(15f), Gravity.CENTER))
            Kit.pressable(this, 0.9f)
            setOnClickListener { onClick(it) }
        }

    /** Plain-language guide to the store: sources, badges, preview + permissions, managing installed. */
    private fun showHelpSheet() {
        val s = Sheet(act, "Extension Store", "Experimental · six sources in one search")
        s.add(helpRow(R.drawable.ic_globe, 0xFF38BDF8.toInt(), "Six sources, one search",
            "Greasy Fork, UserStyles.world, OpenUserJS, GitHub, Firefox Add-ons and Chrome Web Store — all searched together. Pick a store tab to focus it, or switch between Cards and Web."))
        s.add(helpRow(R.drawable.ic_file, 0xFF2FBF71.toInt(), "What the badges mean",
            "JS = userscript, CSS = userstyle, XPI = Firefox add-on, CRX = Chrome extension. On GitHub the badge is the repo's main language — Get Script finds the .user.js or .user.css inside."))
        s.add(helpRow(R.drawable.ic_shield, 0xFF9B6BFF.toInt(), "Compatibility check before install",
            "Experimental: Install downloads the file, scans its manifest and JS APIs, and previews Works / Partial / Won't work with missing APIs and permissions before saving. Nothing runs until you confirm."))
        s.add(helpRow(R.drawable.ic_alert, 0xFFF59E0B.toInt(), "Check what it can access",
            "Scripts run on the pages they match. Prefer well-known authors and read the preview — only continue if its permissions fit the job."))
        s.add(helpRow(R.drawable.ic_settings, 0xFF8E8E93.toInt(), "Manage anytime, privately",
            "Installed lists everything on this phone. Toggle off/on to update open tabs, or tap for runtime missing-API reports and removal. Files stay local (no account or sync) and off in Incognito unless allowed."))
        s.option("Turn extensions off", "Stops every extension; back to the Not Baked page", R.drawable.ic_eye_off) {
            app.ember.browser.data.Prefs.extensionsEnabled = false
            Extensions.reloadFromDb()
            (act as? BrowserActivity)?.onExtensionsChanged(null, fromSettings = true)
            applyExtensionsGate(animate = true)
        }
        s.buttons(null, "Got it") { }
        s.show()
    }

    private fun helpRow(iconRes: Int, tint: Int, title: String, body: String): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.TOP
            setPadding(dpi(16f), dpi(10f), dpi(16f), dpi(10f))
        }
        val ink = readable(tint)
        row.addView(Kit.tile(this, iconRes, (tint and 0x00FFFFFF) or 0x26000000, 34f, 11f, ink))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Kit.text(this@ExtStoreScreen, title, 14.5f, c.ink, Kit.BOLD))
        col.addView(
            Kit.text(this@ExtStoreScreen, body, 12.5f, c.soft, Kit.REGULAR, lines = 7).apply {
                setLineSpacing(dp(2.5f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(4f) },
        )
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dpi(12f) })
        return row
    }

    private fun shortTabLabel(s: StoreKey): String = when (s) {
        StoreKey.AMO -> "Firefox"
        StoreKey.CWS -> "Chrome"
        else -> s.label
    }

    private fun makeTabChip(label: String, dotColor: Int?, onClick: () -> Unit): ChipUi {
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(1f), 0, dpi(1f), dpi(2f))
            Kit.pressable(this, 0.94f)
            setOnClickListener { Haptics.tap(it); onClick() }
        }
        val dot = dotColor?.let { col ->
            View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(readable(col))
                }
            }.also { d ->
                box.addView(d, LinearLayout.LayoutParams(dpi(6f), dpi(6f)).apply { marginEnd = dpi(6f) })
            }
        }
        val tv = Kit.text(this, label, 13.5f, c.soft, Kit.BRIC).apply { maxLines = 1 }
        box.addView(tv)
        val count = Kit.text(this, "", 11f, c.soft, Kit.MEDIUM).apply {
            maxLines = 1
            fontFeatureSettings = "tnum"
            visibility = View.GONE
        }
        box.addView(count, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(5f) })
        return ChipUi(box, dot, tv, count)
    }

    private fun makeModeSegment(label: String, onClick: () -> Unit): TextView =
        Kit.text(this, label, 11.5f, c.soft, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(11f), 0, dpi(11f), 0)
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
        }

    private fun paintModeSegment(tv: TextView, active: Boolean) {
        tv.background = if (active) rounded(c.card, dp(12f)) else null
        tv.setTextColor(if (active) c.ink else c.soft)
    }

    private fun glass() = Glass(dp(1f), rim = false, border = if (c.dark) 0x1FFFFFFF else 0x14000000).apply {
        setColor(if (c.dark) 0xFF1C1C1E.toInt() else Color.WHITE)
        cornerRadius = dp(28f)
    }

    private fun toast(msg: String) {
        val root = window.decorView as FrameLayout
        val t = Kit.text(this, msg, 14f, if (c.dark) 0xFF111113.toInt() else Color.WHITE, Kit.BOLD).apply {
            gravity = Gravity.CENTER; setPadding(dpi(20f), 0, dpi(20f), 0)
            background = rounded(if (c.dark) 0xFFF5F5F7.toInt() else 0xFF111113.toInt(), dp(22f)); elevation = dp(6f)
            alpha = 0f; translationY = dp(20f)
        }
        root.addView(t, FrameLayout.LayoutParams(-2, dpi(44f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(48f) })
        t.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(Kit.EASE).start()
        t.postDelayed({ t.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(t) }.start() }, 1800)
    }

    private fun dpi(v: Float) = dp(v).toInt()
}
