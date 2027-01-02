package app.ember.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import android.graphics.Rect
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.SystemClock
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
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
import androidx.core.content.FileProvider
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
import app.ember.browser.ui.Action
import app.ember.browser.ui.Kit
import app.ember.browser.ui.Peek
import app.ember.browser.ui.Sheet
import app.ember.browser.ui.Palette
import app.ember.browser.ui.Spring
import app.ember.browser.ui.spring
import app.ember.browser.ui.stopSprings
import app.ember.browser.ui.growFrom
import app.ember.browser.ui.clipRound
import app.ember.browser.ui.Wallet
import app.ember.browser.ui.WalletHost
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * The browser. All chrome is the Ember Island (bottom capsule) and the Wallet (tab cards).
 * Android's edge swipe is "back".
 */
@SuppressLint("SetJavaScriptEnabled")
class BrowserActivity : Activity(), IslandHost, WalletHost, Downloads.Ui, app.ember.browser.ui.ScreenHost, MediaService.Controller {

    companion object {
        private const val REQ_FILE = 1
        private const val REQ_EXT_IMPORT = 3
        private const val PERM_WEB = 10
        private const val PERM_GEO = 11
        private class RecreateSnapshot(
            val tabs: List<Tab>,
            val currentId: Long?,
            val activeSpaceId: String,
        )
        private var recreateSnapshot: RecreateSnapshot? = null
        private const val PERM_STORAGE = 12
        private const val PERM_NOTIF = 13
        private const val PERM_CAMERA_FILE = 14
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
    private lateinit var bottomStrip: FrameLayout
    private lateinit var bottomStripLine: View
    private lateinit var island: Island
    private lateinit var spaceFan: app.ember.browser.ui.SpaceFanOverlay
    private lateinit var gestureGuide: app.ember.browser.ui.GestureGuideOverlay
    private var pendingGestureGuide = false
    private var pendingGuideFromIntro = false
    private lateinit var wallet: Wallet

    // ---- state ----
    private val tabs = ArrayList<Tab>()
    private var spaces: List<Space> = listOf(Spaces.defaultSpace())
    private var activeSpaceId: String = Spaces.DEFAULT_ID
    private var current: Tab? = null
    private val multiProfileOk by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    private val spaceIdRng = java.security.SecureRandom()

    private fun spaceById(id: String?): Space = Spaces.findSpace(id, spaces)
    private fun spaceTabs(id: String = activeSpaceId): List<Tab> =
        Spaces.filterTabsForSpace(tabs, id) { it.spaceId }
    private fun profileNameFor(spaceId: String, incognito: Boolean): String? =
        Spaces.profileNameFor(if (incognito) null else spaceById(spaceId), incognito, multiProfileOk)
    private fun profileNameFor(t: Tab): String? = profileNameFor(t.spaceId, t.incognito)
    private fun saveSpaces() {
        spaces = Spaces.sanitizeSpaces(spaces)
        activeSpaceId = Spaces.resolveSpaceId(activeSpaceId, spaces)
        Prefs.spacesJson = Spaces.encodeJson(spaces)
        Prefs.activeSpaceId = activeSpaceId
    }
    private fun spaceChipInfos(): List<app.ember.browser.ui.SpaceChipInfo> = spaces.map { sp ->
        app.ember.browser.ui.SpaceChipInfo(
            id = sp.id,
            name = sp.name,
            color = sp.color,
            count = tabs.count { it.spaceId == sp.id },
            isolated = sp.isolated,
        )
    }
    private fun generateSpaceId(): String {
        val bytes = ByteArray(5)
        var id: String
        do {
            spaceIdRng.nextBytes(bytes)
            id = bytes.joinToString("") { "%02x".format(it) }
        } while (!Spaces.isSafeCustomId(id) || spaces.any { it.id == id })
        return id
    }
    // Tab IDs come from process-wide TabIds.next() so BrowserActivity and WebAppActivity never collide.
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var downloads: Downloads
    private lateinit var suggestions: Suggestions
    private var docStartScripts = false
    /** Per-WebView document-start scripts carrying scriptlets for strict-CSP sites. */
    private val scriptletHandles = HashMap<WebView, MutableList<androidx.webkit.ScriptHandler>>()
    /** Per-WebView document-start dark-pages script, re-registered when the toggle flips. */
    private val amoledHandles = HashMap<WebView, androidx.webkit.ScriptHandler>()
    private var mobileUA = ""
    private var chromeVer = "Chrome/131.0.0.0"
    private var defaultUaMeta: androidx.webkit.UserAgentMetadata? = null
    private val sessionBlocked = AtomicLong(0)
    /** Tab a pull-to-refresh reload belongs to; the spinner dies with it, never sticks. */
    private var refreshingTab: Tab? = null
    private val refreshWatchdog = Runnable { stopRefreshing() }

    private var mediaTab: Tab? = null
    private var mediaTitle = ""
    private var mediaPlaying = false
    private var mediaPosMs = 0L
    private var mediaDurMs = 0L
    private var mediaRate = 1f
    private var mediaNavStop: Runnable? = null
    private var activityResumed = false
    private var incogDeleteRetried = false

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraFile: File? = null
    private var pendingCameraUri: Uri? = null
    private var pendingFileParams: WebChromeClient.FileChooserParams? = null
    private val pendingPermissions = ArrayDeque<Triple<PermissionRequest, String, Boolean>>()
    private var pendingGeo: PendingGeo? = null

    private data class PendingGeo(val origin: String, val host: String, val incognito: Boolean, val cb: GeolocationPermissions.Callback)

    // Login cookies must reach disk promptly: CookieManager only wrote them on
    // onPause, so a kill/crash/update straight from the foreground lost the
    // session set since the last pause and the account looked auto-logged-out.
    private val cookieFlush = Runnable { flushCookies() }

    private var insetTop = 0
    private var insetBottom = 0
    private var insetNav = 0
    private var insetLeft = 0
    private var insetRight = 0

    // =================================================================== lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        // WebView reads the system day/night activity theme, independent of the pill palette.
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        MediaService.onAction = { a -> onMediaAction(a) }
        MediaService.onSeek = { posMs -> onMediaSeek(posMs) }
        root = findViewById(R.id.root)
        EmberApp.applyTheme(this)
        Kit.syncSystemBars(this)
        root.background = Kit.Colors(this).background()   // behind the status bar too: black, white or paper
        webContainer = findViewById(R.id.webContainer)
        swipe = findViewById(R.id.swipe)
        scrim = findViewById(R.id.scrim)
        fullscreen = findViewById(R.id.fullscreen)

        bottomStripLine = View(this)
        bottomStrip = FrameLayout(this).apply {
            visibility = View.GONE
            addView(bottomStripLine, FrameLayout.LayoutParams(-1, dp(1).coerceAtLeast(1), Gravity.TOP))
        }
        root.addView(bottomStrip, FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM))
        island = Island(this, this)
        root.clipChildren = false
        root.clipToPadding = false
        root.addView(island, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        spaceFan = app.ember.browser.ui.SpaceFanOverlay(this)
        root.addView(spaceFan, root.indexOfChild(island), FrameLayout.LayoutParams(-1, -1))
        gestureGuide = app.ember.browser.ui.GestureGuideOverlay(this)
        root.addView(gestureGuide, root.indexOfChild(island) + 1, FrameLayout.LayoutParams(-1, -1))
        wallet = Wallet(this, this)
        wallet.elevation = resources.displayMetrics.density * 14
        root.addView(wallet, FrameLayout.LayoutParams(-1, -1))
        fullscreen.bringToFront()

        scrim.setOnClickListener { island.rest() }
        // Pull-to-refresh: spinner colours follow the page behind it (see paintSwipe),
        // never Palette.ACCENT — that was near-black on Black theme and white on Glass,
        // invisible on its own white circle.
        swipe.setDistanceToTriggerSync(dp(72))
        swipe.setOnRefreshListener {
            val t = current
            val w = t?.webView
            if (t == null || w == null || t.isHome || t.internal != null || refreshingTab != null) {
                swipe.isRefreshing = false
            } else {
                refreshingTab = t
                Haptics.confirm(swipe)
                w.reload()
                // a reload that never finishes (error, hung server) must not spin forever
                main.removeCallbacks(refreshWatchdog)
                main.postDelayed(refreshWatchdog, 20000)
            }
        }
        swipe.setOnChildScrollUpCallback { _, _ ->
            val t = current
            t == null || customView != null || t.isHome || t.internal != null || t.pdfFile != null || t.pdfUri != null ||
                (t.webView?.scrollY ?: 0) > 0 || t.webView?.canScrollVertically(-1) == true || !t.atTop
        }
        // threshold haptic: observe only, never consume — SwipeRefreshLayout keeps the gesture
        var pullDownY = 0f; var pullCrossed = false
        swipe.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { pullDownY = e.y; pullCrossed = false }
                MotionEvent.ACTION_MOVE -> {
                    island.pageScrolled()  // inner-scroller sites never fire WebView scroll
                    val over = e.y - pullDownY > dp(72) * 1.6f && !swipe.isRefreshing
                    if (over && !pullCrossed) { pullCrossed = true; Haptics.threshold(swipe) }
                    else if (!over) pullCrossed = false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pullCrossed = false
            }
            false
        }
        setupInsets()

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        PageScripts.load(this)
        docStartScripts = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        Adblock.onEngineChanged = { refreshScriptlets(); releasePendingPopups() }
        app.ember.browser.ext.Extensions.onDocStartStorageChanged = { extId, incognito ->
            runOnUiThread {
                // WebExtensions register content scripts dynamically (scripting API).
                // Handler-only swap: a full re-attach rebuilt every bundle/listener
                // on the main thread mid-page-load (uBO Lite register storm = hang).
                app.ember.browser.ext.Extensions.refreshStorageScripts(extId, incognito, tabs, docStartScripts)
            }
        }
        app.ember.browser.ext.Extensions.onOpenTabRequest = { url, active ->
            openTab(url, parent = current, incognito = current?.incognito == true, select = active)
        }
        app.ember.browser.ext.Extensions.onStylusCompiled = { extId ->
            runOnUiThread {
                app.ember.browser.ext.Extensions.refresh(tabs, docStartScripts)
                current?.let { cur ->
                    if (!cur.isHome && cur.internal == null && app.ember.browser.ext.Extensions.affectsOpenTabs(listOf(cur), extId)) {
                        cur.webView?.reload()
                    }
                }
            }
        }
        app.ember.browser.ext.Extensions.onDownloadRequest = { tabId, dlUrl, dlName ->
            val tab = tabs.firstOrNull { it.id == tabId } ?: current
            val w = tab?.webView
            if (tab != null && w != null) {
                val cd = dlName?.replace("\"", "")?.let { "attachment; filename=\"$it\"" }
                downloads.start(w, dlUrl, w.settings.userAgentString, cd, null, tab.incognito, profileName = profileNameFor(tab)) {}
            }
        }
        app.ember.browser.ext.Extensions.onNotificationRequest = { title, text ->
            island.flash(if (text.isNotBlank()) "$title: $text" else title)
        }
        app.ember.browser.ext.Extensions.onConnectConfirmRequest = { extName, targetHost, pageHost, cb ->
            app.ember.browser.ui.ExtUi.openConnectConfirmSheet(this, extName, targetHost, pageHost, cb)
        }
        app.ember.browser.ext.Extensions.onWxTabsQuery = { activeOnly, allowIncognitoTabs ->
            val arr = org.json.JSONArray()
            val cur = current
            val list = if (activeOnly) listOfNotNull(cur) else tabs.toList()
            for (tab in list) {
                if (tab.incognito && !allowIncognitoTabs) continue
                arr.put(
                    org.json.JSONObject()
                        .put("id", tab.id)
                        .put("url", tab.url)
                        .put("title", tab.title)
                        .put("active", tab === cur)
                        .put("incognito", tab.incognito)
                        .put("windowId", 1)
                        .put("index", tabs.indexOf(tab))
                        .put("highlighted", tab === cur)
                        .put("pinned", tab.pinned)
                        .put("status", if (tab.progress >= 100) "complete" else "loading")
                        .put("audible", false)
                        .put("mutedInfo", org.json.JSONObject().put("muted", false))
                        .put("favIconUrl", "")
                        .apply { if (tab.scriptOpened) tab.parentId?.let { put("openerTabId", it) } }
                )
            }
            arr
        }
        app.ember.browser.ext.Extensions.onWxTabCreate = { url ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                val nt = openTab(url, parent = current, incognito = current?.incognito == true, select = true)
                org.json.JSONObject().put("id", nt.id).put("url", nt.url).put("active", true)
            } else {
                val latch = java.util.concurrent.CountDownLatch(1)
                var created: org.json.JSONObject? = null
                runOnUiThread {
                    try {
                        if (!isFinishing && !isDestroyed) {
                            val nt = openTab(url, parent = current, incognito = current?.incognito == true, select = true)
                            created = org.json.JSONObject().put("id", nt.id).put("url", nt.url).put("active", true)
                        }
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(3L, java.util.concurrent.TimeUnit.SECONDS)
                created ?: org.json.JSONObject().put("url", url)
            }
        }
        app.ember.browser.ext.Extensions.onAutoUpdated = { extId -> onExtensionsChanged(extId, fromSettings = false) }
        app.ember.browser.ext.Extensions.onActionStateChanged = { refreshPinnedToolbarCoalesced() }
        app.ember.browser.ext.Extensions.onWxOpenExtPage = { ext, path ->
            runOnUiThread {
                val open = Runnable { openExtPopup(ext, path) }
                if (peek != null) {
                    peek?.leave(0)
                    main.postDelayed(open, 400)
                } else {
                    open.run()
                }
            }
        }
        app.ember.browser.ext.Extensions.onWxExecuteInTab = { tabId, js ->
            runOnUiThread {
                tabs.firstOrNull { it.id == tabId }?.webView?.evaluateJavascript(js, null)
            }
        }
        app.ember.browser.ext.Extensions.onWxEvalInTab = { tabId, js, cb ->
            runOnUiThread {
                val w = tabs.firstOrNull { it.id == tabId }?.webView
                if (w == null) cb(null) else w.evaluateJavascript(js) { r -> cb(r) }
            }
        }
        // RPC arrives off the main thread; runOnUiThread alone returned null
        // before the action ran, so tabs.update/capture always answered empty.
        app.ember.browser.ext.Extensions.onWxTabAction = { action, tabId, props ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                wxTabAction(action, tabId, props)
            } else {
                val latch = java.util.concurrent.CountDownLatch(1)
                var result: Any? = null
                runOnUiThread {
                    try {
                        if (!isFinishing && !isDestroyed) result = wxTabAction(action, tabId, props)
                    } finally { latch.countDown() }
                }
                latch.await(3L, java.util.concurrent.TimeUnit.SECONDS)
                result
            }
        }
        app.ember.browser.ext.Extensions.onWxCaptureTab = { tabId, format, quality ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                wxCaptureTab(tabId, format, quality)
            } else {
                val latch = java.util.concurrent.CountDownLatch(1)
                var result: String? = null
                runOnUiThread {
                    try {
                        if (!isFinishing && !isDestroyed) result = wxCaptureTab(tabId, format, quality)
                    } finally { latch.countDown() }
                }
                latch.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                result
            }
        }
        app.ember.browser.ext.Extensions.onWxOpenActionPopup = { ext, path ->
            runOnUiThread {
                val open = Runnable { openExtPopup(ext, path, explicitPopup = true) }
                if (peek != null) {
                    peek?.leave(0)
                    main.postDelayed(open, 400)
                } else open.run()
            }
        }
        app.ember.browser.ext.Extensions.onWxCloseSidePanel = { ext ->
            runOnUiThread {
                if (peekExtId == ext.row.id && peekExtContext == "sidepanel") peek?.leave(0)
            }
        }
        app.ember.browser.ext.Extensions.onWxCloseExtPage = { ext ->
            runOnUiThread {
                if (peekExtId == ext.row.id) peek?.leave(0)
            }
        }
        app.ember.browser.ext.Extensions.onWxSearchQuery = { text, disposition ->
            runOnUiThread {
                val url = Prefs.searchUrl(text)
                when (disposition) {
                    "CURRENT_TAB" -> current?.let { load(it, url) } ?: openTab(url, parent = null)
                    else -> openTab(url, parent = current, incognito = current?.incognito == true, select = true)
                }
            }
        }
        val def = WebSettings.getDefaultUserAgent(this)
        mobileUA = def.replace("; wv)", ")").replace(Regex("Version/\\d+\\.\\d+ "), "")
        chromeVer = UserClient.extractChromeVersion(def)

        downloads = Downloads(this, this)
        suggestions = Suggestions(
            this,
            onResult = { island.setSuggestCount(it.size) },
            onInsert = { s ->
                val text = s.url ?: s.text
                island.addressInput.setText(text)
                island.addressInput.setSelection(text.length)
                island.addressInput.requestFocus()
            },
        )
        suggestions.iconFor = { h ->
            val e = Prefs.searchEngine
            if (Uri.parse(e.search).host?.removePrefix("www.") == h) EngineIcons.get(this, e) {}
            else tabs.firstOrNull { it.favicon != null && it.host?.removePrefix("www.")?.removePrefix("m.") == h }?.favicon
                ?: savedIcon(h) { suggestions.notifyDataSetChanged() }
        }
        Thumbs.warm(this)
        Prefs.readLater.forEach { (u, _) -> Uri.parse(u).host?.let { savedIcon(it) } }
        island.suggestList.adapter = suggestions
        island.suggestList.setOnItemClickListener { _, v, pos, _ ->
            Haptics.tap(v)
            val s = suggestions.getItem(pos)
            when {
                s.cmd != null -> islandCommand(s.cmd)
                else -> navigate(s.url ?: s.text)
            }
        }
        app.ember.browser.ext.Extensions.profileNameResolver = { tab -> profileNameFor(tab) }
        spaces = Spaces.decodeJson(Prefs.spacesJson)
        val snap = recreateSnapshot
        recreateSnapshot = null
        activeSpaceId = Spaces.resolveSpaceId(snap?.activeSpaceId ?: Prefs.activeSpaceId, spaces)
        if (snap == null) {
            deleteIncognitoProfile()
            sweepOrphanSpaceProfiles()
            runIo { File(cacheDir, "pdfs").listFiles()?.forEach { it.delete() } }
        }

        // Opened fresh: start on the home screen, keeping the tabs. "Fresh" also covers Android
        // bringing back a closed Orion (after an update, or when it was cleared from memory),
        // unless the user came back through the recent-apps screen. A rotation / theme change
        // in the same process keeps the exact in-memory tab list (including incognito tabs).
        val newProcess = !EmberApp.browserCreated
        EmberApp.browserCreated = true
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val handled: Boolean
        if (snap != null) {
            tabs.addAll(snap.tabs)
            val target = tabs.firstOrNull { it.id == snap.currentId } ?: spaceTabs().lastOrNull() ?: tabs.lastOrNull()
            if (target != null) select(target)
            else openTab(HOME_URL, parent = null)
            handled = true
        } else {
            val fresh = Prefs.homeOnStart && (savedInstanceState == null || (newProcess && !fromRecents))
            restoreTabs(select = !fresh)
            // A link is opened once. When Android re-creates Orion (rotation, theme change, or from
            // recent apps) savedInstanceState != null or fromRecents is set, so we skip re-opening it.
            // A fresh cold start with an external link should open it even if it matches the last one.
            handled = if (savedInstanceState == null && !fromRecents) handleIntent(intent) else false
            if (!handled) {
                if (fresh) spaceTabs().lastOrNull { it.isHome && !it.incognito }?.let { select(it) } ?: openTab(HOME_URL, parent = null)
                else if (spaceTabs().isEmpty()) openTab(HOME_URL, parent = null)
            }
        }
        if (current == null) select(spaceTabs().lastOrNull() ?: tabs.last())
        introOpen = Prefs.seenVersion.isEmpty() // maybe a fresh install: hold the notification ask for the intro
        main.postDelayed({
            if (!isFinishing && !isDestroyed) {
                whatsNew()
            }
        }, 900)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private var themeVersion = Palette.version

    override fun onResume() {
        super.onResume()
        activityResumed = true
        // back from "install unknown apps" settings: reopen the APK that sent us there
        Downloads.retryPendingInstall(this) { island.flash(it) }
        holdMedia(false)

        // Settings → Appearance (or the system dark mode) changed: rebuild with the new colours.
        EmberApp.applyTheme(this)
        if (Palette.version != themeVersion) recreate()
        refreshFromSettings()
        val incog = current?.incognito == true
        if (!wallet.showing) {
            if (incog) Kit.lightBars(this, false) else Kit.syncSystemBars(this)
        }
        // after the polarity sync, so Full screen's hide is the last word
        applyFullscreen()
        // ask once for notifications (update alerts); a fresh install asks after the intro instead
        if (!introOpen) askNotifications()
        // widgets may have been switched on/off in Settings
        current?.takeIf { it.isHome }?.webView?.evaluateJavascript("window.orionRefresh&&orionRefresh()", null)
        if (pendingGestureGuide) main.postDelayed({ maybeShowGestureGuide() }, 280)
        // Guard against black page on reopen: restore webContainer visibility/transforms,
        // hide orphaned fullscreen overlay, wake Chromium surface, and recover blank WebViews.
        if (customView == null && fullscreen.visibility == View.VISIBLE) fullscreen.visibility = View.GONE
        if (!wallet.showing && !spaceFan.showing) {
            webContainer.stopSprings()
            webContainer.animate().cancel()
            webContainer.alpha = 1f
            webContainer.translationX = 0f
            webContainer.scaleX = 1f
            webContainer.scaleY = 1f
        }
        current?.let { t ->
            if (t.internal == null && t.pdfFile == null && t.pdfUri == null) {
                t.webView?.let { w ->
                    w.onResume()
                    w.invalidate()
                    if (w.url.isNullOrBlank() && t.url.isNotBlank()) load(t, t.url, followingLink = true)
                }
            }
        }
    }

    private var introOpen = false

    private fun askNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && !Prefs.askedNotifications &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Prefs.askedNotifications = true
            main.postDelayed({ requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), PERM_NOTIF) }, 1500)
        }
    }

    /** The CookieManager that owns [incognito] tabs' cookies (own profile when supported). */
    private fun cookieManagerForTab(incognito: Boolean, profileName: String? = null): CookieManager =
        if (profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { ProfileStore.getInstance().getOrCreateProfile(profileName).cookieManager }.getOrNull()
                ?: CookieManager.getInstance()
        } else if (incognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE).cookieManager }.getOrNull()
                ?: CookieManager.getInstance()
        } else CookieManager.getInstance()

    /**
     * Identity-provider sites whose embedded login/rotation frames (accounts.google.com
     * inside google/youtube, GitHub/Microsoft/Apple sign-in) need third-party cookies to
     * keep the session alive — Chrome makes the same exception while blocking trackers.
     * WebView has no per-origin exception, only per-WebView, so the top page's host decides.
     */
    private fun identityHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        // "google" must be the registrable label (google.com, accounts.google.co.in) —
        // a plain substring check also excepted lookalikes like google.evil.example.
        val labels = h.split('.')
        val google = labels.size >= 2 && (labels[labels.size - 2] == "google" ||
            (labels.size >= 3 && labels[labels.size - 3] == "google" &&
                labels[labels.size - 2] in setOf("co", "com", "org", "net", "ac", "gov", "edu")))
        return google ||
            h == "github.com" || h.endsWith(".github.com") ||
            h == "youtube.com" || h.endsWith(".youtube.com") || h == "youtu.be" ||
            h.endsWith(".microsoftonline.com") || h == "login.microsoft.com" ||
            h == "login.live.com" || h == "account.live.com" || h == "account.microsoft.com" ||
            h == "appleid.apple.com"
    }

    /** First-party cookies always accepted (explicitly: a login must never depend on a
     *  default nobody set); third-party follow the setting, identity hosts excepted. */
    private fun applyCookiePolicy(w: WebView, incognito: Boolean, host: String?, profileName: String? = null) {
        val cm = cookieManagerForTab(incognito, profileName)
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, !Prefs.blockThirdPartyCookies || identityHost(host))
    }

    /** Write cookies to disk now (default profile, plus incognito only if in use —
     *  flushing must not create the incognito profile just to write nothing). */
    private fun flushCookies() {
        main.removeCallbacks(cookieFlush)
        runCatching { CookieManager.getInstance().flush() }
        if (tabs.any { it.incognito } && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { ProfileStore.getInstance().getProfile(INCOGNITO_PROFILE)?.cookieManager?.flush() }
        }
    }

    /** A finished page (login redirect landing, SPA route change) may have just set the
     *  session cookie: flush shortly after, coalesced, instead of waiting for onPause. */
    private fun scheduleCookieFlush() {
        main.removeCallbacks(cookieFlush)
        main.postDelayed(cookieFlush, 2000)
    }

    private fun refreshFromSettings() {
        // Settings is an internal tab, so onResume never fires for its toggles: this runs
        // when leaving that tab too, and must reach tabs that already exist.
        tabs.forEach { tab -> tab.webView?.let { w ->
            applyDarkPages(w)  // re-registers the document-start handler and toggles the live page
            applyCookiePolicy(w, tab.incognito, tab.host, profileNameFor(tab))
        } }
        // Shrink switched off while the pill was shrunk: onPageScroll returns early
        // with the setting off, so nothing would ever unshrink it.
        if (!Prefs.shrinkWhileReading && island.isReading) { island.setReading(false); updateLift() }
        refreshScriptlets()
        releasePendingPopups() // popup blocker may have been switched off in Settings
        applyFullscreen()
        updateIsland()
    }

    /** Apply the Dark pages preference live to all currently attached WebViews. */
    fun applyDarkPagesAll() {
        tabs.forEach { it.webView?.let { w -> applyDarkPages(w) } }
    }

    /** Refresh pill swipe-bracket visibility live after toggling pill gestures. */
    fun applyPillGestures() = island.refreshGestureSetting()

    fun refreshNavigation() {
        island.refreshNavigation()
        applyInsets(insetTop, insetBottom, insetNav)
        updateIsland()
        updateLift()
    }

    private fun introducePill() {
        var customize = false
        Sheet(this, "Meet your pill", "Tap + for a new tab, Tabs for Wallet or ••• for Quick Actions. Swipe sideways to switch tabs or up for Wallet.")
            .option("Customize pill", icon = R.drawable.ic_palette) { customize = true }
            .option("Got it") {}
            .onDismiss {
                introOpen = false
                if (!isFinishing && !isDestroyed) {
                    if (customize) app.ember.browser.ui.navigationSettings(this) { askNotifications() } else askNotifications()
                }
            }.show()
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
        // Sleeping extension backgrounds free their WebView too — but only
        // under real memory pressure. UI_HIDDEN (app switch) must not kill
        // them: the next page load then races a cold background and
        // extension blocking silently misses its first requests.
        @Suppress("DEPRECATION")
        if (level == TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_MODERATE ||
            level == TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            app.ember.browser.ext.WebExtBgHost.trimMemory()
        }
    }

    override fun onPause() {
        super.onPause()
        activityResumed = false
        if (!isChangingConfigurations) holdMedia(true)
        spaceFan.dismiss()
        current?.let { captureThumb(it) }
        saveTabs(sync = true)
        val blocked = sessionBlocked.getAndSet(0); if (blocked > 0) Prefs.totalBlocked += blocked
        flushCookies()
        if (multiProfileOk) {
            runCatching {
                val store = ProfileStore.getInstance()
                spaces.filter { it.isolated }.forEach { sp ->
                    profileNameFor(sp.id, false)?.let { name -> store.getProfile(name)?.cookieManager?.flush() }
                }
            }
        }
    }

    // In the background (screen off, another app), playing media is held: the page can't pause it
    // by itself. Back on screen, the page is in charge again.
    private fun holdMedia(on: Boolean) {
        val w = mediaTab?.webView ?: return
        if (on && (!Prefs.mediaPopup || !mediaPlaying)) return
        w.evaluateJavascript("window['${PageScripts.TOGGLE}h']&&window['${PageScripts.TOGGLE}h']($on)", null)
    }
    override fun onStop() { super.onStop(); flushCookies(); holdMedia(true) }
    override fun onStart() { super.onStart(); holdMedia(false) }

    override fun onDestroy() {
        flushCookies()  // before the WebViews go: a recreate/update must not lose a login
        if (Adblock.onEngineChanged != null) Adblock.onEngineChanged = null
        app.ember.browser.ext.Extensions.onDocStartStorageChanged = null
        app.ember.browser.ext.Extensions.onOpenTabRequest = null
        app.ember.browser.ext.Extensions.onConnectConfirmRequest = null
        app.ember.browser.ext.Extensions.profileNameResolver = null
        app.ember.browser.ext.Extensions.onStylusCompiled = null
        app.ember.browser.ext.Extensions.onDownloadRequest = null
        app.ember.browser.ext.Extensions.onNotificationRequest = null
        app.ember.browser.ext.Extensions.onWxTabsQuery = null
        app.ember.browser.ext.Extensions.onWxTabCreate = null
        app.ember.browser.ext.Extensions.onWxOpenExtPage = null
        app.ember.browser.ext.Extensions.onActionStateChanged = null
        main.removeCallbacks(pinRefreshLater); pinRefreshPosted = false
        app.ember.browser.ext.Extensions.onWxExecuteInTab = null
        app.ember.browser.ext.Extensions.onWxEvalInTab = null
        app.ember.browser.ext.Extensions.onWxTabAction = null
        app.ember.browser.ext.Extensions.onWxCaptureTab = null
        app.ember.browser.ext.Extensions.onWxOpenActionPopup = null
        app.ember.browser.ext.Extensions.onWxSearchQuery = null
        app.ember.browser.ext.WebExtBgHost.destroyAll()
        // answer every callback the page is still waiting on, or its renderer hangs on
        fileCallback?.onReceiveValue(null); fileCallback = null
        pendingPermissions.forEach { it.first.deny() }; pendingPermissions.clear()
        pendingGeo?.let { it.cb.invoke(it.origin, false, false) }; pendingGeo = null
        peekTab?.webView?.let { destroyWebView(it) }; peekTab = null; peek = null
        // All WebViews are destroyed below (even during recreate()/theme changes), so stop any notification owned by this instance.
        mediaNavStop?.let(main::removeCallbacks)
        mediaNavStop = null
        if (!MediaService.isOwnedByOther(this)) { MediaService.onAction = null; MediaService.onSeek = null }
        MediaService.stop(this, owner = this)
        main.removeCallbacks(liftRetry)
        main.removeCallbacksAndMessages(null)
        suggestions.destroy()
        downloads.destroy()
        if (isChangingConfigurations && tabs.isNotEmpty()) {
            tabs.forEach { t ->
                t.webView?.let { w ->
                    if (!t.isHome && t.internal == null && t.pdfFile == null && t.pdfUri == null) {
                        t.saved = Bundle().also { b -> runCatching { w.saveState(b) } }
                    }
                    app.ember.browser.ext.Extensions.detach(w)
                    w.destroy()
                    t.webView = null
                }
                t.screen?.let { sc -> sc.onHide(); sc.onDestroy(); t.screen = null }
            }
            recreateSnapshot = RecreateSnapshot(tabs.toList(), current?.id, activeSpaceId)
        } else {
            recreateSnapshot = null
            tabs.forEach {
                it.screen?.let { sc -> sc.onHide(); sc.onDestroy() }
                it.webView?.let { w -> app.ember.browser.ext.Extensions.detach(w); w.destroy() }
            }
        }
        io.shutdown()  // queued writes finish; no new work after this
        scriptletHandles.clear()
        amoledHandles.clear()
        super.onDestroy()
    }

    private val AUDIO_ONLY_HOSTS = setOf(
        "music.youtube.com", "open.spotify.com", "soundcloud.com", "music.apple.com", "tidal.com", "music.amazon.com",
    )

    private fun isAudioOnlyTab(t: Tab): Boolean {
        val h = t.host?.lowercase(java.util.Locale.US)?.removePrefix("www.") ?: return false
        return h in AUDIO_ONLY_HOSTS
    }

    private fun buildPipParams(ratio: Rational): PictureInPictureParams {
        val b = PictureInPictureParams.Builder().setAspectRatio(ratio)
        if (Build.VERSION.SDK_INT >= 26) {
            val cmd = if (mediaPlaying) "pause" else "play"
            val iconRes = if (mediaPlaying) R.drawable.ic_pause else R.drawable.ic_play
            val label = if (mediaPlaying) "Pause" else "Play"
            val pi = android.app.PendingIntent.getService(
                this, cmd.hashCode(), Intent(this, MediaService::class.java).setAction(cmd),
                android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            b.setActions(listOf(android.app.RemoteAction(android.graphics.drawable.Icon.createWithResource(this, iconRes), label, label, pi)))
        }
        return b.build()
    }

    private fun videoAspectRatio(t: Tab?): Rational {
        val w = t?.videoW ?: 0
        val h = t?.videoH ?: 0
        if (w <= 0 || h <= 0) return Rational(16, 9)
        val r = (w.toFloat() / h).coerceIn(1 / 2.39f, 2.39f)
        return if (r >= 1f) Rational((r * 1000).toInt(), 1000) else Rational(1000, (1000 / r).toInt())
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 26) return
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) return
        val t = current
        if (customView != null) {
            runCatching { enterPictureInPictureMode(buildPipParams(videoAspectRatio(t))) }
            return
        }
        // Video tabs pop out into PiP; audio/music sites stay in background with the lock-screen media card.
        if (t == null) return
        if (Prefs.mediaPopup && mediaPlaying && mediaTab === t && !isAudioOnlyTab(t) && t.videoW > 0 && t.videoH > 0) {
            val entered = runCatching { enterPictureInPictureMode(buildPipParams(videoAspectRatio(t))) }.getOrDefault(false)
            if (entered) {
                t.webView?.evaluateJavascript("window['${PageScripts.TOGGLE}p']&&window['${PageScripts.TOGGLE}p'](true)", null)
            }
        }
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, config: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        if (inPip) {
            barInsetAnim?.cancel()
            barInsetAnim = null
            if (::bottomStrip.isInitialized) {
                bottomStrip.translationY = 0f
                bottomStrip.visibility = View.GONE
            }
            scrim.visibility = View.GONE
            island.visibility = View.INVISIBLE
        } else {
            island.visibility = if (customView != null) View.INVISIBLE else View.VISIBLE
            if (customView == null) {
                // Keep background hold alive if PiP was dismissed (×) instead of expanded back into the app.
                val keepHold = !activityResumed
                current?.webView?.evaluateJavascript("window['${PageScripts.TOGGLE}p']&&window['${PageScripts.TOGGLE}p'](false,$keepHold)", null)
            }
            updateLift()
        }
        applyInsets(insetTop, insetBottom, insetNav)
    }

    private fun setupInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                // Full screen is full immersive: the page runs over the notification
                // bar and the camera hole too, no reserved top strip. Otherwise the
                // page keeps clear of the bars and the cutout.
                val cut = insets.getInsets(WindowInsets.Type.displayCutout())
                val immersive = Prefs.fullscreen || customView != null
                val kb = ime.bottom > bars.bottom
                if (kb != imeOpen) {
                    imeOpen = kb
                    if (kb) {
                        barInsetAnim?.cancel()
                        if (::bottomStrip.isInitialized) bottomStrip.translationY = 0f
                    }
                    updateLift()
                }
                applyInsets(if (immersive) 0 else max(bars.top, cut.top), max(bars.bottom, ime.bottom), bars.bottom, max(bars.left, cut.left), max(bars.right, cut.right))
                insets
            }
        } else {
            // Android 8-10: the system already places us below the status bar and resizes for the keyboard.
            root.post { applyInsets(0, 0, 0, 0, 0) }
        }
        // Root size is only known after layout: recompute the island's available height on width or height changes.
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (b - t != ob - ot || r - l != or - ol) applyInsets(insetTop, insetBottom, insetNav, insetLeft, insetRight)
        }
    }

    private fun applyInsets(top: Int, bottom: Int, nav: Int, left: Int = insetLeft, right: Int = insetRight) {
        insetTop = top; insetBottom = bottom; insetNav = nav; insetLeft = left; insetRight = right
        val inPip = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode
        if (inPip) {
            if (swipe.paddingLeft != 0 || swipe.paddingTop != 0 || swipe.paddingRight != 0 || swipe.paddingBottom != 0) {
                swipe.setPadding(0, 0, 0, 0)
            }
            if (::bottomStrip.isInitialized && bottomStrip.visibility != View.GONE) {
                bottomStrip.translationY = 0f
                bottomStrip.visibility = View.GONE
            }
            return
        }
        // Avoid resizing the WebView on every IME animation frame; reserve nav + barInsetPx when keyboard is open
        // unless IME is fully closed (island lifts above the keyboard either way).
        val swipeBottom = if (imeOpen) bottom else nav + barInsetPx
        if (swipe.paddingLeft != left || swipe.paddingTop != top || swipe.paddingRight != right || swipe.paddingBottom != swipeBottom) {
            swipe.setPadding(left, top, right, swipeBottom)
        }
        swipe.setProgressViewOffset(false, dp(8), dp(64))
        val lp = island.layoutParams as FrameLayout.LayoutParams
        val m = bottom + dp(Prefs.dockGap)
        val alignment = Gravity.BOTTOM or (if (island.face.big) Gravity.CENTER_HORIZONTAL else when (Prefs.choice("align", "Center")) {
            "Left" -> Gravity.LEFT
            "Right" -> Gravity.RIGHT
            else -> Gravity.CENTER_HORIZONTAL
        })
        if (lp.bottomMargin != m || lp.leftMargin != left || lp.rightMargin != right || lp.gravity != alignment) {
            lp.gravity = alignment
            lp.bottomMargin = m; lp.leftMargin = left; lp.rightMargin = right
            island.layoutParams = lp
        }
        island.setDockWindow(root.width - left - right)
        island.setAvailableHeight(root.height - top - m - dp(16))
        if (::bottomStrip.isInitialized && barInsetAnim == null) {
            val stripH = if (!imeOpen && barInsetPx > 0) nav + barInsetPx else 0
            val blp = bottomStrip.layoutParams as FrameLayout.LayoutParams
            if (blp.height != stripH) { blp.height = stripH; bottomStrip.layoutParams = blp }
            if (bottomStrip.translationY != 0f) bottomStrip.translationY = 0f
            val vis = if (stripH > 0) View.VISIBLE else View.GONE
            if (bottomStrip.visibility != vis) bottomStrip.visibility = vis
        }
        wallet.setInsets(top, nav)
        peek?.updateInsets(top, nav, left, right)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float) = v * resources.displayMetrics.density

    /** Spinner circle/arc contrast against what's behind it: page bg (dark pages = black),
     *  else theme. Light behind -> black circle, white arc; dark behind -> the reverse. */
    private fun paintSwipe() {
        val t = current
        val behind = when {
            Prefs.darkPages && t?.isHome != true && t?.internal == null -> Color.BLACK
            t == null || t.isHome || t.internal != null ->
                if (Palette.glass) Color.BLACK else Kit.Colors(this).bg
            else -> t.pageBg ?: Color.WHITE
        }
        val light = Kit.luminance(behind) > 0.5
        swipe.setProgressBackgroundColorSchemeColor(if (light) 0xFF111113.toInt() else Color.WHITE)
        swipe.setColorSchemeColors(if (light) Color.WHITE else 0xFF111113.toInt())
    }

    private fun stopRefreshing() {
        main.removeCallbacks(refreshWatchdog)
        refreshingTab = null
        if (swipe.isRefreshing) swipe.isRefreshing = false
    }

    // =================================================================== island <-> browser

    private fun pillTitle(raw: String) = app.ember.browser.ui.Kit.cleanTitle(raw)

    private fun updateIsland() {
        val t = current ?: return
        if (t.color == 0) t.color = Palette.forHost(t.host)
        // One UI pill: the page's title (without the " - Site name" tail), else the site
        val line: CharSequence = when {
            t.isHome -> if (t.incognito) "Incognito" else "Search"
            t.internal != null -> INTERNAL_PAGES[t.internal] ?: "ORION"
            t.pdfName != null -> t.pdfName!!
            Markdown.isMarkdownName(t.title) -> t.title
            else -> pillTitle(t.title) ?: (t.host?.removePrefix("www.")?.removePrefix("m.") ?: t.url)
        }
        val e = Prefs.searchEngine
        val logo = EngineIcons.get(this, e) { updateIsland() }
        island.setEngine(if (logo != null) 0xFFFFFFFF.toInt() else e.color, e.letter, logo)
        island.engineOnIdle = t.isHome
        island.setHomeKey(if (t.isHome) t.id else -1L)
        app.ember.browser.ui.KyantGlass.samplingAllowed = !t.incognito
        // page background hook (smoked glass needs no ink flip; kept for the call site)
        island.setPageBg(when {
            t.isHome || t.internal != null -> if (Palette.glass) Color.BLACK else null
            Prefs.darkPages -> Color.BLACK
            else -> t.pageBg
        })
        updateNav()
        val curSpaceTabs = spaceTabs(t.spaceId)
        island.setTabCount(curSpaceTabs.size)
        val activeSp = spaceById(t.spaceId)
        island.setSpaceColor(if (activeSp.id != Spaces.DEFAULT_ID) activeSp.color else null)
        val isPdf = t.pdfFile != null || t.pdfUri != null
        swipe.isEnabled = !t.isHome && t.internal == null && !isPdf && customView == null
        paintSwipe()
        if (refreshingTab != null && refreshingTab !== t) stopRefreshing()
        if (t.isHome) island.setSite(if (logo != null) 0xFFFFFFFF.toInt() else e.color, e.letter, logo, line, t.incognito)
        else if (t.internal != null) island.setSite(0xFF2C2C2E.toInt(), "O", internalIcon(t.internal!!), line, false)
        else island.setSite(t.color, t.letter, t.favicon, line, t.incognito, t.art, t.host)
        suggestions.ink = island.ink; suggestions.soft = island.soft; suggestions.raised = island.raised
        suggestions.accent = island.accent; suggestions.onAccent = island.onAccent
        if (curSpaceTabs.size > 1) {
            val i = curSpaceTabs.indexOf(t).coerceAtLeast(0)
            fun col(x: Tab) = if (x.isHome) Prefs.searchEngine.color else if (x.color != 0) x.color else Palette.forHost(x.host)
            island.setNeighbours(col(curSpaceTabs[(i - 1 + curSpaceTabs.size) % curSpaceTabs.size]), col(curSpaceTabs[(i + 1) % curSpaceTabs.size]))
        } else island.setNeighbours(null, null)
        island.currentUrl = UrlUtil.display(t.url)
        island.setProgress(t.progress)
        refreshPinnedToolbar()
        updateMediaIsland()
        if (peekTab != null) updatePeek()
    }

    private fun wakeMediaView(w: WebView) {
        // Un-freeze Chromium if the window went GONE while paused/stalled so notification commands run immediately.
        w.onResume()
        w.resumeTimers()
        if (w.windowVisibility != View.VISIBLE) w.dispatchWindowVisibilityChanged(View.VISIBLE)
    }

    override fun onMediaAction(action: String) {
        val k = PageScripts.TOGGLE
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            mediaTab?.webView?.let { w ->
                wakeMediaView(w)
                val bgArg = if (action == "play") ",${!activityResumed}" else ""
                w.evaluateJavascript("window['${k}a']&&window['${k}a']('$action'$bgArg)", null)
            }
        }
    }

    override fun onMediaSeek(posMs: Long) {
        val k = PageScripts.TOGGLE
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            mediaTab?.webView?.let { w ->
                wakeMediaView(w)
                w.evaluateJavascript("window['${k}a']&&window['${k}a']('seekto',${posMs / 1000.0})", null)
            }
        }
    }

    private fun updateMediaIsland() {
        val m = mediaTab
        if (m == null || tabs.indexOf(m) < 0) {
            mediaNavStop?.let(main::removeCallbacks); mediaNavStop = null
            mediaTab = null; mediaPosMs = 0L; mediaDurMs = 0L; mediaRate = 1f
            island.setMedia(null, false, 0, "", null); MediaService.stop(this, owner = this); return
        }
        val title = (Kit.cleanTitle(mediaTitle) ?: mediaTitle).ifBlank { m.displayTitle }
        island.setMedia(title, mediaPlaying, m.color, m.letter, m.favicon, m.art)
        // a not-visible WebView's renderer is normally waived (frozen/throttled in the
        // background, which starves YouTube's segment fetches): keep the playing tab's
        // renderer important even while hidden, hand it back when playback stops
        m.webView?.let { w ->
            if (mediaPlaying && Prefs.mediaPopup)
                w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            else w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
        }
        // incognito stays off the lock screen; never let paused browser media steal a playing web app's notification
        if (Prefs.mediaPopup && !m.incognito) {
            if (mediaPlaying && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !Prefs.askedMediaNotifications) {
                Prefs.askedMediaNotifications = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERM_NOTIF)
            }
            if (mediaPlaying || !MediaService.isOwnedByOther(this)) {
                MediaService.update(
                    this, title, m.host?.removePrefix("www.") ?: "", mediaPlaying, m.art ?: m.favicon,
                    mediaPosMs, mediaDurMs, mediaRate,
                    owner = this,
                )
            }
        } else MediaService.stop(this, owner = this)
        if (Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode) {
            val r = if (m.videoW > 0 && m.videoH > 0) (m.videoW.toFloat() / m.videoH).coerceIn(1 / 2.39f, 2.39f) else 16f / 9f
            val ratio = if (r >= 1f) Rational((r * 1000).toInt(), 1000) else Rational(1000, (1000 / r).toInt())
            runCatching { setPictureInPictureParams(buildPipParams(ratio)) }
        }
    }

    // ---- site logos kept after a visit, so suggestions and history show them later
    private val iconDir by lazy { java.io.File(filesDir, "icons").apply { mkdirs() } }
    private val iconCache = HashMap<String, Bitmap?>()
    private val iconLoading = HashSet<String>()
    private val iconWaiters = HashMap<String, MutableList<() -> Unit>>()
    private fun iconKey(host: String) = host.removePrefix("www.").removePrefix("m.")
    private fun iconFile(host: String) = java.io.File(iconDir, iconKey(host).replace('/', '_') + ".png")
    private fun saveIcon(host: String, icon: Bitmap) {
        val key = iconKey(host)
        synchronized(iconCache) {
            val have = iconCache[key]
            if (have != null && have.width >= icon.width) return
            iconCache[key] = icon
        }
        runIo { runCatching { iconFile(key).outputStream().use { icon.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
    }
    private fun savedIcon(host: String, onReady: (() -> Unit)? = null): Bitmap? {
        val key = iconKey(host)
        if (key.isBlank()) return null
        val startLoad: Boolean
        synchronized(iconCache) {
            if (iconCache.containsKey(key)) return iconCache[key]
            if (onReady != null) iconWaiters.getOrPut(key) { ArrayList() }.add(onReady)
            startLoad = iconLoading.add(key)
        }
        if (startLoad) runIo {
            val bmp = runCatching { iconFile(key).takeIf { it.exists() }?.let { android.graphics.BitmapFactory.decodeFile(it.path) } }.getOrNull()
            val cbs = synchronized(iconCache) {
                iconCache.putIfAbsent(key, bmp)
                iconLoading.remove(key)
                iconWaiters.remove(key)
            }
            if (bmp != null && !cbs.isNullOrEmpty()) main.post { cbs.forEach { it() } }
        }
        return null
    }

    private fun navigate(input: String) {
        val url = UrlUtil.fromInput(input)
        island.rest()
        if (app.ember.browser.ext.ExtMeta.isUserScriptUrl(url)) {
            installExtensionUrl(url)
            return
        }
        val t = current ?: openTab(HOME_URL)
        load(t, url)
    }

    /** Quick actions for the current page, always in the same fixed order. */
    /** Switches in the menu's first row: they flip in place and the menu stays open. */
    private val menuSwitches = setOf("bookmark", "pin", "desktop", "reader", "lift")

    /** Every quick action that fits the current page, before the user's own choices ([Prefs.hiddenActions]). */
    private fun allActions(): List<Action> {
        val t = current
        val onPage = t != null && !t.isHome && t.internal == null
        val switches = buildList {
            if (onPage) {
                val marked = Db.isBookmarked(t!!.url)
                add(Action("bookmark", if (marked) "Saved" else "Bookmark", R.drawable.ic_star, on = marked))
                add(Action("pin", if (t.pinned) "Pinned" else "Pin tab", R.drawable.ic_pin, on = t.pinned))
                add(Action("desktop", "Desktop", R.drawable.ic_desktop, on = t.desktop))
                add(Action("reader", "Reader", R.drawable.ic_reader, on = t.reader))
            }
        }
        val rest = buildList {
            if (onPage) {
                add(Action("share", "Share", R.drawable.ic_share))
                add(Action("copy", "Copy link", R.drawable.ic_link))
                add(Action("find", "Find", R.drawable.ic_find))
                add(Action("translate", "Translate", R.drawable.ic_translate))
                add(Action("pdf", "Save PDF", R.drawable.ic_pdf))
                add(Action("shield", "Shield", if (Prefs.isAdblockDisabledFor(t!!.host)) R.drawable.ic_shield_off else R.drawable.ic_shield))
            }
            // Global position, so the toggle is offered on every tab, home included.
            val docked = Prefs.pillUp ?: Prefs.liftPage
            add(Action("lift", if (docked) "Pill down" else "Pill up", if (docked) R.drawable.ic_lift_down else R.drawable.ic_lift_up))
            if (onPage) {
                add(Action("reload", "Reload", R.drawable.ic_reload))
            }
            if (t?.webView?.canGoForward() == true) add(Action("forward", "Forward", R.drawable.ic_forward))
            if (onPage) add(Action("client", clientActionLabel(t), R.drawable.ic_phone))
            if (onPage && !t!!.incognito && t.pdfFile == null && t.pdfUri == null && WebApps.isInstallableUrl(t.url)) {
                add(Action("webapp", "Add to Home", R.drawable.ic_app))
            }
            if (t != null && !t.incognito && spaces.size >= 2) add(Action("space", "Move space", R.drawable.ic_tabs))
            add(Action("extensions", extActionLabel(t), R.drawable.ic_extensions))
            add(Action("newtab", "New tab", R.drawable.ic_plus))
            add(Action("incognito", "Incognito", R.drawable.ic_incognito))
            add(Action("bookmarks", "Bookmarks", R.drawable.ic_bookmark))
            add(Action("history", "History", R.drawable.ic_history))
            add(Action("downloads", "Downloads", R.drawable.ic_download))
            add(Action("passwords", "Passwords", R.drawable.ic_key))
            add(Action("settings", "Settings", R.drawable.ic_settings))
        }
        // fixed order: options never move, whatever was tapped or held before
        return switches + rest
    }

    private fun actions(): List<Action> {
        val hidden = Prefs.hiddenActions
        return allActions().filter { it.id !in hidden } + Action("edit", "Edit", R.drawable.ic_edit)
    }

    /** The text size the menu's stepper shows, or null where there's no page to size. */
    private fun menuZoom(): Int? = current?.takeIf { !it.isHome && it.internal == null }?.host?.let { Prefs.textZoomFor(it) }

    private fun buildMenuSpec(): app.ember.browser.ui.MenuSpec {
        val t = current
        val onPage = t != null && !t.isHome && t.internal == null
        val hidden = Prefs.hiddenActions
        if (!onPage) {
            // Home Quick Actions: symmetrical 2x4 grid, inverted priority (bottom row = thumb zone)
            val topRow = listOf(
                Action("downloads", "Downloads", R.drawable.ic_download),
                Action("passwords", "Passwords", R.drawable.ic_key),
                Action("extensions", extActionLabel(t), R.drawable.ic_extensions),
                Action("settings", "Settings", R.drawable.ic_settings),
            ).filter { it.id !in hidden }
            val bottomRow = listOf(
                Action("newtab", "New tab", R.drawable.ic_plus, longCmd = "incognito"),
                Action("incognito", "Incognito", R.drawable.ic_incognito),
                Action("bookmarks", "Bookmarks", R.drawable.ic_bookmark),
                Action("history", "History", R.drawable.ic_history),
            ).filter { it.id !in hidden }
            return app.ember.browser.ui.MenuSpec(
                title = "Quick actions",
                onPage = false,
                page1 = topRow + bottomRow,
            )
        }
        val tab = t!!
        val marked = Db.isBookmarked(tab.url)
        val shieldActive = !Prefs.isAdblockDisabledFor(tab.host)
        val page1 = listOf(
            Action("desktop", "Desktop", R.drawable.ic_desktop, on = tab.desktop),
            Action("reader", "Reader", R.drawable.ic_reader, on = tab.reader),
            Action("find", "Find", R.drawable.ic_find),
            Action("translate", "Translate", R.drawable.ic_translate),
            Action("downloads", "Downloads", R.drawable.ic_download),
            Action("history", "History", R.drawable.ic_history),
            Action("bookmarks", "Bookmarks", R.drawable.ic_bookmark, on = marked, longCmd = "bookmark"),
            Action("settings", "Settings", R.drawable.ic_settings),
        ).filter { it.id !in hidden }
        val page2 = buildList {
            val docked = Prefs.pillUp ?: Prefs.liftPage
            add(Action("lift", "Lift page", if (docked) R.drawable.ic_lift_up else R.drawable.ic_lift_down, on = docked))
            add(Action("pdf", "Save PDF", R.drawable.ic_pdf))
            add(Action("pin", if (tab.pinned) "Pinned" else "Pin tab", R.drawable.ic_pin, on = tab.pinned))
            add(Action("client", clientActionLabel(tab), R.drawable.ic_phone))
            if (!tab.incognito && tab.pdfFile == null && tab.pdfUri == null && WebApps.isInstallableUrl(tab.url)) {
                add(Action("webapp", "Add to Home", R.drawable.ic_app))
            }
            add(Action("extensions", extActionLabel(tab), R.drawable.ic_extensions))
            add(Action("passwords", "Passwords", R.drawable.ic_key))
            if (!tab.incognito && spaces.size >= 2) add(Action("space", "Move space", R.drawable.ic_tabs))
            if (tab.webView?.canGoForward() == true) add(Action("forward", "Forward", R.drawable.ic_forward))
        }.filter { it.id !in hidden }
        return app.ember.browser.ui.MenuSpec(
            title = tab.host?.removePrefix("www.") ?: "Quick actions",
            onPage = true,
            favicon = tab.favicon,
            secure = tab.url.startsWith("https://"),
            shieldActive = shieldActive,
            showShield = "shield" !in hidden,
            textZoom = menuZoom(),
            page1 = page1,
            page2 = page2,
            showReload = "reload" !in hidden,
            showShareCopy = "share" !in hidden,
            showNewTab = "newtab" !in hidden,
        )
    }

    /** Edit: tick what the menu shows. */
    private fun editMenu() {
        val hidden = Prefs.hiddenActions.toMutableSet()
        val s = Sheet(this, "Your menu", "Hold the pill to open it")
        val names = linkedMapOf(
            "desktop" to "Desktop site", "reader" to "Reader", "find" to "Find on page",
            "translate" to "Translate", "downloads" to "Downloads", "history" to "History",
            "bookmarks" to "Bookmarks (hold: save)", "settings" to "Settings",
            "pdf" to "Save as PDF", "pin" to "Pin tab", "client" to "User client",
            "webapp" to "Add to Home", "extensions" to "Extensions", "passwords" to "Passwords", "space" to "Move space",
            "shield" to "Shield", "reload" to "Reload", "share" to "Share / Copy", "lift" to "Lift page above pill",
            "newtab" to "New tab", "incognito" to "Incognito tab", "forward" to "Forward",
        )
        names.forEach { (id, label) -> s.check(label, id !in hidden) { on -> if (on) hidden -= id else hidden += id; Prefs.hiddenActions = hidden.toSet() } }
        s.buttons(null, "Done") { }
        s.show()
    }

    private fun commands(): List<Pair<String, String>> = actions().map { it.id to it.label } + ("pill" to "Customize pill")

    /**
     * Kyant0 backdrop: PixelCopy the page strip just above the island row and
     * map it under the pill. The strip above (not the pill's own rect) keeps
     * the pill out of its own backdrop — no feedback, no flicker. The pill
     * blur is light (5dp at the default) so the UI behind stays visible; the
     * sample is kept at 0.5 scale: cheap enough to recapture live on scroll,
     * and the light blur hides the rest.
     * PixelCopy is
     * required: a hardware-accelerated WebView drawn into a software canvas
     * comes back blank.
     */
    override fun islandBackdrop(island: Island, cb: (app.ember.browser.ui.KyantGlass.Sample?) -> Unit) {
        val t = current
        val decor = window?.decorView
        if (t == null || t.incognito || webContainer.alpha < 1f || decor == null ||
            island.width == 0 || island.height == 0) { cb(null); return }
        val dLoc = IntArray(2); decor.getLocationOnScreen(dLoc)
        val islLoc = IntArray(2); island.getLocationOnScreen(islLoc)
        // Headroom for the pill growing back from reading-mini on scroll
        // up: capture the full decor width (the card widens both ways from
        // centre) and a strip taller than the island, mapped so the part
        // just above the island still lands under the pill and the extra
        // rows sit above it. Without this a capture taken at mini size no
        // longer covered the expanded card when it landed, so the bleed
        // froze on scroll up while scroll down (shrink) stayed live.
        val head = dp(18)
        val rectH = island.height + head
        var y = islLoc[1] - dLoc[1] - rectH
        if (y < 0) y = islLoc[1] - dLoc[1] + island.height  // no room above: strip below
        // Only the island's own extent (plus sideways growth headroom for
        // the pill expanding back from reading-mini), not the full decor
        // width: at scroll cadence the extra columns were PixelCopy +
        // downscale work for pixels no surface ever crops. A crop that
        // still outgrows the strip clamps (see Sample.region) and the
        // settle capture lands exact.
        val headX = dp(48)
        val x0 = (islLoc[0] - dLoc[0] - headX).coerceAtLeast(0)
        val x1 = (islLoc[0] - dLoc[0] + island.width + headX).coerceAtMost(decor.width)
        val rect = Rect(x0, y, x1, y + rectH)
        if (!rect.intersect(0, 0, decor.width, decor.height) ||
            rect.height() < island.height) { cb(null); return }
        app.ember.browser.ui.KyantGlass.captureWindow(
            window, rect, 0.5f, dLoc[0] + rect.left, islLoc[1] - head, main, cb)
    }

    override fun islandOpenActions() {
        island.openActions(buildMenuSpec())
    }

    override fun islandFaceChanged(face: Face) {
        if (::island.isInitialized && Prefs.choice("align", "Center") != "Center") island.post { applyInsets(insetTop, insetBottom, insetNav) }
        val dim = face.big && face != Face.FIND
        if (dim) {
            // Reopening mid fade-out: drop the old end action, or it hid the
            // scrim again under the open menu (dim flicker).
            scrim.visibility = View.VISIBLE
            // Glass dim is 20% at the default: the scrim colour is 40%
            // black, so view alpha 0.5 lands the dim on 20% (slider moves
            // it around that). Other themes keep the upstream full scrim.
            val scrimAlpha = if (app.ember.browser.ui.Palette.glass)
                app.ember.browser.ui.KyantGlass.dimAmount(app.ember.browser.ui.Palette.clarity) / 0.4f else 1f
            scrim.animate().withEndAction(null).alpha(scrimAlpha).setDuration(200).start()
        } else if (scrim.visibility == View.VISIBLE) {
            scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        }
        if (face == Face.ADDRESS) suggestions.commands = commands()
        blurPage(dim)
        updateLift()
    }

    /** One UI blurs what's behind an open panel. Android 12+ only; older phones just dim. */
    private var blurred = false
    private var blurT = 0f
    private var blurAnim: android.animation.ValueAnimator? = null
    private fun blurPage(on: Boolean) {
        if (Build.VERSION.SDK_INT < 31 || on == blurred) return
        blurred = on
        // One animator at a time, from the current radius: rapid open/close
        // used to leave two animators fighting over the effect (blur pulse).
        blurAnim?.cancel()
        blurAnim = android.animation.ValueAnimator.ofFloat(blurT, if (on) 1f else 0f).apply {
            // Glass: the page blur must be hard before the menu has grown,
            // and must stay hard until the collapse is nearly done — the
            // old symmetric ramp left page text readable around the menu
            // for the first/last part of every expand/collapse. Other
            // themes keep the upstream timing.
            duration = if (Palette.glass) (if (on) 90 else 180) else (if (on) 260 else 180)
            startDelay = if (Palette.glass && !on) 240 else 0
            addUpdateListener {
                blurT = it.animatedValue as Float
                // Glass: black blur at the recipe radius (24dp at the
                // default), page around the menu smoked black, not frost.
                val r = dp(if (Palette.glass) app.ember.browser.ui.KyantGlass.blurDp(Palette.clarity) else 22f) * blurT
                webContainer.setRenderEffect(when {
                    r < 0.5f -> null
                    Palette.glass -> app.ember.browser.ui.KyantGlass.blackBlurEffect(r, Palette.clarity)
                    else -> android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.CLAMP)
                })
            }
            start()
        }
    }

    /** The pill's arrows. Back does what the edge swipe does for a page: previous page, else the tab
     *  that opened this one, else home. */
    override fun islandNav(dir: Int) {
        val t = current ?: return
        val w = t.webView
        if (dir > 0) { if (w?.canGoForward() == true) { t.jump = true; w.goForward() }; return }
        back(t)
    }

    /** Back: previous page, else the app that sent the link, else the tab that opened this one,
     *  else home, else leave Orion. Returns false when there was nowhere left to go. */
    private fun back(t: Tab): Boolean {
        val w = t.webView
        when {
            t.internal != null || t.pdfFile != null || t.pdfUri != null -> closeTab(t)
            w != null && w.canGoBack() && !(t.isHome && t.backedHome) -> { t.jump = true; t.backAt = SystemClock.uptimeMillis(); w.goBack() }
            t.fromApp -> { closeTab(t); moveTaskToBack(true) }
            t.parentId != null && tabs.any { it.id == t.parentId } -> closeTab(t)
            !t.isHome -> { load(t, HOME_URL); t.backedHome = true }
            else -> return false
        }
        return true
    }

    private fun updateNav() {
        val t = current ?: return
        island.setNav(!t.isHome, t.webView?.canGoForward() == true)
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
            if (q.isEmpty()) return
            commands().firstOrNull { it.first.startsWith(q) || it.second.lowercase().contains(q) }?.let { islandCommand(it.first) }
            return
        }
        navigate(s)
    }

    override fun islandPageHistory(dir: Int) {
        val tab = current ?: return
        val web = tab.webView
        if (web == null || !web.canGoBackOrForward(dir)) {
            island.flash(if (dir < 0) "No previous page" else "No next page")
            return
        }
        tab.jump = true
        web.goBackOrForward(dir)
    }

    override fun islandSwipeTab(dir: Int) {
        val list = spaceTabs(activeSpaceId)
        if (list.size < 2) { island.flash(if (dir > 0) "No more tabs →" else "← No more tabs"); return }
        val i = list.indexOf(current).coerceAtLeast(0)
        val n = (i + dir + list.size) % list.size
        val target = list[n]
        if (!Prefs.flag("motion") || !Prefs.flag("tabMotion")) { select(target); return }
        // the page slides with the gesture
        val w = webContainer.width.toFloat()
        webContainer.animate().translationX(-dir * w * 0.12f).alpha(0f).setDuration(120).withEndAction {
            select(target)
            webContainer.translationX = dir * w * 0.12f
            webContainer.animate().translationX(0f).alpha(1f).setDuration(180).start()
        }.start()
    }

    override fun islandSwipeDown() {
        val t = current
        if (t == null || t.isHome || t.internal != null || !t.url.startsWith("http")) { island.openAddress(""); return }
        val list = Prefs.readLater
        if (list.any { it.first == t.url }) { island.flash("✓ Already saved for later"); return }
        Prefs.readLater = listOf(t.url to (pillTitle(t.title) ?: t.displayTitle)) + list
        Haptics.confirm(island)
        fileAway(t) { page -> if (page != null) island.flashSaved(page, Prefs.readLater.size) else island.flash("✓ Saved for later") }
    }

    /**
     * Saving a page for later: a copy of it lifts off as a card (corners rounding, leaning back),
     * then drops into the pill, which gives a small bump as it lands.
     */
    private fun fileAway(t: Tab, done: (Bitmap?) -> Unit) {
        val w = t.webView
        if (w == null || w.width == 0) { done(null); return }
        val k = 0.5f
        val bmp = runCatching {
            Bitmap.createBitmap((w.width * k).toInt(), (w.height * k).toInt(), Bitmap.Config.RGB_565).also { b ->
                val c = Canvas(b); c.scale(k, k); c.translate(-w.scrollX.toFloat(), -w.scrollY.toFloat()); w.draw(c)
            }
        }.getOrNull() ?: run { done(null); return }
        val at = IntArray(2); w.getLocationInWindow(at)
        val rt = IntArray(2); root.getLocationInWindow(rt)
        var radius = 0f
        val card = android.widget.ImageView(this).apply {
            setImageBitmap(bmp); scaleType = android.widget.ImageView.ScaleType.FIT_XY
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, radius)
            }
            clipToOutline = true
            elevation = dp(16).toFloat()
            translationX = (at[0] - rt[0]).toFloat(); translationY = (at[1] - rt[1]).toFloat()
            cameraDistance = dp(3000).toFloat()
        }
        root.addView(card, root.indexOfChild(island), FrameLayout.LayoutParams(w.width, w.height))
        val il = IntArray(2); island.getLocationInWindow(il)
        val y0 = card.translationY
        val drop = (il[1] - rt[1] + island.height / 2f) - (y0 + w.height / 2f)
        val ease = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)
        val fall = android.view.animation.PathInterpolator(0.55f, 0f, 0.75f, 0.6f)
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 620
            addUpdateListener {
                val f = it.animatedValue as Float
                // 0 → 0.35: lift off as a card;  0.35 → 1: drop into the pill
                val lift = ease.getInterpolation((f / 0.35f).coerceAtMost(1f))
                val fallF = fall.getInterpolation(((f - 0.35f) / 0.65f).coerceIn(0f, 1f))
                val sc = (1f - 0.24f * lift) * (1f - 0.9f * fallF)
                card.scaleX = sc; card.scaleY = sc
                card.rotationX = 9f * lift * (1f - fallF)
                card.translationY = y0 - dp(18) * lift * (1f - fallF) + drop * fallF
                card.alpha = 1f - ((fallF - 0.7f) / 0.3f).coerceIn(0f, 1f)
                radius = dp(30) * lift / sc.coerceAtLeast(0.1f)
                card.invalidateOutline()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    root.removeView(card)
                    Haptics.tick(island)
                    island.scaleX = 1.06f; island.scaleY = 0.92f
                    island.spring(Spring.SCALE_X, 1f, 500f, 0.4f); island.spring(Spring.SCALE_Y, 1f, 500f, 0.4f)
                    done(bmp)
                }
            })
            start()
        }
    }

    override fun islandCanSpaceFan(): Boolean = peek == null && !wallet.showing

    override fun islandSpaceFanStart(fingerRawX: Float, fingerRawY: Float): Boolean {
        if (peek != null || wallet.showing) return false
        val t = current
        val mode = SpaceFanMath.fanModeFor(
            isHome = t?.isHome == true,
            isInternal = t?.internal != null,
            incognito = t?.incognito == true,
        )
        spaceFan.show(spaces, activeSpaceId, mode, island.card, fingerRawX, fingerRawY)
        return true
    }

    override fun islandSpaceFanMove(rawX: Float, rawY: Float) {
        spaceFan.updateTouch(rawX, rawY)
    }

    override fun islandSpaceFanEnd(rawX: Float, rawY: Float, cancelled: Boolean) {
        val (action, target) = spaceFan.finish(rawX, rawY, cancelled)
        when (action) {
            SpaceFanMath.FanAction.MOVE -> {
                val t = current
                if (target != null && t != null && !t.incognito && !t.isHome && t.internal == null) {
                    moveTabToSpace(t, target)
                }
            }
            SpaceFanMath.FanAction.SWITCH -> {
                if (target != null) switchToSpace(target)
            }
            SpaceFanMath.FanAction.CREATE_SPACE -> openCreateSpaceSheet()
            SpaceFanMath.FanAction.OPEN_WALLET -> islandOpenTabs()
            SpaceFanMath.FanAction.CANCEL -> {}
        }
    }

    private fun switchToSpace(target: Space) {
        if (activeSpaceId == target.id) return
        activeSpaceId = target.id
        Prefs.activeSpaceId = activeSpaceId
        val dest = spaceTabs(activeSpaceId).maxByOrNull { it.lastUsed }
            ?: openTab(HOME_URL, parent = null, spaceId = activeSpaceId, select = false)
        select(dest)
        island.flash("Switched to ${target.name}")
    }

    override fun islandOpenTabs() {
        current?.let { captureThumb(it) }
        island.rest()
        Kit.lightBars(this, Palette.walletLight)
        if (spaceTabs(activeSpaceId).isEmpty()) {
            openTab(HOME_URL, parent = null, spaceId = activeSpaceId, select = false, load = false, lazy = true)
        }
        val spTabs = spaceTabs(activeSpaceId)
        val selId = current?.takeIf { it.spaceId == activeSpaceId }?.id ?: spTabs.lastOrNull()?.id ?: -1L
        wallet.show(
            list = spTabs.map { cardInfo(it) },
            current = selId,
            savedPages = (if (current?.incognito == true) emptyList<Pair<String, String>>() else Prefs.readLater).map { (u, title) ->
                val h = Uri.parse(u).host?.removePrefix("www.") ?: u
                app.ember.browser.ui.SavedInfo(u, title, h, savedIcon(h), Palette.forHost(h))
            },
            spaceChips = spaceChipInfos(),
            activeSpace = activeSpaceId,
        )
    }

    override fun islandMediaToggle() {
        val m = mediaTab ?: return
        val k = PageScripts.TOGGLE
        val bg = m !== current || !activityResumed
        m.webView?.let { w ->
            wakeMediaView(w)
            w.evaluateJavascript("window['$k']&&window['$k']($bg)", null)
        }
    }

    override fun islandMediaTap() {
        val m = mediaTab
        if (m != null && m !== current) {
            if (activeSpaceId != m.spaceId) {
                activeSpaceId = m.spaceId
                Prefs.activeSpaceId = activeSpaceId
            }
            select(m)
        } else island.openAddress(null)
    }

    override fun islandDownloadTap() {
        if (downloads.isActive) openInternal("downloads")
        else downloads.openLast()
    }

    override fun islandCommand(id: String) {
        val t = current
        if (id == "pill") {
            app.ember.browser.ui.navigationSettings(this) {}
            return
        }
        if (id.startsWith("engine:")) {
            runCatching { SearchEngine.valueOf(id.removePrefix("engine:")) }.getOrNull()?.let { Prefs.searchEngine = it }
            updateIsland()
            island.setCommands(emptyList())
            islandAddressChanged(island.addressInput.text.toString())
            return
        }
        when (id) {
            "shield" -> { openShield(); return }
            "find" -> { island.openFind(); return }
            "copy_inline" -> {
                t?.let {
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("link", UrlUtil.clean(it.url)))
                }
                return
            }
        }
        if (id in menuSwitches) {
            // a switch flips where it is; the menu stays open and shows the new state
            when (id) {
                "bookmark" -> t?.let { if (Db.isBookmarked(it.url)) Db.removeBookmark(it.url) else Db.addBookmark(it.url, it.displayTitle) }
                "pin" -> t?.let { togglePin(it) }
                "desktop" -> t?.let {
                    val next = !it.desktop
                    it.host?.let { h ->
                        Prefs.setDesktopFor(h, next)
                        if (!next) {
                            val siteClient = UserClient.Preset.fromId(Prefs.userClientFor(h))
                            if (siteClient.isDesktop) Prefs.setUserClientFor(h, null)
                            // Global client is a desktop preset and this site has no
                            // override: clearing the desktop flag alone changed
                            // nothing (resolve still gave a desktop UA, tile stayed
                            // on). Pin this site to the mobile client instead;
                            // toggling Desktop back on resolves it to desktop again.
                            else if (Prefs.userClientFor(h) == null &&
                                UserClient.Preset.fromId(Prefs.userClientId).isDesktop)
                                Prefs.setUserClientFor(h, UserClient.Preset.DEFAULT.id)
                        }
                    }
                    applyDesktop(it, next)
                    val curUrl = it.webView?.url ?: it.url
                    val desktopUrl = if (next) desktopUrlFor(curUrl) else curUrl
                    if (desktopUrl != curUrl) it.webView?.loadUrl(desktopUrl) else it.webView?.reload()
                }
                "reader" -> t?.let { toggleReader(it) }
                "lift" -> {
                    val on = !(Prefs.pillUp ?: Prefs.liftPage)
                    Prefs.pillUp = on
                    Prefs.liftPage = on
                    updateLift()
                }
            }
            island.refreshActions(buildMenuSpec())
            return
        }
        island.rest()
        when (id) {
            "copy" -> t?.let { copy(it.url) }
            "share" -> t?.let { share(it.url, it.title) }
            "lift" -> {
                val on = !(Prefs.pillUp ?: Prefs.liftPage)
                Prefs.pillUp = on
                Prefs.liftPage = on
                updateLift()
                island.flash(if (on) "⤒ Pill up on all tabs" else "⤓ Pill down on all tabs")
            }
            "reload" -> t?.webView?.reload()
            "translate" -> t?.let { translate(it) }
            "pdf" -> t?.let { savePdf(it) }
            "passwords" -> Passwords.sheet(this)
            "edit" -> editMenu()
            "forward" -> { t?.jump = true; t?.webView?.goForward() }
            "newtab" -> newTab(false)
            "incognito" -> newTab(true)
            "scan" -> com.google.zxing.integration.android.IntentIntegrator(this).setPrompt("Point at a QR code").setBeepEnabled(false)
                .setOrientationLocked(false).initiateScan()
            "plusmenu" -> Sheet(this, "New", null)
                .option("Incognito tab", "Nothing is saved", R.drawable.ic_incognito) { newTab(true) }
                .option("Scan a QR code", "Opens the link it holds", R.drawable.ic_camera) {
                    com.google.zxing.integration.android.IntentIntegrator(this).setPrompt("Point at a QR code").setBeepEnabled(false)
                        .setOrientationLocked(false).initiateScan()
                }
                .show()
            "bookmarks", "history", "downloads", "settings" -> openInternal(id)
            "webapp" -> t?.takeIf { !it.incognito && WebApps.isInstallableUrl(it.url) }?.let { promptAddToHomeScreen(it) }
            "space" -> t?.takeIf { !it.incognito && spaces.size >= 2 }?.let { openMoveTabToSpaceSheet(it) }
            "client" -> t?.let { tab ->
                val curUrl = tab.webView?.url ?: tab.url
                UserClient.openPickerSheet(this, tab.host) { _, chosen ->
                    val wantDesktop = tab.desktop || Prefs.isDesktopFor(tab.host)
                    applyDesktop(tab, wantDesktop, tab.host)
                    val targetUrl = if (wantDesktop) desktopUrlFor(curUrl) else curUrl
                    if (targetUrl != curUrl) tab.webView?.loadUrl(targetUrl) else tab.webView?.reload()
                    updateIsland()
                }
            }
            "extensions" -> app.ember.browser.ui.ExtUi.openTabSheet(
                act = this,
                tab = t,
                tabs = tabs,
                onImportClick = { runCatching { @Suppress("DEPRECATION") startActivityForResult(app.ember.browser.ui.ExtUi.buildImportIntent(), REQ_EXT_IMPORT) } },
                onOpenStore = { site -> openExtStore(siteHost = site) },
                onChanged = { extId -> onExtensionsChanged(extId, fromSettings = false) },
                onOpenPopup = { ext ->
                    // Menu tap on an action extension is an action click;
                    // options-only extensions keep opening their options.
                    openExtPopup(ext, actionTap = ext.webExt?.action != null)
                },
            )

        }
    }

    private fun extActionLabel(t: Tab?): String {
        val n = if (t != null) app.ember.browser.ext.Extensions.menuCommands(t.id).size else 0
        return if (n > 0) "Extensions ($n)" else "Extensions"
    }

    private fun clientActionLabel(t: Tab?): String {
        val id = t?.host?.let { Prefs.userClientFor(it) } ?: Prefs.userClientId
        val p = UserClient.Preset.fromId(id)
        return if (p == UserClient.Preset.DEFAULT) "User client" else p.shortLabel
    }

    fun openTabsSnapshot(): List<Tab> = tabs.toList()

    private var pendingStoreQuery: String? = null
    private var pendingStoreSite: String? = null

    fun openExtStore(siteHost: String? = null, query: String? = null) {
        val existing = tabs.firstOrNull { it.internal == "extensions" }
        if (existing != null) {
            (existing.screen as? app.ember.browser.ui.ExtStoreScreen)?.applyQuery(query, siteHost)
            if (wallet.showing) wallet.dismiss { select(existing) } else select(existing)
            return
        }
        pendingStoreQuery = query
        pendingStoreSite = siteHost
        openInternal("extensions")
    }

    fun installExtensionFromStore(
        url: String,
        isPackage: Boolean = app.ember.browser.ext.WebExtPkg.isPackageName(url),
        storeId: String? = null,
    ) {
        if (isPackage) {
            installExtensionPackageUrl(url, storeId = storeId)
        } else {
            installExtensionUrl(url)
        }
    }

    /** Pinned-to-toolbar icons beside the pill. Only running extensions show:
     *  master switch OFF, a disabled extension, or an incognito tab the
     *  extension is not allowed in hides its icon instead of lying. */
    private fun pinnedExts(): List<app.ember.browser.ext.Extensions.LoadedExt> {
        val incog = current?.incognito == true
        return app.ember.browser.ext.Extensions.list().filter { ext ->
            app.ember.browser.ext.Extensions.config(ext.row.id).pinned &&
                app.ember.browser.ext.Extensions.running(ext) &&
                (!incog || ext.row.incognito)
        }
    }

    // Badge ticks arrive per blocked request while a feed loads under the
    // scroll; refreshing the toolbar for each one put extension-list, icon
    // stat and pin-row work on the main thread in the middle of the scroll.
    // Coalesce to one trailing refresh — the count still lands, 200ms late.
    private var pinRefreshPosted = false
    private val pinRefreshLater = Runnable {
        pinRefreshPosted = false
        refreshPinnedToolbar()
    }

    private fun refreshPinnedToolbarCoalesced() {
        if (pinRefreshPosted) return
        pinRefreshPosted = true
        main.postDelayed(pinRefreshLater, 200L)
    }

    private fun refreshPinnedToolbar() {
        if (!::island.isInitialized) return
        ScrollDiag.badgeRefresh()
        val tabId = current?.id ?: -1L
        island.setPinnedExts(pinnedExts().map { ext ->
            app.ember.browser.ui.PinnedExtItem(
                id = ext.row.id,
                title = app.ember.browser.ext.Extensions.actionTitle(ext.row.id, ext.row.name, tabId),
                icon = app.ember.browser.ext.Extensions.actionIconBitmap(ext, tabId),
                badge = app.ember.browser.ext.Extensions.actionBadge(ext.row.id, tabId),
                badgeColor = app.ember.browser.ext.Extensions.actionBadgeColor(ext.row.id, tabId),
                enabled = app.ember.browser.ext.Extensions.actionEnabled(ext.row.id, tabId),
            )
        })
    }

    override fun islandPinnedExtTap(id: String) {
        val ext = app.ember.browser.ext.Extensions.byIdSnapshot(id) ?: return
        if (!app.ember.browser.ext.Extensions.running(ext)) { refreshPinnedToolbar(); return }
        if (ext.kind == "webext") openExtPopup(ext, actionTap = true)
        else app.ember.browser.ui.ExtUi.openDetailSheet(this, ext, tabs, current?.host) { extId ->
            onExtensionsChanged(extId, fromSettings = false)
        }
    }

    override fun islandPinnedExtOverflow() {
        val tabId = current?.id ?: -1L
        val sheet = Sheet(this, "Pinned extensions", null)
        for (ext in pinnedExts()) {
            val badge = app.ember.browser.ext.Extensions.actionBadge(ext.row.id, tabId)
                .takeIf(String::isNotBlank)?.let { " [$it]" } ?: ""
            val title = app.ember.browser.ext.Extensions.actionTitle(ext.row.id, ext.row.name, tabId)
            sheet.option("$title$badge", ext.row.name.takeIf { it != title }, R.drawable.ic_extensions) {
                islandPinnedExtTap(ext.row.id)
            }
        }
        sheet.show()
    }

    fun onExtensionsChanged(reloadExtId: String?, fromSettings: Boolean) {
        refreshPinnedToolbar()
        // Master/Enabled OFF must close a live extension popup too, not
        // just cut its RPC: its page JS/download listener would live on.
        peekExtId?.let { id ->
            val ext = app.ember.browser.ext.Extensions.byIdSnapshot(id)
            if (ext == null || !app.ember.browser.ext.Extensions.running(ext)) peek?.leave(0)
        }
        app.ember.browser.ext.Extensions.refresh(tabs + listOfNotNull(peekTab), docStartScripts)
        tabs.forEach { (it.screen as? app.ember.browser.ui.ExtStoreScreen)?.refreshUi() }
        if (reloadExtId == null || !app.ember.browser.ext.Extensions.affectsOpenTabs(tabs, reloadExtId)) return
        val cur = current
        if (!fromSettings && cur != null && app.ember.browser.ext.Extensions.affectsOpenTabs(listOf(cur), reloadExtId)) {
            island.ask("↻", "Reload this page?", "To apply your extension change", "Later", "Reload", timeoutMs = 5000) {
                if (it) cur.webView?.reload()
            }
        } else {
            island.flash("↻ Reload affected tab(s) to apply")
        }
    }

    private fun installExtensionUrl(url: String) {
        island.flash("🧩 Checking script…")
        app.ember.browser.ui.ExtUi.installFromUrl(
            act = this, io = io, main = main, url = url,
            onError = { app.ember.browser.ui.ExtUi.showErrorSheet(this, "Couldn't install extension", it) },
            onInstalled = { ext ->
                island.flash("Installed ${ext.row.name}")
                onExtensionsChanged(ext.row.id, fromSettings = false)
            },
        )
    }

    private fun installExtensionPackageUrl(url: String, storeId: String? = null) {
        island.flash("🧩 Checking extension…")
        app.ember.browser.ui.ExtUi.installPackageFromUrl(
            act = this, io = io, main = main, url = url, storeId = storeId,
            onError = { app.ember.browser.ui.ExtUi.showErrorSheet(this, "Couldn't install extension", it) },
            onInstalled = { ext ->
                island.flash("Installed ${ext.row.name}")
                onExtensionsChanged(ext.row.id, fromSettings = false)
            },
        )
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
        val total = compact(Prefs.totalBlocked + sessionBlocked.get())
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
        refreshScriptlets()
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
    override fun askDownload(name: String, onCancel: () -> Unit, go: () -> Unit) =
        island.ask("⬇", name, "Download this file?", "Cancel", "Download") { if (it) go() else onCancel() }

    override fun askDownloadMethod(name: String, go: (external: Boolean) -> Unit) {
        val def = Downloads.appLabel(this, app.ember.browser.data.Prefs.downloadApp)
        Sheet(this, name, "Download this file?")
            .option("In app", "Fast parallel downloading inside ORION", R.drawable.ic_download) { go(false) }
            .option("External app",
                if (def != null) "Hand the link to $def" else "Hand the link to a download app (ADM, 1DM…)",
                R.drawable.ic_external) { go(true) }
            .show()
    }

    override fun askCookieDownload(name: String, go: (external: Boolean) -> Unit) {
        val def = Downloads.appLabel(this, app.ember.browser.data.Prefs.downloadApp)
        Sheet(this, name, "This site uses cookies, which an external app can't use — the file may come back as a login page.")
            .option("In app", "Fast parallel downloading inside ORION, cookies work", R.drawable.ic_download) { go(false) }
            .option("External app anyway",
                if (def != null) "Hand the link to $def without cookies" else "Hand the link to a download app without cookies",
                R.drawable.ic_external) { go(true) }
            .show()
    }

    override fun say(text: String) = island.flash(text)

    override fun downloadState(name: String?, progress: Float, sub: String, done: Boolean) {
        island.setDownload(name, progress, sub, done)
        if (done) {
            Haptics.confirm(island)
            // once the fill has had its moment, the pill offers to open the file
            main.postDelayed({
                island.ask("✓", name ?: "Download", "Downloaded · open it now?", "Later", "Open", timeoutMs = 8000) { ok -> if (ok) downloads.openLast() }
            }, 900)
        }
    }

    // =================================================================== wallet

    private fun cardInfo(t: Tab) = if (t.internal != null) CardInfo(
        t.id, INTERNAL_PAGES[t.internal] ?: "ORION", "ORION", Kit.sky()[1], "O", internalIcon(t.internal!!), t.thumb, false,
        pinned = t.pinned,
    ) else CardInfo(
        t.id, if (t.isHome) "New tab" else pillTitle(t.title) ?: (t.host?.removePrefix("www.") ?: t.displayTitle), if (t.isHome) (if (t.incognito) "Nothing is saved" else "Home") else (t.host?.removePrefix("www.") ?: t.url),
        if (t.isHome) Palette.ACCENT else (if (t.color != 0) t.color else Palette.forHost(t.host)),
        if (t.isHome) "✦" else t.letter, if (t.isHome) null else t.favicon, if (t.isHome) null else t.thumb, t.incognito,
        playing = t === mediaTab && mediaPlaying, home = t.isHome,
        thumbKey = t.key.takeIf { t.thumb == null && !t.isHome && !t.incognito && Thumbs.has(this, it) },
        pinned = t.pinned,
    )

    override fun walletPick(id: Long) {
        tabs.firstOrNull { it.id == id }?.let { t ->
            if (activeSpaceId != t.spaceId) {
                activeSpaceId = t.spaceId
                Prefs.activeSpaceId = activeSpaceId
            }
            select(t)
        }
    }
    override fun walletClose(id: Long) {
        tabs.firstOrNull { it.id == id }?.let { closeTab(it) }
        if (wallet.showing) wallet.updateSpaceChips(spaceChipInfos(), activeSpaceId)
        updateIsland()
    }
    override fun walletPin(id: Long) { tabs.firstOrNull { it.id == id }?.let { togglePin(it) } }
    override fun walletSelectSpace(id: String) {
        val nextId = Spaces.resolveSpaceId(id, spaces)
        if (activeSpaceId == nextId) return
        activeSpaceId = nextId
        Prefs.activeSpaceId = activeSpaceId
        if (spaceTabs(activeSpaceId).isEmpty()) {
            openTab(HOME_URL, parent = null, spaceId = activeSpaceId, select = false, load = false, lazy = true)
        }
        // Leave `current` untouched so walletDismissed()/walletPick() calls select() and detaches the old WebView.
        refreshWalletSpaceDeck()
    }
    override fun walletAddSpace() { openCreateSpaceSheet() }
    override fun walletEditSpace(id: String) { openEditSpaceSheet(spaceById(id)) }
    override fun walletManageSpaces() { openManageSpacesSheet() }
    private fun refreshWalletSpaceDeck() {
        if (!wallet.showing) return
        val spTabs = spaceTabs(activeSpaceId)
        val selId = current?.takeIf { it.spaceId == activeSpaceId }?.id
            ?: spTabs.maxByOrNull { it.lastUsed }?.id ?: -1L
        wallet.setTabs(spTabs.map { cardInfo(it) }, selId, spaceChipInfos(), activeSpaceId)
    }
    override fun walletCloseAll(spaceId: String) {
        val targetSpace = Spaces.resolveSpaceId(spaceId, spaces)
        val gone = Spaces.unpinnedInSpace(tabs, targetSpace, { it.spaceId }, { it.pinned })
        if (gone.isEmpty()) { wallet.dismiss(); return }
        val was = current
        val kept = tabs.count { it.spaceId == targetSpace } - gone.size
        wallet.dismiss {
            gone.forEach { closeTab(it, keepThumb = true, selectNext = false) } // keeps other Spaces untouched
            val remainingInSpace = spaceTabs(targetSpace)
            if (remainingInSpace.isEmpty()) {
                if (activeSpaceId == targetSpace) {
                    current = null
                    openTab(HOME_URL, parent = null, spaceId = targetSpace)
                } else {
                    openTab(HOME_URL, parent = null, spaceId = targetSpace, select = false, load = false, lazy = true)
                }
            } else if (current !in tabs) {
                current = null
                select(spaceTabs(activeSpaceId).lastOrNull() ?: remainingInSpace.last())
            } else {
                updateIsland()
            }
            saveTabs()
            val fresh = current
            island.ask("🗑", "Closed ${gone.size} tabs", if (kept > 0) "Pinned tabs stay" else "Every tab in this space is gone", "OK", "Undo", timeoutMs = 7000) { undo ->
                if (!undo) { gone.forEach { Thumbs.delete(this, it.key) }; return@ask }
                // incognito tabs stay closed: their data is already wiped
                val back = gone.filter { !it.incognito }.map { o ->
                    Tab(TabIds.next(), o.url, o.title, spaceId = Spaces.resolveSpaceId(o.spaceId, spaces)).apply {
                        color = o.color; key = o.key; lastUsed = o.lastUsed; favicon = o.favicon
                    }
                }
                if (back.isEmpty()) return@ask
                val insertAt = tabs.indexOfLast { it.spaceId == targetSpace && it.pinned }.let { if (it >= 0) it + 1 else tabs.size }
                tabs.addAll(insertAt, back)
                island.rest()
                // you were on a pinned tab (it never closed): stay there
                select(was?.takeIf { it in tabs } ?: back.firstOrNull { it.key == was?.key } ?: back.last())
                fresh?.takeIf { it.isHome && it in tabs && it.spaceId == targetSpace }?.let { closeTab(it) }
                saveTabs()
                island.flash("✓ Tabs are back")
            }
        }
    }
    override fun walletOpenSaved(url: String) {
        walletRemoveSaved(url)   // read: off the list, as from the home widget
        wallet.dismiss { openTab(url, parent = null) }
    }
    override fun walletRemoveSaved(url: String) { Prefs.readLater = Prefs.readLater.filter { it.first != url } }
    override fun walletShortcut(command: String) {
        wallet.dismiss { islandCommand(command) }
    }

    override fun walletMore(saved: Boolean, openSaved: () -> Unit) {
        val menu = Sheet(this, "Tab actions")
        if (saved) menu.option("Saved pages", icon = R.drawable.ic_bookmark) { openSaved() }
        menu.option("Manage Spaces", icon = R.drawable.ic_tabs) { walletManageSpaces() }
        menu.option("Quick Actions", icon = R.drawable.ic_more) { wallet.dismiss { islandOpenActions() } }
        menu.option("Done") { wallet.dismiss() }
        menu.show()
    }

    override fun walletNew(incognito: Boolean) { wallet.dismiss { newTab(incognito) } }

    /**
     * A new tab grows out of the + (or the pill): a circle of the new page spreads from there over
     * the old one with a soft spring of scale, then the address bar opens, ready to type.
     */
    private fun newTab(incognito: Boolean) {
        val from = island.plusCenter() ?: IntArray(2).also { island.getLocationOnScreen(it); it[0] += island.width / 2; it[1] += island.height / 2 }
        openTab(HOME_URL, parent = null, incognito = incognito)
        val c = webContainer
        val at = IntArray(2); c.getLocationOnScreen(at)
        val cx = from[0] - at[0]; val cy = from[1] - at[1]
        if (c.isAttachedToWindow && c.width > 0) {
            val r = Math.hypot(max(cx, c.width - cx).toDouble(), max(cy, c.height - cy).toDouble()).toFloat()
            android.view.ViewAnimationUtils.createCircularReveal(c, cx, cy, dp(20).toFloat(), r).apply {
                duration = 430; interpolator = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f); start()
            }
            c.pivotX = cx.toFloat(); c.pivotY = cy.toFloat()
            c.scaleX = 0.94f; c.scaleY = 0.94f
            c.spring(Spring.SCALE_X, 1f, 260f, 0.62f); c.spring(Spring.SCALE_Y, 1f, 260f, 0.62f)
        }
        main.postDelayed({ island.openAddress("") }, 260)
    }
    // The page under the deck is hidden, not drawn behind it on every frame. Alpha, not visibility:
    // a WebView made invisible tells the page it is hidden, and some pause their video.
    override fun walletCovers(on: Boolean) { webContainer.alpha = if (on) 0f else 1f }
    override fun walletDismissed() {
        Kit.lightBars(this, !Kit.night(this))
        // If user switched Space inside Wallet without tapping a card, open that Space's active tab.
        val cur = current
        if (cur == null || cur.spaceId != activeSpaceId || cur.webView?.parent == null && cur.screen?.root?.parent == null) {
            val target = cur?.takeIf { it.spaceId == activeSpaceId && it in tabs }
                ?: spaceTabs(activeSpaceId).maxByOrNull { it.lastUsed }
                ?: openTab(HOME_URL, parent = null, spaceId = activeSpaceId, select = false)
            select(target)
        } else {
            updateIsland()
        }
    }

    /** Cards were rearranged inside the active Space: only that Space's tabs move. */
    override fun walletReorder(ids: List<Long>) {
        val updated = Spaces.reorderWithinSpace(tabs, ids, activeSpaceId, { it.id }, { it.spaceId })
        tabs.clear(); tabs.addAll(updated)
        saveTabs()
    }

    /** A small screenshot of the page for its tab card. */
    private fun captureThumb(t: Tab) {
        val w: View = t.webView ?: t.screen?.root ?: return
        if (w.width == 0 || w.height == 0) return
        runCatching {
            val s = 0.3f
            // The wallet card shows only the top of the shot (TopCropImageView
            // in a window ~0.36 card-widths wide); capturing the full page
            // height drew and encoded a third more pixels nobody ever sees.
            // 1.6x the width still covers the visible slice with margin.
            val capH = minOf(w.height, (w.width * 1.6f).toInt())
            val bmp = Bitmap.createBitmap((w.width * s).toInt(), (capH * s).toInt(), Bitmap.Config.RGB_565)
            val c = Canvas(bmp)
            c.scale(s, s)
            if (w is WebView) c.translate(-w.scrollX.toFloat(), -w.scrollY.toFloat())
            else c.drawColor(Kit.Colors(this).bg)
            w.draw(c)
            t.thumb = bmp
            if (!t.incognito && !t.isHome) Thumbs.save(this, t.key, bmp)
        }
    }

    // =================================================================== tabs

    private fun wxTabJson(t: Tab): JSONObject = JSONObject()
        .put("id", t.id).put("url", t.url).put("title", t.title)
        .put("active", t === current).put("highlighted", t === current)
        .put("incognito", t.incognito).put("windowId", 1)
        .put("index", tabs.indexOf(t)).put("pinned", t.pinned)
        .put("status", if (t.progress >= 100) "complete" else "loading")
        .put("audible", false).put("mutedInfo", JSONObject().put("muted", false))
        .put("favIconUrl", "")
        .apply { if (t.scriptOpened) t.parentId?.let { put("openerTabId", it) } }

    /** chrome.tabs actions from an extension (UI thread). Zoom maps to per-site text zoom. */
    private fun wxTabAction(action: String, tabId: Long, props: JSONObject): Any? {
        // tabId -1 = caller omitted it (Chrome: active tab); an explicit
        // invalid id must error, never fall through to the current tab.
        val t = (if (tabId == -1L) current else tabs.firstOrNull { it.id == tabId }) ?: return null
        return when (action) {
            "update" -> {
                props.optString("url").takeIf {
                    it.startsWith("http://", true) || it.startsWith("https://", true)
                }?.let { u -> load(t, u) }
                if (props.has("pinned")) { t.pinned = props.optBoolean("pinned"); saveTabs() }
                if (props.optBoolean("active", false) || props.optBoolean("highlighted", false)) select(t)
                wxTabJson(t)
            }
            "reload" -> {
                val w = t.webView
                if (w != null) w.reload() else if (t.url.startsWith("http")) load(t, t.url)
                true
            }
            "remove" -> { closeTab(t); true }
            "duplicate" -> {
                val nt = openTab(t.url, parent = t, incognito = t.incognito, select = false)
                nt.pinned = t.pinned
                wxTabJson(nt)
            }
            "move" -> {
                val idx = props.optInt("index", -1)
                if (idx >= 0 && tabs.remove(t)) {
                    tabs.add(idx.coerceIn(0, tabs.size), t)
                    saveTabs()
                }
                wxTabJson(t)
            }
            "highlight" -> {
                val ids = props.optJSONArray("tabs")
                val firstId = if (ids != null && ids.length() > 0) ids.optLong(0) else tabId
                val target = tabs.firstOrNull { it.id == firstId } ?: return null
                select(target)
                wxTabJson(target)
            }
            "getZoom" -> (t.webView?.settings?.textZoom ?: Prefs.textZoomFor(t.host)) / 100.0
            "setZoom" -> {
                val zoom = props.optDouble("zoomFactor", props.optDouble("zoom", 1.0))
                val pct = (zoom * 100).toInt().coerceIn(25, 500)
                t.webView?.settings?.textZoom = pct
                t.host?.let { Prefs.setTextZoomFor(it, pct) }
                true
            }
            "goBack" -> t.webView?.let { w -> if (w.canGoBack()) { w.goBack(); true } else false } ?: false
            "goForward" -> t.webView?.let { w -> if (w.canGoForward()) { w.goForward(); true } else false } ?: false
            "discard" -> if (t !== current && t.webView != null) { sleep(t); true } else false
            else -> null
        }
    }

    /** chrome.tabs.captureVisibleTab: draw the tab's WebView, capped at 1280px wide. */
    private fun wxCaptureTab(tabId: Long, format: String, quality: Int): String? {
        val t = (if (tabId == -1L) current else tabs.firstOrNull { it.id == tabId }) ?: return null
        val w = t.webView ?: return null
        if (w.width == 0 || w.height == 0) return null
        return runCatching {
            val scale = min(1f, 1280f / w.width)
            val bmp = Bitmap.createBitmap(
                (w.width * scale).toInt().coerceAtLeast(1),
                (w.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val c = Canvas(bmp)
            c.drawColor(Color.WHITE)
            c.scale(scale, scale)
            c.translate(-w.scrollX.toFloat(), -w.scrollY.toFloat())
            w.draw(c)
            val out = java.io.ByteArrayOutputStream()
            val png = format.equals("png", true)
            bmp.compress(
                if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                quality.coerceIn(0, 100), out,
            )
            bmp.recycle()
            "data:image/${if (png) "png" else "jpeg"};base64," +
                android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun openTab(
        url: String,
        parent: Tab? = current,
        incognito: Boolean = parent?.incognito == true,
        select: Boolean = true,
        load: Boolean = true,
        spaceId: String = parent?.spaceId ?: activeSpaceId,
        lazy: Boolean = false,
        scriptOpened: Boolean = false,
        linkDesktop: Boolean = parent?.desktop == true,
    ): Tab {
        val resolvedSpace = Spaces.resolveSpaceId(spaceId, spaces)
        val t = Tab(TabIds.next(), url, incognito = incognito, parentId = parent?.id, spaceId = resolvedSpace)
        t.scriptOpened = scriptOpened
        // Set this before select/ensureWebView, including for an initially blank popup.
        t.desktop = linkDesktop && url != HOME_URL
        // a link opened in a new tab still grows from the page it was on
        t.trail = parent?.webView?.url?.takeIf { it.startsWith("http") && url.startsWith("http") }
        val idx = parent?.let { tabs.indexOf(it) }?.takeIf { it >= 0 }
        if (idx != null) tabs.add(idx + 1, t) else tabs.add(t)
        if (!load && !lazy) ensureWebView(t, loadUrl = false)
        app.ember.browser.ext.Extensions.onTabCreated(t)
        if (select) {
            if (activeSpaceId != resolvedSpace) {
                activeSpaceId = resolvedSpace
                Prefs.activeSpaceId = activeSpaceId
            }
            select(t)
        } else if (!lazy) { island.flash("Opened in background"); saveTabs() }
        return t
    }

    private fun select(t: Tab) {
        val prev = current
        if (prev != null && prev !== t && prev.internal == "settings") main.post { refreshFromSettings() }
        if (prev === t && t.webView?.parent != null) return
        prev?.let { p ->
            captureThumb(p)
            p.screen?.let { sc -> if (p !== t) { sc.onHide(); webContainer.removeView(sc.root) } }
            p.webView?.let { w ->
                if (p === mediaTab && Prefs.mediaPopup && !p.incognito) {
                    // Keep the media WebView attached (INVISIBLE) and held so switching/opening a
                    // tab never triggers Chromium's detach-pause or the site's visibility pause.
                    w.evaluateJavascript("window['${PageScripts.TOGGLE}h']&&window['${PageScripts.TOGGLE}h'](true)", null)
                    w.visibility = View.INVISIBLE
                } else {
                    if (p !== mediaTab) w.onPause()
                    w.visibility = View.VISIBLE
                    webContainer.removeView(w)
                }
            }
        }
        // Clean up any previously parked background WebView that is no longer the active media tab.
        for (i in webContainer.childCount - 1 downTo 0) {
            val child = webContainer.getChildAt(i)
            if (child is WebView && child !== t.webView && child !== mediaTab?.webView) {
                child.visibility = View.VISIBLE
                webContainer.removeViewAt(i)
            }
        }
        current = t
        userTouching = false
        readAccumPx = 0
        t.lastUsed = System.currentTimeMillis()
        saveTabs()
        if (t.internal != null || t.pdfFile != null || t.pdfUri != null) { showScreen(t); return }
        val w = ensureWebView(t, loadUrl = true)
        w.visibility = View.VISIBLE
        if (w.parent !== webContainer) {
            (w.parent as? ViewGroup)?.removeView(w)
            webContainer.addView(w, FrameLayout.LayoutParams(-1, -1))
        } else {
            w.bringToFront()
        }
        if (t === mediaTab && activityResumed) {
            w.evaluateJavascript("window['${PageScripts.TOGGLE}h']&&window['${PageScripts.TOGGLE}h'](false)", null)
        }
        if (!wallet.showing) webContainer.alpha = 1f
        w.onResume()
        if (prev !== t) app.ember.browser.ext.Extensions.onTabActivated(t)
        island.setReading(false)
        swipe.isRefreshing = false
        swipe.isEnabled = false
        if (island.face == Face.FIND || island.face == Face.SHIELD || island.face == Face.ACTIONS) island.rest()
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
        t.scrollY = w.scrollY
        if (t.thumb == null) captureThumb(t)
        if (!t.isHome) t.saved = Bundle().also { b -> runCatching { w.saveState(b) } }
        destroyWebView(w)
        t.webView = null
    }

    private fun destroyWebView(w: WebView) {
        scriptletHandles.remove(w)
        amoledHandles.remove(w)
        app.ember.browser.ext.Extensions.detach(w)
        (w.parent as? ViewGroup)?.removeView(w)
        w.stopLoading()
        w.destroy()
    }

    private var incognitoWipePending = false
    private val incognitoWipe = Runnable {
        incognitoWipePending = false
        // a not-yet-shown incognito tab has no WebView on the profile yet: still wipe it
        deleteIncognitoProfile(force = tabs.none { it.incognito && it.webView != null })
    }

    private fun closeTab(t: Tab, keepThumb: Boolean = false, selectNext: Boolean = true) {
        val idx = tabs.indexOf(t)
        if (idx < 0) return
        tabs.removeAt(idx)
        app.ember.browser.ext.Extensions.onTabClosed(t.id)
        if (t === mediaTab) { mediaTab = null; mediaPlaying = false; updateMediaIsland() }
        if (t.internal == "settings" && t === current) main.post { refreshFromSettings() }
        t.webView?.let { destroyWebView(it) }
        t.webView = null; t.saved = null
        if (!keepThumb) Thumbs.delete(this, t.key)
        t.screen?.let { sc -> sc.onHide(); webContainer.removeView(sc.root); sc.onDestroy() }; t.screen = null
        if (t.pdfIsTemp) t.pdfFile?.let { f -> runIo { f.delete() } }
        t.pdfFile = null; t.pdfUri = null; t.pdfName = null; t.pdfIsTemp = false
        if (t.incognito && tabs.none { it.incognito } && peekTab?.incognito != true) {
            incogSessionHttp.clear()
            app.ember.browser.ext.Extensions.clearIncognitoStorage()
            incogDeleteRetried = false
            incognitoWipePending = true; main.postDelayed(incognitoWipe, 500)
        }
        if (!selectNext) return
        val remaining = spaceTabs(t.spaceId)
        if (remaining.isEmpty()) {
            if (t.spaceId == activeSpaceId) { current = null; openTab(HOME_URL, parent = null, spaceId = t.spaceId) }
            return
        }
        if (current === t) {
            current = null
            val nextTab = remaining.firstOrNull { it.id == t.parentId } ?: remaining.last()
            select(nextTab)
        } else { updateIsland(); saveTabs() }
    }

    /** A popup tab matched the filter lists: close it and go back to the page that opened it. */
    private fun blockPopup(t: Tab) {
        // Posted: destroying the WebView inside its own navigation callback is asking for trouble.
        // closeTab already handles the last-tab case (opens home) and reselecting the opener.
        main.post {
            if (t !in tabs) return@post
            t.webView?.stopLoading() // the redirector page must not navigate/download meanwhile
            sessionBlocked.incrementAndGet()
            closeTab(t)
            island.flash("🛡 Popup blocked")
        }
    }

    private fun clearPopup(t: Tab) {
        t.popupFrom = null; t.popupLandedAt = 0L; t.popupFirstHost = null
        t.popupLastUrl = null; t.popupPendingUrl = null
    }

    private fun hostOf(url: String?) = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }

    /** Same site, subdomains included: www.example.com ↔ example.com ↔ m.example.com. */
    private fun sameSite(a: String?, b: String?): Boolean =
        a != null && b != null && UserClient.siteKey(a) == UserClient.siteKey(b)

    /**
     * The popup gate for one main-frame navigation. Returns true when the navigation
     * must not proceed (blocked, or held until the filter engine is ready).
     * Called from shouldOverrideUrlLoading (UI thread; GET, redirect and JS hops)
     * and shouldInterceptRequest (IO thread; a POST popup only ever reaches this).
     * The same navigation can arrive through both; popupLastUrl dedupes it.
     */
    private fun mainFrameGate(t: Tab, url: String, method: String, hasGesture: Boolean, isRedirect: Boolean): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        if (uri.scheme != "http" && uri.scheme != "https") return false
        val from = t.popupFrom
        if (from == null) return swapGate(t, url, uri.host, method, hasGesture)
        // Inbuilt blocker off: this gate does not judge, but the popup state
        // stays — shouldInterceptRequest still puts the navigation before the
        // extensions (DNR/webRequest), which is how uBlock blocks popups when
        // the inbuilt blocker is off. Clearing here made the tab ordinary and
        // the extension never got a say (its main-frame block is suppressed
        // for ordinary tabs so a generic rule cannot blank a typed page).
        val inbuilt = Prefs.popupBlockerEnabled
        if (url == t.popupLastUrl) return false // already judged and allowed
        val now = SystemClock.uptimeMillis()
        if (t.popupLandedAt == 0L) {
            // First navigation of a page-opened tab. Engine not ready yet (first
            // launch): hold the load instead of waving the popup through for good.
            // A held POST would lose its body, so it lands and its hops are judged.
            if (inbuilt && Adblock.enginePending && method.equals("GET", true)) {
                if (t.popupPendingUrl != url) {
                    t.popupPendingUrl = url
                    main.postDelayed({ releasePendingPopup(t, force = true) }, 20_000)
                }
                return true
            }
            if (inbuilt && Adblock.isPopupBlocked(url, from, method, popupRulesOnly = sameSite(uri.host, hostOf(from)))) {
                blockPopup(t); return true
            }
            t.popupLandedAt = now; t.popupFirstHost = uri.host; t.popupLastUrl = url
            return false
        }
        // Landed: redirect/JS hops are still part of the popup until the user
        // taps something in it, or it has been sitting there a while. A slow
        // meta-refresh/JS hop used to outwait a 2 s window and sail through.
        if (hasGesture) { clearPopup(t); return false }
        if (now - t.popupLandedAt > 10_000) { clearPopup(t); return false }
        val source = t.popupLastUrl ?: from
        val sameHost = uri.host == t.popupFirstHost
        // A server redirect is the landed site's own move (a domain change,
        // movies4u.fly -> movies4u.fast): only the lists' explicit $popup
        // rules may kill it, never a plain subresource/generic pattern that
        // happens to match the new home. JS/meta hops keep the full check —
        // that is how a redirector page sends a popunder to a plain-rule ad.
        if (inbuilt && Adblock.isPopupBlocked(url, source, method, popupRulesOnly = sameHost || isRedirect)) {
            blockPopup(t); return true
        }
        t.popupLastUrl = url
        if (!sameHost) t.popupFirstHost = uri.host
        return false
    }

    /**
     * Popunder-swap: the click opened the intended page in a new tab and the page
     * the user was on navigates itself to the ad. That navigation is in an ordinary
     * tab, so the popup gate never sees it. Within a moment of opening a popup,
     * a background tab sending itself cross-site to a list-matched address is the
     * swap; stop it and the user keeps their page. (The reverse order — page
     * navigates first, then opens the tab — cannot be told from a legit redirect.)
     */
    private fun swapGate(t: Tab, url: String, destHost: String?, method: String, hasGesture: Boolean): Boolean {
        // A navigation the user tapped is never the swap, wherever the tab sits.
        if (hasGesture || !Prefs.popupBlockerEnabled || t.lastPopupAt == 0L || t === current) return false
        if (SystemClock.uptimeMillis() - t.lastPopupAt > 1500) return false
        if (sameSite(destHost, hostOf(t.pageUrl))) return false
        if (!Adblock.isPopupBlocked(url, t.pageUrl, method)) return false
        t.lastPopupAt = 0L
        sessionBlocked.incrementAndGet()
        main.post { island.flash("🛡 Popup blocked") }
        return true
    }

    /** Judge popups held while the engine was building: load the clean, close the ad. */
    private fun releasePendingPopups() {
        tabs.filter { it.popupPendingUrl != null }.forEach { releasePendingPopup(it) }
    }

    private fun releasePendingPopup(t: Tab, force: Boolean = false) {
        val url = t.popupPendingUrl ?: return
        if (!force && Adblock.enginePending && Prefs.popupBlockerEnabled) return
        t.popupPendingUrl = null
        if (t !in tabs) return
        val from = t.popupFrom
        if (from != null && Prefs.popupBlockerEnabled && Adblock.isPopupBlocked(url, from, "GET",
                popupRulesOnly = sameSite(hostOf(url), hostOf(from)))) {
            blockPopup(t); return
        }
        // Clean (or blocker/lists switched off, or the 20 s hold ran out offline):
        // land it; redirect hops from here are judged as usual.
        t.popupLandedAt = SystemClock.uptimeMillis()
        t.popupFirstHost = hostOf(url); t.popupLastUrl = url
        t.webView?.loadUrl(url)
    }

    // Coalesced: SPA history churn (YouTube route changes) and tab switches used to
    // rebuild the whole saved-tabs JSON on the main thread per event. Non-sync saves
    // now collapse into one write 350ms after the last change; onPause still writes
    // synchronously, so a kill cannot lose the session.
    private val saveTabsLater = Runnable { writeSavedTabs(sync = false) }

    private fun saveTabs(sync: Boolean = false) {
        if (sync) {
            main.removeCallbacks(saveTabsLater)
            writeSavedTabs(sync = true)
            return
        }
        main.removeCallbacks(saveTabsLater)
        main.postDelayed(saveTabsLater, 350)
    }

    private fun writeSavedTabs(sync: Boolean) {
        if (!Prefs.restoreTabs) { if (sync) Prefs.commitSavedTabs("") else Prefs.savedTabs = ""; return }
        val arr = JSONArray()
        // A blank popup tab (url "" or about:blank) is not a page: saving it
        // resurrects an empty tab on restart.
        val keep = tabs.filter { !it.incognito && it.url.isNotEmpty() && it.url != "about:blank" && !it.url.startsWith("content://") }
        keep.forEach {
            // live WebView knows the real scroll; a sleeping tab keeps its last one;
            // a restored tab still waiting to re-apply its scroll keeps that instead
            if (it.pendingScroll > 0) it.scrollY = it.pendingScroll
            else it.webView?.let { w -> it.scrollY = w.scrollY }
            arr.put(JSONObject().put("url", it.url).put("title", it.title).put("color", it.color)
                .put("used", it.lastUsed).put("key", it.key).put("pinned", it.pinned)
                .put("scroll", it.scrollY).put("space", it.spaceId))
        }
        // current may be an incognito tab, which is never saved:
        // point at the most recently used saved tab instead of -1, so a restart lands
        // back on the last real page rather than wherever the list happens to end.
        val curIdx = keep.indexOf(current).takeIf { it >= 0 }
            ?: keep.indices.maxByOrNull { keep[it].lastUsed } ?: -1
        val json = JSONObject().put("tabs", arr).put("current", curIdx).toString()
        if (sync) Prefs.commitSavedTabs(json) else Prefs.savedTabs = json
    }

    private fun restoreTabs(select: Boolean) {
        if (!Prefs.restoreTabs) { Thumbs.keepOnly(this, emptySet()); return }
        if (Prefs.savedTabs.isEmpty()) return
        runCatching {
            val o = JSONObject(Prefs.savedTabs)
            val arr = o.getJSONArray("tabs")
            val savedCur = o.optInt("current", -1)
            var curTab: Tab? = null
            for (i in 0 until arr.length()) {
                // one malformed saved tab must not abort restoring the rest
                runCatching {
                    val j = arr.getJSONObject(i)
                    val savedUrl = j.getString("url")
                    if (savedUrl.isEmpty()) return@runCatching // blank popup tab saved by an older build
                    val spId = Spaces.resolveSpaceId(j.optString("space").takeIf { it.isNotEmpty() }, spaces)
                    val tab = Tab(TabIds.next(), savedUrl, j.optString("title"), spaceId = spId).apply { color = j.optInt("color", 0); lastUsed = j.optLong("used", 0); j.optString("key").takeIf { k -> k.isNotEmpty() }?.let { k -> key = k }; pinned = j.optBoolean("pinned"); scrollY = j.optInt("scroll", 0); if (savedUrl.startsWith("http")) pendingScroll = scrollY }
                    tabs += tab
                    if (i == savedCur) curTab = tab
                }
            }
            Thumbs.keepOnly(this, tabs.map { it.key }.toSet())
            // Every saved tab comes back, however old, unless the user turned
            // Auto-close tabs on in Settings (default Off: a restart must land
            // where the app was left, nothing quietly tidied away).
            val cur = curTab ?: tabs.filter { it.lastUsed > 0 }.maxByOrNull { it.lastUsed } ?: tabs.lastOrNull()
            val maxDays = Prefs.autoCloseDays
            val old = if (maxDays > 0) {
                val cutoff = maxDays * 86_400_000L
                tabs.filter { it !== cur && !it.pinned && it.lastUsed > 0 && System.currentTimeMillis() - it.lastUsed > cutoff }
            } else emptyList()
            if (old.isNotEmpty() && old.size < tabs.size) {
                tabs.removeAll(old)
                val ageText = if (maxDays == 7) "a week" else "$maxDays days"
                main.postDelayed({
                    island.ask("🧹", "Closed ${old.size} old tab" + (if (old.size > 1) "s" else ""), "Not opened for $ageText", "OK", "Undo", timeoutMs = 7000) { undo ->
                        if (undo) { tabs.addAll(old); saveTabs(); island.flash("✓ Tabs are back") }
                    }
                }, 1200)
            }
            if (select) cur?.let {
                if (activeSpaceId != it.spaceId) { activeSpaceId = it.spaceId; Prefs.activeSpaceId = activeSpaceId }
                select(it)
            }
        }
    }

    // =================================================================== WebView setup

    private val passkeysAllowed by lazy {
        Build.VERSION.SDK_INT < 34 ||
            checkSelfPermission("android.permission.CREDENTIAL_MANAGER_SET_ORIGIN") == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun ensureWebView(t: Tab, loadUrl: Boolean): WebView {
        t.webView?.let { return it }
        val w = object : WebView(this) {
            // Keep Chromium's audio & JS pipeline alive while this tab owns an active media notification
            // (playing, buffering, or paused) so notification Play/Pause/Next controls always execute.
            override fun onWindowVisibilityChanged(visibility: Int) {
                if (visibility != View.VISIBLE && Prefs.mediaPopup && !t.incognito && mediaTab === t) {
                    super.onWindowVisibilityChanged(View.VISIBLE)
                } else {
                    super.onWindowVisibilityChanged(visibility)
                }
            }
        }
        // Rasterize offscreen tiles ahead of the scroll/animation that needs
        // them (tab switch, wallet lift) instead of during it.
        w.settings.setOffscreenPreRaster(true)
        w.setOnTouchListener { _, e ->
            if (w === current?.webView) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { userTouching = true; lastUserTouchAt = SystemClock.uptimeMillis(); readAccumPx = 0 }
                    MotionEvent.ACTION_MOVE -> { userTouching = true; lastUserTouchAt = SystemClock.uptimeMillis() }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { userTouching = false; lastUserTouchAt = SystemClock.uptimeMillis() }
                }
            }
            false
        }
        if (t.incognito && incognitoWipePending) {
            // A fresh incognito session inside the old one's 500 ms wipe window must not
            // inherit its cookies: finish the wipe before the profile is handed out again.
            main.removeCallbacks(incognitoWipe); incognitoWipePending = false
            if (tabs.none { it.incognito && it !== t && it.webView != null }) deleteIncognitoProfile(force = true)
        }
        val profileName = profileNameFor(t)
        if (profileName != null) {
            ProfileStore.getInstance().getOrCreateProfile(profileName)
            WebViewCompat.setProfile(w, profileName)
        }
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = !t.incognito || WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            // Allow live camera getUserMedia <video> streams to play after async permission prompts.
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA) && defaultUaMeta == null) {
                defaultUaMeta = runCatching { WebSettingsCompat.getUserAgentMetadata(this) }.getOrNull()
            }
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
        w.addJavascriptInterface(FocusBridge(t), PageScripts.FOCUS)
        if (t.url == HOME_URL) w.addJavascriptInterface(HomeBridge(t), PageScripts.HOME)
        if (docStartScripts) {
            WebViewCompat.addDocumentStartJavaScript(w, PageScripts.main, setOf("*"))
            attachScriptlets(w)
        }
        app.ember.browser.ext.Extensions.attach(w, t, docStartScripts)
        applyDarkPages(w)
        w.settings.textZoom = Prefs.textZoomFor(t.host)
        w.webViewClient = Client(t)
        w.webChromeClient = Chrome(t)
        w.setDownloadListener { url, ua, cd, mime, _ ->
            val blankPopup = t.parentId != null && t.isHome && w.copyBackForwardList().size == 0
            // A popup tab that only ever redirected to this file (no page ever finished
            // showing) is a download tab, not a page the user is reading: close it too.
            // A popup page that did show stays — the user may download more from it.
            val downloadOnlyPopup = t.popupFrom != null && !(t.url.startsWith("http") && t.progress >= 100)
            fun closeDownloadTab() {
                if (t === peekTab) { if (w.copyBackForwardList().size == 0) peek?.leave(0) }
                else if (blankPopup || downloadOnlyPopup)
                    main.post { if (t in tabs && t !== peekTab) closeTab(t) }
            }
            val guessed = FileNames.guess(url, cd, mime)
            if (url.startsWith("https://", ignoreCase = true) &&
                (app.ember.browser.ext.ExtMeta.isUserScriptUrl(url) || guessed.endsWith(".user.js", true) || guessed.endsWith(".user.css", true))
            ) {
                installExtensionUrl(url)
                closeDownloadTab()
                return@setDownloadListener
            }
            if (url.startsWith("https://", ignoreCase = true) &&
                (guessed.endsWith(".crx", true) || guessed.endsWith(".xpi", true) ||
                    mime.equals("application/x-chrome-extension", true) || mime.equals("application/x-xpinstall", true))
            ) {
                installExtensionPackageUrl(url)
                closeDownloadTab()
                return@setDownloadListener
            }
            // a download doesn't replace the page: the tab keeps the page's address, or it would
            // download the file again every time the tab is restored
            // (the link may have redirected, so compare with the page on screen, not the file's address)
            w.url?.takeIf { it != t.url && !it.startsWith("about:") }?.let { t.url = it; t.pageUrl = it }
            val isAttachment = cd?.contains("attachment", ignoreCase = true) == true
            val isPdf = (mime?.substringBefore(';')?.equals("application/pdf", ignoreCase = true) == true) ||
                guessed.endsWith(".pdf", ignoreCase = true)
            if (isPdf && !isAttachment && (url.startsWith("https://", true) || url.startsWith("http://", true))) {
                openPdfInTab(t, url, guessed, ua, profileName)
                if (t === peekTab && w.copyBackForwardList().size == 0) peek?.leave(0)
                return@setDownloadListener
            }
            val isMd = Markdown.isMarkdownMime(mime) || Markdown.isMarkdownName(guessed) || Markdown.isMarkdownName(Uri.parse(url).path)
            if (isMd && !isAttachment && (url.startsWith("https://", true) || url.startsWith("http://", true))) {
                openMarkdownUrlInTab(t, url, guessed, ua, profileName)
                if (t === peekTab && w.copyBackForwardList().size == 0) peek?.leave(0)
                return@setDownloadListener
            }
            downloads.start(w, url, ua, cd, mime, t.incognito, profileName = profileName) {
                if (t === peekTab && w.copyBackForwardList().size == 0) peek?.leave(0)
            }
            // target=_blank that only downloads: don't leave its blank tab behind
            closeDownloadTab()
        }
        w.setOnLongClickListener { onLongPress(t, w) }
        w.setFindListener { active, count, done -> if (done) island.setFindCount(if (count == 0) "0/0" else "${active + 1}/$count") }
        w.setOnScrollChangeListener { _, _, y, _, oldY -> onPageScroll(t, w, y, oldY) }
        applyCookiePolicy(w, t.incognito, t.host, profileName)
        w.setBackgroundColor(if (Prefs.darkPages && t.url.startsWith("http")) Color.BLACK else webBackgroundColor(t.url, t.incognito))
        t.webView = w
        // A popup may issue its first request via WebViewTransport without calling load().
        // Apply the client only after attaching the WebView, before restore or handoff.
        applyDesktop(t, t.desktop || Prefs.isDesktopFor(t.host))
        val saved = t.saved
        t.saved = null
        if (loadUrl) {
            // A tab that was put to sleep comes back with its history (and scroll position).
            val restored = saved != null && runCatching { w.restoreState(saved) }.getOrNull() != null && !w.url.isNullOrBlank()
            if (!restored) load(t, t.url, followingLink = true)
            // waking a tab up isn't a new visit path: keep the page's place in the history tree
            t.fresh = false; t.jump = true
        }
        return w
    }

    /**
     * Dark pages = pure black AMOLED webpages (assets/amoled.js), not WebView's algorithmic
     * darkening, which only reaches dark grey and shifts colours. The script is registered at
     * document start for future pages and run/toggled on the page already showing, so flipping
     * the Settings toggle takes effect without a reload.
     */
    private fun applyDarkPages(w: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, false)
        if (docStartScripts) {
            amoledHandles.remove(w)?.let { runCatching { it.remove() } }
            runCatching {
                amoledHandles[w] = WebViewCompat.addDocumentStartJavaScript(w, PageScripts.amoled(Prefs.darkPages), setOf("*"))
            }
        }
        if (Prefs.darkPages) w.evaluateJavascript(PageScripts.amoled(true), null)
        else w.evaluateJavascript("window['${PageScripts.AMOLED}']&&window['${PageScripts.AMOLED}'](false)", null)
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

    /** Once after an update: show What's new, then any unseen Gesture Guide steps. Fresh installs get the full tour. */
    private fun whatsNew() {
        val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull() ?: return
        val v = info.versionName ?: return
        // Capture prior state BEFORE overwriting Prefs.seenVersion so existing users are classified accurately.
        val priorSeen = Prefs.seenVersion
        val isExistingUser = priorSeen.isNotEmpty() ||
            info.firstInstallTime != info.lastUpdateTime ||
            Prefs.savedTabs.isNotBlank() ||
            Prefs.totalBlocked > 0 ||
            Prefs.favs.isNotEmpty() ||
            Prefs.readLater.isNotEmpty()
        val isFresh = priorSeen != v && !isExistingUser

        val (seeded, seededSet) = GestureGuide.seedIfNeeded(Prefs.gesturesSeeded, Prefs.seenGestures, isExistingUser)
        Prefs.gesturesSeeded = seeded
        Prefs.seenGestures = seededSet
        Prefs.seenVersion = v

        if (!isFresh && introOpen) { introOpen = false; askNotifications() }
        if (isFinishing || isDestroyed) return
        if (priorSeen == v) {
            if (GestureGuide.pendingSteps(Prefs.seenGestures).isNotEmpty()) {
                pendingGestureGuide = true
                maybeShowGestureGuide()
            }
            return
        }
        if (isFresh) {
            introducePill()
            return
        }
        app.ember.browser.ui.Changelog.show(this, v, onClose = {
            if (GestureGuide.pendingSteps(Prefs.seenGestures).isNotEmpty()) {
                pendingGestureGuide = true
                main.postDelayed({ maybeShowGestureGuide() }, 260)
            }
        })
        Haptics.confirm(island)
    }

    private fun canShowGestureGuide(): Boolean {
        if (isFinishing || isDestroyed || gestureGuide.showing) return false
        if (wallet.showing || spaceFan.showing || peek != null || customView != null || imeOpen) return false
        if (island.face != Face.IDLE) return false
        val t = current ?: return false
        if (t.isHome) return !t.incognito
        if (t.incognito || t.internal != null || t.pdfFile != null || t.pdfUri != null) return false
        if (Markdown.isMarkdownName(t.title) || Markdown.isMarkdownName(t.url)) return false
        return true
    }

    private fun maybeShowGestureGuide(replayAll: Boolean = false) {
        if (!replayAll) {
            pendingGestureGuide = false
            pendingGuideFromIntro = false
            return
        }
        if (!canShowGestureGuide()) {
            if (!replayAll && pendingGuideFromIntro && introOpen) {
                // Keep intro notification prompt from being stuck forever if launched directly into PDF/Incognito.
                introOpen = false
                askNotifications()
            }
            return
        }
        val steps = GestureGuide.pendingSteps(Prefs.seenGestures, replayAll = replayAll)
        if (steps.isEmpty()) {
            pendingGestureGuide = false
            if (pendingGuideFromIntro) {
                pendingGuideFromIntro = false
                introOpen = false
                askNotifications()
            }
            return
        }
        pendingGestureGuide = false
        val isUpgradeHint = !replayAll && steps.size < GestureGuide.ALL_STEPS.size && Prefs.seenGestures.isNotEmpty()
        gestureGuide.show(
            steps = steps,
            isUpgradeHint = isUpgradeHint,
            anchorProvider = { target, out -> island.guideAnchorRect(target, out) },
            onFinished = { queueIds, _ ->
                Prefs.seenGestures = GestureGuide.markSeen(Prefs.seenGestures, queueIds)
                if (pendingGuideFromIntro) {
                    pendingGuideFromIntro = false
                    introOpen = false
                    askNotifications()
                }
            },
        )
    }

    /** Replay the full Gesture Guide from Settings → Gesture guide. */
    fun replayGestureGuide() {
        val eligible = spaceTabs().lastOrNull {
            !it.incognito && it.internal == null && it.pdfFile == null && it.pdfUri == null &&
                !Markdown.isMarkdownName(it.title) && !Markdown.isMarkdownName(it.url)
        }
        if (eligible != null) {
            select(eligible)
        } else {
            openTab(HOME_URL, parent = null)
        }
        island.rest()
        main.postDelayed({ maybeShowGestureGuide(replayAll = true) }, 220)
    }

    /** A failed page, Orion style: one big word, one line, one button. */
    private fun errorPage(w: WebView, url: String, word: String, line: String, button: String) {
        val c = Kit.Colors(this)
        fun hex(v: Int) = String.format("#%06X", v and 0xFFFFFF)
        val sky = Kit.sky()
        val host = Uri.parse(url).host?.removePrefix("www.") ?: url
        val act = if (button == "Go back") "history.length>1?history.back():location.replace('about:blank')" else "location.replace(" + JSONObject.quote(url) + ")"
        val html = "<!doctype html><title>${android.text.Html.escapeHtml(word)} · ${android.text.Html.escapeHtml(host)}</title><meta name=viewport content='width=device-width,initial-scale=1'><style>" +
            "@font-face{font-family:U;src:url(fonts/Unbounded.ttf)}@font-face{font-family:I;src:url(fonts/Inter.ttf);font-weight:100 900}" +
            "html,body{height:100%;margin:0;background:${hex(c.bg)};color:${hex(c.ink)};font-family:I,system-ui}" +
            "body{display:flex;flex-direction:column;justify-content:center;padding:0 32px;box-sizing:border-box}" +
            "h1{font:800 54px/1 U;margin:0 0 14px;letter-spacing:-2px;background:linear-gradient(160deg,${hex(sky[0])},${hex(sky[1])});-webkit-background-clip:text;color:transparent}" +
            "p{margin:0 0 6px;font-size:17px;line-height:1.45}.h{color:${hex(c.soft)};font-size:14px;margin-bottom:28px}" +
            "button{align-self:flex-start;font:700 15px U;border:0;border-radius:999px;padding:14px 26px;background:${hex(c.raised)};color:${hex(c.ink)}}</style>" +
            "<h1>${android.text.Html.escapeHtml(word)}</h1><p>${android.text.Html.escapeHtml(line)}</p><p class=h>${android.text.Html.escapeHtml(host)}</p><button onclick=\"${act.replace("&", "&amp;").replace("\"", "&quot;")}\">${android.text.Html.escapeHtml(button)}</button>"
        w.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", url)
    }

    private fun toggleReader(t: Tab) {
        val w = t.webView ?: return
        if (t.reader) { t.reader = false; w.reload(); return }
        val js = assets.open("reader.js").bufferedReader().use { it.readText() }
        val theme = Palette.theme.name.lowercase()
        w.evaluateJavascript("window.__emberReaderTheme='$theme';$js") { r ->
            if (r == "true") { t.reader = true; island.flash("📖 " + if (t.readMinutes > 0) "${t.readMinutes} min read" else "Reader view") }
            else island.flash("No article found on this page")
            // The menu tile flips from t.reader, which only settles here — the
            // refresh right after the tap still showed the old state.
            island.refreshActions(buildMenuSpec())
        }
    }

    private fun translate(t: Tab) {
        val lang = Prefs.translateTo.ifEmpty { java.util.Locale.getDefault().language }
        load(t, "https://translate.google.com/translate?sl=auto&tl=$lang&u=" + Uri.encode(t.url))
    }

    /** The menu's text stepper: 10% a step, 50–300%, remembered per site; 0 = back to 100%. */
    override fun islandTextSize(step: Int): Int {
        val t = current ?: return 100
        val host = t.host ?: return 100
        val now = Prefs.textZoomFor(host)
        val next = if (step == 0) 100 else ((now / 10 + step) * 10).coerceIn(50, 300)
        Prefs.setTextZoomFor(host, next)
        t.webView?.settings?.textZoom = next
        return next
    }

    /** Save as PDF: Android's print screen, with "Save as PDF" as the printer. */
    private fun savePdf(t: Tab) {
        val w = t.webView ?: return
        val name = (pillTitle(t.title) ?: t.host ?: "Page").replace(Regex("[\\\\/:*?\"<>|]"), " ").trim()
        runCatching {
            getSystemService(android.print.PrintManager::class.java)
                .print(name, w.createPrintDocumentAdapter(name), android.print.PrintAttributes.Builder().build())
        }.onFailure { island.flash("Can't save this page") }
    }

    /** Pinned tabs stay at the front of their Space and "close all" leaves them. */
    private fun togglePin(t: Tab) {
        t.pinned = !t.pinned
        val spPinnedCount = tabs.count { it.spaceId == t.spaceId && it.pinned && it !== t }
        tabs.remove(t)
        val firstInSpace = tabs.indexOfFirst { it.spaceId == t.spaceId }
        val insertAt = if (firstInSpace >= 0) firstInSpace + spPinnedCount else tabs.size
        tabs.add(insertAt, t)
        saveTabs(); updateIsland()
    }

    // ---- HTTPS first

    private fun isIpOrLocal(host: String) = host == "localhost" || host.endsWith(".local") ||
        android.util.Patterns.IP_ADDRESS.matcher(host).matches()

    /** Hosts whose https timed out this session (thread-safe, scoped by Space/Incognito). */
    private val sessionHttp = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val incogSessionHttp = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun sessionHttpEntry(host: String, t: Tab) =
        "${Spaces.scopeKeyFor(t.spaceId, t.incognito)}|${host.lowercase(java.util.Locale.US)}"
    private fun httpFallbackSet(incognito: Boolean) = if (incognito) incogSessionHttp else sessionHttp

    /** SSL error exceptions chosen via "Proceed anyway" (session only, scoped by origin+port, Space/mode, error, cert SHA-256). */
    private val sslBypassHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun sslBypassKey(errUrl: String, spaceId: String, incognito: Boolean, error: SslError): String? =
        WebViewSetup.sslBypassKey(errUrl, spaceId, incognito, error)

    /** Same document? Compares scheme/host/path (query and fragment can differ across redirects). */
    private fun sslSameUrl(a: String?, b: String?): Boolean =
        WebViewSetup.sslSameUrl(a, b)

    private fun sslProblemLine(error: SslError): String = when (error.primaryError) {
        SslError.SSL_EXPIRED -> "This site's security certificate has expired."
        SslError.SSL_NOTYETVALID -> "This site's security certificate is not valid yet."
        SslError.SSL_UNTRUSTED -> "This site's security certificate is not trusted."
        SslError.SSL_IDMISMATCH -> "This site's certificate is for a different site."
        SslError.SSL_INVALID -> "This site's security certificate is invalid."
        else -> "This site's security certificate isn't valid."
    }

    /** http:// → https:// unless the site is known not to work over https. */
    private fun upgrade(t: Tab, url: String): String {
        if (!Prefs.httpsFirst || !url.startsWith("http://", ignoreCase = true)) return url
        val host = Uri.parse(url).host ?: return url
        if (isIpOrLocal(host) || Prefs.isHttpOnly(host) || sessionHttpEntry(host, t) in httpFallbackSet(t.incognito)) return url
        t.upgradedHost = host
        val https = "https://" + url.substring(7)
        // Like Chrome: a secure version that hasn't shown anything after 5 s probably doesn't exist
        // (port 443 silently dropped). Fall back, but don't remember it: it may be a slow network.
        main.postDelayed({
            val cur = t.pageUrl ?: return@postDelayed
            if (t.upgradedHost == host && Uri.parse(cur).host == host) t.webView?.let { httpsFailed(t, it, cur, remember = false) }
        }, 5000)
        return https
    }

    /** The https:// version failed: remember the site and load it over http://. */
    private fun httpsFailed(t: Tab, view: WebView, url: String, remember: Boolean = true): Boolean {
        val u = Uri.parse(url)
        val host = u.host ?: return false
        if (u.scheme != "https" || t.upgradedHost != host) return false
        t.upgradedHost = null
        if (remember && !t.incognito) Prefs.setHttpOnly(host) else httpFallbackSet(t.incognito) += sessionHttpEntry(host, t)
        view.stopLoading()
        view.loadUrl("http://" + url.substring(8))
        if (t === current) island.flash("⚠ ${host.removePrefix("www.")} has no secure version")
        return true
    }

    // contentHeight is a native call into Blink; reading it on every scroll
    // event of a fling is waste when the page height only moves as content
    // loads. Cache per WebView, refresh twice a second and whenever the
    // scroll runs past the cached end (infinite feed growing).
    private var contentHCacheW: WebView? = null
    private var contentHCache = 0f
    private var contentHCacheAt = 0L

    /** Shrink the island while reading (scrolling down), bring it back on scroll up. */
    private fun onPageScroll(t: Tab, w: WebView, y: Int, oldY: Int) {
        val diagStart = System.nanoTime()
        t.scrollY = y // session save reads this for sleeping tabs; live ones read the WebView
        if (t !== current || t.isHome) return
        lastPageScrollAt = SystemClock.uptimeMillis()
        ScrollDiag.onScroll()
        island.pageScrolled()  // pill backdrop stays live while the page moves
        // Nothing below can act while a menu face is open, or while shrink is
        // off and the pill is not mini: skip the contentHeight read on every
        // scroll event of a fling.
        if ((island.face.big && !island.isReading) || (!Prefs.shrinkWhileReading && !island.isReading)) {
            ScrollDiag.mainScrollDone(diagStart); return
        }
        val nowMs = SystemClock.uptimeMillis()
        if (w !== contentHCacheW || nowMs - contentHCacheAt > 500L ||
            y > contentHCache - w.height) {
            contentHCacheW = w
            contentHCacheAt = nowMs
            contentHCache = w.contentHeight * resources.displayMetrics.density
        }
        val max = (contentHCache - w.height).coerceAtLeast(1f)
        val p = (y / max).coerceIn(0f, 1f)
        onScrollDelta(t, w, y, y - oldY, p)
        ScrollDiag.mainScrollDone(diagStart)
    }

    private fun onScrollDelta(t: Tab, w: WebView, y: Int, dy: Int, p: Float) {
        if (t !== current || t.isHome) return
        island.setReadProgress(p)
        if (island.face.big || !Prefs.shrinkWhileReading) return
        val atBottom = p >= 0.985f
        val now = SystemClock.uptimeMillis()
        // Always expand promptly at the very top or bottom of a page, even during load/cooldown.
        if (island.isReading && (atBottom || y <= 0)) {
            island.setReading(false)
            lastReadToggleAt = now; readAccumPx = 0
            scheduleLiftSettle()
            return
        }
        // Scroll events fired by (or right after) our own bar-inset resize must never toggle
        // reading-mini — they are the feedback half of the lift/mini & "+" flicker loop.
        if (barInsetAnim?.isRunning == true || now - barInsetEndedAt < 450L) {
            readAccumPx = 0
            return
        }
        // Only genuine user-driven scroll counts: active touch, or brief fling momentum after
        // lifting. Post-settle layout shifts on infinite feeds (Reddit) are ignored so the "+"
        // never tries to retract after you stop scrolling.
        val userDriven = userTouching || now - lastUserTouchAt < 700L
        if (!userDriven) { readAccumPx = 0; return }
        // Reset accumulator on direction reversal so scrolling back up responds promptly
        // instead of unwinding the entire previous downward scroll distance.
        if ((dy > 0 && readAccumPx < 0) || (dy < 0 && readAccumPx > 0)) readAccumPx = 0
        readAccumPx += dy
        if (!island.isReading) {
            if (readAccumPx < 0) readAccumPx = 0
            val canShrink = (t.pageCommitted || w.progress >= 100) &&
                now - lastReadToggleAt >= 1200L &&
                now - lastLiftFlipAt >= 1000L
            if (canShrink && readAccumPx > dp(56) && y > dp(140) && !atBottom) {
                island.setReading(true)
                lastReadToggleAt = now; readAccumPx = 0
                scheduleLiftSettle()
            }
        } else {
            if (readAccumPx > 0) readAccumPx = 0
            if (now - lastReadToggleAt >= 450L && readAccumPx < -dp(36)) {
                island.setReading(false)
                lastReadToggleAt = now; readAccumPx = 0
                scheduleLiftSettle()
            }
        }
    }

    private fun webBackgroundColor(url: String?, incognito: Boolean, committed: Boolean = false): Int =
        WebViewSetup.webBackgroundColor(this, url, incognito, committed)

    private fun load(t: Tab, url: String, followingLink: Boolean = false) {
        if (url.startsWith(ORION_SCHEME)) { t.url = url; t.title = INTERNAL_PAGES[t.internal] ?: ""; if (t === current) showScreen(t); if (!t.incognito && t in tabs) saveTabs(); return }
        if (t.internal == "settings") main.post { refreshFromSettings() }
        // an Orion page turning into a website: its screen makes way for a WebView
        t.screen?.let { sc -> sc.onHide(); sc.onDestroy(); webContainer.removeView(sc.root); t.screen = null }
        val w = ensureWebView(t, loadUrl = false)
        if (t === current && w.parent == null) { webContainer.addView(w, FrameLayout.LayoutParams(-1, -1)); w.onResume() }
        val u = upgrade(t, url)
        w.setBackgroundColor(webBackgroundColor(u, t.incognito))
        val h = Uri.parse(u).host
        applyDesktop(t, DesktopNavigation.useDesktop(Prefs.isDesktopFor(h), t.desktop, followingLink && u != HOME_URL), h)
        w.settings.textZoom = Prefs.textZoomFor(h)
        // a fresh address starts at the top; reloading the restored address keeps its scroll
        if (url != t.url) t.pendingScroll = 0
        t.url = u; t.pageUrl = u; t.mainNavUrl = u
        if (u == HOME_URL) w.addJavascriptInterface(HomeBridge(t), PageScripts.HOME)
        else w.removeJavascriptInterface(PageScripts.HOME)
        t.fresh = true; t.backedHome = false
        clearPopup(t) // app/user-chosen address: an ordinary tab now
        t.lastPopupAt = 0L // and its redirect is the site's own move, never a swap
        w.loadUrl(u)
        if (!t.incognito && t in tabs) saveTabs()
        if (t === current) updateIsland()
    }

    private fun desktopUrlFor(url: String): String {
        val u = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val h = u.host ?: return url
        val nh = when {
            h.startsWith("m.", ignoreCase = true) -> "www." + h.substring(2)
            h.startsWith("mobile.", ignoreCase = true) -> "www." + h.substring(7)
            ".m." in h.lowercase() -> h.replace(Regex("\\.m\\.", RegexOption.IGNORE_CASE), ".")
            else -> h
        }
        val stripMobilePath = h.equals("web.whatsapp.com", ignoreCase = true) && (u.path == "/mobile" || u.path == "/mobile/")
        if (nh == h && !stripMobilePath) return url
        return u.buildUpon()
            .encodedAuthority(nh + if (u.port > 0) ":${u.port}" else "")
            .apply { if (stripMobilePath) path("/") }
            .build()
            .toString()
    }

    private fun resolveClient(host: String?, wantDesktop: Boolean): UserClient.Resolved {
        val siteId = Prefs.userClientFor(host)
        val id = siteId ?: Prefs.userClientId
        val custom = if (siteId == UserClient.Preset.CUSTOM.id) Prefs.customUserAgentFor(host) else Prefs.customUserAgent
        return UserClient.resolve(id, wantDesktop, custom, mobileUA, chromeVer)
    }

    private fun applyDesktop(t: Tab, on: Boolean, hostOverride: String? = t.host) {
        val r = resolveClient(hostOverride, on)
        t.desktop = r.desktopViewport
        t.webView?.let { UserClient.applyToWebView(it, r, defaultUaMeta) }
    }

    fun applyGlobalUserClient() {
        val cur = current
        tabs.forEach { tab ->
            if (tab.host == null || Prefs.userClientFor(tab.host) == null) {
                val wantDesktop = tab.desktop || Prefs.isDesktopFor(tab.host)
                val r = resolveClient(tab.host, wantDesktop)
                val changed = tab.webView?.settings?.userAgentString != r.userAgent
                applyDesktop(tab, wantDesktop)
                if (tab === cur && changed && !tab.isHome && tab.internal == null) {
                    tab.webView?.reload()
                }
            }
        }
    }

    private fun deleteIncognitoProfile(force: Boolean = false) {
        if (!force && tabs.any { it.incognito }) return
        app.ember.browser.ext.Extensions.clearIncognitoStorage()
        if (!multiProfileOk) return
        if (!force && peekTab?.incognito == true) return
        runCatching {
            val store = ProfileStore.getInstance()
            // Check allProfileNames instead of getProfile(): getProfile() loads the profile and marks it in-use.
            if (INCOGNITO_PROFILE in store.allProfileNames) store.deleteProfile(INCOGNITO_PROFILE)
            incogDeleteRetried = false
        }.onFailure { err ->
            android.util.Log.w("ORION", "deleteIncognitoProfile failed: ${err.message}")
            if (!incogDeleteRetried) {
                incogDeleteRetried = true
                main.postDelayed({ deleteIncognitoProfile() }, 1000)
            }
        }
    }

    private fun sweepOrphanSpaceProfiles() {
        if (!multiProfileOk) return
        runCatching {
            val store = ProfileStore.getInstance()
            for (name in store.allProfileNames) {
                if (Spaces.isOrphanProfile(name, spaces)) {
                    runCatching { store.deleteProfile(name) }
                }
            }
        }
    }

    private fun openCreateSpaceSheet(onCreated: ((Space) -> Unit)? = null) {
        val s = Sheet(this, "New space", "Organize tabs with optional cookie isolation")
        val nameInput = Kit.editText(this, "Space name (e.g. Work)", sp = 15.5f, color = Kit.Colors(this).ink, hintColor = Kit.Colors(this).soft).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Kit.Colors(this@BrowserActivity).raised); cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            filters = arrayOf(android.text.InputFilter.LengthFilter(Spaces.MAX_NAME_LEN))
        }
        s.add(nameInput, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(14), dp(6), dp(14), dp(10)) })

        var chosenColor = Spaces.COLORS[(spaces.size) % Spaces.COLORS.size]
        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(10))
        }
        val swatchViews = ArrayList<View>()
        Spaces.COLORS.forEach { col ->
            val v = View(this).apply {
                fun paint(sel: Boolean) {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(col)
                        if (sel) setStroke(dp(3), Kit.Colors(this@BrowserActivity).ink)
                    }
                }
                paint(col == chosenColor)
                setOnClickListener {
                    Haptics.tap(it)
                    chosenColor = col
                    swatchViews.forEachIndexed { i, sv ->
                        (sv.background as? android.graphics.drawable.GradientDrawable)?.setStroke(
                            if (Spaces.COLORS[i] == chosenColor) dp(3) else 0,
                            Kit.Colors(this@BrowserActivity).ink,
                        )
                    }
                }
            }
            swatchViews += v
            swatchRow.addView(v, LinearLayout.LayoutParams(dp(28), dp(28)).apply { if (swatchRow.childCount > 0) marginStart = dp(10) })
        }
        s.add(swatchRow)

        var isolated = false
        if (multiProfileOk) {
            s.check("Separate cookies & site storage", false) { isolated = it }
            s.add(Kit.text(this, "Does not isolate History, Bookmarks, or Extensions. Cannot be changed after creation.", 12f, Kit.Colors(this).soft, lines = 2).apply {
                setPadding(dp(16), dp(0), dp(16), dp(8))
            })
        } else {
            s.add(Kit.text(this, "Cookie isolation isn't supported by this device's WebView — tabs will still be grouped.", 12.5f, Kit.Colors(this).soft, lines = 2).apply {
                setPadding(dp(16), dp(2), dp(16), dp(8))
            })
        }

        s.buttons("Cancel", "Create") {
            if (spaces.size >= Spaces.MAX_SPACES) {
                island.flash("Limit of ${Spaces.MAX_SPACES} spaces reached")
                return@buttons
            }
            val sp = Space(
                id = generateSpaceId(),
                name = Spaces.sanitizeName(nameInput.text.toString()),
                color = chosenColor,
                isolated = isolated && multiProfileOk,
                created = System.currentTimeMillis(),
            )
            spaces = Spaces.sanitizeSpaces(spaces + sp)
            activeSpaceId = sp.id
            saveSpaces()
            if (onCreated != null) {
                onCreated.invoke(sp)
            } else {
                val cur = current
                if (cur != null && cur.spaceId != sp.id) {
                    openTab(HOME_URL, parent = null, spaceId = sp.id, select = !wallet.showing, load = !wallet.showing, lazy = wallet.showing)
                }
                saveTabs()
                if (wallet.showing) refreshWalletSpaceDeck() else updateIsland()
                island.flash("Created ${sp.name}")
            }
        }
        s.show()
    }

    private fun openManageSpacesSheet() {
        val s = Sheet(this, "Manage spaces", "Tap a space to rename, recolor, or delete")
        spaces.forEach { sp ->
            val count = tabs.count { it.spaceId == sp.id }
            val sub = buildString {
                append(if (count == 1) "1 tab" else "$count tabs")
                if (sp.id == Spaces.DEFAULT_ID) append(" · Default")
                else if (sp.isolated) append(" · Isolated cookies")
            }
            s.option(
                label = sp.name,
                sub = sub,
                icon = if (sp.isolated) R.drawable.ic_shield else R.drawable.ic_tabs,
                iconBg = sp.color,
                selected = sp.id == activeSpaceId,
                iconTint = if (Kit.luminance(sp.color) > 0.56) 0xFF111113.toInt() else android.graphics.Color.WHITE,
            ) {
                openEditSpaceSheet(sp)
            }
        }
        s.option("New space", "Add another workspace", R.drawable.ic_plus) {
            openCreateSpaceSheet()
        }
        s.show()
    }

    private fun openEditSpaceSheet(sp: Space) {
        val isDefault = sp.id == Spaces.DEFAULT_ID
        val s = Sheet(this, sp.name, if (isDefault) "Default workspace · cannot be deleted" else "Workspace settings")
        val nameInput = Kit.editText(this, "Space name", sp = 15.5f, color = Kit.Colors(this).ink, hintColor = Kit.Colors(this).soft).apply {
            setText(sp.name)
            setSelection(text.length)
            isEnabled = !isDefault
            alpha = if (isDefault) 0.65f else 1f
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Kit.Colors(this@BrowserActivity).raised); cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            filters = arrayOf(android.text.InputFilter.LengthFilter(Spaces.MAX_NAME_LEN))
        }
        s.add(nameInput, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(14), dp(6), dp(14), dp(10)) })

        var chosenColor = sp.color
        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(10))
        }
        val swatchViews = ArrayList<View>()
        Spaces.COLORS.forEach { col ->
            val v = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(col)
                    if (col == chosenColor) setStroke(dp(3), Kit.Colors(this@BrowserActivity).ink)
                }
                setOnClickListener {
                    Haptics.tap(it)
                    chosenColor = col
                    swatchViews.forEachIndexed { i, sv ->
                        (sv.background as? android.graphics.drawable.GradientDrawable)?.setStroke(
                            if (Spaces.COLORS[i] == chosenColor) dp(3) else 0,
                            Kit.Colors(this@BrowserActivity).ink,
                        )
                    }
                }
            }
            swatchViews += v
            swatchRow.addView(v, LinearLayout.LayoutParams(dp(28), dp(28)).apply { if (swatchRow.childCount > 0) marginStart = dp(10) })
        }
        s.add(swatchRow)

        val isoText = when {
            sp.isolated -> "Cookie isolation: On (set at creation; read-only)"
            else -> "Cookie isolation: Off (tab group only; read-only)"
        }
        s.add(Kit.text(this, isoText, 12.5f, Kit.Colors(this).soft, lines = 2).apply {
            setPadding(dp(16), dp(2), dp(16), dp(8))
        })

        if (Spaces.canDelete(sp.id)) {
            s.option(
                label = "Delete space",
                sub = if (sp.isolated) "Closes its tabs & wipes its cookies" else "Closes its tabs",
                icon = R.drawable.ic_trash,
                iconTint = 0xFFFF453A.toInt(),
            ) {
                val pwaCount = WebApps.decodeJson(Prefs.webAppsJson).count { it.spaceId == sp.id }
                val pwaNote = when {
                    pwaCount > 0 && sp.isolated -> " $pwaCount web app${if (pwaCount == 1) "" else "s"} will move to ${spaceById(Spaces.DEFAULT_ID).name}. Close any open web app in this space to finish wiping its cookies."
                    pwaCount > 0 -> " $pwaCount web app${if (pwaCount == 1) "" else "s"} will move to ${spaceById(Spaces.DEFAULT_ID).name}."
                    else -> ""
                }
                val sub = (if (sp.isolated) "Its tabs close and its isolated cookies/storage are deleted." else "Tabs in ${sp.name} will close. History moves to ${spaceById(Spaces.DEFAULT_ID).name}.") + pwaNote
                // Use a Sheet instead of island.ask so confirmation stays visible above Wallet.
                Sheet(this, "Delete ${sp.name}?", sub)
                    .buttons("Cancel", "Delete") { deleteSpace(sp) }
                    .show()
            }
        }
        s.buttons("Cancel", "Save") {
            val updated = sp.copy(name = Spaces.sanitizeName(nameInput.text.toString()), color = chosenColor)
            spaces = Spaces.sanitizeSpaces(spaces.map { if (it.id == sp.id) updated else it })
            saveSpaces()
            if (wallet.showing) refreshWalletSpaceDeck() else updateIsland()
            island.flash("Updated ${updated.name}")
        }
        s.show()
    }

    private fun deleteSpace(sp: Space) {
        if (!Spaces.canDelete(sp.id)) return
        val profileToDelete = profileNameFor(sp.id, incognito = false)
        // 1. Destroy peek WebView if it belongs to this Space (deleteProfile throws if any WebView is live).
        peekTab?.takeIf { it.spaceId == sp.id }?.let { pt ->
            val p = peek
            island.takeover = null
            peek = null; peekTab = null
            pt.webView?.let { w -> (w.parent as? ViewGroup)?.removeView(w); destroyWebView(w) }
            pt.webView = null
            p?.let { root.removeView(it) }
        }
        // 2. Remove tabs and destroy their WebViews synchronously on the UI thread.
        val doomed = tabs.filter { it.spaceId == sp.id }
        doomed.forEach { t ->
            tabs.remove(t)
            app.ember.browser.ext.Extensions.onTabClosed(t.id)
            if (t === mediaTab) { mediaTab = null; updateMediaIsland() }
            t.webView?.let { destroyWebView(it) }
            t.webView = null; t.saved = null
            Thumbs.delete(this, t.key)
            t.screen?.let { sc -> sc.onHide(); webContainer.removeView(sc.root); sc.onDestroy() }
            t.screen = null
        }
        // 3. Remove Space, remap any PWAs bound to it, and pick a valid active Space + current tab.
        val (remappedApps, remappedCount) = WebApps.remapSpace(WebApps.decodeJson(Prefs.webAppsJson), sp.id)
        if (remappedCount > 0) Prefs.webAppsJson = WebApps.encodeJson(remappedApps)
        val remaining = spaces.filter { it.id != sp.id }
        spaces = Spaces.sanitizeSpaces(remaining)
        activeSpaceId = Spaces.nextActiveAfterDelete(activeSpaceId, sp.id, spaces)
        saveSpaces()
        // 4. Delete the isolated profile ONLY after every WebView on it has been destroyed;
        // retry shortly in case Chromium hasn't released the profile handle synchronously.
        if (profileToDelete != null && multiProfileOk) {
            runCatching {
                val store = ProfileStore.getInstance()
                if (profileToDelete in store.allProfileNames) store.deleteProfile(profileToDelete)
            }.onFailure { err ->
                android.util.Log.w("ORION", "Deferred deleteProfile($profileToDelete): ${err.message}")
            }
            main.postDelayed({ sweepOrphanSpaceProfiles() }, 500)
        }
        // 5. Remap history rows back to "default" so no orphaned space_id remains.
        runIo { Db.remapHistorySpace(sp.id, Spaces.DEFAULT_ID) }
        if (current == null || current !in tabs) {
            val target = spaceTabs(activeSpaceId).maxByOrNull { it.lastUsed }
                ?: openTab(HOME_URL, parent = null, spaceId = activeSpaceId, select = false, load = false, lazy = true)
            if (!wallet.showing) select(target)
        }
        saveTabs()
        if (wallet.showing) refreshWalletSpaceDeck() else updateIsland()
        island.flash("Deleted ${sp.name}")
    }

    private fun moveTabToSpace(t: Tab, targetSpace: Space) {
        if (t.incognito || t.spaceId == targetSpace.id) return
        val fromSpace = spaceById(t.spaceId)
        val fromIdx = spaces.indexOfFirst { it.id == fromSpace.id }
        val toIdx = spaces.indexOfFirst { it.id == targetSpace.id }
        val dir = if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) toIdx.compareTo(fromIdx) else 1
        val rebuild = Spaces.needsWebViewRebuild(fromSpace, targetSpace, t.incognito, multiProfileOk)

        fun applyMove() {
            t.spaceId = targetSpace.id
            if (rebuild) {
                t.webView?.let { destroyWebView(it) }
                t.webView = null
                t.saved = null
                t.trail = null
                t.upgradedHost = null
            }
            activeSpaceId = targetSpace.id
            saveSpaces()
            saveTabs()
            if (rebuild && t === current && t.internal == null) {
                val w = ensureWebView(t, loadUrl = true)
                if (w.parent == null) webContainer.addView(w, FrameLayout.LayoutParams(-1, -1))
                w.onResume()
            }
            updateIsland()
            island.flash("Moved to ${targetSpace.name}")
        }

        if (t === current && !wallet.showing && webContainer.width > 0) {
            val shift = dp(34).toFloat()
            webContainer.stopSprings()
            webContainer.animate().cancel()
            webContainer.animate()
                .translationX(-dir * shift)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .alpha(0.2f)
                .setDuration(130)
                .setInterpolator(Kit.EASE)
                .withEndAction {
                    applyMove()
                    webContainer.translationX = dir * shift
                    webContainer.scaleX = 0.94f
                    webContainer.scaleY = 0.94f
                    webContainer.alpha = 0.4f
                    webContainer.spring(Spring.TX, 0f, 360f, 0.78f)
                    webContainer.spring(Spring.SCALE_X, 1f, 360f, 0.78f)
                    webContainer.spring(Spring.SCALE_Y, 1f, 360f, 0.78f)
                    webContainer.spring(Spring.ALPHA, 1f, 400f, 1f)
                }
                .start()
        } else {
            applyMove()
        }
    }

    private fun promptAddToHomeScreen(t: Tab) {
        val w = t.webView ?: return
        val pageUrl = w.url?.takeIf { WebApps.isInstallableUrl(it) } ?: t.url
        if (t.incognito || !WebApps.isInstallableUrl(pageUrl)) {
            island.flash("Only HTTPS or local sites can be added")
            return
        }
        val fallbackName = (Kit.cleanTitle(t.title) ?: t.title).ifBlank { t.host?.removePrefix("www.") ?: "Web app" }
        val fallbackColor = if (t.color != 0) t.color else Palette.forHost(t.host)
        val fallbackFavicon = t.favicon
        val letter = t.letter
        val space = spaceById(t.spaceId)
        val profileName = profileNameFor(t)
        val pageOrigin = WebApps.originOf(pageUrl)
        val ua = w.settings.userAgentString
        island.flash("Reading app details…")

        val js = """
            (function(){
              var ml=document.querySelector('link[rel~="manifest"]');
              var tc=document.querySelector('meta[name="theme-color"]');
              var icons=[];
              document.querySelectorAll('link[rel~="apple-touch-icon"],link[rel~="icon"]').forEach(function(el){
                if(!el.href) return;
                var rel=(el.getAttribute('rel')||'').toLowerCase();
                var sz=el.getAttribute('sizes')||'';
                var tp=el.getAttribute('type')||'';
                var m=sz.match(/(\d+)\s*x\s*(\d+)/i);
                var n=m?Math.min(parseInt(m[1],10),parseInt(m[2],10)):(rel.indexOf('apple-touch-icon')>=0?180:0);
                icons.push({url:el.href,size:n,type:tp});
              });
              return JSON.stringify({
                manifest: ml&&ml.href?ml.href:'',
                theme: tc&&tc.content?tc.content:'',
                title: document.title||'',
                icons: icons
              });
            })()
        """.trimIndent()

        w.evaluateJavascript(js) { raw ->
            runIo {
                val meta = runCatching {
                    val unwrapped = org.json.JSONArray("[$raw]").optString(0)
                    JSONObject(unwrapped)
                }.getOrNull()
                val manifestUrl = meta?.optString("manifest")?.takeIf { it.isNotBlank() }
                    ?.let { WebApps.resolveSafeUrl(it, pageUrl) }
                val metaTheme = meta?.optString("theme")?.let { WebApps.parseHexColor(it) } ?: fallbackColor
                val metaTitle = meta?.optString("title")?.takeIf { it.isNotBlank() } ?: fallbackName
                val pageIcons = ArrayList<WebApps.IconCandidate>()
                meta?.optJSONArray("icons")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val u = WebApps.resolveSafeUrl(o.optString("url"), pageUrl) ?: continue
                        val tp = o.optString("type")
                        if (WebApps.isSvgIcon(u, tp)) continue
                        pageIcons += WebApps.IconCandidate(u, size = o.optInt("size", 0), maskable = false, type = tp, fromManifest = false)
                    }
                }
                val manifestData = if (manifestUrl != null) {
                    val bytes = WebViewSetup.fetchBytesBounded(manifestUrl, WebApps.MAX_MANIFEST_BYTES, pageOrigin, profileName, ua)
                    val json = bytes?.let { String(it, Charsets.UTF_8) }
                    if (json != null) {
                        WebApps.parseManifest(json, manifestUrl, pageUrl, metaTitle, metaTheme, pageIcons)
                    } else {
                        WebApps.fallbackManifest(pageUrl, metaTitle, metaTheme, pageIcons)
                    }
                } else {
                    WebApps.fallbackManifest(pageUrl, metaTitle, metaTheme, pageIcons)
                }

                var bestBmp: Bitmap? = null
                var bestMaskable = false
                for (cand in manifestData.icons.take(6)) {
                    val bytes = WebViewSetup.fetchBytesBounded(cand.url, WebApps.MAX_ICON_BYTES, pageOrigin, profileName, ua) ?: continue
                    val decoded = WebViewSetup.decodeSafeBitmap(bytes, maxDimOut = 512) ?: continue
                    bestBmp = decoded
                    bestMaskable = cand.maskable
                    break
                }
                val adaptive = WebViewSetup.buildAdaptiveIcon(bestBmp ?: fallbackFavicon, bestMaskable, letter, manifestData.themeColor)
                if (bestBmp != null && bestBmp !== fallbackFavicon) bestBmp.recycle()

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    showInstallWebAppSheet(manifestData, adaptive, space)
                }
            }
        }
    }

    private fun showInstallWebAppSheet(manifest: WebApps.ManifestData, adaptiveIcon: Bitmap, space: Space) {
        val col = Kit.Colors(this)
        val host = runCatching { Uri.parse(manifest.startUrl).host?.removePrefix("www.") }.getOrNull() ?: manifest.startUrl
        val spaceLabel = if (space.isolated) "${space.name} · Isolated cookies" else space.name
        val s = Sheet(this, "Add to Home screen", "$host · $spaceLabel")

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
        }
        val iconView = android.widget.ImageView(this).apply {
            setImageBitmap(adaptiveIcon)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
            }
            clipToOutline = true
        }
        val nameInput = EditText(this).apply {
            setText(manifest.name)
            setSelection(text.length)
            hint = "App name"
            setTextColor(col.ink)
            setHintTextColor(col.soft)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(col.raised)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(WebApps.MAX_NAME_LEN))
        }
        row.addView(iconView, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(14) })
        row.addView(nameInput, LinearLayout.LayoutParams(0, -2, 1f))
        s.add(row)

        s.buttons("Cancel", "Add") {
            val cleanName = WebApps.sanitizeName(nameInput.text.toString())
            val existing = WebApps.decodeJson(Prefs.webAppsJson)
            val incoming = WebApp(
                id = WebViewSetup.makeRandomId(),
                name = cleanName,
                startUrl = manifest.startUrl,
                scope = manifest.scope,
                themeColor = manifest.themeColor,
                backgroundColor = manifest.backgroundColor,
                display = manifest.display,
                spaceId = space.id,
                createdAt = System.currentTimeMillis(),
            )
            val (mergedList, savedPreIcon) = WebApps.upsert(existing, incoming)
            val iconPath = runCatching { WebViewSetup.saveIconPng(this, savedPreIcon.id, adaptiveIcon) }.getOrDefault("")
            val savedApp = savedPreIcon.copy(iconPath = iconPath)
            val finalList = mergedList.map { if (it.id == savedApp.id) savedApp else it }
            Prefs.webAppsJson = WebApps.encodeJson(finalList)
            val pinned = WebViewSetup.pinShortcut(this, savedApp, adaptiveIcon)
            island.flash(if (pinned) "Added ${savedApp.name}" else "Saved in Settings · Web apps")
        }
        s.show()
    }

    private fun openMoveTabToSpaceSheet(t: Tab) {
        val s = Sheet(this, "Move to Space", t.displayTitle)
        spaces.forEach { sp ->
            val sub = when {
                sp.id == t.spaceId -> "Current space"
                sp.isolated -> "Isolated cookies (reloads tab)"
                else -> "Grouped tabs"
            }
            s.option(sp.name, sub, if (sp.isolated) R.drawable.ic_shield else R.drawable.ic_tabs) {
                moveTabToSpace(t, sp)
            }
        }
        s.option("New space", "Create and move here", R.drawable.ic_plus) {
            openCreateSpaceSheet { created -> moveTabToSpace(t, created) }
        }
        s.show()
    }

    private fun openLinkInSpaceSheet(url: String, parent: Tab) {
        val s = Sheet(this, "Open in Space", Uri.parse(url).host?.removePrefix("www.") ?: url)
        spaces.forEach { sp ->
            val sub = if (sp.isolated) "Isolated cookies & storage" else "Grouped tabs"
            s.option(sp.name, sub, if (sp.isolated) R.drawable.ic_shield else R.drawable.ic_tabs) {
                openTab(url, parent = parent, incognito = false, select = true, spaceId = sp.id)
            }
        }
        s.show()
    }

    /** Reads theme-color and word count once a page has loaded. */
    private fun readPageInfo(t: Tab, w: WebView) {
        // bg: computed body/html background (walking up past transparent layers), reported
        // to the island. Read once per load, never on scroll.
        // Word count via a bounded text-node walk, not innerText: innerText
        // forces layout and serialises the whole body before the slice, at
        // commit and again at finish — a hitch if the user starts scrolling
        // as the page lands. The walk stops at the same 120k cap and never
        // touches layout; script/style text is skipped like innerText did.
        val js = "(function(){var m=document.querySelector('meta[name=\"theme-color\"]');" +
            "function bg(e){while(e){var c=getComputedStyle(e).backgroundColor;var n=c.match(/[\\d.]+/g);" +
            "if(n&&(n.length<4||+n[3]>0.5))return c;e=e.parentElement}return ''}" +
            "var b=bg(document.body)||bg(document.documentElement);" +
            "var w=0,chars=0;" +
            "if(document.body){var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);" +
            "var nd;while((nd=tw.nextNode())&&chars<120000){var pn=nd.parentNode;" +
            "if(pn&&(pn.tagName==='SCRIPT'||pn.tagName==='STYLE'||pn.tagName==='NOSCRIPT'||pn.tagName==='TEMPLATE'))continue;" +
            "var tx=nd.nodeValue||'';chars+=tx.length;" +
            "var parts=tx.split(/\\s+/);for(var i=0;i<parts.length;i++)if(parts[i])w++;}}" +
            "var g=document.querySelector('meta[property=\"og:image\"],meta[name=\"twitter:image\"],meta[property=\"og:image:url\"]');" +
            "return JSON.stringify({c:m?m.content:'',b:b,w:w,g:g?g.content:''});})()"
        val urlAtStart = t.url
        w.evaluateJavascript(js) { res ->
            if (t.url != urlAtStart) return@evaluateJavascript  // page moved on; stale info
            runCatching {
                val o = JSONObject(JSONTokener(res).nextValue() as String)
                t.readMinutes = (o.optInt("w") / 230).coerceAtLeast(0)
                val c = parseCssColor(o.optString("c"))
                // no painted background = white, like any browser (see onPageCommitVisible)
                t.pageBg = parseCssColor(o.optString("b")) ?: c ?: Color.WHITE
                t.color = if (c != null && Palette.usable(c)) c else Palette.forHost(t.host)
                if (t === current) updateIsland()
                // Only videos get a picture in the pill (a page's share image reads as a blur there).
                val g = videoThumb(t.url)
                if (!t.incognito && g != null && g != t.artUrl) loadArt(t, g)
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

    private fun runIo(task: () -> Unit) {
        if (isDestroyed || io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun readBounded(inp: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Fetch the page picture, small: it only fills a 54×30 dp tile. */
    private fun loadArt(t: Tab, url: String) {
        t.artUrl = url
        runIo {
            val bmp = runCatching {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                try {
                    c.connectTimeout = 5000; c.readTimeout = 6000
                    c.setRequestProperty("User-Agent", mobileUA)
                    val ct = c.contentType?.lowercase().orEmpty()
                    if (ct.isNotEmpty() && !ct.startsWith("image/")) return@runCatching null
                    val bytes = c.inputStream.use { readBounded(it, 2 * 1024 * 1024) } ?: return@runCatching null
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    var s = 1; while (o.outWidth / (s * 2) >= 512) s *= 2
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = s })
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
            main.post { if (!isDestroyed && t.artUrl == url) { t.art = bmp; if (t === current) updateIsland(); if (t === mediaTab) updateMediaIsland() } }
        }
    }

    private fun parseCssColor(s: String): Int? {
        val v = s.trim()
        if (v.isEmpty() || v.equals("transparent", ignoreCase = true)) return null
        Regex("rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)(?:\\s*,\\s*([0-9.]+))?").find(v)?.let {
            val r = it.groupValues[1].toInt()
            val g = it.groupValues[2].toInt()
            val b = it.groupValues[3].toInt()
            val a = it.groupValues[4].takeIf { s -> s.isNotEmpty() }?.toFloatOrNull() ?: 1f
            if (a < 0.85f) return null
            return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }
        return runCatching { Color.parseColor(if (v.length == 4 && v.startsWith("#")) "#" + v.drop(1).map { "$it$it" }.joinToString("") else v) }.getOrNull()
    }

    /** Feeds the home screen widgets. Answers only while this tab shows the home page. */
    /** A favourite is a site, named after it: "en.wikipedia.org" → Wikipedia, "m.youtube.com" → Youtube. */
    private fun favName(u: String, title: String): String {
        if (title.isNotBlank()) return title
        val h = Uri.parse(u).host?.removePrefix("www.") ?: u
        return h.split('.').let { p -> if (p.size > 2 && (p[0].length <= 2 || p[0] == "mobile")) p[1] else p[0] }.replaceFirstChar { it.uppercase() }
    }

    private fun favJson(u: String, title: String): JSONObject {
        val h = Uri.parse(u).host?.removePrefix("www.") ?: u
        val name = favName(u, title)
        return JSONObject().put("u", u).put("n", name).put("c", String.format("#%06X", Palette.forHost(h) and 0xFFFFFF))
            .put("l", name.first().uppercase())
    }

    private fun refreshHome(t: Tab) { t.webView?.evaluateJavascript("window.orionRefresh&&orionRefresh()", null) }

    /** The home's edit sheet: your favourite sites (add by name + address) and the widget stack. */
    private fun editHomeSheet(t: Tab) {
        t.webView?.let { Haptics.long(it) }
        val c = Kit.Colors(this)
        val s = Sheet(this, "Your home", "Tap to add or remove")
        fun head(txt: String) = Kit.text(this, txt, 11f, c.soft, Kit.FUNKY).apply { letterSpacing = 0.18f; setPadding(dp(20), dp(14), 0, dp(10)) }
        fun bounce(v: View) { v.spring(Spring.SCALE_X, 1f, from = 0.82f, damping = 0.35f); v.spring(Spring.SCALE_Y, 1f, from = 0.82f, damping = 0.35f) }

        // favourites: the same tiles as on the home screen, plus a dashed "+" tile
        s.add(head("FAVOURITES"))
        val favRow = LinearLayout(this).apply { setPadding(dp(16), 0, dp(16), dp(4)) }
        Prefs.favs.forEach { (u, name) ->
            val h = Uri.parse(u).host?.removePrefix("www.") ?: u
            favRow.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                addView(Kit.text(context, favName(u, name).first().uppercase(), 16f, Color.WHITE, Kit.FUNKY).apply {
                    gravity = Gravity.CENTER; background = app.ember.browser.ui.rounded(Palette.forHost(h), dp(12).toFloat())
                }, LinearLayout.LayoutParams(dp(52), dp(38)))
                addView(Kit.text(context, favName(u, name), 10f, c.soft), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(5) })
                setOnClickListener { bounce(it); Prefs.setFav(u, name, false); it.animate().alpha(0f).scaleX(0.3f).scaleY(0.3f).setDuration(220).withEndAction { favRow.removeView(it) }.start() }
            }, LinearLayout.LayoutParams(dp(60), -2).apply { marginEnd = dp(6) })
        }
        if (Prefs.favs.size < Prefs.MAX_FAVS) favRow.addView(FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(2), c.soft, dp(5).toFloat(), dp(4).toFloat()) }
            addView(Kit.icon(context, R.drawable.ic_plus, c.ink, 20f), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { bounce(it); s.dismiss(); addFavSheet(t) }
        }, LinearLayout.LayoutParams(dp(52), dp(38)))
        s.add(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(favRow) })

        // widgets: chunky tiles, glowing in the sky's colours when on
        s.add(head("WIDGETS"))
        val icons = mapOf("crushed" to R.drawable.ic_shield, "moon" to R.drawable.ic_moon, "note" to R.drawable.ic_file, "back" to R.drawable.ic_history, "later" to R.drawable.ic_bookmark)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), dp(6)) }
        Prefs.WIDGETS.chunked(2).forEach { pair ->
            val row = LinearLayout(this)
            pair.forEach { (id, label) ->
                val sky = Kit.sky()
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16))
                    val glyph = Kit.icon(context, icons[id] ?: R.drawable.ic_sparkles, c.ink, 24f)
                    val name = Kit.text(context, label, 14f, c.ink, Kit.FUNKY, lines = 2)
                    addView(glyph, LinearLayout.LayoutParams(dp(24), dp(24)))
                    addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
                    addView(name)
                    fun paint(on: Boolean) {
                        background = if (on) android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(sky[0], sky[1])).apply { cornerRadius = dp(22).toFloat() }
                            else app.ember.browser.ui.rounded(c.raised, dp(22).toFloat())
                        val ink = if (on) Color.WHITE else c.ink
                        name.setTextColor(ink); glyph.imageTintList = android.content.res.ColorStateList.valueOf(ink)
                    }
                    paint(Prefs.widgetOn(id))
                    setOnClickListener { val on = !Prefs.widgetOn(id); Prefs.setWidget(id, on); paint(on); bounce(it); Haptics.tap(it) }
                }
                row.addView(tile, LinearLayout.LayoutParams(0, dp(108), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            grid.addView(row)
        }
        s.add(grid)
        s.onClose { refreshHome(t) }.show()
    }

    /** Two fields, nothing else: what to call it, and where it goes. */
    private fun addFavSheet(t: Tab) {
        val c = Kit.Colors(this)
        fun field(hint: String, type: Int) = android.widget.EditText(this).apply {
            this.hint = hint; setSingleLine(); textSize = 15f; inputType = type
            setTextColor(c.ink); setHintTextColor(c.soft); typeface = Kit.MEDIUM
            background = app.ember.browser.ui.rounded(c.raised, resources.displayMetrics.density * 18); setPadding(dp(16), 0, dp(16), 0)
        }
        val name = field("Name", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        val url = field("Address, like youtube.com", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val lp = { LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(dp(16), dp(8), dp(16), 0) } }
        Sheet(this, "Add a site").add(name, lp()).add(url, lp()).buttons("Cancel", "Add") {
            var u = url.text.toString().trim()
            if (u.isEmpty()) return@buttons
            if (!u.contains("://")) u = "https://$u"
            val n = name.text.toString().trim().ifEmpty { favName(u, "") }
            if (!Prefs.setFav(u, n, true)) toast("Your home holds ${Prefs.MAX_FAVS} sites")
            refreshHome(t)
        }.show()
        name.requestFocus()
    }

    private fun toast(msg: String) = island.flash(msg)

    private inner class HomeBridge(val t: Tab) {
        private fun ok() = t.pageUrl == HOME_URL && t.url == HOME_URL && t.mainNavUrl == HOME_URL

        private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

        @JavascriptInterface
        fun data(): String {
            if (!ok()) return "{}"
            val o = JSONObject()
            o.put("incognito", t.incognito)
            o.put("theme", Palette.theme.name.lowercase())
            o.put("is24h", android.text.format.DateFormat.is24HourFormat(this@BrowserActivity))
            o.put("clock", if (t.incognito) "" else Prefs.homeClock)
            o.put("note", if (t.incognito) "" else Prefs.homeNote)
            o.put("widgets", JSONArray(Prefs.WIDGETS.map { it.first }.filter { Prefs.widgetOn(it) }))
            // read-later is saved browsing, like favourites: never shown in incognito
            o.put("later", JSONArray(if (t.incognito) emptyList<JSONObject>() else Prefs.readLater.take(3).map { JSONObject().put("u", it.first).put("t", it.second) }))
            o.put("laterN", if (t.incognito) 0 else Prefs.readLater.size)
            o.put("accent", hex(Palette.ACCENT))
            o.put("blocked", Prefs.totalBlocked + sessionBlocked.get())
            val e = Prefs.searchEngine
            o.put("engine", JSONObject().put("label", e.label).put("letter", e.letter).put("color", hex(e.color)).put("icon", e.icon))
            val favs = JSONArray()
            if (!t.incognito) Prefs.favs.forEach { (u, title) -> favs.put(favJson(u, title)) }
            o.put("favs", favs)
            // other open tabs, newest first (collected on the main thread)
            val latch = java.util.concurrent.CountDownLatch(1)
            val tabsRef = java.util.concurrent.atomic.AtomicReference(JSONArray())
            runOnUiThread {
                val arr = JSONArray()
                tabs.filter { it !== t && !it.isHome && it.incognito == t.incognito && it.spaceId == t.spaceId }.reversed().take(8).forEach {
                    arr.put(JSONObject().put("id", it.id).put("t", it.displayTitle).put("l", it.letter)
                        .put("c", hex(if (it.color != 0) it.color else Palette.forHost(it.host))))
                }
                tabsRef.set(arr)
                latch.countDown()
            }
            latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            o.put("tabs", tabsRef.get())
            return o.toString()
        }

        @JavascriptInterface
        fun search() { if (ok()) runOnUiThread { if (t === current) island.openAddress("") } }

        @JavascriptInterface
        fun tick() { if (ok()) runOnUiThread { t.webView?.let { Haptics.threshold(it) } } }

        /** Hold on the home screen: pick favourite sites and widgets. */
        @JavascriptInterface
        fun editHome() { if (ok()) runOnUiThread { editHomeSheet(t) } }

        /** Hold on a favourite: open it, or take it off the home screen. */
        @JavascriptInterface
        fun favMenu(url: String) {
            if (!ok()) return
            runOnUiThread {
                t.webView?.let { Haptics.long(it) }
                val name = Prefs.favs.firstOrNull { it.first == url }?.second ?: url
                Sheet(this@BrowserActivity, favName(url, name), Uri.parse(url).host?.removePrefix("www."))
                    .option("Open in new tab", null, R.drawable.ic_plus) { openTab(url) }
                    .option("Remove from home", null, R.drawable.ic_trash) { Prefs.setFav(url, name, false); refreshHome(t) }
                    .show()
            }
        }

        /** The sticky note is being written: the pill steps aside so the note has the room. */
        @JavascriptInterface
        fun noting(on: Boolean) { if (ok()) runOnUiThread {
            island.animate().alpha(if (on) 0f else 1f).setDuration(160).withEndAction { island.visibility = if (on) View.INVISIBLE else View.VISIBLE }.start()
            if (!on) island.visibility = View.VISIBLE
        } }

        @JavascriptInterface
        fun setClock(style: String) {
            if (!ok() || t.incognito) return
            if (style !in setOf("stack", "bubble", "breathe", "neon", "serif", "mono", "retro")) return
            Prefs.homeClock = style
        }

        @JavascriptInterface
        fun setNote(text: String) {
            if (!ok() || t.incognito) return
            Prefs.homeNote = text.take(20_000)
        }

        /** A read-later page tapped on the home widget: open it here and take it off the list. */
        @JavascriptInterface
        fun later(url: String) { if (ok() && !t.incognito) runOnUiThread {
            Prefs.readLater = Prefs.readLater.filter { it.first != url }
            current?.let { load(it, url) }
        } }

        @JavascriptInterface
        fun tab(id: Long) { if (ok()) runOnUiThread { tabs.firstOrNull { it.id == id }?.let { select(it) } } }
    }

    private inner class ScrollBridge(val t: Tab) {
        @JavascriptInterface fun top(b: Boolean) { t.atTop = b }
        // Inner scrollers (and every subframe) report per animation frame; coalesce
        // into one UI-thread post with the summed delta and the latest position.
        private var pendY = 0.0
        private var pendDy = 0.0
        private var pendP = 0.0
        private var pendPosted = false
        @JavascriptInterface fun scroll(yCss: Double, dyCss: Double, progress: Double) {
            if (!yCss.isFinite() || !dyCss.isFinite() || !progress.isFinite()) return
            synchronized(this) {
                pendY = yCss; pendDy += dyCss; pendP = progress
                if (pendPosted) return
                pendPosted = true
            }
            runOnUiThread {
                val y: Double; val dy: Double; val p: Double
                synchronized(this) { y = pendY; dy = pendDy; p = pendP; pendDy = 0.0; pendPosted = false }
                val w = t.webView ?: return@runOnUiThread
                if (t === current) { lastPageScrollAt = SystemClock.uptimeMillis(); ScrollDiag.onScroll() }
                island.pageScrolled()  // inner-scroller sites never fire WebView scroll
                val d = resources.displayMetrics.density
                onScrollDelta(t, w, (y * d).toInt(), (dy * d).toInt(), p.toFloat().coerceIn(0f, 1f))
            }
        }
        @JavascriptInterface fun barColor(css: String) {
            val col = parseCssColor(css) ?: return
            runOnUiThread {
                t.bottomBarColor = col
                if (t === current && liftPx > 0) updateBottomStripColor(true)
            }
        }
    }

    /**
     * Called from focus.js when a genuine tap puts focus in an editable. Some sites focus
     * their editor from a click handler (programmatic focus), which WebView does not reward
     * with a keyboard, unlike a direct tap-focus in a plain <input>. Explicitly showing the
     * IME for this WebView makes those editors behave like plain inputs, on every site.
     */
    private inner class FocusBridge(val t: Tab) {
        @JavascriptInterface fun tapEdit() {
            main.post {
                val w = t.webView ?: return@post
                w.requestFocus()
                getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(w, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    /**
     * Docked by default, collapse while reading: reserve a sleek 60dp strip colored to match
     * the page's bottom edge whenever the pill is at rest, and collapse to edge-to-edge while
     * scrolling down to read. A position set in the menu (Prefs.pillUp) is global — the same
     * on every tab, window and site — and reading-collapse never overrides it.
     */
    private var liftPx = 0
    private var barInsetPx = 0
    private var barInsetAnim: android.animation.ValueAnimator? = null
    private var bottomStripColor = 0
    private var bottomStripAnim: android.animation.ValueAnimator? = null
    private var imeOpen = false
    // Lift flip-flop guard: changing barInsetPx resizes the WebView, which fires scroll/layout
    // events that can re-enter updateLift() with the opposite answer. A 900ms cooldown (with a
    // deferred re-check) makes a resize-driven toggle loop impossible.
    private var liftOn = false
    private var lastLiftFlipAt = 0L
    private var barInsetEndedAt = 0L
    private val liftRetry = Runnable { updateLift(animated = true) }
    // Reading-mini toggles mid-scroll must not resize the WebView mid-scroll:
    // shrinking/expanding the pill changed barInsetPx at once, so Blink got a
    // viewport resize (reflow + scroll-anchor jump) under the user's finger —
    // the visible jitter/stuck step on every shrink and expand. The pill
    // itself still shrinks immediately; only the reserved strip follows once
    // scrolling settles, animated, behind the sliding bottom strip.
    private var lastPageScrollAt = 0L
    private val liftSettle = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (userTouching || now - lastPageScrollAt < 350L) {
                main.postDelayed(this, 200L)
            } else updateLift(animated = true)
        }
    }
    private fun scheduleLiftSettle() {
        main.removeCallbacks(liftSettle)
        main.postDelayed(liftSettle, 400L)
    }
    private var readAccumPx = 0
    private var lastReadToggleAt = 0L
    // Real user scroll tracking: endless-loading pages (Reddit feeds etc.) generate layout-shift
    // scroll events with no finger down; those must never drive shrink/mini detection.
    private var userTouching = false
    private var lastUserTouchAt = 0L
    internal fun applyLift() = updateLift()
    private fun updateLift(animated: Boolean = false) {
        // A direct call (tab switch, menu, Settings, settle) supersedes any
        // pending scroll-settle deferral.
        main.removeCallbacks(liftSettle)
        // While the keyboard is open, freeze the inset as-is so the WebView isn't resized
        // under the IME (some editors blur on every resize). Closing it re-runs this.
        if (imeOpen) return
        val t = current
        // A position the user set is fixed everywhere: reading-collapse must not
        // override it (that was the pill jumping down on scroll and back up after).
        // Only when never set does the auto dock/collapse behaviour run.
        val set = Prefs.pillUp
        val on = t != null &&
            !t.isHome &&
            t.internal == null &&
            customView == null &&
            (set ?: ((Prefs.liftFor(t.host) ?: Prefs.liftPage) && !island.isReading))
        // Unified pill: reserved strip follows the dock height/gap settings.
        val clearance = dp(app.ember.browser.ui.NavigationLayout.clearance(true, Prefs.dockHeight, Prefs.dockGap))
        val want = if (on) clearance else 0
        if (on == liftOn && barInsetPx == want) {
            main.removeCallbacks(liftRetry)
            updateBottomStripColor(liftOn)
            return
        }
        val now = SystemClock.uptimeMillis()
        val sinceFlip = now - lastLiftFlipAt
        // Only the auto reading-collapse (animated) waits out the flip-flop cooldown;
        // a set position / tab switch / menu toggle snaps straight there, no delay.
        if (animated && on != liftOn && sinceFlip < 900L) {
            main.removeCallbacks(liftRetry)
            main.postDelayed(liftRetry, 900L - sinceFlip)
            return
        }
        liftOn = on
        lastLiftFlipAt = now
        liftPx = want
        updateBottomStripColor(on)
        barInsetAnim?.cancel()
        // Only the auto reading-collapse animates (GPU translationY slide, one
        // WebView resize). A set position, tab switch, page load, menu toggle,
        // keyboard/fullscreen return all snap straight there — no slide, no
        // bounce, the pill is simply where it was put.
        if (!animated) {
            barInsetAnim = null
            if (::bottomStrip.isInitialized) bottomStrip.translationY = 0f
            if (barInsetPx != want) ScrollDiag.liftResize()
            barInsetPx = want
            applyInsets(insetTop, insetBottom, insetNav)
            return
        }
        barInsetAnim = null
        val stripH = insetNav + clearance
        if (!::bottomStrip.isInitialized || stripH <= 0) {
            if (::bottomStrip.isInitialized) bottomStrip.translationY = 0f
            barInsetPx = want
            applyInsets(insetTop, insetBottom, insetNav)
            barInsetEndedAt = SystemClock.uptimeMillis()
            return
        }
        val blp = bottomStrip.layoutParams as FrameLayout.LayoutParams
        if (blp.height != stripH) { blp.height = stripH; bottomStrip.layoutParams = blp }
        bottomStrip.visibility = View.VISIBLE
        val fromY = if (want == 0) bottomStrip.translationY.coerceIn(0f, stripH.toFloat())
            else if (barInsetPx == 0 && bottomStrip.translationY == 0f) stripH.toFloat()
            else bottomStrip.translationY.coerceIn(0f, stripH.toFloat())
        val toY = if (want == 0) stripH.toFloat() else 0f
        var canceled = false
        val anim = android.animation.ValueAnimator.ofFloat(fromY, toY).apply {
            duration = if (want == 0) 180 else 240
            interpolator = if (want == 0) android.view.animation.AccelerateInterpolator()
                else android.view.animation.DecelerateInterpolator()
            addUpdateListener { bottomStrip.translationY = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    canceled = true
                    bottomStrip.translationY = 0f
                    if (barInsetAnim === animation) barInsetAnim = null
                }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (canceled) return
                    if (barInsetAnim === animation) barInsetAnim = null
                    if (want == 0) {
                        bottomStrip.visibility = View.GONE
                        bottomStrip.translationY = 0f
                        barInsetEndedAt = SystemClock.uptimeMillis()
                    } else if (!imeOpen && liftOn) {
                        bottomStrip.translationY = 0f
                        barInsetPx = want
                        applyInsets(insetTop, insetBottom, insetNav)
                        barInsetEndedAt = SystemClock.uptimeMillis()
                    }
                }
            })
        }
        barInsetAnim = anim
        if (want == 0) {
            // Single-shot WebView resize behind the opaque sliding strip (no per-frame Blink reflow).
            barInsetPx = 0
            applyInsets(insetTop, insetBottom, insetNav)
        }
        anim.start()
    }

    private fun updateBottomStripColor(visible: Boolean) {
        if (!::bottomStrip.isInitialized) return
        val t = current
        val target = if (visible) (t?.bottomBarColor ?: Palette.SOLID) else Palette.SOLID
        val lightStrip = Kit.luminance(target) > 0.6
        if (::bottomStripLine.isInitialized) {
            bottomStripLine.setBackgroundColor(if (lightStrip) 0x1A000000 else 0x1FFFFFFF)
        }
        // Keep the system gesture bar icon contrast aligned with the bottom strip (or app theme when hidden).
        val navLight = if (visible && !imeOpen) lightStrip else Palette.light
        if (Build.VERSION.SDK_INT >= 30) {
            val m = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (navLight) m else 0, m)
        }
        if (bottomStripColor == target) return
        val from = if (bottomStripColor == 0) target else bottomStripColor
        bottomStripColor = target
        bottomStripAnim?.cancel()
        bottomStripAnim = android.animation.ValueAnimator.ofArgb(from, target).apply {
            duration = 200
            addUpdateListener { bottomStrip.setBackgroundColor(it.animatedValue as Int) }
            start()
        }
    }


    private inner class MediaBridge(val t: Tab) {
        /** Is background play on? (media.js then keeps the page thinking it's on screen) */
        @JavascriptInterface fun bg() = Prefs.mediaPopup
        @JavascriptInterface fun video(w: Int, h: Int) { t.videoW = w; t.videoH = h }

        @JavascriptInterface
        fun state(playing: Boolean, title: String) {
            runOnUiThread {
                if (tabs.indexOf(t) < 0) return@runOnUiThread
                if (playing) {
                    mediaNavStop?.let(main::removeCallbacks); mediaNavStop = null
                    if (mediaTab !== t) { mediaPosMs = 0L; mediaDurMs = 0L; mediaRate = 1f }
                    mediaTab = t; mediaTitle = title; mediaPlaying = true
                } else if (mediaTab === t) {
                    mediaPlaying = false; mediaTitle = title
                }
                updateMediaIsland()
            }
        }

        @JavascriptInterface
        fun progress(posMs: Long, durMs: Long, rate: Double) {
            runOnUiThread {
                if (mediaTab !== t || tabs.indexOf(t) < 0) return@runOnUiThread
                mediaPosMs = posMs.coerceAtLeast(0L)
                mediaDurMs = durMs.coerceAtLeast(0L)
                mediaRate = if (rate.isFinite() && rate > 0.0) rate.toFloat() else 1f
                if (Prefs.mediaPopup && !t.incognito) {
                    MediaService.updateProgress(this@BrowserActivity, mediaPosMs, mediaDurMs, mediaRate, owner = this@BrowserActivity)
                }
            }
        }

        /** Artwork the page publishes for what is playing (any music/video site): it beats any guess. */
        @JavascriptInterface
        fun art(url: String) {
            runOnUiThread {
                if (t.incognito || !url.startsWith("http") || url == t.artUrl) return@runOnUiThread
                loadArt(t, url)
            }
        }
    }

    private var lastPopupFlashAt = 0L
    private fun flashPopupBlocked(parent: Tab?) {
        if (isFinishing || isDestroyed) return
        parent?.blocked?.incrementAndGet()
        sessionBlocked.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        if (now - lastPopupFlashAt >= 2500L) {
            lastPopupFlashAt = now
            island.flash("Blocked popup")
        }
    }

    private inner class Client(val t: Tab) : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val uri = req.url
            if (req.isForMainFrame) {
                t.mainNavUrl = uri.toString()
                // Redirect hops reach here but may not re-fire onPageStarted: without
                // this, a chain landing on an identity host (site -> accounts.google.com)
                // kept the first host's blocked policy and its session-rotation frame
                // stayed blocked — the "logged out after some days" path.
                applyCookiePolicy(view, t.incognito, uri.host, profileNameFor(t))
            }
            // Catch JS window.open / click-hijack popunders on a freshly spawned popup tab before committing.
            val opener = t.popupOpenerUrl
            if (req.isForMainFrame && opener != null && Prefs.popupBlockerEnabled) {
                val targetUrl = uri.toString()
                val expected = t.expectedPopupUrl
                val openerHost = runCatching { Uri.parse(opener).host }.getOrNull()
                val targetHost = uri.host
                val expectedHost = expected?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                // Click-hijack detection: user tapped a real <a target="_blank" href="expected">,
                // yet JS steered the popup to a totally different third-party domain (not a 302 redirect).
                val hijacked = !req.isRedirect &&
                    expectedHost != null && targetHost != null &&
                    UserClient.siteKey(targetHost) != UserClient.siteKey(expectedHost) &&
                    (openerHost == null || UserClient.siteKey(targetHost) != UserClient.siteKey(openerHost))
                if (Adblock.shouldBlockPopup(targetUrl, opener) || hijacked) {
                    val parent = tabs.firstOrNull { it.id == t.parentId }
                    t.popupOpenerUrl = null
                    t.expectedPopupUrl = null
                    flashPopupBlocked(parent)
                    if (hijacked && !Adblock.shouldBlockPopup(expected, opener)) {
                        // Send the user straight to the genuine link they actually tapped.
                        t.url = expected; t.pageUrl = expected; t.mainNavUrl = expected
                        main.post { if (t.webView === view) view.loadUrl(expected) }
                    } else {
                        main.post { closeTab(t) }
                    }
                    return true
                }
            }
            // A genuine tap/link navigation cancels the back-bounce window below: result
            // links often arrive via a redirect (google.com/goto?...), whose second request
            // has no gesture flag — without this, tapping a result within 2.5s of Back was
            // mistaken for a back-landing bounce and sent the tab straight back to Home.
            if (req.isForMainFrame && req.hasGesture()) t.backAt = 0
            // Back landed on a redirect page that sends us straight on again (or to an app):
            // skip past it instead of looping or asking to open the app.
            if (req.isForMainFrame && !req.hasGesture() && SystemClock.uptimeMillis() - t.backAt < 2500) {
                t.backAt = 0
                main.post { if (view.canGoBack()) { t.backAt = SystemClock.uptimeMillis(); view.goBack() } else if (!back(t)) moveTaskToBack(true) }
                return true
            }
            // Popup/popunder gate: a tab a page opened must pass the filter lists
            // before it lands, and so must its redirect/JS hops; an ordinary tab
            // that just opened a popup must not swap itself to an ad either.
            // A legit target=_blank (download host…) only dies if a list matches.
            if (req.isForMainFrame && mainFrameGate(t, uri.toString(), req.method ?: "GET",
                    req.hasGesture(), req.isRedirect)) return true
            // window.open('data:…') / file: / javascript: in a popup tab: the scheme
            // is refused below, but the blank popup tab must not be left behind.
            if (req.isForMainFrame && t.scriptOpened && t.popupLandedAt == 0L &&
                uri.scheme?.lowercase() in BLOCKED_NAV_SCHEMES) {
                if (Prefs.popupBlockerEnabled) blockPopup(t)
                else main.post { if (t in tabs) closeTab(t) }
                return true
            }
            if (req.isForMainFrame && uri.scheme == "http" && req.method == "GET") {
                // A site that redirects https back to http doesn't have a working secure version.
                if (req.isRedirect && t.upgradedHost == uri.host) {
                    uri.host?.let { h -> if (!t.incognito) Prefs.setHttpOnly(h) else incogSessionHttp += sessionHttpEntry(h, t) }
                    t.upgradedHost = null; return false
                }
                val up = upgrade(t, uri.toString())
                if (up != uri.toString()) { main.post { if (t.webView === view) view.loadUrl(up) }; return true }
            }
            if (req.isForMainFrame && uri.host?.endsWith(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) == true) {
                val extId = uri.host!!.removeSuffix(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)
                val target = app.ember.browser.ext.Extensions.list()
                    .firstOrNull { it.row.id == extId && app.ember.browser.ext.Extensions.running(it) }
                if (target != null) {
                    val path = uri.path?.trimStart('/').orEmpty() +
                        (uri.encodedQuery?.let { "?$it" } ?: "") +
                        (uri.encodedFragment?.let { "#$it" } ?: "")
                    val blankPopupTab = t.url.isEmpty()
                    main.post {
                        openExtPopup(target, path)
                        if (blankPopupTab && t in tabs) closeTab(t)
                    }
                    return true
                }
            }
            if (req.isForMainFrame && app.ember.browser.ext.ExtMeta.isUserScriptUrl(uri.toString())) {
                installExtensionUrl(uri.toString())
                return true
            }
            if (uri.scheme?.lowercase() in BLOCKED_NAV_SCHEMES) return true
            if (isWebScheme(uri.scheme)) {
                if (req.isForMainFrame && req.method == "GET" && !req.isRedirect) {
                    app.ember.browser.ext.Extensions.dnrMainFrameRedirect(uri.toString(), t.pageUrl, t.incognito)?.let { nextUrl ->
                        main.post { if (t.webView === view) view.loadUrl(nextUrl) }
                        return true
                    }
                    val dstHost = uri.host
                    val wantDesktop = DesktopNavigation.useDesktop(Prefs.isDesktopFor(dstHost), t.desktop, followingLink = true)
                    val resolved = resolveClient(dstHost, wantDesktop)
                    if (resolved.userAgent != view.settings.userAgentString || resolved.desktopViewport != t.desktop) {
                        val nextUrl = uri.toString()
                        main.post {
                            if (t.webView === view) {
                                applyDesktop(t, wantDesktop, dstHost)
                                view.loadUrl(nextUrl)
                            }
                        }
                        return true
                    }
                }
                return false
            }
            leaveForApp(t, view, uri.toString())
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            // Third-party policy follows the top page: an identity site's embedded
            // login frame must work even while tracker cookies stay blocked elsewhere.
            applyCookiePolicy(view, t.incognito, Uri.parse(url).host, profileNameFor(t))
            val sameHost = Uri.parse(url).host == t.host
            if (!url.startsWith("file:///android_asset/") || url == HOME_URL) {
                t.url = url; t.pageUrl = url; t.mainNavUrl = url
            }
            // Persist the new address now: doUpdateVisitedHistory compares against
            // t.url, which is already this URL, so its changed-check never saved a
            // plain navigation — a kill before onPause restored the previous page.
            if (!t.incognito && t in tabs) saveTabs()
            app.ember.browser.ext.Extensions.onPageStarted(t)
            t.blocked.set(0)
            t.atTop = true
            t.pageCommitted = false
            t.art = null; t.artUrl = null
            if (!sameHost) { t.favicon = favicon; view.settings.textZoom = Prefs.textZoomFor(t.host) }
            t.reader = false
            t.readMinutes = 0
            // a new page starts with a fresh bottom-edge color
            if (t.bottomBarColor != null) {
                t.bottomBarColor = null
                if (t === current) updateLift()
            }
            if (t === mediaTab) {
                mediaPlaying = false
                mediaTitle = ""
                mediaPosMs = 0L
                mediaDurMs = 0L
                mediaRate = 1f
                mediaNavStop?.let(main::removeCallbacks)
                val stop = Runnable {
                    if (mediaTab === t && !mediaPlaying) {
                        mediaNavStop = null
                        mediaTab = null
                        updateMediaIsland()
                    }
                }
                mediaNavStop = stop
                main.postDelayed(stop, 5_000L)
            }
            if (!docStartScripts) { view.evaluateJavascript(PageScripts.main, null)
                if (Prefs.darkPages) view.evaluateJavascript(PageScripts.amoled(true), null)
                app.ember.browser.ext.Extensions.onFallbackPageCommit(view, t) }
            if (t === current) { readAccumPx = 0; island.setReading(false); updateIsland(); updateLift() }
            if (t === peekTab) updatePeek()
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            t.pageCommitted = true
            // Once a popup tab commits a real page, treat further navigation as normal browsing.
            if (url.startsWith("http")) { t.popupOpenerUrl = null; t.expectedPopupUrl = null }
            // Pages that don't paint a background are meant to be on white (like any browser);
            // Orion's own home page uses the app colour, dark pages pure black.
            view.setBackgroundColor(when {
                url == HOME_URL -> Kit.Colors(this@BrowserActivity, t.incognito).bg
                Prefs.darkPages -> Color.BLACK
                Palette.theme == app.ember.browser.ui.Theme.PAPER -> Kit.Colors(this@BrowserActivity, t.incognito).bg
                else -> Color.WHITE
            })
            if (url.startsWith("https://") && Uri.parse(url).host == t.upgradedHost) t.upgradedHost = null
            if (!docStartScripts) { view.evaluateJavascript(PageScripts.main, null)
                if (Prefs.darkPages) view.evaluateJavascript(PageScripts.amoled(true), null)
                app.ember.browser.ext.Extensions.onFallbackPageCommit(view, t) }
            // Only switch the pill color once the new page actually paints its first visible frame.
            if (url.startsWith("http")) {
                readPageInfo(t, view)
            } else if (url == HOME_URL) {
                t.color = Palette.forHost(t.host)
                if (t === current) updateIsland()
            }
        }

        override fun onPageFinished(view: WebView, url: String) {
            t.pageCommitted = true
            if (url.startsWith("http")) { t.popupOpenerUrl = null; t.expectedPopupUrl = null }
            // window.open('about:blank') + document.write(ad iframe): no navigation
            // ever reaches the gate. If the written page embeds a list-matched
            // frame, it is a popup ad all the same. A blank placeholder that the
            // opener later redirects (OAuth) has no such frame and is untouched;
            // its eventual navigation is judged by the gate.
            if (url == "about:blank" && Prefs.popupBlockerEnabled && t.popupFrom != null && t.popupLandedAt == 0L) {
                val from = t.popupFrom
                main.postDelayed({
                    if (t in tabs && t.popupFrom == from && view.url == "about:blank") {
                        runCatching { view.evaluateJavascript(
                            "(function(){var s=[];document.querySelectorAll('iframe,frame,embed,object')" +
                                ".forEach(function(e){var u=e.src||e.data;if(u)s.push(u)});return s.join('|')})()"
                        ) { v ->
                            val srcs = v?.trim('"')?.split('|').orEmpty()
                            if (srcs.any { it.startsWith("http") && Adblock.isPopupBlocked(it, from) })
                                blockPopup(t)
                        } }
                    }
                }, 700)
            }
            if (url.startsWith("http")) {
                // Final landing host after any redirect chain decides the policy for
                // the frames this page is about to keep alive (session rotation).
                applyCookiePolicy(view, t.incognito, Uri.parse(url).host, profileNameFor(t))
                scheduleCookieFlush()
            }
            view.title?.takeIf { it.isNotBlank() }?.let { t.title = it }
            // title (and final URL after redirects) into the saved session too
            if (!t.incognito && t in tabs) saveTabs()
            // A tab restored from disk lands back at its saved scroll position,
            // once, and only if the user hasn't already scrolled somewhere else.
            if (t.pendingScroll > 0) {
                val y = t.pendingScroll; t.pendingScroll = 0
                if (url == t.url && url.startsWith("http"))
                    view.postDelayed({ if (t in tabs && view.url == url && view.scrollY == 0) view.scrollTo(0, y) }, 600)
            }
            app.ember.browser.ext.Extensions.onPageFinished(t)
            if (url.startsWith("https://") && Uri.parse(url).host == t.upgradedHost) t.upgradedHost = null
            if (url == HOME_URL && t.incognito) view.evaluateJavascript("document.documentElement.classList.add('incog')", null)
            if (refreshingTab === t) stopRefreshing()
            if (t === current) { swipe.isRefreshing = false; updateIsland() }
            if (t.desktop && url.startsWith("http")) ensureDesktopViewport(view)
            if (url.startsWith("http")) readPageInfo(t, view)
            if (!t.incognito && url.startsWith("http")) {
                val title = t.title
                // the history tree: a followed link hangs off the page it came from
                val jump = t.jump
                val parent = if (t.fresh) null else t.trail
                if (url != t.trail) {
                    val spId = t.spaceId
                    runIo { Db.addVisit(url, title, parent, setParent = !jump, spaceId = spId) }
                    t.trail = url
                } else {
                    val spId = t.spaceId
                    runIo { Db.addVisit(url, title, spaceId = spId) }
                }
                t.fresh = false; t.jump = false
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (t === current) view.post { updateNav() }
            if (url.startsWith("file:///android_asset/") && url != HOME_URL) return
            val changed = url != t.url
            t.url = url; t.pageUrl = url
            if (changed && url.startsWith("http")) {
                applyCookiePolicy(view, t.incognito, Uri.parse(url).host, profileNameFor(t))  // SPA route: no onPageStarted
                scheduleCookieFlush()  // SPA login (no full load) sets its cookie here
                app.ember.browser.ext.Extensions.onHistoryStateUpdated(t, url)
            }
            if (changed && !t.incognito) saveTabs()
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
            if (t.desktop && url.startsWith("http")) ensureDesktopViewport(view)
        }

        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            if (req.isForMainFrame) req.url?.toString()?.let { t.mainNavUrl = it }
            // Popup gate again here: a POST target=_blank never reaches
            // shouldOverrideUrlLoading, so this is the only place it can be
            // judged (redirect hops do reach shouldOverride). Empty 204 stops
            // the load; blockPopup closes
            // the tab. GET navigations already judged there dedupe by URL.
            if (req.isForMainFrame && req.url != null &&
                mainFrameGate(t, req.url.toString(), req.method ?: "GET", req.hasGesture(), req.isRedirect)) {
                return WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                    emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
            }
            // Extension stages must never crash/hang page load: any failure
            // falls through to the next stage / the original request.
            runCatching { app.ember.browser.ext.Extensions.intercept(req, t.incognito) }
                .getOrNull()?.let { return it }
            // A page-opened tab's main-frame navigation is a popup, not a page
            // the user typed: extensions judge it (and may block it) even when
            // the inbuilt popup blocker is off. popupFrom is cleared by the
            // gate above on a user tap / after the redirect window, so an
            // ordinary navigation never reaches the extension as a popup.
            val popupFrom = if (req.isForMainFrame) t.popupFrom else null
            fun extOutcome(o: app.ember.browser.ext.Extensions.DnrOutcome): WebResourceResponse? = when (o) {
                is app.ember.browser.ext.Extensions.DnrOutcome.Response -> o.resp
                // Extension blocked the popup: close the tab, back to the opener.
                app.ember.browser.ext.Extensions.DnrOutcome.Blocked -> {
                    blockPopup(t)
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                        emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                // Extension redirected the popup: navigate the tab there; the
                // hop is judged again like any popup redirect.
                is app.ember.browser.ext.Extensions.DnrOutcome.Redirect -> {
                    main.post { if (t in tabs && t.webView === view) view.loadUrl(o.url) }
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                        emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                else -> null
            }
            var dnrAllow = false
            val profileName = profileNameFor(t) // one Space lookup per request, shared by both stages
            ScrollDiag.request()
            val dnrStart = System.nanoTime()
            val dnr = app.ember.browser.ext.Extensions.interceptDnr(req, t.pageUrl, t.incognito, t.id, popupFrom, profileName)
            ScrollDiag.dnrDone(dnrStart)
            if (dnr == app.ember.browser.ext.Extensions.DnrOutcome.Allow) dnrAllow = true
            extOutcome(dnr)?.let { return it }
            val wrStart = System.nanoTime()
            val wr = runCatching {
                app.ember.browser.ext.Extensions.interceptWebRequest(req, t.pageUrl, t.incognito, t.id, popupFrom, profileName)
            }.getOrDefault(app.ember.browser.ext.Extensions.DnrOutcome.None)
            ScrollDiag.wrDone(wrStart)
            if (wr == app.ember.browser.ext.Extensions.DnrOutcome.Allow) dnrAllow = true
            extOutcome(wr)?.let { return it }
            if (dnrAllow || app.ember.browser.ext.Extensions.isAdblockSessionAllowed(t.id, t.pageUrl)) return null
            val adStart = System.nanoTime()
            val r = Adblock.intercept(req, t.pageUrl)
            ScrollDiag.adDone(adStart)
            if (r == null) return null
            t.blocked.incrementAndGet()
            sessionBlocked.incrementAndGet()
            return r
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (!req.isForMainFrame) {
                app.ember.browser.ext.Extensions.notifyWebRequestError(
                    req.url?.toString(), t.id, t.incognito, error.description?.toString(),
                )
                return
            }
            if (refreshingTab === t) stopRefreshing()
            t.popupOpenerUrl = null; t.expectedPopupUrl = null
            // An app link that got past shouldOverrideUrlLoading (loadUrl, some redirects): open the app, no error page.
            if (req.url.scheme?.lowercase() in BLOCKED_NAV_SCHEMES) return
            if (!isWebScheme(req.url.scheme)) { leaveForApp(t, view, req.url.toString()); return }
            // Any failure of an upgraded page falls back to http://. Only errors that clearly mean
            // "no https here" are remembered (not being offline or a slow network).
            val noHttps = error.errorCode == ERROR_CONNECT || error.errorCode == ERROR_FAILED_SSL_HANDSHAKE
            if (!httpsFailed(t, view, req.url.toString(), remember = noHttps)) {
                val offline = (getSystemService(android.net.ConnectivityManager::class.java)).activeNetwork == null
                val (word, line) = when {
                    offline -> "Offline" to "You're not connected to the internet."
                    error.errorCode == ERROR_HOST_LOOKUP -> "Not found" to "This site's address doesn't lead anywhere."
                    error.errorCode == ERROR_TIMEOUT -> "Too slow" to "The site took too long to answer."
                    else -> "Can't reach" to "The site isn't answering right now."
                }
                errorPage(view, req.url.toString(), word, line, "Try again")
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // Crash-loop guard: repeated renderer deaths (heavy extension bundle
            // OOM) must not reload the same page forever. Third crash in a
            // minute reloads this tab without extensions.
            val nowMs = System.currentTimeMillis()
            t.rendererCrashes.addLast(nowMs)
            while (t.rendererCrashes.isNotEmpty() && nowMs - t.rendererCrashes.first() > 60_000L) {
                t.rendererCrashes.removeFirst()
            }
            if (t.rendererCrashes.size >= 3 && !t.noExtensions) {
                t.noExtensions = true
                island.flash("Page crashed repeatedly — reloading without extensions")
            }
            scriptletHandles.remove(view)
            amoledHandles.remove(view)
            app.ember.browser.ext.Extensions.detach(view)
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            if (t.webView === view) t.webView = null
            if (t === peekTab) peek?.leave(0)
            if (t === mediaTab) { mediaTab = null; mediaPlaying = false; updateMediaIsland() }
            if (t === current && customView != null) exitFullscreen()
            if (t === current) { current = null; select(t) }
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val errUrl = error.url ?: ""
            val host = runCatching { Uri.parse(errUrl).host }.getOrNull()
            val bypassKey = sslBypassKey(errUrl, t.spaceId, t.incognito, error)
            // The user already chose "Proceed anyway" for this exact origin/mode/error/cert: accept and load.
            if (bypassKey != null && bypassKey in sslBypassHosts) { handler.proceed(); return }
            handler.cancel()
            // SSL errors also fire for subresources (images/scripts/iframes on other hosts with
            // bad certificates). Those must only block that resource — never replace the page.
            // (This was the "first open says Not safe, go back and reopen works" bug: the retry
            // usually hit a cached/blocked subresource. Main-frame-ness is judged against the
            // latest main-frame request, recorded in shouldInterceptRequest/shouldOverride.)
            val isMain = sslSameUrl(errUrl, t.mainNavUrl) || sslSameUrl(errUrl, view.url)
            if (!isMain) return
            // We upgraded this host http->https ourselves and https is broken: fall back to http.
            if (httpsFailed(t, view, errUrl)) return
            if (t !== current) return
            val what = sslProblemLine(error)
            errorPage(view, errUrl, "Not safe", "ORION didn't open it. $what", "Go back")
            if (bypassKey == null) return
            island.ask("⚠", "Not secure", "${host ?: errUrl}\n$what\n\nProceed anyway? Your connection won't be private or authenticated.", "Back", "Proceed anyway") { yes ->
                if (yes) {
                    sslBypassHosts += bypassKey
                    view.loadUrl(errUrl)
                }
            }
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            var handled = false
            val col = Kit.Colors(this@BrowserActivity)
            val user = Kit.editText(this@BrowserActivity, "Username", color = col.ink, hintColor = col.soft).apply {
                background = app.ember.browser.ui.rounded(col.raised, dp(18).toFloat())
                setPadding(dp(16), 0, dp(16), 0)
            }
            val pass = Kit.editText(this@BrowserActivity, "Password", color = col.ink, hintColor = col.soft).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                background = app.ember.browser.ui.rounded(col.raised, dp(18).toFloat())
                setPadding(dp(16), 0, dp(16), 0)
            }
            val lp = { LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(dp(16), dp(8), dp(16), 0) } }
            Sheet(this@BrowserActivity, "Sign in to $host", realm.ifBlank { null })
                .add(user, lp()).add(pass, lp())
                .buttons("Cancel", "Sign in") {
                    handled = true
                    handler.proceed(user.text.toString(), pass.text.toString())
                }
                .onDismiss { if (!handled) handler.cancel() }
                .show()
        }
    }

    private inner class Chrome(val t: Tab) : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) {
            t.progress = p
            if (p >= 100 && refreshingTab === t) stopRefreshing()
            if (t === current) island.setProgress(p)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            if (!title.isNullOrBlank()) t.title = title
            if (t === current) updateIsland()
            if (t === peekTab) updatePeek()
            val url = view.url
            if (!t.incognito && url != null && title != null) runIo { Db.updateTitle(url, title) }
        }

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            t.favicon = icon
            if (t === current) updateIsland()
            if (t === peekTab) updatePeek()
            if (icon != null && !t.incognito) t.host?.let { saveIcon(it, icon) }
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (Prefs.popupBlockerEnabled && !isUserGesture) return false // popup blocker
            val now = SystemClock.uptimeMillis()
            // One popup per tap, as Chrome: a click handler looping window.open()
            // gets one tab, the rest are refused instead of flooding the deck.
            if (Prefs.popupBlockerEnabled && now - t.lastPopupAt < 500) return false
            t.lastPopupAt = now
            // Pre-block <a target="_blank"> ad popunders before spawning a tab to avoid flicker.
            // Only use SRC_ANCHOR_TYPE: on SRC_IMAGE_ANCHOR_TYPE WebView puts the image URL in hit.extra, not the href.
            val hit = runCatching { view.hitTestResult }.getOrNull()
            val hitUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
            if (Prefs.popupBlockerEnabled && !hitUrl.isNullOrBlank() && Adblock.shouldBlockPopup(hitUrl, t.pageUrl)) {
                flashPopupBlocked(t)
                return false
            }
            val nt = openTab("", parent = t, incognito = t.incognito, select = false, load = false,
                scriptOpened = true)
            // A gesture can still be a popunder (the tap was on the page, not on the ad):
            // remember who opened this tab so its first navigation can be judged —
            // by the inbuilt filter lists when that blocker is on, and by the
            // extensions (DNR/webRequest) either way. Marking only when the
            // inbuilt blocker was on left uBlock with nothing to judge when it
            // was off: the tab looked ordinary and main-frame blocks are
            // suppressed for ordinary tabs.
            nt.popupFrom = view.url ?: t.pageUrl
            nt.popupOpenerUrl = t.pageUrl
            if (!hitUrl.isNullOrBlank() && (hitUrl.startsWith("https://") || hitUrl.startsWith("http://"))) {
                nt.expectedPopupUrl = hitUrl
            }
            select(nt)
            (resultMsg.obj as WebView.WebViewTransport).webView = nt.webView
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            // Only a tab a page opened may window.close() itself (OAuth popups do);
            // a site must not be able to close the tab the user opened themselves.
            tabs.firstOrNull { it.webView === window && it.scriptOpened }?.let { closeTab(it) }
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view; customCallback = callback
            (view.parent as? ViewGroup)?.removeView(view)   // already-parented views crash addView
            view.setBackgroundColor(Color.BLACK)
            fullscreen.setBackgroundColor(Color.BLACK)
            fullscreen.removeAllViews()
            fullscreen.addView(view, FrameLayout.LayoutParams(-1, -1))
            fullscreen.visibility = View.VISIBLE
            island.visibility = View.INVISIBLE
            swipe.isEnabled = false; stopRefreshing()
            setSystemBars(false)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // portrait video stays portrait; landscape (or unknown) goes landscape
            requestedOrientation = if (t.videoW > 0 && t.videoH > t.videoW)
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            updateLift()
        }

        override fun onHideCustomView() = exitFullscreen()

        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null)
            clearPendingCamera(deleteFile = true)
            pendingFileParams = null
            fileCallback = cb
            val ok = launchFileChooser(params, allowCamera = true)
            if (!ok) fileCallback = null
            return ok
        }

        override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread { askWebPermission(request, t.incognito) }

        override fun onPermissionRequestCanceled(request: PermissionRequest) = runOnUiThread {
            pendingPermissions.removeAll { it.first === request }
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            val host = Uri.parse(origin).host ?: origin
            val decide: (Boolean) -> Unit = { ok ->
                if (!ok) { blockedPerms += "${if (t.incognito) "i" else "n"}:geo:$host"; callback.invoke(origin, false, false) }
                else {
                    val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (perms.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                        if (!t.incognito) Prefs.allowPerm(host, "geo")
                        callback.invoke(origin, true, false)
                    } else {
                        pendingGeo?.let { it.cb.invoke(it.origin, false, false) }  // never orphan the previous ask
                        pendingGeo = PendingGeo(origin, host, t.incognito, callback)
                        requestPermissions(perms, PERM_GEO)
                    }
                }
            }
            when {
                !t.incognito && Prefs.permAllowed(host, "geo") -> decide(true)
                "${if (t.incognito) "i" else "n"}:geo:$host" in blockedPerms -> callback.invoke(origin, false, false)
                else -> island.ask("📍", host, "wants to know your location", "Block", "Allow", cb = decide)
            }
        }

        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    private fun exitFullscreen() {
        val v = customView
        if (v == null) { island.visibility = View.VISIBLE; setSystemBars(!Prefs.fullscreen); return }
        fullscreen.removeView(v)
        fullscreen.removeAllViews()
        fullscreen.visibility = View.GONE
        island.visibility = View.VISIBLE
        customView = null
        updateIsland()   // re-enables pull-to-refresh now fullscreen is gone
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val cb = customCallback; customCallback = null   // null first: the callback re-enters here
        cb?.onCustomViewHidden()
        setSystemBars(!Prefs.fullscreen)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        updateLift()
        root.requestApplyInsets()
    }

    @Suppress("DEPRECATION")
    /** Settings → Full screen: the bars stay hidden (an edge swipe brings them for a moment). */
    fun applyFullscreen() {
        if (customView == null) setSystemBars(!Prefs.fullscreen)
        // reclaim (or hand back) the notification-bar strip at once
        if (::root.isInitialized) root.requestApplyInsets()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // a sheet or the keyboard can bring the bars back: hide them again
        if (hasFocus && Prefs.fullscreen) applyFullscreen()
    }

    private fun setSystemBars(show: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            // Padding 0 is not enough on a cutout phone: with the default cutout
            // mode the system letterboxes the window below the camera hole once
            // the bars hide, leaving a black strip the page never enters.
            // ALWAYS lets the window run over the notification bar and cutout
            // while immersive; showing the bars restores the default.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (show)
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                else
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            window.insetsController?.let {
                if (show) it.show(WindowInsets.Type.systemBars())
                else {
                    // behavior first: set after hide, some OEM builds show the
                    // bars again instead of keeping them transient-by-swipe
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    it.hide(WindowInsets.Type.systemBars())
                }
            }
        } else {
            window.decorView.systemUiVisibility = if (show) 0 else
                (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    // =================================================================== external apps & intents

    private fun isWebScheme(s: String?) = s?.lowercase() in setOf("http", "https", "about", "blob", null)

    private val BLOCKED_NAV_SCHEMES = setOf("file", "data", "javascript")

    /**
     * Every link that isn't a web page (intent://, market://, whatsapp://, capcut://, …) goes here: the
     * app opens, or the page's fallback, or the app's store page. A tab opened only to launch an app
     * (window.open, target=_blank) is closed again, as Chrome does.
     */
    private fun leaveForApp(t: Tab, view: WebView, uri: String) {
        val emptyTab = view.copyBackForwardList().size == 0 && t.parentId != null
        fun finishEmpty() { if (emptyTab) main.post { if (t === peekTab) peek?.leave(0) else if (t in tabs) closeTab(t) } }
        if (uri.startsWith("intent:", ignoreCase = true)) openIntentUri(t, view, uri, ::finishEmpty)
        else openExternal(Uri.parse(uri), null) { finishEmpty() }
    }

    private fun openIntentUri(t: Tab, view: WebView, uri: String, onDone: () -> Unit) {
        val intent = runCatching { Intent.parseUri(uri, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: run { onDone(); return }
        intent.action = Intent.ACTION_VIEW
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.removeFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        intent.component = null; intent.selector = null
        val dataScheme = intent.data?.scheme?.lowercase()
        if (dataScheme != null && dataScheme in BLOCKED_NAV_SCHEMES) { onDone(); return }
        val fallback = intent.getStringExtra("browser_fallback_url")?.let { Uri.parse(it) }
        val pkg = intent.`package`
        openExternal(null, intent, onFail = {
            val fbScheme = fallback?.scheme?.lowercase()
            when {
                // as Chrome: a web fallback opens here; dangerous/intent fallbacks are dropped
                fbScheme == "http" || fbScheme == "https" -> if (t.webView === view) view.loadUrl(fallback.toString())
                fallback != null && fbScheme != null && fbScheme !in WebViewSetup.BLOCKED_NAV_SCHEMES && fbScheme != "intent" ->
                    openExternal(fallback, null) { onDone() }
                // no fallback: the app's store page
                pkg != null -> openExternal(Uri.parse("market://details?id=$pkg"), null) { onDone() }
                else -> { island.flash("No app can open this link"); onDone() }
            }
        }, onDone = onDone)
    }

    private fun openExternal(uri: Uri?, intent: Intent?, onFail: (() -> Unit)? = null, onDone: (() -> Unit)? = null) {
        val i = intent ?: Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        // the app's name, not the screen's (Play Store's link screen is called "Open"); several apps: Android asks which
        val apps = runCatching { packageManager.queryIntentActivities(i, 0) }.getOrDefault(emptyList())
        val app = when (apps.map { it.activityInfo.packageName }.distinct().size) {
            0 -> null
            1 -> apps[0].activityInfo.applicationInfo.loadLabel(packageManager).toString()
            else -> "app"
        }
        if (app == null) {
            if (onFail != null) onFail() else { island.flash("No app can open this link"); onDone?.invoke() }
            return
        }
        island.ask("↗", if (app == "app") "Open in an app?" else "Open in $app?", "This link wants to leave ORION", "Stay", "Open") { ok ->
            if (ok) {
                try { startActivity(i); onDone?.invoke() } catch (e: Exception) { if (onFail != null) onFail() else onDone?.invoke() }
            } else {
                onDone?.invoke()
            }
        }
    }

    /**
     * coldStart: Orion was just started. Android may be handing back the link that first opened
     * this task (after an update or after Orion was cleared from memory); that link was already
     * opened once, so it isn't opened again.
     */
    private fun handleIntent(intent: Intent?): Boolean {
        intent ?: return false
        // download-finished notification tap: open the file (installer for APKs)
        val dlId = intent.getLongExtra("dl_open_id", -1)
        if (dlId >= 0) {
            intent.removeExtra("dl_open_id")
            val job = synchronized(FastDownloads.jobs) { FastDownloads.jobs.firstOrNull { it.id == dlId } }
            val uri = job?.uri
            if (job != null && uri != null && job.state == FastDownloads.State.DONE)
                Downloads.openFile(this, uri, job.name, job.mime) { say(it) }
            else openInternal("downloads")
            return true
        }
        val action = intent.action
        if (action == OrionHandoff.ACTION_HANDOFF) {
            val token = intent.getStringExtra(OrionHandoff.EXTRA_TOKEN)
            intent.action = null
            intent.removeExtra(OrionHandoff.EXTRA_TOKEN)
            val handoff = OrionHandoff.consume(token) ?: return false
            val (handoffUrl, handoffSpaceId) = handoff
            if (!handoffUrl.startsWith("http://") && !handoffUrl.startsWith("https://")) return false
            val resolvedSpace = Spaces.resolveSpaceId(handoffSpaceId, spaces)
            island.rest()
            if (wallet.showing) wallet.dismiss()
            openTab(handoffUrl, parent = null, incognito = false, select = true, spaceId = resolvedSpace)
            return true
        }
        if (action == Intent.ACTION_VIEW) {
            val viewUri = intent.data
            val scheme = viewUri?.scheme?.lowercase(java.util.Locale.US)
            if (viewUri != null && (scheme == "content" || scheme == "file")) {
                intent.action = null
                island.rest()
                if (wallet.showing) wallet.dismiss()
                val mime = intent.type ?: runCatching { contentResolver.getType(viewUri) }.getOrNull()
                val name = displayNameOf(viewUri)
                val isPdf = mime?.equals("application/pdf", true) == true || name.endsWith(".pdf", true)
                val isMd = Markdown.isMarkdownMime(mime) || Markdown.isMarkdownName(name)
                if (isPdf) {
                    openPdfUri(viewUri, name.ifBlank { "Document.pdf" })
                    return true
                }
                if (isMd) {
                    openMarkdownUri(viewUri, name.ifBlank { "Document.md" })
                    return true
                }
                island.flash("Unsupported file type")
                return false
            }
        }
        val target: String = when (action) {
            Intent.ACTION_VIEW -> intent.dataString?.takeIf { runCatching { Uri.parse(it).scheme?.lowercase() in setOf("http", "https") }.getOrDefault(false) }
            Intent.ACTION_WEB_SEARCH -> intent.getStringExtra(SearchManager.QUERY)?.let { UrlUtil.fromInput(it, allowLocalSchemes = false) }
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { UrlUtil.firstUrl(it) ?: Prefs.searchUrl(it) }
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.let { UrlUtil.fromInput(it, allowLocalSchemes = false) }
            else -> null
        } ?: return false
        // Only web links open as a tab; an exported VIEW must not smuggle file:/content:/
        // data:/javascript: into a WebView. (about: is harmless and stays allowed.)
        if (Uri.parse(target).scheme?.lowercase() !in setOf("http", "https", "about")) return false
        intent.action = null
        island.rest()
        if (wallet.showing) wallet.dismiss()
        if (app.ember.browser.ext.ExtMeta.isUserScriptUrl(target)) {
            val host = runCatching { Uri.parse(target).host }.getOrNull() ?: target
            island.ask("🧩", "Install userscript?", "From $host\nReview before downloading and installing.", "Cancel", "Review") { yes ->
                if (yes) installExtensionUrl(target)
            }
            return true
        }
        val cur = current
        val targetPath = runCatching { Uri.parse(target).path }.getOrNull()
        if (targetPath?.endsWith(".pdf", true) == true) {
            val hostTab = cur ?: openTab(HOME_URL, parent = null)
            openPdfInTab(hostTab, target, FileNames.guess(target, null, "application/pdf"), mobileUA, profileNameFor(hostTab))
            return true
        }
        if (Markdown.isMarkdownName(targetPath)) {
            val hostTab = cur ?: openTab(HOME_URL, parent = null)
            openMarkdownUrlInTab(hostTab, target, FileNames.guess(target, null, "text/markdown"), mobileUA, profileNameFor(hostTab))
            return true
        }
        openTab(target, parent = null).fromApp = true
        // an empty home tab would only be in the way
        if (cur != null && cur.isHome && cur.webView?.canGoBack() != true) closeTab(cur)
        return true
    }

    private fun displayNameOf(uri: Uri): String {
        if (uri.scheme == "content") {
            runCatching {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) return c.getString(0)?.takeIf { it.isNotBlank() } ?: ""
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: ""
    }

    private fun showMarkdownInTab(sourceTab: Tab?, sourceUrl: String, name: String, body: String) {
        val col = Kit.Colors(this)
        val html = Markdown.toDocument(
            title = name,
            source = body,
            bgColor = col.bg,
            inkColor = col.ink,
            softColor = col.soft,
            raisedColor = col.raised,
            accentColor = Palette.ACCENT,
        )
        val tab = sourceTab?.takeIf { it in tabs } ?: Tab(
            TabIds.next(), sourceUrl, name, incognito = current?.incognito == true, parentId = current?.id, spaceId = activeSpaceId,
        ).also {
            val idx = current?.let { c -> tabs.indexOf(c) }?.takeIf { i -> i >= 0 }
            if (idx != null) tabs.add(idx + 1, it) else tabs.add(it)
        }
        tab.screen?.let { sc -> sc.onHide(); webContainer.removeView(sc.root); sc.onDestroy(); tab.screen = null }
        if (tab.pdfIsTemp) tab.pdfFile?.delete()
        tab.pdfFile = null; tab.pdfUri = null; tab.pdfName = null; tab.pdfIsTemp = false
        tab.url = sourceUrl; tab.pageUrl = sourceUrl; tab.mainNavUrl = sourceUrl; tab.title = name
        val w = ensureWebView(tab, loadUrl = false)
        w.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", sourceUrl)
        select(tab)
    }

    fun openMarkdownUri(uri: Uri, name: String) {
        island.flash("Opening Markdown…")
        runIo {
            val text = runCatching {
                contentResolver.openInputStream(uri)?.use { inp ->
                    readBounded(inp, 4 * 1024 * 1024)?.toString(Charsets.UTF_8)
                }
            }.getOrNull()
            main.post {
                if (isDestroyed || isFinishing) return@post
                if (text == null) { island.flash("Couldn't open Markdown file"); return@post }
                showMarkdownInTab(null, uri.toString(), name, text)
            }
        }
    }

    private fun openMarkdownUrlInTab(sourceTab: Tab, url: String, name: String, ua: String?, profileName: String?) {
        val cleanName = FileNames.clean(name) ?: "Document.md"
        island.flash("Opening Markdown…")
        val targetTab = if (sourceTab.webView?.copyBackForwardList()?.size == 0 && sourceTab.parentId != null) sourceTab else null
        val cookieOrigin = WebApps.originOf(url)
        runIo {
            val out = java.io.ByteArrayOutputStream()
            val ok = WebViewSetup.fetchToStreamBounded(
                startUrl = url,
                maxBytes = 4 * 1024 * 1024,
                output = out,
                cookieOrigin = cookieOrigin,
                profileName = profileName,
                userAgent = ua,
                readTimeoutMs = 15_000,
                allowEmpty = true,
            )
            val text = if (ok) out.toString(Charsets.UTF_8.name()) else null
            main.post {
                if (isDestroyed || isFinishing) return@post
                if (text == null) { island.flash("Couldn't open Markdown"); return@post }
                showMarkdownInTab(targetTab, url, cleanName, text)
            }
        }
    }

    // =================================================================== peek

    private var peek: Peek? = null
    private var peekTab: Tab? = null
    private var peekExtId: String? = null
    private var peekExtContext: String? = null

    /** Hold a link: it opens as a live card over the page (see [Peek]); the page stays as it was. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun openExtPopup(
        ext: app.ember.browser.ext.Extensions.LoadedExt,
        pageOverride: String? = null,
        actionTap: Boolean = false,
        explicitPopup: Boolean = false,
    ) {
        if (peek != null || !app.ember.browser.ext.Extensions.running(ext)) return
        val incog = current?.incognito == true
        if (incog && !ext.row.incognito) {
            island.flash("Enable ${ext.row.name} in Incognito first")
            return
        }
        // Tapping the extension is the user gesture: click-mode site access
        // grants this host for the session before anything runs.
        app.ember.browser.ext.Extensions.grantClickAccess(ext, current?.host)
        val effectivePopup = app.ember.browser.ext.Extensions.actionPopup(ext, current?.id ?: -1L)
        val panelPath = app.ember.browser.ext.Extensions.sidePanelPath(ext)
        // Chrome: openPanelOnActionClick wins over popup/onClicked on tap.
        val openPanel = actionTap && panelPath != null &&
            app.ember.browser.ext.Extensions.openPanelOnActionClick(ext)
        val popupPath = when {
            openPanel -> null
            pageOverride == null -> effectivePopup
            pageOverride == effectivePopup -> pageOverride
            else -> null
        }
        if (explicitPopup && popupPath == null) return // openPopup with no popup: no-op, not options
        val pagePath = when {
            openPanel -> panelPath
            // Action tap with an empty popup fires onClicked below; an
            // options page existing must not turn the tap into options.
            actionTap -> popupPath
            else -> pageOverride?.takeIf(String::isNotBlank)
                ?: popupPath
                ?: ext.webExt?.optionsPage?.takeIf(String::isNotBlank)
        }
        val contextKind = when {
            pagePath != null && pagePath == popupPath -> "popup"
            pagePath != null && pagePath == panelPath -> "sidepanel"
            else -> "options"
        }
        if (pagePath == null) {
            // No popup/options: the tap itself is the action (action.onClicked).
            app.ember.browser.ext.Extensions.fireActionClicked(ext, current)
            island.flash(ext.row.name)
            return
        }
        // User tap: revive a crash-capped background too, else the popup
        // opens blank forever (its data message has nowhere to go).
        app.ember.browser.ext.WebExtBgHost.ensureStarted(ext, force = true)
        island.rest()

        val popupTabId = app.ember.browser.ext.ExtMeta.nextPopupTabId()
        val origin = "https://${ext.row.id}${app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        val shimJs = app.ember.browser.ext.Extensions.buildExtensionPageShim(ext, contextKind = contextKind)
        val w = WebView(this).apply {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                // Isolated Space popup must live in that Space's profile,
                // not the default one (its own fetch/storage would leak).
                val profile = current?.let { profileNameFor(it) }
                if (profile != null) runCatching {
                    ProfileStore.getInstance().getOrCreateProfile(profile)
                    WebViewCompat.setProfile(this, profile)
                }
            }
            settings.javaScriptEnabled = true
            // Without profile separation an incognito popup would read/write
            // the normal profile's localStorage/IndexedDB: keep DOM storage
            // off there instead of leaking across the boundary.
            settings.domStorageEnabled = !incog || WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            if (incog && !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
            }
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            // Popup pages are laid out in CSS px for a small panel: no wide viewport, no
            // overview zoom-out, no per-site text zoom carried over.
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.textZoom = 100
            applyCookiePolicy(this, incog, current?.host, current?.let { profileNameFor(it) })
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            val listener = app.ember.browser.ext.Extensions.makeExtensionPageListener(ext, incog, popupTabId, current?.let { profileNameFor(it) })
            runCatching {
                WebViewCompat.addWebMessageListener(w, app.ember.browser.ext.Extensions.WX_PAGE_BRIDGE, setOf(origin), listener)
                if (shimJs != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    WebViewCompat.addDocumentStartJavaScript(w, shimJs, setOf(origin))
                }
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            // Extension pages close themselves with window.close() — uBO's
            // element picker/zapper tap sends its message then closes the
            // popup; without this the sheet stayed up and the picker
            // overlay opened hidden behind it.
            override fun onCloseWindow(window: WebView) {
                if (peekExtId == ext.row.id) peek?.leave(0)
            }

            override fun onShowFileChooser(
                view: WebView,
                cb: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                // Extension import/export pages (Dark Reader, uBO dashboard)
                // pick files through here; without it the button was dead.
                fileCallback?.onReceiveValue(null)
                clearPendingCamera(deleteFile = true)
                pendingFileParams = null
                fileCallback = cb
                val ok = launchFileChooser(params, allowCamera = false)
                if (!ok) fileCallback = null
                return ok
            }

            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                island.ask("🧩", ext.row.name, message.take(500), null, "OK") { result.confirm() }
                return true
            }

            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                island.ask("🧩", ext.row.name, message.take(500), "Cancel", "OK") { yes ->
                    if (yes) result.confirm() else result.cancel()
                }
                return true
            }

            override fun onJsPrompt(
                view: WebView,
                url: String,
                message: String,
                defaultValue: String,
                result: JsPromptResult,
            ): Boolean {
                val input = EditText(this@BrowserActivity).apply {
                    setText(defaultValue)
                    setSelection(text.length)
                }
                var answered = false
                Sheet(this@BrowserActivity, ext.row.name, message.take(500))
                    .add(input)
                    .promptButtons("Cancel", "OK",
                        onCancel = { if (!answered) { answered = true; result.cancel() } },
                        onOk = { if (!answered) { answered = true; result.confirm(input.text.toString()) } },
                    )
                    .onDismiss { if (!answered) { answered = true; result.cancel() } }
                    .show()
                return true
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val capture = WebView(this@BrowserActivity)
                capture.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                        val u = req.url?.toString().orEmpty()
                        val uHost = req.url?.host
                        when {
                            u.startsWith("$origin/") -> w.loadUrl(u)
                            uHost != null && uHost.endsWith(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) -> {
                                val other = app.ember.browser.ext.Extensions.list().firstOrNull {
                                    it.row.id == uHost.removeSuffix(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) &&
                                        app.ember.browser.ext.Extensions.running(it)
                                }
                                if (other != null) {
                                    val path = req.url?.path?.trimStart('/').orEmpty() +
                                        (req.url?.encodedQuery?.let { "?$it" } ?: "") +
                                        (req.url?.encodedFragment?.let { "#$it" } ?: "")
                                    peek?.leave(0)
                                    main.postDelayed({ openExtPopup(other, path) }, 400)
                                }
                            }
                            u.startsWith("http://", true) || u.startsWith("https://", true) -> {
                                peek?.leave(0)
                                openTab(u, parent = current, incognito = incog, select = true)
                            }
                        }
                        main.post { runCatching { capture.destroy() } }
                        return true
                    }
                }
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = capture
                resultMsg.sendToTarget()
                return true
            }
        }
        w.setDownloadListener { url, ua, cd, mime, _ ->
            downloads.start(w, url, ua, cd, mime, incog) {}
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                app.ember.browser.ext.Extensions.intercept(req, incog, ownerExtId = ext.row.id)

            // A popup page that fails to load is a blank sheet with no
            // other trace: breadcrumb it into the detail error log.
            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                if (req.isForMainFrame) {
                    app.ember.browser.ext.Extensions.recordRuntimeError(
                        ext.row.id, "Popup page load failed: ${err.description} (${req.url?.path})",
                    )
                }
            }

            override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, resp: WebResourceResponse) {
                if (req.isForMainFrame && resp.statusCode >= 400) {
                    app.ember.browser.ext.Extensions.recordRuntimeError(
                        ext.row.id, "Popup page load failed: HTTP ${resp.statusCode} (${req.url?.path})",
                    )
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url?.toString() ?: return false
                if (u.startsWith("$origin/")) return false
                val uHost = req.url?.host
                if (uHost != null && uHost.endsWith(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)) {
                    val other = app.ember.browser.ext.Extensions.list().firstOrNull {
                        it.row.id == uHost.removeSuffix(app.ember.browser.ext.ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) &&
                            app.ember.browser.ext.Extensions.running(it)
                    }
                    if (other != null) {
                        val path = req.url?.path?.trimStart('/').orEmpty() +
                            (req.url?.encodedQuery?.let { "?$it" } ?: "") +
                            (req.url?.encodedFragment?.let { "#$it" } ?: "")
                        peek?.leave(0)
                        main.postDelayed({ openExtPopup(other, path) }, 400)
                    }
                    return true
                }
                if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
                    peek?.leave(0)
                    openTab(u, parent = current, incognito = incog, select = true)
                    return true
                }
                return true
            }
        }
        // An action popup is a small panel sized by its own page; an options page is a full page.
        val p = Peek(this, swipe, w, insetTop, insetBottom, chips = emptyList(), popupMode = true, autoSize = popupPath != null)
        p.setSite(null, app.ember.browser.ext.Extensions.actionTitle(ext.row.id, ext.row.name))
        p.onDone = {
            app.ember.browser.ext.Extensions.onTabClosed(popupTabId)
            if (contextKind == "sidepanel") {
                app.ember.browser.ext.Extensions.notifySidePanel(ext, opened = false, path = pagePath)
            }
            island.takeover = null
            peek = null; peekExtId = null; peekExtContext = null
            (w.parent as? ViewGroup)?.removeView(w)
            root.removeView(p)
            runCatching { w.stopLoading(); w.loadUrl("about:blank"); w.destroy() }
            updateIsland()
        }
        peek = p; peekExtId = ext.row.id; peekExtContext = contextKind
        root.addView(p, root.indexOfChild(island), FrameLayout.LayoutParams(-1, -1))
        island.takeover = { p.leave(0); true }
        w.loadUrl("$origin/$pagePath")
        p.show()
        if (contextKind == "sidepanel") {
            app.ember.browser.ext.Extensions.notifySidePanel(ext, opened = true, path = pagePath)
        }
        if (popupPath != null) {
            // The page fills in async (storage, tab state), so keep fitting while it is up:
            // the card follows the popup's own size as sections appear or collapse.
            val fit = object : Runnable {
                override fun run() {
                    if (peek !== p || p.leaving) return
                    measurePopup(w, p)
                    main.postDelayed(this, 600)
                }
            }
            main.postDelayed(fit, 250)
        }
    }

    /** Measure an extension popup page's natural size and fit its card to it (see [Peek.fitPopup]). */
    private fun measurePopup(w: WebView, p: Peek) {
        // Height is read with html/body forced to auto: popup pages often stretch to 100vh,
        // which would report the whole card instead of the content. The override is undone in
        // the same synchronous script, so nothing paints in between.
        val js = "(function(){try{var d=document.documentElement,b=document.body;if(!b)return '';" +
            "var bw=b.getBoundingClientRect().width;" +
            "var ds=d.style.cssText,bs=b.style.cssText;" +
            "d.style.setProperty('height','auto','important');b.style.setProperty('height','auto','important');" +
            "d.style.setProperty('min-height','0','important');b.style.setProperty('min-height','0','important');" +
            "var h=Math.max(b.scrollHeight,d.scrollHeight,b.getBoundingClientRect().height);" +
            "d.style.cssText=ds;b.style.cssText=bs;return bw+','+h;}catch(e){return ''}})()"
        runCatching { w.evaluateJavascript(js) { v ->
            val parts = v?.trim('"')?.split(',') ?: return@evaluateJavascript
            val cssW = parts.getOrNull(0)?.toFloatOrNull() ?: return@evaluateJavascript
            val cssH = parts.getOrNull(1)?.toFloatOrNull() ?: return@evaluateJavascript
            if (cssW > 0f && cssH > 0f) p.fitPopup(cssW, cssH)
        } }
    }

    private fun openPeek(parent: Tab, url: String) {
        if (peek != null) return
        island.rest()
        val pt = Tab(TabIds.next(), url, incognito = parent.incognito, parentId = parent.id, spaceId = parent.spaceId)
        pt.desktop = parent.desktop
        pt.trail = parent.webView?.url?.takeIf { it.startsWith("http") }
        val w = ensureWebView(pt, loadUrl = true)
        pt.fresh = false; pt.jump = false
        // links that want a new window stay in the card
        w.settings.setSupportMultipleWindows(false)
        peekTab = pt
        val now = { w.url?.takeIf { it.startsWith("http") } ?: url }
        val chips = ArrayList<Triple<Int, String, () -> Unit>>()
        chips += Triple(R.drawable.ic_copy, "Copy") { copy(now()) }
        chips += Triple(R.drawable.ic_share, "Share") { share(now(), w.title) }
        if (!pt.incognito) chips += Triple(R.drawable.ic_incognito, "Incognito") { val u = now(); peek?.leave(0); openTab(u, parent = null, incognito = true, linkDesktop = pt.desktop); Unit }
        chips += Triple(R.drawable.ic_external, "App") { openExternal(Uri.parse(now()), null) }
        chips += Triple(R.drawable.ic_download, "Download") { downloads.start(w, url, mobileUA, null, null, pt.incognito, profileName = profileNameFor(pt)) }
        val p = Peek(this, swipe, w, insetTop, insetBottom, chips, incognito = pt.incognito)
        p.onDone = { how -> peekDone(p, pt, w, how) }
        peek = p
        root.addView(p, root.indexOfChild(island), FrameLayout.LayoutParams(-1, -1))   // under the pill: it stays in charge
        island.takeover = { k -> when (k) { 0, 1 -> p.leave(1); 2 -> p.leave(0); else -> p.leave(2) }; true }
        updatePeek()
        p.show()
    }

    private fun updatePeek() {
        val pt = peekTab ?: return
        val host = pt.host?.removePrefix("www.")?.removePrefix("m.") ?: ""
        if (pt.color == 0) pt.color = Palette.forHost(pt.host)
        // the site's name as on its tab card: en.wikipedia.org → Wikipedia
        val brand = host.split('.').let { p -> if (p.size > 2 && (p[0].length == 2 || p[0] == "m" || p[0] == "www")) p[1] else p[0] }
        peek?.setSite(pt.favicon, brand.replaceFirstChar { it.uppercase() })
        island.setSite(pt.color, pt.letter, pt.favicon, "↑ " + (pillTitle(pt.title) ?: host), pt.incognito)
    }

    /** 0 dropped, 1 opened as a tab, 2 kept in the background. */
    private fun peekDone(p: Peek, pt: Tab, w: WebView, how: Int) {
        val rect = p.cardRect()
        island.takeover = null
        peek = null; peekTab = null
        (w.parent as? ViewGroup)?.removeView(w)
        root.removeView(p)
        if (how == 0 || pt.webView == null) {
            if (pt.webView != null) destroyWebView(w)
            pt.webView = null
            if (pt.incognito && tabs.none { it.incognito }) {
                incogDeleteRetried = false
                main.postDelayed({ deleteIncognitoProfile() }, 500)
            }
            updateIsland()
            return
        }
        w.settings.setSupportMultipleWindows(true)
        val parent = tabs.firstOrNull { it.id == pt.parentId }
        val idx = parent?.let { tabs.indexOf(it) } ?: -1
        if (idx >= 0) tabs.add(idx + 1, pt) else tabs.add(pt)
        if (how == 1) {
            swipe.stopSprings()
            select(pt)
            growFrom(swipe, rect, insetTop) {}
        } else {
            swipe.spring(Spring.SCALE_X, 1f); swipe.spring(Spring.SCALE_Y, 1f)
            updateIsland()
            island.flash("Opened in background")
            main.post { sleepTabs(liveTabLimit) }
        }
        saveTabs()
    }

    // =================================================================== long press

    private fun onLongPress(t: Tab, w: WebView): Boolean {
        val r = w.hitTestResult
        val extra = r.extra ?: return false
        when (r.type) {
            // Every link hold opens the function box — download links too. Loading the link
            // here (the old peek) fired the download listener for file links, so no box ever
            // appeared and the download just started. Peek lives inside the box now.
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

    /**
     * Hold on a link or picture: a sheet with a preview of the picture, four big tiles for what you
     * want most often, and the rest as rows.
     */
    private fun linkMenu(t: Tab, link: String?, image: String?, selection: String? = null, editable: Boolean = false) {
        // Extension context menus need the real selection (and editable state):
        // fetch it first, then build the sheet once with it.
        if (selection == null) {
            val w = t.webView
            if (w != null) {
                var built = false
                // A wedged renderer must not swallow the hold sheet entirely.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!built) { built = true; linkMenu(t, link, image, "", false) }
                }, 400L)
                w.evaluateJavascript(
                    "(function(){try{var a=document.activeElement;" +
                        "var ed=!!a&&(a.isContentEditable||a.tagName==='INPUT'||a.tagName==='TEXTAREA');" +
                        "var sel=ed&&typeof a.selectionStart==='number'&&a.selectionEnd>a.selectionStart" +
                        "?String(a.value).substring(a.selectionStart,a.selectionEnd)" +
                        ":String(window.getSelection?window.getSelection():'');" +
                        "return JSON.stringify({sel:sel.slice(0,2000),ed:ed});}catch(e){return '{}';}})()",
                ) { raw ->
                    if (built) return@evaluateJavascript
                    built = true
                    val obj = runCatching {
                        org.json.JSONObject(org.json.JSONArray("[$raw]").optString(0))
                    }.getOrNull()
                    linkMenu(t, link, image, obj?.optString("sel").orEmpty(), obj?.optBoolean("ed") == true)
                }
                return
            }
        }
        val host = (link ?: image)?.let { Uri.parse(it).host?.removePrefix("www.") }
        val s = Sheet(this, if (link != null) (host ?: "Link") else "Image", link ?: image)
        if (!t.incognito && image != null && image.startsWith("http")) {
            val pic = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = android.graphics.drawable.GradientDrawable().apply { setColor(Kit.Colors(this@BrowserActivity).raised); cornerRadius = dp(18).toFloat() }
                clipRound(dp(18).toFloat())
            }
            s.add(pic, LinearLayout.LayoutParams(-1, dp(150)).apply { setMargins(dp(8), dp(4), dp(8), dp(10)) })
            runIo {
                val bmp = runCatching {
                    val c = java.net.URL(image).openConnection() as java.net.HttpURLConnection
                    try {
                        c.connectTimeout = 5000; c.readTimeout = 6000; c.setRequestProperty("User-Agent", mobileUA)
                        val ct = c.contentType?.lowercase().orEmpty()
                        if (ct.isNotEmpty() && !ct.startsWith("image/")) return@runCatching null
                        val bytes = c.inputStream.use { readBounded(it, 4 * 1024 * 1024) } ?: return@runCatching null
                        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                        var k = 1; while (o.outWidth / (k * 2) >= 700) k *= 2
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = k })
                    } finally {
                        c.disconnect()
                    }
                }.getOrNull()
                runOnUiThread { if (bmp != null) pic.setImageBitmap(bmp) else pic.visibility = View.GONE }
            }
        }
        // Extension packages keep their install sheet, exactly as a tap on them does.
        val save = { u: String ->
            val guessed = FileNames.guess(u, null, null)
            when {
                u.startsWith("https://", true) && (guessed.endsWith(".user.js", true) || guessed.endsWith(".user.css", true)) ->
                    installExtensionUrl(u)
                u.startsWith("https://", true) && (guessed.endsWith(".crx", true) || guessed.endsWith(".xpi", true)) ->
                    installExtensionPackageUrl(u)
                else -> t.webView?.let { downloads.start(it, u, mobileUA, null, null, t.incognito, profileName = profileNameFor(t)) }
            }
            Unit
        }
        val saveAs = { u: String, m: app.ember.browser.data.DownloadMethod ->
            t.webView?.let { downloads.start(it, u, mobileUA, null, null, t.incognito, force = m, profileName = profileNameFor(t)) }; Unit }
        val tiles = ArrayList<Triple<String, Int, () -> Unit>>()
        val downloadLink = link != null && FileNames.isDownloadUrl(link)
        if (link != null) {
            // A file link's most likely action is Download, glowing first; peeking it would
            // only start the download. Ordinary links keep Peek first.
            if (downloadLink) tiles += Triple("Download", R.drawable.ic_download) { save(link) }
            else if (link.startsWith("http")) tiles += Triple("Peek", R.drawable.ic_tabs) { openPeek(t, link) }
            tiles += Triple("New tab", R.drawable.ic_plus) { openTab(link, parent = t); Unit }
            if (link.startsWith("http") && spaces.size >= 2) tiles += Triple("Space", R.drawable.ic_external) { openLinkInSpaceSheet(link, t) }
            if (!link.startsWith("http")) tiles += Triple("Background", R.drawable.ic_tabs) { openTab(link, parent = t, select = false); Unit }
            tiles += Triple("Copy", R.drawable.ic_copy) { copy(link) }
            tiles += Triple("Share", R.drawable.ic_share) { share(link, null) }
        } else if (image != null) {
            tiles += Triple("Save", R.drawable.ic_download) { save(image) }
            tiles += Triple("Open", R.drawable.ic_image) { openTab(image, parent = t); Unit }
            tiles += Triple("Lens", R.drawable.ic_search) { openTab("https://lens.google.com/uploadbyurl?url=" + Uri.encode(image), parent = t); Unit }
            tiles += Triple("Share", R.drawable.ic_share) { share(image, null) }
        }
        val sky = Kit.sky()
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        tiles.forEachIndexed { i, (label, icon, go) ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                val tile = Kit.tile(this@BrowserActivity, icon, 0, 44f)
                tile.background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(sky[0], sky[1])).apply { cornerRadius = dp(18).toFloat() }
                if (i > 0) tile.background.alpha = 255 - i * 40   // the first, most likely choice glows strongest
                addView(tile, LinearLayout.LayoutParams(dp(64), dp(50)))
                addView(Kit.text(this@BrowserActivity, label, 12f, Kit.Colors(this@BrowserActivity).ink, Kit.FUNKY).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(7) })
                Kit.pressable(this)
                setOnClickListener { Haptics.tap(it); s.dismiss(); go() }
            }
            row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
        }
        s.add(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(10)) })
        if (link != null) {
            if (link.startsWith("http")) s.option("Open", null, R.drawable.ic_link) { load(t, link) }
            if (link.startsWith("http")) s.option("Open in background", null, R.drawable.ic_tabs) { openTab(link, parent = t, select = false) }
            if (!t.incognito) s.option("Open in incognito tab", null, R.drawable.ic_incognito) { openTab(link, parent = null, incognito = true, linkDesktop = t.desktop) }
            s.option("Open in app", null, R.drawable.ic_external) { openExternal(Uri.parse(link), null) }
            if (!downloadLink) s.option("Download link", null, R.drawable.ic_download) { save(link) }
            // the opposite of the Settings choice, right here (never external from incognito)
            when (app.ember.browser.data.Prefs.downloadMethod) {
                app.ember.browser.data.DownloadMethod.IN_APP ->
                    if (!t.incognito) s.option("Download externally", null, R.drawable.ic_external) {
                        saveAs(link, app.ember.browser.data.DownloadMethod.EXTERNAL) }
                app.ember.browser.data.DownloadMethod.EXTERNAL ->
                    s.option("Download in app", null, R.drawable.ic_download) {
                        saveAs(link, app.ember.browser.data.DownloadMethod.IN_APP) }
                app.ember.browser.data.DownloadMethod.ASK -> {
                    s.option("Download in app", null, R.drawable.ic_download) {
                        saveAs(link, app.ember.browser.data.DownloadMethod.IN_APP) }
                    if (!t.incognito) s.option("Download externally", null, R.drawable.ic_external) {
                        saveAs(link, app.ember.browser.data.DownloadMethod.EXTERNAL) }
                }
            }
        }
        if (image != null) {
            if (link != null) {
                s.option("Save image", null, R.drawable.ic_download) { save(image) }
                s.option("Open image in new tab", null, R.drawable.ic_image) { openTab(image, parent = t) }
                s.option("Search image with Google Lens", null, R.drawable.ic_search) { openTab("https://lens.google.com/uploadbyurl?url=" + Uri.encode(image), parent = t) }
            }
            s.option("Copy image link", null, R.drawable.ic_link) { copy(image) }
        }
        for (item in app.ember.browser.ext.Extensions.contextMenuItems(t, link, image, selection, editable)) {
            s.option(item.title, item.extName, null) {
                val info = JSONObject()
                    .put("menuItemId", item.menuId)
                    .put("pageUrl", t.url)
                    .put("frameUrl", t.url)
                    .put("selectionText", selection.orEmpty())
                    .put("editable", editable)
                    .put("mediaType", if (image != null) "image" else "link")
                if (link != null) info.put("linkUrl", link)
                if (image != null) info.put("srcUrl", image)
                app.ember.browser.ext.Extensions.invokeContextMenu(item, info, wxTabJson(t))
            }
        }
        s.show()
    }

    private fun copy(raw: String) {
        val text = UrlUtil.clean(raw)
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("link", text))
        island.flash("✓ Link copied")
    }

    private fun share(raw: String, subject: String?) {
        runCatching {
            val text = UrlUtil.clean(raw)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, subject), "Share"))
        }.onFailure { island.flash("Nothing to share with") }
    }

    // =================================================================== permissions

    /** "Block" answers, kept until Orion closes, so a site can't nag; "Allow" is saved in Prefs. */
    private val blockedPerms = HashSet<String>()

    private fun askWebPermission(req: PermissionRequest, incognito: Boolean) {
        // Protected media id (Widevine) is not a privacy prompt in any browser; asking meant
        // one Block tap silently broke every DRM video on that site for the session.
        if (req.resources.all { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }) {
            req.grant(req.resources); return
        }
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
        val host = req.origin.host ?: req.origin.toString()
        val kinds = wanted.map { when (it) { PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "cam"; PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "mic"; else -> "drm" } }
        val decide: (Boolean) -> Unit = { ok ->
            if (!ok) {
                kinds.forEach { blockedPerms += "${if (incognito) "i" else "n"}:$it:$host" }
                runCatching { req.deny() }
            } else {
                val need = ArrayList<String>()
                if (cam) need += Manifest.permission.CAMERA
                if (mic) need += Manifest.permission.RECORD_AUDIO
                val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) {
                    if (!incognito) kinds.forEach { Prefs.allowPerm(host, it) }
                    runCatching { req.grant(wanted.toTypedArray()) }
                } else {
                    val wasEmpty = pendingPermissions.isEmpty()
                    pendingPermissions += Triple(req, host, incognito)
                    if (wasEmpty) requestPermissions(missing.toTypedArray(), PERM_WEB)
                }
            }
        }
        when {
            !incognito && kinds.all { Prefs.permAllowed(host, it) } -> decide(true)
            kinds.any { "${if (incognito) "i" else "n"}:$it:$host" in blockedPerms } -> runCatching { req.deny() }
            else -> island.ask(icon, host, what, "Block", "Allow", cb = decide)
        }
    }

    private fun clearPendingCamera(deleteFile: Boolean) {
        if (deleteFile) runCatching { pendingCameraFile?.delete() }
        pendingCameraFile = null
        pendingCameraUri = null
    }

    private fun createCameraIntent(video: Boolean): Intent? = runCatching {
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 3_600_000L
        dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        val file = File.createTempFile(if (video) "vid_" else "img_", if (video) ".mp4" else ".jpg", dir)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        pendingCameraFile = file
        pendingCameraUri = uri
        Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }.getOrNull()

    private fun launchFileChooser(params: WebChromeClient.FileChooserParams, allowCamera: Boolean): Boolean {
        val accepts = params.acceptTypes.orEmpty().map { it.lowercase() }
        val wantsImage = accepts.any { it.contains("image/") || it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") }
        val wantsVideo = accepts.any { it.contains("video/") || it.endsWith(".mp4") || it.endsWith(".webm") }
        val wantsAny = accepts.all { it.isBlank() } || accepts.any { it == "*/*" }
        val mediaWanted = wantsImage || wantsVideo || wantsAny
        val isVideo = wantsVideo && !wantsImage
        val hasCamPerm = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (allowCamera && params.isCaptureEnabled && mediaWanted) {
            if (!hasCamPerm) {
                pendingFileParams = params
                requestPermissions(arrayOf(Manifest.permission.CAMERA), PERM_CAMERA_FILE)
                return true
            }
            val camIntent = createCameraIntent(isVideo)
            if (camIntent != null) {
                try {
                    startActivityForResult(camIntent, REQ_FILE)
                    return true
                } catch (_: ActivityNotFoundException) {
                    clearPendingCamera(deleteFile = true)
                }
            }
        }
        return try {
            val chooser = Intent.createChooser(params.createIntent(), "Choose a file")
            if (allowCamera && hasCamPerm && mediaWanted) {
                createCameraIntent(isVideo)?.let {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(it))
                }
            }
            startActivityForResult(chooser, REQ_FILE)
            true
        } catch (_: ActivityNotFoundException) {
            clearPendingCamera(deleteFile = true)
            false
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        when (code) {
            PERM_WEB -> {
                val asked = perms.toSet()
                val batch = pendingPermissions.toList()
                pendingPermissions.clear()
                val ok = HashSet<String>()
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) ok += PermissionRequest.RESOURCE_VIDEO_CAPTURE
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) ok += PermissionRequest.RESOURCE_AUDIO_CAPTURE
                ok += PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                val nextMissing = LinkedHashSet<String>()
                for (entry in batch) {
                    val (req, host, incognito) = entry
                    val stillNeeded = buildList {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in req.resources &&
                            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
                            Manifest.permission.CAMERA !in asked) add(Manifest.permission.CAMERA)
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources &&
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED &&
                            Manifest.permission.RECORD_AUDIO !in asked) add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (stillNeeded.isNotEmpty()) {
                        pendingPermissions += entry
                        nextMissing += stillNeeded
                        continue
                    }
                    val grant = req.resources.filter { it in ok }
                    runCatching {
                        if (grant.isEmpty()) req.deny()
                        else {
                            if (!incognito) grant.forEach {
                                val k = when (it) { PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "cam"; PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "mic"; else -> "drm" }
                                Prefs.allowPerm(host, k)
                            }
                            req.grant(grant.toTypedArray())
                        }
                    }
                }
                if (nextMissing.isNotEmpty()) requestPermissions(nextMissing.toTypedArray(), PERM_WEB)
            }
            PERM_CAMERA_FILE -> {
                val params = pendingFileParams ?: return
                pendingFileParams = null
                val granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (!launchFileChooser(params, allowCamera = granted)) {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = null
                }
            }
            PERM_GEO -> pendingGeo?.let { g ->
                val granted = results.any { it == PackageManager.PERMISSION_GRANTED }
                if (granted && !g.incognito) Prefs.allowPerm(g.host, "geo")
                g.cb.invoke(g.origin, granted, false)
                pendingGeo = null
            }
            // just granted: repost the media notification that couldn't show before
            PERM_NOTIF -> if (results.any { it == PackageManager.PERMISSION_GRANTED }) updateMediaIsland()
        }
    }

    // =================================================================== Orion's own pages, as tabs

    /** Settings / History / Bookmarks / Downloads: the tab that already shows it, or a new one next to this. */
    fun openInternal(name: String) {
        tabs.firstOrNull { it.internal == name && it.spaceId == activeSpaceId }?.let {
            if (wallet.showing) wallet.dismiss { select(it) } else select(it); return
        }
        val t = Tab(TabIds.next(), ORION_SCHEME + name, INTERNAL_PAGES[name] ?: name, parentId = current?.id, spaceId = activeSpaceId)
        val idx = current?.let { tabs.indexOf(it) }?.takeIf { it >= 0 }
        if (idx != null) tabs.add(idx + 1, t) else tabs.add(t)
        select(t)
    }

    private fun ensureDesktopViewport(view: WebView) {
        view.evaluateJavascript(
            "(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');m.name='viewport';document.head&&document.head.appendChild(m)}if(m.content!=='width=1024')m.content='width=1024';})();",
            null,
        )
    }

    private fun openPdfInTab(sourceTab: Tab, url: String, name: String, ua: String?, profileName: String?) {
        val cleanName = FileNames.clean(name)?.let { if (it.endsWith(".pdf", true)) it else "$it.pdf" } ?: "Document.pdf"
        island.flash("Opening PDF…")
        val referer = sourceTab.webView?.url?.takeIf { it.startsWith("http") }
        val cookieOrigin = WebApps.originOf(url)
        val incognito = sourceTab.incognito
        val parentSpace = sourceTab.spaceId
        val targetTab = if (sourceTab.webView?.copyBackForwardList()?.size == 0 && sourceTab.parentId != null) sourceTab else null
        runIo {
            val outDir = File(cacheDir, "pdfs").apply { mkdirs() }
            val outFile = File(outDir, "pdf_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.pdf")
            val ok = runCatching {
                outFile.outputStream().use { out ->
                    WebViewSetup.fetchToStreamBounded(
                        startUrl = url,
                        maxBytes = 64 * 1024 * 1024,
                        output = out,
                        cookieOrigin = cookieOrigin,
                        profileName = profileName,
                        userAgent = ua,
                        referer = referer,
                        readTimeoutMs = 20_000,
                    )
                }
            }.getOrDefault(false)
            if (!ok) outFile.delete()
            main.post {
                if (isDestroyed || isFinishing) { outFile.delete(); return@post }
                if (!ok) {
                    island.flash("Couldn't open PDF")
                    return@post
                }
                val tab = targetTab?.takeIf { it in tabs } ?: Tab(TabIds.next(), url, cleanName, incognito = incognito, parentId = sourceTab.id, spaceId = parentSpace).also {
                    val idx = tabs.indexOf(sourceTab).takeIf { i -> i >= 0 }
                    if (idx != null) tabs.add(idx + 1, it) else tabs.add(it)
                }
                tab.screen?.let { sc -> sc.onHide(); webContainer.removeView(sc.root); sc.onDestroy(); tab.screen = null }
                tab.webView?.let { w -> destroyWebView(w); tab.webView = null }
                if (tab.pdfIsTemp) tab.pdfFile?.delete()
                tab.url = url; tab.pageUrl = url; tab.title = cleanName
                tab.pdfFile = outFile; tab.pdfUri = null; tab.pdfName = cleanName; tab.pdfSourceUrl = url; tab.pdfIsTemp = true
                select(tab)
            }
        }
    }

    fun openPdfUri(uri: Uri, name: String) {
        val cleanName = name.ifBlank { "Document.pdf" }
        val tab = Tab(TabIds.next(), uri.toString(), cleanName, incognito = false, parentId = current?.id, spaceId = activeSpaceId).apply {
            pdfFile = null; pdfUri = uri; pdfName = cleanName; pdfSourceUrl = null; pdfIsTemp = false
        }
        val idx = current?.let { tabs.indexOf(it) }?.takeIf { it >= 0 }
        if (idx != null) tabs.add(idx + 1, tab) else tabs.add(tab)
        select(tab)
    }

    private fun handlePdfAction(t: Tab, action: String) {
        val name = t.pdfName ?: "Document.pdf"
        val shareUri: Uri? = t.pdfUri ?: t.pdfFile?.let { f ->
            runCatching { androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f) }.getOrNull()
        }
        when (action) {
            "save" -> {
                val src = t.pdfSourceUrl
                val file = t.pdfFile
                if (file != null && file.exists()) {
                    runIo {
                        val saved = runCatching {
                            if (Build.VERSION.SDK_INT >= 29) {
                                val cv = android.content.ContentValues().apply {
                                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, FileNames.clean(name) ?: "Document.pdf")
                                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/pdf")
                                }
                                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
                                contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("no stream")
                            } else {
                                @Suppress("DEPRECATION")
                                val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                                file.copyTo(File(dir, FileNames.clean(name) ?: "Document.pdf"), overwrite = true)
                            }
                            true
                        }.getOrDefault(false)
                        runOnUiThread { island.flash(if (saved) "✓ Saved to Downloads" else "Couldn't save PDF") }
                    }
                } else if (src != null) {
                    current?.webView?.let { w -> downloads.start(w, src, mobileUA, "attachment; filename=\"$name\"", "application/pdf", t.incognito, profileNameFor(t)) }
                } else {
                    island.flash("Already in Downloads")
                }
            }
            "share" -> if (shareUri != null) {
                runCatching {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/pdf")
                        .putExtra(Intent.EXTRA_STREAM, shareUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                }.onFailure { island.flash("Couldn't share PDF") }
            }
            "external" -> if (shareUri != null) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(shareUri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.onFailure { island.flash("No app can open this PDF") }
            }
        }
    }

    private fun buildScreen(t: Tab): app.ember.browser.ui.Screen = when {
        t.pdfFile != null || t.pdfUri != null -> app.ember.browser.ui.PdfViewer(
            this, this, t.pdfFile, t.pdfUri, t.pdfName ?: t.displayTitle,
            onAction = { act -> handlePdfAction(t, act) },
            onFeedback = { msg -> island.flash(msg) },
        )
        t.internal == "settings" -> app.ember.browser.ui.SettingsScreen(this, this)
        t.internal == "downloads" -> app.ember.browser.ui.DownloadsScreen(this, this)
        t.internal == "bookmarks" -> app.ember.browser.ui.ListScreen(this, this, "bookmarks")
        t.internal == "extensions" -> app.ember.browser.ui.ExtStoreScreen(this, this, pendingStoreQuery, pendingStoreSite).also {
            pendingStoreQuery = null; pendingStoreSite = null
        }
        else -> app.ember.browser.ui.ListScreen(this, this, "history")
    }.also { it.create() }

    private fun showScreen(t: Tab) {
        val sc = t.screen ?: buildScreen(t).also { t.screen = it }
        (sc.root.parent as? ViewGroup)?.removeView(sc.root)
        webContainer.addView(sc.root, FrameLayout.LayoutParams(-1, -1))
        sc.onShow()
        island.setReading(false)
        swipe.isRefreshing = false
        swipe.isEnabled = false
        if (island.face == Face.FIND || island.face == Face.SHIELD || island.face == Face.ACTIONS) island.rest()
        updateIsland()
        updateLift()
        main.post { sleepTabs(liveTabLimit) }
    }

    private fun tabOf(s: app.ember.browser.ui.Screen) = tabs.firstOrNull { it.screen === s }

    override fun screenOpen(s: app.ember.browser.ui.Screen, url: String) {
        val t = tabOf(s) ?: return
        // the page you picked opens right here, in the Orion page's tab (back closes it)
        t.fresh = true
        load(t, url)
        updateIsland()
    }
    private val screenRequests = HashMap<Int, app.ember.browser.ui.Screen>()
    @Suppress("DEPRECATION")
    override fun screenForResult(s: app.ember.browser.ui.Screen, i: Intent, req: Int) {
        val code = 4000 + req
        screenRequests[code] = s
        runCatching { startActivityForResult(i, code) }
    }
    override fun screenThemeChanged() {
        saveTabs()
        // Recreate shows the theme's windowBackground first (white in light
        // mode) — paint it the new theme's page colour so a dark theme
        // doesn't flash white on the way in.
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(
            app.ember.browser.ui.Palette.WALLET_BG))
        recreate()
    }

    /** Glass clarity slider released: repaint the pill in place (a full recreate
     *  for one tint step flickered and reset the Settings scroll). The slider
     *  drives the navigation pill only; every other surface is official. */
    override fun screenClarityChanged() {
        themeVersion = Palette.version  // onResume must not recreate for this
        island.refreshGlass()
        updateIsland()
    }

    /** An Orion page's icon, as a bitmap for the pill and the tab cards. */
    private val internalIcons = HashMap<String, Bitmap>()
    private fun internalIcon(name: String): Bitmap = internalIcons.getOrPut(name) {
        val res = when (name) { "settings" -> R.drawable.ic_settings; "downloads" -> R.drawable.ic_download
            "bookmarks" -> R.drawable.ic_bookmark; "extensions" -> R.drawable.ic_extensions; else -> R.drawable.ic_history }
        val d = getDrawable(res)!!.mutate().apply { setTint(Color.WHITE) }
        val px = dp(40); val pad = dp(9)
        Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { b ->
            val c = Canvas(b); c.drawColor(0xFF2C2C2E.toInt()); d.setBounds(pad, pad, px - pad, px - pad); d.draw(c)
        }
    }

    @Deprecated("Activity result API needs AndroidX Activity; plain Activity keeps the app small")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        screenRequests.remove(requestCode)?.let { it.onActivityResult(requestCode - 4000, resultCode, data); return }
        com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode, resultCode, data)?.let { r ->
            val text = r.contents ?: return
            val url = UrlUtil.fromInput(text, allowLocalSchemes = false)
            val cur = current
            if (cur != null && cur.isHome) load(cur, url) else openTab(url, parent = null)
            return
        }
        if (requestCode == REQ_EXT_IMPORT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            app.ember.browser.ui.ExtUi.importFromUri(
                act = this, io = io, main = main, uri = uri,
                onError = { app.ember.browser.ui.ExtUi.showErrorSheet(this, "Couldn't install extension", it) },
                onInstalled = { ext ->
                    island.flash("Installed ${ext.row.name}")
                    onExtensionsChanged(ext.row.id, fromSettings = false)
                },
            )
            return
        }
        if (requestCode == REQ_FILE) {
            val cb = fileCallback ?: return
            fileCallback = null
            val clip = data?.clipData
            val uris: Array<Uri>? = when {
                resultCode != RESULT_OK -> null
                clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                else -> WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                    ?: pendingCameraUri?.takeIf { (pendingCameraFile?.length() ?: 0L) > 0L }?.let { arrayOf(it) }
            }
            clearPendingCamera(deleteFile = uris == null || uris.firstOrNull() != pendingCameraUri)
            cb.onReceiveValue(uris)
        }
    }

    // =================================================================== back (Android edge swipe)

    @Deprecated("Still called for targetSdk 35 without enableOnBackInvokedCallback")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val t = current
        when {
            customView != null -> exitFullscreen()
            gestureGuide.showing -> { gestureGuide.skip(); Unit }
            peek != null -> peek?.leave(0)
            wallet.showing -> wallet.back()
            island.face.big || island.face == Face.FLASH -> island.rest()
            (t?.screen as? app.ember.browser.ui.ExtStoreScreen)?.goBackIfPossible() == true -> Unit
            (t?.screen as? app.ember.browser.ui.PdfViewer)?.let { it.clearSelectionIfActive() || it.closeSearchIfOpen() } == true -> Unit
            (t?.screen as? app.ember.browser.ui.DownloadsScreen)?.cancelSelectIfActive() == true -> Unit
            t == null || !back(t) -> moveTaskToBack(true)
        }
    }
}
