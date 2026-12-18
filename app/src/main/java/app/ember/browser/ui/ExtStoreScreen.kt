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
 * Osiris Extension Store: unifies Greasy Fork, UserStyles, OpenUserJS, and GitHub into
 * clean One UI store cards with instant 4-store search, direct .user.js/.user.css install,
 * and a 1-tap switch to each store's live WebView whenever needed.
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
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var chipRow: LinearLayout
    private lateinit var instChip: TextView
    private lateinit var statusStrip: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var modeToggle: LinearLayout
    private lateinit var cardsModeBtn: TextView
    private lateinit var webModeBtn: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var feedScroll: ScrollView
    private lateinit var feedCol: LinearLayout
    private lateinit var installedScroll: ScrollView
    private lateinit var installedCol: LinearLayout

    private data class ChipUi(val box: LinearLayout, val dot: View?, val text: TextView)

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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = c.background()
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
        }

        // Top One UI header: Extensions title + Installed pill + Import pill
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), dpi(12f), dpi(14f), dpi(8f))
        }
        top.addView(
            Kit.text(this, "Extensions", 21f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        instChip = Kit.text(this, installedLabel(), 12.5f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(12f), 0, dpi(12f), 0)
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                selectTab(if (activeTab == TAB_INSTALLED) TAB_ALL else TAB_INSTALLED)
            }
        }
        top.addView(instChip, LinearLayout.LayoutParams(-2, dpi(34f)).apply { marginEnd = dpi(8f) })
        val importBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c.raised, dp(17f))
            setPadding(dpi(11f), 0, dpi(12f), 0)
            Kit.pressable(this)
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_plus, c.ink, 14f))
            addView(Kit.text(this@ExtStoreScreen, "Import", 12.5f, c.ink, Kit.BOLD).apply { setPadding(dpi(5f), 0, 0, 0) })
            setOnClickListener {
                Haptics.tap(it)
                startActivityForResult(ExtUi.buildImportIntent(), REQ_IMPORT)
            }
        }
        top.addView(importBtn, LinearLayout.LayoutParams(-2, dpi(34f)))
        root.addView(top)

        // Store filter tabs: All + 4 individual stores
        chipRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(14f), 0, dpi(14f), dpi(6f))
        }
        tabChips.clear()
        tabChips += makeTabChip("All", null) { selectTab(TAB_ALL) }
        STORES.forEachIndexed { idx, s ->
            tabChips += makeTabChip(s.label, s.accentRgb) { selectTab(idx + 1) }
        }
        tabChips.forEachIndexed { i, chip ->
            chipRow.addView(chip.box, LinearLayout.LayoutParams(-2, dpi(33f)).apply {
                if (i < tabChips.lastIndex) marginEnd = dpi(5f)
            })
        }
        chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dpi(16f))
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipRow)
        }
        root.addView(chipScroll)

        // Compact status + Cards/Web mode switcher strip
        statusStrip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), dpi(2f), dpi(14f), dpi(8f))
        }
        statusText = Kit.text(this, "Loading 4 stores…", 12f, c.soft, Kit.MEDIUM)
        statusStrip.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))

        refreshBtn = Kit.text(this, "Refresh", 11.5f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(c.raised, dp(13f))
            setPadding(dpi(11f), 0, dpi(11f), 0)
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); loadAllStores() }
        }
        statusStrip.addView(refreshBtn, LinearLayout.LayoutParams(-2, dpi(26f)))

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
            setPadding(dpi(12f), 0, dpi(12f), 0)
            clipToPadding = false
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
            hint = "Search all 6 stores…"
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
            visibility = if (search.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            setPadding(dpi(6f), dpi(6f), dpi(6f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                search.setText("")
                submitSearch("")
            }
        }
        field.addView(clearSearchBtn, LinearLayout.LayoutParams(dpi(30f), dpi(30f)))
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
        setContentView(root)
        root.post {
            root.requestFocus()
            search.clearFocus()
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
        }

        loadAllStores()
        selectTab(TAB_ALL)
        rebuildInstalled()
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

    override fun onDestroy() {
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
        // Return any store tab back to clean Cards mode on explicit new search
        for (i in 0 until STORE_COUNT) webMode[i] = false
        loadAllStores()
        if (activeTab == TAB_INSTALLED) selectTab(TAB_ALL) else applyViewportMode()
    }

    private fun loadAllStores() {
        val gen = searchGen.incrementAndGet()
        val q = currentQuery.ifEmpty { if (useSiteMatch) initialSiteHost.orEmpty() else "" }
        val site = if (useSiteMatch) initialSiteHost else null

        for (i in 0 until STORE_COUNT) {
            storeLoading[i] = true
            storeStatus[i] = "loading"
            storeItems[i] = emptyList()
        }

        // Stores 0 & 2 (Greasy Fork, OpenUserJS): load in WebViews so Cloudflare/site search works cleanly
        for (idx in intArrayOf(0, 2)) {
            val w = ensureStoreWebView(idx)
            w.onResume()
            val url = urlFor(STORES[idx], q, site)
            storeUrls[idx] = url
            storeProgress[idx] = 15
            w.loadUrl(url)
        }

        // Store 1 (UserStyles): fast direct SSR fetch, falling back to WebView DOM if empty
        val uswUrl = urlFor(StoreKey.USERSTYLES, q, site)
        storeUrls[1] = uswUrl
        storeViews[1]?.loadUrl(uswUrl)
        io.execute {
            val html = fetchHttpsText(uswUrl, "text/html,application/xhtml+xml", mobileUa = true)
            val parsed = if (html != null) ExtStoreParser.parseUserStylesHtml(html) else emptyList()
            main.post {
                if (gen != searchGen.get()) return@post
                if (parsed.isNotEmpty()) {
                    storeLoading[1] = false
                    storeItems[1] = parsed
                    storeStatus[1] = "ok"
                    storeProgress[1] = 100
                    updateStoreViewsUi(1)
                } else {
                    val w = ensureStoreWebView(1)
                    w.onResume()
                    storeProgress[1] = 15
                    w.loadUrl(uswUrl)
                }
            }
        }

        // Store 3 (GitHub): fetch via official REST Search API in background (fast, clean JSON)
        val ghSearchUrl = urlFor(StoreKey.GITHUB, q, site)
        storeUrls[3] = ghSearchUrl
        storeViews[3]?.loadUrl(ghSearchUrl)
        io.execute {
            val ghQuery = if (q.isNotEmpty()) "$q userscript" else "userscript"
            val apiUrl = "https://api.github.com/search/repositories?q=${Uri.encode(ghQuery)}&sort=stars&per_page=20"
            val body = fetchHttpsText(apiUrl, "application/vnd.github+json")
            val parsed = if (body != null) ExtStoreParser.parseGitHubJson(body) else emptyList()
            main.post {
                if (gen != searchGen.get()) return@post
                storeLoading[3] = false
                storeItems[3] = parsed
                storeStatus[3] = if (body != null) "ok" else "error"
                storeProgress[3] = 100
                updateStoreViewsUi(3)
            }
        }

        // Store 4 (Firefox Add-ons / AMO): direct public v5 REST JSON search with 1-tap .xpi install
        val amoPageUrl = urlFor(StoreKey.AMO, q, site)
        storeUrls[4] = amoPageUrl
        storeViews[4]?.loadUrl(amoPageUrl)
        io.execute {
            val apiUrl = if (q.isNotEmpty()) {
                "https://addons.mozilla.org/api/v5/addons/search/?q=${Uri.encode(q)}&type=extension&page_size=20&sort=users"
            } else {
                "https://addons.mozilla.org/api/v5/addons/search/?type=extension&page_size=20&sort=users"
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

        // Store 5 (Chrome Web Store): live WebView store (auto-extracts CRX download on detail pages)
        val cwsUrl = urlFor(StoreKey.CWS, q, site)
        storeUrls[5] = cwsUrl
        storeLoading[5] = false
        storeStatus[5] = "ok"
        storeProgress[5] = 100
        storeViews[5]?.loadUrl(cwsUrl)

        updateStatusStrip()
        rebuildFeed()
        updateProgress()
    }

    private fun selectTab(tabIdx: Int) {
        activeTab = tabIdx
        tabChips.forEachIndexed { i, chip ->
            val on = i == tabIdx
            chip.box.background = rounded(if (on) c.accent else c.raised, dp(18f))
            chip.text.setTextColor(if (on) c.onAccent else c.ink)
            chip.dot?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (on) c.onAccent else (STORES.getOrNull(i - 1)?.accentRgb ?: c.accent))
            }
        }
        if (tabIdx in 0..4) {
            chipScroll.post {
                val target = tabChips.getOrNull(tabIdx)?.box ?: return@post
                val x = (target.left - (chipScroll.width - target.width) / 2).coerceAtLeast(0)
                chipScroll.smoothScrollTo(x, 0)
            }
        }
        updateInstalledChipStyle()
        applyViewportMode()
        if (tabIdx == TAB_INSTALLED) rebuildInstalled() else rebuildFeed()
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
        val showWeb = activeTab in 1..STORE_COUNT && (webMode[sIdx] || STORES[sIdx] == StoreKey.CWS)
        if (showWeb && sIdx in 0 until STORE_COUNT && storeViews[sIdx] == null) {
            ensureStoreWebView(sIdx).apply {
                onResume()
                storeUrls[sIdx]?.let { loadUrl(it) }
            }
        }

        statusStrip.visibility = if (isInstalled) View.GONE else View.VISIBLE
        bar.visibility = if (isInstalled) View.GONE else View.VISIBLE
        installedScroll.visibility = if (isInstalled) View.VISIBLE else View.GONE
        webFrame.visibility = if (showWeb) View.VISIBLE else View.GONE
        feedScroll.visibility = if (!isInstalled && !showWeb) View.VISIBLE else View.GONE

        if (activeTab in 1..STORE_COUNT) {
            modeToggle.visibility = View.VISIBLE
            refreshBtn.visibility = View.GONE
            paintModeSegment(cardsModeBtn, !showWeb)
            paintModeSegment(webModeBtn, showWeb)
        } else {
            modeToggle.visibility = View.GONE
            refreshBtn.visibility = View.VISIBLE
        }

        storeViews.forEachIndexed { i, w ->
            w?.visibility = if (showWeb && i == sIdx) View.VISIBLE else View.GONE
            if (screenVisible) w?.onResume()
        }
        updateStatusStrip()
        updateProgress()
    }

    private fun updateStatusStrip() {
        if (!::statusText.isInitialized) return
        if (activeTab == TAB_ALL) {
            val loadingCount = storeLoading.count { it }
            val total = storeItems.sumOf { it.size }
            statusText.text = when {
                loadingCount > 0 && total == 0 -> "Searching $STORE_COUNT stores…"
                loadingCount > 0 -> "Loaded $total items · updating ${loadingCount} store(s)…"
                total > 0 -> "$STORE_COUNT stores · $total results"
                else -> "No matching scripts found"
            }
            return
        }
        if (activeTab in 1..STORE_COUNT) {
            val i = activeTab - 1
            val s = STORES[i]
            val n = storeItems[i].size
            statusText.text = when {
                webMode[i] -> "${s.label} · Live web view"
                storeLoading[i] -> "Loading ${s.label}…"
                storeStatus[i] == "challenge" -> "${s.label} needs verification — tap Web"
                n > 0 -> "${s.label} · $n results"
                else -> "${s.label} · 0 results"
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
                    if (req.isForMainFrame && (ExtMeta.isUserScriptUrl(u) || WebExtPkg.isPackageName(u))) {
                        (act as? BrowserActivity)?.installExtensionFromStore(u)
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
                    (act as? BrowserActivity)?.installExtensionFromStore(url, isPackage = pkgUrl)
                }
            }
        }
        if (idx == 3 && genAtBind == searchGen.get()) storeLoading[3] = false
        storeViews[idx] = w
        webFrame.addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        if (idx < 3) {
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
                if (expectedGen != searchGen.get()) return@evaluateJavascript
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
            background = rounded(c.card, dp(20f))
            setPadding(dpi(16f), dpi(14f), dpi(16f), dpi(14f))
            Kit.pressable(this, 0.985f)
            setOnClickListener {
                Haptics.tap(it)
                openItemInWeb(item)
            }
        }

        // Top row: colored store pill + JS/CSS chip + metric
        val metaRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val tintBg = (item.store.accentRgb and 0x00FFFFFF) or 0x24000000
        val storePill = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(tintBg, dp(10f))
            setPadding(dpi(8f), dpi(3f), dpi(9f), dpi(3f))
            addView(View(this@ExtStoreScreen).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(item.store.accentRgb)
                }
            }, LinearLayout.LayoutParams(dpi(6f), dpi(6f)).apply { marginEnd = dpi(5f) })
            addView(Kit.text(this@ExtStoreScreen, item.store.label, 11f, item.store.accentRgb, Kit.BOLD))
        }
        metaRow.addView(storePill)

        metaRow.addView(
            Kit.text(this, item.badge, 10.5f, c.soft, Kit.BOLD).apply {
                background = rounded(c.raised, dp(10f))
                setPadding(dpi(8f), dpi(3f), dpi(8f), dpi(3f))
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(6f) },
        )
        metaRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (item.meta.isNotEmpty()) {
            metaRow.addView(Kit.text(this, item.meta, 11.5f, c.soft, Kit.MEDIUM))
        }
        card.addView(metaRow)

        // Title
        card.addView(
            Kit.text(this, item.title, 16f, c.ink, Kit.BOLD, lines = 2).apply {
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(9f) },
        )

        // Description
        if (item.description.isNotEmpty()) {
            card.addView(
                Kit.text(this, item.description, 13.5f, c.soft, Kit.REGULAR, lines = 3).apply {
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(dp(2f), 1f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(5f) },
            )
        }

        // Bottom row: author + Page button + Install button
        val footer = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val authorLabel = if (item.author.isNotEmpty()) "by ${item.author}" else item.store.label
        footer.addView(
            Kit.text(this, authorLabel, 12.5f, c.soft, Kit.MEDIUM),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) },
        )

        val pageBtn = Kit.text(this, "Page", 12f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(c.raised, dp(15f))
            setPadding(dpi(12f), 0, dpi(12f), 0)
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                openItemInWeb(item)
            }
        }
        footer.addView(pageBtn, LinearLayout.LayoutParams(-2, dpi(30f)))

        val existing = findMatchingInstalled(item, installed)
        val actionLabel = when {
            existing != null -> "Installed"
            item.installUrl != null -> "Install"
            else -> "Get Script"
        }
        val installBg = if (existing != null) (0x242FBF71) else c.accent
        val installFg = if (existing != null) 0xFF2FBF71.toInt() else c.onAccent

        val installBtn = Kit.text(this, actionLabel, 12f, installFg, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(installBg, dp(15f))
            setPadding(dpi(14f), 0, dpi(14f), 0)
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
                    (act as? BrowserActivity)?.installExtensionFromStore(direct)
                } else {
                    resolveAndInstallGitHub(btn as TextView, item)
                }
            }
        }
        footer.addView(installBtn, LinearLayout.LayoutParams(-2, dpi(30f)).apply { marginStart = dpi(7f) })

        card.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(12f) })
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(10f) }
        }
    }

    private fun openItemInWeb(item: StoreItem) {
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
        if (item.fullName.isBlank()) {
            openItemInWeb(item)
            return
        }
        btn.isEnabled = false
        btn.text = "Checking…"
        io.execute {
            val json = fetchHttpsText(
                "https://api.github.com/repos/${item.fullName}/contents",
                "application/vnd.github+json",
            )
            val dl = json?.let { ExtStoreParser.pickGitHubScriptDownloadUrl(it) }
            main.post {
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
                background = rounded(c.card, dp(20f))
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
            barView(220f, 13f, topDp = 8f)
            barView(170f, 13f, topDp = 6f)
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
        val label = storeIdx?.let { STORES[it].label } ?: "stores"
        val isChallenge = storeIdx != null && storeStatus[storeIdx] == "challenge"
        val title = if (isChallenge) "$label needs quick verification" else "No cards extracted for $label"
        val sub = if (isChallenge) {
            "Open the live Web view to pass the browser check, or try another store tab above."
        } else {
            "Try another keyword below, or switch to live Web view to browse directly."
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(c.card, dp(20f))
            setPadding(dpi(22f), dpi(26f), dpi(22f), dpi(24f))
        }
        card.addView(Kit.tile(this, R.drawable.ic_globe, c.raised, 44f, 14f, c.accent))
        card.addView(
            Kit.text(this, title, 16f, c.ink, Kit.BOLD).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(12f) },
        )
        card.addView(
            Kit.text(this, sub, 13.5f, c.soft, lines = 3).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(2f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) },
        )
        val btnText = if (storeIdx != null) "Open ${STORES[storeIdx].label} Web" else "Retry Search"
        val action = Kit.text(this, btnText, 13f, c.onAccent, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(c.accent, dp(18f))
            setPadding(dpi(18f), 0, dpi(18f), 0)
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                if (storeIdx != null) setStoreWebMode(storeIdx, true) else loadAllStores()
            }
        }
        card.addView(action, LinearLayout.LayoutParams(-2, dpi(36f)).apply { topMargin = dpi(16f) })
        feedCol.addView(card)
    }

    private fun buildVerifyBanner(msg: String, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c.raised, dp(16f))
            setPadding(dpi(14f), dpi(12f), dpi(14f), dpi(12f))
            Kit.pressable(this)
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_info, c.soft, 18f))
            addView(
                Kit.text(this@ExtStoreScreen, msg, 12.5f, c.ink, Kit.MEDIUM),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dpi(10f); marginEnd = dpi(8f) },
            )
            addView(Kit.icon(this@ExtStoreScreen, R.drawable.ic_chevron_right, c.soft, 16f))
            setOnClickListener { Haptics.tap(it); onClick() }
        }

    private fun updateProgress() {
        val showWeb = activeTab in 1..STORE_COUNT && (webMode[activeTab - 1] || STORES[activeTab - 1] == StoreKey.CWS)
        val p = if (showWeb) storeProgress[activeTab - 1] else 100
        if (p in 1..99) {
            progressBar.visibility = View.VISIBLE
            progressBar.pivotX = 0f
            progressBar.scaleX = p / 100f
        } else {
            progressBar.visibility = View.GONE
        }
    }

    private fun rebuildInstalled() {
        if (!::installedCol.isInitialized) return
        installedCol.removeAllViews()
        val list = Extensions.list()
        if (list.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(c.card, dp(20f))
                setPadding(dpi(24f), dpi(34f), dpi(24f), dpi(30f))
            }
            emptyCard.addView(Kit.tile(this, R.drawable.ic_extensions, c.raised, 44f, 14f, c.soft))
            emptyCard.addView(
                Kit.text(this, "No extensions installed yet", 15.5f, c.ink, Kit.BOLD),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(12f) },
            )
            emptyCard.addView(
                Kit.text(this, "Browse any store tab or tap Import to add a .user.js or .user.css file.", 13.5f, c.soft, lines = 3)
                    .apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) },
            )
            installedCol.addView(emptyCard)
            return
        }
        val ba = act as? BrowserActivity
        val tabs = ba?.openTabsSnapshot().orEmpty()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, dp(20f))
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
            row.addView(Kit.tile(this, R.drawable.ic_extensions, c.raised, 36f, 10f, c.ink))
            val txt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(14f), 0, dpi(10f), 0) }
            txt.addView(Kit.text(this, ext.row.name, 15.5f, c.ink, Kit.MEDIUM))
            val ver = ext.row.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
            val inc = if (ext.row.incognito) " · Incognito" else ""
            val ruleCount = ext.matches.size + ext.includes.size
            txt.addView(Kit.text(this, "$ver$ruleCount rule(s)$inc", 12.5f, c.soft))
            row.addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
            val sw = OSwitch(this, ext.row.enabled, c.accent, c.raised).apply {
                onChange = { on ->
                    Extensions.setEnabled(ext.row.id, on)
                    refreshUi()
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
            else (item.installUrl != null && ext.row.sourceUrl == item.installUrl) ||
                ext.row.sourceUrl == item.pageUrl ||
                ext.row.name.equals(item.title, ignoreCase = true)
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
        StoreKey.CWS -> if (q.isNotEmpty()) "https://chromewebstore.google.com/search/${Uri.encode(q)}" else "https://chromewebstore.google.com/"
    }

    private fun fetchHttpsText(url: String, accept: String, mobileUa: Boolean = false): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 7000
            readTimeout = 7000
            setRequestProperty("Accept", accept)
            setRequestProperty(
                "User-Agent",
                if (mobileUa) "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                else "Osiris-Browser/1.0",
            )
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val maxBytes = 2 * 1024 * 1024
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
            conn.disconnect()
        }
    }.getOrNull()

    private fun makeTabChip(label: String, dotColor: Int?, onClick: () -> Unit): ChipUi {
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(10f), 0, dpi(10f), 0)
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
        }
        val dot = dotColor?.let { col ->
            View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(col)
                }
            }.also { d ->
                box.addView(d, LinearLayout.LayoutParams(dpi(6f), dpi(6f)).apply { marginEnd = dpi(5f) })
            }
        }
        val tv = Kit.text(this, label, 11.5f, c.ink, Kit.BOLD).apply { maxLines = 1 }
        box.addView(tv)
        return ChipUi(box, dot, tv)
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
