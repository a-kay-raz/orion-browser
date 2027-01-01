package app.ember.browser.ext

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Lazy-started hidden WebView host for Tier 2 WebExtension background scripts
 * (MV3 `service_worker` and MV2 `background.scripts` / `background.page`).
 *
 * Security: every host WebView binds `ownerExtId = ext.row.id` on `Extensions.intercept()`
 * and only permits its own `https://<id>.ext.osiris.invalid` origin on `WebMessageListener`.
 */
object WebExtBgHost {

    private const val IDLE_SLEEP_MS = 5 * 60 * 1000L
    private const val MAX_CRASH_RETRIES = 3

    private data class HostEntry(
        val extId: String,
        val webView: WebView,
        var idleRunnable: Runnable? = null,
        /** MV2 `background.persistent: true`: never idle-sleep. */
        val persistent: Boolean = false,
        /** When this host instance was created (before its page loads). */
        val startedAtMs: Long = System.currentTimeMillis(),
    )

    private data class OffEntry(val webView: WebView, val pageTabId: Long)

    private val main = Handler(Looper.getMainLooper())
    private val hosts = ConcurrentHashMap<String, HostEntry>()
    private val offscreens = ConcurrentHashMap<String, OffEntry>()
    private val crashCounts = ConcurrentHashMap<String, Int>()
    private val lastCrashAt = ConcurrentHashMap<String, Long>()
    private val stableMs = 30_000L
    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    private var startsInFlight = 0

    /**
     * Ensure the background host for [ext] is running (no-op if no background
     * declared). [force] = a user tap (toolbar/context menu): it revives a
     * host that hit the crash cap, so the extension is never dead until the
     * app restarts just because its background crashed a few times.
     */
    fun ensureStarted(ext: Extensions.LoadedExt, force: Boolean = false) {
        val m = ext.webExt ?: return
        val bg = m.background ?: return
        if (!Extensions.running(ext)) return
        if (force) crashCounts.remove(ext.row.id)
        if ((crashCounts[ext.row.id] ?: 0) > MAX_CRASH_RETRIES) {
            // Crash cap must not be a dead-until-tap state: after a cooldown
            // allow one more try (a further crash re-caps and restarts the
            // cooldown, so a crash loop stays bounded).
            val sinceCrash = System.currentTimeMillis() - (lastCrashAt[ext.row.id] ?: 0L)
            if (sinceCrash < 60_000L) return
            crashCounts[ext.row.id] = MAX_CRASH_RETRIES
        }
        if (hosts.containsKey(ext.row.id)) {
            touch(ext.row.id)
            return
        }
        val ctx = appCtx ?: return
        // Stagger simultaneous wakes (one tab event can wake many extensions):
        // starting every hidden WebView in the same frame froze the UI.
        val slot = synchronized(this) { startsInFlight++ }
        main.postDelayed({
            synchronized(this) { startsInFlight-- }
            startOnMain(ctx, ext, bg)
        }, (slot.coerceAtMost(8) * 150L))
    }

    /** Memory pressure: sleep every non-persistent background now (wake queue keeps events). */
    fun trimMemory() {
        for ((id, entry) in hosts.entries.toList()) {
            if (!entry.persistent) stop(id)
        }
    }

    private val lastTouchAt = ConcurrentHashMap<String, Long>()

    /** Reset the 5-minute idle sleep timer for [extId]. Throttled: every
     *  webRequest stage evaluation used to post a timer reset to the main
     *  thread, so a feed loading under the scroll queued dozens of them. */
    fun touch(extId: String) {
        val entry = hosts[extId] ?: return
        if (entry.persistent) return
        val now = System.currentTimeMillis()
        if (now - (lastTouchAt[extId] ?: 0L) < 60_000L) return
        lastTouchAt[extId] = now
        main.post { scheduleIdle(entry) }
    }

    /** Tear down hosts for extensions that were disabled or uninstalled. */
    fun syncEnabled(activeExts: List<Extensions.LoadedExt>) {
        val keep = activeExts.filter { Extensions.running(it) && it.webExt?.background != null }.map { it.row.id }.toSet()
        for (id in hosts.keys.toList()) {
            if (id !in keep) stop(id)
        }
        val keepOff = activeExts.filter { Extensions.running(it) }.map { it.row.id }.toSet()
        for (id in offscreens.keys.toList()) {
            if (id !in keepOff) closeOffscreen(id)
        }
    }

    fun stop(extId: String) {
        // Remove synchronously: a wake event landing between stop() and the
        // posted teardown must start a fresh host, not touch a dying one.
        val entry = hosts.remove(extId)
        Extensions.removeBgProxy(extId)
        entry?.idleRunnable?.let { main.removeCallbacks(it) }
        if (entry == null) return
        main.post {
            runCatching {
                entry.webView.stopLoading()
                entry.webView.loadUrl("about:blank")
                entry.webView.destroy()
            }
        }
    }

