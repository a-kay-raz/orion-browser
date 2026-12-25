package app.ember.browser.ext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionWorld
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.ember.browser.Tab
import app.ember.browser.data.Db
import app.ember.browser.data.ExtRow
import app.ember.browser.data.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Extension runtime registry, WebMessageListener RPC bus, isolated-world / PAGE_WORLD attachment,
 * capped storage snapshots + cross-tab broadcasts, and virtual-origin asset serving.
 */
/** Only these kinds are supported; anything else (legacy "webext") is ignored, never deleted. */
internal fun isSupportedKind(kind: String): Boolean = kind == "userscript" || kind == "userstyle"

/** The DB row kind is authoritative; never let manifest_json overturn it. */
internal fun effectiveKind(row: ExtRow): String = row.kind

internal fun supportedRows(rows: List<ExtRow>): List<ExtRow> = rows.filter { isSupportedKind(effectiveKind(it)) }

object Extensions {

    private const val ISOLATED_BRIDGE = "__osirisExt"
    private const val INCOGNITO_PROFILE = "incognito"
    private val STORE_ORIGINS = setOf("https://greasyfork.org", "https://*.greasyfork.org", "https://sleazyfork.org", "https://*.sleazyfork.org")
    // Lets Greasy Fork / Sleazy Fork skip their "install Tampermonkey first" modal on mobile.
    // Registered ONLY on those store origins (never exposed to general websites).
    private const val STORE_HELPER_JS = """(function(){try{var e=window.external=window.external||{};if(!e.Tampermonkey)e.Tampermonkey={isInstalled:function(n,ns,cb){if(typeof cb==='function')cb({installed:false});}};if(!e.FireMonkey)e.FireMonkey={};}catch(_){}})();"""
    private const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024
    private const val MAX_RESOURCE_BYTES = 4 * 1024 * 1024
    private const val MAX_XHR_BYTES = 4 * 1024 * 1024
    private const val MAX_PROXIES_PER_TAB_EXT = 32
    private const val MAX_REDIRECTS = 5

    private val rng = SecureRandom()
    val PAGE_BRIDGE: String = "_" + randomHex(8)

    private lateinit var appCtx: Context
    private lateinit var extRoot: File
    private val main = Handler(Looper.getMainLooper())
    private val rpcIo: ExecutorService = Executors.newFixedThreadPool(8)
    private val abortIo: ExecutorService = Executors.newSingleThreadExecutor()

    /** Test toggle to force PAGE_WORLD fallback even on WebViews supporting isolated worlds. */
    @Volatile var forcePageWorldFallback: Boolean = false

    /** Optional UI hook bundle registered by [WebAppActivity] so it never overwrites [BrowserActivity]'s callbacks. */
    class UiHooks(
        val onOpenTab: ((url: String, active: Boolean) -> Unit)? = null,
        val onDownload: ((tabId: Long, url: String, filename: String?) -> Unit)? = null,
        val onNotify: ((title: String, text: String) -> Unit)? = null,
        val onConnectConfirm: ((extName: String, targetHost: String, pageHost: String?, callback: (Boolean) -> Unit) -> Unit)? = null,
    )
    private val uiHooksByTab = java.util.concurrent.ConcurrentHashMap<Long, UiHooks>()
    fun registerTabUiHooks(tabId: Long, hooks: UiHooks) { uiHooksByTab[tabId] = hooks }
    fun unregisterTabUiHooks(tabId: Long) { uiHooksByTab.remove(tabId) }

    var onDocStartStorageChanged: ((String, Boolean) -> Unit)? = null
    var onOpenTabRequest: ((url: String, active: Boolean) -> Unit)? = null
    var onStylusCompiled: ((extId: String) -> Unit)? = null
    var onDownloadRequest: ((tabId: Long, url: String, filename: String?) -> Unit)? = null
    var onNotificationRequest: ((title: String, text: String) -> Unit)? = null
    var onConnectConfirmRequest: ((extName: String, targetHost: String, pageHost: String?, callback: (Boolean) -> Unit) -> Unit)? = null
    /** Optional resolver returning the WebView `ProfileStore` profile name for a tab (null = default). */
    var profileNameResolver: ((Tab) -> String?)? = null

    data class PinnedFile(val url: String, val sha256: String, val localFile: String, val name: String = "")

    data class LoadedExt(
        val row: ExtRow,
        val secret: String,
        val kind: String,
        val namespace: String,
        val matches: List<String>,
        val includes: List<String>,
        val excludes: List<String>,
        val excludeMatches: List<String>,
        val runAt: String,
        val injectInto: String,
        val noFrames: Boolean,
        val grants: List<String>,
        val connects: List<String>,
        val requires: List<PinnedFile>,
        val resources: List<PinnedFile>,
        val webAccessible: List<String>,
        val warnings: List<String>,
        val originRules: Set<String>,
    ) {
        val runsInPageWorld: Boolean
            get() = kind == "userscript" && (
                injectInto == "page" ||
                    (injectInto != "content" && (grants.isEmpty() || "none" in grants || "unsafeWindow" in grants))
                )

        val allowedAssetPaths: List<String>
            get() = (webAccessible + resources.map { it.localFile }).distinct()
    }

    data class MenuCmd(val tabId: Long, val extId: String, val extName: String, val frameKey: String, val cmdId: Int, val label: String)

    data class InstallPreview(
        val existingId: String?,
        val sourceUrl: String?,
        val meta: ExtMeta.ParsedMeta,
        val requires: List<FetchedRef>,
        val resources: List<FetchedRef>,
        val warnings: List<String>,
        val compiledCss: String? = null,
        val compat: ExtCompat.Report? = null,
    )

    data class FetchedRef(val url: String, val bytes: ByteArray, val sha256: String, val name: String = "")

    private data class LiveProxy(
        val tabId: Long,
        val extId: String,
        val frameKey: String,
        val isTop: Boolean,
        val incognito: Boolean,
        @Volatile var pageUrl: String,
        val sourceOrigin: String,
        val proxy: JavaScriptReplyProxy,
    )

    private class AttachedState(val tabId: Long, val incognito: Boolean) {
        val isoHandles = HashMap<String, ScriptHandler>()
        var pageHandle: ScriptHandler? = null
        var storeHandle: ScriptHandler? = null
        val isolatedWorlds = HashMap<String, Pair<JavaScriptExecutionWorld, String>>()
        var pageBridgeBound = false
    }

    private class ActiveXhr {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val conn = java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>(null)
        fun cancel() {
            cancelled.set(true)
            conn.getAndSet(null)?.let { c -> runCatching { c.disconnect() } }
        }
    }

    private val lock = Any()
    private val reloadLock = Any()
    @Volatile private var loadedList: List<LoadedExt> = emptyList()
    @Volatile private var byId: Map<String, LoadedExt> = emptyMap()
    @Volatile private var bySecret: Map<String, LoadedExt> = emptyMap()
    private val processSecrets = ConcurrentHashMap<String, String>()
    private val attached = HashMap<WebView, AttachedState>()
    private val activeXhrs = ConcurrentHashMap<String, ActiveXhr>()
    private val notifyLastMs = ConcurrentHashMap<String, Long>()
    private val pendingDocStartRefresh = ConcurrentHashMap<String, Runnable>()
    private val connectLockMap = ConcurrentHashMap<String, Any>()
    /** extId -> (frameKey -> LiveProxy) */
    private val proxies = ConcurrentHashMap<String, ConcurrentHashMap<String, LiveProxy>>()
    /** tabId -> list of registered menu commands */
    private val menus = ConcurrentHashMap<Long, MutableList<MenuCmd>>()
    /** Ephemeral per-process incognito extension storage (never written to SQLite, cleared when last incognito tab closes). */
    private val incogStorage = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    /** Ephemeral per-process incognito `@connect` allow/deny decisions (never written to Prefs on disk). */
    private val incogConnectDecisions = ConcurrentHashMap<String, Boolean>()
    private val compilingStylus = ConcurrentHashMap.newKeySet<String>()

