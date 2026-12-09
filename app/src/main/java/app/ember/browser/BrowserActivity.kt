package app.ember.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PictureInPictureParams
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Db
import app.ember.browser.data.Prefs
import app.ember.browser.data.SearchEngine
import app.ember.browser.ui.CardInfo
import app.ember.browser.ui.Face
import app.ember.browser.ui.Haptics
import app.ember.browser.ui.Island
import app.ember.browser.ui.IslandHost
import app.ember.browser.ui.ListActivity
import app.ember.browser.ui.Palette
import app.ember.browser.ui.SettingsActivity
import app.ember.browser.ui.Spring
import app.ember.browser.ui.spring
import app.ember.browser.ui.Wallet
import app.ember.browser.ui.WalletHost
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * The browser. All chrome is the Ember Island (bottom capsule) and the Wallet (tab cards).
 * Android's edge swipe is "back".
 */
@SuppressLint("SetJavaScriptEnabled")
class BrowserActivity : Activity(), IslandHost, WalletHost, Downloads.Ui {

    companion object {
        private const val REQ_FILE = 1
        private const val REQ_LIST = 2
        private const val PERM_NOTIF = 77
        private const val PERM_WEB = 10
        private const val PERM_GEO = 11
        private const val PERM_STORAGE = 12
        private const val INCOGNITO_PROFILE = "incognito"

        fun ensureStoragePermission(a: Activity): Boolean {
            if (Build.VERSION.SDK_INT >= 29) return true
            if (a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return true
            a.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), PERM_STORAGE)
            return false
        }
    }

    // ---- views ----
    private lateinit var root: FrameLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var scrim: View
    private lateinit var fullscreen: FrameLayout
    private lateinit var island: Island
    private lateinit var wallet: Wallet

    // ---- state ----
    private val tabs = ArrayList<Tab>()
    private var current: Tab? = null
    private var nextId = 1L
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var downloads: Downloads
    private lateinit var suggestions: Suggestions
    private var docStartScripts = false
    /** Per-WebView document-start scripts carrying scriptlets for strict-CSP sites. */
    private val scriptletHandles = HashMap<WebView, MutableList<androidx.webkit.ScriptHandler>>()
    private var mobileUA = ""
    private var desktopUA = ""
    private var sessionBlocked = 0L

    private var mediaTab: Tab? = null
    private var mediaTitle = ""
    private var mediaPlaying = false

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null

    private var insetTop = 0
    private var insetBottom = 0
    private var insetNav = 0

    // =================================================================== lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        root = findViewById(R.id.root)
        webContainer = findViewById(R.id.webContainer)
        swipe = findViewById(R.id.swipe)
        scrim = findViewById(R.id.scrim)
        fullscreen = findViewById(R.id.fullscreen)

        island = Island(this, this)
        root.addView(island, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        wallet = Wallet(this, this)
        wallet.elevation = resources.displayMetrics.density * 14
        root.addView(wallet, FrameLayout.LayoutParams(-1, -1))
        fullscreen.bringToFront()

        scrim.setOnClickListener { island.rest() }
        swipe.setColorSchemeColors(Palette.ACCENT)
        swipe.setOnRefreshListener { current?.webView?.reload() ?: run { swipe.isRefreshing = false } }
        swipe.setOnChildScrollUpCallback { _, _ ->
            val t = current
            t == null || (t.webView?.scrollY ?: 0) > 0 || !t.atTop
        }
        setupInsets()

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        PageScripts.load(this)
        docStartScripts = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        Adblock.onEngineChanged = { refreshScriptlets() }
        val def = WebSettings.getDefaultUserAgent(this)
        mobileUA = def.replace("; wv)", ")").replace(Regex("Version/\\d+\\.\\d+ "), "")
        val chrome = Regex("Chrome/[\\d.]+").find(def)?.value ?: "Chrome/130.0.0.0"
        desktopUA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"

        downloads = Downloads(this, this)
        suggestions = Suggestions(this) { island.setSuggestCount(it.size) }
        island.suggestList.adapter = suggestions
        island.suggestList.setOnItemClickListener { _, v, pos, _ ->
            Haptics.tap(v)
            val s = suggestions.getItem(pos)
            when {
                s.cmd != null -> islandCommand(s.cmd)
                else -> navigate(s.url ?: s.text)
            }
        }
        deleteIncognitoProfile()

        // Opened fresh (not recreated by the system): start on the home screen, keeping the tabs.
        val fresh = savedInstanceState == null && Prefs.homeOnStart
        restoreTabs(select = !fresh)
        if (!handleIntent(intent)) {
            if (fresh) tabs.lastOrNull { it.isHome && !it.incognito }?.let { select(it) } ?: openTab(HOME_URL, parent = null)
            else if (tabs.isEmpty()) openTab(HOME_URL)
        }
        if (current == null) select(tabs.last())
        Updater.schedule(this)
        if (System.currentTimeMillis() - Prefs.lastUpdateCheck > 6 * 3600_000L) checkForUpdate(interactive = false)
    }

    // =================================================================== updates

    /** interactive = the user asked (Settings / notification): report "up to date" too. */
    fun checkForUpdate(interactive: Boolean) {
        if (interactive) island.flash("Checking for updates…")
        io.execute {
            val r = Updater.check(this)
            runOnUiThread {
                when {
                    r == null -> if (interactive) island.flash("✓ Orion is up to date")
                    interactive -> startUpdate(r)
                    r.version != Prefs.skippedVersion -> island.ask("✦", "Orion ${r.version} is out",
                        "Update now? It only takes a moment.", "Later", "Update") { yes ->
                        if (yes) startUpdate(r) else Prefs.skippedVersion = r.version
                    }
                }
            }
        }
    }

    private var updating = false

    private fun startUpdate(r: Updater.Release) {
        if (updating) return
        updating = true
        Updater.clearNotification(this)
        val name = "Orion ${r.version}"
        island.setDownload(name, 0f, "Downloading update", false)
        io.execute {
            val apk = Updater.download(this, r) { p ->
                runOnUiThread { island.setDownload(name, p, "Downloading update · ${(p * 100).toInt()}%", false) }
            }
            runOnUiThread {
                updating = false
                if (apk == null) { island.setDownload(null, 0f, "", false); island.flash("Update failed · try again"); return@runOnUiThread }
                island.setDownload(name, 1f, "Ready to install", true)
                runCatching { Updater.install(this, apk) }.onFailure { island.flash("Couldn't open the installer") }
                main.postDelayed({ island.setDownload(null, 0f, "", false) }, 4000)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private var themeVersion = Palette.version

    override fun onResume() {
        super.onResume()

        // Settings → Appearance (or the system dark mode) changed: rebuild with the new colours.
        EmberApp.applyTheme(this)
        if (Palette.version != themeVersion) recreate()
        // ask once for notifications (update alerts)
        if (Build.VERSION.SDK_INT >= 33 && !Prefs.askedNotifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Prefs.askedNotifications = true
            main.postDelayed({ requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERM_NOTIF) }, 1500)
        }
        // widgets may have been switched on/off in Settings
        current?.takeIf { it.isHome }?.webView?.evaluateJavascript("window.orionRefresh&&orionRefresh()", null)
        // Settings may have changed dark pages / ad blocking
        tabs.forEach { it.webView?.let { w -> applyDarkPages(w) } }
        refreshScriptlets()
    }

    /** Android is short of memory: put every tab but the one on screen (and playing media) to sleep. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        when (level) {
            // in the background and Android is reclaiming memory
            TRIM_MEMORY_BACKGROUND, TRIM_MEMORY_MODERATE, TRIM_MEMORY_COMPLETE -> sleepTabs(keep = 1)
            // on screen, but the phone is short of memory (UI_HIDDEN = just left the screen: nothing to do)
            TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_RUNNING_CRITICAL -> sleepTabs(keep = 2)
        }
    }

    override fun onPause() {
        super.onPause()
        saveTabs()
        if (sessionBlocked > 0) { Prefs.totalBlocked += sessionBlocked; sessionBlocked = 0 }
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        if (Adblock.onEngineChanged != null) Adblock.onEngineChanged = null
        tabs.forEach { it.webView?.destroy() }
        scriptletHandles.clear()
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (customView != null && Build.VERSION.SDK_INT >= 26) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
        }
    }

    private fun setupInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                applyInsets(bars.top, max(bars.bottom, ime.bottom), bars.bottom)
                insets
            }
        } else {
            // Android 8-10: the system already places us below the status bar and resizes for the keyboard.
            root.post { applyInsets(0, 0, 0) }
        }
        // Root height is only known after layout: recompute the island's available height then.
        root.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) applyInsets(insetTop, insetBottom, insetNav) }
    }

    private fun applyInsets(top: Int, bottom: Int, nav: Int) {
        insetTop = top; insetBottom = bottom; insetNav = nav
        swipe.setPadding(0, top, 0, bottom)
        val lp = island.layoutParams as FrameLayout.LayoutParams
        val m = bottom + dp(12)
        if (lp.bottomMargin != m) { lp.bottomMargin = m; island.layoutParams = lp }
        island.setAvailableHeight(root.height - top - m - dp(16))
        wallet.setInsets(top, nav)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // =================================================================== island <-> browser

    private fun updateIsland() {
        val t = current ?: return
        if (t.color == 0) t.color = Palette.forHost(t.host)
        // One UI pill: one short bold label. The page title lives in the tab cards.
        val line: CharSequence = when {
            t.isHome -> if (t.incognito) "Incognito" else "Search"
            else -> (t.host?.removePrefix("www.")?.removePrefix("m.") ?: t.url)
        }
        val e = Prefs.searchEngine
        val logo = EngineIcons.get(this, e) { updateIsland() }
        island.setEngine(if (logo != null) 0xFFFFFFFF.toInt() else e.color, e.letter, logo)
        island.engineOnIdle = t.isHome
        swipe.isEnabled = !t.isHome
        if (t.isHome) island.setSite(if (logo != null) 0xFFFFFFFF.toInt() else e.color, e.letter, logo, line, t.incognito)
        else island.setSite(t.color, t.letter, t.favicon, line, t.incognito, t.art)
        suggestions.ink = island.ink; suggestions.soft = island.soft
        if (tabs.size > 1) {
            val i = tabs.indexOf(t)
            fun col(x: Tab) = if (x.isHome) Prefs.searchEngine.color else if (x.color != 0) x.color else Palette.forHost(x.host)
            island.setNeighbours(col(tabs[(i - 1 + tabs.size) % tabs.size]), col(tabs[(i + 1) % tabs.size]))
        } else island.setNeighbours(null, null)
        island.currentUrl = UrlUtil.display(t.url)
        island.setLoading(t.progress in 1..99)
        updateMediaIsland()
    }

    private fun updateMediaIsland() {
        val m = mediaTab
        if (m == null || tabs.indexOf(m) < 0) { mediaTab = null; island.setMedia(null, "", false, 0, "", null); return }
        val sub = (m.host?.removePrefix("www.") ?: "") + if (m !== current) " · another tab" else ""
        island.setMedia(mediaTitle.ifBlank { m.displayTitle }, sub, mediaPlaying, m.color, m.letter, m.favicon, m.art)
    }

    private fun navigate(input: String) {
        val t = current ?: openTab(HOME_URL)
        island.rest()
        load(t, UrlUtil.fromInput(input))
    }

    private fun commands(): List<Pair<String, String>> {
        val t = current
        val onPage = t != null && !t.isHome
        val all = buildList {
            if (onPage) add("copy" to "⧉ Copy link")
            if (onPage) add("shield" to "🛡 Shield")
            if (onPage) add("find" to "🔍 Find")
            if (onPage) add("bookmark" to if (Db.isBookmarked(t!!.url)) "★ Bookmarked" else "☆ Bookmark")
            if (onPage) add("share" to "↗ Share")
            if (onPage) add("desktop" to if (t!!.desktop) "📱 Mobile site" else "🖥 Desktop site")
            if (onPage && (t!!.bottomBar > 0 || Prefs.liftFor(t.host) == false))
                add("lift" to if (liftPx > 0) "⤓ Keep island down here" else "⤒ Move island above buttons")
            if (onPage) add("reader" to if (t!!.reader) "📄 Original page" else "📖 Reader view")
            if (onPage) add("translate" to "🌐 Translate")
            if (onPage) add("textsize" to "Aa Text ${Prefs.textZoomFor(t!!.host)}%")
            if (onPage) add("reload" to "⟳ Reload")
            if (t?.webView?.canGoForward() == true) add("forward" to "→ Forward")
            add("newtab" to "＋ New tab")
            add("incognito" to "🕶 Incognito")
            add("bookmarks" to "📚 Bookmarks")
            add("history" to "🕘 History")
            add("downloads" to "⬇ Downloads")
            add("settings" to "⚙ Settings")
        }
        // Most-used actions first (stable sort keeps the default order for ties).
        return all.sortedByDescending { Prefs.cmdUses(it.first) }
    }

    override fun islandFaceChanged(face: Face) {
        val dim = face.big && face != Face.FIND
        if (dim && scrim.visibility != View.VISIBLE) {
            scrim.visibility = View.VISIBLE; scrim.animate().alpha(1f).setDuration(200).start()
        } else if (!dim && scrim.visibility == View.VISIBLE) {
            scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        }
        if (face == Face.ADDRESS) {
            val list = commands()
            island.setCommands(list)
            suggestions.commands = list
        }
    }

    /** Engine chips replace the command chips; picking one switches the search engine. */
    override fun islandEngineTap() {
        val cur = Prefs.searchEngine
        island.setCommands(SearchEngine.values().filter { it != SearchEngine.CUSTOM || Prefs.customSearch.contains("%s") }
            .map { "engine:${it.name}" to (if (it == cur) "✓ " else "") + it.label })
    }

    override fun islandAddressChanged(text: String) {
        val cur = UrlUtil.display(current?.url)
        // Don't suggest for the unchanged current URL.
        suggestions.query(if (text == cur) "" else text, current?.incognito == true)
    }

    override fun islandAddressSubmit(text: String) {
        val s = text.trim()
        if (s.startsWith(">")) {
            val q = s.removePrefix(">").trim().lowercase()
            commands().firstOrNull { it.first.startsWith(q) || it.second.lowercase().contains(q) }?.let { islandCommand(it.first) }
            return
        }
        navigate(s)
    }

    override fun islandSwipeTab(dir: Int) {
        if (tabs.size < 2) { island.flash(if (dir > 0) "No more tabs →" else "← No more tabs"); return }
        val i = tabs.indexOf(current)
        val n = (i + dir + tabs.size) % tabs.size
        val target = tabs[n]
        // the page slides with the gesture
        val w = webContainer.width.toFloat()
        webContainer.animate().translationX(-dir * w * 0.12f).alpha(0f).setDuration(120).withEndAction {
            select(target)
            webContainer.translationX = dir * w * 0.12f
            webContainer.animate().translationX(0f).alpha(1f).setDuration(180).start()
        }.start()
    }

    override fun islandOpenTabs() {
        current?.let { captureThumb(it) }
        island.rest()
        wallet.show(tabs.map { cardInfo(it) }, current?.id ?: -1)
    }

    override fun islandMediaToggle() {
        val m = mediaTab ?: return
        m.webView?.evaluateJavascript(PageScripts.toggleMediaJs(), null)
    }

    override fun islandMediaTap() {
        val m = mediaTab
        if (m != null && m !== current) select(m) else island.openAddress(null)
    }

    override fun islandDownloadTap() {
        if (downloads.isActive) runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
        else downloads.openLast()
    }

    override fun islandCommand(id: String) {
        val t = current
        if (id.startsWith("engine:")) {
            runCatching { SearchEngine.valueOf(id.removePrefix("engine:")) }.getOrNull()?.let { Prefs.searchEngine = it }
            updateIsland()
            island.setCommands(commands())
            islandAddressChanged(island.addressInput.text.toString())
            return
        }
        when (id) {
            "shield" -> { Prefs.useCmd(id); openShield(); return }
            "find" -> { Prefs.useCmd(id); island.openFind(); return }
        }
        Prefs.useCmd(id)
        island.rest()
        when (id) {
            "copy" -> t?.let { copy(it.url) }
            "bookmark" -> t?.let {
                if (Db.isBookmarked(it.url)) { Db.removeBookmark(it.url); island.flash("Bookmark removed") }
                else { Db.addBookmark(it.url, it.displayTitle); island.flash("★ Bookmarked") }
            }
            "share" -> t?.let { share(it.url, it.title) }
            "desktop" -> t?.let {
                it.host?.let { h -> Prefs.setDesktopFor(h, !it.desktop) }
                applyDesktop(it, !it.desktop); it.webView?.reload()
                island.flash(if (it.desktop) "🖥 Desktop site" else "📱 Mobile site")
            }
            "lift" -> t?.let {
                val on = liftPx == 0
                it.host?.let { h -> Prefs.setLiftFor(h, on) }
                updateLift()
                island.flash(if (on) "⤒ Island sits above this site's buttons" else "⤓ Island stays down on this site")
            }
            "reload" -> t?.webView?.reload()
            "reader" -> t?.let { toggleReader(it) }
            "translate" -> t?.let { translate(it) }
            "textsize" -> t?.let { cycleTextSize(it) }
            "forward" -> t?.webView?.goForward()
            "newtab" -> { openTab(HOME_URL, parent = null, incognito = false); main.postDelayed({ island.openAddress("") }, 120) }
            "incognito" -> { openTab(HOME_URL, parent = null, incognito = true); main.postDelayed({ island.openAddress("") }, 120) }
            "bookmarks" -> startActivityForResult(Intent(this, ListActivity::class.java).putExtra("mode", "bookmarks"), REQ_LIST)
            "history" -> startActivityForResult(Intent(this, ListActivity::class.java).putExtra("mode", "history"), REQ_LIST)
            "downloads" -> runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
            "settings" -> startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun openShield() {
        val t = current ?: return
        val host = t.host?.removePrefix("www.") ?: "this page"
        val siteOff = Prefs.isAdblockDisabledFor(t.host)
        val blocked = when {
            !Prefs.adblockEnabled -> "off"
            siteOff -> "off"
            else -> t.blocked.get().toString()
        }
        val total = compact(Prefs.totalBlocked + sessionBlocked)
        val lists = if (Adblock.ready) "✓ ready" else "…"
        val toggle = if (!Prefs.adblockEnabled || t.isHome) null else if (siteOff) "Turn on here" else "Turn off here"
        island.openShield(host, blocked, total, lists, toggle)
    }

    private fun compact(n: Long) = when {
        n >= 1_000_000 -> String.format("%.1fM", n / 1e6)
        n >= 10_000 -> "${n / 1000}k"
        else -> n.toString()
    }

    override fun islandShieldToggleSite() {
        val t = current ?: return
        val h = t.host ?: return
        val off = !Prefs.isAdblockDisabledFor(h)
        Prefs.setAdblockDisabledFor(h, off)
        t.webView?.reload()
        main.postDelayed({ island.flash(if (off) "🛡 Ads allowed on ${h.removePrefix("www.")}" else "🛡 Blocking ads again") }, 250)
    }

    override fun islandShieldUpdate() {
        Adblock.update()
        main.postDelayed({ island.flash("Updating filter lists…") }, 250)
    }

    override fun islandFind(text: String) { current?.webView?.findAllAsync(text) }
    override fun islandFindNext(forward: Boolean) { current?.webView?.findNext(forward) }
    override fun islandFindClosed() { current?.webView?.clearMatches() }

    // ---- Downloads.Ui ----
    override fun askDownload(name: String, go: () -> Unit) =
        island.ask("⬇", name, "Download this file?", "Cancel", "Download") { if (it) go() }

    override fun say(text: String) = island.flash(text)

    override fun downloadState(name: String?, progress: Float, sub: String, done: Boolean) {
        island.setDownload(name, progress, sub, done)
        if (done) Haptics.confirm(island)
    }

    // =================================================================== wallet

    private fun cardInfo(t: Tab) = CardInfo(
        t.id, t.displayTitle, if (t.isHome) "New tab" else (t.host?.removePrefix("www.") ?: t.url),
        if (t.isHome) Palette.ACCENT else (if (t.color != 0) t.color else Palette.forHost(t.host)),
        if (t.isHome) "✦" else t.letter, t.favicon, t.thumb, t.incognito,
        playing = t === mediaTab && mediaPlaying,
    )

    override fun walletPick(id: Long) { tabs.firstOrNull { it.id == id }?.let { select(it) } }
    override fun walletClose(id: Long) { tabs.firstOrNull { it.id == id }?.let { closeTab(it) } }
    override fun walletNew(incognito: Boolean) {
        wallet.dismiss {
            openTab(HOME_URL, parent = null, incognito = incognito)
            main.postDelayed({ island.openAddress("") }, 120)
        }
    }
    override fun walletDismissed() { updateIsland() }

    /** Cards were rearranged: tabs (and island swipe order) follow. */
    override fun walletReorder(ids: List<Long>) {
        val pos = ids.withIndex().associate { it.value to it.index }
        tabs.sortBy { pos[it.id] ?: Int.MAX_VALUE }
        saveTabs()
    }

    /** A small screenshot of the page for its tab card. */
    private fun captureThumb(t: Tab) {
        val w = t.webView ?: return
        if (w.width == 0 || w.height == 0) return
        runCatching {
            val s = 0.3f
            val bmp = Bitmap.createBitmap((w.width * s).toInt(), (w.height * s).toInt(), Bitmap.Config.RGB_565)
            val c = Canvas(bmp)
            c.scale(s, s)
            c.translate(-w.scrollX.toFloat(), -w.scrollY.toFloat())
            w.draw(c)
            t.thumb = bmp
        }
    }

    // =================================================================== tabs

    private fun openTab(url: String, parent: Tab? = current, incognito: Boolean = parent?.incognito == true,
                        select: Boolean = true, load: Boolean = true): Tab {
        val t = Tab(nextId++, url, incognito = incognito, parentId = parent?.id)
        val idx = parent?.let { tabs.indexOf(it) }?.takeIf { it >= 0 }
        if (idx != null) tabs.add(idx + 1, t) else tabs.add(t)
        if (!load) ensureWebView(t, loadUrl = false)
        if (select) select(t) else island.flash("Opened in background")
        return t
    }

    private fun select(t: Tab) {
        val prev = current
        if (prev === t && t.webView?.parent != null) return
        prev?.let { p ->
            captureThumb(p)
            p.webView?.let { w ->
                // Keep a tab that is playing media running in the background.
                if (p !== mediaTab) w.onPause()
                webContainer.removeView(w)
            }
        }
        current = t
        t.lastUsed = System.currentTimeMillis()
        val w = ensureWebView(t, loadUrl = true)
        (w.parent as? ViewGroup)?.removeView(w)
        webContainer.addView(w, FrameLayout.LayoutParams(-1, -1))
        w.onResume()
        island.setReading(false)
        if (island.face == Face.FIND) island.rest()
        updateIsland()
        updateLift()
        if (t.isHome) w.evaluateJavascript("window.orionRefresh&&orionRefresh()", null)
        main.post { sleepTabs(liveTabLimit) }
    }

    // ---- sleeping tabs: only a few WebViews stay alive; the rest keep their history in a Bundle

    /** WebViews kept alive at once (each has its own renderer memory). */
    private val liveTabLimit by lazy {
        val am = getSystemService(android.app.ActivityManager::class.java)
        when {
            am.isLowRamDevice -> 2
            am.memoryClass < 256 -> 3
            else -> 5
        }
    }

    private fun sleepTabs(keep: Int) {
        var live = tabs.count { it.webView != null }
        if (live <= keep) return
        val candidates = tabs.filter { it.webView != null && it !== current && it !== mediaTab && it.progress !in 1..99 }
            .sortedBy { it.lastUsed }
        for (t in candidates) {
            if (live <= keep) break
            sleep(t); live--
        }
    }

    private fun sleep(t: Tab) {
        val w = t.webView ?: return
        if (t.thumb == null) captureThumb(t)
        if (!t.isHome) t.saved = Bundle().also { b -> runCatching { w.saveState(b) } }
        destroyWebView(w)
        t.webView = null
    }

    private fun destroyWebView(w: WebView) {
        scriptletHandles.remove(w)
        (w.parent as? ViewGroup)?.removeView(w)
        w.stopLoading()
        w.destroy()
    }

    private fun closeTab(t: Tab) {
        val idx = tabs.indexOf(t)
        if (idx < 0) return
        tabs.removeAt(idx)
        if (t === mediaTab) { mediaTab = null; updateMediaIsland() }
        t.webView?.let { destroyWebView(it) }
        t.webView = null; t.saved = null
        if (t.incognito && tabs.none { it.incognito }) main.postDelayed({ deleteIncognitoProfile() }, 500)
        if (tabs.isEmpty()) { current = null; openTab(HOME_URL, parent = null); return }
        if (current === t) {
            current = null
            select(tabs.firstOrNull { it.id == t.parentId } ?: tabs[min(idx, tabs.size - 1)])
        } else updateIsland()
    }

    private fun saveTabs() {
        if (!Prefs.restoreTabs) { Prefs.savedTabs = ""; return }
        val arr = JSONArray()
        val keep = tabs.filter { !it.incognito }
        keep.forEach { arr.put(JSONObject().put("url", it.url).put("title", it.title).put("color", it.color)) }
        Prefs.savedTabs = JSONObject().put("tabs", arr).put("current", keep.indexOf(current)).toString()
    }

    private fun restoreTabs(select: Boolean) {
        if (!Prefs.restoreTabs) return
        runCatching {
            val o = JSONObject(Prefs.savedTabs)
            val arr = o.getJSONArray("tabs")
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                tabs += Tab(nextId++, j.getString("url"), j.optString("title")).apply { color = j.optInt("color", 0) }
            }
            if (select) tabs.getOrNull(o.optInt("current", tabs.size - 1))?.let { select(it) }
        }
    }

    // =================================================================== WebView setup

    private val passkeysAllowed by lazy {
        Build.VERSION.SDK_INT < 34 ||
            checkSelfPermission("android.permission.CREDENTIAL_MANAGER_SET_ORIGIN") == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun ensureWebView(t: Tab, loadUrl: Boolean): WebView {
        t.webView?.let { return it }
        val w = WebView(this)
        if (t.incognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE)
            WebViewCompat.setProfile(w, INCOGNITO_PROFILE)
        }
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = true
            userAgentString = mobileUA
            if (t.incognito && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) cacheMode = WebSettings.LOAD_NO_CACHE
        }
        // Passkeys / security keys (WebAuthn) through Android's Credential Manager, as a browser.
        // Only when Android granted us the origin permission: without it WebView crashes the app
        // (SecurityException from Credential Manager) the moment a site asks for a passkey.
        if (passkeysAllowed && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            WebSettingsCompat.setWebAuthenticationSupport(w.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
        }
        // Random names, hidden from pages by PageScripts.main (see PageScripts.kt).
        w.addJavascriptInterface(Adblock.Bridge(docStartScripts) { url -> runOnUiThread { onCspBlocked(t, url) } }, PageScripts.AB)
        w.addJavascriptInterface(downloads.Bridge(), PageScripts.DL)
        w.addJavascriptInterface(MediaBridge(t), PageScripts.MEDIA)
        w.addJavascriptInterface(ScrollBridge(t), PageScripts.SCROLL)
        w.addJavascriptInterface(HomeBridge(t), PageScripts.HOME)
        if (docStartScripts) {
            WebViewCompat.addDocumentStartJavaScript(w, PageScripts.main, setOf("*"))
            attachScriptlets(w)
        }
        applyDarkPages(w)
        w.settings.textZoom = Prefs.textZoomFor(t.host)
        w.webViewClient = Client(t)
        w.webChromeClient = Chrome(t)
        w.setDownloadListener { url, ua, cd, mime, _ -> downloads.start(w, url, ua, cd, mime, t.incognito) }
        w.setOnLongClickListener { onLongPress(t, w) }
        w.setFindListener { active, count, done -> if (done) island.setFindCount(if (count == 0) "0/0" else "${active + 1}/$count") }
        w.setOnScrollChangeListener { _, _, y, _, oldY -> onPageScroll(t, w, y, oldY) }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, !Prefs.blockThirdPartyCookies)
        w.setBackgroundColor(getColor(R.color.bg))
        t.webView = w
        val saved = t.saved
        t.saved = null
        if (loadUrl) {
            // A tab that was put to sleep comes back with its history (and scroll position).
            val restored = saved != null && runCatching { w.restoreState(saved) }.getOrNull() != null
            if (!restored) load(t, t.url)
        }
        return w
    }

    private fun applyDarkPages(w: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, Prefs.darkPages)
    }

    // ---- scriptlets on strict-CSP sites (see Adblock.isCspOrigin)

    private fun attachScriptlets(w: WebView) {
        if (!docStartScripts) return
        val list = ArrayList<androidx.webkit.ScriptHandler>()
        for (o in Prefs.cspOrigins) {
            val js = Adblock.scriptletsFor(o)
            if (js.isNotEmpty()) runCatching { list += WebViewCompat.addDocumentStartJavaScript(w, js, setOf(o)) }
        }
        scriptletHandles[w] = list
    }

    /** New engine, or blocking switched on/off: re-register with the current scriptlets. */
    private fun refreshScriptlets() {
        if (!docStartScripts) return
        tabs.forEach { t ->
            val w = t.webView ?: return@forEach
            scriptletHandles.remove(w)?.forEach { runCatching { it.remove() } }
            attachScriptlets(w)
        }
    }

    /** A page refused the scriptlet <script> (strict CSP / Trusted Types). Inject it ourselves. */
    private fun onCspBlocked(t: Tab, url: String) {
        val origin = Adblock.originOf(url) ?: return
        if (!Adblock.isCspOrigin(origin)) {
            Prefs.addCspOrigin(origin)
            refreshScriptlets()
        }
        // This load already started without them: run them now (late, but most still work).
        val w = t.webView ?: return
        if (Adblock.originOf(t.pageUrl ?: "") == origin) {
            val js = Adblock.scriptletsFor(origin)
            if (js.isNotEmpty()) w.evaluateJavascript(js, null)
        }
    }

    // ---- reader view, translate, text size

    private fun toggleReader(t: Tab) {
        val w = t.webView ?: return
        if (t.reader) { t.reader = false; w.reload(); return }
        val js = assets.open("reader.js").bufferedReader().use { it.readText() }
        w.evaluateJavascript(js) { r ->
            if (r == "true") { t.reader = true; island.flash("📖 Reader view") }
            else island.flash("No article found on this page")
        }
    }

    private fun translate(t: Tab) {
        val lang = Prefs.translateTo.ifEmpty { java.util.Locale.getDefault().language }
        load(t, "https://translate.google.com/translate?sl=auto&tl=$lang&u=" + Uri.encode(t.url))
    }

    private fun cycleTextSize(t: Tab) {
        val host = t.host ?: return
        val steps = listOf(100, 115, 130, 150, 85)
        val next = steps[(steps.indexOf(Prefs.textZoomFor(host)).coerceAtLeast(0) + 1) % steps.size]
        Prefs.setTextZoomFor(host, next)
        t.webView?.settings?.textZoom = next
        island.flash("Aa Text $next% on ${host.removePrefix("www.")}")
    }

    // ---- HTTPS first

    private fun isIpOrLocal(host: String) = host == "localhost" || host.endsWith(".local") ||
        android.util.Patterns.IP_ADDRESS.matcher(host).matches()

    /** Hosts whose https timed out this session (not saved: could have been a slow network). */
    private val sessionHttp = HashSet<String>()

    /** http:// → https:// unless the site is known not to work over https. */
    private fun upgrade(t: Tab, url: String): String {
        if (!Prefs.httpsFirst || !url.startsWith("http://", ignoreCase = true)) return url
        val host = Uri.parse(url).host ?: return url
        if (isIpOrLocal(host) || Prefs.isHttpOnly(host) || host in sessionHttp) return url
        t.upgradedHost = host
        val https = "https://" + url.substring(7)
        // Like Chrome: a secure version that hasn't shown anything after 5 s probably doesn't exist
        // (port 443 silently dropped). Fall back, but don't remember it: it may be a slow network.
        main.postDelayed({
            if (t.upgradedHost == host && Uri.parse(t.pageUrl ?: "").host == host) t.webView?.let { httpsFailed(t, it, t.pageUrl!!, remember = false) }
        }, 5000)
        return https
    }

    /** The https:// version failed: remember the site and load it over http://. */
    private fun httpsFailed(t: Tab, view: WebView, url: String, remember: Boolean = true): Boolean {
        val u = Uri.parse(url)
        val host = u.host ?: return false
        if (u.scheme != "https" || t.upgradedHost != host) return false
        t.upgradedHost = null
        if (remember) Prefs.setHttpOnly(host) else sessionHttp += host
        view.stopLoading()
        view.loadUrl("http://" + url.substring(8))
        if (t === current) island.flash("⚠ ${host.removePrefix("www.")} has no secure version")
        return true
    }

    /** Shrink the island while reading (scrolling down), bring it back on scroll up. */
    private fun onPageScroll(t: Tab, w: WebView, y: Int, oldY: Int) {
        if (t !== current || t.isHome) return
        val contentH = w.contentHeight * resources.displayMetrics.density
        val max = (contentH - w.height).coerceAtLeast(1f)
        val p = (y / max).coerceIn(0f, 1f)
        island.setReadProgress(p, if (t.readMinutes > 0) kotlin.math.ceil(t.readMinutes * (1 - p)).toInt() else 0)
        val dy = y - oldY
        if (island.face.big || !Prefs.shrinkWhileReading) return
        if (dy > dp(6) && y > dp(120) && !island.isReading) island.setReading(true)
        else if (dy < -dp(10) && island.isReading) island.setReading(false)
    }

    private fun load(t: Tab, url: String) {
        val w = ensureWebView(t, loadUrl = false)
        val u = upgrade(t, url)
        applyDesktop(t, Prefs.isDesktopFor(Uri.parse(u).host))
        w.settings.textZoom = Prefs.textZoomFor(Uri.parse(u).host)
        t.url = u; t.pageUrl = u
        w.loadUrl(u)
        if (t === current) updateIsland()
    }

    private fun applyDesktop(t: Tab, on: Boolean) {
        t.desktop = on
        t.webView?.settings?.userAgentString = if (on) desktopUA else mobileUA
    }

    private fun deleteIncognitoProfile() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        if (tabs.any { it.incognito }) return
        runCatching {
            val store = ProfileStore.getInstance()
            if (store.getProfile(INCOGNITO_PROFILE) != null) store.deleteProfile(INCOGNITO_PROFILE)
        }
    }

    /** Reads theme-color and word count once a page has loaded. */
    private fun readPageInfo(t: Tab, w: WebView) {
        val js = "(function(){var m=document.querySelector('meta[name=\"theme-color\"]');" +
            "var w=((document.body&&document.body.innerText)||'').split(/\\s+/).length;" +
            "var g=document.querySelector('meta[property=\"og:image\"],meta[name=\"twitter:image\"],meta[property=\"og:image:url\"]');" +
            "return JSON.stringify({c:m?m.content:'',w:w,g:g?g.content:''});})()"
        w.evaluateJavascript(js) { res ->
            runCatching {
                val o = JSONObject(JSONTokener(res).nextValue() as String)
                t.readMinutes = (o.optInt("w") / 230).coerceAtLeast(0)
                val c = parseCssColor(o.optString("c"))
                t.color = if (c != null && Palette.usable(c)) c else Palette.forHost(t.host)
                if (t === current) updateIsland()
                val g = videoThumb(t.url) ?: o.optString("g")
                if (!t.incognito && g.startsWith("http") && g != t.artUrl) loadArt(t, g)
            }
        }
    }

    /** YouTube video thumbnail (16:9, fits the wide tile) for watch / shorts / youtu.be links. */
    private fun videoThumb(url: String): String? {
        val host = Uri.parse(url).host ?: return null
        if (!host.endsWith("youtube.com") && host != "youtu.be") return null
        val id = Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1) ?: return null
        return "https://i.ytimg.com/vi/$id/mqdefault.jpg"
    }

    /** Fetch the page picture, small: it only fills a 54×30 dp tile. */
    private fun loadArt(t: Tab, url: String) {
        t.artUrl = url
        io.execute {
            val bmp = runCatching {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 6000
                c.setRequestProperty("User-Agent", mobileUA)
                val bytes = c.inputStream.use { it.readBytes() }
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var s = 1; while (o.outWidth / (s * 2) >= 220) s *= 2
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
            }.getOrNull() ?: return@execute
            runOnUiThread {
                if (t.artUrl == url) { t.art = bmp; if (t === current) updateIsland(); if (t === mediaTab) updateMediaIsland() }
            }
        }
    }

    private fun parseCssColor(s: String): Int? {
        val v = s.trim()
        if (v.isEmpty()) return null
        Regex("rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)").find(v)?.let {
            val (r, g, b) = it.destructured
            return Color.rgb(r.toInt(), g.toInt(), b.toInt())
        }
        return runCatching { Color.parseColor(if (v.length == 4 && v.startsWith("#")) "#" + v.drop(1).map { "$it$it" }.joinToString("") else v) }.getOrNull()
    }

    /** Feeds the home screen widgets. Answers only while this tab shows the home page. */
    private inner class HomeBridge(val t: Tab) {
        private fun ok() = t.pageUrl == HOME_URL || t.url == HOME_URL

        private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

        @JavascriptInterface
        fun data(): String {
            if (!ok()) return "{}"
            val o = JSONObject()
            o.put("incognito", t.incognito)
            o.put("widgets", JSONArray(Prefs.WIDGETS.map { it.first }.filter { Prefs.widgetOn(it) }))
            o.put("accent", hex(Palette.ACCENT))
            o.put("blocked", Prefs.totalBlocked + sessionBlocked)
            val e = Prefs.searchEngine
            o.put("engine", JSONObject().put("label", e.label).put("letter", e.letter).put("color", hex(e.color)).put("icon", e.icon))
            val sites = JSONArray()
            if (!t.incognito) Db.topSites(8).forEach {
                val h = Uri.parse(it.url).host?.removePrefix("www.") ?: return@forEach
                val name = it.title.substringBefore(" - ").substringBefore(" | ").substringBefore(" – ").trim()
                    .takeIf { n -> n.isNotEmpty() && n.length <= 18 } ?: h.substringBefore('.').replaceFirstChar { c -> c.uppercase() }
                sites.put(JSONObject().put("u", it.url).put("h", h).put("n", name)
                    .put("c", hex(Palette.forHost(h))).put("l", h.first().uppercase()))
            }
            o.put("sites", sites)
            // other open tabs, newest first (collected on the main thread)
            val latch = java.util.concurrent.CountDownLatch(1)
            val arr = JSONArray()
            runOnUiThread {
                tabs.filter { it !== t && !it.isHome && it.incognito == t.incognito }.reversed().take(8).forEach {
                    arr.put(JSONObject().put("id", it.id).put("t", it.displayTitle).put("l", it.letter)
                        .put("c", hex(if (it.color != 0) it.color else Palette.forHost(it.host))))
                }
                latch.countDown()
            }
            latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            o.put("tabs", arr)
            return o.toString()
        }

        @JavascriptInterface
        fun search() { if (ok()) runOnUiThread { if (t === current) island.openAddress("") } }

        @JavascriptInterface
        fun tick() { if (ok()) runOnUiThread { t.webView?.let { Haptics.threshold(it) } } }

        @JavascriptInterface
        fun tab(id: Long) { if (ok()) runOnUiThread { tabs.firstOrNull { it.id == id }?.let { select(it) } } }
    }

    private inner class ScrollBridge(val t: Tab) {
        @JavascriptInterface fun top(b: Boolean) { t.atTop = b }
        /** Height (CSS px) of page buttons fixed along the bottom, 0 if none. */
        @JavascriptInterface fun bar(h: Int) {
            runOnUiThread {
                main.removeCallbacks(barOff)
                if (h > 0) { t.bottomBar = h; if (t === current) updateLift() }
                // wait a moment before dropping back, so bars that blink don't make the pill jump
                else if (t.bottomBar > 0) { barOffTab = t; main.postDelayed(barOff, 1200) }
            }
        }
    }

    private var barOffTab: Tab? = null
    private val barOff = Runnable { barOffTab?.let { it.bottomBar = 0; if (it === current) updateLift() } }

    /**
     * When a page has its own buttons along the bottom (YouTube's tabs, "Add to cart", cookie
     * banners), the island springs up to sit just above them, and drops back when they go.
     */
    private var liftPx = 0
    private fun updateLift() {
        val t = current
        val on = t != null && !t.isHome && customView == null && (Prefs.liftFor(t.host) ?: true) && t.bottomBar > 0
        // page px -> screen px; the gap under the pill (12dp) is already in its margin
        val scale = t?.webView?.scale ?: resources.displayMetrics.density
        val want = if (on) (t!!.bottomBar * scale).toInt() - dp(4) else 0
        if (want == liftPx) return
        liftPx = want
        island.spring(Spring.TY, -want.toFloat(), Spring.SOFT, 0.8f)
    }


    private inner class MediaBridge(val t: Tab) {
        @JavascriptInterface
        fun state(playing: Boolean, title: String) {
            runOnUiThread {
                if (tabs.indexOf(t) < 0) return@runOnUiThread
                if (playing) { mediaTab = t; mediaTitle = title; mediaPlaying = true }
                else if (mediaTab === t) { mediaPlaying = false; mediaTitle = title }
                updateMediaIsland()
            }
        }

        /** Artwork from the page's Media Session (music sites, YouTube…), shown in the media pill. */
        @JavascriptInterface
        fun art(url: String) {
            runOnUiThread {
                if (t.incognito || !url.startsWith("http") || url == t.artUrl || videoThumb(t.url) != null) return@runOnUiThread
                loadArt(t, url)
            }
        }
    }

    private inner class Client(val t: Tab) : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val uri = req.url
            if (req.isForMainFrame && uri.scheme == "http" && req.method == "GET") {
                // A site that redirects https back to http doesn't have a working secure version.
                if (req.isRedirect && t.upgradedHost == uri.host) { uri.host?.let { Prefs.setHttpOnly(it) }; t.upgradedHost = null; return false }
                val up = upgrade(t, uri.toString())
                if (up != uri.toString()) { view.loadUrl(up); return true }
            }
            return when (uri.scheme?.lowercase()) {
                "http", "https", "file", "about", "data", "javascript", "blob" -> false
                "intent" -> { openIntentUri(view, uri.toString()); true }
                else -> { openExternal(uri, null); true }
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            val sameHost = Uri.parse(url).host == t.host
            t.url = url; t.pageUrl = url
            t.blocked.set(0)
            t.atTop = true
            t.art = null; t.artUrl = null
            if (!sameHost) { t.favicon = favicon; t.color = Palette.forHost(t.host); view.settings.textZoom = Prefs.textZoomFor(t.host) }
            t.reader = false
            t.readMinutes = 0
            if (t === mediaTab) { mediaTab = null; updateMediaIsland() }
            val wantDesktop = Prefs.isDesktopFor(t.host)
            if (wantDesktop != t.desktop && url.startsWith("http")) {
                applyDesktop(t, wantDesktop); view.stopLoading(); view.loadUrl(url); return
            }
            if (!docStartScripts) view.evaluateJavascript(PageScripts.main, null)
            if (t === current) { island.setReading(false); updateIsland() }
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            // Pages that don't paint a background are meant to be on white (like any browser);
            // Orion's own home page uses the app colour. "Dark pages" darkens the white itself.
            view.setBackgroundColor(if (url == HOME_URL) getColor(R.color.bg) else Color.WHITE)
            if (url.startsWith("https://") && Uri.parse(url).host == t.upgradedHost) t.upgradedHost = null
            if (!docStartScripts) view.evaluateJavascript(PageScripts.main, null)
        }

        override fun onPageFinished(view: WebView, url: String) {
            t.title = view.title ?: ""
            if (url.startsWith("https://") && Uri.parse(url).host == t.upgradedHost) t.upgradedHost = null
            if (url == HOME_URL && t.incognito) view.evaluateJavascript("document.documentElement.classList.add('incog')", null)
            if (t === current) { swipe.isRefreshing = false; updateIsland() }
            if (url.startsWith("http")) readPageInfo(t, view)
            if (!t.incognito && url.startsWith("http")) {
                val title = t.title
                io.execute { Db.addVisit(url, title) }
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            val changed = url != t.url
            t.url = url; t.pageUrl = url
            // Single-page sites (YouTube…) change videos without a new page load: refresh the tile.
            if (changed && !t.incognito) {
                val yt = videoThumb(url)
                when {
                    yt != null -> if (yt != t.artUrl) loadArt(t, yt)
                    t.artUrl?.contains("ytimg.com") == true -> { t.art = null; t.artUrl = null }
                }
                if (yt == null) main.postDelayed({ if (t.url == url) t.webView?.let { readPageInfo(t, it) } }, 1500)
            }
            if (t === current) { updateIsland(); updateLift() }
        }

        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            val r = Adblock.intercept(req, t.pageUrl) ?: return null
            t.blocked.incrementAndGet()
            sessionBlocked++
            return r
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (!req.isForMainFrame) return
            // Any failure of an upgraded page falls back to http://. Only errors that clearly mean
            // "no https here" are remembered (not being offline or a slow network).
            val noHttps = error.errorCode == ERROR_CONNECT || error.errorCode == ERROR_FAILED_SSL_HANDSHAKE
            httpsFailed(t, view, req.url.toString(), remember = noHttps)
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            scriptletHandles.remove(view)
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            if (t.webView === view) t.webView = null
            if (t === mediaTab) { mediaTab = null; updateMediaIsland() }
            if (t === current) { current = null; select(t) }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (error.url == t.pageUrl && httpsFailed(t, view, error.url)) return
            if (t === current) island.flash("⚠ Blocked: invalid certificate")
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            val user = EditText(this@BrowserActivity).apply { hint = "Username"; setSingleLine() }
            val pass = EditText(this@BrowserActivity).apply {
                hint = "Password"; setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = LinearLayout(this@BrowserActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0); addView(user); addView(pass) }
            AlertDialog.Builder(this@BrowserActivity).setTitle("Sign in to $host").setView(box)
                .setPositiveButton("Sign in") { _, _ -> handler.proceed(user.text.toString(), pass.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
                .setOnCancelListener { handler.cancel() }
                .show()
        }
    }

    private inner class Chrome(val t: Tab) : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) {
            t.progress = p
            if (t === current) island.setLoading(p in 1..99)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            t.title = title ?: ""
            if (t === current) updateIsland()
            val url = view.url
            if (!t.incognito && url != null && title != null) io.execute { Db.updateTitle(url, title) }
        }

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            t.favicon = icon
            if (t === current) updateIsland()
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!isUserGesture) return false // popup blocker
            val nt = openTab("", parent = t, incognito = t.incognito, select = true, load = false)
            (resultMsg.obj as WebView.WebViewTransport).webView = nt.webView
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            tabs.firstOrNull { it.webView === window }?.let { closeTab(it) }
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view; customCallback = callback
            fullscreen.addView(view, FrameLayout.LayoutParams(-1, -1))
            fullscreen.visibility = View.VISIBLE
            island.visibility = View.INVISIBLE
            setSystemBars(false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun onHideCustomView() = exitFullscreen()

        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = cb
            return try {
                startActivityForResult(Intent.createChooser(params.createIntent(), "Choose a file"), REQ_FILE); true
            } catch (e: ActivityNotFoundException) {
                fileCallback = null; false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread { askWebPermission(request) }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            island.ask("📍", Uri.parse(origin).host ?: origin, "wants to know your location", "Block", "Allow") { ok ->
                if (!ok) { callback.invoke(origin, false, false); return@ask }
                val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                if (perms.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) callback.invoke(origin, true, false)
                else { pendingGeo = origin to callback; requestPermissions(perms, PERM_GEO) }
            }
        }

        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        island.visibility = View.VISIBLE
        customView = null
        customCallback?.onCustomViewHidden(); customCallback = null
        setSystemBars(true)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    @Suppress("DEPRECATION")
    private fun setSystemBars(show: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                if (show) it.show(WindowInsets.Type.systemBars())
                else {
                    it.hide(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        } else {
            window.decorView.systemUiVisibility = if (show) 0 else
                (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    // =================================================================== external apps & intents

    private fun openIntentUri(view: WebView, uri: String) {
        val intent = runCatching { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null; intent.selector = null
        val fallback = intent.getStringExtra("browser_fallback_url")
        openExternal(null, intent) { if (fallback != null) view.loadUrl(fallback) }
    }

    private fun openExternal(uri: Uri?, intent: Intent?, onFail: (() -> Unit)? = null) {
        val i = intent ?: Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val app = runCatching { packageManager.resolveActivity(i, 0)?.loadLabel(packageManager)?.toString() }.getOrNull()
        if (app == null) {
            if (onFail != null) onFail() else island.flash("No app can open this link")
            return
        }
        island.ask("↗", "Open in $app?", "This link wants to leave Orion", "Stay", "Open") { ok ->
            if (ok) { try { startActivity(i) } catch (e: Exception) { onFail?.invoke() } } else onFail?.invoke()
        }
    }

    private fun handleIntent(intent: Intent?): Boolean {
        intent ?: return false
        if (intent.action == Updater.ACTION_UPDATE) {
            intent.action = null
            main.postDelayed({ checkForUpdate(interactive = true) }, 500)
            return false
        }
        val target: String = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_WEB_SEARCH -> intent.getStringExtra(SearchManager.QUERY)?.let { UrlUtil.fromInput(it) }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { UrlUtil.firstUrl(it) ?: Prefs.searchUrl(it) }
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.let { UrlUtil.fromInput(it) }
            else -> null
        } ?: return false
        intent.action = null
        if (wallet.showing) wallet.dismiss()
        val cur = current
        if (cur != null && cur.isHome) load(cur, target) else openTab(target, parent = null)
        return true
    }

    // =================================================================== long press

    private fun onLongPress(t: Tab, w: WebView): Boolean {
        val r = w.hitTestResult
        val extra = r.extra ?: return false
        when (r.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> linkMenu(t, extra, null)
            WebView.HitTestResult.IMAGE_TYPE -> linkMenu(t, null, extra)
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                val msg = Handler(Looper.getMainLooper()) { m -> linkMenu(t, m.data.getString("url") ?: extra, extra); true }.obtainMessage()
                w.requestFocusNodeHref(msg)
            }
            else -> return false
        }
        Haptics.long(w)
        return true
    }

    private fun linkMenu(t: Tab, link: String?, image: String?) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (link != null) {
            actions += "Open in new tab" to { openTab(link, parent = t); Unit }
            actions += "Open in background" to { openTab(link, parent = t, select = false); Unit }
            if (!t.incognito) actions += "Open in incognito tab" to { openTab(link, parent = null, incognito = true); Unit }
            actions += "Copy link" to { copy(link) }
            actions += "Share link" to { share(link, null) }
        }
        if (image != null) {
            actions += "Open image in new tab" to { openTab(image, parent = t); Unit }
            actions += "Save image" to { t.webView?.let { downloads.start(it, image, mobileUA, null, null, t.incognito) }; Unit }
            actions += "Copy image link" to { copy(image) }
        }
        AlertDialog.Builder(this)
            .setTitle(link ?: image)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .show()
    }

    private fun copy(text: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("link", text))
        island.flash("✓ Link copied")
    }

    private fun share(text: String, subject: String?) =
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, subject), "Share"))

    // =================================================================== permissions

    private fun askWebPermission(req: PermissionRequest) {
        val wanted = req.resources.filter {
            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
        }
        if (wanted.isEmpty()) { req.deny(); return }
        val cam = PermissionRequest.RESOURCE_VIDEO_CAPTURE in wanted
        val mic = PermissionRequest.RESOURCE_AUDIO_CAPTURE in wanted
        val (icon, what) = when {
            cam && mic -> "📹" to "wants your camera and microphone"
            cam -> "📷" to "wants to use your camera"
            mic -> "🎙" to "wants to use your microphone"
            else -> "🔐" to "wants to play protected content"
        }
        island.ask(icon, req.origin.host ?: req.origin.toString(), what, "Block", "Allow") { ok ->
            if (!ok) { req.deny(); return@ask }
            val need = ArrayList<String>()
            if (cam) need += Manifest.permission.CAMERA
            if (mic) need += Manifest.permission.RECORD_AUDIO
            val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isEmpty()) req.grant(wanted.toTypedArray())
            else { pendingPermission = req; requestPermissions(missing.toTypedArray(), PERM_WEB) }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        when (code) {
            PERM_WEB -> pendingPermission?.let { req ->
                val ok = HashSet<String>()
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) ok += PermissionRequest.RESOURCE_VIDEO_CAPTURE
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) ok += PermissionRequest.RESOURCE_AUDIO_CAPTURE
                ok += PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                val grant = req.resources.filter { it in ok }
                if (grant.isEmpty()) req.deny() else req.grant(grant.toTypedArray())
                pendingPermission = null
            }
            PERM_GEO -> pendingGeo?.let { (origin, cb) ->
                cb.invoke(origin, results.any { it == PackageManager.PERMISSION_GRANTED }, false)
                pendingGeo = null
            }
        }
    }

    @Deprecated("Activity result API needs AndroidX Activity; plain Activity keeps the app small")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE -> {
                val cb = fileCallback ?: return
                fileCallback = null
                val clip = data?.clipData
                val uris: Array<Uri>? = when {
                    resultCode != RESULT_OK -> null
                    clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                    else -> WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                }
                cb.onReceiveValue(uris)
            }
            REQ_LIST -> if (resultCode == RESULT_OK) data?.getStringExtra("url")?.let { url ->
                val t = current
                if (t != null) load(t, url) else openTab(url)
            }
        }
    }

    // =================================================================== back (Android edge swipe)

    @Deprecated("Still called for targetSdk 35 without enableOnBackInvokedCallback")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val t = current
        val w = t?.webView
        when {
            customView != null -> exitFullscreen()
            wallet.showing -> wallet.back()
            island.face.big || island.face == Face.FLASH -> island.rest()
            w != null && w.canGoBack() -> w.goBack()
            t != null && t.parentId != null && tabs.any { it.id == t.parentId } -> closeTab(t)
            t != null && !t.isHome -> load(t, HOME_URL)
            else -> moveTaskToBack(true)
        }
    }
}