    fun destroyAll() {
        for (id in hosts.keys.toList()) stop(id)
        for (id in offscreens.keys.toList()) closeOffscreen(id)
        crashCounts.clear()
        lastCrashAt.clear()
    }

    /** Evaluate JS in the background host (webRequest blocking stages). False if not running. */
    fun evaluate(extId: String, js: String, cb: (String?) -> Unit): Boolean {
        val entry = hosts[extId] ?: return false
        main.post {
            touch(extId)
            runCatching { entry.webView.evaluateJavascript(js) { r -> cb(r) } }
                .onFailure { cb(null) }
        }
        return true
    }

    fun isRunning(extId: String): Boolean = hosts.containsKey(extId)

    /** Age of the current host instance, or null if none. Entry existence
     *  alone never proved the page loaded or listeners registered. */
    fun hostAgeMs(extId: String): Long? =
        hosts[extId]?.let { System.currentTimeMillis() - it.startedAtMs }

    /** `chrome.runtime.reload()`: restart the background host. */
    fun restart(ext: Extensions.LoadedExt) {
        crashCounts.remove(ext.row.id)
        stop(ext.row.id)
        main.postDelayed({ ensureStarted(ext) }, 350L)
    }

    // ---------- offscreen documents (chrome.offscreen) ----------

    fun hasOffscreen(extId: String): Boolean = offscreens.containsKey(extId)

