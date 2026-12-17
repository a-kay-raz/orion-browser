package app.ember.browser.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.ember.browser.BrowserActivity
import app.ember.browser.FileNames
import app.ember.browser.R
import app.ember.browser.adblock.Adblock
import app.ember.browser.ext.ExtMeta
import app.ember.browser.ext.Extensions
import java.util.concurrent.Executors

/**
 * Osiris Extension Store: 4 script/style stores in one unified One UI screen.
 * Searching queries all 4 stores at once; store pills switch cleanly between them,
 * and an Installed tab sits beside them alongside one-tap local file import.
 */
@SuppressLint("SetJavaScriptEnabled")
class ExtStoreScreen(
    act: Activity,
    host: ScreenHost,
    initialQuery: String? = null,
    private val initialSiteHost: String? = null,
) : Screen(act, host) {

    private enum class Store(val label: String) {
        GREASYFORK("Greasy Fork"),
        USERSTYLES("UserStyles"),
        OPENUSERJS("OpenUserJS"),
        GITHUB("GitHub"),
    }

    private companion object {
        const val TAB_INSTALLED = 4
        const val REQ_IMPORT = 10
    }

    private lateinit var c: Kit.Colors
    private lateinit var viewport: FrameLayout
    private lateinit var progressBar: View
    private lateinit var search: EditText
    private lateinit var bar: LinearLayout
    private lateinit var chipRow: LinearLayout
    private lateinit var instChip: TextView
    private lateinit var installedScroll: ScrollView
    private lateinit var installedCol: LinearLayout

    private val storeViews = arrayOfNulls<WebView>(4)
    private val storeHandlers = arrayOfNulls<androidx.webkit.ScriptHandler>(4)
    private val storeProgress = IntArray(4) { 100 }
    private val storeUrls = arrayOfNulls<String>(4)
    private val chipViews = ArrayList<TextView>(5)
    private var activeTab = 0
    private var currentQuery: String = initialQuery?.trim().orEmpty()
    private var useSiteMatch = !initialSiteHost.isNullOrBlank() && currentQuery.isBlank()

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun create() {
        c = Kit.Colors(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = c.background()
        }

        // Compact One UI top title + Installed + Import pills
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(20f), dpi(12f), dpi(14f), dpi(8f))
        }
        top.addView(
            Kit.text(this, "Extensions", 25f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        instChip = makeChip(installedLabel()) { selectTab(if (activeTab == TAB_INSTALLED) 0 else TAB_INSTALLED) }
        top.addView(instChip, LinearLayout.LayoutParams(-2, dpi(34f)).apply { marginEnd = dpi(8f) })
        val importBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c.raised, dp(17f))
            setPadding(dpi(11f), dpi(7f), dpi(12f), dpi(7f))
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

        // All 4 store tabs evenly visible at once with zero horizontal clipping
        chipRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(12f), 0, dpi(12f), dpi(8f))
        }
        chipViews.clear()
        Store.values().forEachIndexed { idx, st ->
            val tv = makeChip(st.label, sizeSp = 12f, hPadDp = 6f) { selectTab(idx) }
            tv.maxLines = 1
            chipViews += tv
            chipRow.addView(tv, LinearLayout.LayoutParams(0, dpi(34f), 1f).apply {
                if (idx < 3) marginEnd = dpi(6f)
            })
        }
        chipViews += instChip
        root.addView(chipRow)

        // Store + Installed viewport container
        viewport = FrameLayout(this).apply {
            background = rounded(c.card, dp(22f))
            clipToOutline = true
        }
        installedScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
        }
        installedCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpi(6f), 0, dpi(18f))
        }
        installedScroll.addView(installedCol)
        viewport.addView(installedScroll, FrameLayout.LayoutParams(-1, -1))

        progressBar = View(this).apply {
            setBackgroundColor(c.accent)
            visibility = View.GONE
        }
        viewport.addView(progressBar, FrameLayout.LayoutParams(-1, dpi(2.5f), Gravity.TOP))

        root.addView(viewport, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            marginStart = dpi(10f); marginEnd = dpi(10f)
        })

        // Bottom one-handed search bar (searches all 4 stores simultaneously)
        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass()
            elevation = dp(8f)
            setPadding(dpi(18f), 0, dpi(12f), 0)
        }
        field.addView(Kit.icon(this, R.drawable.ic_search, c.soft, 20f))
        search = EditText(this).apply {
            hint = "Search all 4 stores…"
            setSingleLine()
            background = null
            setPadding(dpi(10f), 0, 0, 0)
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

        // Open all 4 store WebViews at once and show Installed list synced
        loadAllStores()
        selectTab(0)
        rebuildInstalled()
    }

    override fun onShow() {
        refreshUi()
        storeViews[activeTab]?.onResume()
    }

    override fun onHide() {
        storeViews.forEach { it?.onPause() }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        storeHandlers.forEachIndexed { i, h -> runCatching { h?.remove() }; storeHandlers[i] = null }
        storeViews.forEachIndexed { i, w ->
            if (w != null) {
                (w.parent as? android.view.ViewGroup)?.removeView(w)
                w.stopLoading()
                w.destroy()
                storeViews[i] = null
            }
        }
    }

    /** Back button navigates back inside the active store first, or returns from Installed to Greasy Fork. */
    fun goBackIfPossible(): Boolean {
        if (activeTab == TAB_INSTALLED) {
            selectTab(0)
            return true
        }
        val w = storeViews.getOrNull(activeTab)
        if (w != null && w.canGoBack()) {
            w.goBack()
            return true
        }
        return false
    }

    fun refreshUi() {
        if (chipViews.size > TAB_INSTALLED) chipViews[TAB_INSTALLED].text = installedLabel()
        rebuildInstalled()
    }

    fun applyQuery(query: String?, siteHost: String? = null) {
        val clean = query?.trim().orEmpty()
        useSiteMatch = !siteHost.isNullOrBlank() && clean.isBlank()
        currentQuery = clean.ifEmpty { siteHost.orEmpty() }
        if (::search.isInitialized) search.setText(currentQuery)
        loadAllStores()
        if (activeTab == TAB_INSTALLED) selectTab(0)
    }

    private fun submitSearch(raw: String) {
        currentQuery = raw.trim()
        useSiteMatch = false
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(search.windowToken, 0)
        loadAllStores()
        if (activeTab == TAB_INSTALLED) selectTab(0)
    }

    private fun loadAllStores() {
        val q = currentQuery.ifEmpty { if (useSiteMatch) initialSiteHost.orEmpty() else "" }
        Store.values().forEachIndexed { idx, s ->
            val w = ensureStoreWebView(idx)
            val url = urlFor(s, q, if (useSiteMatch) initialSiteHost else null)
            storeUrls[idx] = url
            storeProgress[idx] = 10
            w.loadUrl(url)
        }
        updateProgress()
    }

    private fun selectTab(tabIdx: Int) {
        activeTab = tabIdx
        chipViews.forEachIndexed { i, tv ->
            val on = i == tabIdx
            tv.background = rounded(if (on) c.accent else c.raised, dp(18f))
            tv.setTextColor(if (on) c.onAccent else c.ink)
        }
        storeViews.forEachIndexed { i, w ->
            w?.visibility = if (i == tabIdx) View.VISIBLE else View.GONE
            if (i == tabIdx) w?.onResume() else w?.onPause()
        }
        installedScroll.visibility = if (tabIdx == TAB_INSTALLED) View.VISIBLE else View.GONE
        bar.visibility = if (tabIdx == TAB_INSTALLED) View.GONE else View.VISIBLE
        if (tabIdx == TAB_INSTALLED) rebuildInstalled()
        updateProgress()
    }

    private fun ensureStoreWebView(idx: Int): WebView {
        storeViews[idx]?.let { return it }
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
                userAgentString = WebSettings.getDefaultUserAgent(act).replace("; wv)", ")").replace(Regex("Version/\\d+\\.\\d+ "), "")
            }
            setBackgroundColor(c.card)
            visibility = if (idx == activeTab) View.VISIBLE else View.GONE
            storeHandlers[idx] = Extensions.attachStoreHelper(this)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    storeUrls[idx] = url
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                    storeUrls[idx] = url
                }

                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    val u = req.url?.toString() ?: return false
                    if (req.isForMainFrame && ExtMeta.isUserScriptUrl(u)) {
                        (act as? BrowserActivity)?.installExtensionFromStore(u)
                        return true
                    }
                    return false
                }

                override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                    Adblock.intercept(req, storeUrls[idx])
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    storeProgress[idx] = newProgress
                    if (idx == activeTab) updateProgress()
                }
            }
            setDownloadListener { url, _, cd, mime, _ ->
                val guessed = FileNames.guess(url, cd, mime)
                if (url.startsWith("https://", ignoreCase = true) &&
                    (ExtMeta.isUserScriptUrl(url) || guessed.endsWith(".user.js", true) || guessed.endsWith(".user.css", true))
                ) {
                    (act as? BrowserActivity)?.installExtensionFromStore(url)
                }
            }
        }
        storeViews[idx] = w
        viewport.addView(w, 0, FrameLayout.LayoutParams(-1, -1))
        return w
    }

    private fun updateProgress() {
        val p = if (activeTab in 0..3) storeProgress[activeTab] else 100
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
            installedCol.addView(
                Kit.text(this, "No extensions installed yet.\nBrowse any store tab above or tap Import.", 14.5f, c.soft, lines = 3)
                    .apply { gravity = Gravity.CENTER; setPadding(dpi(24f), dpi(48f), dpi(24f), dpi(24f)) },
            )
            return
        }
        val ba = act as? BrowserActivity
        val tabs = ba?.openTabsSnapshot().orEmpty()
        list.forEachIndexed { idx, ext ->
            if (idx > 0) {
                installedCol.addView(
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
            row.addView(Kit.tile(this, R.drawable.ic_extensions, c.raised, 36f, 8f, c.ink))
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
            installedCol.addView(row)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_IMPORT && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            ExtUi.importFromUri(act, io, main, uri, onError = { toast(it) }) { ext ->
                refreshUi()
                toast("${ext.row.name} installed")
                (act as? BrowserActivity)?.onExtensionsChanged(ext.row.id, fromSettings = true)
            }
        }
    }

    private fun installedLabel(): String {
        val n = Extensions.list().size
        return if (n == 0) "Installed" else "Installed ($n)"
    }

    private fun urlFor(s: Store, q: String, siteHost: String?): String = when (s) {
        Store.GREASYFORK -> when {
            !siteHost.isNullOrBlank() && q == siteHost -> "https://greasyfork.org/en/scripts/by-site/${Uri.encode(siteHost)}"
            q.isNotEmpty() -> "https://greasyfork.org/en/scripts?q=${Uri.encode(q)}"
            else -> "https://greasyfork.org/en/scripts"
        }
        Store.USERSTYLES -> if (q.isNotEmpty()) "https://userstyles.world/?q=${Uri.encode(q)}" else "https://userstyles.world/"
        Store.OPENUSERJS -> if (q.isNotEmpty()) "https://openuserjs.org/?q=${Uri.encode(q)}" else "https://openuserjs.org/"
        Store.GITHUB -> if (q.isNotEmpty()) "https://github.com/search?q=${Uri.encode("$q userscript")}&type=repositories" else "https://github.com/search?q=userscript&type=repositories"
    }

    private fun makeChip(label: String, sizeSp: Float = 12.5f, hPadDp: Float = 12f, onClick: () -> Unit): TextView =
        Kit.text(this, label, sizeSp, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(hPadDp), 0, dpi(hPadDp), 0)
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
        }

    private fun glass() = Glass(dp(1f), rim = false, border = if (c.dark) 0x1FFFFFFF else 0x14000000).apply {
        setColor(if (c.dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt())
        cornerRadius = dp(28f)
    }

    private fun toast(msg: String) {
        val root = window.decorView as FrameLayout
        val t = Kit.text(this, msg, 14f, if (c.dark) 0xFF111113.toInt() else android.graphics.Color.WHITE, Kit.BOLD).apply {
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
