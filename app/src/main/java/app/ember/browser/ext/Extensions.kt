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
object Extensions {

    private const val ISOLATED_BRIDGE = "__osirisExt"
    const val WX_PAGE_BRIDGE = "__osirisWxPage"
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
    private val rpcIo: ExecutorService = Executors.newCachedThreadPool()

    /** Test toggle to force PAGE_WORLD fallback even on WebViews supporting isolated worlds. */
    @Volatile var forcePageWorldFallback: Boolean = false

    var onDocStartStorageChanged: ((String, Boolean) -> Unit)? = null
    var onOpenTabRequest: ((url: String, active: Boolean) -> Unit)? = null
    var onStylusCompiled: ((extId: String) -> Unit)? = null
    var onDownloadRequest: ((tabId: Long, url: String, filename: String?) -> Unit)? = null
    var onNotificationRequest: ((title: String, text: String) -> Unit)? = null
    var onConnectConfirmRequest: ((extName: String, targetHost: String, pageHost: String?, callback: (Boolean) -> Unit) -> Unit)? = null
    var onWxTabsQuery: ((activeOnly: Boolean, allowIncognitoTabs: Boolean) -> JSONArray)? = null
    var onWxTabCreate: ((url: String) -> JSONObject?)? = null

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
        val webExt: WebExtPkg.Manifest? = null,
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