    @SuppressLint("SetJavaScriptEnabled")
    fun createOffscreen(ext: Extensions.LoadedExt, path: String): Boolean {
        if (offscreens.containsKey(ext.row.id)) return true
        val ctx = appCtx ?: return false
        if (!Extensions.running(ext)) return false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        if (Extensions.buildExtensionPageShim(ext, contextKind = "offscreen") == null) return false
        main.post {
            if (offscreens.containsKey(ext.row.id)) return@post
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return@post
            val origin = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
            val shimJs = Extensions.buildExtensionPageShim(ext, contextKind = "offscreen") ?: return@post
            val w = runCatching { WebView(ctx) }.getOrNull() ?: return@post
            w.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
            }
            w.webChromeClient = guardChromeClient(ext, origin)
            val pageTabId = ExtMeta.nextPopupTabId()
            val listener = Extensions.makeExtensionPageListener(ext, incognito = false, pageTabId = pageTabId)
            runCatching {
                WebViewCompat.addWebMessageListener(w, Extensions.WX_PAGE_BRIDGE, setOf(origin), listener)
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    WebViewCompat.addDocumentStartJavaScript(w, shimJs, setOf(origin))
                }
            }
            w.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                    Extensions.intercept(req, incognito = false, ownerExtId = ext.row.id)

                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean =
                    guardNavigation(ext, origin, req.url)

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    offscreens.remove(ext.row.id)?.let { Extensions.onTabClosed(it.pageTabId) }
                    runCatching { view.destroy() }
                    return true
                }
            }
            offscreens[ext.row.id] = OffEntry(w, pageTabId)
            w.loadUrl("$origin/${path.trimStart('/')}")
        }
        return true
    }

    fun closeOffscreen(extId: String): Boolean {
        val entry = offscreens.remove(extId) ?: return false
        Extensions.onTabClosed(entry.pageTabId)
        main.post {
            runCatching {
                entry.webView.stopLoading()
                entry.webView.loadUrl("about:blank")
                entry.webView.destroy()
            }
        }
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startOnMain(ctx: Context, ext: Extensions.LoadedExt, bg: WebExtPkg.Background) {
        val live = Extensions.list().firstOrNull { it.row.id == ext.row.id && Extensions.running(it) } ?: return
        if (hosts.containsKey(live.row.id)) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        main.postDelayed({
            if (hosts.containsKey(live.row.id)) crashCounts.remove(live.row.id)
        }, stableMs)

        val origin = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        val shimJs = Extensions.buildExtensionPageShim(ext, contextKind = "background") ?: return
        val bgHtml = buildBackgroundHtml(
            bg,
            shimJs.takeIf { !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) },
        )

        val w = runCatching { WebView(ctx) }.getOrNull() ?: return
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }
        w.webChromeClient = guardChromeClient(ext, origin)

        val listener = Extensions.makeExtensionPageListener(ext, incognito = false, pageTabId = ExtMeta.BG_HOST_TAB_ID)
        runCatching {
            WebViewCompat.addWebMessageListener(w, Extensions.WX_PAGE_BRIDGE, setOf(origin), listener)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(w, shimJs, setOf(origin))
            }
        }

        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                val u = req.url ?: return null
                if ("https".equals(u.scheme, true) &&
                    u.host.equals("${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}", true) &&
                    u.path == "/_osiris_bg.html"
                ) {
                    return WebResourceResponse(
                        "text/html",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(bgHtml.toByteArray(Charsets.UTF_8)),
                    )
                }
                return Extensions.intercept(req, incognito = false, ownerExtId = ext.row.id)
            }

            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean =
                guardNavigation(ext, origin, req.url)

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Extensions.removeBgProxy(ext.row.id)
                val removed = hosts.remove(ext.row.id)
                removed?.idleRunnable?.let { main.removeCallbacks(it) }
                runCatching { view.destroy() }
                val retries = (crashCounts[ext.row.id] ?: 0) + 1
                crashCounts[ext.row.id] = retries
                lastCrashAt[ext.row.id] = System.currentTimeMillis()
                Extensions.recordRuntimeError(ext.row.id,
                    if (retries <= MAX_CRASH_RETRIES)
                        "background crashed; restarting it"
                    else
                        "background crashed repeatedly; retrying after a pause")
                if (retries <= MAX_CRASH_RETRIES) {
                    val backoffMs = (2_000L shl (retries - 1)).coerceAtMost(30_000L)
                    main.postDelayed({
                        Extensions.list().firstOrNull { it.row.id == ext.row.id && Extensions.running(it) }?.let(::ensureStarted)
                    }, backoffMs)
                }
                return true
            }
        }

        val entry = HostEntry(ext.row.id, w, persistent = bg.persistent)
        hosts[ext.row.id] = entry
        scheduleIdle(entry)

        val targetUrl = if (!bg.page.isNullOrBlank()) "$origin/${bg.page}" else "$origin/_osiris_bg.html"
        w.loadUrl(targetUrl)
    }

    /**
     * Background/offscreen pages must never navigate away from their own
     * origin: the shim and listeners would die while the host entry stayed
     * "running", so every later wake event vanished. External http(s) opens
     * a real tab; another extension's page opens that page; the rest blocks.
     */
    private fun guardNavigation(ext: Extensions.LoadedExt, origin: String, uri: Uri?): Boolean {
        val u = uri?.toString() ?: return true
        if (u == "about:blank" || u.startsWith("$origin/") || u == origin) return false
        val host = uri.host.orEmpty()
        if (host.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)) {
            val other = Extensions.list().firstOrNull {
                it.row.id == host.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) && Extensions.running(it)
            }
            if (other != null) {
                val path = uri.path?.trimStart('/').orEmpty() +
                    (uri.encodedQuery?.let { "?$it" } ?: "") +
                    (uri.encodedFragment?.let { "#$it" } ?: "")
                main.post { Extensions.onWxOpenExtPage?.invoke(other, path) }
            }
            return true
        }
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
            main.post { Extensions.onOpenTabRequest?.invoke(u, true) }
        }
        return true
    }

    /** window.open capture + JS dialogs that can never hang a hidden page. */
    private fun guardChromeClient(ext: Extensions.LoadedExt, origin: String): WebChromeClient =
        object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val ctx = appCtx ?: return false
                val capture = WebView(ctx)
                capture.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                        guardNavigation(ext, origin, req.url)
                        main.post { runCatching { capture.destroy() } }
                        return true
                    }
                }
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = capture
                resultMsg.sendToTarget()
                return true
            }

            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                result.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
                result.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView,
                url: String,
                message: String,
                defaultValue: String,
                result: JsPromptResult,
            ): Boolean {
                result.cancel()
                return true
            }
        }

    private fun scheduleIdle(entry: HostEntry) {
        entry.idleRunnable?.let { main.removeCallbacks(it) }
        entry.idleRunnable = null
        if (entry.persistent) return // MV2 persistent background: no idle sleep
        val r = Runnable { stop(entry.extId) }
        entry.idleRunnable = r
        main.postDelayed(r, IDLE_SLEEP_MS)
    }

    private fun htmlAttrEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun buildBackgroundHtml(bg: WebExtPkg.Background, inlineShim: String? = null): String {
        val scripts = buildString {
            val sw = bg.serviceWorker
            if (sw != null) {
                val typeAttr = if (bg.isModule) " type=\"module\"" else ""
                append("<script$typeAttr src=\"/${htmlAttrEsc(sw)}\"></script>\n")
            } else {
                // Firefox MV3 background scripts are ES modules (uBO Lite: background.js
                // imports its managers); a classic script tag dies on the first import.
                val typeAttr = if (bg.isModule) " type=\"module\"" else ""
                for (s in bg.scripts) {
                    append("<script$typeAttr src=\"/${htmlAttrEsc(s)}\"></script>\n")
                }
            }
        }
        // Relative fetch/importScripts in a subdirectory worker resolve
        // against its own folder, not the generated page at the root.
        val firstScript = bg.serviceWorker ?: bg.scripts.firstOrNull().orEmpty()
        val dir = firstScript.substringBeforeLast('/', "")
        val base = if (dir.isNotEmpty()) "<base href=\"/${htmlAttrEsc(dir)}/\">" else ""
        val shim = inlineShim?.let {
            "<script>" + it.replace("</script", "<\\/script") + "</script>\n"
        }.orEmpty()
        return "<!doctype html><html><head><meta charset=\"utf-8\">$base$shim</head><body>$scripts</body></html>"
    }
}
