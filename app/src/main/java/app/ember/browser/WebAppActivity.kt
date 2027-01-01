package app.ember.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebViewFeature
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Prefs
import app.ember.browser.ext.Extensions
import app.ember.browser.ui.ExtUi
import app.ember.browser.ui.Haptics
import app.ember.browser.ui.Kit
import app.ember.browser.ui.Palette
import app.ember.browser.ui.Sheet
import app.ember.browser.ui.Theme
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Chromeless standalone host for installed Web Apps (PWAs).
 * - Own Recents task via `documentLaunchMode="intoExisting"` + `taskAffinity=""` + unique data URI.
 * - Reuses ORION WebView hardening, Rust adblock, Extensions, Downloads, MediaService, and Spaces `ProfileStore`.
 * - Strictly validates incoming shortcut `pwa_id` against saved [Prefs.webAppsJson].
 */
class WebAppActivity : Activity(), Downloads.Ui, MediaService.Controller {

    private lateinit var app: WebApp
    private lateinit var space: Space
    private var profileName: String? = null
    private lateinit var tab: Tab
    private lateinit var root: FrameLayout
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var webHost: FrameLayout
    private lateinit var outOfScopeBar: LinearLayout
    private lateinit var outOfScopeDomain: TextView
    private lateinit var outOfScopeLock: ImageView
    private lateinit var menuChip: ImageView
    private lateinit var popupOverlay: FrameLayout
    private lateinit var popupDomain: TextView
    private lateinit var popupHost: FrameLayout
    private lateinit var fullscreen: FrameLayout
    private lateinit var toastBar: TextView
    private lateinit var splashOverlay: FrameLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var downloads: Downloads

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val scriptletHandles = HashMap<WebView, List<ScriptHandler>>()
    private val sslBypass = ConcurrentHashMap.newKeySet<String>()
    private var docStartScripts = false
    private var mobileUA = ""
    private var chromeVer = "131"
    private var defaultUaMeta: UserAgentMetadata? = null
    private var mainWeb: WebView? = null
    private var popupWeb: WebView? = null
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPerm: Pair<PermissionRequest, Boolean>? = null
    private var pendingGeo: Triple<String, String, GeolocationPermissions.Callback>? = null
    private var mediaPlaying = false
    private var mediaStarted = false
    private var mediaTitle = ""
    private var mediaPosMs = 0L
    private var mediaDurMs = 0L
    private var mediaRate = 1f
    private var mediaArtUrl = ""
    private var mediaArtBmp: Bitmap? = null
    private var cachedIconBmp: Bitmap? = null
    private var inScope = true
    private var splashDismissed = false
    private var insetTop = 0
    private var insetBottom = 0
    private var insetIme = 0
    // Chip dim state: scroll events fire per frame, and restarting the
    // alpha animator (plus re-arming the fade timer) on every one of them
    // was main-thread churn competing with the scroll itself.
    private var chipDimmed = false
    private val fadeChip = Runnable {
        chipDimmed = true
        menuChip.animate().alpha(0.25f).setDuration(320).start()
    }
    private val hideToast = Runnable { toastBar.animate().alpha(0f).setDuration(220).withEndAction { toastBar.visibility = View.GONE }.start() }
    private val splashTimeout = Runnable { dismissSplash() }
    private val mediaNavStop = Runnable {
        if (!mediaPlaying && mediaStarted) resetMediaState()
    }
    private val engineListener: () -> Unit = {
        WebViewSetup.refreshScriptlets(listOfNotNull(mainWeb, popupWeb), docStartScripts, scriptletHandles)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val resolved = resolveApp(intent)
        if (resolved == null) { finish(); return }
        app = resolved
        cachedIconBmp = WebViewSetup.loadIconBitmap(this, app)
        val spaces = Spaces.decodeJson(Prefs.spacesJson)
        space = Spaces.findSpace(app.spaceId, spaces)
        profileName = WebViewSetup.profileNameForSpace(space.id, incognito = false, spaces = spaces)
        val initialUrl = WebApps.normalizeStartUrl(app.startUrl)
        tab = Tab(TabIds.next(), initialUrl, app.name, incognito = false, spaceId = space.id)

        EmberApp.applyTheme(this)
        PageScripts.load(this)
        docStartScripts = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        val def = WebSettings.getDefaultUserAgent(this)
        mobileUA = def.replace("; wv)", ")").replace(Regex("Version/\\d+\\.\\d+ "), "")
        chromeVer = UserClient.extractChromeVersion(def)
        downloads = Downloads(this, this)

        applyTaskDescription()
        buildUi()
        registerHooks()

        Adblock.addEngineChangedListener(engineListener)
        val w = createWebView(tab, isPopup = false)
        mainWeb = w
        webHost.addView(w, FrameLayout.LayoutParams(-1, -1))
        applyDesktop(tab, Prefs.isDesktopFor(tab.host), tab.host)
        updateCacheMode(w)
        w.loadUrl(initialUrl)
        updateScopeChrome(initialUrl)
        scheduleChipFade()
        main.postDelayed(splashTimeout, 1800L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val next = resolveApp(intent) ?: return
        if (next.id != app.id) return
        app = next
        cachedIconBmp = WebViewSetup.loadIconBitmap(this, app)
        applyTaskDescription()
    }

    private fun resolveApp(i: Intent?): WebApp? {
        if (i == null || i.action != WebApps.ACTION_OPEN) return null
        val id = i.getStringExtra("pwa_id")?.takeIf { WebApps.isSafeId(it) }
            ?: i.data?.takeIf { it.scheme == WebApps.SCHEME_DATA }?.host?.takeIf { WebApps.isSafeId(it) }
            ?: return null
        return WebApps.findById(WebApps.decodeJson(Prefs.webAppsJson), id)
    }

    private fun applyTaskDescription() {
        val bmp = cachedIconBmp
        val color = (app.themeColor or 0xFF000000.toInt())
        if (Build.VERSION.SDK_INT >= 28) {
            setTaskDescription(ActivityManager.TaskDescription(app.name, bmp, color))
        } else {
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(app.name, bmp, color))
        }
    }