    data class PackageInstallPreview(
        val existingId: String?,
        val sourceUrl: String?,
        val stageDir: File,
        val result: WebExtPkg.ParseResult,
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

    private data class PendingWxMsg(
        val extId: String,
        val senderProxy: JavaScriptReplyProxy,
        val callId: Long,
        val targets: List<JavaScriptReplyProxy>,
        val remaining: java.util.concurrent.atomic.AtomicInteger,
        val done: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
    )

    private data class WxPortEntry(
        val extId: String,
        val opener: JavaScriptReplyProxy,
        val peers: java.util.concurrent.CopyOnWriteArrayList<JavaScriptReplyProxy> = java.util.concurrent.CopyOnWriteArrayList(),
        val pendingToPeers: java.util.concurrent.ConcurrentLinkedQueue<String> = java.util.concurrent.ConcurrentLinkedQueue(),
        @Volatile var ready: Boolean = false,
    )

    private val lock = Any()
    private val reloadLock = Any()
    private val bgWakeLock = Object()
    @Volatile private var loadedList: List<LoadedExt> = emptyList()
    @Volatile private var byId: Map<String, LoadedExt> = emptyMap()
    @Volatile private var bySecret: Map<String, LoadedExt> = emptyMap()
    @Volatile private var dnrRulesNormal: List<WebExtDnr.Rule> = emptyList()
    @Volatile private var dnrRulesIncog: List<WebExtDnr.Rule> = emptyList()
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
    /** In-memory `chrome.storage.session` per extension. */
    private val wxSessionStorage = ConcurrentHashMap<Pair<String, Boolean>, ConcurrentHashMap<String, String>>()
    /** Pending `chrome.runtime.sendMessage` calls awaiting async `sendResponse`. */
    private val wxPendingMsgs = ConcurrentHashMap<String, PendingWxMsg>()
    /** Active `chrome.runtime.connect` ports: portId -> port state. */
    private val wxPorts = ConcurrentHashMap<String, WxPortEntry>()
    /** Per-extension toolbar badge text set via `chrome.action.setBadgeText`. */
    private val wxActionBadges = ConcurrentHashMap<String, String>()
    /** Per-extension toolbar title set via `chrome.action.setTitle`. */
    private val wxActionTitles = ConcurrentHashMap<String, String>()
    private val runtimeMissingApis = ConcurrentHashMap<String, LinkedHashSet<String>>()
    private val runtimeErrors = ConcurrentHashMap<String, LinkedHashSet<String>>()

    fun runtimeReport(extId: String): Pair<List<String>, List<String>> {
        val apis = runtimeMissingApis[extId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        val errs = runtimeErrors[extId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        return apis to errs
    }

    fun actionBadge(extId: String): String = wxActionBadges[extId].orEmpty()
    fun actionTitle(extId: String, fallback: String): String = wxActionTitles[extId]?.takeIf(String::isNotBlank) ?: fallback
    private val compilingStylus = ConcurrentHashMap.newKeySet<String>()

    fun init(c: Context) {
        if (::appCtx.isInitialized) return
        appCtx = c.applicationContext
        WebExtBgHost.init(appCtx)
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
        val rows = Db.extensions()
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
        val normalRules = ArrayList<WebExtDnr.Rule>()
        val incogRules = ArrayList<WebExtDnr.Rule>()
        for (ext in list) {
            if (!ext.row.enabled || ext.kind != "webext") continue
            val rs = ext.webExt?.dnrRulesets.orEmpty()
            if (rs.isEmpty()) continue
            val loaded = WebExtDnr.loadRulesForExtension(ext.row.id, File(File(extRoot, ext.row.id), "pkg"), rs)
            normalRules += loaded
            if (ext.row.incognito) incogRules += loaded
        }
        dnrRulesNormal = normalRules
        dnrRulesIncog = incogRules
        byId = idMap
        bySecret = secMap
        loadedList = list
        WebExtBgHost.syncEnabled(list)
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

    /** Fetch a remote `.crx`/`.xpi`/`.zip` package over HTTPS with SSRF IP pinning and 25 MB cap. */
    fun fetchPackageBytes(url: String): ByteArray =
        fetchVerifiedHttps(url, WebExtPkg.MAX_ARCHIVE_BYTES, expectedSha256 = null)

    /** Unpack and validate a `.crx`/`.xpi`/`.zip` WebExtension package into a temporary staging directory. */
    fun preparePackageInstall(
        archiveBytes: ByteArray,
        sourceUrl: String? = null,
        storeId: String? = null,
    ): PackageInstallPreview {
        val zipBytes = WebExtPkg.stripCrxHeader(archiveBytes)
        val stageDir = File(extRoot, ".pkg_${randomHex(8)}").apply { mkdirs() }
        val pkgDir = File(stageDir, "pkg")
        return try {
            WebExtPkg.extractZip(zipBytes, pkgDir)
            val parsed = WebExtPkg.parseAndValidate(pkgDir, storeId = storeId)
            val existing = when (parsed) {
                is WebExtPkg.ParseResult.Accepted -> findExistingPackage(parsed.manifest, sourceUrl)
                is WebExtPkg.ParseResult.Rejected -> null
            }
            PackageInstallPreview(
                existingId = existing?.row?.id,
                sourceUrl = sourceUrl,
                stageDir = stageDir,
                result = parsed,
            )
        } catch (t: Throwable) {
            runCatching { stageDir.deleteRecursively() }
            throw t
        }
    }

    /** Delete the temporary staging directory if the user cancels or the package was rejected. */
    fun discardPackagePreview(preview: PackageInstallPreview) {
        runCatching { preview.stageDir.deleteRecursively() }
    }

    /** Commit an accepted [PackageInstallPreview] into `filesDir/extensions/<id>/pkg/` atomically. */
    fun commitPackageInstall(preview: PackageInstallPreview, incognito: Boolean = false): LoadedExt {
        val accepted = preview.result as? WebExtPkg.ParseResult.Accepted
            ?: throw IllegalStateException("Cannot commit rejected package")
        val m = accepted.manifest
        val id = preview.existingId ?: randomHex(12)
        val existing = preview.existingId?.let { byId[it] }
        val dir = File(extRoot, id)
        val oldDir = File(extRoot, ".old_${id}_${randomHex(4)}")
        val now = System.currentTimeMillis()
        try {
            val env = WebExtPkg.toManifestJson(m).apply {
                put("kind", "webext")
                put("warnings", JSONArray(accepted.warnings))
            }
            if (dir.exists()) {
                check(dir.renameTo(oldDir)) { "Could not swap existing extension directory" }
            }
            if (!preview.stageDir.renameTo(dir)) {
                if (oldDir.exists()) oldDir.renameTo(dir)
                error("Could not commit staged package directory")
            }
            val row = ExtRow(
                id = id,
                kind = "webext",
                name = m.name,
                version = m.version,
                description = m.description,
                sourceUrl = preview.sourceUrl ?: existing?.row?.sourceUrl,
                enabled = existing?.row?.enabled ?: true,
                incognito = incognito,
                manifestJson = env.toString(),
                entryPath = "pkg/manifest.json",
                installedAt = existing?.row?.installedAt ?: now,
                updatedAt = now,
            )
            Db.upsertExtension(row)
            oldDir.deleteRecursively()
            reloadFromDb()
            return byId[id] ?: error("Package vanished after reload")
        } catch (t: Throwable) {
            runCatching { preview.stageDir.deleteRecursively() }
            if (!dir.exists() && oldDir.exists()) runCatching { oldDir.renameTo(dir) }
            throw t
        }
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
        wxSessionStorage.remove(id to false)
        wxSessionStorage.remove(id to true)
        wxPendingMsgs.keys.removeIf { it.startsWith("$id:") }
        wxPorts.keys.removeIf { it.startsWith("$id:") }
        wxActionBadges.remove(id)
        wxActionTitles.remove(id)
        notifyLastMs.remove(id)
        connectLockMap.remove(id)
        activeXhrs.keys.removeIf { it.startsWith("$id:") }
        compilingStylus.remove(id)
        runtimeMissingApis.remove(id)
        runtimeErrors.remove(id)
        incogConnectDecisions.keys.removeIf { it.startsWith("$id:") }
        menus.values.forEach { list -> synchronized(list) { list.removeAll { it.extId == id } } }
        File(extRoot, id).deleteRecursively()
        reloadFromDb()
    }

    fun clearIncognitoStorage() {
        cancelDocStartRefreshes(extIdSuffix = ":true")
        incogStorage.clear()
        wxSessionStorage.keys.removeIf { it.second }
        incogConnectDecisions.clear()
        for (extMap in proxies.values) {
            extMap.entries.removeIf { it.value.incognito }
        }
    }

    fun removeBgProxy(extId: String) {
        val extMap = proxies[extId] ?: return
        ExtMeta.pruneProxiesByTab(extMap, ExtMeta.BG_HOST_TAB_ID) { it.tabId }
    }

    private fun notifyBgProxyReady() {
        synchronized(bgWakeLock) { bgWakeLock.notifyAll() }
    }

    private fun awaitBgProxy(ext: LoadedExt, timeoutMs: Long = 2_000L) {
        val id = ext.row.id
        if (proxies[id]?.values?.any { it.tabId == ExtMeta.BG_HOST_TAB_ID } == true) return
        WebExtBgHost.ensureStarted(ext)
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        synchronized(bgWakeLock) {
            while (proxies[id]?.values?.any { it.tabId == ExtMeta.BG_HOST_TAB_ID } != true) {
                val rem = deadline - android.os.SystemClock.elapsedRealtime()
                if (rem <= 0L) break
                runCatching { bgWakeLock.wait(rem.coerceAtMost(250L)) }
            }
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

    fun attach(w: WebView, tab: Tab, docStartSupported: Boolean) {
        // Pre-read extension bundles and storage outside `lock` so I/O never stalls other tabs/detach.
        val active = loadedList.filter { it.row.enabled && (!tab.incognito || it.row.incognito) }
        val webMsgOk = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val useIso = isIsolatedWorldSupported()
        val isoExts = if (active.isNotEmpty() && webMsgOk && useIso) active.filter { !it.runsInPageWorld } else emptyList()
        val pageExts = if (active.isNotEmpty() && webMsgOk) (if (useIso) active.filter { it.runsInPageWorld } else active) else emptyList()
        val isoBundles = ArrayList<Pair<LoadedExt, String>>(isoExts.size)
        for (ext in isoExts) {
            val js = if (ext.kind == "webext") {
                buildWebExtContentBundle(ext, worldFilter = "ISOLATED", includeApiShim = true)
            } else {
                buildSpec(ext, tab.incognito)?.let {
                    ExtMeta.buildScriptBundle(ISOLATED_BRIDGE, deleteFromWindow = false, specs = listOf(it))
                }
            }
            if (js != null) isoBundles += ext to js
        }
        val mainWorldWxJs = if (active.isNotEmpty() && webMsgOk) {
            active.filter { it.kind == "webext" }
                .mapNotNull { buildWebExtContentBundle(it, worldFilter = "MAIN", includeApiShim = false) }
        } else emptyList()
        val pageSpecs = pageExts.mapNotNull { buildSpec(it, tab.incognito) }
        val combinedPageJs = if (pageSpecs.isNotEmpty() || mainWorldWxJs.isNotEmpty()) {
            buildString {
                if (pageSpecs.isNotEmpty()) {
                    append(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = pageSpecs))
                    append('\n')
                }
                for (wxJs in mainWorldWxJs) append(wxJs).append('\n')
            }
        } else null

        for ((ext, _) in isoBundles) {
            if (ext.kind == "webext" && ext.webExt?.background != null) {
                WebExtBgHost.ensureStarted(ext)
            }
        }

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

            for ((ext, js) in isoBundles) {
                runCatching {
                    val world = WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}")
                    WebViewCompat.addWebMessageListener(w, ISOLATED_BRIDGE, ext.originRules, world, makeListener(tab.id, tab.incognito, expectedExt = ext))
                    state.isolatedWorlds[ext.row.id] = world to ISOLATED_BRIDGE
                    state.isoHandles[ext.row.id] = WebViewCompat.addJavaScriptOnEvent(w, js, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, ext.originRules, world)
                }
            }

            if (combinedPageJs != null) {
                if (pageSpecs.isNotEmpty()) {
                    WebViewCompat.addWebMessageListener(w, PAGE_BRIDGE, setOf("*"), makeListener(tab.id, tab.incognito, expectedExt = null))
                    state.pageBridgeBound = true
                }
                if (docStartSupported) {
                    runCatching {
                        state.pageHandle = WebViewCompat.addDocumentStartJavaScript(w, combinedPageJs, setOf("*"))
                    }
                } else {
                    w.evaluateJavascript(combinedPageJs, null)
                }
            }
            attached[w] = state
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

    /** Evaluate MV3 `declarativeNetRequest` static rules from enabled WebExtensions. */
    fun interceptDnr(req: WebResourceRequest, pageUrl: String?, incognito: Boolean): WebResourceResponse? {
        val rules = if (incognito) dnrRulesIncog else dnrRulesNormal
        if (rules.isEmpty()) return null
        val urlStr = req.url?.toString() ?: return null
        if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) return null
        val resType = guessDnrResourceType(req, urlStr)
        return when (val d = WebExtDnr.evaluate(rules, urlStr, pageUrl, resType)) {
            is WebExtDnr.Decision.None, is WebExtDnr.Decision.Allow -> null
            is WebExtDnr.Decision.Block -> emptyResp(204, "Blocked by Extension")
            is WebExtDnr.Decision.Redirect -> serveLocalDnrRedirect(d.extId, d.targetUrl, pageUrl, incognito)
        }
    }

    /** Evaluate DNR `upgradeScheme` / `redirect` rules for main-frame `shouldOverrideUrlLoading`. */
    fun dnrMainFrameRedirect(url: String, pageUrl: String?, incognito: Boolean): String? {
        val rules = if (incognito) dnrRulesIncog else dnrRulesNormal
        if (rules.isEmpty()) return null
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        val d = WebExtDnr.evaluate(rules, url, pageUrl, "main_frame") as? WebExtDnr.Decision.Redirect ?: return null
        val target = d.targetUrl
        return target.takeIf {
            (it.startsWith("https://", true) || it.startsWith("http://", true)) &&
                !it.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) &&
                it != url
        }
    }

    private fun serveLocalDnrRedirect(extId: String, targetUrl: String, pageUrl: String?, incognito: Boolean): WebResourceResponse? {
        val prefix = "https://$extId${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/"
        if (!targetUrl.startsWith(prefix)) return null
        val ext = byId[extId]
        if (ext == null || !ext.row.enabled || (incognito && !ext.row.incognito)) return null
        val rawRel = targetUrl.removePrefix(prefix).substringBefore('#').substringBefore('?').trimStart('/').replace('\\', '/')
        if (rawRel.isEmpty() || '\u0000' in rawRel || rawRel.split('/').any { it == ".." }) return null
        val war = ext.webExt?.webAccessible ?: return null
        if (!WebExtPkg.isWebAccessible(rawRel, pageUrl, war)) return null
        val pkgDir = File(File(extRoot, extId), "pkg").canonicalFile
        val target = File(pkgDir, rawRel).canonicalFile
        if (!target.path.startsWith(pkgDir.path + File.separator) || !target.isFile) return null
        val (mime, encoding) = mimeForPath(rawRel)
        val headers = mapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
            "Access-Control-Allow-Origin" to "*",
        )
        return runCatching {
            WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(target))
        }.getOrNull()
    }

    private fun guessDnrResourceType(req: WebResourceRequest, urlStr: String): String {
        if (req.isForMainFrame) return "main_frame"
        val accept = req.requestHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty().lowercase(Locale.US)
        val path = urlStr.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> "script"
            path.endsWith(".css") || "text/css" in accept -> "stylesheet"
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") || "image/" in accept -> "image"
            path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ttf") -> "font"
            "text/html" in accept -> "sub_frame"
            "application/json" in accept -> "xmlhttprequest"
            else -> "other"
        }
    }