    fun init(c: Context) {
        if (::appCtx.isInitialized) return
        appCtx = c.applicationContext
        extRoot = File(appCtx.filesDir, "extensions").apply { mkdirs() }
        extRoot.listFiles()?.forEach { f ->
            if (f.name.startsWith(".tmp_") || f.name.startsWith(".old_")) f.deleteRecursively()
        }
        reloadFromDb()
    }

    fun isIsolatedWorldSupported(): Boolean =
        !forcePageWorldFallback &&
            WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    fun list(): List<LoadedExt> = loadedList

    fun reloadFromDb() = synchronized(reloadLock) {
        val rows = supportedRows(Db.extensions())
        val list = ArrayList<LoadedExt>(rows.size)
        val idMap = HashMap<String, LoadedExt>(rows.size)
        val secMap = HashMap<String, LoadedExt>(rows.size)
        for (r in rows) {
            val sec = processSecrets.getOrPut(r.id) { randomHex(16) }
            val ext = parseRow(r, sec)
            list += ext
            idMap[r.id] = ext
            secMap[sec] = ext
        }
        byId = idMap
        bySecret = secMap
        loadedList = list
    }

    // ---------- Install, update & removal ----------

    /**
     * Parse script/style and prefetch HTTPS-only @require / @resource assets off the main thread.
     * Verifies optional `#sha256=` SRI fragments and flags hash changes on updates.
     */
    fun prepareInstall(rawText: String, sourceUrl: String? = null, isStyleHint: Boolean = false): InstallPreview {
        var meta = ExtMeta.parse(rawText, fallbackName = guessName(sourceUrl), isStyleHint = isStyleHint)
        val warnings = ArrayList<String>(meta.warnings)
        var compiledCss: String? = null
        if (meta.kind == "userstyle" && meta.preprocessor == "stylus" && ::appCtx.isInitialized) {
            compiledCss = runCatching { UserCss.compileStylusBlocking(appCtx, meta.body) }
                .onFailure { warnings += "Stylus compile warning: ${it.message ?: "failed"}" }
                .getOrNull()
            if (compiledCss != null) {
                val (mm, inc) = UserCss.extractMozDocRules(compiledCss)
                if ((mm.isNotEmpty() || inc.isNotEmpty()) && (meta.includes.isEmpty() && meta.matches == listOf("*://*/*"))) {
                    meta = meta.copy(
                        matches = mm,
                        includes = inc,
                        warnings = meta.warnings.filterNot { it.startsWith("Runs on all websites") },
                    )
                    warnings.removeAll { it.startsWith("Runs on all websites") }
                }
            }
        }
        val existing = findExisting(meta, sourceUrl)
        val prevReqHashes = existing?.requires?.associate { it.url to it.sha256 }.orEmpty()
        val prevResHashes = existing?.resources?.associate { it.url to it.sha256 }.orEmpty()

        val fetchedReqs = ArrayList<FetchedRef>(meta.requires.size)
        for (req in meta.requires) {
            val data = fetchVerifiedHttps(req.url, MAX_SCRIPT_BYTES, req.expectedSha256)
            val sha = ExtMeta.sha256Hex(data)
            val prev = prevReqHashes[req.url]
            if (prev != null && prev != sha) warnings += "@require content changed since installed version: ${req.url}"
            fetchedReqs += FetchedRef(req.url, data, sha)
        }

        val fetchedRes = ArrayList<FetchedRef>(meta.resources.size)
        for (res in meta.resources) {
            val data = fetchVerifiedHttps(res.url, MAX_RESOURCE_BYTES, res.expectedSha256)
            val sha = ExtMeta.sha256Hex(data)
            val prev = prevResHashes[res.url]
            if (prev != null && prev != sha) warnings += "@resource '${res.name}' changed since installed version"
            fetchedRes += FetchedRef(res.url, data, sha, res.name)
        }

        return InstallPreview(
            existingId = existing?.row?.id,
            sourceUrl = sourceUrl,
            meta = meta,
            requires = fetchedReqs,
            resources = fetchedRes,
            warnings = warnings.distinct(),
            compiledCss = compiledCss,
            compat = ExtCompat.checkScript(meta, meta.body),
        )
    }