    private fun registerHooks() {
        Extensions.registerTabUiHooks(
            tab.id,
            Extensions.UiHooks(
                onOpenTab = { url, _ -> openInOrion(url) },
                onDownload = { _, dlUrl, dlName ->
                    val w = mainWeb ?: return@UiHooks
                    val cd = dlName?.replace("\"", "")?.let { "attachment; filename=\"$it\"" }
                    downloads.start(w, dlUrl, w.settings.userAgentString, cd, null, false, profileName = profileName) {}
                },
                onNotify = { title, text -> flash(if (text.isNotBlank()) "$title: $text" else title) },
                onConnectConfirm = { extName, targetHost, pageHost, cb ->
                    ExtUi.openConnectConfirmSheet(this, extName, targetHost, pageHost, cb)
                },
            ),
        )
    }

    private fun buildUi() {
        val col = Kit.Colors(this)
        val splashBg = WebApps.resolveSplashColor(app, col.bg)
        val splashInk = if (Kit.luminance(splashBg) > 0.65) 0xFF111113.toInt() else Color.WHITE
        root = FrameLayout(this).apply { setBackgroundColor(splashBg) }
        webHost = FrameLayout(this)
        swipe = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(app.themeColor)
            setOnRefreshListener {
                mainWeb?.let { updateCacheMode(it); it.reload() } ?: run { isRefreshing = false }
            }
            setOnChildScrollUpCallback { _, _ -> (mainWeb?.scrollY ?: 0) > 0 || !tab.atTop }
            addView(webHost, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(swipe, FrameLayout.LayoutParams(-1, -1))

        // Out-of-scope top bar (keeps OAuth redirects & external links transparent without breaking sign-in)
        outOfScopeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(8).toFloat()
            setBackgroundColor(col.card)
            setPadding(dp(12), dp(8), dp(8), dp(8))

            outOfScopeLock = ImageView(this@WebAppActivity).apply {
                setImageResource(R.drawable.ic_lock)
                setColorFilter(col.soft)
            }
            addView(outOfScopeLock, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
            outOfScopeDomain = Kit.text(this@WebAppActivity, "", 13.5f, col.ink, Kit.MEDIUM).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            addView(outOfScopeDomain, LinearLayout.LayoutParams(0, -2, 1f))
            addView(chipBtn("App", col) { Haptics.tap(it); mainWeb?.loadUrl(WebApps.normalizeStartUrl(app.startUrl)) },
                LinearLayout.LayoutParams(-2, dp(32)).apply { marginStart = dp(6) })
            addView(chipBtn("ORION", col) { Haptics.tap(it); openInOrion(mainWeb?.url ?: app.startUrl) },
                LinearLayout.LayoutParams(-2, dp(32)).apply { marginStart = dp(6) })
        }
        root.addView(outOfScopeBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Subtle auto-fading corner chip (fades to 0.25f when idle — never fully hidden for fixed-layout SPAs)
        menuChip = ImageView(this).apply {
            setImageResource(R.drawable.ic_more)
            setColorFilter(col.ink)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((col.card and 0x00FFFFFF) or 0xD9000000.toInt())
                setStroke(dp(1), col.line)
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            alpha = 0.85f
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                wakeChip()
                openMenuSheet()
            }
        }
        root.addView(menuChip, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.END))

        // Stacked OAuth / window.open popup overlay (preserves window.opener + postMessage)
        popupOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            elevation = dp(14).toFloat()
            setBackgroundColor(col.bg)
            val wrap = LinearLayout(this@WebAppActivity).apply { orientation = LinearLayout.VERTICAL }
            val bar = LinearLayout(this@WebAppActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(col.card)
                setPadding(dp(14), dp(10), dp(10), dp(10))
                addView(ImageView(this@WebAppActivity).apply {
                    setImageResource(R.drawable.ic_lock); setColorFilter(col.soft)
                }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) })
                popupDomain = Kit.text(this@WebAppActivity, "", 13.5f, col.ink, Kit.MEDIUM).apply { maxLines = 1 }
                addView(popupDomain, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageView(this@WebAppActivity).apply {
                    setImageResource(R.drawable.ic_close); setColorFilter(col.ink)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    Kit.pressable(this)
                    setOnClickListener { closePopup() }
                }, LinearLayout.LayoutParams(dp(36), dp(36)))
            }
            popupHost = FrameLayout(this@WebAppActivity)
            wrap.addView(bar, LinearLayout.LayoutParams(-1, -2))
            wrap.addView(popupHost, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(wrap, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(popupOverlay, FrameLayout.LayoutParams(-1, -1))

        // Lightweight bottom feedback bar (downloads, copy confirmation, extension toasts)
        toastBar = Kit.text(this, "", 13.5f, Color.WHITE, Kit.MEDIUM).apply {
            visibility = View.GONE
            alpha = 0f
            elevation = dp(16).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0xEE18181B.toInt())
            }
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        root.addView(toastBar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        // Compact Find-in-page bar (lifted above bottom inset / IME)
        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(col.card)
                setStroke(dp(1), col.line)
            }
            setPadding(dp(14), dp(6), dp(6), dp(6))

            findInput = EditText(this@WebAppActivity).apply {
                hint = "Find in page…"
                setTextColor(col.ink)
                setHintTextColor(col.soft)
                background = null
                isSingleLine = true
                textSize = 14f
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setOnEditorActionListener { _, id, _ ->
                    if (id == EditorInfo.IME_ACTION_SEARCH) {
                        mainWeb?.findNext(true)
                        true
                    } else false
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val q = s?.toString().orEmpty()
                        if (q.isEmpty()) {
                            mainWeb?.clearMatches()
                            findCount.text = ""
                        } else {
                            mainWeb?.findAllAsync(q)
                        }
                    }
                })
            }
            addView(findInput, LinearLayout.LayoutParams(0, -2, 1f))
            findCount = Kit.text(this@WebAppActivity, "", 12f, col.soft, Kit.BOLD).apply {
                setPadding(dp(6), 0, dp(4), 0)
            }
            addView(findCount)
            addView(findIconBtn(R.drawable.ic_chevron_down, 180f, col, "Previous match") { mainWeb?.findNext(false) })
            addView(findIconBtn(R.drawable.ic_chevron_down, 0f, col, "Next match") { mainWeb?.findNext(true) })
            addView(findIconBtn(R.drawable.ic_close, 0f, col, "Close find") { closeFind() })
        }
        root.addView(findBar, FrameLayout.LayoutParams(-1, dp(46), Gravity.BOTTOM).apply {
            marginStart = dp(12); marginEnd = dp(12)
        })

        // Instant branded splash overlay (cached adaptive icon + app name on background_color)
        splashOverlay = FrameLayout(this).apply {
            setBackgroundColor(splashBg)
            elevation = dp(18).toFloat()
            isClickable = true
            isFocusable = true
            val center = LinearLayout(this@WebAppActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val iconHolder: View = if (cachedIconBmp != null) {
                ImageView(this@WebAppActivity).apply {
                    setImageBitmap(cachedIconBmp)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(22).toFloat()
                        setColor((app.themeColor or 0xFF000000.toInt()))
                    }
                    clipToOutline = true
                }
            } else {
                FrameLayout(this@WebAppActivity).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(22).toFloat()
                        setColor((app.themeColor or 0xFF000000.toInt()))
                    }
                    addView(Kit.text(this@WebAppActivity, app.name.firstOrNull()?.uppercaseChar()?.toString() ?: "A", 32f, Color.WHITE, Kit.FUNKY),
                        FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                }
            }
            center.addView(iconHolder, LinearLayout.LayoutParams(dp(84), dp(84)))
            center.addView(
                Kit.text(this@WebAppActivity, app.name, 18f, splashInk, Kit.FUNKY, lines = 2).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(24), dp(14), dp(24), 0)
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            addView(center, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        root.addView(splashOverlay, FrameLayout.LayoutParams(-1, -1))

        fullscreen = FrameLayout(this).apply {
            visibility = View.GONE
            elevation = dp(20).toFloat()
            setBackgroundColor(Color.BLACK)
        }
        root.addView(fullscreen, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        root.setOnApplyWindowInsetsListener { _, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = ins.getInsets(WindowInsets.Type.ime())
                insetTop = bars.top; insetBottom = bars.bottom; insetIme = ime.bottom
            } else {
                @Suppress("DEPRECATION")
                insetTop = ins.systemWindowInsetTop
                @Suppress("DEPRECATION")
                insetBottom = ins.systemWindowInsetBottom
                insetIme = 0
            }
            applyLayoutInsets()
            ins
        }
        applySystemBars(if (splashDismissed) app.themeColor else splashBg)
    }

    private fun applyLayoutInsets() {
        val showBar = !inScope
        outOfScopeBar.setPadding(dp(12), insetTop + dp(8), dp(8), dp(8))
        val topClear = if (showBar) outOfScopeBar.height.coerceAtLeast(insetTop + dp(48)) else insetTop
        (swipe.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = topClear
            bottomMargin = insetBottom
        }
        swipe.requestLayout()
        (menuChip.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = insetBottom + dp(16)
            marginEnd = dp(14)
        }
        menuChip.requestLayout()
        (popupOverlay.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = insetTop
            bottomMargin = insetBottom
        }
        popupOverlay.requestLayout()
        (toastBar.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = maxOf(insetBottom, insetIme) + dp(if (findBar.visibility == View.VISIBLE) 74 else 20)
        }
        toastBar.requestLayout()
        (findBar.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = maxOf(insetBottom, insetIme) + dp(12)
        }
        findBar.requestLayout()
    }

    private fun findIconBtn(iconRes: Int, rotationDeg: Float, col: Kit.Colors, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            rotation = rotationDeg
            setColorFilter(col.ink)
            contentDescription = desc
            setPadding(dp(7), dp(7), dp(7), dp(7))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }

    private fun openFind() {
        findBar.visibility = View.VISIBLE
        menuChip.visibility = View.GONE
        applyLayoutInsets()
        findInput.requestFocus()
        getSystemService(InputMethodManager::class.java)?.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
        val q = findInput.text?.toString().orEmpty()
        if (q.isNotEmpty()) mainWeb?.findAllAsync(q)
    }

    private fun closeFind() {
        if (findBar.visibility != View.VISIBLE) return
        findBar.visibility = View.GONE
        mainWeb?.clearMatches()
        findCount.text = ""
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(findInput.windowToken, 0)
        findInput.clearFocus()
        if (inScope && customView == null) menuChip.visibility = View.VISIBLE
        applyLayoutInsets()
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateCacheMode(w: WebView) {
        w.settings.cacheMode = if (isOnline()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
    }

    private fun dismissSplash() {
        if (splashDismissed || !::splashOverlay.isInitialized) return
        splashDismissed = true
        main.removeCallbacks(splashTimeout)
        applySystemBars(if (inScope) app.themeColor else Kit.Colors(this).card)
        splashOverlay.animate().alpha(0f).setDuration(240).withEndAction {
            splashOverlay.visibility = View.GONE
            root.setBackgroundColor(Kit.Colors(this).bg)
        }.start()
    }

    private fun applySystemBars(bgColor: Int) {
        val col = Kit.Colors(this)
        val barColor = if (Palette.theme == Theme.PAPER) col.bg else (bgColor or 0xFF000000.toInt())
        val luma = (0.299 * Color.red(barColor) + 0.587 * Color.green(barColor) + 0.114 * Color.blue(barColor)) / 255.0
        @Suppress("DEPRECATION")
        window.statusBarColor = barColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = col.bg
        Kit.lightBars(this, luma > 0.65)
    }

    private fun chipBtn(label: String, col: Kit.Colors, onClick: (View) -> Unit): TextView =
        Kit.text(this, label, 12.5f, col.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(col.raised)
            }
            setPadding(dp(12), 0, dp(12), 0)
            Kit.pressable(this)
            setOnClickListener(onClick)
        }

    private fun updateScopeChrome(url: String?) {
        val nowInScope = url == null || url.startsWith("about:") || WebApps.isInScope(url, app.scope)
        inScope = nowInScope
        if (nowInScope) {
            outOfScopeBar.visibility = View.GONE
            menuChip.visibility = View.VISIBLE
            applySystemBars(app.themeColor)
        } else {
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            outOfScopeDomain.text = uri?.host?.removePrefix("www.") ?: url.orEmpty()
            outOfScopeLock.setImageResource(if (uri?.scheme == "https") R.drawable.ic_lock else R.drawable.ic_alert)
            outOfScopeBar.visibility = View.VISIBLE
            menuChip.visibility = View.GONE
            applySystemBars(Kit.Colors(this).card)
        }
        outOfScopeBar.post { applyLayoutInsets() }
    }

    private fun wakeChip() {
        main.removeCallbacks(fadeChip)
        if (chipDimmed) {
            chipDimmed = false
            menuChip.animate().alpha(0.88f).setDuration(140).start()
        }
        scheduleChipFade()
    }

    private fun scheduleChipFade() {
        main.removeCallbacks(fadeChip)
        main.postDelayed(fadeChip, 2500L)
    }

    private fun flash(msg: String) {
        main.removeCallbacks(hideToast)
        toastBar.text = msg
        toastBar.visibility = View.VISIBLE
        toastBar.animate().alpha(1f).setDuration(160).start()
        main.postDelayed(hideToast, 2400L)
    }

    // ---- WebView creation ----

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(targetTab: Tab, isPopup: Boolean): WebView {
        val w = object : WebView(this) {
            // Keep Chromium's audio & JS pipeline alive while the media notification is active
            // (playing, buffering, or paused) so notification Play/Pause/Next controls always execute.
            override fun onWindowVisibilityChanged(visibility: Int) {
                if (!isPopup && visibility != View.VISIBLE && Prefs.mediaPopup && (mediaPlaying || mediaStarted)) {
                    super.onWindowVisibilityChanged(View.VISIBLE)
                } else {
                    super.onWindowVisibilityChanged(visibility)
                }
            }
        }
        WebViewSetup.bindProfileAndCookies(w, profileName)
        WebViewSetup.configureBaseSettings(
            ctx = this,
            w = w,
            incognito = false,
            onDefaultUaMeta = { defaultUaMeta = it },
            captureUaMeta = defaultUaMeta == null,
        )
        w.settings.textZoom = Prefs.textZoomFor(targetTab.host)
        w.addJavascriptInterface(Adblock.Bridge(docStartScripts) { url -> runOnUiThread { onCspBlocked(url) } }, PageScripts.AB)
        w.addJavascriptInterface(downloads.Bridge(), PageScripts.DL)
        if (!isPopup) {
            w.addJavascriptInterface(AppMediaBridge(), PageScripts.MEDIA)
            w.addJavascriptInterface(AppScrollBridge(targetTab), PageScripts.SCROLL)
        }
        w.addJavascriptInterface(AppFocusBridge(), PageScripts.FOCUS)
        WebViewSetup.attachDocumentStartScripts(w, docStartScripts, scriptletHandles)
        if (!isPopup) Extensions.attach(w, targetTab, docStartScripts, profileNameOverride = profileName)
        w.setBackgroundColor(WebViewSetup.webBackgroundColor(this, targetTab.url, false))
        w.setOnScrollChangeListener { _, _, y, _, oldY ->
            if (!isPopup) {
                val dy = y - oldY
                if (dy > dp(8)) {
                    if (!chipDimmed) {
                        chipDimmed = true
                        main.removeCallbacks(fadeChip)
                        menuChip.animate().alpha(0.25f).setDuration(220).start()
                    }
                }
                else if (dy < -dp(8)) wakeChip()
            }
        }
        w.setDownloadListener { url, ua, cd, mime, _ ->
            downloads.start(w, url, ua, cd, mime, false, profileName = profileName) {}
        }
        if (!isPopup) {
            w.setFindListener { activeIdx, count, _ ->
                findCount.text = if (count > 0) "${activeIdx + 1}/$count" else "0/0"
            }
        }
        w.webViewClient = AppClient(targetTab, isPopup)
        w.webChromeClient = AppChrome(targetTab, isPopup)
        targetTab.webView = w
        return w
    }

    private fun onCspBlocked(url: String) {
        val u = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val origin = if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}" + if (u.port > 0) ":${u.port}" else "" else return
        val wasIn = origin in Prefs.cspOrigins
        Prefs.addCspOrigin(origin)
        if (!wasIn) engineListener()
    }

    private fun applyDesktop(t: Tab, on: Boolean, hostOverride: String? = t.host) {
        val siteId = Prefs.userClientFor(hostOverride)
        val id = siteId ?: Prefs.userClientId
        val custom = if (siteId == UserClient.Preset.CUSTOM.id) Prefs.customUserAgentFor(hostOverride) else Prefs.customUserAgent
        val resolved = UserClient.resolve(id, on, custom, mobileUA, chromeVer)
        t.desktop = resolved.desktopViewport
        t.webView?.let { UserClient.applyToWebView(it, resolved, defaultUaMeta) }
    }

    private inner class AppClient(private val t: Tab, private val isPopup: Boolean) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val uri = req.url
            val scheme = uri.scheme?.lowercase(Locale.US)
            if (req.isForMainFrame) t.mainNavUrl = uri.toString()
            if (scheme in WebViewSetup.BLOCKED_NAV_SCHEMES) return true
            if (scheme == "http" || scheme == "https") {
                val opener = if (isPopup) t.popupOpenerUrl else null
                if (req.isForMainFrame && opener != null && Adblock.shouldBlockPopup(uri.toString(), opener)) {
                    t.popupOpenerUrl = null
                    main.post { closePopup() }
                    return true
                }
                if (isPopup) popupDomain.text = uri.host?.removePrefix("www.") ?: uri.toString()
                return false
            }
            // Only prompt external app schemes on explicit user gesture (prevents silent hijack redirects).
            if (!req.hasGesture()) return true
            val parsed = runCatching {
                if (scheme == "intent") Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                else Intent(Intent.ACTION_VIEW, uri)
            }.getOrNull() ?: return true
            if (scheme == "intent") {
                parsed.action = Intent.ACTION_VIEW
                val dataScheme = parsed.data?.scheme?.lowercase(Locale.US)
                if (dataScheme != null && dataScheme in WebViewSetup.BLOCKED_NAV_SCHEMES) return true
            }
            parsed.addCategory(Intent.CATEGORY_BROWSABLE)
            parsed.component = null
            parsed.selector = null
            parsed.removeFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
            val label = parsed.resolveActivityInfo(packageManager, 0)?.loadLabel(packageManager)?.toString()
                ?.takeIf { it.isNotBlank() } ?: (scheme ?: "external app")
            Sheet(this@WebAppActivity, "Open external app?", "Leave ${app.name} and open $label?")
                .buttons("Stay", "Open") {
                    runCatching { startActivity(parsed) }.onFailure { flash("No app can open this link") }
                }.show()
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            t.url = url; t.pageUrl = url; t.mainNavUrl = url; t.atTop = true
            if (!isPopup) {
                Extensions.onPageStarted(t)
                updateScopeChrome(url)
                // Clear old track metadata immediately, but defer stopping MediaService (~5 s)
                // so full-page track navigations don't trigger a background foreground-service restart.
                if (mediaStarted) {
                    mediaPlaying = false
                    mediaTitle = ""
                    mediaArtUrl = ""
                    mediaArtBmp = null
                    mediaPosMs = 0L
                    mediaDurMs = 0L
                    mediaRate = 1f
                    main.removeCallbacks(mediaNavStop)
                    main.postDelayed(mediaNavStop, 5_000L)
                }
            } else {
                popupDomain.text = Uri.parse(url).host?.removePrefix("www.") ?: url
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            if (isPopup && url.startsWith("http")) t.popupOpenerUrl = null
            view.setBackgroundColor(WebViewSetup.webBackgroundColor(this@WebAppActivity, url, false, committed = true))
            if (!isPopup) main.postDelayed({ dismissSplash() }, 80L)
            if (!docStartScripts) {
                view.evaluateJavascript(PageScripts.main, null)
                if (!isPopup) Extensions.onFallbackPageCommit(view, t)
            }
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (!isPopup) swipe.isRefreshing = false
            view.title?.takeIf { it.isNotBlank() }?.let { t.title = it }
            if (!isPopup) updateScopeChrome(url)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            t.url = url; t.pageUrl = url
            if (!isPopup) updateScopeChrome(url)
        }

        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            if (req.isForMainFrame) req.url?.toString()?.let { t.mainNavUrl = it }
            runCatching { Extensions.intercept(req, false) }.getOrNull()?.let { return it }
            // Same extension stages as a browser tab: a Web App is not an
            // adblock-free zone for DNR/webRequest extensions (uBO Lite).
            val popupFrom = if (isPopup && req.isForMainFrame) t.popupOpenerUrl else null
            fun extOutcome(o: Extensions.DnrOutcome): WebResourceResponse? = when (o) {
                is Extensions.DnrOutcome.Response -> o.resp
                Extensions.DnrOutcome.Blocked -> {
                    main.post { closePopup(); flash("Popup blocked") }
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                        emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                is Extensions.DnrOutcome.Redirect -> {
                    main.post { if (popupWeb === view || mainWeb === view) view.loadUrl(o.url) }
                    WebResourceResponse("text/plain", "utf-8", 204, "No Content",
                        emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                }
                else -> null
            }
            var dnrAllow = false
            val dnr = Extensions.interceptDnr(req, t.pageUrl, false, t.id, popupFrom, profileName)
            if (dnr == Extensions.DnrOutcome.Allow) dnrAllow = true
            extOutcome(dnr)?.let { return it }
            val wr = runCatching {
                Extensions.interceptWebRequest(req, t.pageUrl, false, t.id, popupFrom, profileName)
            }.getOrDefault(Extensions.DnrOutcome.None)
            if (wr == Extensions.DnrOutcome.Allow) dnrAllow = true
            extOutcome(wr)?.let { return it }
            if (dnrAllow || Extensions.isAdblockSessionAllowed(t.id, t.pageUrl)) return null
            return Adblock.intercept(req, t.pageUrl)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val errUrl = error.url ?: ""
            val host = runCatching { Uri.parse(errUrl).host }.getOrNull() ?: ""
            val key = WebViewSetup.sslBypassKey(errUrl, space.id, false, error)
            if (key != null && key in sslBypass) { handler.proceed(); return }
            handler.cancel()
            val isMain = WebViewSetup.sslSameUrl(errUrl, t.mainNavUrl) || WebViewSetup.sslSameUrl(errUrl, view.url)
            if (!isMain || key == null) return
            Sheet(this@WebAppActivity, "Not safe", "The certificate for $host couldn't be verified.")
                .buttons("Back", "Proceed") {
                    sslBypass += key
                    view.loadUrl(errUrl)
                }.show()
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
            if (!req.isForMainFrame || isPopup) return
            flash("Can't load page")
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            destroyWebView(view)
            if (isPopup) {
                popupWeb = null
                popupHost.removeAllViews()
                popupOverlay.visibility = View.GONE
                return true
            }
            if (customView != null) exitFullscreen()
            resetMediaState()
            val next = createWebView(t, isPopup = false)
            mainWeb = next
            webHost.removeAllViews()
            webHost.addView(next, FrameLayout.LayoutParams(-1, -1))
            next.loadUrl(t.url.ifBlank { app.startUrl })
            return true
        }
    }

    private inner class AppChrome(private val t: Tab, private val isPopup: Boolean) : WebChromeClient() {
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!isUserGesture) return false
            val hit = runCatching { view.hitTestResult }.getOrNull()
            val hitUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) hit.extra else null
            if (!hitUrl.isNullOrBlank() && Adblock.shouldBlockPopup(hitUrl, t.pageUrl)) {
                flash("Blocked popup")
                return false
            }
            closePopup()
            val pt = Tab(TabIds.next(), "", app.name, incognito = false, spaceId = space.id).apply {
                popupOpenerUrl = t.pageUrl
            }
            val pw = createWebView(pt, isPopup = true)
            popupWeb = pw
            popupDomain.text = "Signing in…"
            popupHost.removeAllViews()
            popupHost.addView(pw, FrameLayout.LayoutParams(-1, -1))
            popupOverlay.visibility = View.VISIBLE
            (resultMsg.obj as WebView.WebViewTransport).webView = pw
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            if (window === popupWeb) closePopup()
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) { callback.onCustomViewHidden(); return }
            customView = view; customCallback = callback
            fullscreen.removeAllViews()
            fullscreen.addView(view, FrameLayout.LayoutParams(-1, -1))
            fullscreen.visibility = View.VISIBLE
            menuChip.visibility = View.GONE
            requestedOrientation = if (t.videoH > t.videoW && t.videoW > 0) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        override fun onHideCustomView() = exitFullscreen()

        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = cb
            val ok = runCatching { startActivityForResult(params.createIntent(), 1001) }.isSuccess
            if (!ok) fileCallback = null
            return ok
        }

        override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread {
            val host = request.origin.host ?: request.origin.toString()
            var decided = false
            val neededPerms = buildList {
                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources) add(Manifest.permission.CAMERA)
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) add(Manifest.permission.RECORD_AUDIO)
            }
            if (neededPerms.isEmpty()) { request.deny(); return@runOnUiThread }
            Sheet(this@WebAppActivity, host, "Requests camera or microphone access")
                .buttons("Block", "Allow") {
                    decided = true
                    val grantedRes = buildList {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources &&
                            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        ) add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources &&
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        ) add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    }
                    val missing = neededPerms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) {
                        if (grantedRes.isNotEmpty()) request.grant(grantedRes.toTypedArray()) else request.deny()
                    } else {
                        pendingPerm = request to true
                        requestPermissions(missing.toTypedArray(), 1002)
                    }
                }
                .onDismiss { if (!decided) request.deny() }
                .show()
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
            val host = Uri.parse(origin).host ?: origin
            var decided = false
            val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            Sheet(this@WebAppActivity, host, "Wants to know your location")
                .buttons("Block", "Allow") {
                    decided = true
                    if (perms.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                        cb.invoke(origin, true, false)
                    } else {
                        pendingGeo = Triple(origin, host, cb)
                        requestPermissions(perms, 1003)
                    }
                }
                .onDismiss { if (!decided) cb.invoke(origin, false, false) }
                .show()
        }
    }

    private fun closePopup() {
        val pw = popupWeb ?: return
        popupWeb = null
        popupHost.removeAllViews()
        destroyWebView(pw)
        popupOverlay.visibility = View.GONE
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden(); customCallback = null
        menuChip.visibility = if (inScope) View.VISIBLE else View.GONE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    // ---- MediaService.Controller & Lightweight JS bridges ----

    private fun buildMediaContentIntent(): PendingIntent = PendingIntent.getActivity(
        applicationContext,
        app.id.hashCode(),
        Intent(applicationContext, WebAppActivity::class.java).apply {
            action = WebApps.ACTION_OPEN
            data = Uri.parse("${WebApps.SCHEME_DATA}://${app.id}")
            putExtra("pwa_id", app.id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun resetMediaState() {
        main.removeCallbacks(mediaNavStop)
        mediaPlaying = false
        mediaStarted = false
        mediaTitle = ""
        mediaArtUrl = ""
        mediaArtBmp = null
        mediaPosMs = 0L
        mediaDurMs = 0L
        mediaRate = 1f
        MediaService.stop(this, owner = this)
    }

    private fun pushMediaService() {
        if (!Prefs.mediaPopup) {
            mediaStarted = false
            MediaService.stop(this, owner = this)
            return
        }
        // Never let a paused web app steal the notification from another active player.
        if (!mediaPlaying && MediaService.isOwnedByOther(this)) return
        MediaService.update(
            c = this,
            title = mediaTitle.ifBlank { app.name },
            site = app.name,
            playing = mediaPlaying,
            art = mediaArtBmp ?: cachedIconBmp,
            positionMs = mediaPosMs,
            durationMs = mediaDurMs,
            playbackRate = mediaRate,
            owner = this,
            contentIntent = buildMediaContentIntent(),
        )
    }

    private fun wakeMediaView(w: WebView) {
        // Un-freeze Chromium if the window went GONE while paused/stalled so notification commands run immediately.
        w.onResume()
        w.resumeTimers()
        if (w.windowVisibility != View.VISIBLE) w.dispatchWindowVisibilityChanged(View.VISIBLE)
    }

    override fun onMediaAction(action: String) {
        if (action !in setOf("play", "pause", "nexttrack", "previoustrack")) return
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            mainWeb?.let { w ->
                wakeMediaView(w)
                w.evaluateJavascript("window['${PageScripts.TOGGLE}a']&&window['${PageScripts.TOGGLE}a']('$action')", null)
            }
        }
    }

    override fun onMediaSeek(posMs: Long) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            mainWeb?.let { w ->
                wakeMediaView(w)
                w.evaluateJavascript("window['${PageScripts.TOGGLE}a']&&window['${PageScripts.TOGGLE}a']('seekto',${posMs / 1000.0})", null)
            }
        }
    }

    private fun loadMediaArt(url: String) {
        if (io.isShutdown || isFinishing || isDestroyed) return
        mediaArtUrl = url
        val origin = WebApps.originOf(app.startUrl)
        try {
            io.execute {
                val out = ByteArrayOutputStream()
                val ok = WebViewSetup.fetchToStreamBounded(
                    startUrl = url,
                    maxBytes = 2 * 1024 * 1024,
                    output = out,
                    cookieOrigin = origin,
                    profileName = profileName,
                    userAgent = mobileUA,
                    maxRedirects = 3,
                    strictPwaUrl = false,
                    readTimeoutMs = 6_000,
                )
                val bmp = if (ok) runCatching {
                    val bytes = out.toByteArray()
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    if (o.outWidth <= 0 || o.outHeight <= 0) return@runCatching null
                    var s = 1
                    while (o.outWidth / (s * 2) >= 512 && o.outHeight / (s * 2) >= 512) s *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
                }.getOrNull() else null
                main.post {
                    if (!isDestroyed && mediaArtUrl == url) {
                        mediaArtBmp = bmp
                        if (mediaStarted && Prefs.mediaPopup) pushMediaService()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {}
    }

    private inner class AppMediaBridge {
        @JavascriptInterface fun bg(): Boolean = Prefs.mediaPopup
        @JavascriptInterface fun video(w: Int, h: Int) { tab.videoW = w; tab.videoH = h }
        @JavascriptInterface fun state(playing: Boolean, title: String) = runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            mediaPlaying = playing
            mediaTitle = title.takeIf { it.isNotBlank() } ?: app.name
            if (playing) {
                main.removeCallbacks(mediaNavStop)
                mediaStarted = true
                pushMediaService()
            } else if (mediaStarted && Prefs.mediaPopup) {
                // Keep paused notification + MediaSession alive so lock-screen controls can resume.
                pushMediaService()
            } else {
                mediaStarted = false
                MediaService.stop(this@WebAppActivity, owner = this@WebAppActivity)
            }
        }
        @JavascriptInterface fun progress(posMs: Long, durMs: Long, rate: Double) = runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            mediaPosMs = posMs.coerceAtLeast(0L)
            mediaDurMs = durMs.coerceAtLeast(0L)
            mediaRate = if (rate.isFinite() && rate > 0.0) rate.toFloat() else 1f
            if (mediaStarted && Prefs.mediaPopup) {
                MediaService.updateProgress(this@WebAppActivity, mediaPosMs, mediaDurMs, mediaRate, owner = this@WebAppActivity)
            }
        }
        @JavascriptInterface fun art(url: String) = runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return@runOnUiThread
            if (url == mediaArtUrl) return@runOnUiThread
            loadMediaArt(url)
        }
    }

    private inner class AppScrollBridge(private val t: Tab) {
        @JavascriptInterface fun top(b: Boolean) { t.atTop = b }
        @JavascriptInterface fun scroll(yCss: Double, dyCss: Double, progress: Double) {}
        @JavascriptInterface fun barColor(css: String) {}
    }

    private inner class AppFocusBridge {
        @JavascriptInterface fun focus() {}
    }

    // ---- Menu & Handoff ----

    private fun openMenuSheet() {
        val curUrl = mainWeb?.url ?: app.startUrl
        val host = runCatching { Uri.parse(curUrl).host }.getOrNull()
        val s = Sheet(this, app.name, host?.removePrefix("www.") ?: curUrl)
        s.option("Reload", null, R.drawable.ic_reload) { mainWeb?.let { updateCacheMode(it); it.reload() } }
        s.option("Find in page", null, R.drawable.ic_find) { openFind() }
        s.option("Copy link", null, R.drawable.ic_copy) {
            val clean = UrlUtil.clean(curUrl)
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("URL", clean))
            flash("Link copied")
        }
        s.option("Share", null, R.drawable.ic_share) {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, UrlUtil.clean(curUrl)), app.name))
        }
        s.option("Open in ORION", if (space.id != Spaces.DEFAULT_ID) "Opens in ${space.name}" else null, R.drawable.ic_external) {
            openInOrion(curUrl)
        }
        s.check("Desktop site", tab.desktop) { on ->
            host?.let { Prefs.setDesktopFor(it, on) }
            applyDesktop(tab, on, host)
            mainWeb?.reload()
        }
        val clientPreset = UserClient.Preset.fromId(Prefs.userClientFor(host) ?: Prefs.userClientId)
        s.option("User client", clientPreset.label, if (clientPreset.isDesktop) R.drawable.ic_desktop else R.drawable.ic_phone) {
            UserClient.openPickerSheet(this, host) { _, _ ->
                applyDesktop(tab, Prefs.isDesktopFor(host), host)
                mainWeb?.reload()
            }
        }
        if (Prefs.adblockEnabled && host != null) {
            val disabled = Prefs.isAdblockDisabledFor(host)
            s.check("Shield", !disabled) { on ->
                Prefs.setAdblockDisabledFor(host, !on)
                mainWeb?.reload()
            }
        }
        s.option("Remove app", "Delete from ORION", R.drawable.ic_trash, iconTint = 0xFFFF453A.toInt()) {
            Sheet(this, "Remove ${app.name}?", "Removes this app and disables its home-screen shortcut.")
                .buttons("Cancel", "Remove") {
                    val remaining = WebApps.decodeJson(Prefs.webAppsJson).filter { it.id != app.id }
                    Prefs.webAppsJson = WebApps.encodeJson(remaining)
                    WebViewSetup.deleteIconFile(this, app.id, app.iconPath)
                    WebViewSetup.disableShortcut(this, app.id)
                    finishAndRemoveTask()
                }.show()
        }
        s.show()
    }

    private fun openInOrion(url: String) {
        val safe = if (url.startsWith("http://") || url.startsWith("https://")) url else app.startUrl
        val token = OrionHandoff.create(safe, space.id)
        startActivity(Intent(this, BrowserActivity::class.java).apply {
            action = OrionHandoff.ACTION_HANDOFF
            putExtra(OrionHandoff.EXTRA_TOKEN, token)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
    }

    // ---- Downloads.Ui ----

    override fun askDownload(name: String, onCancel: () -> Unit, go: () -> Unit) {
        var decided = false
        Sheet(this, "Download file?", name)
            .buttons("Cancel", "Download") { decided = true; go() }
            .onDismiss { if (!decided) onCancel() }
            .show()
    }

    override fun askDownloadMethod(name: String, go: (external: Boolean) -> Unit) {
        val def = Downloads.appLabel(this, Prefs.downloadApp)
        Sheet(this, name, "Download this file?")
            .option("In app", "Fast parallel downloading inside ORION", R.drawable.ic_download) { go(false) }
            .option("External app",
                if (def != null) "Hand the link to $def" else "Hand the link to a download app (ADM, 1DM…)",
                R.drawable.ic_external) { go(true) }
            .show()
    }

    override fun askCookieDownload(name: String, go: (external: Boolean) -> Unit) {
        val def = Downloads.appLabel(this, Prefs.downloadApp)
        Sheet(this, name, "This site uses cookies, which an external app can't use — the file may come back as a login page.")
            .option("In app", "Fast parallel downloading inside ORION, cookies work", R.drawable.ic_download) { go(false) }
            .option("External app anyway",
                if (def != null) "Hand the link to $def without cookies" else "Hand the link to a download app without cookies",
                R.drawable.ic_external) { go(true) }
            .show()
    }
    override fun say(text: String) = flash(text)
    override fun downloadState(name: String?, progress: Float, sub: String, done: Boolean) {
        if (name != null) flash(if (done) "Downloaded $name" else "Downloading $name")
    }

    // ---- Activity callbacks ----

    @Deprecated("Plain Activity keeps APK lean")
    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            popupWeb != null -> closePopup()
            findBar.visibility == View.VISIBLE -> closeFind()
            mainWeb?.canGoBack() == true -> mainWeb?.goBack()
            else -> moveTaskToBack(true)
        }
    }

    @Deprecated("Plain Activity keeps APK lean")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 1002) {
            val req = pendingPerm?.first; pendingPerm = null
            if (req != null) {
                val allowed = buildList {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in req.resources &&
                        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    ) add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    ) add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                }
                if (allowed.isNotEmpty()) req.grant(allowed.toTypedArray()) else req.deny()
            }
        } else if (requestCode == 1003) {
            val g = pendingGeo; pendingGeo = null
            if (g != null) g.third.invoke(g.first, grantResults.any { it == PackageManager.PERMISSION_GRANTED }, false)
        }
    }

    override fun onResume() {
        super.onResume()
        mainWeb?.let { updateCacheMode(it); it.onResume() }
        mainWeb?.evaluateJavascript("window['${PageScripts.TOGGLE}h']&&window['${PageScripts.TOGGLE}h'](false)", null)
    }

    override fun onPause() {
        super.onPause()
        WebViewSetup.cookieManagerFor(profileName).flush()
        if (!isChangingConfigurations && mediaPlaying) {
            mainWeb?.evaluateJavascript("window['${PageScripts.TOGGLE}h']&&window['${PageScripts.TOGGLE}h'](true)", null)
        }
    }

    private fun destroyWebView(w: WebView) {
        scriptletHandles.remove(w)?.forEach { runCatching { it.remove() } }
        Extensions.detach(w)
        (w.parent as? ViewGroup)?.removeView(w)
        w.stopLoading()
        w.destroy()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        fileCallback?.onReceiveValue(null); fileCallback = null
        Adblock.removeEngineChangedListener(engineListener)
        if (::tab.isInitialized) Extensions.onTabClosed(tab.id)
        if (::downloads.isInitialized) downloads.destroy()
        io.shutdownNow()
        MediaService.stop(this, owner = this)
        closePopup()
        mainWeb?.let { destroyWebView(it) }
        mainWeb = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