    // ---------- Virtual Origin Asset Serving ----------

    /**
     * Intercept `https://<id>.ext.osiris.invalid/...` BEFORE Adblock.
     * [ownerExtId] is derived strictly from the Kotlin WebView instance (non-null ONLY for
     * extension-owned background/popup/options WebViews; always null for normal page tabs).
     */
    fun intercept(req: WebResourceRequest, incognito: Boolean, ownerExtId: String? = null): WebResourceResponse? {
        val u = req.url ?: return null
        if (!"https".equals(u.scheme, ignoreCase = true)) return null
        val host = u.host?.lowercase(Locale.US) ?: return null
        if (!host.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)) return null

        val id = host.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)
        val ext = byId[id]
        if (ext == null || !ext.row.enabled || (incognito && !ext.row.incognito)) {
            return emptyResp(404, "Not Found")
        }

        val isOwnContext = ownerExtId != null && ownerExtId == id
        val extDir = File(extRoot, id).canonicalFile
        val (baseDir, rel) = if (ext.kind == "webext" && ext.webExt != null) {
            val rawRel = (u.path ?: "").trimStart('/').replace('\\', '/')
            if (rawRel.isEmpty() || '\u0000' in rawRel || rawRel.split('/').any { it == ".." }) {
                return emptyResp(404, "Not Found")
            }
            if (!isOwnContext) {
                val hdrOrigin = req.requestHeaders["Origin"] ?: req.requestHeaders["origin"]
                    ?: req.requestHeaders["Referer"] ?: req.requestHeaders["referer"]
                if (!WebExtPkg.isWebAccessible(rawRel, hdrOrigin, ext.webExt.webAccessible)) {
                    return emptyResp(403, "Forbidden")
                }
            }
            File(extDir, "pkg").canonicalFile to rawRel
        } else {
            val safeRel = ExtMeta.safeAssetRelPath(u.path, ext.allowedAssetPaths)
                ?: return emptyResp(404, "Not Found")
            val hdrOrigin = req.requestHeaders["Origin"] ?: req.requestHeaders["origin"]
            if (hdrOrigin != null && hdrOrigin != "null") {
                val ownOrigin = "https://$host"
                if (!hdrOrigin.equals(ownOrigin, ignoreCase = true) &&
                    !ExtMeta.matchesUrl("$hdrOrigin/", ext.matches, ext.includes, ext.excludes, ext.excludeMatches)
                ) {
                    return emptyResp(403, "Forbidden")
                }
            }
            extDir to safeRel
        }

        val target = File(baseDir, rel).canonicalFile
        if (!target.path.startsWith(baseDir.path + File.separator) || !target.isFile) {
            return emptyResp(404, "Not Found")
        }
        val (mime, encoding) = mimeForPath(rel)
        val headers = LinkedHashMap<String, String>().apply {
            put("Cache-Control", "no-store")
            put("X-Content-Type-Options", "nosniff")
            if (!isOwnContext) put("Access-Control-Allow-Origin", "*")
        }
        return runCatching {
            WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(target))
        }.getOrNull() ?: emptyResp(500, "Read Error")
    }

    // ---------- WebMessageListener RPC & Push ----------

    private fun makeListener(
        tabId: Long,
        incognito: Boolean,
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
        val ownOrigin = if (expectedExt != null && expectedExt.kind == "webext") {
            "https://${expectedExt.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        } else null
        if (!ExtMeta.isRpcOriginPermitted(
                op = op, originStr = originStr, argsUrl = argsUrl,
                storedPageUrl = existingLp?.pageUrl, storedOrigin = existingLp?.sourceOrigin,
                matches = ext.matches, includes = ext.includes, excludes = ext.excludes, excludeMatches = ext.excludeMatches,
                pageUrl = envelopePageUrl, ownVirtualOrigin = ownOrigin,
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
                if (tabId == ExtMeta.BG_HOST_TAB_ID) notifyBgProxyReady()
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
                rpcIo.execute {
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
                    main.post { onOpenTabRequest?.invoke(target, active) }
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
                    main.post { onDownloadRequest?.invoke(tabId, dlUrl, dlName) }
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
                    main.post { onNotificationRequest?.invoke(title, text) }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Grant missing")

            "http.abort" -> if (hasAnyGrant(ext, "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest")) {
                val targetId = args.optLong("callId", 0L)
                if (targetId > 0L) {
                    activeXhrs["${ext.row.id}:${replyProxy.hashCode()}:$targetId"]?.let { ax ->
                        rpcIo.execute { ax.cancel() }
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

            "wx.storage.get" -> if (ext.kind == "webext") {
                val area = normalizeWxArea(args.optString("area", "local"))
                val reqKeys = args.optJSONArray("keys")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) } }
                rpcIo.execute {
                    val out = JSONObject()
                    val raw = readWxStorage(ext.row.id, area, incognito, reqKeys)
                    for ((k, vj) in raw) out.put(k, decodeJsonVal(vj) ?: JSONObject.NULL)
                    replyOk(replyProxy, callId, out)
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.storage.set" -> if (ext.kind == "webext") {
                val area = normalizeWxArea(args.optString("area", "local"))
                val items = args.optJSONObject("items") ?: JSONObject()
                rpcIo.execute {
                    val changes = JSONObject()
                    runCatching {
                        val keys = items.keys()
                        val keyList = ArrayList<String>()
                        while (keys.hasNext()) keyList += keys.next()
                        val prev = readWxStorage(ext.row.id, area, incognito, keyList)
                        val staged = LinkedHashMap<String, Pair<Any, String>>(keyList.size)
                        for (k in keyList) {
                            val newVal = items.get(k)
                            val newJson = JSONObject.wrap(newVal)?.let {
                                JSONObject().put("v", it).toString().removePrefix("{\"v\":").removeSuffix("}")
                            } ?: "null"
                            staged[k] = newVal to newJson
                        }
                        // Validate projected total size across the whole batch before persisting any key.
                        val currentAll = readWxStorage(ext.row.id, area, incognito, null).toMutableMap()
                        for ((k, pair) in staged) {
                            ExtMeta.validateInMemoryStorageQuota(currentAll, k, pair.second)
                            currentAll[k] = pair.second
                        }
                        for ((k, pair) in staged) {
                            writeWxStorage(ext.row.id, area, incognito, k, pair.second)
                            val delta = JSONObject().put("newValue", pair.first)
                            prev[k]?.let { delta.put("oldValue", decodeJsonVal(it) ?: JSONObject.NULL) }
                            changes.put(k, delta)
                        }
                    }.onFailure { err ->
                        replyErr(replyProxy, callId, err.message ?: "Storage error")
                        return@execute
                    }
                    if (changes.length() > 0) broadcastWxStorageChanged(ext, area, incognito, changes)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.storage.remove" -> if (ext.kind == "webext") {
                val area = normalizeWxArea(args.optString("area", "local"))
                val reqKeys = args.optJSONArray("keys")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) } } ?: emptyList()
                rpcIo.execute {
                    val prev = readWxStorage(ext.row.id, area, incognito, reqKeys)
                    val changes = JSONObject()
                    for (k in reqKeys) {
                        if (prev.containsKey(k)) {
                            deleteWxStorage(ext.row.id, area, incognito, k)
                            changes.put(k, JSONObject().put("oldValue", decodeJsonVal(prev.getValue(k)) ?: JSONObject.NULL))
                        }
                    }
                    if (changes.length() > 0) broadcastWxStorageChanged(ext, area, incognito, changes)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.storage.clear" -> if (ext.kind == "webext") {
                val area = normalizeWxArea(args.optString("area", "local"))
                rpcIo.execute {
                    val prev = readWxStorage(ext.row.id, area, incognito, null)
                    val changes = JSONObject()
                    for ((k, vj) in prev) {
                        deleteWxStorage(ext.row.id, area, incognito, k)
                        changes.put(k, JSONObject().put("oldValue", decodeJsonVal(vj) ?: JSONObject.NULL))
                    }
                    if (changes.length() > 0) broadcastWxStorageChanged(ext, area, incognito, changes)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.runtime.sendMessage" -> if (ext.kind == "webext") {
                val dispatch: () -> Unit = {
                    if (tabId != ExtMeta.BG_HOST_TAB_ID) WebExtBgHost.touch(ext.row.id)
                    val targets = extProxies.values.filter {
                        it.proxy !== replyProxy &&
                            ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito)
                    }.map { it.proxy }
                    if (targets.isEmpty()) {
                        replyOkAny(replyProxy, callId, null)
                    } else {
                        val msgId = "${ext.row.id}:${randomHex(12)}"
                        val pending = PendingWxMsg(ext.row.id, replyProxy, callId, targets, java.util.concurrent.atomic.AtomicInteger(targets.size))
                        wxPendingMsgs[msgId] = pending
                        val senderObj = JSONObject().put("id", ext.row.id).put("url", validEnvPage ?: existingLp?.pageUrl ?: "$originStr/")
                        if (tabId > 0) senderObj.put("tab", JSONObject().put("id", tabId).put("url", validEnvPage ?: existingLp?.pageUrl ?: ""))
                        val push = JSONObject().put("sec", ext.secret).put("push", "wx.runtime.message")
                            .put("msgId", msgId).put("sender", senderObj)
                            .put("msg", args.opt("msg") ?: JSONObject.NULL).toString()
                        main.post { targets.forEach { p -> runCatching { p.postMessage(push) } } }
                        // Safety timeout so callers never hang if a listener fails to call sendResponse
                        main.postDelayed({
                            val p = wxPendingMsgs.remove(msgId)
                            if (p != null && p.done.compareAndSet(false, true)) replyOkAny(p.senderProxy, p.callId, null)
                        }, 10_000L)
                    }
                }
                val needsWake = ext.webExt?.background != null &&
                    tabId != ExtMeta.BG_HOST_TAB_ID &&
                    extProxies.values.none { it.tabId == ExtMeta.BG_HOST_TAB_ID }
                if (needsWake) {
                    rpcIo.execute {
                        awaitBgProxy(ext)
                        dispatch()
                    }
                } else {
                    dispatch()
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.runtime.reply" -> if (ext.kind == "webext") {
                val msgId = args.optString("msgId")
                val p = if (msgId.startsWith("${ext.row.id}:")) wxPendingMsgs[msgId] else null
                if (p != null && p.extId == ext.row.id && p.targets.any { it === replyProxy } && wxPendingMsgs.remove(msgId, p) && p.done.compareAndSet(false, true)) {
                    replyOkAny(p.senderProxy, p.callId, args.opt("resp"))
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.runtime.noReply" -> if (ext.kind == "webext") {
                val msgId = args.optString("msgId")
                val p = if (msgId.startsWith("${ext.row.id}:")) wxPendingMsgs[msgId] else null
                if (p != null && p.extId == ext.row.id && p.targets.any { it === replyProxy } && p.remaining.decrementAndGet() <= 0) {
                    wxPendingMsgs.remove(msgId, p)
                    if (p.done.compareAndSet(false, true)) replyOkAny(p.senderProxy, p.callId, null)
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.port.connect" -> if (ext.kind == "webext") {
                val portId = args.optString("portId")
                val name = args.optString("name")
                if (portId.isEmpty() || portId.length > 128) {
                    replyErr(replyProxy, callId, "Invalid portId")
                } else {
                    val portKey = "${ext.row.id}:$portId"
                    val entry = WxPortEntry(extId = ext.row.id, opener = replyProxy)
                    if (wxPorts.putIfAbsent(portKey, entry) != null) {
                        replyErr(replyProxy, callId, "Port already exists")
                    } else {
                        val connectPeers: () -> Unit = {
                            if (tabId != ExtMeta.BG_HOST_TAB_ID) WebExtBgHost.touch(ext.row.id)
                            val peers = extProxies.values.filter {
                                it.proxy !== replyProxy &&
                                    ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito)
                            }.map { it.proxy }
                            entry.peers.addAll(peers)
                            entry.ready = true
                            val senderObj = JSONObject().put("id", ext.row.id).put("url", validEnvPage ?: existingLp?.pageUrl ?: "$originStr/")
                            val push = JSONObject().put("sec", ext.secret).put("push", "wx.port.connect")
                                .put("portId", portId).put("name", name).put("sender", senderObj).toString()
                            val queued = ArrayList<String>()
                            while (true) queued += entry.pendingToPeers.poll() ?: break
                            main.post {
                                peers.forEach { p -> runCatching { p.postMessage(push) } }
                                for (q in queued) peers.forEach { p -> runCatching { p.postMessage(q) } }
                            }
                            replyOk(replyProxy, callId, JSONObject().put("ok", true))
                        }
                        val needsWake = ext.webExt?.background != null &&
                            tabId != ExtMeta.BG_HOST_TAB_ID &&
                            extProxies.values.none { it.tabId == ExtMeta.BG_HOST_TAB_ID }
                        if (needsWake) {
                            rpcIo.execute {
                                awaitBgProxy(ext)
                                connectPeers()
                            }
                        } else {
                            connectPeers()
                        }
                    }
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.port.post" -> if (ext.kind == "webext") {
                val portId = args.optString("portId")
                val entry = wxPorts["${ext.row.id}:$portId"]
                val isOpener = entry != null && replyProxy === entry.opener
                val isPeer = entry != null && entry.peers.any { it === replyProxy }
                if (entry != null && entry.extId == ext.row.id && (isOpener || isPeer)) {
                    if (tabId != ExtMeta.BG_HOST_TAB_ID) WebExtBgHost.touch(ext.row.id)
                    val push = JSONObject().put("sec", ext.secret).put("push", "wx.port.message")
                        .put("portId", portId).put("msg", args.opt("msg") ?: JSONObject.NULL).toString()
                    if (isOpener && !entry.ready) {
                        entry.pendingToPeers.add(push)
                    } else {
                        val targets = if (isOpener) entry.peers.toList() else listOf(entry.opener)
                        main.post { targets.forEach { p -> runCatching { p.postMessage(push) } } }
                    }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.port.disconnect" -> if (ext.kind == "webext") {
                val portId = args.optString("portId")
                val portKey = "${ext.row.id}:$portId"
                val entry = wxPorts[portKey]
                val isOpener = entry != null && replyProxy === entry.opener
                val isPeer = entry != null && entry.peers.any { it === replyProxy }
                if (entry != null && entry.extId == ext.row.id && (isOpener || isPeer) && wxPorts.remove(portKey, entry)) {
                    val targets = if (isOpener) entry.peers.toList() else listOf(entry.opener)
                    val push = JSONObject().put("sec", ext.secret).put("push", "wx.port.disconnect")
                        .put("portId", portId).toString()
                    main.post { targets.forEach { p -> runCatching { p.postMessage(push) } } }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.http.fetch" -> if (ext.kind == "webext" && ext.webExt != null) {
                WebExtBgHost.touch(ext.row.id)
                val targetUrl = args.optString("url")
                val method = args.optString("method", "GET").uppercase(Locale.US)
                val reqHeaders = args.optJSONObject("headers")
                val bodyStr = if (args.has("body") && !args.isNull("body")) args.optString("body") else null
                val hostPerms = ext.webExt.hostPermissions
                if (hostPerms.none { ExtMeta.matchPattern(it, targetUrl) }) {
                    replyErr(replyProxy, callId, "Host permission denied: $targetUrl")
                } else {
                    rpcIo.execute {
                        runCatching {
                            executeWxFetch(targetUrl, method, reqHeaders, bodyStr, hostPerms)
                        }.onSuccess { res -> replyOk(replyProxy, callId, res) }
                            .onFailure { err -> replyErr(replyProxy, callId, err.message ?: "Fetch failed") }
                    }
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.query" -> if (ext.kind == "webext" && ext.webExt != null) {
                val activeOnly = args.optBoolean("active", false)
                val allowIncog = incognito && ext.row.incognito
                val raw = onWxTabsQuery?.invoke(activeOnly, allowIncog) ?: JSONArray()
                val filtered = JSONArray()
                for (i in 0 until raw.length()) {
                    val obj = raw.optJSONObject(i) ?: continue
                    if (obj.optBoolean("incognito", false) && !allowIncog) continue
                    val copy = JSONObject(obj.toString())
                    val tabUrl = copy.optString("url", "")
                    if (!ExtMeta.canAccessTabMetadata(tabUrl, ext.webExt.permissions, ext.webExt.hostPermissions)) {
                        copy.remove("url")
                        copy.remove("title")
                    }
                    filtered.put(copy)
                }
                replyOkAny(replyProxy, callId, filtered)
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.create" -> if (ext.kind == "webext") {
                val url = args.optString("url")
                val created = if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                    onWxTabCreate?.invoke(url)
                } else null
                replyOkAny(replyProxy, callId, created ?: JSONObject())
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.sendMessage" -> if (ext.kind == "webext") {
                val targetTabId = args.optLong("tabId", -1L)
                val targets = extProxies.values
                    .filter {
                        it.tabId == targetTabId &&
                            it.proxy !== replyProxy &&
                            ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito)
                    }
                    .map { it.proxy }
                if (targets.isEmpty()) {
                    replyOkAny(replyProxy, callId, null)
                } else {
                    val msgId = "${ext.row.id}:${randomHex(12)}"
                    val pending = PendingWxMsg(ext.row.id, replyProxy, callId, targets, java.util.concurrent.atomic.AtomicInteger(targets.size))
                    wxPendingMsgs[msgId] = pending
                    val senderObj = JSONObject().put("id", ext.row.id).put("url", "$originStr/")
                    val push = JSONObject().put("sec", ext.secret).put("push", "wx.runtime.message")
                        .put("msgId", msgId).put("sender", senderObj)
                        .put("msg", args.opt("msg") ?: JSONObject.NULL).toString()
                    main.post { targets.forEach { p -> runCatching { p.postMessage(push) } } }
                    main.postDelayed({
                        val p = wxPendingMsgs.remove(msgId)
                        if (p != null && p.done.compareAndSet(false, true)) replyOkAny(p.senderProxy, p.callId, null)
                    }, 10_000L)
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.action.setBadgeText" -> if (ext.kind == "webext") {
                wxActionBadges[ext.row.id] = args.optString("text", "").take(6)
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.action.setTitle" -> if (ext.kind == "webext") {
                wxActionTitles[ext.row.id] = args.optString("title", "").take(80)
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.compat.missing" -> if (ext.kind == "webext") {
                val api = args.optString("api", "").trim().take(64)
                if (api.isNotEmpty()) {
                    val set = runtimeMissingApis.getOrPut(ext.row.id) { LinkedHashSet() }
                    synchronized(set) { if (set.size < 20) set += api }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.compat.error" -> if (ext.kind == "webext") {
                val msg = args.optString("message", "").trim().take(140)
                if (msg.isNotEmpty()) {
                    val set = runtimeErrors.getOrPut(ext.row.id) { LinkedHashSet() }
                    synchronized(set) { if (set.size < 5) set += msg }
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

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

    private fun replyOkAny(proxy: JavaScriptReplyProxy, callId: Long, res: Any?) {
        if (callId == 0L) return
        val msg = JSONObject().put("replyId", callId).put("res", res ?: JSONObject.NULL).toString()
        main.post { runCatching { proxy.postMessage(msg) } }
    }

    private fun normalizeWxArea(area: String): String = when (area) {
        "sync", "session" -> area
        else -> "local"
    }

    private fun readWxStorage(extId: String, area: String, incognito: Boolean, keys: List<String>?): Map<String, String> {
        if (area == "session") {
            val map = wxSessionStorage[extId to incognito] ?: return emptyMap()
            return synchronized(map) {
                if (keys == null) map.toMap() else keys.mapNotNull { k -> map[k]?.let { k to it } }.toMap()
            }
        }
        val prefix = "$area:"
        val raw = if (keys == null) {
            readExtStorage(extId, incognito, null)
        } else {
            readExtStorage(extId, incognito, keys.map { "$prefix$it" })
        }
        val out = LinkedHashMap<String, String>()
        for ((k, v) in raw) {
            if (k.startsWith(prefix)) out[k.removePrefix(prefix)] = v
        }
        return out
    }

    private fun writeWxStorage(extId: String, area: String, incognito: Boolean, key: String, valueJson: String) {
        if (area == "session") {
            val map = wxSessionStorage.getOrPut(extId to incognito) { ConcurrentHashMap() }
            synchronized(map) {
                ExtMeta.validateInMemoryStorageQuota(map, key, valueJson)
                map[key] = valueJson
            }
            return
        }
        writeExtStorage(extId, incognito, "$area:$key", valueJson)
    }

    private fun deleteWxStorage(extId: String, area: String, incognito: Boolean, key: String) {
        if (area == "session") {
            wxSessionStorage[extId to incognito]?.remove(key)
            return
        }
        deleteExtStorage(extId, incognito, "$area:$key")
    }

    private fun broadcastWxStorageChanged(ext: LoadedExt, area: String, incognito: Boolean, changes: JSONObject) {
        val map = proxies[ext.row.id] ?: return
        val payload = JSONObject().put("sec", ext.secret).put("push", "wx.storage.changed")
            .put("area", area).put("changes", changes).toString()
        val targets = map.values.filter { it.incognito == incognito }.map { it.proxy }
        if (targets.isEmpty()) return
        main.post { targets.forEach { p -> runCatching { p.postMessage(payload) } } }
    }

    /** Build the `chrome.*`/`browser.*` API shim for an extension-owned page (background, popup, options). */
    fun buildExtensionPageShim(ext: LoadedExt, contextKind: String): String? {
        val m = ext.webExt ?: return null
        val pkgDir = File(File(extRoot, ext.row.id), "pkg")
        val manifestFile = File(pkgDir, "manifest.json")
        val manifestText = if (manifestFile.isFile) manifestFile.readText().trimStart('\uFEFF') else "{}"
        return WebExtShim.buildApiShim(
            bridgeName = WX_PAGE_BRIDGE,
            extId = ext.row.id,
            secret = ext.secret,
            manifestJson = manifestText,
            locales = m.locales,
            contextKind = contextKind,
            deleteFromWindow = true,
            includeFetchProxy = true,
        )
    }

    /** Create a `WebMessageListener` bound strictly to [ext] for background/popup/options WebViews. */
    fun makeExtensionPageListener(
        ext: LoadedExt,
        incognito: Boolean,
        pageTabId: Long = ExtMeta.BG_HOST_TAB_ID,
    ): WebViewCompat.WebMessageListener =
        makeListener(tabId = pageTabId, incognito = incognito, expectedExt = ext)

    private fun executeWxFetch(
        rawUrl: String,
        method: String,
        reqHeaders: JSONObject?,
        bodyData: String?,
        hostPerms: List<String>,
    ): JSONObject {
        if (!ExtMeta.isAllowedHttpMethod(method)) {
            throw SecurityException("Unsupported HTTP method: $method")
        }
        val rawHdrMap = LinkedHashMap<String, String>()
        if (reqHeaders != null) {
            val ks = reqHeaders.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                rawHdrMap[k] = reqHeaders.optString(k, "")
            }
        }
        val activeHeaders = ExtMeta.sanitizeRequestHeaders(rawHdrMap)
        var curUrl = rawUrl
        var curMethod = method
        var curBody = bodyData
        for (hop in 0..MAX_REDIRECTS) {
            if (hostPerms.none { ExtMeta.matchPattern(it, curUrl) }) {
                throw SecurityException("Host permission denied on redirect: $curUrl")
            }
            val u = URL(curUrl)
            val scheme = u.protocol.lowercase(Locale.US)
            if (scheme != "https" && scheme != "http") throw SecurityException("Blocked scheme: $scheme")
            val host = u.host ?: throw SecurityException("Missing host")
            val ips = resolveVerifiedIps(host)
            var lastIo: IOException? = null
            var redirectTarget: String? = null

            for (pinned in ips) {
                val conn = openPinnedConnection(u, pinned, 10_000, 15_000)
                var bodySent = false
                try {
                    conn.requestMethod = curMethod
                    for ((k, v) in activeHeaders) {
                        conn.setRequestProperty(k, v)
                    }
                    if (curBody != null && curMethod in setOf("POST", "PUT", "PATCH", "DELETE")) {
                        val outBytes = curBody.toByteArray(Charsets.UTF_8)
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(outBytes.size)
                        bodySent = true
                        conn.outputStream.use { it.write(outBytes) }
                    }
                    val code = conn.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Empty redirect")
                        val nextUrl = URL(u, loc).toString()
                        val (nextMethod, nextBody) = ExtMeta.redirectMethodAndBody(code, curMethod, curBody)
                        curMethod = nextMethod
                        curBody = nextBody
                        ExtMeta.stripCrossOriginHeaders(activeHeaders, rawUrl, nextUrl)
                        redirectTarget = nextUrl
                        break
                    }
                    val declared = conn.contentLengthLong
                    if (declared > MAX_XHR_BYTES) throw SecurityException("Response exceeds ${MAX_XHR_BYTES / (1024 * 1024)} MB limit")
                    val stream = if (curMethod == "HEAD") null else (runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream)
                    val bytes = readBounded(stream, MAX_XHR_BYTES)
                    val respHdrs = JSONObject()
                    for ((k, v) in conn.headerFields) {
                        if (k != null && !v.isNullOrEmpty()) respHdrs.put(k, v.joinToString(", "))
                    }
                    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    return JSONObject()
                        .put("status", code)
                        .put("statusText", conn.responseMessage ?: "")
                        .put("url", curUrl)
                        .put("headers", respHdrs)
                        .put("bodyBase64", b64)
                } catch (e: IOException) {
                    if (bodySent || curMethod !in setOf("GET", "HEAD", "OPTIONS")) throw e
                    lastIo = e
                } finally {
                    runCatching { conn.disconnect() }
                }
            }
            if (redirectTarget != null) {
                curUrl = redirectTarget
                continue
            }
            throw (lastIo ?: IOException("Connection failed for $host"))
        }
        throw IOException("Too many redirects")
    }

    private fun buildWebExtContentBundle(
        ext: LoadedExt,
        worldFilter: String,
        includeApiShim: Boolean,
    ): String? {
        val m = ext.webExt ?: return null
        val filtered = m.contentScripts.filter { it.world.equals(worldFilter, ignoreCase = true) }
        if (filtered.isEmpty()) return null
        val pkgDir = File(File(extRoot, ext.row.id), "pkg")
        val entries = filtered.mapNotNull { cs ->
            val cssBodies = cs.css.mapNotNull { rel -> File(pkgDir, rel).takeIf(File::isFile)?.readText() }
            val jsBodies = cs.js.mapNotNull { rel -> File(pkgDir, rel).takeIf(File::isFile)?.readText() }
            if (cssBodies.isEmpty() && jsBodies.isEmpty()) return@mapNotNull null
            WebExtShim.ScriptEntry(
                matches = cs.matches,
                excludeMatches = cs.excludeMatches,
                allFrames = cs.allFrames,
                runAt = cs.runAt,
                cssBodies = cssBodies,
                jsBodies = jsBodies,
            )
        }
        if (entries.isEmpty()) return null
        val manifestFile = File(pkgDir, "manifest.json")
        val manifestText = if (manifestFile.isFile) manifestFile.readText().trimStart('\uFEFF') else "{}"
        return WebExtShim.buildContentScriptBundle(
            bridgeName = ISOLATED_BRIDGE,
            extId = ext.row.id,
            secret = ext.secret,
            manifestJson = manifestText,
            locales = m.locales,
            entries = entries,
            includeApiShim = includeApiShim,
        )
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
        if (ext.kind == "webext") return null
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

        val kind = m.optString("kind", r.kind)
        val webExt = if (kind == "webext") WebExtPkg.fromManifestJson(m) else null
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
            webExt = webExt,
        )
    }

    private fun findExisting(meta: ExtMeta.ParsedMeta, sourceUrl: String?): LoadedExt? {
        if (!sourceUrl.isNullOrBlank()) {
            loadedList.firstOrNull { it.row.sourceUrl == sourceUrl }?.let { return it }
        }
        return loadedList.firstOrNull { it.row.name == meta.name && it.namespace == meta.namespace }
    }

    private fun findExistingPackage(m: WebExtPkg.Manifest, sourceUrl: String?): LoadedExt? {
        if (!m.storeId.isNullOrBlank()) {
            loadedList.firstOrNull { it.webExt?.storeId == m.storeId }?.let { return it }
        }
        if (!sourceUrl.isNullOrBlank()) {
            loadedList.firstOrNull { it.row.sourceUrl == sourceUrl }?.let { return it }
        }
        return loadedList.firstOrNull { it.kind == "webext" && it.row.name == m.name }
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

    private fun cookieManagerFor(incognito: Boolean): CookieManager? {
        if (!incognito) return runCatching { CookieManager.getInstance() }.getOrNull()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching { ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE).cookieManager }.getOrNull()
        }
        var cm: CookieManager? = null
        val latch = CountDownLatch(1)
        main.post {
            cm = runCatching { ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE).cookieManager }.getOrNull()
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
            val prompt = onConnectConfirmRequest ?: return@synchronized false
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
    ) {
        if (!ExtMeta.isAllowedHttpMethod(method)) {
            throw SecurityException("Unsupported HTTP method: $method")
        }
        val cm = if (anonymous) null else cookieManagerFor(incognito)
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
            checkOrConfirmConnect(ext, curUrl, pageUrl, incognito, activeXhr)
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
