package app.ember.browser.ext

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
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
    )

    private val main = Handler(Looper.getMainLooper())
    private val hosts = ConcurrentHashMap<String, HostEntry>()
    private val crashCounts = ConcurrentHashMap<String, Int>()
    private val stableMs = 30_000L
    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    /** Ensure the background host for [ext] is running (no-op if no background declared). */
    fun ensureStarted(ext: Extensions.LoadedExt) {
        val m = ext.webExt ?: return
        val bg = m.background ?: return
        if (!ext.row.enabled) return
        if (hosts.containsKey(ext.row.id)) {
            touch(ext.row.id)
            return
        }
        val ctx = appCtx ?: return
        main.post { startOnMain(ctx, ext, bg) }
    }

    /** Reset the 5-minute idle sleep timer for [extId]. */
    fun touch(extId: String) {
        val entry = hosts[extId] ?: return
        main.post { scheduleIdle(entry) }
    }

    /** Tear down hosts for extensions that were disabled or uninstalled. */
    fun syncEnabled(activeExts: List<Extensions.LoadedExt>) {
        val keep = activeExts.filter { it.row.enabled && it.webExt?.background != null }.map { it.row.id }.toSet()
        for (id in hosts.keys.toList()) {
            if (id !in keep) stop(id)
        }
    }

    fun stop(extId: String) {
        Extensions.removeBgProxy(extId)
        main.post {
            Extensions.removeBgProxy(extId)
            crashCounts.remove(extId)
        val entry = hosts.remove(extId) ?: return@post
            entry.idleRunnable?.let { main.removeCallbacks(it) }
            runCatching {
                entry.webView.stopLoading()
                entry.webView.loadUrl("about:blank")
                entry.webView.destroy()
            }
        }
    }

    fun destroyAll() {
        for (id in hosts.keys.toList()) stop(id)
        crashCounts.clear()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startOnMain(ctx: Context, ext: Extensions.LoadedExt, bg: WebExtPkg.Background) {
        val live = Extensions.list().firstOrNull { it.row.id == ext.row.id && it.row.enabled } ?: return
        if (hosts.containsKey(live.row.id)) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        main.postDelayed({
            if (hosts.containsKey(live.row.id)) crashCounts.remove(live.row.id)
        }, stableMs)

        val origin = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        val shimJs = Extensions.buildExtensionPageShim(ext, contextKind = "background") ?: return
        val bgHtml = buildBackgroundHtml(bg)

        val w = runCatching { WebView(ctx) }.getOrNull() ?: return
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }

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

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Extensions.removeBgProxy(ext.row.id)
                val removed = hosts.remove(ext.row.id)
                removed?.idleRunnable?.let { main.removeCallbacks(it) }
                runCatching { view.destroy() }
                val retries = (crashCounts[ext.row.id] ?: 0) + 1
                crashCounts[ext.row.id] = retries
                if (retries <= MAX_CRASH_RETRIES) {
                    val backoffMs = (2_000L shl (retries - 1)).coerceAtMost(30_000L)
                    main.postDelayed({
                        Extensions.list().firstOrNull { it.row.id == ext.row.id && it.row.enabled }?.let(::ensureStarted)
                    }, backoffMs)
                }
                return true
            }
        }

        val entry = HostEntry(ext.row.id, w)
        hosts[ext.row.id] = entry
        scheduleIdle(entry)

        val targetUrl = if (!bg.page.isNullOrBlank()) "$origin/${bg.page}" else "$origin/_osiris_bg.html"
        w.loadUrl(targetUrl)
    }

    private fun scheduleIdle(entry: HostEntry) {
        entry.idleRunnable?.let { main.removeCallbacks(it) }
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

    private fun buildBackgroundHtml(bg: WebExtPkg.Background): String {
        val scripts = buildString {
            val sw = bg.serviceWorker
            if (sw != null) {
                val typeAttr = if (bg.isModule) " type=\"module\"" else ""
                append("<script$typeAttr src=\"/${htmlAttrEsc(sw)}\"></script>\n")
            } else {
                for (s in bg.scripts) {
                    append("<script src=\"/${htmlAttrEsc(s)}\"></script>\n")
                }
            }
        }
        return "<!doctype html><html><head><meta charset=\"utf-8\"></head><body>$scripts</body></html>"
    }
}