    /** Commit a prepared preview into filesDir/extensions/<id>/ atomically and prune obsolete files. */
    fun commitInstall(preview: InstallPreview, incognito: Boolean = false): LoadedExt {
        val id = preview.existingId ?: randomHex(12)
        val existing = preview.existingId?.let { byId[it] }
        val dir = File(extRoot, id)
        val stageDir = File(extRoot, ".tmp_${id}_${randomHex(4)}").apply { mkdirs() }
        val oldDir = File(extRoot, ".old_${id}_${randomHex(4)}")
        val now = System.currentTimeMillis()
        val m = preview.meta
        val entryName = if (m.kind == "userstyle") "style.user.css" else "script.user.js"
        try {
            File(stageDir, entryName).writeText(m.body)
            preview.compiledCss?.let { File(stageDir, "compiled.css").writeText(it) }

            val pinnedReqs = preview.requires.mapIndexed { idx, r ->
                val fname = "req_${idx}_${r.sha256.take(12)}.js"
                File(stageDir, fname).writeBytes(r.bytes)
                PinnedFile(r.url, r.sha256, fname)
            }
            val pinnedRes = preview.resources.mapIndexed { idx, r ->
                val ext = guessFileExt(r.url)
                val fname = "res_${idx}_${r.sha256.take(12)}$ext"
                File(stageDir, fname).writeBytes(r.bytes)
                PinnedFile(r.url, r.sha256, fname, r.name)
            }

            val manifest = JSONObject().apply {
                put("kind", m.kind)
                put("namespace", m.namespace)
                put("author", m.author)
                put("homepage", m.homepage)
                put("matches", JSONArray(m.matches))
                put("includes", JSONArray(m.includes))
                put("excludes", JSONArray(m.excludes))
                put("excludeMatches", JSONArray(m.excludeMatches))
                put("runAt", m.runAt)
                put("injectInto", m.injectInto)
                put("noFrames", m.noFrames)
                put("grants", JSONArray(m.grants))
                put("connects", JSONArray(m.connects))
                put("webAccessible", JSONArray(m.webAccessible))
                put("warnings", JSONArray(preview.warnings))
                put("requires", JSONArray(pinnedReqs.map { JSONObject().put("url", it.url).put("sha256", it.sha256).put("file", it.localFile) }))
                put("resources", JSONArray(pinnedRes.map { JSONObject().put("name", it.name).put("url", it.url).put("sha256", it.sha256).put("file", it.localFile) }))
            }.toString()

            val row = ExtRow(
                id = id, kind = m.kind, name = m.name, version = m.version,
                description = m.description, sourceUrl = preview.sourceUrl ?: existing?.row?.sourceUrl,
                enabled = existing?.row?.enabled ?: true,
                incognito = existing?.row?.incognito ?: incognito,
                manifestJson = manifest, entryPath = entryName,
                installedAt = existing?.row?.installedAt ?: now, updatedAt = now,
            )
            val hadExistingDir = dir.exists()
            if (hadExistingDir && !dir.renameTo(oldDir)) {
                throw IllegalStateException("Failed to rotate extension directory")
            }
            if (!stageDir.renameTo(dir)) {
                if (hadExistingDir) oldDir.renameTo(dir)
                throw IllegalStateException("Failed to activate staged extension directory")
            }
            try {
                Db.upsertExtension(row)
            } catch (t: Throwable) {
                dir.renameTo(stageDir)
                if (hadExistingDir) oldDir.renameTo(dir)
                throw t
            }
            oldDir.deleteRecursively()
            reloadFromDb()
            return byId.getValue(id)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    /** Convenience for local text imports / tests (blocking for @require/@resource; call off main thread). */
    fun installFromText(rawText: String, sourceUrl: String? = null, isStyleHint: Boolean = false, incognito: Boolean = false): LoadedExt =
        commitInstall(prepareInstall(rawText, sourceUrl, isStyleHint), incognito)

    fun setEnabled(id: String, enabled: Boolean) {
        Db.setExtensionEnabled(id, enabled)
        reloadFromDb()
    }

    fun setIncognito(id: String, incognito: Boolean) {
        Db.setExtensionIncognito(id, incognito)
        reloadFromDb()
    }

    fun uninstall(id: String) {
        Db.deleteExtension(id)
        Prefs.clearExtConnectDecisions(id)
        cancelDocStartRefreshes(extIdPrefix = "$id:")
        processSecrets.remove(id)
        proxies.remove(id)
        incogStorage.remove(id)
        notifyLastMs.remove(id)
        connectLockMap.remove(id)
        activeXhrs.keys.removeIf { it.startsWith("$id:") }
        compilingStylus.remove(id)
        incogConnectDecisions.keys.removeIf { it.startsWith("$id:") }
        menus.values.forEach { list -> synchronized(list) { list.removeAll { it.extId == id } } }
        File(extRoot, id).deleteRecursively()
        reloadFromDb()
    }

    fun clearIncognitoStorage() {
        cancelDocStartRefreshes(extIdSuffix = ":true")
        incogStorage.clear()
        incogConnectDecisions.clear()
        for (extMap in proxies.values) {
            extMap.entries.removeIf { it.value.incognito }
        }
    }

    private fun scheduleDocStartRefresh(extId: String, incognito: Boolean) {
        if (onDocStartStorageChanged == null) return
        val key = "$extId:$incognito"
        synchronized(pendingDocStartRefresh) {
            pendingDocStartRefresh.remove(key)?.let { main.removeCallbacks(it) }
            val r = Runnable {
                synchronized(pendingDocStartRefresh) { pendingDocStartRefresh.remove(key) }
                onDocStartStorageChanged?.invoke(extId, incognito)
            }
            pendingDocStartRefresh[key] = r
            main.postDelayed(r, 500L)
        }
    }

    private fun cancelDocStartRefreshes(extIdPrefix: String? = null, extIdSuffix: String? = null) {
        synchronized(pendingDocStartRefresh) {
            val it = pendingDocStartRefresh.entries.iterator()
            while (it.hasNext()) {
                val (k, r) = it.next()
                if ((extIdPrefix != null && k.startsWith(extIdPrefix)) ||
                    (extIdSuffix != null && k.endsWith(extIdSuffix))
                ) {
                    main.removeCallbacks(r)
                    it.remove()
                }
            }
        }
    }

    // ---------- WebView attachment, refresh & lifecycle ----------

    fun attachStoreHelper(w: WebView): ScriptHandler? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return null
        return runCatching { WebViewCompat.addDocumentStartJavaScript(w, STORE_HELPER_JS, STORE_ORIGINS) }.getOrNull()
    }

    fun attach(w: WebView, tab: Tab, docStartSupported: Boolean, profileNameOverride: String? = null) {
        val profileName = profileNameOverride ?: profileNameResolver?.invoke(tab)
        // Pre-read extension bundles and storage outside `lock` so I/O never stalls other tabs/detach.
        val active = loadedList.filter { it.row.enabled && (!tab.incognito || it.row.incognito) }
        val webMsgOk = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val useIso = isIsolatedWorldSupported()
        val isoExts = if (active.isNotEmpty() && webMsgOk && useIso) active.filter { !it.runsInPageWorld } else emptyList()
        val pageExts = if (active.isNotEmpty() && webMsgOk) (if (useIso) active.filter { it.runsInPageWorld } else active) else emptyList()
        val isoBundles = ArrayList<Pair<LoadedExt, String>>(isoExts.size)
        for (ext in isoExts) {
            val js = buildSpec(ext, tab.incognito)?.let {
                ExtMeta.buildScriptBundle(ISOLATED_BRIDGE, deleteFromWindow = false, specs = listOf(it))
            }
            if (js != null) isoBundles += ext to js
        }
        val pageSpecs = pageExts.mapNotNull { buildSpec(it, tab.incognito) }
        val combinedPageJs = if (pageSpecs.isNotEmpty()) {
            ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = pageSpecs)
        } else null

        synchronized(lock) {
            detachLocked(w, clearMenus = false)
            val state = AttachedState(tab.id, tab.incognito)
            if (docStartSupported) {
                state.storeHandle = attachStoreHelper(w)
            }
            if (active.isEmpty() || !webMsgOk) {
                if (state.storeHandle != null) attached[w] = state
                return
            }

            attached[w] = state
            for ((ext, js) in isoBundles) {
                runCatching {
                    val world = WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}")
                    WebViewCompat.addWebMessageListener(w, ISOLATED_BRIDGE, ext.originRules, world, makeListener(tab.id, tab.incognito, profileName, expectedExt = ext))
                    state.isolatedWorlds[ext.row.id] = world to ISOLATED_BRIDGE
                    state.isoHandles[ext.row.id] = WebViewCompat.addJavaScriptOnEvent(w, js, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, ext.originRules, world)
                }
            }

            if (combinedPageJs != null) {
                if (pageSpecs.isNotEmpty()) {
                    runCatching {
                        WebViewCompat.addWebMessageListener(w, PAGE_BRIDGE, setOf("*"), makeListener(tab.id, tab.incognito, profileName, expectedExt = null))
                        state.pageBridgeBound = true
                    }
                }
                if (docStartSupported) {
                    runCatching {
                        state.pageHandle = WebViewCompat.addDocumentStartJavaScript(w, combinedPageJs, setOf("*"))
                    }
                } else {
                    w.evaluateJavascript(combinedPageJs, null)
                }
            }
        }
    }

    /** Fallback evaluation when WebView lacks DOCUMENT_START_SCRIPT. */
    fun onFallbackPageCommit(w: WebView, tab: Tab) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val active = loadedList.filter { it.row.enabled && (!tab.incognito || it.row.incognito) }
        if (active.isEmpty()) return
        val specs = active.mapNotNull { buildSpec(it, tab.incognito) }
        if (specs.isEmpty()) return
        w.evaluateJavascript(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = specs), null)
    }

    fun onPageStarted(tab: Tab) {
        menus[tab.id]?.let { list -> synchronized(list) { list.clear() } }
    }

    fun detach(w: WebView) {
        synchronized(lock) {
            detachLocked(w, clearMenus = true)
        }
    }

    fun onTabClosed(tabId: Long) {
        uiHooksByTab.remove(tabId)
        menus.remove(tabId)
        for (extMap in proxies.values) {
            ExtMeta.pruneProxiesByTab(extMap, tabId) { it.tabId }
        }
    }

    /** Refresh script handlers & listeners cleanly across live tabs (never throws IllegalArgumentException). */
    fun refresh(tabs: List<Tab>, docStartSupported: Boolean) {
        synchronized(lock) {
            tabs.forEach { t ->
                val w = t.webView ?: return@forEach
                attach(w, t, docStartSupported)
            }
        }
    }

    /**
     * Refresh ONLY registered ScriptHandlers for [extId] after a `document-start` storage mutation,
     * keeping live WebMessageListeners and active reply proxies intact on open pages.
     */
    fun refreshStorageScripts(extId: String, incognito: Boolean, tabs: List<Tab>, docStartSupported: Boolean) {
        synchronized(lock) {
            val ext = byId[extId] ?: return
            if (!ext.row.enabled) return
            val webMsgOk = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            if (!webMsgOk) return
            val useIso = isIsolatedWorldSupported()
            tabs.forEach { t ->
                if (t.incognito != incognito) return@forEach
                val w = t.webView ?: return@forEach
                if (t.incognito && !ext.row.incognito) return@forEach
                val st = attached[w] ?: return@forEach
                if (useIso && !ext.runsInPageWorld) {
                    st.isoHandles.remove(ext.row.id)?.let { runCatching { it.remove() } }
                    val world = st.isolatedWorlds[ext.row.id]?.first
                        ?: WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}")
                    val spec = buildSpec(ext, t.incognito) ?: return@forEach
                    val js = ExtMeta.buildScriptBundle(ISOLATED_BRIDGE, deleteFromWindow = false, specs = listOf(spec))
                    runCatching {
                        st.isoHandles[ext.row.id] = WebViewCompat.addJavaScriptOnEvent(
                            w, js, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, ext.originRules, world
                        )
                    }
                } else {
                    st.pageHandle?.let { runCatching { it.remove() } }
                    st.pageHandle = null
                    val pageExts = loadedList.filter { it.row.enabled && (!t.incognito || it.row.incognito) && (!useIso || it.runsInPageWorld) }
                    val specs = pageExts.mapNotNull { buildSpec(it, t.incognito) }
                    if (specs.isNotEmpty() && docStartSupported) {
                        val js = ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = specs)
                        runCatching { st.pageHandle = WebViewCompat.addDocumentStartJavaScript(w, js, setOf("*")) }
                    }
                }
            }
        }
    }

    private fun detachLocked(w: WebView, clearMenus: Boolean) {
        val prev = attached.remove(w) ?: return
        prev.isoHandles.values.forEach { runCatching { it.remove() } }
        prev.isoHandles.clear()
        prev.pageHandle?.let { runCatching { it.remove() } }
        prev.pageHandle = null
        prev.storeHandle?.let { runCatching { it.remove() } }
        prev.storeHandle = null
        prev.isolatedWorlds.values.forEach { (world, name) ->
            runCatching { WebViewCompat.removeWebMessageListener(w, world, name) }
        }
        prev.isolatedWorlds.clear()
        if (prev.pageBridgeBound) {
            runCatching { WebViewCompat.removeWebMessageListener(w, PAGE_BRIDGE) }
        }
        if (clearMenus) {
            menus.remove(prev.tabId)
            for (extMap in proxies.values) {
                extMap.entries.removeIf { it.value.tabId == prev.tabId }
            }
        }
    }

    fun menuCommands(tabId: Long): List<MenuCmd> =
        menus[tabId]?.let { list -> synchronized(list) { list.toList() } } ?: emptyList()

    fun invokeMenuCommand(cmd: MenuCmd) {
        val ext = byId[cmd.extId] ?: return
        val lp = proxies[cmd.extId]?.get(cmd.frameKey) ?: return
        val msg = JSONObject().put("sec", ext.secret).put("push", "menuInvoke").put("cmdId", cmd.cmdId).toString()
        main.post { runCatching { lp.proxy.postMessage(msg) } }
    }

    /** True if toggling/updating [extId] affects any currently open web tab (to hint a reload). */
    fun affectsOpenTabs(tabs: List<Tab>, extId: String): Boolean {
        val ext = byId[extId] ?: return false
        return tabs.any { t ->
            val u = t.url
            (!t.incognito || ext.row.incognito) && u.startsWith("http") &&
                ExtMeta.matchesUrl(u, ext.matches, ext.includes, ext.excludes, ext.excludeMatches)
        }
    }

    // ---------- Virtual Origin Asset Serving ----------

    /**
     * Intercept `https://<id>.ext.osiris.invalid/...` BEFORE Adblock.
     * Serves pinned Tier 1 `@resource` assets with origin checks.
     */
    fun intercept(req: WebResourceRequest, incognito: Boolean): WebResourceResponse? {
        val u = req.url ?: return null
        if (!"https".equals(u.scheme, ignoreCase = true)) return null
        val host = u.host?.lowercase(Locale.US) ?: return null
        if (!host.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)) return null

        val id = host.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)
        val ext = byId[id]
        if (ext == null || !ext.row.enabled || (incognito && !ext.row.incognito)) {
            return emptyResp(404, "Not Found")
        }

        val extDir = File(extRoot, id).canonicalFile
        val safeRel = ExtMeta.safeAssetRelPath(u.path, ext.allowedAssetPaths)
            ?: return emptyResp(404, "Not Found")
        val hdrOrigin = req.requestHeaders.entries.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value
        val hdrReferer = req.requestHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        val ownOrigin = "https://$host"
        val (allowed, corsOrigin) = ExtMeta.checkVirtualAssetCaller(
            originHeader = hdrOrigin,
            refererHeader = hdrReferer,
            ownOrigin = ownOrigin,
            matches = ext.matches,
            includes = ext.includes,
            excludes = ext.excludes,
            excludeMatches = ext.excludeMatches,
        )
        if (!allowed) {
            return emptyResp(403, "Forbidden")
        }

        val target = File(extDir, safeRel).canonicalFile
        if (!target.path.startsWith(extDir.path + File.separator) || !target.isFile) {
            return emptyResp(404, "Not Found")
        }
        val (mime, encoding) = mimeForPath(safeRel)
        val headers = LinkedHashMap<String, String>().apply {
            put("Cache-Control", "no-store")
            put("X-Content-Type-Options", "nosniff")
            if (corsOrigin != null) {
                put("Access-Control-Allow-Origin", corsOrigin)
                put("Vary", "Origin")
            }
        }
        return runCatching {
            WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(target))
        }.getOrNull() ?: emptyResp(500, "Read Error")
    }

    // ---------- WebMessageListener RPC & Push ----------

    private fun makeListener(
        tabId: Long,
        incognito: Boolean,
        profileName: String?,
        expectedExt: LoadedExt?,
    ) = WebViewCompat.WebMessageListener { view, msg, sourceOrigin, isMainFrame, replyProxy ->
        if (msg.type != androidx.webkit.WebMessageCompat.TYPE_STRING) return@WebMessageListener
        val raw = msg.data ?: return@WebMessageListener
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@WebMessageListener
        val callId = obj.optLong("id", 0L)
        val sec = obj.optString("sec", "")
        val op = obj.optString("op", "")
        val args = obj.optJSONObject("args") ?: JSONObject()

        // Derive extension strictly from Kotlin listener / secret map — NEVER from any JS-supplied extId.
        val ext = if (expectedExt != null) {
            if (sec != expectedExt.secret) return@WebMessageListener
            expectedExt
        } else {
            bySecret[sec] ?: return@WebMessageListener
        }
        if (!ext.row.enabled || (incognito && !ext.row.incognito)) return@WebMessageListener

        val frameKey = "$tabId:${replyProxy.hashCode()}"
        val extProxies = proxies.getOrPut(ext.row.id) { ConcurrentHashMap() }
        val existingLp = extProxies[frameKey]
        val envelopePageUrl = obj.optString("pageUrl").takeIf { it.isNotEmpty() }
        val argsUrl = args.optString("url").takeIf { it.isNotEmpty() }
        val originStr = sourceOrigin.toString()
        if (!ExtMeta.isRpcOriginPermitted(
                op = op, originStr = originStr, argsUrl = argsUrl,
                storedPageUrl = existingLp?.pageUrl, storedOrigin = existingLp?.sourceOrigin,
                matches = ext.matches, includes = ext.includes, excludes = ext.excludes, excludeMatches = ext.excludeMatches,
                pageUrl = envelopePageUrl, ownVirtualOrigin = null,
            )
        ) {
            replyErr(replyProxy, callId, "Origin not permitted")
            return@WebMessageListener
        }
        val validEnvPage = envelopePageUrl?.takeIf { ExtMeta.sameOrigin(originStr, it) }
        if (op != "hello" && existingLp != null && validEnvPage != null && validEnvPage != existingLp.pageUrl) {
            existingLp.pageUrl = validEnvPage
        }

        when (op) {
            "hello" -> {
                val isTop = isMainFrame && args.optBoolean("isTop", isMainFrame)
                if (isTop) ExtMeta.pruneProxiesByTab(extProxies, tabId) { it.tabId }
                val perTabCount = extProxies.values.count { it.tabId == tabId }
                if (perTabCount >= MAX_PROXIES_PER_TAB_EXT) {
                    extProxies.entries.firstOrNull { it.value.tabId == tabId && !it.value.isTop }?.let { extProxies.remove(it.key) }
                }
                val verifiedPageUrl = (validEnvPage ?: argsUrl?.takeIf { ExtMeta.sameOrigin(originStr, it) }) ?: "$originStr/"
                extProxies[frameKey] = LiveProxy(tabId, ext.row.id, frameKey, isTop, incognito, verifiedPageUrl, originStr, replyProxy)
                if (isTop && tabId > 0L) menus[tabId]?.let { list -> synchronized(list) { list.removeAll { it.extId == ext.row.id } } }

                if (args.optBoolean("wantSnap", false)) {
                    rpcIo.execute {
                        val (snapJson, trunc) = ExtMeta.capStorageSnapshot(readExtStorage(ext.row.id, incognito))
                        val res = JSONObject().put("snap", JSONObject(snapJson)).put("trunc", trunc)
                        replyOk(replyProxy, callId, res)
                    }
                } else {
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            }

            "storage.get" -> if (hasAnyGrant(ext, "GM_getValue", "GM.getValue")) {
                val k = args.optString("key")
                rpcIo.execute {
                    val m = readExtStorage(ext.row.id, incognito, listOf(k))
                    val res = JSONObject().put("found", m.containsKey(k))
                    if (m.containsKey(k)) res.put("val", decodeJsonVal(m.getValue(k)))
                    replyOk(replyProxy, callId, res)
                }
            } else replyErr(replyProxy, callId, "Grant missing")

            "storage.list" -> if (hasAnyGrant(ext, "GM_listValues", "GM.listValues")) {
                rpcIo.execute {
                    val keys = readExtStorage(ext.row.id, incognito).keys.toList()
                    replyOk(replyProxy, callId, JSONObject().put("keys", JSONArray(keys)))
                }
            } else replyErr(replyProxy, callId, "Grant missing")

            "storage.set" -> if (hasAnyGrant(ext, "GM_setValue", "GM.setValue")) {
                val k = args.optString("key")
                val vj = args.optString("valueJson", "null")
                if (!ExtMeta.isValidJsonValue(vj)) {
                    replyErr(replyProxy, callId, "Invalid JSON value")
                } else rpcIo.execute {
                    runCatching {
                        writeExtStorage(ext.row.id, incognito, k, vj)
                    }.onFailure { err ->
                        replyErr(replyProxy, callId, err.message ?: "Storage error")
                        return@execute
                    }
                    broadcastStorageDelta(ext, incognito, replyProxy, k, vj, deleted = false)
                    if (ext.runAt == "document-start") scheduleDocStartRefresh(ext.row.id, incognito)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Grant missing")

            "storage.del" -> if (hasAnyGrant(ext, "GM_deleteValue", "GM.deleteValue")) {
                val k = args.optString("key")
                rpcIo.execute {
                    deleteExtStorage(ext.row.id, incognito, k)
                    broadcastStorageDelta(ext, incognito, replyProxy, k, null, deleted = true)
                    if (ext.runAt == "document-start") scheduleDocStartRefresh(ext.row.id, incognito)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Grant missing")

            "menu.register" -> if (hasAnyGrant(ext, "GM_registerMenuCommand", "GM.registerMenuCommand")) {
                val cmdId = args.optInt("cmdId")
                val label = args.optString("label").take(80)
                val list = menus.getOrPut(tabId) { ArrayList() }
                synchronized(list) {
                    list.removeAll { it.extId == ext.row.id && it.cmdId == cmdId && it.frameKey == frameKey }
                    list += MenuCmd(tabId, ext.row.id, ext.row.name, frameKey, cmdId, label)
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Grant missing")

            "menu.unregister" -> if (hasAnyGrant(ext, "GM_unregisterMenuCommand")) {
                val cmdId = args.optInt("cmdId")
                menus[tabId]?.let { list ->
                    synchronized(list) { list.removeAll { it.extId == ext.row.id && it.cmdId == cmdId && it.frameKey == frameKey } }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            }

            "tabs.open" -> if (hasAnyGrant(ext, "GM_openInTab", "GM.openInTab")) {
                val target = args.optString("url")
                if (target.startsWith("http://") || target.startsWith("https://")) {
                    val active = args.optBoolean("active", true)
                    val cb = uiHooksByTab[tabId]?.onOpenTab ?: onOpenTabRequest
                    main.post { cb?.invoke(target, active) }
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                } else replyErr(replyProxy, callId, "Invalid URL scheme")
            } else replyErr(replyProxy, callId, "Grant missing")

            "clip.set" -> if (hasAnyGrant(ext, "GM_setClipboard", "GM.setClipboard")) {
                val txt = args.optString("text")
                main.post {
                    val cm = view.context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText(ext.row.name, txt))
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Grant missing")

            "dl.start" -> if (hasAnyGrant(ext, "GM_download", "GM.download")) {
                val dlUrl = args.optString("url").trim()
                val dlName = ExtMeta.sanitizeDownloadFilename(args.optString("name"))
                if (ExtMeta.isHttpUrl(dlUrl)) {
                    val cb = uiHooksByTab[tabId]?.onDownload ?: onDownloadRequest
                    main.post { cb?.invoke(tabId, dlUrl, dlName) }
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                } else replyErr(replyProxy, callId, "Invalid download URL")
            } else replyErr(replyProxy, callId, "Grant missing")

            "notify" -> if (hasAnyGrant(ext, "GM_notification", "GM.notification")) {
                val now = android.os.SystemClock.elapsedRealtime()
                var allowed = false
                notifyLastMs.compute(ext.row.id) { _, prev ->
                    if (prev == null || now - prev >= 1000L) {
                        allowed = true
                        now
                    } else prev
                }
                if (allowed) {
                    val fallbackTitle = ExtMeta.sanitizeNotifyText(ext.row.name, 60)
                    val title = ExtMeta.sanitizeNotifyText(args.optString("title"), 60).ifEmpty { fallbackTitle }
                    val text = ExtMeta.sanitizeNotifyText(args.optString("text"), 140)
                    val cb = uiHooksByTab[tabId]?.onNotify ?: onNotificationRequest
                    main.post { cb?.invoke(title, text) }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Grant missing")

            "http.abort" -> if (hasAnyGrant(ext, "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) {
                val targetId = args.optLong("callId", 0L)
                if (targetId > 0L) {
                    activeXhrs["${ext.row.id}:${replyProxy.hashCode()}:$targetId"]?.let { ax ->
                        ax.cancelled.set(true)
                        abortIo.execute { ax.cancel() }
                    }
                }
            }

            "http.fetch" -> if (hasAnyGrant(ext, "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) {
                val targetUrl = args.optString("url")
                val method = args.optString("method", "GET").uppercase(Locale.US)
                val reqHeaders = args.optJSONObject("headers")
                val bodyStr = if (args.has("data") && !args.isNull("data")) args.optString("data") else null
                val respType = args.optString("responseType", "").lowercase(Locale.US)
                val anonymous = args.optBoolean("anonymous", false)
                val timeoutMs = args.optInt("timeout", 15_000).let { if (it <= 0) 15_000 else it.coerceIn(1_000, 30_000) }
                val verifiedPageUrl = validEnvPage ?: existingLp?.pageUrl ?: "$originStr/"
                val xhrKey = "${ext.row.id}:${replyProxy.hashCode()}:$callId"
                val activeXhr = ActiveXhr()
                activeXhrs[xhrKey] = activeXhr
                rpcIo.execute {
                    try {
                        if (activeXhr.cancelled.get()) throw IOException("Aborted")
                        executeXhr(
                            ext = ext, pageUrl = verifiedPageUrl, incognito = incognito,
                            profileName = profileName,
                            tabId = tabId,
                            url = targetUrl, method = method, reqHeaders = reqHeaders,
                            bodyData = bodyStr, responseType = respType, anonymous = anonymous,
                            timeoutMs = timeoutMs, replyProxy = replyProxy, callId = callId,
                            activeXhr = activeXhr,
                        )
                    } catch (err: Throwable) {
                        replyErr(replyProxy, callId, err.message ?: "Request failed")
                    } finally {
                        activeXhrs.remove(xhrKey, activeXhr)
                    }
                }
            } else replyErr(replyProxy, callId, "Grant missing")

            else -> replyErr(replyProxy, callId, "Unknown op")
        }
    }

    private fun readExtStorage(extId: String, incognito: Boolean, keys: List<String>? = null): Map<String, String> {
        if (!incognito) return Db.extGet(extId, keys)
        val map = incogStorage[extId] ?: return emptyMap()
        return synchronized(map) {
            if (keys == null) map.toMap()
            else keys.mapNotNull { k -> map[k]?.let { k to it } }.toMap()
        }
    }

    private fun writeExtStorage(extId: String, incognito: Boolean, k: String, vj: String) {
        if (!incognito) {
            Db.extSet(extId, mapOf(k to vj))
            return
        }
        val map = incogStorage.getOrPut(extId) { ConcurrentHashMap() }
        synchronized(map) {
            ExtMeta.validateInMemoryStorageQuota(map, k, vj)
            map[k] = vj
        }
    }

    private fun deleteExtStorage(extId: String, incognito: Boolean, k: String) {
        if (!incognito) {
            Db.extRemove(extId, listOf(k))
            return
        }
        incogStorage[extId]?.remove(k)
    }

    private fun broadcastStorageDelta(ext: LoadedExt, incognito: Boolean, sender: JavaScriptReplyProxy, key: String, valueJson: String?, deleted: Boolean) {
        val map = proxies[ext.row.id] ?: return
        val msg = JSONObject().put("sec", ext.secret).put("push", "storageDelta")
            .put("key", key).put("del", deleted)
        if (!deleted && valueJson != null) msg.put("vj", valueJson)
        val payload = msg.toString()
        val targets = map.values.filter { it.proxy !== sender && it.incognito == incognito }.map { it.proxy }
        if (targets.isEmpty()) return
        main.post {
            targets.forEach { p -> runCatching { p.postMessage(payload) } }
        }
    }

    private fun replyOk(proxy: JavaScriptReplyProxy, callId: Long, res: JSONObject) {
        if (callId == 0L) return
        val msg = JSONObject().put("replyId", callId).put("res", res).toString()
        main.post { runCatching { proxy.postMessage(msg) } }
    }

    private fun replyErr(proxy: JavaScriptReplyProxy, callId: Long, err: String) {
        if (callId == 0L) return
        val msg = JSONObject().put("replyId", callId).put("err", err).toString()
        main.post { runCatching { proxy.postMessage(msg) } }
    }

    // ---------- Helpers & Verified HTTPS Fetcher ----------

    private fun hasAnyGrant(ext: LoadedExt, vararg names: String): Boolean =
        names.any { it in ext.grants }

    private fun decodeJsonVal(json: String): Any? =
        runCatching { JSONObject("{\"v\":$json}").get("v") }.getOrNull()

    private fun buildSpec(ext: LoadedExt, incognito: Boolean): ExtMeta.WrapperSpec? {
        val dir = File(extRoot, ext.row.id)
        val entryFile = File(dir, ext.row.entryPath)
        if (!entryFile.isFile) return null
        val body = entryFile.readText()
        val codeSb = StringBuilder(body.length + 1024)
        for (req in ext.requires) {
            val rf = File(dir, req.localFile)
            if (rf.isFile) codeSb.append(rf.readText()).append("\n;\n")
        }
        if (ext.kind == "userstyle") {
            val compiledFile = File(dir, "compiled.css")
            val cssJs = when {
                compiledFile.isFile -> ExtMeta.sanitizeCssToJs(compiledFile.readText())
                UserCss.extractPreprocessor(
                    Regex("==UserStyle==([\\s\\S]*?)==/UserStyle==").find(body)?.groupValues?.get(1).orEmpty(),
                ) == "stylus" -> {
                    scheduleStylusMigration(ext, dir, body)
                    ""
                }
                else -> {
                    val metaBlock = Regex("==UserStyle==([\\s\\S]*?)==/UserStyle==").find(body)?.groupValues?.get(1).orEmpty()
                    val plain = UserCss.substituteUsoVars(UserCss.stripHeaderComment(body), UserCss.parseVars(metaBlock))
                    ExtMeta.sanitizeCssToJs(plain)
                }
            }
            if (cssJs.isEmpty()) return null
            codeSb.append(cssJs)
        } else {
            codeSb.append(body)
        }
        val resMap = LinkedHashMap<String, Pair<String, String>>(ext.resources.size)
        for (res in ext.resources) {
            val rf = File(dir, res.localFile)
            val txt = if (rf.isFile && rf.length() <= 512 * 1024) rf.readText() else ""
            val vUrl = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/${res.localFile}"
            resMap[res.name] = txt to vUrl
        }
        val (snap, trunc) = if (ext.runAt == "document-start") {
            ExtMeta.capStorageSnapshot(readExtStorage(ext.row.id, incognito))
        } else "{}" to false

        return ExtMeta.WrapperSpec(
            id = ext.row.id,
            secret = ext.secret,
            name = ext.row.name,
            version = ext.row.version,
            namespace = ext.namespace,
            matches = ext.matches,
            includes = ext.includes,
            excludes = ext.excludes,
            excludeMatches = ext.excludeMatches,
            runAt = ext.runAt,
            noFrames = ext.noFrames,
            grants = ext.grants,
            connects = ext.connects,
            resources = resMap,
            initSnapshotJson = snap,
            initTruncated = trunc,
            codeWithRequires = codeSb.toString(),
        )
    }

    private fun scheduleStylusMigration(ext: LoadedExt, dir: File, rawBody: String) {
        val id = ext.row.id
        if (!::appCtx.isInitialized || !compilingStylus.add(id)) return
        rpcIo.execute {
            try {
                val css = runCatching { UserCss.compileStylusBlocking(appCtx, rawBody) }.getOrNull() ?: return@execute
                if (dir.exists()) {
                    runCatching { File(dir, "compiled.css").writeText(css) }
                        .onSuccess { main.post { onStylusCompiled?.invoke(id) } }
                }
            } finally {
                compilingStylus.remove(id)
            }
        }
    }

    private fun parseRow(r: ExtRow, secret: String): LoadedExt {
        val m = runCatching { JSONObject(r.manifestJson) }.getOrElse { JSONObject() }
        fun strList(key: String): List<String> {
            val a = m.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
        }
        val matches = strList("matches")
        val includes = strList("includes")
        val reqs = m.optJSONArray("requires")?.let { a ->
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                PinnedFile(o.getString("url"), o.getString("sha256"), o.getString("file"))
            }
        } ?: emptyList()
        val ress = m.optJSONArray("resources")?.let { a ->
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                PinnedFile(o.getString("url"), o.getString("sha256"), o.getString("file"), o.getString("name"))
            }
        } ?: emptyList()

        val kind = effectiveKind(r)
        return LoadedExt(
            row = r, secret = secret,
            kind = kind,
            namespace = m.optString("namespace", ""),
            matches = matches, includes = includes,
            excludes = strList("excludes"), excludeMatches = strList("excludeMatches"),
            runAt = m.optString("runAt", "document-idle"),
            injectInto = m.optString("injectInto", "auto"),
            noFrames = m.optBoolean("noFrames", false),
            grants = strList("grants"), connects = strList("connects"),
            requires = reqs, resources = ress,
            webAccessible = strList("webAccessible"), warnings = strList("warnings"),
            originRules = ExtMeta.originRulesFor(matches, includes),
        )
    }

    private fun findExisting(meta: ExtMeta.ParsedMeta, sourceUrl: String?): LoadedExt? {
        if (!sourceUrl.isNullOrBlank()) {
            loadedList.firstOrNull { it.row.sourceUrl == sourceUrl }?.let { return it }
        }
        return loadedList.firstOrNull { it.row.name == meta.name && it.namespace == meta.namespace }
    }

    private fun resolveVerifiedIps(host: String): List<InetAddress> {
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty() || addrs.any { ExtMeta.isBlockedIp(it.address) }) {
            throw SecurityException("Blocked private or invalid IP for $host")
        }
        return addrs.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    private fun formatIpForUrl(ip: InetAddress): String {
        val raw = ip.hostAddress?.substringBefore('%') ?: ""
        return if (ip is Inet6Address) "[$raw]" else raw
    }

    private fun openPinnedConnection(
        u: URL,
        pinned: InetAddress,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        val scheme = u.protocol.lowercase(Locale.US)
        val conn = if (scheme == "https") {
            (u.openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = PinnedIpSslFactory(HttpsURLConnection.getDefaultSSLSocketFactory(), pinned, connectTimeoutMs)
            }
        } else {
            val port = if (u.port > 0) u.port else u.defaultPort
            val direct = URL("http", formatIpForUrl(pinned), port, u.file)
            val hostHdr = if (u.port > 0) "${u.host}:${u.port}" else u.host
            (direct.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Host", hostHdr)
            }
        }
        conn.instanceFollowRedirects = false
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        return conn
    }

    private fun readBounded(inp: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (inp == null) return ByteArray(0)
        return inp.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw SecurityException("Payload exceeds limit ($maxBytes bytes)")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    /** Fetch a remote `.user.js`/`.user.css` script safely over HTTPS for one-tap install preview. */
    fun fetchInstallText(url: String): Pair<String, Boolean> {
        val bytes = fetchVerifiedHttps(url, MAX_SCRIPT_BYTES, expectedSha256 = null)
        val pathStyle = url.substringBefore('?').substringBefore('#').endsWith(".user.css", ignoreCase = true)
        return bytes.toString(Charsets.UTF_8) to pathStyle
    }

    /**
     * HTTPS-only fetcher with manual redirect checks, DNS resolution pinned to verified public IPs
     * (IPv4-preferred with fallback across verified addresses), size/time caps, and optional SHA-256 verification.
     */
    fun fetchVerifiedHttps(url: String, maxBytes: Int, expectedSha256: String? = null): ByteArray {
        var curUrl = url
        for (hop in 0..MAX_REDIRECTS) {
            val u = URL(curUrl)
            if (!"https".equals(u.protocol, ignoreCase = true)) {
                throw SecurityException("Only HTTPS URLs are permitted: $curUrl")
            }
            val host = u.host ?: throw SecurityException("Missing host")
            val candidates = resolveVerifiedIps(host)
            var lastIo: IOException? = null
            var nextRedirect: String? = null
            for (pinned in candidates) {
                val conn = openPinnedConnection(u, pinned, connectTimeoutMs = 10_000, readTimeoutMs = 15_000)
                conn.setRequestProperty("User-Agent", "OSIRIS-Extensions")
                try {
                    val code = conn.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Empty redirect")
                        nextRedirect = URL(u, loc).toString()
                        break
                    }
                    if (code !in 200..299) throw IllegalStateException("HTTP $code for $curUrl")
                    val declared = conn.contentLengthLong
                    if (declared > maxBytes) throw SecurityException("Payload exceeds limit ($maxBytes bytes)")
                    val bytes = readBounded(conn.inputStream, maxBytes)
                    if (expectedSha256 != null) {
                        val got = ExtMeta.sha256Hex(bytes)
                        if (!got.equals(expectedSha256, ignoreCase = true)) {
                            throw SecurityException("SHA-256 mismatch for $url")
                        }
                    }
                    return bytes
                } catch (e: IOException) {
                    lastIo = e
                } finally {
                    conn.disconnect()
                }
            }
            if (nextRedirect != null) {
                curUrl = nextRedirect
                continue
            }
            throw (lastIo ?: IOException("Connection failed for $host"))
        }
        throw IllegalStateException("Too many redirects for $url")
    }

    private fun cookieManagerFor(incognito: Boolean, profileName: String?): CookieManager? {
        val targetProfile = when {
            incognito -> INCOGNITO_PROFILE
            profileName != null -> profileName
            else -> return runCatching { CookieManager.getInstance() }.getOrNull()
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return null
        fun resolve(): CookieManager? = runCatching {
            val store = ProfileStore.getInstance()
            val prof = if (incognito) store.getOrCreateProfile(targetProfile) else store.getProfile(targetProfile)
            prof?.cookieManager
        }.getOrNull()
        if (Looper.myLooper() == Looper.getMainLooper()) return resolve()
        var cm: CookieManager? = null
        val latch = CountDownLatch(1)
        main.post {
            cm = resolve()
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        return cm
    }

    private fun checkOrConfirmConnect(
        ext: LoadedExt,
        curUrl: String,
        pageUrl: String?,
        incognito: Boolean,
        activeXhr: ActiveXhr,
        tabId: Long = -1L,
    ) {
        val u = URL(curUrl)
        val proto = u.protocol.lowercase(Locale.US)
        if (proto != "http" && proto != "https") {
            throw SecurityException("Only http/https URLs are permitted: $curUrl")
        }
        val tHost = u.host?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: throw SecurityException("Missing host for $curUrl")
        val approved = ExtMeta.readConnectDecision(ext.row.id, tHost, incognito, incogConnectDecisions, Prefs::extConnectDecision)
        if (ExtMeta.isConnectAllowed(curUrl, pageUrl, ext.connects, if (approved == true) setOf(tHost) else emptySet())) {
            return
        }
        if (ext.connects.isNotEmpty()) {
            throw SecurityException("@connect denied for $curUrl")
        }
        resolveVerifiedIps(tHost)
        if (approved == false) {
            throw SecurityException("@connect denied by user for $curUrl")
        }
        val hostLock = connectLockMap.getOrPut("${ext.row.id}:$tHost:$incognito") { Any() }
        val allowed = synchronized(hostLock) {
            val cached = ExtMeta.readConnectDecision(ext.row.id, tHost, incognito, incogConnectDecisions, Prefs::extConnectDecision)
            if (cached != null) return@synchronized cached
            val prompt = uiHooksByTab[tabId]?.onConnectConfirm ?: onConnectConfirmRequest ?: return@synchronized false
            val latch = CountDownLatch(1)
            var result = false
            val pageHost = pageUrl?.let { runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() }
            main.post {
                prompt(ext.row.name, tHost, pageHost) { allow ->
                    result = allow
                    latch.countDown()
                }
            }
            var remainingMs = 30_000L
            while (remainingMs > 0L) {
                if (activeXhr.cancelled.get()) throw IOException("Aborted")
                val step = minOf(250L, remainingMs)
                if (latch.await(step, TimeUnit.MILLISECONDS)) {
                    ExtMeta.writeConnectDecision(ext.row.id, tHost, result, incognito, incogConnectDecisions, Prefs::setExtConnectDecision)
                    return@synchronized result
                }
                remainingMs -= step
            }
            false
        }
        if (!allowed) throw SecurityException("@connect denied by user for $curUrl")
    }

    /**
     * Hardened GM_xmlhttpRequest execution:
     * enforces `@connect` and public IP rules on every manual redirect hop, connects directly to pinned
     * DNS IPs (IPv4-first fallback), binds only the tab profile's CookieManager, and streams binary
     * responses via ArrayBuffer when supported.
     */
    private fun executeXhr(
        ext: LoadedExt,
        pageUrl: String,
        incognito: Boolean,
        profileName: String?,
        url: String,
        method: String,
        reqHeaders: JSONObject?,
        bodyData: String?,
        responseType: String,
        anonymous: Boolean,
        timeoutMs: Int,
        replyProxy: JavaScriptReplyProxy,
        callId: Long,
        activeXhr: ActiveXhr,
        tabId: Long = -1L,
    ) {
        if (!ExtMeta.isAllowedHttpMethod(method)) {
            throw SecurityException("Unsupported HTTP method: $method")
        }
        val cm = if (anonymous) null else cookieManagerFor(incognito, profileName)
        val rawHdrMap = LinkedHashMap<String, String>()
        if (reqHeaders != null) {
            val keys = reqHeaders.keys()
            while (keys.hasNext()) {
                val hk = keys.next()
                rawHdrMap[hk] = reqHeaders.optString(hk, "")
            }
        }
        val activeHeaders = ExtMeta.sanitizeRequestHeaders(rawHdrMap)
        var curUrl = url
        var curMethod = method
        var curBody = bodyData

        for (hop in 0..MAX_REDIRECTS) {
            checkOrConfirmConnect(ext, curUrl, pageUrl, incognito, activeXhr, tabId)
            val u = URL(curUrl)
            val host = u.host ?: throw SecurityException("Missing host")
            val candidates = resolveVerifiedIps(host)
            var lastIo: IOException? = null
            var redirectTarget: String? = null

            for (pinned in candidates) {
                if (activeXhr.cancelled.get()) throw IOException("Aborted")
                val conn = openPinnedConnection(u, pinned, connectTimeoutMs = timeoutMs.coerceAtMost(10_000), readTimeoutMs = timeoutMs)
                activeXhr.conn.set(conn)
                if (activeXhr.cancelled.get()) {
                    activeXhr.conn.compareAndSet(conn, null)
                    conn.disconnect()
                    throw IOException("Aborted")
                }
                var bodySent = false
                try {
                    conn.requestMethod = curMethod
                    var hasCustomCookie = false
                    for ((hk, hv) in activeHeaders) {
                        if (hk.equals("cookie", ignoreCase = true)) hasCustomCookie = true
                        conn.setRequestProperty(hk, hv)
                    }
                    if (cm != null && !hasCustomCookie) {
                        cm.getCookie(curUrl)?.takeIf { it.isNotEmpty() }?.let { conn.setRequestProperty("Cookie", it) }
                    }
                    if (curBody != null && curMethod in setOf("POST", "PUT", "PATCH", "DELETE")) {
                        val outBytes = curBody.toByteArray(Charsets.UTF_8)
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(outBytes.size)
                        bodySent = true
                        conn.outputStream.use { it.write(outBytes) }
                    }
                    val code = conn.responseCode
                    if (cm != null) {
                        for ((hn, hvals) in conn.headerFields) {
                            if (hn.equals("Set-Cookie", ignoreCase = true) && hvals != null) {
                                for (sc in hvals) cm.setCookie(curUrl, sc)
                            }
                        }
                    }
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Empty redirect")
                        val nextUrl = URL(u, loc).toString()
                        val (nextMethod, nextBody) = ExtMeta.redirectMethodAndBody(code, curMethod, curBody)
                        curMethod = nextMethod
                        curBody = nextBody
                        ExtMeta.stripCrossOriginHeaders(activeHeaders, url, nextUrl)
                        redirectTarget = nextUrl
                        break
                    }

                    val declared = conn.contentLengthLong
                    if (declared > MAX_XHR_BYTES) throw SecurityException("Response exceeds 4 MB limit")
                    val stream = if (curMethod == "HEAD") null else (runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream)
                    val bytes = readBounded(stream, MAX_XHR_BYTES)
                    val statusText = conn.responseMessage ?: ""
                    val rawHdrs = buildString {
                        for ((hn, hvals) in conn.headerFields) {
                            if (hn == null || hvals == null) continue
                            for (v in hvals) append(hn).append(": ").append(v).append("\r\n")
                        }
                    }
                    val metaRes = JSONObject()
                        .put("status", code)
                        .put("statusText", statusText)
                        .put("responseHeaders", rawHdrs)
                        .put("finalUrl", curUrl)

                    val isBin = responseType == "arraybuffer" || responseType == "blob"
                    if (isBin && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
                        val envelope = JSONObject().put("replyId", callId).put("res", metaRes).toString().toByteArray(Charsets.UTF_8)
                        val packet = ByteBuffer.allocate(4 + envelope.size + bytes.size)
                            .putInt(envelope.size)
                            .put(envelope)
                            .put(bytes)
                            .array()
                        main.post { runCatching { replyProxy.postMessage(packet) } }
                    } else if (isBin) {
                        metaRes.put("_b64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                        replyOk(replyProxy, callId, metaRes)
                    } else {
                        metaRes.put("responseText", bytes.toString(Charsets.UTF_8))
                        replyOk(replyProxy, callId, metaRes)
                    }
                    return
                } catch (e: IOException) {
                    if (activeXhr.cancelled.get() || bodySent || curMethod !in setOf("GET", "HEAD", "OPTIONS")) throw e
                    lastIo = e
                } finally {
                    activeXhr.conn.compareAndSet(conn, null)
                    conn.disconnect()
                }
            }

            if (redirectTarget != null) {
                curUrl = redirectTarget
                continue
            }
            throw (lastIo ?: IOException("Connection failed for $host"))
        }
        throw IllegalStateException("Too many redirects for $url")
    }

    /** SSLSocketFactory that connects any socket (even 0-arg createSocket() from platform OkHttp) strictly to [pinnedIp]. */
    private class PinnedIpSslFactory(
        private val base: SSLSocketFactory,
        private val pinnedIp: InetAddress,
        private val connectTimeoutMs: Int = 10_000,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
        override fun createSocket(): Socket =
            throw UnsupportedOperationException("PinnedIpSslFactory requires an explicit host/port connect")
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            if (s == null) return connectPinned(host ?: pinnedIp.hostAddress ?: "", port)
            if (ExtMeta.checkWrappedSocket(s, pinnedIp)) {
                return base.createSocket(s, host, port, autoClose)
            }
            if (autoClose) runCatching { s.close() }
            return connectPinned(host ?: pinnedIp.hostAddress ?: "", port)
        }
        override fun createSocket(host: String, port: Int): Socket = connectPinned(host, port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket = connectPinned(host, port)
        override fun createSocket(host: InetAddress?, port: Int): Socket = connectPinned(host?.hostName ?: pinnedIp.hostAddress ?: "", port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            connectPinned(address?.hostName ?: pinnedIp.hostAddress ?: "", port)

        private fun connectPinned(host: String, port: Int): Socket {
            val raw = Socket()
            raw.connect(InetSocketAddress(pinnedIp, port), connectTimeoutMs)
            return (base.createSocket(raw, host, port, true) as SSLSocket)
        }
    }

    private fun emptyResp(code: Int, reason: String) =
        WebResourceResponse("text/plain", "utf-8", code, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun mimeForPath(rel: String): Pair<String, String?> = when (rel.substringAfterLast('.', "").lowercase(Locale.US)) {
        "html", "htm" -> "text/html" to "utf-8"
        "js", "mjs" -> "application/javascript" to "utf-8"
        "css" -> "text/css" to "utf-8"
        "json" -> "application/json" to "utf-8"
        "svg" -> "image/svg+xml" to "utf-8"
        "png" -> "image/png" to null
        "jpg", "jpeg" -> "image/jpeg" to null
        "webp" -> "image/webp" to null
        "woff2" -> "font/woff2" to null
        else -> "application/octet-stream" to null
    }

    private fun guessName(sourceUrl: String?): String =
        runCatching { Uri.parse(sourceUrl).lastPathSegment }.getOrNull()?.substringBefore('.')?.takeIf { it.isNotBlank() } ?: "Script"

    private fun guessFileExt(url: String): String {
        val seg = url.substringBefore('?').substringBefore('#').substringAfterLast('/', "")
        val dot = seg.lastIndexOf('.')
        if (dot <= 0) return ".bin"
        val e = seg.substring(dot).lowercase(Locale.US)
        return if (e.length in 2..6 && e.drop(1).all { it.isLetterOrDigit() }) e else ".bin"
    }

    private fun randomHex(byteLen: Int): String =
        ByteArray(byteLen).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
