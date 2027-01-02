package app.ember.browser.ext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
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
import java.util.concurrent.atomic.AtomicLong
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
    // Large store scripts/styles and @resource assets pass the old 2/4 MB caps.
    private const val MAX_SCRIPT_BYTES = 8 * 1024 * 1024
    private const val MAX_RESOURCE_BYTES = 16 * 1024 * 1024
    private const val MAX_XHR_BYTES = 16 * 1024 * 1024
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
    var onWxTabsQuery: ((activeOnly: Boolean, allowIncognitoTabs: Boolean) -> JSONArray)? = null
    var onWxTabCreate: ((url: String) -> JSONObject?)? = null
    /** Open an extension-owned page (options/dashboard) in the peek card. */
    var onWxOpenExtPage: ((ext: LoadedExt, path: String) -> Unit)? = null
    /** Evaluate JS in a tab's page world (scripting.executeScript / insertCSS). */
    var onWxExecuteInTab: ((tabId: Long, js: String) -> Unit)? = null
    /** chrome.tabs update/reload/remove/duplicate/move/highlight/zoom/back/forward/discard. */
    var onWxTabAction: ((action: String, tabId: Long, props: JSONObject) -> Any?)? = null
    /** chrome.tabs.captureVisibleTab: returns a data URL. */
    var onWxCaptureTab: ((tabId: Long, format: String, quality: Int) -> String?)? = null
    /** chrome.action.openPopup (path null = manifest default popup). */
    var onWxOpenActionPopup: ((ext: LoadedExt, path: String?) -> Unit)? = null
    /** chrome.sidePanel.close: close the open panel peek for this extension. */
    var onWxCloseSidePanel: ((ext: LoadedExt) -> Unit)? = null
    /** Extension page called window.close(): dismiss its peek sheet. */
    var onWxCloseExtPage: ((ext: LoadedExt) -> Unit)? = null
    /** chrome.search.query. */
    var onWxSearchQuery: ((text: String, disposition: String) -> Unit)? = null
    /** Evaluate JS in a tab and report the raw evaluateJavascript result. */
    var onWxEvalInTab: ((tabId: Long, js: String, cb: (String?) -> Unit) -> Unit)? = null
    var onAutoUpdated: ((extId: String) -> Unit)? = null
    /** chrome.action state (badge/title/popup/icon/enabled) changed: toolbar refresh. */
    var onActionStateChanged: (() -> Unit)? = null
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
        /** content | background | popup | options | offscreen | sidepanel */
        val ctx: String = "content",
    )

    private class AttachedState(val tabId: Long, val incognito: Boolean) {
        val isoHandles = HashMap<String, ScriptHandler>()
        /** Origin rules each isolated listener was bound with (dynamic register changes them). */
        val isoListenerRules = HashMap<String, Set<String>>()
        var pageHandle: ScriptHandler? = null
        var storeHandle: ScriptHandler? = null
        val isolatedWorlds = HashMap<String, Pair<JavaScriptExecutionWorld, String>>()
        var pageBridgeBound = false
        /** Extension-page shim handles bound on each ext's own origin in this tab. */
        val extPageHandles = HashMap<String, ScriptHandler>()
        val extPageBridges = ArrayList<String>()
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
        val anyListener: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        val senderCtx: String? = null,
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
    @Volatile private var dnrRulesNormal = WebExtDnr.IndexedRules(emptyList())
    @Volatile private var dnrRulesIncog = WebExtDnr.IndexedRules(emptyList())
    /** Parsed static rulesets, keyed extId|version|enabled-ids: reparsing 30k rules on
     *  every reloadFromDb would stall install/enable toggles. */
    private val dnrStaticCache = ConcurrentHashMap<String, List<WebExtDnr.Rule>>()
    /** chrome.declarativeNetRequest session rules (memory only, per extension). */
    private val dnrSessionRules = ConcurrentHashMap<String, JSONArray>()
    /** Parsed dynamic/session rules keyed by JSON hash: refreshDnrRules runs on
     *  every updateDynamicRules call and re-parsing was pure waste. */
    private val dnrDynamicCache = ConcurrentHashMap<String, Pair<Int, List<WebExtDnr.Rule>>>()
    /** Recent DNR matches for getMatchedRules: extId -> JSON entries, newest last. */
    private val dnrMatched = ConcurrentHashMap<String, MutableList<JSONObject>>()
    private val bgStartupFired = ConcurrentHashMap.newKeySet<String>()
    /** Pushes queued for a sleeping background, delivered in order on its next hello. */
    private val bgWakeQueue = ConcurrentHashMap<String, ArrayDeque<String>>()
    /** Push names the background last reported listeners for (persisted in wx-state
     *  "wakeEvents"); absent = never reported, so wake on anything (Chrome wakes a
     *  service worker only for events it listens to — without this every tab event
     *  would keep every background awake). */
    private val wakeInterests = ConcurrentHashMap<String, Set<String>>()
    /** Extensions with an onInstalled delivery in flight (not yet written to wx-state). */
    private val wxInstalledPending = ConcurrentHashMap.newKeySet<String>()
    private val wxStateLock = Any()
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
    // Extra chrome.* registries (memory; contextMenus/alarms/action persist via wx-state where noted).
    private val wxDownloads = ConcurrentHashMap<Long, JSONObject>()
    private val wxDownloadSeq = AtomicLong(0)
    private val wxNotifications = ConcurrentHashMap<String, ConcurrentHashMap<String, JSONObject>>()
    private val wxActionState = ConcurrentHashMap<String, JSONObject>()
    private val wxAlarmRunnables = ConcurrentHashMap<String, Runnable>()
    private val wxAlarmTimes = ConcurrentHashMap<String, Long>()
    private val wxWebRequestRegs = ConcurrentHashMap<String, ConcurrentHashMap<String, JSONArray>>()
    /** Blocking-webRequest circuit breaker: extId -> (consecutive timeouts, skip-until ms). */
    private val wxWrTimeouts = ConcurrentHashMap<String, Pair<Int, Long>>()
    /** DNR action-count badge (setExtensionActionOptions): extId -> enabled,
     *  and per-tab match counts. uBO Lite never calls setBadgeText; without
     *  this its badge is always empty and blocking looks dead. */
    private val dnrBadgeEnabled = ConcurrentHashMap.newKeySet<String>()
    private val dnrBadgeCounts = ConcurrentHashMap<Pair<String, Long>, Int>()
    /** Last time interceptWebRequest waited for a booting background's
     *  listener registration (per extension), so the wait is once per window. */
    private val wxWrWaitedAt = ConcurrentHashMap<String, Long>()
    /** Backgrounds that have answered a blocking webRequest stage at least
     *  once in this host instance. Host-entry existence is NOT readiness:
     *  the entry is created before the page even loads, and uBO's listener
     *  stays suspended (pending Promise) until its whole boot sequence —
     *  storage + filter compile, seconds on a phone — finishes. Until the
     *  first real reply the background is booting: long deadline, and its
     *  timeouts must never trip the circuit breaker. Cleared whenever the
     *  host stops/crashes/sleeps (removeBgProxy). */
    private val wxWrReady = ConcurrentHashMap.newKeySet<String>()
    /** Last self-heal restart of a host that never said hello (per extension). */
    private val wxBgRestartedAt = ConcurrentHashMap<String, Long>()
    private val wxContextMenuCache = ConcurrentHashMap<String, JSONArray>()
    private val wxRequestSeq = AtomicLong(0)
    /** DNR allowAllRequests winners: "tabId|pageHost" -> skip built-in adblock for subresources. */
    private val dnrSessionAllow = ConcurrentHashMap.newKeySet<String>()
    private class PendingScripting {
        val latch = CountDownLatch(1)
        @Volatile var result: Any? = null
        @Volatile var error: String? = null
    }
    private val wxScriptingPending = ConcurrentHashMap<String, PendingScripting>()
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private val ttsPending = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Breadcrumb into the extension detail sheet's Runtime errors list. */
    fun recordRuntimeError(extId: String, msg: String) {
        val clean = msg.trim().take(140)
        if (clean.isEmpty()) return
        val set = runtimeErrors.getOrPut(extId) { LinkedHashSet() }
        synchronized(set) { if (set.size < 8) set += clean }
    }

    fun runtimeReport(extId: String): Pair<List<String>, List<String>> {
        val apis = runtimeMissingApis[extId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        val errs = runtimeErrors[extId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        return apis to errs
    }

    /** Per-tab action state wins over the global slot (Chrome action semantics). */
    private fun actionSlotValue(extId: String, tabId: Long, kind: String): String? {
        val state = wxActionState[extId] ?: return null
        // A per-tab slot that explicitly set the value (even to "") wins.
        if (tabId > 0L) state.optJSONObject(tabId.toString())
            ?.takeIf { it.has(kind) }?.let { return it.optString(kind) }
        return state.optJSONObject("global")?.takeIf { it.has(kind) }?.optString(kind)
    }

    fun actionBadge(extId: String, tabId: Long = -1L): String {
        val explicit = actionSlotValue(extId, tabId, "badgeText")
            ?: wxActionBadges[extId].orEmpty()
        if (explicit.isNotEmpty() || extId !in dnrBadgeEnabled) return explicit
        val count = if (tabId > 0L) dnrBadgeCounts[extId to tabId] ?: 0
            else dnrBadgeCounts.entries.filter { it.key.first == extId }.sumOf { it.value }
        return if (count > 0) count.toString() else ""
    }

    fun actionTitle(extId: String, fallback: String, tabId: Long = -1L): String =
        actionSlotValue(extId, tabId, "title")?.takeIf(String::isNotBlank)
            ?: wxActionTitles[extId]?.takeIf(String::isNotBlank) ?: fallback

    /** chrome.action enable/disable state (per-tab wins); default enabled. */
    fun actionEnabled(extId: String, tabId: Long = -1L): Boolean =
        actionSlotValue(extId, tabId, "enabled")?.let { it != "false" } ?: true

    /** Badge background colour set via setBadgeBackgroundColor; 0 = default. */
    fun actionBadgeColor(extId: String, tabId: Long = -1L): Int {
        val raw = actionSlotValue(extId, tabId, "badgeBackgroundColor")
            ?: actionSlotValue(extId, tabId, "badgeColor") ?: return 0
        val nums = Regex("-?\\d+").findAll(raw).map { it.value.toIntOrNull() ?: 0 }.toList()
        if (nums.size < 3) return 0
        val a = if (nums.size > 3) nums[3].coerceIn(0, 255) else 255
        if (a == 0) return 0
        return android.graphics.Color.argb(a, nums[0].coerceIn(0, 255), nums[1].coerceIn(0, 255), nums[2].coerceIn(0, 255))
    }

    private val actionIconCache = ConcurrentHashMap<String, android.graphics.Bitmap>()
    // id|path -> bitmap, checked before any file stat: the badge refresh
    // asks for the icon every 200ms while a feed loads, and canonicalFile
    // + lastModified + length on the main thread each time was pure waste
    // for an icon that only changes on update (reload clears this).
    private val actionIconFast = ConcurrentHashMap<String, android.graphics.Bitmap>()

    /** Toolbar icon bitmap from the package (setIcon path wins, else manifest
     *  action/default icon). Null when missing/undecodable (e.g. SVG): the
     *  caller draws the generic extension glyph instead. */
    fun actionIconBitmap(ext: LoadedExt, tabId: Long = -1L): android.graphics.Bitmap? {
        val rel = actionSlotValue(ext.row.id, tabId, "icon")?.takeIf { it.isNotBlank() && !it.startsWith("{") }
            ?: ext.webExt?.action?.defaultIcon ?: ext.webExt?.iconPath ?: return null
        val clean = rel.substringBefore('#').substringBefore('?').trimStart('/').replace('\\', '/')
        if (clean.isEmpty() || clean.split('/').any { it == ".." }) return null
        actionIconFast[ext.row.id + "|" + clean]?.let { return it }
        val pkgDir = runCatching { File(File(extRoot, ext.row.id), "pkg").canonicalFile }.getOrNull() ?: return null
        val f = runCatching { File(pkgDir, clean).canonicalFile }.getOrNull() ?: return null
        if (!f.path.startsWith(pkgDir.path + File.separator) || !f.isFile) return null
        val key = ext.row.id + "|" + clean + "|" + f.lastModified() + "|" + f.length()
        actionIconCache[key]?.let { return it }
        val bmp = runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 96 && bounds.outHeight / (sample * 2) >= 96) sample *= 2
            android.graphics.BitmapFactory.decodeFile(f.path,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() ?: return null
        if (actionIconCache.size > 32) { actionIconCache.clear(); actionIconFast.clear() }
        actionIconCache[key] = bmp
        actionIconFast[ext.row.id + "|" + clean] = bmp
        return bmp
    }

    /** Effective action popup path (per-tab setPopup wins; "" = no popup). */
    fun actionPopup(ext: LoadedExt, tabId: Long = -1L): String? =
        (actionSlotValue(ext.row.id, tabId, "popup") ?: ext.webExt?.action?.defaultPopup)
            ?.takeIf(String::isNotBlank)

    /** Effective side panel path (setOptions path wins over manifest). */
    fun sidePanelPath(ext: LoadedExt): String? =
        readWxState(ext.row.id).optJSONObject("sidePanel")
            ?.optJSONObject("options")?.optString("path")?.takeIf(String::isNotBlank)
            ?: ext.webExt?.sidePanelPath?.takeIf(String::isNotBlank)

    fun openPanelOnActionClick(ext: LoadedExt): Boolean =
        readWxState(ext.row.id).optJSONObject("sidePanel")
            ?.optJSONObject("behavior")?.optBoolean("openPanelOnActionClick", false) == true

    /** sidePanel.onOpened/onClosed push to the extension's own contexts. */
    fun notifySidePanel(ext: LoadedExt, opened: Boolean, path: String?) {
        pushToExtContexts(
            ext, JSONObject()
                .put("push", if (opened) "wx.sidePanel.opened" else "wx.sidePanel.closed")
                .put("info", JSONObject().put("path", path ?: "").put("windowId", 1)),
        )
    }
    private val compilingStylus = ConcurrentHashMap.newKeySet<String>()
    /** Built content bundles: attach() runs on the main thread per tab and on
     *  every scripting register refresh; rebuilding shim+script files from
     *  disk each time froze the UI with uBO Lite-scale script sets. Key
     *  includes the registered-scripts hash, so re-registering rebuilds. */
    private val bundleCache = ConcurrentHashMap<String, String>()
    /** Matches of dynamically registered content scripts, for RPC origin checks. */
    private val registeredMatchCache = ConcurrentHashMap<String, List<String>>()

    fun init(c: Context) {
        if (::appCtx.isInitialized) return
        appCtx = c.applicationContext
        WebExtBgHost.init(appCtx)
        extRoot = File(appCtx.filesDir, "extensions").apply { mkdirs() }
        extRoot.listFiles()?.forEach { f ->
            if (f.name.startsWith(".tmp_") || f.name.startsWith(".old_") || f.name.startsWith(".pkg_")) f.deleteRecursively()
        }
        // Registered scripts with persistAcrossSessions=false live for one process only.
        runCatching {
            for (row in Db.extensions()) {
                updateWxState(row.id) { st ->
                    val cur = st.optJSONArray("registeredScripts") ?: return@updateWxState
                    val kept = JSONArray()
                    for (i in 0 until cur.length()) {
                        val sc = cur.optJSONObject(i) ?: continue
                        if (!sc.optBoolean("persistAcrossSessions", true)) continue
                        kept.put(sc)
                    }
                    st.put("registeredScripts", kept)
                }
            }
        }
        Prefs.migrateExtensionsMaster(Db.extensions().isNotEmpty())
        reloadFromDb()
        checkAutoUpdates()
    }

    /** Outcome of one update check; the caller decides silent vs shown. */
    sealed interface UpdateCheck {
        /** Source has nothing newer than [version] (the installed one). */
        data class UpToDate(val version: String) : UpdateCheck
        /** Newer package staged; commit or discard the preview. */
        data class PackageAvailable(val preview: PackageInstallPreview, val version: String) : UpdateCheck
        /** Newer script/style prepared; commit it or drop it. */
        data class ScriptAvailable(val preview: InstallPreview, val version: String) : UpdateCheck
        /** No source URL was recorded at install time. */
        object NoSource : UpdateCheck
        /** Network/source/identity failure — never reported as "latest". */
        data class Failed(val message: String) : UpdateCheck
    }

    /**
     * Numeric-aware version order: "1.10" > "1.9", "2026.1218.1630" works,
     * missing segments count as 0, non-numeric segments compare as text.
     * Plain string compare called 1.9 newer than 1.10 and let a downgrade
     * install silently because the old check was only `!=`.
     */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().trimStart('v', 'V')
            .split('.', '-', '_', '+').filter { it.isNotEmpty() }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { "0" }; val y = pb.getOrElse(i) { "0" }
            val xn = x.toLongOrNull(); val yn = y.toLongOrNull()
            val c = if (xn != null && yn != null) xn.compareTo(yn)
                else x.compareTo(y, ignoreCase = true)
            if (c != 0) return c
        }
        return 0
    }

    private const val AUTO_UPDATE_INTERVAL_MS = 6L * 60 * 60 * 1000

    /**
     * Silent auto-update: only running extensions with the toggle on, at
     * most once per [AUTO_UPDATE_INTERVAL_MS] each (stamp in wx-state, so
     * a failing source cannot download-storm every app start). One
     * extension failing never stops the rest. Manual "Check for update"
     * ignores the throttle.
     */
    private fun checkAutoUpdates() {
        val now = System.currentTimeMillis()
        val due = loadedList.filter {
            running(it) && !it.row.sourceUrl.isNullOrBlank() && autoUpdateOn(it) &&
                now - readWxState(it.row.id).optLong("lastUpdateCheck", 0L) >= AUTO_UPDATE_INTERVAL_MS
        }
        if (due.isEmpty()) return
        rpcIo.execute {
            for (ext in due) {
                runCatching {
                    // Re-check at run time: master/enabled/toggle may have
                    // flipped while earlier extensions were downloading.
                    val live = byId[ext.row.id] ?: return@runCatching
                    if (!running(live) || !autoUpdateOn(live)) return@runCatching
                    updateWxState(live.row.id) { it.put("lastUpdateCheck", System.currentTimeMillis()) }
                    when (val r = checkForUpdate(live)) {
                        is UpdateCheck.PackageAvailable -> {
                            commitPackageInstall(r.preview, incognito = live.row.incognito)
                            main.post { onAutoUpdated?.invoke(live.row.id) }
                        }
                        is UpdateCheck.ScriptAvailable -> {
                            commitInstall(r.preview, incognito = live.row.incognito)
                            main.post { onAutoUpdated?.invoke(live.row.id) }
                        }
                        else -> Unit // up to date / no source / failed: stay silent
                    }
                }
            }
        }
    }

    /**
     * Blocking update check against the recorded source. Downloads the
     * package only when a cheap probe cannot rule an update out (AMO API
     * version, script metadata), never accepts a downgrade, and refuses a
     * package whose identity is a different extension. Call off main.
     */
    fun checkForUpdate(ext: LoadedExt): UpdateCheck {
        val source = ext.row.sourceUrl?.takeIf { it.isNotBlank() } ?: return UpdateCheck.NoSource
        return try {
            if (ext.kind == "webext" || WebExtPkg.isPackageName(source)) {
                checkPackageUpdate(ext, source)
            } else {
                checkScriptUpdate(ext, source)
            }
        } catch (t: Throwable) {
            UpdateCheck.Failed(t.message ?: "Update check failed")
        }
    }

    private fun checkPackageUpdate(ext: LoadedExt, source: String): UpdateCheck {
        var url = source
        val storeId = ext.webExt?.storeId.orEmpty()
        if (storeId.startsWith("amo:")) {
            // AMO installs remember one versioned .xpi URL forever; the API
            // by guid gives the current version AND file, so an up-to-date
            // extension costs one small JSON fetch, not the whole package.
            val guid = storeId.removePrefix("amo:")
            if (guid.isNotBlank()) {
                val api = "https://addons.mozilla.org/api/v5/addons/addon/" +
                    java.net.URLEncoder.encode(guid, "UTF-8") + "/"
                val json = fetchVerifiedHttps(api, 2 * 1024 * 1024, null).toString(Charsets.UTF_8)
                val root = WebExtPkg.MiniJson.parse(json) as? Map<*, *>
                val current = root?.get("current_version") as? Map<*, *>
                val remoteVersion = (current?.get("version") as? String).orEmpty()
                val fileUrl = ((current?.get("file") as? Map<*, *>)?.get("url") as? String)
                    ?.takeIf { it.startsWith("https://", true) }
                if (remoteVersion.isNotBlank() &&
                    compareVersions(remoteVersion, ext.row.version) <= 0) {
                    return UpdateCheck.UpToDate(ext.row.version)
                }
                if (fileUrl != null) url = fileUrl
            }
        }
        // No storeId stamp: stamping ours onto whatever the source serves
        // made any package "match" and overwrite this extension silently.
        val prev = preparePackageInstall(fetchPackageBytes(url), sourceUrl = source, storeId = null)
        val acc = prev.result as? WebExtPkg.ParseResult.Accepted
            ?: run {
                discardPackagePreview(prev)
                return UpdateCheck.Failed("The source no longer serves a compatible package")
            }
        val m = acc.manifest
        val identityClash = (!m.identityId.isNullOrBlank() && !ext.webExt?.identityId.isNullOrBlank() &&
            m.identityId != ext.webExt?.identityId) ||
            (prev.existingId != null && prev.existingId != ext.row.id)
        if (identityClash) {
            discardPackagePreview(prev)
            return UpdateCheck.Failed("The source now serves a different extension; nothing was changed")
        }
        if (m.version.isBlank() || compareVersions(m.version, ext.row.version) <= 0) {
            discardPackagePreview(prev)
            return UpdateCheck.UpToDate(ext.row.version)
        }
        // Target this row even when identity matching found nothing (old
        // installs without identityId): config/wx-state carry via commit.
        return UpdateCheck.PackageAvailable(prev.copy(existingId = ext.row.id), m.version)
    }

    private fun checkScriptUpdate(ext: LoadedExt, source: String): UpdateCheck {
        val (text, isStyle) = fetchInstallText(source)
        // Metadata first: @require/@resource downloads in prepareInstall
        // only happen when the script itself is actually newer.
        val meta = ExtMeta.parse(text, fallbackName = ext.row.name, isStyleHint = isStyle)
        if (meta.kind != ext.kind ||
            (meta.name != ext.row.name && meta.namespace != ext.namespace)) {
            return UpdateCheck.Failed("The source now serves a different script; nothing was changed")
        }
        if (meta.version.isBlank() || compareVersions(meta.version, ext.row.version) <= 0) {
            return UpdateCheck.UpToDate(ext.row.version)
        }
        val prev = prepareInstall(text, source, isStyle)
        if (prev.existingId != null && prev.existingId != ext.row.id) {
            return UpdateCheck.Failed("The source now serves a different script; nothing was changed")
        }
        return UpdateCheck.ScriptAvailable(prev.copy(existingId = ext.row.id), meta.version)
    }

    fun isIsolatedWorldSupported(): Boolean =
        !forcePageWorldFallback &&
            WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    fun list(): List<LoadedExt> = loadedList

    fun byIdSnapshot(id: String): LoadedExt? = byId[id]

    /** Actually running: its own Enabled switch AND the master "Enable extensions"
     *  switch. Every runtime path checks this, never row.enabled alone — the master
     *  switch used to only show/hide the store while extensions kept running. */
    fun running(ext: LoadedExt): Boolean = Prefs.extensionsEnabled && ext.row.enabled

    fun reloadFromDb() = synchronized(reloadLock) {
        val rows = Db.extensions()
        val list = ArrayList<LoadedExt>(rows.size)
        val idMap = HashMap<String, LoadedExt>(rows.size)
        val secMap = HashMap<String, LoadedExt>(rows.size)
        for (r in rows) {
            val sec = processSecrets.getOrPut(r.id) { randomHex(16) }
            // One malformed row must never crash-loop the whole app at start.
            val ext = runCatching { parseRow(r, sec) }.getOrNull() ?: continue // unknown kind: ignored, never deleted (official)
            list += ext
            idMap[r.id] = ext
            secMap[sec] = ext
        }
        configCache.clear()
        actionIconFast.clear() // an update may ship a new icon at the same path
        byId = idMap
        bySecret = secMap
        loadedList = list
        refreshDnrRules()
        WebExtBgHost.syncEnabled(list)
        for (ext in list) {
            if (running(ext) && ext.kind == "webext") {
                if (ext.webExt?.background != null) WebExtBgHost.ensureStarted(ext)
                rescheduleAlarms(ext)
            } else {
                // Disabled: no alarm may wake it; background sync above stops the host.
                wxAlarmRunnables.keys.filter { it.startsWith("${ext.row.id}|") }.forEach { k ->
                    wxAlarmRunnables.remove(k)?.let { main.removeCallbacks(it) }
                    // Times must go too: a stale time made rescheduleAlarms
                    // skip re-arming after disable -> enable (alarm died).
                    wxAlarmTimes.remove(k)
                }
            }
        }
    }

    // ---------- WebExtension runtime state (DNR, grants, registered scripts) ----------

    /** Per-extension persisted runtime state beside pkg/: dynamic DNR rules, enabled-ruleset
     *  overrides, granted optional permissions, dynamically registered content scripts,
     *  and the version onInstalled last fired for. */
    private fun wxStateFile(extId: String) = File(File(extRoot, extId), "wx-state.json")

    private fun readWxState(extId: String): JSONObject = synchronized(wxStateLock) {
        runCatching { JSONObject(wxStateFile(extId).readText()) }.getOrElse { JSONObject() }
    }

    private fun updateWxState(extId: String, mutate: (JSONObject) -> Unit): JSONObject =
        synchronized(wxStateLock) {
            val st = runCatching { JSONObject(wxStateFile(extId).readText()) }.getOrElse { JSONObject() }
            mutate(st)
            runCatching {
                val f = wxStateFile(extId)
                f.parentFile?.mkdirs()
                f.writeText(st.toString())
            }
            st
        }

    private fun dnrEnabledIds(ext: LoadedExt): List<String> {
        val overrides = readWxState(ext.row.id).optJSONObject("dnrEnabled")
        return ext.webExt?.dnrRulesets.orEmpty()
            .filter { rs -> overrides?.optBoolean(rs.id, rs.enabled) ?: rs.enabled }
            .map { it.id }
    }

    /** updateStaticRules disabled ids per ruleset, persisted in wx-state. */
    private fun dnrDisabledIds(ext: LoadedExt): Map<String, Set<Int>> {
        val obj = readWxState(ext.row.id).optJSONObject("dnrDisabled") ?: return emptyMap()
        val out = HashMap<String, Set<Int>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val rsId = keys.next()
            val arr = obj.optJSONArray(rsId) ?: continue
            out[rsId] = (0 until arr.length()).map { arr.optInt(it) }.filter { it > 0 }.toSet()
        }
        return out
    }

    private fun dnrStaticRules(ext: LoadedExt): List<WebExtDnr.Rule> {
        val rs = ext.webExt?.dnrRulesets.orEmpty()
        if (rs.isEmpty()) return emptyList()
        val enabled = dnrEnabledIds(ext).toSet()
        val disabled = dnrDisabledIds(ext)
        val key = ext.row.id + "|" + ext.row.version + "|" + enabled.sorted().joinToString(",") +
            "|" + disabled.entries.sortedBy { it.key }
                .joinToString(";") { e -> e.key + ":" + e.value.sorted().joinToString(",") }
        dnrStaticCache.keys.removeIf { it.startsWith(ext.row.id + "|") && it != key }
        return dnrStaticCache.getOrPut(key) {
            WebExtDnr.loadRulesForExtension(
                ext.row.id, File(File(extRoot, ext.row.id), "pkg"),
                rs.map { it.copy(enabled = it.id in enabled) },
            ).filter { r -> r.id !in disabled[r.rulesetId].orEmpty() }
        }
    }

    private fun dnrDynamicRules(ext: LoadedExt): JSONArray =
        readWxState(ext.row.id).optJSONArray("dnrDynamic") ?: JSONArray()

    private val dnrRefreshExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "dnr-refresh").apply { isDaemon = true }
    }
    private val dnrRefreshPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dnrRefreshAgain = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Rebuild the live DNR index off the main thread, coalesced: parsing
     *  uBO Lite-scale rulesets (60k rules + regex compile) on the UI thread
     *  at app start / toggle froze or crashed the app. Until the first build
     *  lands, requests simply see no DNR rules (built-in adblock still runs). */
    fun refreshDnrRules() {
        if (!dnrRefreshPending.compareAndSet(false, true)) {
            dnrRefreshAgain.set(true)
            return
        }
        dnrRefreshExec.execute {
            try {
                do {
                    dnrRefreshAgain.set(false)
                    runCatching { refreshDnrRulesNow() }.onFailure { err ->
                        // Silent index failure = DNR blocking dead with no clue.
                        loadedList.filter { it.kind == "webext" }.forEach {
                            recordRuntimeError(it.row.id,
                                "DNR rules failed to load: " + (err.message ?: "error"))
                        }
                        runCatching { Thread.sleep(500L); refreshDnrRulesNow() }
                    }
                } while (dnrRefreshAgain.get())
            } finally {
                dnrRefreshPending.set(false)
                if (dnrRefreshAgain.get()) refreshDnrRules()
            }
        }
    }

    private fun refreshDnrRulesNow() {
        val normal = ArrayList<WebExtDnr.Rule>()
        val incog = ArrayList<WebExtDnr.Rule>()
        for (ext in loadedList) {
            if (!running(ext) || ext.kind != "webext") continue
            // Revoked DNR permission (either spelling) removes its rules entirely.
            // "click" site access stays in the index: evaluate() site-checks per host,
            // so rules apply only after the user taps the extension on that host.
            if (isPermRevoked(ext, "declarativeNetRequest") ||
                isPermRevoked(ext, "declarativeNetRequestWithHostAccess")) continue
            val rules = ArrayList<WebExtDnr.Rule>()
            rules += dnrStaticRules(ext)
            rules += parsedDnrJson(ext.row.id, dnrDynamicRules(ext), 30_000, "_dynamic")
            dnrSessionRules[ext.row.id]?.let {
                rules += parsedDnrJson(ext.row.id, it, 5_000, "_session")
            }
            normal += rules
            if (ext.row.incognito) incog += rules
        }
        dnrRulesNormal = WebExtDnr.IndexedRules(normal)
        dnrRulesIncog = WebExtDnr.IndexedRules(incog)
    }

    private fun parsedDnrJson(extId: String, arr: JSONArray, max: Int, rulesetId: String): List<WebExtDnr.Rule> {
        if (arr.length() == 0) return emptyList()
        val text = arr.toString()
        val key = "$extId|$rulesetId"
        val hash = text.hashCode()
        dnrDynamicCache[key]?.let { if (it.first == hash) return it.second }
        val parsed = WebExtDnr.parseRulesJson(extId, text, max, rulesetId)
        dnrDynamicCache[key] = hash to parsed
        return parsed
    }

    private fun recordDnrMatch(extId: String, ruleId: Int, rulesetId: String, tabId: Long) {
        val ext = byId[extId] ?: return
        if (tabId > 0L) {
            dnrBadgeCounts.merge(extId to tabId, 1, Int::plus)
            // The pinned badge count only refreshed on the next action-state
            // change; the host coalesces this, so it stays cheap per match.
            if (extId in dnrBadgeEnabled) onActionStateChanged?.invoke()
        }
        val perms = ext.webExt?.permissions.orEmpty()
        if ("declarativeNetRequestFeedback" !in perms) return
        // onRuleMatchedDebug: only delivered/woken for a known listener
        // (pushToExtContexts interest gate), never a per-request wake storm.
        if (wakeInterests[extId]?.contains("wx.dnr.matched") == true ||
            proxies[extId]?.values?.any { it.tabId < 0L } == true
        ) {
            pushToExtContexts(
                ext, JSONObject().put("push", "wx.dnr.matched")
                    .put("info", JSONObject()
                        .put("rule", JSONObject().put("ruleId", ruleId).put("rulesetId", rulesetId))
                        .put("request", JSONObject().put("tabId", tabId))),
            )
        }
        val list = dnrMatched.getOrPut(extId) { java.util.Collections.synchronizedList(ArrayList()) }
        synchronized(list) {
            list += JSONObject()
                .put("rule", JSONObject().put("ruleId", ruleId).put("rulesetId", rulesetId))
                .put("tabId", tabId)
                .put("timeStamp", System.currentTimeMillis())
            while (list.size > 200) list.removeAt(0)
        }
    }

    private fun grantedPerms(ext: LoadedExt): Pair<List<String>, List<String>> {
        val st = readWxState(ext.row.id)
        fun arr(k: String) = st.optJSONArray(k)?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
        }.orEmpty()
        return arr("grantedPerms") to arr("grantedOrigins")
    }

    private fun registeredScripts(ext: LoadedExt): JSONArray {
        val arr = readWxState(ext.row.id).optJSONArray("registeredScripts") ?: JSONArray()
        registeredMatchCache[ext.row.id] = (0 until arr.length()).flatMap { i ->
            arr.optJSONObject(i)?.optJSONArray("matches")?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
            }.orEmpty()
        }.distinct()
        return arr
    }

    private fun registeredMatches(ext: LoadedExt): List<String> =
        registeredMatchCache[ext.row.id] ?: run { registeredScripts(ext); registeredMatchCache[ext.row.id].orEmpty() }

    // ---------- user configuration (settings UI; persisted in wx-state "config") ----------

    /** Chrome-style per-extension configuration the user controls from the details sheet. */
    data class ExtConfig(
        /** "all" = every site the extension matches, "specific" = only [siteHosts], "click" = only when tapped. */
        val siteAccess: String = "all",
        val siteHosts: List<String> = emptyList(),
        val deniedHosts: List<String> = emptyList(),
        val pinned: Boolean = false,
        val revokedPerms: List<String> = emptyList(),
        val revokedOrigins: List<String> = emptyList(),
        val autoUpdate: Boolean = true,
    )

    private val configCache = ConcurrentHashMap<String, ExtConfig>()
    /** Hosts granted for this session by tapping a "click" site-access extension. */
    private val clickGrants = ConcurrentHashMap.newKeySet<String>()

    /** Tapping the extension grants it the current host for this session (click mode). */
    fun grantClickAccess(ext: LoadedExt, host: String?) {
        if (host.isNullOrBlank() || config(ext.row.id).siteAccess != "click") return
        if (clickGrants.add(ext.row.id + "|" + host.lowercase(Locale.US))) {
            bundleCache.keys.removeIf { it.startsWith(ext.row.id + "|") }
            refreshDnrRules()
            scheduleDocStartRefresh(ext.row.id, false)
            scheduleDocStartRefresh(ext.row.id, true)
        }
    }

    fun config(extId: String): ExtConfig = configCache.getOrPut(extId) {
        // Scripts/styles default auto-update OFF (official had none); only
        // WebExtensions default on. Kind comes from the loaded row, and the
        // cache is cleared on every reload before any of this is read.
        val autoDefault = byId[extId]?.kind == "webext"
        val c = readWxState(extId).optJSONObject("config")
            ?: return@getOrPut ExtConfig(autoUpdate = autoDefault)
        fun arr(k: String) = c.optJSONArray(k)?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
        }.orEmpty()
        ExtConfig(
            siteAccess = c.optString("siteAccess", "all").takeIf { it in setOf("all", "specific", "click") } ?: "all",
            siteHosts = arr("siteHosts"), deniedHosts = arr("deniedHosts"),
            pinned = c.optBoolean("pinned", false),
            revokedPerms = arr("revokedPerms"), revokedOrigins = arr("revokedOrigins"),
            autoUpdate = c.optBoolean("autoUpdate", autoDefault),
        )
    }

    /**
     * Auto-update on/off as the user actually chose it. Official had no
     * userscript auto-update, so for scripts/styles it is OFF unless the
     * toggle was explicitly turned on (stored key present). WebExtensions
     * keep the default-on behaviour.
     */
    fun autoUpdateOn(ext: LoadedExt): Boolean {
        if (ext.kind == "webext") return config(ext.row.id).autoUpdate
        val c = readWxState(ext.row.id).optJSONObject("config") ?: return false
        return c.has("autoUpdate") && c.optBoolean("autoUpdate", false)
    }

    fun saveConfig(extId: String, cfg: ExtConfig) {
        val prevPinned = config(extId).pinned
        configCache[extId] = cfg
        updateWxState(extId) { st ->
            st.put("config", JSONObject()
                .put("siteAccess", cfg.siteAccess)
                .put("siteHosts", JSONArray(cfg.siteHosts))
                .put("deniedHosts", JSONArray(cfg.deniedHosts))
                .put("pinned", cfg.pinned)
                .put("revokedPerms", JSONArray(cfg.revokedPerms))
                .put("revokedOrigins", JSONArray(cfg.revokedOrigins))
                .put("autoUpdate", cfg.autoUpdate))
        }
        bundleCache.keys.removeIf { it.startsWith("$extId|") }
        refreshDnrRules()
        if (prevPinned != cfg.pinned) {
            byId[extId]?.takeIf { it.kind == "webext" }?.let { ext ->
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.action.userSettingsChanged")
                        .put("settings", JSONObject().put("isOnToolbar", cfg.pinned)),
                )
            }
        }
    }

    private fun hostIn(host: String, list: List<String>): Boolean =
        list.any { h -> val d = h.lowercase(Locale.US).removePrefix("*."); host == d || host.endsWith(".$d") }

    /** True when the user's site-access setting lets [ext] run on [host] (null host = extension page). */
    fun siteAllowed(ext: LoadedExt, host: String?): Boolean {
        if (host.isNullOrBlank()) return true
        val cfg = config(ext.row.id)
        if (hostIn(host, cfg.deniedHosts)) return false
        return when (cfg.siteAccess) {
            "specific" -> hostIn(host, cfg.siteHosts)
            // "On click" can never fire for a userscript/userstyle (no popup
            // tap grants it), so a stored click mode means Specific there.
            "click" -> if (ext.kind == "webext")
                clickGrants.any { it.startsWith(ext.row.id + "|") && hostIn(host, listOf(it.substringAfter('|'))) }
            else hostIn(host, cfg.siteHosts)
            else -> true
        }
    }

    /** JS guard prefixed to content bundles so site-access is honoured per page, not per tab. */
    private fun siteGuardJs(ext: LoadedExt): String {
        val cfg = config(ext.row.id)
        if (cfg.siteAccess == "all" && cfg.deniedHosts.isEmpty()) return ""
        val granted = clickGrants.filter { it.startsWith(ext.row.id + "|") }.map { it.substringAfter('|') }
        val only = if (cfg.siteAccess == "click" && ext.kind == "webext") granted else cfg.siteHosts
        fun arr(l: List<String>) = l.joinToString(",") { JSONObject.quote(it) }
        return "(function(){try{var h=(location.hostname||'').toLowerCase();" +
            "var den=[${arr(cfg.deniedHosts)}],only=[${arr(only)}];" +
            "function hit(l){return l.some(function(d){d=d.replace(/^\\*\\./,'');return h===d||h.endsWith('.'+d);});}" +
            "if(hit(den))return false;" +
            if (cfg.siteAccess == "all") "return true;}catch(e){return true;}})()" else "return hit(only);}catch(e){return false;}})()"
    }

    private fun wrapSiteGuard(ext: LoadedExt, js: String): String {
        val g = siteGuardJs(ext)
        if (g.isEmpty()) return js
        // siteGuardJs returns a boolean expression; only run the bundle when allowed.
        return "if($g){\n$js\n}"
    }

    /** Saved-data bytes for the details sheet (package files excluded). */
    fun storageUsageBytes(extId: String): Long {
        var total = runCatching { Db.extStorageBytes(extId) }.getOrDefault(0L)
        runCatching {
            File(extRoot, extId).listFiles()?.forEach { f ->
                if (f.isFile) total += f.length()
            }
        }
        return total
    }

    /** Clear saved extension data (storage areas + session), keeping install + user configuration. */
    fun clearExtData(extId: String) {
        runCatching { Db.extClear(extId) }
        incogStorage.remove(extId)
        wxSessionStorage.remove(extId to false)
        wxSessionStorage.remove(extId to true)
        updateWxState(extId) { st ->
            // Runtime state the extension rebuilds; user config + grants stay.
            st.remove("dnrDynamic"); st.remove("dnrEnabled"); st.remove("dnrDisabled")
            st.remove("alarms"); st.remove("contextMenus"); st.remove("registeredScripts")
        }
        registeredMatchCache.remove(extId)
        wxAlarmRunnables.keys.filter { it.startsWith("$extId|") }.forEach { k ->
            wxAlarmRunnables.remove(k)?.let { main.removeCallbacks(it) }
            wxAlarmTimes.remove(k)
        }
        dnrSessionRules.remove(extId)
        bundleCache.keys.removeIf { it.startsWith("$extId|") }
        refreshDnrRules()
    }

    fun clearRuntimeLog(extId: String) {
        runtimeMissingApis.remove(extId)
        runtimeErrors.remove(extId)
    }

    /** Editable source for userscripts/userstyles (null for WebExtensions). */
    fun scriptSource(ext: LoadedExt): String? {
        if (ext.kind == "webext") return null
        val f = File(File(extRoot, ext.row.id), ext.row.entryPath)
        return if (f.isFile) runCatching { f.readText() }.getOrNull() else null
    }

    /** Effective permissions after user revocation (manifest + granted - revoked). */
    fun effectivePerms(ext: LoadedExt): Pair<List<String>, List<String>> {
        val (gp, go) = grantedPerms(ext)
        val cfg = config(ext.row.id)
        val perms = ((ext.webExt?.permissions.orEmpty()) + gp).distinct().filter { it !in cfg.revokedPerms }
        val origins = ((ext.webExt?.hostPermissions.orEmpty()) + go).distinct().filter { it !in cfg.revokedOrigins }
        return perms to origins
    }

    fun isPermRevoked(ext: LoadedExt, perm: String): Boolean = perm in config(ext.row.id).revokedPerms

    /** User tap in the details sheet: allow/revoke one permission for real. */
    fun setPermissionAllowed(ext: LoadedExt, perm: String, allowed: Boolean) {
        val cfg = config(ext.row.id)
        saveConfig(ext.row.id, cfg.copy(
            revokedPerms = if (allowed) cfg.revokedPerms - perm else (cfg.revokedPerms + perm).distinct(),
        ))
        val (gp, go) = grantedPerms(ext)
        val optional = perm in (ext.webExt?.optionalPermissions ?: emptyList()) &&
            perm !in (ext.webExt?.permissions ?: emptyList())
        if (optional) {
            updateWxState(ext.row.id) { st ->
                st.put("grantedPerms", JSONArray(
                    if (allowed) (gp + perm).distinct() else gp - perm,
                ))
                st.put("grantedOrigins", JSONArray(go))
            }
        }
        refreshDnrRules()
    }

    /** User tap in the details sheet: allow/revoke one host permission. */
    fun setOriginAllowed(ext: LoadedExt, origin: String, allowed: Boolean) {
        val cfg = config(ext.row.id)
        saveConfig(ext.row.id, cfg.copy(
            revokedOrigins = if (allowed) cfg.revokedOrigins - origin else (cfg.revokedOrigins + origin).distinct(),
        ))
        val (gp, go) = grantedPerms(ext)
        val optional = origin in (ext.webExt?.optionalHostPermissions ?: emptyList()) &&
            origin !in (ext.webExt?.hostPermissions ?: emptyList())
        if (optional) {
            updateWxState(ext.row.id) { st ->
                st.put("grantedPerms", JSONArray(gp))
                st.put("grantedOrigins", JSONArray(
                    if (allowed) (go + origin).distinct() else go - origin,
                ))
            }
        }
        refreshDnrRules()
    }

    /**
     * Origin rules for the isolated bridge right now: manifest/host matches
     * plus dynamically registered matches. The parse-time snapshot went
     * stale after scripting.registerContentScripts, so a script registered
     * for a new origin never injected there until app restart.
     */
    private fun effectiveOriginRules(ext: LoadedExt): Set<String> {
        val base = if (ext.kind == "webext") ext.matches + registeredMatches(ext) else ext.matches
        if (base.any { it == "<all_urls>" || it == "*://*/*" }) return setOf("*")
        return ExtMeta.originRulesFor(base, ext.includes)
    }

    /** chrome.runtime.MessageSender for [tabId]'s context. */
    private fun senderJson(
        ext: LoadedExt,
        tabId: Long,
        incognito: Boolean,
        pageUrl: String?,
        isTop: Boolean,
    ): JSONObject {
        val url = pageUrl?.takeIf(String::isNotEmpty)
            ?: "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/"
        val o = JSONObject().put("id", ext.row.id).put("url", url)
            .put("frameId", if (tabId > 0L && !isTop) -1 else 0)
            .put("documentId", "$tabId:${url.hashCode()}")
            .put("origin", runCatching {
                val u = URI(url); "${u.scheme}://${u.host}"
            }.getOrDefault(url))
        if (tabId > 0L) {
            o.put("tab", JSONObject().put("id", tabId).put("url", url)
                .put("incognito", incognito).put("windowId", 1).put("active", true))
        }
        return o
    }

    /** A context died (tab close / popup close / bg sleep): its ports disconnect. */
    private fun disconnectPortsForProxy(extId: String, dead: JavaScriptReplyProxy) {
        val secret = byId[extId]?.secret ?: return
        for ((key, entry) in wxPorts.entries.toList()) {
            if (entry.extId != extId) continue
            val portId = key.substringAfter(':')
            val push = JSONObject().put("sec", secret).put("push", "wx.port.disconnect")
                .put("portId", portId).toString()
            when {
                entry.opener === dead -> {
                    if (wxPorts.remove(key, entry)) {
                        val peers = entry.peers.toList()
                        main.post { peers.forEach { runCatching { it.postMessage(push) } } }
                    }
                }
                entry.peers.removeIf { it === dead } -> {
                    main.post { runCatching { entry.opener.postMessage(push) } }
                    if (entry.peers.isEmpty()) wxPorts.remove(key, entry)
                }
            }
        }
    }

    /** Remove live proxies and disconnect their ports (context death). */
    private fun pruneProxies(extId: String, shouldRemove: (LiveProxy) -> Boolean) {
        val map = proxies[extId] ?: return
        val dead = map.values.filter(shouldRemove)
        if (dead.isEmpty()) return
        map.entries.removeIf { shouldRemove(it.value) }
        dead.forEach { disconnectPortsForProxy(extId, it.proxy) }
    }

    // ---------- WebExtension extra APIs (tabs/cookies/downloads/menus/alarms/…) ----------

    data class CtxMenuItem(val extId: String, val extName: String, val menuId: String, val title: String)

    private fun pushToExtContexts(ext: LoadedExt, payload: JSONObject) {
        payload.put("sec", ext.secret)
        val targets = proxies[ext.row.id]?.values
            ?.filter { it.tabId < 0L && (!it.incognito || ext.row.incognito) }
            ?.map { it.proxy }.orEmpty()
        val msg = payload.toString()
        val bgAlive = proxies[ext.row.id]?.values
            ?.any { it.tabId == ExtMeta.BG_HOST_TAB_ID } == true
        if (targets.isNotEmpty()) {
            if (bgAlive) WebExtBgHost.touch(ext.row.id)
            main.post { targets.forEach { runCatching { it.postMessage(msg) } } }
            if (bgAlive) return
            // Only popup/options alive: still queue + wake the background
            // below, or tab events never reach it while a popup is open.
        }
        // Sleeping background: Chrome wakes the worker for events it listens
        // to. Queue the push (order kept) and wake; the queue flushes on the
        // background's hello, and the shim buffers until listeners register.
        if (ext.kind != "webext" || ext.webExt?.background == null || !running(ext)) return
        val push = payload.optString("push")
        val interests = wakeInterests[ext.row.id]?.takeIf { it.isNotEmpty() } ?: run {
            val arr = readWxState(ext.row.id).optJSONArray("wakeEvents")
            // An empty persisted set is a capture from before listeners
            // registered, not proof of no interest: treat as unknown.
            if (arr == null || arr.length() == 0) null
            else (0 until arr.length()).map { arr.optString(it) }.toSet()
                .also { wakeInterests[ext.row.id] = it }
        }
        // DNR matched-debug fires per request: only a known listener wakes for it.
        if (interests == null && push == "wx.dnr.matched") return
        if (interests != null && push !in interests) return
        val q = bgWakeQueue.getOrPut(ext.row.id) { ArrayDeque() }
        synchronized(q) {
            while (q.size >= 32) q.removeFirst()
            q.addLast(msg)
        }
        WebExtBgHost.ensureStarted(ext)
    }

    /** Deliver pushes queued while the background slept, oldest first. */
    private fun flushBgWakeQueue(extId: String, target: JavaScriptReplyProxy) {
        val q = bgWakeQueue[extId] ?: return
        val msgs = synchronized(q) {
            val out = q.toList(); q.clear(); out
        }
        if (msgs.isEmpty()) return
        main.post { msgs.forEach { runCatching { target.postMessage(it) } } }
    }

    private fun tabJsonFor(tab: Tab, ext: LoadedExt): JSONObject {
        val o = JSONObject().put("id", tab.id).put("windowId", 1)
            .put("active", true).put("highlighted", true).put("pinned", tab.pinned)
            .put("incognito", tab.incognito)
            .put("status", if (tab.progress >= 100) "complete" else "loading")
            .put("audible", false).put("mutedInfo", JSONObject().put("muted", false))
        // Chrome sets openerTabId on a tab a page opened; MV2 blockers
        // (uBlock Origin) use it to tell a popup from a typed page.
        if (tab.scriptOpened && tab.parentId != null) o.put("openerTabId", tab.parentId)
        val manifestHosts = ext.webExt?.hostPermissions.orEmpty()
        val canAccess = ExtMeta.canAccessTabMetadata(tab.url, ext.webExt?.permissions.orEmpty(), manifestHosts) ||
            ExtMeta.canAccessTabMetadata(
                tab.url, ext.webExt?.permissions.orEmpty(), manifestHosts + grantedPerms(ext).second,
            )
        if (canAccess) {
            o.put("url", tab.url).put("title", tab.title)
        }
        return o
    }

    private fun forEachWebExt(tab: Tab?, fn: (LoadedExt) -> Unit) {
        for (ext in loadedList) {
            if (!running(ext) || ext.kind != "webext") continue
            if (tab != null && tab.incognito && !ext.row.incognito) continue
            fn(ext)
        }
    }

    fun onTabCreated(tab: Tab) = forEachWebExt(tab) { ext ->
        pushToExtContexts(ext, JSONObject().put("push", "wx.tabs.created").put("tab", tabJsonFor(tab, ext)))
    }

    fun onTabActivated(tab: Tab) = forEachWebExt(tab) { ext ->
        pushToExtContexts(
            ext, JSONObject().put("push", "wx.tabs.activated").put("tabId", tab.id)
                .put("activeInfo", JSONObject().put("tabId", tab.id).put("windowId", 1)),
        )
    }

    fun onHistoryStateUpdated(tab: Tab, url: String) = forEachWebExt(tab) { ext ->
        pushToExtContexts(
            ext, JSONObject().put("push", "wx.webNavigation.historyStateUpdated")
                .put(
                    "details", JSONObject().put("tabId", tab.id).put("frameId", 0)
                        .put("parentFrameId", -1).put("url", url)
                        .put("transitionType", "link").put("timeStamp", System.currentTimeMillis()),
                ),
        )
        pushToExtContexts(
            ext, JSONObject().put("push", "wx.tabs.updated").put("tabId", tab.id)
                .put("changeInfo", JSONObject().put("url", url)).put("tab", tabJsonFor(tab, ext)),
        )
    }

    // ----- contextMenus registry (persisted in wx-state) -----

    private fun contextMenuRegistry(ext: LoadedExt): JSONArray =
        wxContextMenuCache.getOrPut(ext.row.id) {
            readWxState(ext.row.id).optJSONArray("contextMenus") ?: JSONArray()
        }

    /** Items to show in the long-press link/image sheet for this press. */
    fun contextMenuItems(tab: Tab, link: String?, image: String?, selection: String?, editable: Boolean = false): List<CtxMenuItem> {
        val out = ArrayList<CtxMenuItem>()
        val wanted = HashSet<String>().apply {
            add("all"); add("page")
            if (link != null) add("link")
            if (image != null) add("image")
            if (!selection.isNullOrEmpty()) add("selection")
            if (editable) add("editable")
        }
        forEachWebExt(tab) { ext ->
            if (isPermRevoked(ext, "contextMenus")) return@forEachWebExt
            val items = contextMenuRegistry(ext)
            val byMenuId = HashMap<String, JSONObject>()
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.let { byMenuId[it.optString("id")] = it }
            }
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                if (!it.optBoolean("visible", true)) continue
                if (!it.optBoolean("enabled", true)) continue
                if (it.optString("type") == "separator") continue
                val ctxs = it.optJSONArray("contexts")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                } ?: listOf("page")
                if (ctxs.none { c -> c in wanted }) continue
                val docPats = it.optJSONArray("documentUrlPatterns")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                }.orEmpty()
                if (docPats.isNotEmpty() && docPats.none { p -> ExtMeta.matchPattern(p, tab.url) }) continue
                val tgtPats = it.optJSONArray("targetUrlPatterns")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                }.orEmpty()
                val target = link ?: image
                if (tgtPats.isNotEmpty() && (target == null || tgtPats.none { p -> ExtMeta.matchPattern(p, target) })) continue
                var title = it.optString("title").ifEmpty { ext.row.name }
                title = title.replace("%s", selection ?: link ?: image ?: "")
                // Flat sheet, but keep the shape: children indent under
                // their parent, checkbox/radio show their checked state.
                var depth = 0
                var parentId = it.optString("parentId")
                while (parentId.isNotEmpty() && depth < 4) {
                    val parent = byMenuId[parentId] ?: break
                    depth++
                    parentId = parent.optString("parentId")
                }
                val type = it.optString("type", "normal")
                val mark = when {
                    type == "checkbox" || type == "radio" ->
                        if (it.optBoolean("checked", false)) "✓ " else "○ "
                    else -> ""
                }
                title = "  ".repeat(depth) + mark + title
                out += CtxMenuItem(ext.row.id, ext.row.name, it.optString("id"), title.take(80))
            }
        }
        return out
    }

    fun invokeContextMenu(item: CtxMenuItem, info: JSONObject, tab: JSONObject) {
        val ext = byId[item.extId]?.takeIf { running(it) } ?: return
        WebExtBgHost.ensureStarted(ext, force = true) // user tap revives a crash-capped host
        rpcIo.execute {
            awaitBgProxy(ext, 2_500L)
            pushToExtContexts(
                ext, JSONObject().put("push", "wx.contextMenus.clicked")
                    .put("info", info).put("tab", tab),
            )
        }
    }

    // ----- alarms (host Handler timers, persisted in wx-state) -----

    private fun alarmJson(name: String, scheduledTime: Long, period: Double): JSONObject =
        JSONObject().put("name", name).put("scheduledTime", scheduledTime)
            .apply { if (period > 0) put("periodInMinutes", period) }

    private fun scheduleAlarm(extId: String, name: String, whenMs: Long, periodMin: Double) {
        val key = "$extId|$name"
        wxAlarmRunnables.remove(key)?.let { main.removeCallbacks(it) }
        wxAlarmTimes[key] = whenMs
        val r = Runnable {
            wxAlarmRunnables.remove(key)
            wxAlarmTimes.remove(key)
            val ext = byId[extId]
            if (ext != null && running(ext) && !isPermRevoked(ext, "alarms")) {
                WebExtBgHost.ensureStarted(ext)
                rpcIo.execute {
                    awaitBgProxy(ext, 2_500L)
                    pushToExtContexts(
                        ext, JSONObject().put("push", "wx.alarms.fire")
                            .put("alarm", alarmJson(name, whenMs, periodMin)),
                    )
                }
            }
            if (periodMin > 0) {
                val next = whenMs + (periodMin * 60_000.0).toLong()
                val target = if (next > System.currentTimeMillis()) next
                    else System.currentTimeMillis() + (periodMin * 60_000.0).toLong()
                updateWxState(extId) { st ->
                    val alarms = st.optJSONObject("alarms") ?: JSONObject()
                    alarms.put(name, JSONObject().put("scheduledTime", target).put("periodInMinutes", periodMin))
                    st.put("alarms", alarms)
                }
                scheduleAlarm(extId, name, target, periodMin)
            } else {
                updateWxState(extId) { st ->
                    st.optJSONObject("alarms")?.remove(name)
                }
            }
        }
        wxAlarmRunnables[key] = r
        main.postDelayed(r, (whenMs - System.currentTimeMillis()).coerceIn(0L, 7L * 24 * 3600 * 1000))
    }

    private fun cancelAlarm(extId: String, name: String): Boolean {
        val key = "$extId|$name"
        val had = wxAlarmRunnables.remove(key)?.also { main.removeCallbacks(it) } != null
        wxAlarmTimes.remove(key)
        var persisted = false
        updateWxState(extId) { st ->
            val alarms = st.optJSONObject("alarms")
            if (alarms != null && alarms.has(name)) { alarms.remove(name); persisted = true }
        }
        return had || persisted
    }

    /** Re-arm persisted alarms (process restart / reloadFromDb). */
    private fun rescheduleAlarms(ext: LoadedExt) {
        val alarms = readWxState(ext.row.id).optJSONObject("alarms") ?: return
        val names = alarms.keys()
        while (names.hasNext()) {
            val name = names.next()
            val info = alarms.optJSONObject(name) ?: continue
            val whenMs = info.optLong("scheduledTime", 0L)
            if (whenMs <= 0L) continue
            val key = "${ext.row.id}|$name"
            if (wxAlarmTimes[key] == whenMs && wxAlarmRunnables.containsKey(key)) continue
            scheduleAlarm(ext.row.id, name, whenMs, info.optDouble("periodInMinutes", 0.0))
        }
    }

    // ----- fetch proxy (webRequest / DNR modifyHeaders / external redirect) -----

    private fun hostOf(url: String?): String? =
        url?.let { runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() }

    fun isAdblockSessionAllowed(tabId: Long, pageUrl: String?): Boolean {
        if (dnrSessionAllow.isEmpty()) return false // per-request check: no grant, no URL parse
        val host = hostOf(pageUrl) ?: return false
        return dnrSessionAllow.any { it.startsWith("$tabId|") && it.endsWith("|$host") }
    }

    /** True when [extId]'s allowAllRequests exception covers this tab/page. */
    private fun isExtSessionAllowed(extId: String, tabId: Long, pageUrl: String?): Boolean {
        val host = hostOf(pageUrl) ?: return false
        return "$tabId|$extId|$host" in dnrSessionAllow
    }

    private fun applyHeaderOps(
        base: Map<String, String>,
        ops: List<Triple<String, String?, Boolean>>,
    ): LinkedHashMap<String, String> {
        val out = LinkedHashMap(base)
        for ((name, value, append) in ops) {
            val existing = out.keys.firstOrNull { it.equals(name, true) }
            if (value == null) {
                if (existing != null) out.remove(existing)
            } else if (append && existing != null) {
                out[existing] = out.getValue(existing) + ", " + value
            } else {
                if (existing != null && existing != name) out.remove(existing)
                out[name] = value
            }
        }
        return out
    }

    /**
     * Fetch [url] ourselves (pinned-IP, private IPs blocked) and serve it as the
     * intercepted response. Used when headers must change or a redirect leaves the
     * extension: WebView cannot rewrite a request it makes itself.
     */
    private fun fetchProxyResponse(
        url: String,
        method: String,
        reqHeaders: Map<String, String>,
        respOverrides: List<Triple<String, String?, Boolean>> = emptyList(),
        incognito: Boolean = false,
        profileName: String? = null,
    ): WebResourceResponse? = runCatching {
        if (!method.equals("GET", true) && !method.equals("HEAD", true)) return@runCatching null
        var curUrl = url
        var curMethod = method.uppercase(Locale.US).ifEmpty { "GET" }
        val headers = ExtMeta.sanitizeRequestHeaders(reqHeaders)
        headers.keys.removeIf { it.equals("Accept-Encoding", true) }
        headers["Accept-Encoding"] = "identity"
        for (hop in 0..MAX_REDIRECTS) {
            val u = URL(curUrl)
            val scheme = u.protocol.lowercase(Locale.US)
            if (scheme != "https" && scheme != "http") return@runCatching null
            val host = u.host ?: return@runCatching null
            val pinned = resolveVerifiedIps(host).first()
            val conn = openPinnedConnection(u, pinned, 8_000, 12_000)
            var handedOff = false
            try {
                conn.requestMethod = curMethod
                for ((k, v) in headers) runCatching { conn.setRequestProperty(k, v) }
                // Cookies only when the original request would have carried them:
                // it already had a Cookie header, or a same-site Referer. Never
                // re-add on redirect hops (cross-origin strip must stick), or a
                // header rule leaks credentials to third parties.
                val refererHost = headers.entries.firstOrNull { it.key.equals("Referer", true) }
                    ?.value?.let { hostOf(it) }
                val mayCookie = hop == 0 && headers.keys.none { it.equals("Cookie", true) } &&
                    (reqHeaders.keys.any { it.equals("Cookie", true) } ||
                        (refererHost != null && (refererHost == host || refererHost.endsWith(".$host") || host.endsWith(".$refererHost"))))
                if (mayCookie) {
                    cookieManagerFor(incognito, profileName)?.getCookie(curUrl)?.takeIf(String::isNotEmpty)?.let {
                        runCatching { conn.setRequestProperty("Cookie", it) }
                    }
                }
                val code = conn.responseCode
                runCatching {
                    conn.headerFields["Set-Cookie"]?.forEach { sc ->
                        cookieManagerFor(incognito, profileName)?.setCookie(curUrl, sc)
                    }
                }
                if (code in setOf(301, 302, 303, 307, 308) && curMethod in setOf("GET", "HEAD")) {
                    val loc = conn.getHeaderField("Location") ?: return@runCatching null
                    val next = URL(u, loc).toString()
                    ExtMeta.stripCrossOriginHeaders(headers, curUrl, next)
                    curUrl = next
                    continue
                }
                if (conn.contentLengthLong > 64L * 1024 * 1024) return@runCatching null
                val bodyStream: java.io.InputStream = if (curMethod == "HEAD") ByteArrayInputStream(ByteArray(0))
                    else (runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream
                        ?: ByteArrayInputStream(ByteArray(0)))
                val ct = conn.contentType.orEmpty()
                val mime = ct.substringBefore(';').trim().ifEmpty { mimeForPath(u.path ?: "").first }
                val charset = ct.substringAfter("charset=", "").substringBefore(';').trim()
                    .ifEmpty { mimeForPath(u.path ?: "").second ?: "utf-8" }
                var respHeaders = LinkedHashMap<String, String>()
                for ((k, v) in conn.headerFields) {
                    if (k == null || v.isNullOrEmpty()) continue
                    if (k.lowercase(Locale.US) in setOf(
                            "content-length", "content-encoding", "transfer-encoding",
                            "connection", "set-cookie",
                        )
                    ) continue
                    respHeaders[k] = v.joinToString(", ")
                }
                respHeaders = applyHeaderOps(respHeaders, respOverrides)
                val reason = conn.responseMessage?.takeIf(String::isNotBlank) ?: "OK"
                // Stream the body: buffering up to 32 MB per proxied subresource
                // (several in parallel) was an OOM/stall path. The wrapper owns
                // the connection and disconnects when WebView closes the stream.
                val streaming = object : java.io.FilterInputStream(bodyStream) {
                    override fun close() {
                        runCatching { super.close() }
                        runCatching { conn.disconnect() }
                    }
                }
                handedOff = true
                return@runCatching WebResourceResponse(
                    mime, charset, code.coerceAtLeast(100), reason, respHeaders, streaming,
                )
            } finally {
                if (!handedOff) runCatching { conn.disconnect() }
            }
        }
        null
    }.getOrNull()

    // ----- webRequest -----

    private fun webRequestDetails(
        req: WebResourceRequest,
        pageUrl: String?,
        tabId: Long,
        stage: String,
        extraInfoSpec: List<String>,
        statusCode: Int? = null,
        requestId: String = wxRequestSeq.incrementAndGet().toString(),
    ): JSONObject {
        val urlStr = req.url?.toString().orEmpty()
        // Initiator is the requesting frame, not always the top page: the
        // Referer header names the frame that issued the subresource.
        val referer = req.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", true) }?.value
        val initiatorUrl = referer?.takeIf { it.startsWith("http") } ?: pageUrl
        val d = JSONObject()
            .put("requestId", requestId)
            .put("url", urlStr)
            .put("method", req.method ?: "GET")
            .put("type", guessDnrResourceType(req, urlStr))
            .put("tabId", tabId)
            .put("frameId", 0)
            .put("parentFrameId", -1)
            .put("timeStamp", System.currentTimeMillis())
            .put("initiator", initiatorUrl?.let { runCatching { URI(it).let { u -> "${u.scheme}://${u.host}" } }.getOrNull() } ?: "")
            .put("documentUrl", initiatorUrl ?: "")
        if (stage == "onBeforeSendHeaders" || "requestHeaders" in extraInfoSpec) {
            val arr = JSONArray()
            req.requestHeaders?.forEach { (k, v) -> arr.put(JSONObject().put("name", k).put("value", v)) }
            d.put("requestHeaders", arr)
        }
        if (statusCode != null) d.put("statusCode", statusCode)
        if ("responseHeaders" in extraInfoSpec) d.put("responseHeaders", JSONArray())
        return d
    }

    private fun webRequestMatches(reg: JSONObject, urlStr: String, resType: String): Boolean {
        val filter = reg.optJSONObject("filter") ?: return true
        // Type first: it is a plain string compare, the URL patterns parse.
        // This runs per stage per resource while a feed loads.
        val types = filter.optJSONArray("types")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
        }.orEmpty()
        if (types.isNotEmpty() && resType !in types) return false
        val urls = filter.optJSONArray("urls")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
        }.orEmpty()
        if (urls.isNotEmpty() && urls.none { ExtMeta.matchPattern(it, urlStr) }) return false
        return true
    }

    /** One evaluateJavascript round-trip into the bg host; null on timeout/not running. */
    private fun evalBgSync(ext: LoadedExt, js: String, deadline: Long): String? {
        val latch = CountDownLatch(1)
        var raw: String? = null
        if (!WebExtBgHost.evaluate(ext.row.id, js) { r -> raw = r; latch.countDown() }) return null
        val remain = deadline - System.currentTimeMillis()
        if (remain <= 0 || !latch.await(remain, TimeUnit.MILLISECONDS)) return null
        val text = raw?.takeIf { it.isNotEmpty() && it != "null" && it != "undefined" } ?: return null
        // evaluateJavascript JSON-encodes the string result ("" arrives as '""').
        val decoded = runCatching { JSONArray("[$text]").optString(0) }.getOrNull()
        return decoded ?: text
    }

    /**
     * Evaluate `__osirisWebRequest(stage, details)` in the bg host; latch on the
     * IO thread. Promise-returning listeners park their result under a token
     * (see shim) and are polled until the deadline, so async blocking
     * listeners (Firefox-style) actually take effect instead of being ignored.
     */
    private fun evalWebRequestBlocking(ext: LoadedExt, stage: String, details: JSONObject): JSONObject? {
        val js = "__osirisWebRequest(${JSONObject.quote(stage)}, ${JSONObject.quote(details.toString())})"
        // A booting background needs seconds: uBO registers its listener
        // early but keeps it suspended (pending Promise) until storage +
        // filter compile finish, so the first replies legitimately take
        // seconds on a phone. Readiness is the first real reply in this
        // host instance (wxWrReady) — host-entry existence is not, the
        // entry is created before the page loads, so keying the deadline
        // off isRunning gave every boot the tight 900 ms deadline, the
        // boot timeouts tripped the circuit breaker, and blocking then
        // skipped 5 s more. Ready backgrounds keep 900 ms so pages never
        // crawl; booting ones get 4 s and never count toward the breaker.
        val ready = ext.row.id in wxWrReady
        val deadline = System.currentTimeMillis() + if (ready) 900L else 4_000L
        var woke = false
        while (true) {
            val jsonText = evalBgSync(ext, js, deadline)
            if (jsonText != null) {
                val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
                if (obj.optBoolean("__notReady", false)) {
                    // This instance has not registered listeners yet: any
                    // stale ready mark belongs to a previous instance.
                    wxWrReady.remove(ext.row.id)
                    if (System.currentTimeMillis() >= deadline) {
                        recordRuntimeError(ext.row.id,
                            "webRequest listener not ready in time; request allowed")
                        return null
                    }
                    Thread.sleep(50L)
                    continue
                }
                val token = obj.optString("__pending").takeIf(String::isNotEmpty)
                if (token == null) {
                    wxWrReady.add(ext.row.id)
                    wxWrTimeouts.remove(ext.row.id)
                    return obj
                }
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(25L)
                    val polled = evalBgSync(
                        ext, "__osirisWebRequestPoll(${JSONObject.quote(token)})", deadline,
                    ) ?: continue
                    if (polled.isNotEmpty()) {
                        wxWrReady.add(ext.row.id)
                        wxWrTimeouts.remove(ext.row.id)
                        return runCatching { JSONObject(polled) }.getOrNull()
                    }
                }
                if (ready) noteWrTimeout(ext.row.id)
                recordRuntimeError(ext.row.id,
                    "webRequest listener did not reply in time; request allowed")
                return null
            }
            if (woke || System.currentTimeMillis() >= deadline) {
                if (System.currentTimeMillis() >= deadline) {
                    if (ready) noteWrTimeout(ext.row.id)
                    recordRuntimeError(ext.row.id,
                        "webRequest background not reachable; request allowed")
                } else {
                    maybeRestartDeadHost(ext)
                }
                return null
            }
            woke = true
            WebExtBgHost.ensureStarted(ext)
            Thread.sleep(60L)
        }
    }

    private fun noteWrTimeout(extId: String) {
        val (count, _) = wxWrTimeouts[extId] ?: (0 to 0L)
        val next = count + 1
        // 3 straight timeouts from a ready background: skip its blocking
        // stages briefly so one dead/slow background cannot crawl every
        // subresource load. Boot-window timeouts never count here.
        wxWrTimeouts[extId] = next to if (next >= 3) System.currentTimeMillis() + 5_000L else 0L
    }

    /**
     * Self-heal a host entry whose page never came up (load failure, dead
     * renderer without a crash callback): the entry exists, so ensureStarted
     * no-ops forever and every eval returns null — blocking silently dead
     * until app restart, worst for MV2 persistent hosts which never idle
     * sleep. Proof of death is narrow: host older than any boot, shim never
     * said hello (no background proxy), eval answering null. Restart at
     * most once per 30 s so a genuinely broken package cannot loop.
     */
    private fun maybeRestartDeadHost(ext: LoadedExt) {
        val age = WebExtBgHost.hostAgeMs(ext.row.id) ?: return
        if (age < 15_000L) return
        val helloSeen = proxies[ext.row.id]?.values
            ?.any { it.tabId == ExtMeta.BG_HOST_TAB_ID } == true
        if (helloSeen) return
        val now = System.currentTimeMillis()
        if (now - (wxBgRestartedAt[ext.row.id] ?: 0L) < 30_000L) return
        wxBgRestartedAt[ext.row.id] = now
        recordRuntimeError(ext.row.id,
            "webRequest background did not start; restarting it")
        WebExtBgHost.restart(ext)
    }

    // Observing stages (onSendHeaders/onCompleted/onErrorOccurred) are
    // fire-and-forget, but each one used to be its own evaluateJavascript
    // posted to the main thread plus a slot in the background's JS queue
    // ahead of the next request's blocking stages. A feed loading under
    // the scroll fires two per resource. Batch them per extension into
    // one evaluation every 100ms; order and payloads are unchanged.
    private val wxAsyncQueue = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val wxAsyncPosted = ConcurrentHashMap.newKeySet<String>()

    private fun evalWebRequestAsync(ext: LoadedExt, stage: String, details: JSONObject) {
        val call = "__osirisWebRequest(${JSONObject.quote(stage)}, ${JSONObject.quote(details.toString())})"
        val q = wxAsyncQueue.getOrPut(ext.row.id) { ArrayDeque() }
        synchronized(q) { q.addLast(call) }
        if (!wxAsyncPosted.add(ext.row.id)) return
        main.postDelayed({
            wxAsyncPosted.remove(ext.row.id)
            val batch = synchronized(q) {
                val out = q.toList(); q.clear(); out
            }
            if (batch.isEmpty()) return@postDelayed
            val js = batch.joinToString(";")
            if (!WebExtBgHost.evaluate(ext.row.id, js) { }) {
                WebExtBgHost.ensureStarted(ext)
                main.postDelayed({ WebExtBgHost.evaluate(ext.row.id, js) { } }, 600L)
            }
        }, 100L)
    }

    /**
     * Blocking webRequest stages, run after DNR and before the built-in adblock.
     * IO thread only (shouldInterceptRequest); ~700 ms latch per matching stage,
     * then the request is allowed through unchanged.
     */
    fun interceptWebRequest(
        req: WebResourceRequest,
        pageUrl: String?,
        incognito: Boolean,
        tabId: Long,
        // Non-null only for a page-opened tab's main-frame navigation: the
        // opener page URL. A popup is judged like Chrome judges it — cancel
        // and redirect apply — while an ordinary main-frame navigation is
        // never cancelled by an extension (a generic rule blanked websites).
        popupFrom: String? = null,
        profileName: String? = null,
    ): DnrOutcome {
        val popup = popupFrom != null && req.isForMainFrame
        val urlStr = req.url?.toString() ?: return DnrOutcome.None
        if (wxWebRequestRegs.isEmpty()) {
            // No listener registered yet. If a running extension holds
            // webRequestBlocking, its background is probably still booting:
            // wake it and wait (once per 15 s window) for registration
            // instead of silently allowing the whole first page load.
            val candidate = loadedList.firstOrNull { e ->
                e.kind == "webext" && running(e) &&
                    (!incognito || e.row.incognito) &&
                    "webRequestBlocking" in e.webExt?.permissions.orEmpty() &&
                    !isPermRevoked(e, "webRequestBlocking") &&
                    siteAllowed(e, hostOf(popupFrom ?: pageUrl) ?: hostOf(urlStr))
            } ?: return DnrOutcome.None
            val now = System.currentTimeMillis()
            if (now - (wxWrWaitedAt[candidate.row.id] ?: 0L) < 15_000L) {
                WebExtBgHost.ensureStarted(candidate)
                return DnrOutcome.None
            }
            wxWrWaitedAt[candidate.row.id] = now
            WebExtBgHost.ensureStarted(candidate)
            val waitDeadline = now + 4_000L
            while (wxWebRequestRegs.isEmpty() &&
                System.currentTimeMillis() < waitDeadline) {
                Thread.sleep(50L)
            }
            if (wxWebRequestRegs.isEmpty()) {
                recordRuntimeError(candidate.row.id,
                    "webRequest listener not registered in time; request allowed")
                return DnrOutcome.None
            }
        }
        if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) return DnrOutcome.None
        val resType = guessDnrResourceType(req, urlStr)
        val requestId = wxRequestSeq.incrementAndGet().toString()
        var modifiedHeaders: LinkedHashMap<String, String>? = null
        for ((extId, stages) in wxWebRequestRegs) {
            val ext = byId[extId] ?: continue
            if (!running(ext) || ext.kind != "webext") continue
            if (incognito && !ext.row.incognito) continue
            // Site access is judged on the opener site for a popup: that is
            // where the extension is (or is not) allowed to run.
            if (!siteAllowed(ext, hostOf(popupFrom ?: pageUrl) ?: hostOf(urlStr))) continue
            if (isPermRevoked(ext, "webRequest") || isPermRevoked(ext, "webRequestBlocking")) continue
            val wrSkipUntil = wxWrTimeouts[extId]?.second ?: 0L
            val wrBlockingSkipped = wrSkipUntil > System.currentTimeMillis()
            var wantStreamFilter = false
            var streamRespHeaderOps: List<Triple<String, String?, Boolean>> = emptyList()
            for (stage in if (wrBlockingSkipped) emptyList()
                else listOf("onBeforeRequest", "onBeforeSendHeaders", "onHeadersReceived")) {
                val regs = stages[stage] ?: continue
                // Every matching listener runs in the shim; details must carry the
                // union of their extraInfoSpec, not just the first listener's.
                val matching = (0 until regs.length()).mapNotNull { regs.optJSONObject(it) }
                    .filter { webRequestMatches(it, urlStr, resType) }
                if (matching.isEmpty()) continue
                val extra = matching.flatMap { reg ->
                    reg.optJSONArray("extraInfoSpec")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    }.orEmpty()
                }.distinct()
                val details = webRequestDetails(req, popupFrom ?: pageUrl, tabId, stage, extra, requestId = requestId)
                val result = evalWebRequestBlocking(ext, stage, details) ?: continue
                if (result.optBoolean("__streamFilter", false)) wantStreamFilter = true
                if (result.optBoolean("cancel", false) && (!req.isForMainFrame || popup)) {
                    return if (popup) DnrOutcome.Blocked else DnrOutcome.Response(blockedResp(resType))
                }
                val redirectUrl = result.optString("redirectUrl").takeIf(String::isNotEmpty)
                if (popup && redirectUrl != null && redirectUrl != urlStr &&
                    (redirectUrl.startsWith("http://", true) || redirectUrl.startsWith("https://", true))) {
                    return DnrOutcome.Redirect(redirectUrl)
                }
                if (redirectUrl != null && !req.isForMainFrame) {
                    serveLocalDnrRedirect(extId, redirectUrl, pageUrl, incognito)?.let {
                        return DnrOutcome.Response(it)
                    }
                    if (redirectUrl.startsWith("http://", true) || redirectUrl.startsWith("https://", true)) {
                        fetchProxyResponse(
                            redirectUrl, req.method ?: "GET",
                            modifiedHeaders ?: req.requestHeaders.orEmpty(), incognito = incognito,
                            profileName = profileName,
                        )?.let { return DnrOutcome.Response(it) }
                    }
                    continue
                }
                val reqHdrs = result.optJSONArray("requestHeaders")
                if (reqHdrs != null) {
                    val ops = (0 until reqHdrs.length()).mapNotNull { i ->
                        val h = reqHdrs.optJSONObject(i) ?: return@mapNotNull null
                        val name = h.optString("name").takeIf(String::isNotEmpty) ?: return@mapNotNull null
                        Triple(name, h.optString("value"), false)
                    }
                    modifiedHeaders = applyHeaderOps(modifiedHeaders ?: req.requestHeaders.orEmpty(), ops)
                }
                val respHdrs = result.optJSONArray("responseHeaders")
                if (respHdrs != null && (!req.isForMainFrame || wantStreamFilter)) {
                    val ops = (0 until respHdrs.length()).mapNotNull { i ->
                        val h = respHdrs.optJSONObject(i) ?: return@mapNotNull null
                        val name = h.optString("name").takeIf(String::isNotEmpty) ?: return@mapNotNull null
                        Triple(name, h.optString("value"), false)
                    }
                    if (wantStreamFilter) {
                        streamRespHeaderOps = ops
                    } else {
                        fetchProxyResponse(
                            urlStr, req.method ?: "GET",
                            modifiedHeaders ?: req.requestHeaders.orEmpty(), ops, incognito, profileName,
                        )?.let { return DnrOutcome.Response(it) }
                    }
                }
            }
            // Observing stages: fire-and-forget (approx: before the network fetch
            // completes, WebView gives no per-stage hook for subresources).
            fun fireObserving() {
            for (stage in listOf("onSendHeaders", "onCompleted")) {
                val regs = stages[stage] ?: continue
                val matching = (0 until regs.length()).mapNotNull { regs.optJSONObject(it) }
                    .filter { webRequestMatches(it, urlStr, resType) }
                if (matching.isEmpty()) continue
                val extra = matching.flatMap { reg ->
                    reg.optJSONArray("extraInfoSpec")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    }.orEmpty()
                }.distinct()
                val details = webRequestDetails(
                    req, pageUrl, tabId, stage, extra,
                    statusCode = if (stage == "onSendHeaders") null else 200,
                    requestId = requestId,
                )
                evalWebRequestAsync(ext, stage, details)
            }
            }
            if (wantStreamFilter) {
                serveStreamFilter(
                    ext, requestId, urlStr, req.method ?: "GET",
                    modifiedHeaders ?: req.requestHeaders.orEmpty(),
                    streamRespHeaderOps, incognito, profileName,
                )?.let {
                    fireObserving()
                    return DnrOutcome.Response(it)
                }
            }
            fireObserving()
        }
        if (modifiedHeaders != null && !req.isForMainFrame) {
            fetchProxyResponse(urlStr, req.method ?: "GET", modifiedHeaders, incognito = incognito, profileName = profileName)
                ?.let { return DnrOutcome.Response(it) }
        }
        return DnrOutcome.None
    }

    /** One StreamFilter round-trip into the bg host; null when it does not answer. */
    private fun evalStreamState(ext: LoadedExt, js: String, deadline: Long): JSONObject? {
        val text = evalBgSync(ext, js, deadline) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /**
     * Firefox `webRequest.filterResponseData`: WebView never exposes its
     * response stream, so the host fetches the response itself (the same
     * fetch-proxy path header rewriting uses, GET/HEAD only) and pipes the
     * body through the extension's StreamFilter in chunks. Whatever the
     * extension writes is the body the page gets; disconnect (or a dead
     * background) lets the remaining original bytes through, close truncates.
     * When the proxy cannot fetch at all (POST, private IP, oversize), the
     * filter gets onerror and the original request proceeds unfiltered —
     * never a fake success. Buffered, so bodies over the cap are served
     * original with onerror instead of being filtered.
     */
    private fun serveStreamFilter(
        ext: LoadedExt,
        requestId: String,
        url: String,
        method: String,
        reqHeaders: Map<String, String>,
        respHeaderOps: List<Triple<String, String?, Boolean>>,
        incognito: Boolean,
        profileName: String?,
    ): WebResourceResponse? {
        val idJson = JSONObject.quote(requestId)
        fun streamError(message: String) {
            evalStreamState(
                ext, "__osirisStreamError($idJson, ${JSONObject.quote(message)})",
                System.currentTimeMillis() + 700L,
            )
        }
        val proxied = fetchProxyResponse(url, method, reqHeaders, respHeaderOps, incognito, profileName)
        if (proxied == null) {
            streamError("Response could not be fetched for filtering on this browser")
            return null
        }
        val cap = 16 * 1024 * 1024
        val body = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var oversize = false
        runCatching {
            val input = proxied.data
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                body.write(buf, 0, n)
                if (body.size() > cap) { oversize = true; break }
            }
        }
        fun originalResponse(stream: java.io.InputStream) = WebResourceResponse(
            proxied.mimeType, proxied.encoding, proxied.statusCode,
            proxied.reasonPhrase, proxied.responseHeaders, stream,
        )
        if (oversize) {
            streamError("Response too large to filter on this browser")
            return originalResponse(
                java.io.SequenceInputStream(ByteArrayInputStream(body.toByteArray()), proxied.data),
            )
        }
        val bytes = body.toByteArray()
        val deadline = System.currentTimeMillis() + 8_000L
        val out = java.io.ByteArrayOutputStream()
        var closed = false
        var disconnected = false
        var suspended = false
        fun collect(state: JSONObject?) {
            if (state == null) return
            val writes = state.optJSONArray("writes")
            if (writes != null) {
                for (i in 0 until writes.length()) {
                    runCatching {
                        out.write(android.util.Base64.decode(writes.optString(i), android.util.Base64.DEFAULT))
                    }
                }
            }
            closed = state.optBoolean("closed", false)
            disconnected = state.optBoolean("disconnected", false)
            suspended = state.optBoolean("suspended", false)
        }
        val started = evalStreamState(ext, "__osirisStreamStart($idJson)", deadline)
        if (started == null) {
            streamError("Extension background did not answer")
            return originalResponse(ByteArrayInputStream(bytes))
        }
        collect(started)
        var offset = 0
        val chunkSize = 128 * 1024
        while (offset < bytes.size && !closed && !disconnected) {
            if (suspended) {
                // Give the extension a bounded chance to resume; a filter
                // left suspended must not hang the page load.
                val waitUntil = minOf(deadline, System.currentTimeMillis() + 3_000L)
                while (suspended && !closed && !disconnected &&
                    System.currentTimeMillis() < waitUntil
                ) {
                    Thread.sleep(50L)
                    collect(evalStreamState(ext, "__osirisStreamState($idJson)", waitUntil))
                }
                if (suspended && !closed && !disconnected) {
                    streamError("StreamFilter left suspended")
                    out.write(bytes, offset, bytes.size - offset)
                    offset = bytes.size
                    break
                }
                continue
            }
            val end = minOf(bytes.size, offset + chunkSize)
            val b64 = android.util.Base64.encodeToString(
                bytes.copyOfRange(offset, end), android.util.Base64.NO_WRAP,
            )
            val state = evalStreamState(
                ext, "__osirisStreamChunk($idJson, ${JSONObject.quote(b64)})", deadline,
            )
            if (state == null) {
                // Background died mid-stream: remaining original bytes go
                // through rather than truncating the page.
                out.write(bytes, offset, bytes.size - offset)
                offset = bytes.size
                break
            }
            collect(state)
            offset = end
            if (disconnected && offset < bytes.size) {
                out.write(bytes, offset, bytes.size - offset)
                offset = bytes.size
            }
        }
        if (!closed && !disconnected && offset >= bytes.size) {
            collect(evalStreamState(ext, "__osirisStreamStop($idJson)", deadline))
            // Async onstop handlers write after the eval returns; wait a
            // bounded moment for close/disconnect before serving.
            val waitUntil = minOf(deadline, System.currentTimeMillis() + 1_500L)
            while (!closed && !disconnected && System.currentTimeMillis() < waitUntil) {
                Thread.sleep(50L)
                collect(evalStreamState(ext, "__osirisStreamState($idJson)", waitUntil))
            }
        }
        evalStreamState(ext, "__osirisStreamDone($idJson)", System.currentTimeMillis() + 700L)
        return originalResponse(ByteArrayInputStream(out.toByteArray()))
    }

    fun notifyWebRequestError(url: String?, tabId: Long, incognito: Boolean, error: String?) {
        if (url.isNullOrEmpty() || wxWebRequestRegs.isEmpty()) return
        for ((extId, stages) in wxWebRequestRegs) {
            val regs = stages["onErrorOccurred"] ?: continue
            val ext = byId[extId] ?: continue
            if (!running(ext) || (incognito && !ext.row.incognito)) continue
            val anyMatch = (0 until regs.length()).mapNotNull { regs.optJSONObject(it) }
                .any { webRequestMatches(it, url, "other") }
            if (!anyMatch) continue
            val details = JSONObject()
                .put("requestId", wxRequestSeq.incrementAndGet().toString())
                .put("url", url).put("method", "GET").put("type", "other")
                .put("tabId", tabId).put("frameId", 0).put("parentFrameId", -1)
                .put("timeStamp", System.currentTimeMillis())
                .put("error", error ?: "net::ERR_FAILED")
            evalWebRequestAsync(ext, "onErrorOccurred", details)
        }
    }

    // ----- extra chrome.* RPC ops (routed from makeListener's else branch) -----

    private fun strListOf(arr: JSONArray?): List<String> = arr?.let { a ->
        (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
    }.orEmpty()

    private fun extInfoJson(e: LoadedExt): JSONObject {
        val m = e.webExt
        return JSONObject()
            .put("id", e.row.id).put("name", e.row.name).put("version", e.row.version)
            .put("description", e.row.description).put("enabled", e.row.enabled)
            .put("type", "extension").put("installType", "normal")
            .put("mayDisable", true).put("mayEnable", true)
            .put("homepageUrl", e.row.sourceUrl ?: "")
            .put("icons", JSONArray())
            .put("permissions", JSONArray(m?.permissions.orEmpty()))
            .put("hostPermissions", JSONArray(m?.hostPermissions.orEmpty()))
            .put(
                "optionsUrl",
                m?.optionsPage?.takeIf(String::isNotBlank)
                    ?.let { "https://${e.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/$it" } ?: "",
            )
    }

    private fun historyJson(e: app.ember.browser.data.Entry): JSONObject = JSONObject()
        .put("id", e.id.toString()).put("url", e.url).put("title", e.title)
        .put("lastVisitTime", e.time).put("visitCount", e.visits.coerceAtLeast(1)).put("typedCount", 0)

    private fun bookmarkJson(e: app.ember.browser.data.Entry, index: Int): JSONObject = JSONObject()
        .put("id", e.id.toString()).put("parentId", "1").put("index", index)
        .put("title", e.title).put("url", e.url).put("dateAdded", e.time)

    /** Stored badge colour (JSON array text, #hex, rgb()/rgba()) as Chrome's [r,g,b,a]. */
    private fun badgeColorArray(stored: Any?): JSONArray {
        if (stored is JSONArray) return stored
        val s = (stored as? String)?.trim().orEmpty()
        if (s.isEmpty()) return JSONArray(listOf(0, 0, 0, 0))
        if (s.startsWith("#")) {
            val hex = s.removePrefix("#")
            fun part(i: Int, len: Int): Int =
                hex.substring(i, minOf(i + len, hex.length)).toIntOrNull(16)
                    ?.let { if (len == 1) it * 17 else it } ?: 0
            return when (hex.length) {
                3, 4 -> JSONArray(listOf(part(0, 1), part(1, 1), part(2, 1),
                    if (hex.length == 4) part(3, 1) else 255))
                6, 8 -> JSONArray(listOf(part(0, 2), part(2, 2), part(4, 2),
                    if (hex.length == 8) part(6, 2) else 255))
                else -> JSONArray(listOf(0, 0, 0, 0))
            }
        }
        val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(s).map { it.value.toDoubleOrNull() ?: 0.0 }.toList()
        if (nums.size < 3) return JSONArray(listOf(0, 0, 0, 0))
        val a = when {
            nums.size < 4 -> 255
            nums[3] <= 1.0 -> (nums[3] * 255).toInt()
            else -> nums[3].toInt()
        }
        return JSONArray(listOf(
            nums[0].toInt().coerceIn(0, 255), nums[1].toInt().coerceIn(0, 255),
            nums[2].toInt().coerceIn(0, 255), a.coerceIn(0, 255),
        ))
    }

    private fun handleWxExtraOp(
        ext: LoadedExt,
        op: String,
        args: JSONObject,
        replyProxy: JavaScriptReplyProxy,
        callId: Long,
        tabId: Long,
        incognito: Boolean,
        profileName: String?,
    ): Boolean {
        fun ok(v: Any?) = replyOkAny(replyProxy, callId, v)
        fun err(m: String) = replyErr(replyProxy, callId, m)
        when (op) {
            "wx.tabs.action" -> {
                val action = args.optString("action")
                // Omitted/null tabId = sender tab, or -1 (active tab) from
                // background/popup. An explicit id stays explicit: invalid
                // must error below, never act on the current tab.
                val tid = if (args.opt("tabId") is Number) args.optLong("tabId")
                    else if (tabId > 0L) tabId else -1L
                val props = args.optJSONObject("props") ?: JSONObject()
                if (action == "detectLanguage") {
                    val eval = onWxEvalInTab
                    if (eval == null) ok("") else eval(tid, "(document.documentElement.lang||navigator.language||'')") { raw ->
                        ok(runCatching { JSONArray("[$raw]").optString(0) }.getOrDefault(""))
                    }
                    return true
                }
                val url = props.optString("url")
                val host = hostOf(url)
                if (action == "update" && host != null && host.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)) {
                    val target = byId[host.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)]
                    val tabKnown = tid == -1L || onWxTabsQuery?.invoke(false, true)
                        ?.let { arr -> (0 until arr.length()).any { arr.optJSONObject(it)?.optLong("id") == tid } }
                        ?: true
                    if (target != null && !tabKnown) {
                        err("No tab with id: $tid")
                        return true
                    }
                    if (target != null) {
                        val path = runCatching {
                            val u = URI(url)
                            u.path?.trimStart('/').orEmpty() +
                                (u.rawQuery?.let { "?$it" } ?: "") +
                                (u.rawFragment?.let { "#$it" } ?: "")
                        }.getOrNull().orEmpty()
                        main.post { onWxOpenExtPage?.invoke(target, path) }
                        ok(JSONObject().put("id", tid).put("url", url).put("active", true))
                        return true
                    }
                }
                val cb = onWxTabAction
                if (cb == null) err("Tabs unavailable") else {
                    val result = cb(action, tid, props)
                    if (result == null) err("No tab with id: $tid") else ok(result)
                }
            }

            "wx.tabs.capture" -> {
                val tid = if (args.opt("tabId") is Number) args.optLong("tabId")
                    else if (tabId > 0L) tabId else -1L
                val format = args.optString("format", "jpeg")
                val quality = args.optInt("quality", 80)
                val dataUrl = onWxCaptureTab?.invoke(tid, format, quality)
                if (dataUrl == null) err("Capture failed") else ok(dataUrl)
            }

            "wx.tabs.get" -> {
                val tid = args.optLong("tabId", tabId)
                val raw = onWxTabsQuery?.invoke(false, incognito && ext.row.incognito) ?: JSONArray()
                var found: JSONObject? = null
                for (i in 0 until raw.length()) {
                    val o = raw.optJSONObject(i) ?: continue
                    if (o.optLong("id") == tid) { found = o; break }
                }
                if (found == null) err("No tab with id: $tid") else ok(found)
            }

            "wx.cookies.get", "wx.cookies.getAll", "wx.cookies.set", "wx.cookies.remove" -> rpcIo.execute {
                val d = args.optJSONObject("details") ?: args
                val storeIncog = d.optString("storeId").contains("incognito") || incognito
                val cm = cookieManagerFor(storeIncog, if (storeIncog) null else profileName)
                if (cm == null) { err("Cookies unavailable"); return@execute }
                fun cookieObj(name: String, value: String, url: String): JSONObject = JSONObject()
                    .put("name", name).put("value", value)
                    .put("domain", hostOf(url) ?: d.optString("domain"))
                    .put("hostOnly", true).put("path", d.optString("path", "/").ifEmpty { "/" })
                    .put("secure", url.startsWith("https://", true))
                    .put("httpOnly", false).put("session", true)
                    .put("storeId", if (storeIncog) "incognito" else "0")
                fun parseFor(url: String): List<Pair<String, String>> =
                    cm.getCookie(url).orEmpty().split(';').mapNotNull { part ->
                        val kv = part.trim().split('=', limit = 2)
                        if (kv.size == 2 && kv[0].isNotEmpty()) kv[0] to kv[1] else null
                    }
                when (op) {
                    "wx.cookies.get" -> {
                        val url = d.optString("url")
                        val name = d.optString("name")
                        val hit = parseFor(url).firstOrNull { it.first == name }
                        ok(hit?.let { cookieObj(it.first, it.second, url) })
                    }
                    "wx.cookies.getAll" -> {
                        val url = d.optString("url").ifEmpty {
                            val dom = d.optString("domain").trimStart('.')
                            if (dom.isEmpty()) "" else "https://$dom/"
                        }
                        val nameFilter = d.optString("name")
                        val out = JSONArray()
                        if (url.isNotEmpty()) {
                            for ((n, v) in parseFor(url)) {
                                if (nameFilter.isEmpty() || n == nameFilter) out.put(cookieObj(n, v, url))
                            }
                        }
                        ok(out)
                    }
                    "wx.cookies.set" -> {
                        val url = d.optString("url")
                        val name = d.optString("name")
                        val sb = StringBuilder("$name=${d.optString("value")}")
                        d.optString("domain").takeIf(String::isNotEmpty)?.let { sb.append("; Domain=$it") }
                        sb.append("; Path=").append(d.optString("path", "/").ifEmpty { "/" })
                        if (d.optBoolean("secure", url.startsWith("https://", true))) sb.append("; Secure")
                        if (d.optBoolean("httpOnly", false)) sb.append("; HttpOnly")
                        if (d.has("expirationDate")) {
                            val expMs = (d.optDouble("expirationDate") * 1000).toLong()
                            val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                                .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
                            sb.append("; Expires=").append(fmt.format(java.util.Date(expMs)))
                        }
                        cm.setCookie(url, sb.toString())
                        cm.flush()
                        ok(cookieObj(name, d.optString("value"), url)
                            .put("secure", d.optBoolean("secure", url.startsWith("https://", true)))
                            .put("httpOnly", d.optBoolean("httpOnly", false))
                            .put("session", !d.has("expirationDate")))
                    }
                    else -> { // remove
                        val url = d.optString("url")
                        val name = d.optString("name")
                        cm.setCookie(url, "$name=; Max-Age=0; Path=${d.optString("path", "/").ifEmpty { "/" }}")
                        cm.flush()
                        ok(JSONObject().put("url", url).put("name", name)
                            .put("storeId", if (storeIncog) "incognito" else "0"))
                    }
                }
            }

            "wx.downloads.download" -> {
                val o = args.optJSONObject("options") ?: args
                val url = o.optString("url").trim()
                if (!ExtMeta.isHttpUrl(url) && !url.startsWith("data:") && !url.startsWith("blob:")) {
                    err("Invalid download URL"); return true
                }
                val id = wxDownloadSeq.incrementAndGet()
                val filename = ExtMeta.sanitizeDownloadFilename(o.optString("filename"))
                val item = JSONObject()
                    .put("id", id).put("extId", ext.row.id).put("url", url)
                    .put("finalUrl", url).put("filename", filename ?: "")
                    .put("state", "in_progress").put("paused", false).put("exists", true)
                    .put("startTime", java.time.Instant.now().toString())
                    .put("totalBytes", -1).put("bytesReceived", 0)
                    .put("mime", "").put("danger", "safe").put("incognito", incognito)
                    .put("referrer", "").put("error", "")
                wxDownloads[id] = item
                // method/headers/body/saveAs cannot ride DownloadManager: plain GET approx.
                main.post { onDownloadRequest?.invoke(tabId, url, filename) }
                main.postDelayed({
                    wxDownloads[id]?.let { it.put("state", "complete").put("endTime", java.time.Instant.now().toString()) }
                    pushToExtContexts(
                        ext, JSONObject().put("push", "wx.downloads.changed")
                            .put("delta", JSONObject().put("id", id)
                                .put("state", JSONObject().put("previous", "in_progress").put("current", "complete"))),
                    )
                }, 2_000L)
                ok(id)
            }

            "wx.downloads.search" -> {
                val q = args.optJSONObject("query") ?: args
                val out = JSONArray()
                for (item in wxDownloads.values.sortedBy { it.optLong("id") }) {
                    if (item.optString("extId") != ext.row.id) continue
                    if (q.has("id") && item.optLong("id") != q.optLong("id")) continue
                    if (q.optString("state").isNotEmpty() && item.optString("state") != q.optString("state")) continue
                    if (q.optString("url").isNotEmpty() && !item.optString("url").contains(q.optString("url"))) continue
                    if (q.optString("filename").isNotEmpty() &&
                        !item.optString("filename").contains(q.optString("filename"))) continue
                    out.put(JSONObject(item.toString()).apply { remove("extId") })
                }
                val limit = q.optInt("limit", 0)
                ok(if (limit in 1 until out.length()) JSONArray((0 until limit).map { out.get(it) }) else out)
            }

            "wx.downloads.pause", "wx.downloads.resume", "wx.downloads.cancel" -> {
                val item = wxDownloads[args.optLong("id")]
                    ?.takeIf { it.optString("extId") == ext.row.id }
                if (item == null) err("Invalid download id") else {
                    when (op) {
                        "wx.downloads.pause" -> item.put("paused", true)
                        "wx.downloads.resume" -> item.put("paused", false)
                        else -> item.put("state", "interrupted").put("error", "USER_CANCELED")
                    }
                    ok(true)
                }
            }

            "wx.downloads.erase" -> {
                val q = args.optJSONObject("query") ?: args
                val erased = JSONArray()
                for (item in wxDownloads.values.toList()) {
                    if (item.optString("extId") != ext.row.id) continue
                    if (q.has("id") && item.optLong("id") != q.optLong("id")) continue
                    if (q.optString("state").isNotEmpty() && item.optString("state") != q.optString("state")) continue
                    wxDownloads.remove(item.optLong("id"))
                    erased.put(item.optLong("id"))
                }
                ok(erased)
            }

            "wx.notifications.create", "wx.notifications.update" -> {
                val nid = args.optString("id").ifEmpty { randomHex(6) }
                val options = args.optJSONObject("options") ?: JSONObject()
                wxNotifications.getOrPut(ext.row.id) { ConcurrentHashMap() }[nid] = options
                val title = ExtMeta.sanitizeNotifyText(options.optString("title"), 60)
                    .ifEmpty { ExtMeta.sanitizeNotifyText(ext.row.name, 60) }
                val text = ExtMeta.sanitizeNotifyText(options.optString("message"), 140)
                main.post { onNotificationRequest?.invoke(title, text) }
                ok(nid)
            }

            "wx.notifications.clear" -> {
                val removed = wxNotifications[ext.row.id]?.remove(args.optString("id")) != null
                ok(removed)
            }

            "wx.notifications.getAll" -> {
                val out = JSONObject()
                wxNotifications[ext.row.id]?.forEach { (k, v) -> out.put(k, v) }
                ok(out)
            }

            "wx.contextMenus.create" -> {
                val props = args.optJSONObject("props") ?: args.optJSONObject("options") ?: args
                val mid = props.optString("id").ifEmpty { randomHex(6) }
                rpcIo.execute {
                    updateWxState(ext.row.id) { st ->
                        val items = st.optJSONArray("contextMenus") ?: JSONArray()
                        val kept = JSONArray()
                        for (i in 0 until items.length()) {
                            val it = items.optJSONObject(i) ?: continue
                            if (it.optString("id") != mid) kept.put(it)
                        }
                        kept.put(JSONObject(props.toString()).put("id", mid))
                        st.put("contextMenus", kept)
                    }
                    wxContextMenuCache.remove(ext.row.id)
                    ok(mid)
                }
            }

            "wx.contextMenus.update" -> rpcIo.execute {
                val mid = args.optString("id")
                val props = args.optJSONObject("props") ?: args.optJSONObject("options") ?: JSONObject()
                var found = false
                updateWxState(ext.row.id) { st ->
                    val items = st.optJSONArray("contextMenus") ?: JSONArray()
                    for (i in 0 until items.length()) {
                        val it = items.optJSONObject(i) ?: continue
                        if (it.optString("id") == mid) {
                            found = true
                            val keys = props.keys()
                            while (keys.hasNext()) { val k = keys.next(); it.put(k, props.get(k)) }
                        }
                    }
                    st.put("contextMenus", items)
                }
                wxContextMenuCache.remove(ext.row.id)
                if (found) ok(true) else err("Cannot find menu item with id $mid")
            }

            "wx.contextMenus.remove" -> rpcIo.execute {
                val mid = args.optString("id")
                var found = false
                updateWxState(ext.row.id) { st ->
                    val items = st.optJSONArray("contextMenus") ?: JSONArray()
                    val kept = JSONArray()
                    for (i in 0 until items.length()) {
                        val it = items.optJSONObject(i) ?: continue
                        if (it.optString("id") == mid) found = true else kept.put(it)
                    }
                    st.put("contextMenus", kept)
                }
                wxContextMenuCache.remove(ext.row.id)
                if (found) ok(true) else err("Cannot find menu item with id $mid")
            }

            "wx.contextMenus.removeAll" -> rpcIo.execute {
                updateWxState(ext.row.id) { it.put("contextMenus", JSONArray()) }
                wxContextMenuCache.remove(ext.row.id)
                ok(true)
            }

            "wx.management.getAll" -> ok(JSONArray(loadedList.map { extInfoJson(it) }))
            "wx.management.getSelf" -> ok(extInfoJson(ext))
            "wx.management.setEnabled" -> {
                val targetId = args.optString("id")
                if (byId[targetId] == null) err("No extension with id $targetId") else rpcIo.execute {
                    setEnabled(targetId, args.optBoolean("enabled", true))
                    main.post { onDocStartStorageChanged?.invoke(targetId, incognito) }
                    ok(true)
                }
            }
            "wx.management.uninstall" -> {
                val targetId = args.optString("id")
                if (byId[targetId] == null) err("No extension with id $targetId") else rpcIo.execute {
                    uninstall(targetId)
                    main.post { onDocStartStorageChanged?.invoke(targetId, incognito) }
                    ok(true)
                }
            }
            "wx.management.uninstallSelf" -> {
                ok(true)
                main.postDelayed({ rpcIo.execute { uninstall(ext.row.id) } }, 300L)
            }

            "wx.history.search" -> rpcIo.execute {
                val q = args.optJSONObject("query") ?: args
                val max = q.optInt("maxResults", 100).coerceIn(1, 1000)
                val start = q.optLong("startTime", 0L)
                val end = q.optLong("endTime", Long.MAX_VALUE)
                val out = JSONArray()
                for (e in Db.history(q.optString("text"), 1000)) {
                    if (e.time < start || e.time > end) continue
                    out.put(historyJson(e))
                    if (out.length() >= max) break
                }
                ok(out)
            }

            "wx.history.getVisits" -> rpcIo.execute {
                val url = (args.optJSONObject("details") ?: args).optString("url")
                val hit = Db.history("", 1000).firstOrNull { it.url == url }
                ok(if (hit == null) JSONArray() else JSONArray().put(
                    JSONObject().put("id", hit.id.toString()).put("visitId", hit.id.toString())
                        .put("visitTime", hit.time).put("referringVisitId", "0")
                        .put("transition", "link"),
                ))
            }

            "wx.history.addUrl" -> rpcIo.execute {
                val url = (args.optJSONObject("details") ?: args).optString("url")
                if (url.startsWith("http")) Db.addVisit(url, url)
                ok(true)
            }

            "wx.history.deleteUrl" -> rpcIo.execute {
                val url = (args.optJSONObject("details") ?: args).optString("url")
                Db.history("", 1000).firstOrNull { it.url == url }?.let { Db.deleteHistory(it.id) }
                ok(true)
            }

            "wx.history.deleteRange" -> rpcIo.execute {
                val r = args.optJSONObject("range") ?: args
                val start = r.optLong("startTime", 0L)
                val end = r.optLong("endTime", Long.MAX_VALUE)
                for (e in Db.history("", 5000)) if (e.time in start..end) Db.deleteHistory(e.id)
                ok(true)
            }

            "wx.history.deleteAll" -> rpcIo.execute { Db.clearHistory(); ok(true) }

            "wx.bookmarks.getTree", "wx.bookmarks.getChildren", "wx.bookmarks.get",
            "wx.bookmarks.getSubTree",
            "wx.bookmarks.search", "wx.bookmarks.getRecent" -> rpcIo.execute {
                val all = Db.bookmarks()
                val nodes = all.mapIndexed { i, e -> bookmarkJson(e, i) }
                fun bar() = JSONObject().put("id", "1").put("parentId", "0").put("index", 0)
                    .put("title", "Bookmarks Bar").put("children", JSONArray(nodes))
                fun other() = JSONObject().put("id", "2").put("parentId", "0").put("index", 1)
                    .put("title", "Other Bookmarks").put("children", JSONArray())
                when (op) {
                    "wx.bookmarks.getTree" -> ok(JSONArray().put(
                        JSONObject().put("id", "0").put("title", "")
                            .put("children", JSONArray().put(bar()).put(other())),
                    ))
                    "wx.bookmarks.getSubTree" -> {
                        val id = args.optString("id")
                        val node = when (id) {
                            "0" -> JSONObject().put("id", "0").put("title", "")
                                .put("children", JSONArray().put(bar()).put(other()))
                            "1" -> bar()
                            "2" -> other()
                            else -> nodes.firstOrNull { it.optString("id") == id }
                        }
                        if (node == null) err("Can't find bookmark for id.") else ok(JSONArray().put(node))
                    }
                    "wx.bookmarks.getChildren" -> ok(when (args.optString("id")) {
                        "0" -> JSONArray().put(bar()).put(other())
                        "1" -> JSONArray(nodes)
                        else -> JSONArray()
                    })
                    "wx.bookmarks.get" -> {
                        val ids = when (val v = args.opt("ids") ?: args.opt("id")) {
                            is JSONArray -> strListOf(v)
                            is String -> listOf(v)
                            else -> emptyList()
                        }
                        val out = JSONArray()
                        for (id in ids) {
                            when (id) {
                                "0" -> out.put(JSONObject().put("id", "0").put("title", ""))
                                "1" -> out.put(bar())
                                "2" -> out.put(other())
                                else -> nodes.firstOrNull { it.optString("id") == id }?.let { out.put(it) }
                            }
                        }
                        ok(out)
                    }
                    "wx.bookmarks.getRecent" -> ok(JSONArray(
                        all.sortedByDescending { it.time }.take(args.optInt("count", 10).coerceIn(1, 100))
                            .mapIndexed { i, e -> bookmarkJson(e, i) },
                    ))
                    else -> { // search
                        val q = args.opt("query")
                        val text = when (q) {
                            is String -> q
                            is JSONObject -> q.optString("query").ifEmpty { q.optString("title") }
                            else -> args.optString("query")
                        }
                        val urlQ = (q as? JSONObject)?.optString("url").orEmpty()
                        ok(JSONArray(all.filter {
                            (text.isEmpty() || it.title.contains(text, true) || it.url.contains(text, true)) &&
                                (urlQ.isEmpty() || it.url == urlQ)
                        }.mapIndexed { i, e -> bookmarkJson(e, i) }))
                    }
                }
            }

            "wx.bookmarks.create" -> rpcIo.execute {
                val b = args.optJSONObject("bookmark") ?: args
                val url = b.optString("url")
                val title = b.optString("title").ifEmpty { url }
                if (url.isEmpty()) { // folder approx: flat tree, nothing stored
                    ok(JSONObject().put("id", randomHex(4)).put("parentId", b.optString("parentId", "1"))
                        .put("title", title).put("children", JSONArray()))
                } else {
                    Db.addBookmark(url, title)
                    val hit = Db.bookmarks().firstOrNull { it.url == url }
                    ok(hit?.let { bookmarkJson(it, 0) } ?: JSONObject().put("title", title).put("url", url))
                }
            }

            "wx.bookmarks.remove", "wx.bookmarks.removeTree" -> rpcIo.execute {
                val bid = args.optString("id").toLongOrNull()
                if (bid != null) Db.deleteBookmark(bid)
                ok(true)
            }

            "wx.bookmarks.update" -> rpcIo.execute {
                val bid = args.optString("id").toLongOrNull()
                val changes = args.optJSONObject("changes") ?: JSONObject()
                val cur = bid?.let { id -> Db.bookmarks().firstOrNull { it.id == id } }
                if (bid != null && cur != null) {
                    Db.renameBookmark(
                        bid,
                        changes.optString("title").ifEmpty { cur.title },
                        changes.optString("url").ifEmpty { cur.url },
                    )
                }
                ok(cur?.let { bookmarkJson(it, 0) } ?: JSONObject())
            }

            "wx.bookmarks.move" -> rpcIo.execute {
                val bid = args.optString("id").toLongOrNull()
                val cur = bid?.let { id -> Db.bookmarks().firstOrNull { it.id == id } }
                ok(cur?.let { bookmarkJson(it, 0) } ?: JSONObject()) // flat tree: move is a no-op
            }

            "wx.topSites.get" -> rpcIo.execute {
                val seen = HashSet<String>()
                val out = JSONArray()
                for (e in Db.history("", 200)) {
                    val host = hostOf(e.url) ?: continue
                    if (!seen.add(host)) continue
                    out.put(JSONObject().put("url", e.url).put("title", e.title))
                    if (out.length() >= 20) break
                }
                ok(out)
            }

            "wx.sessions.getRecentlyClosed" -> ok(JSONArray())
            "wx.sessions.restore" -> ok(null)

            "wx.alarms.create" -> {
                val name = args.optString("name")
                val info = args.optJSONObject("info") ?: args
                // Chrome MV3 floor: a repeating alarm fires at most every 30 s.
                val period = info.optDouble("periodInMinutes", 0.0)
                    .let { if (it > 0.0) maxOf(it, 0.5) else it }
                val whenMs = when {
                    info.has("when") -> info.optLong("when")
                    info.has("delayInMinutes") ->
                        System.currentTimeMillis() + (info.optDouble("delayInMinutes") * 60_000).toLong()
                    period > 0 -> System.currentTimeMillis() + (period * 60_000).toLong()
                    else -> System.currentTimeMillis() + 60_000L
                }.coerceAtLeast(System.currentTimeMillis() + 250L)
                rpcIo.execute {
                    updateWxState(ext.row.id) { st ->
                        val alarms = st.optJSONObject("alarms") ?: JSONObject()
                        alarms.put(name, JSONObject().put("scheduledTime", whenMs).put("periodInMinutes", period))
                        st.put("alarms", alarms)
                    }
                    scheduleAlarm(ext.row.id, name, whenMs, period)
                    ok(true)
                }
            }

            "wx.alarms.clear" -> rpcIo.execute { ok(cancelAlarm(ext.row.id, args.optString("name"))) }

            "wx.alarms.clearAll" -> rpcIo.execute {
                val alarms = readWxState(ext.row.id).optJSONObject("alarms")
                val names = ArrayList<String>()
                alarms?.keys()?.forEachRemaining { names += it }
                names.forEach { cancelAlarm(ext.row.id, it) }
                ok(true)
            }

            "wx.alarms.get" -> {
                val name = args.optString("name")
                val info = readWxState(ext.row.id).optJSONObject("alarms")?.optJSONObject(name)
                ok(info?.let { alarmJson(name, it.optLong("scheduledTime"), it.optDouble("periodInMinutes", 0.0)) })
            }

            "wx.alarms.getAll" -> {
                val alarms = readWxState(ext.row.id).optJSONObject("alarms")
                val out = JSONArray()
                alarms?.keys()?.forEachRemaining { name ->
                    val info = alarms.optJSONObject(name) ?: return@forEachRemaining
                    out.put(alarmJson(name, info.optLong("scheduledTime"), info.optDouble("periodInMinutes", 0.0)))
                }
                ok(out)
            }

            "wx.permissions.remove" -> rpcIo.execute {
                val perms = args.optJSONObject("perms") ?: args
                val reqP = strListOf(perms.optJSONArray("permissions"))
                val reqO = strListOf(perms.optJSONArray("origins"))
                val (grantedP, grantedO) = grantedPerms(ext)
                updateWxState(ext.row.id) { st ->
                    st.put("grantedPerms", JSONArray(grantedP.filter { it !in reqP }))
                    st.put("grantedOrigins", JSONArray(grantedO.filter { it !in reqO }))
                }
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.permissions.removed")
                        .put("perms", JSONObject().put("permissions", JSONArray(reqP))
                            .put("origins", JSONArray(reqO))),
                )
                ok(true)
            }

            "wx.action.set" -> {
                val kind = args.optString("kind")
                val details = args.optJSONObject("details") ?: args
                val key = if (details.opt("tabId") is Number) details.optLong("tabId").toString() else "global"
                val state = wxActionState.getOrPut(ext.row.id) { JSONObject() }
                val slot = state.optJSONObject(key) ?: JSONObject().also { state.put(key, it) }
                val value: Any? = when (kind) {
                    "badgeText", "setBadgeText" -> details.optString("text").take(6)
                    "title", "setTitle" -> details.optString("title").take(80)
                    "popup", "setPopup" -> details.optString("popup")
                    "icon", "setIcon" -> details.optString("path").ifEmpty {
                        // Dict path {16:.., 32:..}: largest size wins.
                        val dict = details.optJSONObject("path")
                        dict?.keys()?.asSequence()
                            ?.mapNotNull { k -> k.toIntOrNull()?.let { it to dict.optString(k) } }
                            ?.filter { it.second.isNotEmpty() }
                            ?.maxByOrNull { it.first }?.second ?: ""
                    }
                    "enabled", "enable", "disable" ->
                        if (kind == "disable") false else details.optBoolean("enabled", true)
                    "badgeBackgroundColor", "badgeColor" -> details.opt("color")?.toString() ?: ""
                    "badgeTextColor" -> details.opt("color")?.toString() ?: ""
                    else -> details.opt("value")?.toString() ?: ""
                }
                // enable/disable are the same slot as setEnabled, or the
                // toolbar (and getEnabled) would never see a disable.
                val slotKey = when (kind) {
                    "enabled", "enable", "disable" -> "enabled"
                    else -> kind.removePrefix("set").replaceFirstChar { it.lowercase() }
                }
                slot.put(slotKey, value ?: "")
                if (key == "global") {
                    when (kind) {
                        "badgeText", "setBadgeText" -> wxActionBadges[ext.row.id] = value.toString()
                        "title", "setTitle" -> wxActionTitles[ext.row.id] = value.toString()
                    }
                }
                onActionStateChanged?.invoke()
                ok(true)
            }

            "wx.action.get" -> {
                val kind = args.optString("kind").removePrefix("get")
                    .replaceFirstChar { it.lowercase() }
                val details = args.optJSONObject("details") ?: args
                val state = wxActionState[ext.row.id]
                val tabSlot = if (details.opt("tabId") is Number) state?.optJSONObject(details.optLong("tabId").toString()) else null
                val globalSlot = state?.optJSONObject("global")
                val stored = tabSlot?.opt(kind) ?: globalSlot?.opt(kind)
                if (kind == "badgeColor" || kind == "badgeBackgroundColor") {
                    // Chrome returns [r,g,b,a]; stored form is the raw
                    // setBadgeBackgroundColor color (array/hex/rgb string).
                    ok(badgeColorArray(stored ?: tabSlot?.opt("badgeColor")
                        ?: tabSlot?.opt("badgeBackgroundColor")
                        ?: globalSlot?.opt("badgeColor")
                        ?: globalSlot?.opt("badgeBackgroundColor")))
                    return@handleWxExtraOp true
                }
                ok(stored ?: when (kind) {
                    "badgeText" -> wxActionBadges[ext.row.id].orEmpty()
                    "title" -> actionTitle(ext.row.id, ext.row.name)
                    "popup" -> ext.webExt?.action?.defaultPopup ?: ""
                    "icon" -> ext.webExt?.action?.defaultIcon ?: ext.webExt?.iconPath ?: ""
                    "enabled" -> true
                    "badgeColor" -> JSONArray(listOf(0, 0, 0, 0))
                    else -> ""
                })
            }

            "wx.action.getUserSettings" -> {
                ok(JSONObject().put("isOnToolbar", config(ext.row.id).pinned))
            }

            "wx.runtime.getContexts" -> {
                // Real open extension contexts from live proxies (content
                // scripts are not extension contexts); nothing hardcoded.
                val typeMap = mapOf(
                    "background" to "BACKGROUND", "popup" to "POPUP",
                    "options" to "TAB", "offscreen" to "OFFSCREEN_DOCUMENT",
                    "sidepanel" to "SIDE_PANEL",
                )
                val seen = HashSet<String>()
                val out = JSONArray()
                for (lp in proxies[ext.row.id]?.values.orEmpty()) {
                    val type = typeMap[lp.ctx] ?: continue
                    if (!seen.add(lp.ctx + "|" + lp.tabId + "|" + lp.pageUrl)) continue
                    out.put(JSONObject()
                        .put("contextId", lp.frameKey)
                        .put("contextType", type)
                        .put("documentId", lp.frameKey)
                        .put("documentOrigin", lp.sourceOrigin)
                        .put("documentUrl", lp.pageUrl)
                        .put("frameId", if (lp.isTop) 0 else 1)
                        .put("incognito", lp.incognito)
                        .put("tabId", if (lp.tabId > 0L) lp.tabId else -1)
                        .put("windowId", 1))
                }
                ok(out)
            }

            "wx.action.openPopup" -> {
                val details = args.optJSONObject("options") ?: args.optJSONObject("details") ?: args
                val state = wxActionState[ext.row.id]
                val tabSlot = if (details.opt("tabId") is Number) state?.optJSONObject(details.optLong("tabId").toString()) else null
                // Per-tab setPopup("") means no popup on that tab: do not
                // fall through to the global/default popup.
                val path = when {
                    tabSlot != null && tabSlot.has("popup") -> tabSlot.optString("popup").takeIf(String::isNotEmpty)
                    else -> state?.optJSONObject("global")?.optString("popup")?.takeIf(String::isNotEmpty)
                        ?: ext.webExt?.action?.defaultPopup?.takeIf(String::isNotBlank)
                }
                val cb = onWxOpenActionPopup
                if (cb != null) main.post { cb(ext, path) }
                else if (path != null) main.post { onWxOpenExtPage?.invoke(ext, path) }
                ok(true)
            }

            "wx.runtime.reload" -> {
                WebExtBgHost.restart(ext)
                ok(true)
            }

            "wx.sidePanel.open" -> {
                val options = args.optJSONObject("options") ?: args
                val stored = readWxState(ext.row.id).optJSONObject("sidePanel")
                    ?.optJSONObject("options")?.optString("path").orEmpty()
                val path = options.optString("path").ifEmpty { stored }
                    .ifEmpty { ext.webExt?.sidePanelPath.orEmpty() }
                if (path.isEmpty()) err("No side panel path") else {
                    main.post { onWxOpenExtPage?.invoke(ext, path) }
                    ok(true)
                }
            }

            "wx.sidePanel.setOptions" -> rpcIo.execute {
                val options = args.optJSONObject("options") ?: args
                updateWxState(ext.row.id) { st ->
                    val sp = st.optJSONObject("sidePanel") ?: JSONObject()
                    sp.put("options", options)
                    st.put("sidePanel", sp)
                }
                ok(true)
            }

            "wx.sidePanel.getOptions" -> ok(
                readWxState(ext.row.id).optJSONObject("sidePanel")?.optJSONObject("options")
                    ?: JSONObject().put("path", ext.webExt?.sidePanelPath ?: "")
                        .put("enabled", ext.webExt?.sidePanelPath != null),
            )

            "wx.sidePanel.setPanelBehavior" -> rpcIo.execute {
                val behavior = args.optJSONObject("behavior") ?: args
                updateWxState(ext.row.id) { st ->
                    val sp = st.optJSONObject("sidePanel") ?: JSONObject()
                    sp.put("behavior", behavior)
                    st.put("sidePanel", sp)
                }
                ok(true)
            }

            "wx.sidePanel.getPanelBehavior" -> ok(
                readWxState(ext.row.id).optJSONObject("sidePanel")?.optJSONObject("behavior")
                    ?: JSONObject().put("openPanelOnActionClick", false),
            )

            "wx.sidePanel.close" -> {
                main.post { onWxCloseSidePanel?.invoke(ext) }
                ok(true)
            }

            "wx.page.close" -> {
                main.post { onWxCloseExtPage?.invoke(ext) }
                ok(true)
            }

            "wx.offscreen.create" -> {
                val options = args.optJSONObject("options") ?: args
                val rawUrl = options.optString("url")
                val ownPrefix = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/"
                val path = rawUrl.removePrefix(ownPrefix).trimStart('/')
                if (path.isEmpty()) err("No offscreen URL") else {
                    rpcIo.execute {
                        updateWxState(ext.row.id) { st ->
                            st.put("offscreen", JSONObject(options.toString()).put("path", path))
                        }
                    }
                    ok(WebExtBgHost.createOffscreen(ext, path))
                }
            }

            "wx.offscreen.has", "wx.offscreen.hasDocument" -> ok(WebExtBgHost.hasOffscreen(ext.row.id))
            "wx.offscreen.close", "wx.offscreen.closeDocument" -> ok(WebExtBgHost.closeOffscreen(ext.row.id))

            "wx.userScripts.register", "wx.userScripts.update" -> rpcIo.execute {
                val scripts = args.optJSONArray("scripts") ?: JSONArray()
                updateWxState(ext.row.id) { st ->
                    val cur = st.optJSONArray("registeredScripts") ?: JSONArray()
                    // Keyed by registry+id: a userScripts id must never
                    // overwrite a scripting entry with the same id.
                    val byIdMap = LinkedHashMap<String, JSONObject>()
                    for (i in 0 until cur.length()) {
                        cur.optJSONObject(i)?.let {
                            val src = if (it.optString("source") == "userScripts") "userScripts" else "scripting"
                            byIdMap[src + "|" + it.optString("id")] = it
                        }
                    }
                    for (i in 0 until scripts.length()) {
                        val sc = scripts.optJSONObject(i) ?: continue
                        val id = sc.optString("id").takeIf(String::isNotEmpty) ?: continue
                        val files = ArrayList<String>()
                        val inline = StringBuilder()
                        val jsArr = sc.optJSONArray("js")
                        if (jsArr != null) for (j in 0 until jsArr.length()) {
                            val entry = jsArr.optJSONObject(j) ?: continue
                            entry.optString("file").takeIf(String::isNotEmpty)?.let { files += it }
                            entry.optString("code").takeIf(String::isNotEmpty)?.let {
                                if (inline.isNotEmpty()) inline.append("\n;\n")
                                inline.append(it)
                            }
                        }
                        val world = sc.optString("world", "USER_SCRIPT")
                        val entry = JSONObject()
                            .put("id", id)
                            .put("matches", sc.optJSONArray("matches") ?: JSONArray())
                            .put("excludeMatches", sc.optJSONArray("excludeMatches") ?: JSONArray())
                            .put("js", JSONArray(files))
                            .put("css", JSONArray())
                            .put("runAt", sc.optString("runAt", "document_idle"))
                            .put("allFrames", sc.optBoolean("allFrames", false))
                            .put("world", if (world.equals("MAIN", true)) "MAIN" else "ISOLATED")
                            .put("userWorld", world)
                            .put("inlineCode", inline.toString())
                            .put("includeGlobs", sc.optJSONArray("includeGlobs") ?: JSONArray())
                            .put("excludeGlobs", sc.optJSONArray("excludeGlobs") ?: JSONArray())
                            .put("matchAboutBlank", sc.optBoolean("matchAboutBlank", false))
                            .put("matchOriginAsFallback", sc.optBoolean("matchOriginAsFallback", false))
                            .put("persistAcrossSessions", sc.optBoolean("persistAcrossSessions", true))
                            .put("source", "userScripts")
                        val mapKey = "userScripts|$id"
                        if (op == "wx.userScripts.update" && mapKey in byIdMap) {
                            val merged = JSONObject(byIdMap.getValue(mapKey).toString())
                            val keys = entry.keys()
                            while (keys.hasNext()) { val k = keys.next(); merged.put(k, entry.get(k)) }
                            byIdMap[mapKey] = merged
                        } else byIdMap[mapKey] = entry
                    }
                    st.put("registeredScripts", JSONArray(byIdMap.values.toList()))
                }
                scheduleDocStartRefresh(ext.row.id, incognito)
                ok(true)
            }

            "wx.userScripts.get" -> {
                val filter = args.optJSONObject("filter") ?: args
                val ids = strListOf(filter.optJSONArray("ids")).toSet()
                val all = registeredScripts(ext)
                val out = JSONArray()
                for (i in 0 until all.length()) {
                    val sc = all.optJSONObject(i) ?: continue
                    if (sc.optString("source") != "userScripts") continue
                    if (ids.isNotEmpty() && sc.optString("id") !in ids) continue
                    out.put(sc)
                }
                ok(out)
            }

            "wx.userScripts.unregister" -> rpcIo.execute {
                val filter = args.optJSONObject("filter") ?: args
                val ids = strListOf(filter.optJSONArray("ids")).toSet()
                updateWxState(ext.row.id) { st ->
                    val cur = st.optJSONArray("registeredScripts") ?: JSONArray()
                    val kept = JSONArray()
                    for (i in 0 until cur.length()) {
                        val sc = cur.optJSONObject(i) ?: continue
                        val isUser = sc.optString("source") == "userScripts"
                        if (isUser && (ids.isEmpty() || sc.optString("id") in ids)) continue
                        kept.put(sc)
                    }
                    st.put("registeredScripts", kept)
                }
                scheduleDocStartRefresh(ext.row.id, incognito)
                ok(true)
            }

            "wx.userScripts.configureWorld" -> rpcIo.execute {
                val props = args.optJSONObject("properties") ?: args
                val worldId = props.optString("worldId", "default")
                updateWxState(ext.row.id) { st ->
                    val worlds = st.optJSONObject("userScriptWorlds") ?: JSONObject()
                    worlds.put(worldId, props)
                    st.put("userScriptWorlds", worlds)
                }
                ok(true)
            }

            "wx.search.query" -> {
                val text = args.optString("text")
                if (text.isBlank()) err("Empty search text") else {
                    val disposition = args.optString("disposition", "NEW_TAB")
                    main.post { onWxSearchQuery?.invoke(text, disposition) }
                    ok(true)
                }
            }

            "wx.tts.speak" -> {
                val utterance = args.optString("utterance")
                val options = args.optJSONObject("options") ?: JSONObject()
                main.post { speakTts(utterance, options) }
                ok(true)
            }

            "wx.tts.stop" -> {
                main.post { runCatching { tts?.stop() } }
                ok(true)
            }

            "wx.tts.getVoices" -> {
                val out = JSONArray()
                runCatching {
                    tts?.voices?.forEach { v ->
                        out.put(JSONObject().put("voiceName", v.name)
                            .put("lang", v.locale?.toLanguageTag() ?: "")
                            .put("gender", "").put("eventTypes", JSONArray()))
                    }
                }
                ok(out)
            }

            "wx.webRequest.register" -> {
                val stage = args.optString("stage")
                if (stage.isEmpty()) err("No stage") else {
                    val stageRegs = wxWebRequestRegs.getOrPut(ext.row.id) { ConcurrentHashMap() }
                        .getOrPut(stage) { JSONArray() }
                    synchronized(stageRegs) {
                        val entry = JSONObject(args.toString())
                        var dup = false
                        for (i in 0 until stageRegs.length()) {
                            if (stageRegs.optJSONObject(i)?.toString() == entry.toString()) dup = true
                        }
                        if (!dup) stageRegs.put(entry)
                    }
                    WebExtBgHost.touch(ext.row.id)
                    ok(true)
                }
            }

            "wx.webRequest.unregister" -> {
                val stage = args.optString("stage")
                if (stage.isEmpty()) wxWebRequestRegs.remove(ext.row.id)
                else wxWebRequestRegs[ext.row.id]?.remove(stage)
                ok(true)
            }

            "wx.scripting.result" -> {
                val execId = args.optString("execId")
                wxScriptingPending.remove(execId)?.let { pending ->
                    pending.result = args.opt("result")
                    pending.error = if (args.optBoolean("ok", true)) null
                        else args.optString("error", "Script error")
                    pending.latch.countDown()
                }
                ok(true)
            }

            else -> return false
        }
        return true
    }

    private fun speakTts(utterance: String, options: JSONObject) {
        if (utterance.isBlank()) return
        val applyAndSpeak = {
            tts?.let { engine ->
                val rate = options.optDouble("rate", 1.0).toFloat().coerceIn(0.1f, 3f)
                val pitch = options.optDouble("pitch", 1.0).toFloat().coerceIn(0.1f, 3f)
                engine.setSpeechRate(rate)
                engine.setPitch(pitch)
                options.optString("lang").takeIf(String::isNotEmpty)?.let { lang ->
                    runCatching { engine.language = java.util.Locale.forLanguageTag(lang) }
                }
                val mode = if (options.optBoolean("enqueue", false)) {
                    TextToSpeech.QUEUE_ADD
                } else TextToSpeech.QUEUE_FLUSH
                engine.speak(utterance, mode, null, "wx-${System.currentTimeMillis()}")
            }
            Unit
        }
        if (tts != null && ttsReady) { applyAndSpeak(); return }
        ttsPending += applyAndSpeak
        if (tts == null) {
            tts = runCatching {
                TextToSpeech(appCtx) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) {
                        val queued = ttsPending.toList()
                        ttsPending.clear()
                        queued.forEach { it() }
                    }
                }
            }.getOrNull()
        }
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

    /** Fetch a remote `.crx`/`.xpi`/`.zip` package over HTTPS with SSRF IP pinning and size cap. */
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
                // An update arriving without store identity (file import,
                // download link) must not erase it: AMO update resolution
                // needs the guid, or it falls back to the old versioned URL.
                if (m.storeId.isNullOrBlank()) existing?.webExt?.storeId?.let { put("storeId", it) }
                if (m.identityId.isNullOrBlank()) existing?.webExt?.identityId?.let { put("identityId", it) }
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
            // User config/grants/dynamic rules live in wx-state.json: carry
            // across the swap. A failed copy must fail the commit (rolled
            // back below), not silently reset the user's settings.
            try {
                val oldState = File(oldDir, "wx-state.json")
                if (oldState.isFile) oldState.copyTo(File(dir, "wx-state.json"), overwrite = true)
                Db.upsertExtension(row)
            } catch (t: Throwable) {
                // Roll the directory swap back so files and DB stay in step.
                val failedDir = File(extRoot, ".old_failed_${id}_${randomHex(4)}")
                if (dir.exists()) dir.renameTo(failedDir)
                if (oldDir.exists()) oldDir.renameTo(dir)
                failedDir.deleteRecursively()
                throw t
            }
            oldDir.deleteRecursively()
            bundleCache.keys.removeIf { it.startsWith("$id|") }
            dnrStaticCache.keys.removeIf { it.startsWith("$id|") }
            registeredMatchCache.remove(id)
            configCache.remove(id)
            if (existing != null) {
                // Chrome clears session state on update; stale session made
                // uBO Lite skip startSession and half-apply the new version.
                wxSessionStorage.remove(id to false)
                wxSessionStorage.remove(id to true)
                dnrSessionRules.remove(id)
                wxWebRequestRegs.remove(id)
                wakeInterests.remove(id)
                dnrBadgeCounts.keys.removeIf { it.first == id }
            }
            reloadFromDb()
            val loaded = byId[id] ?: error("Package vanished after reload")
            // An update must run the new background code, not the old host.
            if (existing != null && running(loaded)) WebExtBgHost.restart(loaded)
            return loaded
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
                incognito = incognito,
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
                val oldState = File(oldDir, "wx-state.json")
                if (oldState.isFile) oldState.copyTo(File(dir, "wx-state.json"), overwrite = true)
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
        configCache.remove(id)
        wxActionBadges.remove(id)
        wxActionTitles.remove(id)
        notifyLastMs.remove(id)
        connectLockMap.remove(id)
        activeXhrs.keys.removeIf { it.startsWith("$id:") }
        compilingStylus.remove(id)
        runtimeMissingApis.remove(id)
        runtimeErrors.remove(id)
        incogConnectDecisions.keys.removeIf { it.startsWith("$id:") }
        dnrStaticCache.keys.removeIf { it.startsWith("$id|") }
        dnrSessionRules.remove(id)
        dnrMatched.remove(id)
        wxNotifications.remove(id)
        wxActionState.remove(id)
        wxWebRequestRegs.remove(id)
        wxContextMenuCache.remove(id)
        wxDownloads.values.removeIf { it.optString("extId") == id }
        wxAlarmRunnables.keys.filter { it.startsWith("$id|") }.forEach { k ->
            wxAlarmRunnables.remove(k)?.let { main.removeCallbacks(it) }
            wxAlarmTimes.remove(k)
        }
        WebExtBgHost.closeOffscreen(id)
        bgStartupFired.remove(id)
        wxInstalledPending.remove(id)
        bgWakeQueue.remove(id)
        wakeInterests.remove(id)
        menus.values.forEach { list -> synchronized(list) { list.removeAll { it.extId == id } } }
        File(extRoot, id).deleteRecursively()
        reloadFromDb()
    }

    fun clearIncognitoStorage() {
        cancelDocStartRefreshes(extIdSuffix = ":true")
        incogStorage.clear()
        wxSessionStorage.keys.removeIf { it.second }
        incogConnectDecisions.clear()
        for (extId in proxies.keys.toList()) {
            pruneProxies(extId) { it.incognito }
        }
    }

    fun removeBgProxy(extId: String) {
        // Host instance is gone (stop/sleep/crash): its readiness mark must
        // not carry into the next instance's boot window.
        wxWrReady.remove(extId)
        pruneProxies(extId) { it.tabId == ExtMeta.BG_HOST_TAB_ID }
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

    fun attach(w: WebView, tab: Tab, docStartSupported: Boolean, profileNameOverride: String? = null) {
        val profileName = profileNameOverride ?: profileNameResolver?.invoke(tab)
        // Pre-read extension bundles and storage outside `lock` so I/O never stalls other tabs/detach.
        val active = if (tab.noExtensions) emptyList()
            else loadedList.filter { running(it) && (!tab.incognito || it.row.incognito) }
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
        // Old WebView without isolated worlds: ISOLATED content scripts ride the
        // page world with their shim, or webextensions silently never run there.
        val fallbackWxJs = if (active.isNotEmpty() && webMsgOk && !useIso) {
            active.filter { it.kind == "webext" }
                .mapNotNull { buildWebExtContentBundle(it, worldFilter = "ISOLATED", includeApiShim = true, bridgeName = PAGE_BRIDGE) }
        } else emptyList()
        val pageSpecs = pageExts.mapNotNull { buildSpec(it, tab.incognito) }
        val combinedPageJs = if (pageSpecs.isNotEmpty() || mainWorldWxJs.isNotEmpty() || fallbackWxJs.isNotEmpty()) {
            buildString {
                if (pageSpecs.isNotEmpty()) {
                    append(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = pageSpecs))
                    append('\n')
                }
                for (wxJs in fallbackWxJs) append(wxJs).append('\n')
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

            // Register attached state before binding any listener (upstream),
            // and bind a listener for every isolated extension, bundle or not:
            // one that registers content scripts later (scripting API) needs
            // the bridge already bound, or its scripts run with dead chrome.* APIs.
            attached[w] = state
            for (ext in isoExts) {
                runCatching {
                    val world = WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}")
                    val rules = effectiveOriginRules(ext)
                    WebViewCompat.addWebMessageListener(w, ISOLATED_BRIDGE, rules, world, makeListener(tab.id, tab.incognito, profileName, expectedExt = ext))
                    state.isolatedWorlds[ext.row.id] = world to ISOLATED_BRIDGE
                    state.isoListenerRules[ext.row.id] = rules
                }
            }
            for ((ext, js) in isoBundles) {
                runCatching {
                    val world = state.isolatedWorlds[ext.row.id]?.first
                        ?: WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}")
                    state.isoHandles[ext.row.id] = WebViewCompat.addJavaScriptOnEvent(
                        w, js, WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                        state.isoListenerRules[ext.row.id] ?: effectiveOriginRules(ext), world,
                    )
                }
            }

            // An extension page embedded in a web page (uBO's picker iframe,
            // a WAR document) runs in the tab's main world on the extension's
            // own origin and needs the chrome.* shim there, exactly like a
            // popup page. Bind it origin-restricted per extension: the shim
            // script and its bridge exist only on that ext's virtual origin,
            // never on web origins.
            if (docStartSupported) {
                for (ext in active) {
                    if (ext.kind != "webext") continue
                    val origin = "https://${ext.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
                    val bridge = WX_PAGE_BRIDGE + "_" + ext.row.id.replace(Regex("[^A-Za-z0-9_]"), "_")
                    val shimJs = buildExtensionPageShim(ext, contextKind = "options", bridgeName = bridge)
                        ?: continue
                    runCatching {
                        WebViewCompat.addWebMessageListener(
                            w, bridge, setOf(origin),
                            makeListener(tab.id, tab.incognito, profileName, expectedExt = ext),
                        )
                        state.extPageBridges += bridge
                        WebViewCompat.addDocumentStartJavaScript(w, shimJs, setOf(origin))?.let {
                            state.extPageHandles[ext.row.id] = it
                        }
                    }
                }
            }

            if (combinedPageJs != null) {
                if (pageSpecs.isNotEmpty() || fallbackWxJs.isNotEmpty()) {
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
        if (tab.noExtensions) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val active = loadedList.filter { running(it) && (!tab.incognito || it.row.incognito) }
        if (active.isEmpty()) return
        val specs = active.mapNotNull { buildSpec(it, tab.incognito) }
        val wxJs = active.filter { it.kind == "webext" }.flatMap { ext ->
            listOfNotNull(
                buildWebExtContentBundle(ext, worldFilter = "ISOLATED", includeApiShim = true, bridgeName = PAGE_BRIDGE),
                buildWebExtContentBundle(ext, worldFilter = "MAIN", includeApiShim = false),
            )
        }
        if (specs.isEmpty() && wxJs.isEmpty()) return
        val js = buildString {
            if (specs.isNotEmpty()) {
                append(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = specs))
                append('\n')
            }
            for (m in wxJs) append(m).append('\n')
        }
        w.evaluateJavascript(js, null)
    }

    fun onPageStarted(tab: Tab) {
        val host = hostOf(tab.url)
        dnrSessionAllow.removeIf { it.startsWith("${tab.id}|") } // navigation: frame exception must re-win
        menus[tab.id]?.let { list -> synchronized(list) { list.clear() } }
        notifyTabEvent(tab, "loading")
    }

    fun onPageFinished(tab: Tab) = notifyTabEvent(tab, "complete")

    /** Push tabs.onUpdated + webNavigation events to background/popup contexts. */
    private fun notifyTabEvent(tab: Tab, status: String) {
        if (!tab.url.startsWith("http")) return
        forEachWebExt(tab) { ext ->
            val tabObj = tabJsonFor(tab, ext)
            val details = JSONObject().put("tabId", tab.id).put("frameId", 0)
                .put("parentFrameId", -1).put("url", tabObj.optString("url", ""))
                .put("transitionType", "link").put("timeStamp", System.currentTimeMillis())
            if (status == "loading") {
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.webNavigation.beforeNavigate")
                        .put("details", details),
                )
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.webNavigation.committed")
                        .put("details", JSONObject(details.toString())),
                )
            } else {
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.webNavigation.domContentLoaded")
                        .put("details", details),
                )
                pushToExtContexts(
                    ext, JSONObject().put("push", "wx.webNavigation.completed")
                        .put("details", JSONObject(details.toString())),
                )
            }
            pushToExtContexts(
                ext, JSONObject().put("push", "wx.tabs.updated").put("tabId", tab.id)
                    .put(
                        "changeInfo", JSONObject().put("status", status)
                            .put("url", tabObj.optString("url", "")),
                    )
                    .put("tab", tabObj),
            )
        }
    }

    fun detach(w: WebView) {
        synchronized(lock) {
            detachLocked(w, clearMenus = true)
        }
    }

    fun onTabClosed(tabId: Long) {
        uiHooksByTab.remove(tabId)
        menus.remove(tabId)
        dnrSessionAllow.removeIf { it.startsWith("$tabId|") }
        if (tabId > 0L) forEachWebExt(null) { ext ->
            pushToExtContexts(
                ext, JSONObject().put("push", "wx.tabs.removed").put("tabId", tabId)
                    .put("removeInfo", JSONObject().put("windowId", 1).put("isWindowClosing", false)),
            )
        }
        for (extId in proxies.keys.toList()) {
            pruneProxies(extId) { it.tabId == tabId }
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
            if (!running(ext)) return
            // (tabs loop below skips noExtensions tabs)
            val webMsgOk = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            if (!webMsgOk) return
            val useIso = isIsolatedWorldSupported()
            tabs.forEach { t ->
                if (t.noExtensions) return@forEach
                if (t.incognito != incognito) return@forEach
                val w = t.webView ?: return@forEach
                if (t.incognito && !ext.row.incognito) return@forEach
                val st = attached[w] ?: return@forEach
                if (useIso && !ext.runsInPageWorld) {
                    st.isoHandles.remove(ext.row.id)?.let { runCatching { it.remove() } }
                    // MAIN-world entries ride the shared page handle: swap it too,
                    // keeping other extensions' page scripts intact.
                    if (ext.kind == "webext" && docStartSupported) {
                        // Rebuild the shared page handle with EVERY extension's
                        // MAIN bundle, not just this one, or the others vanish.
                        val mainJs = loadedList
                            .filter { running(it) && (!t.incognito || it.row.incognito) && it.kind == "webext" }
                            .mapNotNull { buildWebExtContentBundle(it, worldFilter = "MAIN", includeApiShim = false) }
                        val pageExts = loadedList.filter {
                            running(it) && (!t.incognito || it.row.incognito) && it.runsInPageWorld
                        }
                        val specs = pageExts.mapNotNull { buildSpec(it, t.incognito) }
                        st.pageHandle?.let { runCatching { it.remove() } }
                        st.pageHandle = null
                        if (mainJs.isNotEmpty() || specs.isNotEmpty()) {
                            val js = buildString {
                                if (specs.isNotEmpty()) {
                                    append(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = specs))
                                    append('\n')
                                }
                                for (m in mainJs) append(m).append('\n')
                            }
                            st.pageHandle = runCatching {
                                WebViewCompat.addDocumentStartJavaScript(w, js, setOf("*"))
                            }.getOrNull()
                        }
                    }
                    val rules = effectiveOriginRules(ext)
                    val existingWorld = st.isolatedWorlds[ext.row.id]?.first
                    val world = existingWorld
                        ?: WebViewCompat.getExecutionWorld(w, "osiris_ext_${ext.row.id}").also { wd ->
                            st.isolatedWorlds[ext.row.id] = wd to ISOLATED_BRIDGE
                        }
                    // Dynamic registration can widen/narrow origins after attach:
                    // the listener binding is origin-scoped, so rebind on change
                    // or the new origin's bridge stays dead until restart.
                    if (existingWorld == null || st.isoListenerRules[ext.row.id] != rules) {
                        runCatching { WebViewCompat.removeWebMessageListener(w, world, ISOLATED_BRIDGE) }
                        runCatching {
                            WebViewCompat.addWebMessageListener(w, ISOLATED_BRIDGE, rules, world, makeListener(t.id, t.incognito, profileNameResolver?.invoke(t), expectedExt = ext))
                        }
                        st.isoListenerRules[ext.row.id] = rules
                    }
                    val js = if (ext.kind == "webext") {
                        buildWebExtContentBundle(ext, worldFilter = "ISOLATED", includeApiShim = true)
                            ?: return@forEach
                    } else {
                        val spec = buildSpec(ext, t.incognito) ?: return@forEach
                        ExtMeta.buildScriptBundle(ISOLATED_BRIDGE, deleteFromWindow = false, specs = listOf(spec))
                    }
                    runCatching {
                        st.isoHandles[ext.row.id] = WebViewCompat.addJavaScriptOnEvent(
                            w, js, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, rules, world
                        )
                    }
                } else {
                    st.pageHandle?.let { runCatching { it.remove() } }
                    st.pageHandle = null
                    val pageExts = loadedList.filter { running(it) && (!t.incognito || it.row.incognito) && (!useIso || it.runsInPageWorld) }
                    val specs = pageExts.mapNotNull { buildSpec(it, t.incognito) }
                    val wxJs = if (!useIso) loadedList
                        .filter { running(it) && (!t.incognito || it.row.incognito) && it.kind == "webext" }
                        .mapNotNull { buildWebExtContentBundle(it, worldFilter = "ISOLATED", includeApiShim = true, bridgeName = PAGE_BRIDGE) }
                    else emptyList()
                    val mainJs = loadedList
                        .filter { running(it) && (!t.incognito || it.row.incognito) && it.kind == "webext" }
                        .mapNotNull { buildWebExtContentBundle(it, worldFilter = "MAIN", includeApiShim = false) }
                    if ((specs.isNotEmpty() || wxJs.isNotEmpty() || mainJs.isNotEmpty()) && docStartSupported) {
                        if (!st.pageBridgeBound) {
                            runCatching {
                                WebViewCompat.addWebMessageListener(w, PAGE_BRIDGE, setOf("*"), makeListener(t.id, t.incognito, profileNameResolver?.invoke(t), expectedExt = null))
                                st.pageBridgeBound = true
                            }
                        }
                        val js = buildString {
                            if (specs.isNotEmpty()) {
                                append(ExtMeta.buildScriptBundle(PAGE_BRIDGE, deleteFromWindow = true, specs = specs))
                                append('\n')
                            }
                            for (m in wxJs) append(m).append('\n')
                            for (m in mainJs) append(m).append('\n')
                        }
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
        prev.extPageHandles.values.forEach { runCatching { it.remove() } }
        prev.extPageHandles.clear()
        prev.extPageBridges.forEach { runCatching { WebViewCompat.removeWebMessageListener(w, it) } }
        prev.extPageBridges.clear()
        if (prev.pageBridgeBound) {
            runCatching { WebViewCompat.removeWebMessageListener(w, PAGE_BRIDGE) }
        }
        if (clearMenus) {
            menus.remove(prev.tabId)
            for (extId in proxies.keys.toList()) {
                pruneProxies(extId) { it.tabId == prev.tabId }
            }
        }
    }

    /** Toolbar tap on an extension with no popup: fire action.onClicked in its background. */
    fun fireActionClicked(ext: LoadedExt, tab: Tab?) {
        if (ext.kind != "webext" || !running(ext)) return
        grantClickAccess(ext, tab?.host)
        WebExtBgHost.ensureStarted(ext, force = true) // user tap revives a crash-capped host
        rpcIo.execute {
            awaitBgProxy(ext)
            pushToExtContexts(
                ext, JSONObject().put("push", "wx.action.clicked")
                    .put("tab", tab?.let { tabJsonFor(it, ext) } ?: JSONObject()),
            )
        }
    }

    fun menuCommands(tabId: Long): List<MenuCmd> =
        if (!Prefs.extensionsEnabled) emptyList()
        else menus[tabId]?.let { list -> synchronized(list) { list.toList() } } ?: emptyList()

    fun invokeMenuCommand(cmd: MenuCmd) {
        val ext = byId[cmd.extId]?.takeIf { running(it) } ?: return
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

    sealed class DnrOutcome {
        data object None : DnrOutcome()
        /** An allow/allowAllRequests rule won: skip the built-in adblock for this request too. */
        data object Allow : DnrOutcome()
        data class Response(val resp: WebResourceResponse) : DnrOutcome()
        /** An extension blocked a popup navigation: the caller closes the popup tab. */
        data object Blocked : DnrOutcome()
        /** An extension redirected a popup navigation: the caller loads [url] in the tab. */
        data class Redirect(val url: String) : DnrOutcome()
    }

    /**
     * Evaluate MV3 `declarativeNetRequest` rules (static + dynamic + session).
     * [popupFrom] non-null only for a page-opened tab's main-frame navigation
     * (the opener page URL): that navigation is a popup and an extension
     * block/redirect applies to it, exactly as in Chrome. An ordinary
     * main-frame navigation is still never blocked here.
     */
    fun interceptDnr(req: WebResourceRequest, pageUrl: String?, incognito: Boolean, tabId: Long = -1L,
                     popupFrom: String? = null, profileName: String? = null): DnrOutcome =
        runCatching { interceptDnrInner(req, pageUrl, incognito, tabId, popupFrom, profileName) }.getOrDefault(DnrOutcome.None)

    private fun interceptDnrInner(req: WebResourceRequest, pageUrl: String?, incognito: Boolean, tabId: Long,
                                  popupFrom: String?, profileName: String? = null): DnrOutcome {
        val popup = popupFrom != null && req.isForMainFrame
        val rules = if (incognito) dnrRulesIncog else dnrRulesNormal
        if (rules.all.isEmpty()) return DnrOutcome.None
        val urlStr = req.url?.toString() ?: return DnrOutcome.None
        if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) return DnrOutcome.None
        val resType = guessDnrResourceType(req, urlStr)
        // Initiator is the requesting frame (Referer), not always the top page:
        // iframe subresources were judged first/third-party against the top host.
        val initiatorUrl = popupFrom ?: req.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", true) }?.value
            ?.takeIf { it.startsWith("http") } ?: pageUrl
        fun judge(type: String) = WebExtDnr.evaluate(rules, urlStr, initiatorUrl, type, req.method, tabId.toInt(), topUrl = pageUrl) { extId ->
            // Another extension's allowAllRequests must not silence this one's
            // rules; only the granting extension is skipped for the frame.
            // Site access for a popup is judged on the opener site.
            !isExtSessionAllowed(extId, tabId, pageUrl) &&
                (byId[extId]?.let { siteAllowed(it, hostOf(popupFrom ?: pageUrl) ?: hostOf(urlStr)) } ?: false)
        }
        // A popup navigation is main_frame, and $popup/$document rules are
        // encoded for exactly that type — judge those first, so an explicit
        // allow (login/payment popup) wins. Generic block rules usually
        // exclude main_frame (so a typed page is never blanked); a popup to
        // a plain-rule ad host would slip past, so if no main_frame rule
        // decided, judge the generic rules as "other" — the same plain-rule
        // judgement the inbuilt popup gate makes.
        val destHost = hostOf(urlStr); val openerHost = hostOf(popupFrom)
        val sameSite = destHost != null && openerHost != null &&
            app.ember.browser.UserClient.siteKey(destHost) == app.ember.browser.UserClient.siteKey(openerHost)
        val decision = judge(resType).let {
            // Same-site popup (the site's own login/download tab) and a server
            // redirect hop (the landed site's own move, a domain change) are
            // judged by explicit main_frame rules only, never generic ones —
            // the same protection the inbuilt popup gate gives them. A
            // main_frame modifyHeaders win decides nothing about blocking
            // (it is dropped below), so it must not shield the popup from
            // the generic judgement either.
            if (popup && !sameSite && !req.isRedirect &&
                (it is WebExtDnr.Decision.None || it is WebExtDnr.Decision.ModifyHeaders)
            ) judge("other").let { g -> if (g is WebExtDnr.Decision.None) it else g } else it
        }
        return when (val d = decision) {
            is WebExtDnr.Decision.None -> DnrOutcome.None
            is WebExtDnr.Decision.Allow -> {
                recordDnrMatch(d.extId, d.ruleId, d.rulesetId, tabId)
                // Chrome: allowAllRequests is only valid on frame requests and
                // covers that frame's subtree; a subresource win must not open
                // the whole page, and the grant is scoped to this extension.
                if (d.allRequests && tabId > 0L && resType in setOf("main_frame", "sub_frame")) {
                    val host = hostOf(pageUrl) ?: hostOf(urlStr)
                    if (host != null) dnrSessionAllow += "$tabId|${d.extId}|$host"
                }
                DnrOutcome.Allow
            }
            is WebExtDnr.Decision.ModifyHeaders -> {
                recordDnrMatch(d.extId, d.ruleId, d.rulesetId, tabId)
                if (req.isForMainFrame) {
                    DnrOutcome.None
                } else {
                    fun ops(list: List<WebExtDnr.HeaderOp>) = list.map {
                        Triple(
                            it.header,
                            if (it.operation.equals("remove", true)) null else (it.value ?: ""),
                            it.operation.equals("append", true),
                        )
                    }
                    val reqOps = ops(d.requestHeaders)
                    val respOps = ops(d.responseHeaders)
                    fetchProxyResponse(
                        urlStr, req.method ?: "GET",
                        applyHeaderOps(req.requestHeaders.orEmpty(), reqOps),
                        respOps, incognito, profileName,
                    )?.let { DnrOutcome.Response(it) } ?: DnrOutcome.None
                }
            }
            is WebExtDnr.Decision.Block -> {
                recordDnrMatch(d.extId, d.ruleId, d.rulesetId, tabId)
                // An ordinary main frame is never blocked (same rule as the
                // built-in adblock): a generic rule matching the page itself
                // blanked the website. A popup's main frame is the ad page
                // itself, so the block applies and the caller closes the tab.
                when {
                    popup -> DnrOutcome.Blocked
                    req.isForMainFrame -> DnrOutcome.None
                    else -> DnrOutcome.Response(blockedResp(resType))
                }
            }
            is WebExtDnr.Decision.Redirect -> {
                recordDnrMatch(d.extId, d.ruleId, d.rulesetId, tabId)
                if (popup) {
                    // Navigate the popup tab to the redirect target (a local
                    // extension stub is served in place instead).
                    serveLocalDnrRedirect(d.extId, d.targetUrl, pageUrl, incognito)
                        ?.let { DnrOutcome.Response(it) }
                        ?: if (d.targetUrl != urlStr &&
                            (d.targetUrl.startsWith("https://", true) || d.targetUrl.startsWith("http://", true))
                        ) DnrOutcome.Redirect(d.targetUrl) else DnrOutcome.None
                } else if (req.isForMainFrame) DnrOutcome.None
                else serveLocalDnrRedirect(d.extId, d.targetUrl, pageUrl, incognito)
                    ?.let { DnrOutcome.Response(it) }
                    ?: if (!req.isForMainFrame &&
                        (d.targetUrl.startsWith("https://", true) || d.targetUrl.startsWith("http://", true))
                    ) {
                        fetchProxyResponse(
                            d.targetUrl, req.method ?: "GET",
                            req.requestHeaders.orEmpty(), incognito = incognito, profileName = profileName,
                        )?.let { DnrOutcome.Response(it) } ?: DnrOutcome.None
                    } else DnrOutcome.None
            }
        }
    }

    /** Evaluate DNR `upgradeScheme` / `redirect` rules for main-frame `shouldOverrideUrlLoading`. */
    fun dnrMainFrameRedirect(url: String, pageUrl: String?, incognito: Boolean): String? {
        val rules = if (incognito) dnrRulesIncog else dnrRulesNormal
        if (rules.all.isEmpty()) return null
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        val d = WebExtDnr.evaluate(rules, url, pageUrl, "main_frame") { extId ->
            byId[extId]?.let { siteAllowed(it, hostOf(pageUrl) ?: hostOf(url)) } ?: false
        } as? WebExtDnr.Decision.Redirect ?: return null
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
        if (ext == null || !running(ext) || (incognito && !ext.row.incognito)) return null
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

    /**
     * WebView doesn't report resource types. Sec-Fetch-Dest is the strongest
     * signal (empty dest = fetch/XHR, which extensionless ad scripts and API
     * calls used to fall through to "other" and miss $script/$xmlhttprequest
     * DNR + webRequest type filters); Accept/extension only fill the gaps.
     */
    private fun guessDnrResourceType(req: WebResourceRequest, urlStr: String): String {
        if (req.isForMainFrame) return "main_frame"
        val headers = req.requestHeaders.orEmpty()
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.lowercase(Locale.US)
        when (header("Sec-Fetch-Dest")?.trim()) {
            "script", "worker", "sharedworker", "serviceworker", "audioworklet", "paintworklet" -> return "script"
            "style" -> return "stylesheet"
            "image" -> return "image"
            "font" -> return "font"
            "audio", "video", "track" -> return "media"
            "iframe", "frame", "document" -> return "sub_frame"
            "object", "embed" -> return "object"
            "empty" -> return "xmlhttprequest"
        }
        if (header("Upgrade")?.contains("websocket") == true) return "websocket"
        val accept = header("Accept").orEmpty()
        val path = urlStr.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val ext = path.substringAfterLast('.', "")
        return when {
            ext == "js" || ext == "mjs" || "javascript" in accept || "ecmascript" in accept -> "script"
            ext == "css" || "text/css" in accept -> "stylesheet"
            ext in setOf("png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "avif", "bmp") || accept.startsWith("image/") -> "image"
            ext in setOf("woff2", "woff", "ttf", "otf", "eot") || "font/" in accept -> "font"
            ext in setOf("mp4", "webm", "m3u8", "mp3", "m4a", "ogg", "ts", "mpd", "m4s", "m4v", "mov", "mkv", "aac", "opus", "flac", "wav") ||
                accept.startsWith("video/") || accept.startsWith("audio/") -> "media"
            accept.startsWith("text/html") -> "sub_frame"
            "application/json" in accept || ext == "json" ||
                headers.keys.any { it.equals("X-Requested-With", true) } -> "xmlhttprequest"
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
        if (ext == null || !running(ext) || (incognito && !ext.row.incognito)) {
            return emptyResp(404, "Not Found")
        }

        val isOwnContext = ownerExtId != null && ownerExtId == id
        val extDir = File(extRoot, id).canonicalFile
        var corsOrigin: String? = null
        val (baseDir, rel) = if (ext.kind == "webext" && ext.webExt != null) {
            val rawRel = (u.path ?: "").trimStart('/').replace('\\', '/')
            if (rawRel.isEmpty() || '\u0000' in rawRel || rawRel.split('/').any { it == ".." }) {
                return emptyResp(404, "Not Found")
            }
            if (!isOwnContext) {
                val hdrOrigin = req.requestHeaders.entries.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value
                val hdrReferer = req.requestHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                // A WAR page embedded in a web page (uBO's picker iframe)
                // loads its own js/css as subresources: the referer is the
                // extension origin itself, which a web page cannot forge.
                // Those are extension-page loads, not web access — WAR
                // gating them 403'd every script the picker UI needs.
                val ownCaller = listOfNotNull(hdrOrigin, hdrReferer).any {
                    ExtMeta.sameOrigin(it, "https://$host")
                }
                if (!ownCaller && !WebExtPkg.isWebAccessible(rawRel, hdrOrigin ?: hdrReferer, ext.webExt.webAccessible)) {
                    recordRuntimeError(id, "Web-accessible resource refused: $rawRel")
                    return emptyResp(403, "Forbidden")
                }
                if (!ownCaller) corsOrigin = "*"
            }
            File(extDir, "pkg").canonicalFile to rawRel
        } else {
            val safeRel = ExtMeta.safeAssetRelPath(u.path, ext.allowedAssetPaths)
                ?: return emptyResp(404, "Not Found")
            val hdrOrigin = req.requestHeaders.entries.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value
            val hdrReferer = req.requestHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            val ownOrigin = "https://$host"
            val (allowed, cors) = ExtMeta.checkVirtualAssetCaller(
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
            corsOrigin = cors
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
            if (corsOrigin != null) {
                put("Access-Control-Allow-Origin", corsOrigin)
                if (corsOrigin != "*") put("Vary", "Origin")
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
        if (!running(ext) || (incognito && !ext.row.incognito)) return@WebMessageListener
        // User-revoked permissions: the matching API refuses, like Chrome after revocation.
        val revokedGate = when {
            op.startsWith("wx.cookies.") -> "cookies"
            op.startsWith("wx.downloads.") -> "downloads"
            op.startsWith("wx.notifications.") -> "notifications"
            op.startsWith("wx.alarms.") -> "alarms"
            op.startsWith("wx.contextMenus.") -> "contextMenus"
            op.startsWith("wx.scripting.") -> "scripting"
            op.startsWith("wx.dnr.") -> "declarativeNetRequest"
            op.startsWith("wx.webRequest.") -> "webRequest"
            op.startsWith("wx.storage.") -> "storage"
            op.startsWith("wx.history.") -> "history"
            op.startsWith("wx.bookmarks.") -> "bookmarks"
            op.startsWith("wx.management.") -> "management"
            op.startsWith("wx.topSites.") -> "topSites"
            op.startsWith("wx.offscreen.") -> "offscreen"
            op.startsWith("wx.sidePanel.") -> "sidePanel"
            op.startsWith("wx.search.") -> "search"
            op.startsWith("wx.tts.") -> "tts"
            op.startsWith("wx.userScripts.") -> "userScripts"
            op.startsWith("wx.tabs.") -> "tabs"
            op.startsWith("wx.sessions.") -> "sessions"
            op.startsWith("wx.webNavigation.") -> "webNavigation"
            else -> null
        }
        if (revokedGate != null && (isPermRevoked(ext, revokedGate) ||
                (revokedGate == "declarativeNetRequest" && isPermRevoked(ext, "declarativeNetRequestWithHostAccess")))) {
            replyErr(replyProxy, callId, "Permission '$revokedGate' was revoked by the user")
            return@WebMessageListener
        }

        val frameKey = "$tabId:${replyProxy.hashCode()}"
        val extProxies = proxies.getOrPut(ext.row.id) { ConcurrentHashMap() }
        val existingLp = extProxies[frameKey]
        val envelopePageUrl = obj.optString("pageUrl").takeIf { it.isNotEmpty() }
        val argsUrl = args.optString("url").takeIf { it.isNotEmpty() }
        val originStr = sourceOrigin.toString()
        val ownOrigin = if (expectedExt != null && expectedExt.kind == "webext") {
            "https://${expectedExt.row.id}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}"
        } else null
        // Dynamically registered content scripts (scripting API) run on their
        // own matches, which are not in the manifest list: include them or
        // their RPC is refused on exactly the sites they were registered for.
        val rpcMatches = if (ext.kind == "webext") ext.matches + registeredMatches(ext) else ext.matches
        if (!ExtMeta.isRpcOriginPermitted(
                op = op, originStr = originStr, argsUrl = argsUrl,
                storedPageUrl = existingLp?.pageUrl, storedOrigin = existingLp?.sourceOrigin,
                matches = rpcMatches, includes = ext.includes, excludes = ext.excludes, excludeMatches = ext.excludeMatches,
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
                // Context kind comes from the shim envelope but is validated
                // against the host-bound tab id: a content script cannot claim
                // to be the background, nor an extension page a content script.
                val claimedCtx = obj.optString("ctx", "content")
                val ctx = when {
                    tabId > 0L -> "content"
                    tabId == ExtMeta.BG_HOST_TAB_ID -> "background"
                    claimedCtx in setOf("popup", "options", "offscreen", "sidepanel") -> claimedCtx
                    else -> "popup"
                }
                if (isTop) pruneProxies(ext.row.id) { it.tabId == tabId && it.proxy !== replyProxy }
                val perTabCount = extProxies.values.count { it.tabId == tabId }
                if (perTabCount >= MAX_PROXIES_PER_TAB_EXT) {
                    extProxies.values.firstOrNull { it.tabId == tabId && !it.isTop && it.proxy !== replyProxy }
                        ?.let { dead -> pruneProxies(ext.row.id) { it.proxy === dead.proxy } }
                }
                val verifiedPageUrl = (validEnvPage ?: argsUrl?.takeIf { ExtMeta.sameOrigin(originStr, it) }) ?: "$originStr/"
                extProxies[frameKey] = LiveProxy(
                    tabId, ext.row.id, frameKey, isTop, incognito,
                    verifiedPageUrl, originStr, replyProxy, ctx,
                )
                if (tabId == ExtMeta.BG_HOST_TAB_ID) {
                    notifyBgProxyReady()
                    flushBgWakeQueue(ext.row.id, replyProxy)
                    if (ext.kind == "webext") {
                        // Module background scripts register listeners async after the shim's
                        // hello, so deliver lifecycle events with a short delay.
                        val prevVersion = readWxState(ext.row.id).optString("installedVersion", "")
                        // installedVersion is written only AFTER delivery:
                        // writing it here lost onInstalled forever when the
                        // background died inside the delay below.
                        val fireInstalled = prevVersion != ext.row.version &&
                            wxInstalledPending.add(ext.row.id)
                        val fireStartup = bgStartupFired.add(ext.row.id)
                        if (fireInstalled || fireStartup) {
                            val target = replyProxy
                            main.postDelayed({
                                val alive = proxies[ext.row.id]?.values
                                    ?.any { it.proxy === target } == true
                                if (!alive) {
                                    // Background died before delivery: keep
                                    // both events for the next hello.
                                    if (fireInstalled) wxInstalledPending.remove(ext.row.id)
                                    if (fireStartup) bgStartupFired.remove(ext.row.id)
                                    return@postDelayed
                                }
                                // Chrome order: onInstalled, then onStartup.
                                if (fireInstalled) {
                                    val delivered = runCatching {
                                        target.postMessage(
                                            JSONObject().put("sec", ext.secret)
                                                .put("push", "wx.runtime.installed")
                                                .put("details", JSONObject()
                                                    .put("reason", if (prevVersion.isEmpty()) "install" else "update")
                                                    .put("previousVersion", prevVersion))
                                                .toString(),
                                        )
                                    }.isSuccess
                                    wxInstalledPending.remove(ext.row.id)
                                    if (delivered) {
                                        updateWxState(ext.row.id) {
                                            it.put("installedVersion", ext.row.version)
                                        }
                                    }
                                }
                                if (fireStartup) runCatching {
                                    target.postMessage(
                                        JSONObject().put("sec", ext.secret)
                                            .put("push", "wx.runtime.startup").toString(),
                                    )
                                }
                            }, 2_500L)
                        }
                    }
                }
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

            "wx.wake.interests" -> if (ext.kind == "webext" && tabId == ExtMeta.BG_HOST_TAB_ID) {
                val arr = args.optJSONArray("events")
                val events = if (arr == null) emptySet()
                    else (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }.toSet()
                wakeInterests[ext.row.id] = events
                updateWxState(ext.row.id) { it.put("wakeEvents", JSONArray(events.toList())) }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Background only")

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
                        // Validate the whole batch against this area's Chrome
                        // quota, then persist it as one batch: a mid-batch
                        // failure must not leave half the keys written with
                        // no onChanged ever fired.
                        val (maxTotal, maxItem, maxItems) = ExtMeta.wxStorageQuota(
                            area, "unlimitedStorage" in ext.webExt?.permissions.orEmpty())
                        val currentAll = readWxStorage(ext.row.id, area, incognito, null).toMutableMap()
                        for ((k, pair) in staged) {
                            ExtMeta.validateInMemoryStorageQuota(
                                currentAll, k, pair.second, maxTotal, maxItem, maxItems,
                            )
                            currentAll[k] = pair.second
                        }
                        writeWxStorageBatch(
                            ext.row.id, area, incognito,
                            staged.mapValues { it.value.second },
                        )
                        for ((k, pair) in staged) {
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
                    deleteWxStorageBatch(ext.row.id, area, incognito, prev.keys.toList())
                    for (k in reqKeys) {
                        if (prev.containsKey(k)) {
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
                    deleteWxStorageBatch(ext.row.id, area, incognito, prev.keys.toList())
                    for ((k, vj) in prev) {
                        changes.put(k, JSONObject().put("oldValue", decodeJsonVal(vj) ?: JSONObject.NULL))
                    }
                    if (changes.length() > 0) broadcastWxStorageChanged(ext, area, incognito, changes)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.runtime.sendMessage" -> if (ext.kind == "webext") {
                val dispatch: () -> Unit = {
                    if (tabId != ExtMeta.BG_HOST_TAB_ID) WebExtBgHost.touch(ext.row.id)
                    // Chrome: runtime.sendMessage reaches extension pages and
                    // the background only, never content scripts (tabs.sendMessage
                    // is the content route). Routing to content let other tabs'
                    // scripts answer background-bound messages.
                    val targets = extProxies.values.filter {
                        it.proxy !== replyProxy && it.ctx != "content" &&
                            ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito)
                    }.map { it.proxy }
                    if (targets.isEmpty()) {
                        // A popup whose background never came up renders
                        // blank with no other trace: leave a breadcrumb.
                        if (existingLp?.ctx in setOf("popup", "options", "sidepanel")) {
                            recordRuntimeError(ext.row.id, "Popup message: background not reachable (no receiving end)")
                        }
                        replyErr(replyProxy, callId, "Could not establish connection. Receiving end does not exist.")
                    } else {
                        val msgId = "${ext.row.id}:${randomHex(12)}"
                        val pending = PendingWxMsg(ext.row.id, replyProxy, callId, targets, java.util.concurrent.atomic.AtomicInteger(targets.size), senderCtx = existingLp?.ctx)
                        wxPendingMsgs[msgId] = pending
                        val senderObj = senderJson(
                            ext, tabId, incognito,
                            validEnvPage ?: existingLp?.pageUrl ?: "$originStr/",
                            existingLp?.isTop ?: isMainFrame,
                        )
                        val push = JSONObject().put("sec", ext.secret).put("push", "wx.runtime.message")
                            .put("userScript", args.optBoolean("userScript"))
                            .put("msgId", msgId).put("sender", senderObj)
                            .put("msg", args.opt("msg") ?: JSONObject.NULL).toString()
                        main.post { targets.forEach { p -> runCatching { p.postMessage(push) } } }
                        // Safety timeout so callers never hang if a listener fails to call sendResponse
                        main.postDelayed({
                            val p = wxPendingMsgs.remove(msgId)
                            if (p != null && p.done.compareAndSet(false, true)) {
                                if (p.senderCtx in setOf("popup", "options", "sidepanel")) {
                                    recordRuntimeError(ext.row.id, "Popup message: background did not reply in 10s")
                                }
                                replyOkAny(p.senderProxy, p.callId, null)
                            }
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
                if (p != null && p.extId == ext.row.id && p.targets.any { it === replyProxy }) {
                    if (args.optBoolean("hadListener", true)) p.anyListener.set(true)
                    if (p.remaining.decrementAndGet() <= 0) {
                        wxPendingMsgs.remove(msgId, p)
                        if (p.done.compareAndSet(false, true)) {
                            if (p.anyListener.get()) replyOkAny(p.senderProxy, p.callId, null)
                            else {
                                if (p.senderCtx in setOf("popup", "options", "sidepanel")) {
                                    recordRuntimeError(ext.row.id, "Popup message: background has no message listener")
                                }
                                replyErr(
                                p.senderProxy, p.callId,
                                "Could not establish connection. Receiving end does not exist.",
                                )
                            }
                        }
                    }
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
                            // tabs.connect carries an explicit target tab: peers are
                            // that tab's content scripts only. runtime.connect peers
                            // are extension pages/background, never content scripts.
                            val targetTabId = if (args.has("tabId") && !args.isNull("tabId")) {
                                args.optLong("tabId", -1L)
                            } else null
                            val peers = extProxies.values.filter {
                                it.proxy !== replyProxy &&
                                    ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito) &&
                                    if (targetTabId != null) {
                                        it.tabId == targetTabId && it.ctx == "content"
                                    } else it.ctx != "content"
                            }.map { it.proxy }
                            entry.peers.addAll(peers)
                            entry.ready = true
                            if (peers.isEmpty()) {
                                wxPorts.remove(portKey, entry)
                                val disc = JSONObject().put("sec", ext.secret)
                                    .put("push", "wx.port.disconnect").put("portId", portId).toString()
                                main.post { runCatching { replyProxy.postMessage(disc) } }
                            } else {
                                val senderObj = senderJson(
                                    ext, tabId, incognito,
                                    validEnvPage ?: existingLp?.pageUrl ?: "$originStr/",
                                    existingLp?.isTop ?: isMainFrame,
                                )
                                val push = JSONObject().put("sec", ext.secret).put("push", "wx.port.connect")
                                    .put("userScript", args.optBoolean("userScript"))
                                    .put("portId", portId).put("name", name).put("sender", senderObj).toString()
                                val queued = ArrayList<String>()
                                while (true) queued += entry.pendingToPeers.poll() ?: break
                                main.post {
                                    peers.forEach { p -> runCatching { p.postMessage(push) } }
                                    for (q in queued) peers.forEach { p -> runCatching { p.postMessage(q) } }
                                }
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
                val bodyBytes = args.optString("bodyBase64").takeIf(String::isNotEmpty)?.let {
                    runCatching { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }.getOrNull()
                }
                val credentials = args.optString("credentials", "omit")
                // Effective origins: a user-revoked host permission must stop
                // the CORS bypass too, not just DNR/content scripts.
                val hostPerms = effectivePerms(ext).second
                if (hostPerms.none { ExtMeta.matchPattern(it, targetUrl) }) {
                    replyErr(replyProxy, callId, "Host permission denied: $targetUrl")
                } else {
                    rpcIo.execute {
                        runCatching {
                            executeWxFetch(
                                targetUrl, method, reqHeaders, bodyStr, hostPerms,
                                bodyBytes, credentials, incognito,
                                redirectMode = args.optString("redirect", "follow"),
                                referrer = args.optString("referrer", ""),
                                cacheMode = args.optString("cache", "default"),
                                profileName = profileName,
                            )
                        }.onSuccess { res -> replyOk(replyProxy, callId, res) }
                            .onFailure { err -> replyErr(replyProxy, callId, err.message ?: "Fetch failed") }
                    }
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.query" -> if (ext.kind == "webext" && ext.webExt != null) {
                val activeOnly = args.optBoolean("active", false) ||
                    args.optBoolean("currentWindow", false) || args.optBoolean("lastFocusedWindow", false)
                val allowIncog = incognito && ext.row.incognito
                val raw = onWxTabsQuery?.invoke(activeOnly, allowIncog) ?: JSONArray()
                val urlPats = when (val u = args.opt("url")) {
                    is String -> listOf(u)
                    is JSONArray -> (0 until u.length()).mapNotNull { u.optString(it).takeIf(String::isNotEmpty) }
                    else -> emptyList()
                }
                val (effectivePermList, hostPerms) = effectivePerms(ext)
                val filtered = JSONArray()
                for (i in 0 until raw.length()) {
                    val obj = raw.optJSONObject(i) ?: continue
                    if (obj.optBoolean("incognito", false) && !allowIncog) continue
                    if (urlPats.isNotEmpty() && urlPats.none { ExtMeta.matchPattern(it, obj.optString("url", "")) }) continue
                    val copy = JSONObject(obj.toString())
                    val tabUrl = copy.optString("url", "")
                    if (!ExtMeta.canAccessTabMetadata(tabUrl, effectivePermList, hostPerms)) {
                        copy.remove("url")
                        copy.remove("title")
                    }
                    filtered.put(copy)
                }
                replyOkAny(replyProxy, callId, filtered)
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.create" -> if (ext.kind == "webext") {
                val url = args.optString("url")
                val urlHost = hostOf(url)
                val extTarget = urlHost?.takeIf { it.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) }
                    ?.let { byId[it.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX)] }
                val created = when {
                    extTarget != null && running(extTarget) -> {
                        val uri = runCatching { URI(url) }.getOrNull()
                        val path = buildString {
                            append(uri?.path?.trimStart('/').orEmpty())
                            uri?.rawQuery?.let { append('?').append(it) }
                            uri?.rawFragment?.let { append('#').append(it) }
                        }
                        main.post { onWxOpenExtPage?.invoke(extTarget, path) }
                        JSONObject().put("id", -1).put("url", url).put("active", true)
                    }
                    url.startsWith("http://", true) || url.startsWith("https://", true) ->
                        onWxTabCreate?.invoke(url)
                    else -> null
                }
                replyOkAny(replyProxy, callId, created ?: JSONObject())
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.tabs.sendMessage" -> if (ext.kind == "webext") {
                val targetTabId = args.optLong("tabId", -1L)
                val targets = extProxies.values
                    .filter {
                        it.tabId == targetTabId && it.ctx == "content" &&
                            it.proxy !== replyProxy &&
                            ExtMeta.canRouteRuntimeMessage(tabId, incognito, it.tabId, it.incognito, ext.row.incognito)
                    }
                    .map { it.proxy }
                if (targets.isEmpty()) {
                    replyErr(replyProxy, callId, "Could not establish connection. Receiving end does not exist.")
                } else {
                    val msgId = "${ext.row.id}:${randomHex(12)}"
                    val pending = PendingWxMsg(ext.row.id, replyProxy, callId, targets, java.util.concurrent.atomic.AtomicInteger(targets.size))
                    wxPendingMsgs[msgId] = pending
                    val senderObj = senderJson(
                        ext, tabId, incognito,
                        validEnvPage ?: existingLp?.pageUrl ?: "$originStr/",
                        existingLp?.isTop ?: isMainFrame,
                    )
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
                onActionStateChanged?.invoke()
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.action.setTitle" -> if (ext.kind == "webext") {
                wxActionTitles[ext.row.id] = args.optString("title", "").take(80)
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.runtime.openOptionsPage" -> if (ext.kind == "webext") {
                val path = ext.webExt?.optionsPage?.takeIf(String::isNotBlank)
                if (path == null) {
                    replyErr(replyProxy, callId, "No options page")
                } else {
                    main.post { onWxOpenExtPage?.invoke(ext, path) }
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.permissions.contains", "wx.permissions.getAll", "wx.permissions.request" ->
                if (ext.kind == "webext" && ext.webExt != null) {
                    val (grantedP, grantedO) = grantedPerms(ext)
                    val (allP, allO) = effectivePerms(ext)
                    when (op) {
                        "wx.permissions.getAll" -> replyOk(
                            replyProxy, callId,
                            JSONObject().put("permissions", JSONArray(allP)).put("origins", JSONArray(allO))
                                .put("optionalPermissions", JSONArray(ext.webExt.optionalPermissions))
                                .put("optionalHostPermissions", JSONArray(ext.webExt.optionalHostPermissions)),
                        )
                        "wx.permissions.contains" -> {
                            val perms = args.optJSONObject("perms") ?: JSONObject()
                            val reqP = perms.optJSONArray("permissions")?.let { a ->
                                (0 until a.length()).map { a.optString(it) }
                            }.orEmpty()
                            val reqO = perms.optJSONArray("origins")?.let { a ->
                                (0 until a.length()).map { a.optString(it) }
                            }.orEmpty()
                            val ok = reqP.all { it in allP } && reqO.all { o ->
                                o in allO || "<all_urls>" in allO ||
                                    allO.any { ExtMeta.matchPattern(it, o.replace("*://", "https://").replace("/*", "/")) }
                            }
                            replyOkAny(replyProxy, callId, ok)
                        }
                        else -> {
                            // Only what the manifest declared optional may be granted at
                            // runtime, and a permission the user revoked in Settings is
                            // never silently un-revoked by the extension asking again.
                            // What is already effectively granted (required manifest
                            // permission/host, not revoked) counts as granted, like
                            // Chrome answering request() true without a prompt —
                            // uBO Lite asks for <all_urls> it already holds as a
                            // required host permission when switching filtering mode.
                            val perms = args.optJSONObject("perms") ?: JSONObject()
                            val cfg0 = config(ext.row.id)
                            val askedP = perms.optJSONArray("permissions")?.let { a ->
                                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
                            }.orEmpty()
                            val askedO = perms.optJSONArray("origins")?.let { a ->
                                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
                            }.orEmpty()
                            val reqP = askedP.filter {
                                it in (ext.webExt?.optionalPermissions ?: emptyList()) && it !in cfg0.revokedPerms
                            }
                            val reqO = askedO.filter {
                                it in (ext.webExt?.optionalHostPermissions ?: emptyList()) && it !in cfg0.revokedOrigins
                            }
                            if (reqP.isNotEmpty() || reqO.isNotEmpty()) {
                                updateWxState(ext.row.id) { st ->
                                    st.put("grantedPerms", JSONArray((grantedP + reqP).distinct()))
                                    st.put("grantedOrigins", JSONArray((grantedO + reqO).distinct()))
                                }
                                pushToExtContexts(
                                    ext, JSONObject().put("push", "wx.permissions.added")
                                        .put("perms", JSONObject().put("permissions", JSONArray(reqP))
                                            .put("origins", JSONArray(reqO))),
                                )
                            }
                            val granted = askedP.all { it in allP || it in reqP } &&
                                askedO.all { o ->
                                    o in reqO || o in allO || "<all_urls>" in allO ||
                                        allO.any {
                                            ExtMeta.matchPattern(
                                                it, o.replace("*://", "https://").replace("/*", "/"),
                                            )
                                        }
                                }
                            replyOkAny(replyProxy, callId, granted)
                        }
                    }
                } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getEnabledRulesets" -> if (ext.kind == "webext") {
                replyOkAny(replyProxy, callId, JSONArray(dnrEnabledIds(ext)))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.updateEnabledRulesets" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val enable = args.optJSONArray("enableRulesetIds")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    }.orEmpty()
                    val disable = args.optJSONArray("disableRulesetIds")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    }.orEmpty()
                    updateWxState(ext.row.id) { st ->
                        val ov = st.optJSONObject("dnrEnabled") ?: JSONObject()
                        enable.forEach { ov.put(it, true) }
                        disable.forEach { ov.put(it, false) }
                        st.put("dnrEnabled", ov)
                    }
                    refreshDnrRules()
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getDynamicRules" -> if (ext.kind == "webext") {
                replyOkAny(replyProxy, callId, dnrDynamicRules(ext))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getSessionRules" -> if (ext.kind == "webext") {
                replyOkAny(replyProxy, callId, dnrSessionRules[ext.row.id] ?: JSONArray())
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.updateDynamicRules", "wx.dnr.updateSessionRules" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val removeIds = args.optJSONArray("removeRuleIds")?.let { a ->
                        (0 until a.length()).map { a.optInt(it) }.toSet()
                    }.orEmpty()
                    val add = args.optJSONArray("addRules") ?: JSONArray()
                    val current = if (op == "wx.dnr.updateDynamicRules") {
                        dnrDynamicRules(ext)
                    } else {
                        dnrSessionRules[ext.row.id] ?: JSONArray()
                    }
                    val kept = JSONArray()
                    val keptIds = HashSet<Int>()
                    for (i in 0 until current.length()) {
                        val r = current.optJSONObject(i) ?: continue
                        if (r.optInt("id") !in removeIds) {
                            kept.put(r); keptIds += r.optInt("id")
                        }
                    }
                    // Chrome rejects the whole update on duplicate/invalid ids
                    // or quota overflow; silently accepting left extensions
                    // believing rules were active when they were dropped.
                    val addIds = (0 until add.length()).mapNotNull { add.optJSONObject(it)?.optInt("id") }
                    val quota = if (op == "wx.dnr.updateDynamicRules") 30_000 else 5_000
                    val parsedOk = WebExtDnr.parseRulesJson(ext.row.id, add.toString(), add.length()).size
                    val error = when {
                        addIds.size != add.length() || addIds.any { it <= 0 } ->
                            "Invalid rule id"
                        addIds.size != addIds.toSet().size || addIds.any { it in keptIds } ->
                            "Duplicate rule id"
                        parsedOk != add.length() -> "Invalid rule"
                        kept.length() + add.length() > quota -> "Rule quota exceeded"
                        else -> null
                    }
                    if (error != null) {
                        replyErr(replyProxy, callId, error)
                        return@execute
                    }
                    for (i in 0 until add.length()) {
                        add.optJSONObject(i)?.let { kept.put(it) }
                    }
                    if (op == "wx.dnr.updateDynamicRules") {
                        updateWxState(ext.row.id) { it.put("dnrDynamic", kept) }
                    } else {
                        dnrSessionRules[ext.row.id] = kept
                    }
                    refreshDnrRules()
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getDisabledRuleIds" -> if (ext.kind == "webext") {
                val rsId = args.optString("rulesetId")
                replyOkAny(replyProxy, callId,
                    JSONArray(dnrDisabledIds(ext)[rsId].orEmpty().sorted()))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.updateStaticRules" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val rsId = args.optString("rulesetId")
                    if (ext.webExt?.dnrRulesets.orEmpty().none { it.id == rsId }) {
                        replyErr(replyProxy, callId, "Invalid ruleset id: $rsId")
                        return@execute
                    }
                    fun idList(k: String) = args.optJSONArray(k)?.let { a ->
                        (0 until a.length()).map { a.optInt(it) }.filter { it > 0 }
                    }.orEmpty()
                    val next = (dnrDisabledIds(ext)[rsId].orEmpty() + idList("disableRuleIds")) -
                        idList("enableRuleIds").toSet()
                    updateWxState(ext.row.id) { st ->
                        val obj = st.optJSONObject("dnrDisabled") ?: JSONObject()
                        if (next.isEmpty()) obj.remove(rsId)
                        else obj.put(rsId, JSONArray(next.sorted()))
                        st.put("dnrDisabled", obj)
                    }
                    refreshDnrRules()
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getAvailableStaticRuleCount" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val used = dnrStaticRules(ext).size
                    replyOkAny(replyProxy, callId, (WebExtDnr.MAX_RULES_PER_EXT - used).coerceAtLeast(0))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.setExtensionActionOptions" -> if (ext.kind == "webext") {
                if (args.optBoolean("displayActionCountAsBadgeText", false)) {
                    dnrBadgeEnabled += ext.row.id
                } else {
                    dnrBadgeEnabled -= ext.row.id
                }
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.getMatchedRules" -> if (ext.kind == "webext") {
                val tabFilter = if (args.has("tabId")) args.optLong("tabId") else null
                val entries = dnrMatched[ext.row.id]?.let { list ->
                    synchronized(list) { list.toList() }
                }.orEmpty().filter { tabFilter == null || it.optLong("tabId") == tabFilter }
                replyOk(replyProxy, callId, JSONObject().put("rulesMatchedInfo", JSONArray(entries)))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.dnr.testMatchOutcome" -> if (ext.kind == "webext") {
                val reqObj = args.optJSONObject("request") ?: args
                val url = reqObj.optString("url")
                val type = reqObj.optString("type", "other").ifEmpty { "other" }
                val initiator = reqObj.optString("initiator").takeIf(String::isNotEmpty)
                val method = reqObj.optString("method").takeIf(String::isNotEmpty)
                val tabIdReq = if (reqObj.has("tabId")) reqObj.optInt("tabId") else -1
                val rules = if (incognito) dnrRulesIncog else dnrRulesNormal
                val matched = JSONArray()
                if (url.startsWith("http")) {
                    when (val d = WebExtDnr.evaluate(rules, url, initiator, type, method, tabIdReq) { id ->
                        id == ext.row.id
                    }) {
                        is WebExtDnr.Decision.Allow ->
                            matched.put(JSONObject().put("ruleId", d.ruleId).put("rulesetId", d.rulesetId))
                        is WebExtDnr.Decision.Block ->
                            matched.put(JSONObject().put("ruleId", d.ruleId).put("rulesetId", d.rulesetId))
                        is WebExtDnr.Decision.Redirect ->
                            matched.put(JSONObject().put("ruleId", d.ruleId).put("rulesetId", d.rulesetId))
                        is WebExtDnr.Decision.ModifyHeaders ->
                            matched.put(JSONObject().put("ruleId", d.ruleId).put("rulesetId", d.rulesetId))
                        WebExtDnr.Decision.None -> Unit
                    }
                }
                replyOk(replyProxy, callId, JSONObject().put("matchedRules", matched))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.scripting.register", "wx.scripting.update" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val scripts = args.optJSONArray("scripts") ?: JSONArray()
                    var changed = true
                    updateWxState(ext.row.id) { st ->
                        val before = st.optJSONArray("registeredScripts")?.toString()
                        val cur = st.optJSONArray("registeredScripts") ?: JSONArray()
                        val byIdMap = LinkedHashMap<String, JSONObject>()
                        for (i in 0 until cur.length()) {
                            cur.optJSONObject(i)?.let {
                                val src = if (it.optString("source") == "userScripts") "userScripts" else "scripting"
                                byIdMap[src + "|" + it.optString("id")] = it
                            }
                        }
                        for (i in 0 until scripts.length()) {
                            val sc = scripts.optJSONObject(i) ?: continue
                            val id = sc.optString("id").takeIf(String::isNotEmpty) ?: continue
                            // A scripting entry can never claim the
                            // userScripts registry via a spoofed source.
                            if (sc.optString("source") == "userScripts") sc.remove("source")
                            val mapKey = "scripting|$id"
                            if (op == "wx.scripting.update" && mapKey in byIdMap) {
                                val merged = JSONObject(byIdMap.getValue(mapKey).toString())
                                val keys = sc.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    merged.put(k, sc.get(k))
                                }
                                byIdMap[mapKey] = merged
                            } else {
                                byIdMap[mapKey] = sc
                            }
                        }
                        val after = JSONArray(byIdMap.values.toList())
                        changed = after.toString() != before
                        st.put("registeredScripts", after)
                    }
                    if (changed) scheduleDocStartRefresh(ext.row.id, incognito)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.scripting.getRegistered" -> if (ext.kind == "webext") {
                val ids = args.optJSONArray("ids")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }.toSet()
                }
                val all = registeredScripts(ext)
                val out = JSONArray()
                for (i in 0 until all.length()) {
                    val sc = all.optJSONObject(i) ?: continue
                    if (sc.optString("source") == "userScripts") continue
                    if (ids == null || sc.optString("id") in ids) out.put(sc)
                }
                replyOkAny(replyProxy, callId, out)
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.scripting.unregister" -> if (ext.kind == "webext") {
                rpcIo.execute {
                    val ids = args.optJSONArray("ids")?.let { a ->
                        (0 until a.length()).map { a.optString(it) }.toSet()
                    }
                    updateWxState(ext.row.id) { st ->
                        val cur = st.optJSONArray("registeredScripts") ?: JSONArray()
                        val kept = JSONArray()
                        for (i in 0 until cur.length()) {
                            val sc = cur.optJSONObject(i) ?: continue
                            val isUser = sc.optString("source") == "userScripts"
                            if (isUser || (ids != null && sc.optString("id") !in ids)) kept.put(sc)
                        }
                        st.put("registeredScripts", kept)
                    }
                    scheduleDocStartRefresh(ext.row.id, incognito)
                    replyOk(replyProxy, callId, JSONObject().put("ok", true))
                }
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.scripting.executeScript", "wx.scripting.insertCSS", "wx.scripting.removeCSS" ->
                if (ext.kind == "webext") {
                    rpcIo.execute {
                        val inj = args.optJSONObject("injection") ?: JSONObject()
                        val targetTab = inj.optJSONObject("target")?.optLong("tabId", -1L) ?: -1L
                        val pkgDir = File(File(extRoot, ext.row.id), "pkg")
                        fun pkgText(rel: String): String? {
                            val f = File(pkgDir, rel.trimStart('/')).canonicalFile
                            val base = pkgDir.canonicalFile
                            if (!f.path.startsWith(base.path + File.separator) || !f.isFile) return null
                            if (f.length() > 2 * 1024 * 1024) return null
                            return runCatching { f.readText() }.getOrNull()
                        }
                        val files = inj.optJSONArray("files")?.let { a ->
                            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
                        }.orEmpty()
                        if (op == "wx.scripting.executeScript") {
                            val func = inj.optString("func").takeIf(String::isNotBlank)
                            val code = inj.optString("code").takeIf(String::isNotBlank)
                            val fnArgs = inj.optJSONArray("args") ?: JSONArray()
                            val fileObjs = JSONArray()
                            for (f in files) {
                                val text = pkgText(f)
                                if (text == null) {
                                    recordRuntimeError(ext.row.id, "executeScript failed: file not readable: $f")
                                }
                                fileObjs.put(
                                    JSONObject().put("path", f)
                                        .put("code", text ?: ""),
                                )
                            }
                            val world = inj.optString("world", "ISOLATED")
                            val contentProxies = if (world.equals("MAIN", true)) emptyList()
                                else proxies[ext.row.id]?.values
                                    ?.filter { it.tabId == targetTab }
                                    ?.map { it.proxy }.orEmpty()
                            if (contentProxies.isNotEmpty()) {
                                // Content-script proxy runs it in the isolated world and
                                // answers via the wx.scripting.result RPC (3 s latch).
                                val execId = randomHex(8)
                                val pending = PendingScripting()
                                wxScriptingPending[execId] = pending
                                val push = JSONObject().put("sec", ext.secret)
                                    .put("push", "wx.scripting.exec")
                                    .put("execId", execId)
                                    .put("code", code ?: "")
                                    .put("func", func ?: "")
                                    .put("args", fnArgs)
                                    .put("files", fileObjs)
                                    .put("allFrames", inj.optJSONObject("target")?.optBoolean("allFrames", false) ?: false)
                                    .toString()
                                main.post { contentProxies.forEach { pr -> runCatching { pr.postMessage(push) } } }
                                val done = pending.latch.await(3_000L, TimeUnit.MILLISECONDS)
                                wxScriptingPending.remove(execId)
                                when {
                                    !done -> {
                                        recordRuntimeError(ext.row.id, "executeScript failed: timed out (${files.joinToString()})")
                                        replyErr(replyProxy, callId, "Script execution timed out")
                                    }
                                    pending.error != null -> {
                                        recordRuntimeError(ext.row.id, "executeScript failed: ${pending.error}")
                                        replyErr(replyProxy, callId, pending.error!!)
                                    }
                                    else -> replyOkAny(
                                        replyProxy, callId,
                                        JSONArray().put(
                                            JSONObject().put("frameId", 0)
                                                .put("result", pending.result ?: JSONObject.NULL),
                                        ),
                                    )
                                }
                            } else {
                                // MAIN world / no content proxy: page evaluate with result.
                                val parts = ArrayList<String>()
                                for (i in 0 until fileObjs.length()) {
                                    fileObjs.optJSONObject(i)?.optString("code")
                                        ?.takeIf(String::isNotEmpty)?.let { parts += it }
                                }
                                code?.let { parts += it }
                                val body = parts.joinToString("\n;\n")
                                val ret = if (func != null) "return ($func).apply(null, ${fnArgs.toString()});" else ""
                                val js = "(function(){try{var __r=(function(){$body\n$ret})();" +
                                    "return JSON.stringify({ok:true,result:__r===undefined?null:__r});}" +
                                    "catch(e){return JSON.stringify({ok:false,error:String(e&&e.message||e)});}})();"
                                val eval = onWxEvalInTab
                                if (eval == null || targetTab <= 0L) {
                                    replyOkAny(replyProxy, callId, JSONArray())
                                } else {
                                    val latch = CountDownLatch(1)
                                    var raw: String? = null
                                    main.post {
                                        eval(targetTab, js) { r -> raw = r; latch.countDown() }
                                    }
                                    latch.await(3_000L, TimeUnit.MILLISECONDS)
                                    val decoded = raw?.let {
                                        runCatching { JSONArray("[$it]").optString(0) }.getOrNull()
                                    }
                                    val parsed = decoded?.let { runCatching { JSONObject(it) }.getOrNull() }
                                    when {
                                        parsed == null -> replyOkAny(
                                            replyProxy, callId,
                                            JSONArray().put(JSONObject().put("frameId", 0).put("result", JSONObject.NULL)),
                                        )
                                        parsed.optBoolean("ok", false) -> replyOkAny(
                                            replyProxy, callId,
                                            JSONArray().put(
                                                JSONObject().put("frameId", 0)
                                                    .put("result", parsed.opt("result") ?: JSONObject.NULL),
                                            ),
                                        )
                                        else -> replyErr(replyProxy, callId, parsed.optString("error", "Script error"))
                                    }
                                }
                            }
                        } else {
                            // insertCSS / removeCSS; origin (USER/AUTHOR) is recorded on the
                            // style element — cascade order approx is the same for both.
                            val css = (files.mapNotNull { pkgText(it) } +
                                listOfNotNull(inj.optString("css").takeIf(String::isNotEmpty)))
                                .joinToString("\n")
                            val origin = inj.optString("origin", "AUTHOR")
                            val key = "osiris-wx-css-" + ext.row.id + "-" + origin + "-" + css.hashCode()
                            val js = if (op == "wx.scripting.insertCSS") {
                                "(function(){var st=document.createElement('style');" +
                                    "st.setAttribute('data-osiris-wx-css',${JSONObject.quote(key)});" +
                                    "st.setAttribute('data-osiris-wx-origin',${JSONObject.quote(origin)});" +
                                    "st.textContent=${JSONObject.quote(css)};" +
                                    "(document.head||document.documentElement).appendChild(st);})();"
                            } else {
                                "document.querySelectorAll('[data-osiris-wx-css='+" +
                                    "${JSONObject.quote("\"" + key + "\"")}+']').forEach(function(e){e.remove();});"
                            }
                            if (js.isNotBlank() && targetTab > 0L) {
                                main.post { onWxExecuteInTab?.invoke(targetTab, js) }
                            }
                            replyOkAny(replyProxy, callId, JSONArray())
                        }
                    }
                } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.action.getBadgeText" -> if (ext.kind == "webext") {
                replyOkAny(replyProxy, callId, wxActionBadges[ext.row.id].orEmpty())
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            "wx.action.getTitle" -> if (ext.kind == "webext") {
                replyOkAny(replyProxy, callId, actionTitle(ext.row.id, ext.row.name))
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
                recordRuntimeError(ext.row.id, args.optString("message", ""))
                replyOk(replyProxy, callId, JSONObject().put("ok", true))
            } else replyErr(replyProxy, callId, "Not a WebExtension")

            else -> if (ext.kind == "webext" &&
                handleWxExtraOp(ext, op, args, replyProxy, callId, tabId, incognito, profileName)
            ) Unit else replyErr(replyProxy, callId, "Unknown op")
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

    /** Persist a whole storage.set batch atomically (one Db transaction / one lock). */
    private fun writeWxStorageBatch(
        extId: String,
        area: String,
        incognito: Boolean,
        entries: Map<String, String>,
    ) {
        if (entries.isEmpty()) return
        val (maxTotal, maxItem, maxItems) = ExtMeta.wxStorageQuota(
            area, "unlimitedStorage" in byId[extId]?.webExt?.permissions.orEmpty())
        if (area == "session") {
            val map = wxSessionStorage.getOrPut(extId to incognito) { ConcurrentHashMap() }
            synchronized(map) {
                val projected = map.toMutableMap()
                for ((k, v) in entries) {
                    ExtMeta.validateInMemoryStorageQuota(projected, k, v, maxTotal, maxItem, maxItems)
                    projected[k] = v
                }
                map.putAll(entries)
            }
            return
        }
        val prefixed = entries.mapKeys { "$area:${it.key}" }
        if (!incognito) {
            // Db must enforce this area's quota, not its 10 MB/4 MB default:
            // unlimitedStorage local (256 MB/64 MB) and sync (100 KB/8 KB)
            // both died at the Db layer after passing the wx check above.
            Db.extSet(extId, prefixed, maxTotal, maxItem, keyPrefix = "$area:")
            return
        }
        val map = incogStorage.getOrPut(extId) { ConcurrentHashMap() }
        synchronized(map) {
            val projected = readWxStorage(extId, area, incognito = true, keys = null).toMutableMap()
            for ((k, v) in entries) {
                ExtMeta.validateInMemoryStorageQuota(projected, k, v, maxTotal, maxItem, maxItems)
                projected[k] = v
            }
            map.putAll(prefixed)
        }
    }

    private fun deleteWxStorageBatch(
        extId: String,
        area: String,
        incognito: Boolean,
        keys: List<String>,
    ) {
        if (keys.isEmpty()) return
        if (area == "session") {
            wxSessionStorage[extId to incognito]?.let { map ->
                synchronized(map) { keys.forEach { map.remove(it) } }
            }
            return
        }
        val prefixed = keys.map { "$area:$it" }
        if (!incognito) {
            Db.extRemove(extId, prefixed)
            return
        }
        incogStorage[extId]?.let { map ->
            synchronized(map) { prefixed.forEach { map.remove(it) } }
        }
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
    fun buildExtensionPageShim(ext: LoadedExt, contextKind: String, bridgeName: String = WX_PAGE_BRIDGE): String? {
        val m = ext.webExt ?: return null
        val pkgDir = File(File(extRoot, ext.row.id), "pkg")
        val manifestFile = File(pkgDir, "manifest.json")
        val manifestText = if (manifestFile.isFile) manifestFile.readText().trimStart('\uFEFF') else "{}"
        return WebExtShim.buildApiShim(
            bridgeName = bridgeName,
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
        profileName: String? = null,
    ): WebViewCompat.WebMessageListener =
        makeListener(tabId = pageTabId, incognito = incognito, profileName = profileName, expectedExt = ext)

    private fun executeWxFetch(
        rawUrl: String,
        method: String,
        reqHeaders: JSONObject?,
        bodyData: String?,
        hostPerms: List<String>,
        bodyBytes: ByteArray? = null,
        credentials: String = "omit",
        incognito: Boolean = false,
        redirectMode: String = "follow",
        referrer: String = "",
        cacheMode: String = "default",
        profileName: String? = null,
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
        if (referrer == "no-referrer") {
            activeHeaders.keys.removeIf { it.equals("Referer", true) }
        } else if (referrer.isNotBlank() &&
            activeHeaders.keys.none { it.equals("Referer", true) }
        ) {
            activeHeaders["Referer"] = referrer
        }
        when (cacheMode) {
            "no-store", "no-cache", "reload" -> {
                activeHeaders["Cache-Control"] = "no-cache"
                activeHeaders["Pragma"] = "no-cache"
            }
            "only-if-cached" -> throw IOException("only-if-cached is not supported for extension fetch")
        }
        val includeCookies = credentials == "include"
        var curUrl = rawUrl
        var curMethod = method
        var curBody = bodyData
        var curBodyBytes = bodyBytes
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
                    // Only credentials:"include" sends cookies cross-origin;
                    // same-origin/omit must not leak the profile's cookies.
                    if (includeCookies &&
                        activeHeaders.keys.none { it.equals("Cookie", true) }
                    ) {
                        cookieManagerFor(incognito, profileName)?.getCookie(curUrl)?.takeIf(String::isNotEmpty)?.let {
                            conn.setRequestProperty("Cookie", it)
                        }
                    }
                    val sendBytes = curBodyBytes ?: curBody?.toByteArray(Charsets.UTF_8)
                    if (sendBytes != null && curMethod in setOf("POST", "PUT", "PATCH", "DELETE")) {
                        val outBytes = sendBytes
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(outBytes.size)
                        bodySent = true
                        conn.outputStream.use { it.write(outBytes) }
                    }
                    val code = conn.responseCode
                    if (includeCookies) {
                        // Every hop's Set-Cookie counts, redirect hops included.
                        runCatching {
                            conn.headerFields.entries
                                .firstOrNull { it.key?.equals("Set-Cookie", true) == true }
                                ?.value?.forEach { sc -> cookieManagerFor(incognito, profileName)?.setCookie(curUrl, sc) }
                        }
                    }
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        when (redirectMode) {
                            "error" -> throw IOException("Redirect mode is error")
                            "manual" -> return JSONObject()
                                .put("status", code)
                                .put("statusText", conn.responseMessage ?: "")
                                .put("url", curUrl)
                                .put("headers", JSONObject())
                                .put("bodyBase64", "")
                                .put("opaqueRedirect", true)
                                .put("redirected", hop > 0)
                        }
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Empty redirect")
                        val nextUrl = URL(u, loc).toString()
                        val (nextMethod, nextBody) = ExtMeta.redirectMethodAndBody(code, curMethod, curBody)
                        if (nextMethod != curMethod) curBodyBytes = null
                        curMethod = nextMethod
                        curBody = nextBody
                        ExtMeta.stripCrossOriginHeaders(activeHeaders, curUrl, nextUrl)
                        redirectTarget = nextUrl
                        break
                    }
                    val declared = conn.contentLengthLong
                    if (declared > MAX_XHR_BYTES) throw SecurityException("Response exceeds ${MAX_XHR_BYTES / (1024 * 1024)} MB limit")
                    val stream = if (curMethod == "HEAD") null else (runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream)
                    val bytes = readBounded(stream, MAX_XHR_BYTES)
                    val respHdrs = JSONObject()
                    for ((k, v) in conn.headerFields) {
                        // Set-Cookie is a forbidden response header in fetch().
                        if (k != null && !v.isNullOrEmpty() && !k.equals("Set-Cookie", true)) {
                            respHdrs.put(k, v.joinToString(", "))
                        }
                    }
                    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    return JSONObject()
                        .put("status", code)
                        .put("statusText", conn.responseMessage ?: "")
                        .put("url", curUrl)
                        .put("headers", respHdrs)
                        .put("bodyBase64", b64)
                        .put("redirected", hop > 0)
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
        bridgeName: String = ISOLATED_BRIDGE,
    ): String? {
        val m = ext.webExt ?: return null
        val registeredArr = registeredScripts(ext)
        val cacheKey = ext.row.id + "|" + ext.row.version + "|" + worldFilter + "|" +
            includeApiShim + "|" + bridgeName + "|" + registeredArr.toString().hashCode() + "|" +
            config(ext.row.id).hashCode() + "|" +
            clickGrants.filter { it.startsWith(ext.row.id + "|") }.hashCode()
        bundleCache[cacheKey]?.let { return it }
        // Manifest content_scripts plus dynamically registered ones (scripting API;
        // uBO Lite registers all of its cosmetic/scriptlet scripts this way).
        val registered = registeredArr.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val sc = arr.optJSONObject(i) ?: return@mapNotNull null
                fun sList(k: String) = sc.optJSONArray(k)?.let { a ->
                    (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
                }.orEmpty()
                WebExtPkg.ContentScript(
                    matches = sList("matches"),
                    excludeMatches = sList("excludeMatches"),
                    js = sList("js"),
                    css = sList("css"),
                    runAt = sc.optString("runAt", "document_idle"),
                    allFrames = sc.optBoolean("allFrames", false),
                    world = sc.optString("world", "ISOLATED"),
                    matchAboutBlank = sc.optBoolean("matchAboutBlank", false),
                    matchOriginAsFallback = sc.optBoolean("matchOriginAsFallback", false),
                    includeGlobs = sList("includeGlobs"),
                    excludeGlobs = sList("excludeGlobs"),
                    cssOrigin = sc.optString("cssOrigin", "author"),
                    persistAcrossSessions = sc.optBoolean("persistAcrossSessions", true),
                ) to (sc.optString("inlineCode").takeIf(String::isNotEmpty) to
                    (sc.optString("source") == "userScripts" &&
                        !sc.optString("userWorld", "USER_SCRIPT").equals("MAIN", true)))
            }
        }
        val filtered = (m.contentScripts.map { it to (null as String? to false) } + registered)
            .filter { (cs, _) -> cs.world.equals(worldFilter, ignoreCase = true) && cs.matches.isNotEmpty() }
        if (filtered.isEmpty()) return null
        val pkgDir = File(File(extRoot, ext.row.id), "pkg")
        val entries = filtered.mapNotNull { (cs, inlineAndUser) ->
            val (inlineCode, isUserScript) = inlineAndUser
            // Dynamic registerContentScripts paths are raw extension input:
            // keep reads inside pkg/ or "../../<other>/wx-state.json" leaks.
            fun pkgFile(rel: String): File? {
                val f = File(pkgDir, rel)
                val root = runCatching { pkgDir.canonicalPath }.getOrNull() ?: return null
                val path = runCatching { f.canonicalPath }.getOrNull() ?: return null
                return f.takeIf { it.isFile && (path == root || path.startsWith(root + File.separator)) }
            }
            val cssBodies = cs.css.mapNotNull { rel -> pkgFile(rel)?.readText() }
            val jsBodies = cs.js.mapNotNull { rel -> pkgFile(rel)?.readText() }
            if (cssBodies.isEmpty() && jsBodies.isEmpty() && inlineCode.isNullOrEmpty()) return@mapNotNull null
            WebExtShim.ScriptEntry(
                matches = cs.matches,
                excludeMatches = cs.excludeMatches,
                allFrames = cs.allFrames,
                runAt = cs.runAt,
                cssBodies = cssBodies,
                jsBodies = jsBodies,
                matchAboutBlank = cs.matchAboutBlank,
                matchOriginAsFallback = cs.matchOriginAsFallback,
                includeGlobs = cs.includeGlobs,
                excludeGlobs = cs.excludeGlobs,
                inlineCode = listOfNotNull(inlineCode),
                cssOrigin = cs.cssOrigin,
                userScript = isUserScript,
            )
        }
        if (entries.isEmpty()) return null
        val manifestFile = File(pkgDir, "manifest.json")
        val manifestText = if (manifestFile.isFile) manifestFile.readText().trimStart('\uFEFF') else "{}"
        val built = WebExtShim.buildContentScriptBundle(
            bridgeName = bridgeName,
            extId = ext.row.id,
            secret = ext.secret,
            manifestJson = manifestText,
            locales = m.locales,
            entries = entries,
            includeApiShim = includeApiShim,
            // Fetch/XHR proxy only in the isolated world: in the page-world
            // fallback it would hand the site a CORS-bypass oracle.
            includeFetchProxy = includeApiShim && bridgeName == ISOLATED_BRIDGE,
        )
        if (bundleCache.size > 64) bundleCache.clear()
        val guarded = wrapSiteGuard(ext, built)
        bundleCache[cacheKey] = guarded
        return guarded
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
        siteGuardJs(ext).takeIf { it.isNotEmpty() }?.let { codeSb.append("if(!").append(it).append(")return;\n") }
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
            val txt = if (rf.isFile && rf.length() <= 2 * 1024 * 1024) rf.readText() else ""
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

    private fun parseRow(r: ExtRow, secret: String): LoadedExt? {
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

        // Row kind is authoritative (official isSupportedKind): a script/style
        // row runs as script/style whatever the manifest claims, and an
        // unknown kind is ignored, never deleted.
        val kind = when (r.kind) {
            "userscript", "userstyle", "webext" -> r.kind
            else -> m.optString("kind", "").takeIf { it in setOf("userscript", "userstyle", "webext") }
                ?: return null
        }
        val webExt = if (kind == "webext") WebExtPkg.fromManifestJson(m) else null
        // A WebExtension with no manifest content_scripts (uBO Lite registers
        // them dynamically via scripting) has empty matches; without a fallback
        // every content-script RPC died at "Origin not permitted" and the
        // extension looked installed but did nothing on pages. Its host
        // permissions are the sites it may run on.
        val effectiveMatches = if (webExt != null && matches.isEmpty()) webExt.hostPermissions else matches
        return LoadedExt(
            row = r, secret = secret,
            kind = kind,
            namespace = m.optString("namespace", ""),
            matches = effectiveMatches, includes = includes,
            excludes = strList("excludes"), excludeMatches = strList("excludeMatches"),
            runAt = m.optString("runAt", "document-idle"),
            injectInto = m.optString("injectInto", "auto"),
            noFrames = m.optBoolean("noFrames", false),
            grants = strList("grants"), connects = strList("connects"),
            requires = reqs, resources = ress,
            webAccessible = strList("webAccessible"), warnings = strList("warnings"),
            // A WebExtension with no manifest content_scripts (uBO Lite registers them
            // dynamically) still needs bridge origins, from its host permissions.
            originRules = run {
                val registered = if (webExt != null) {
                    readWxState(r.id).optJSONArray("registeredScripts")?.let { arr ->
                        (0 until arr.length()).flatMap { i ->
                            arr.optJSONObject(i)?.optJSONArray("matches")?.let { a ->
                                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }
                            }.orEmpty()
                        }
                    }.orEmpty()
                } else emptyList()
                val base = effectiveMatches + registered
                if (base.any { it == "<all_urls>" || it == "*://*/*" }) setOf("*")
                else ExtMeta.originRulesFor(base, includes)
            },
            webExt = webExt,
        )
    }

    private fun findExisting(meta: ExtMeta.ParsedMeta, sourceUrl: String?): LoadedExt? {
        // Kind must match: a userscript named like an installed WebExtension
        // (namespace "") must not overwrite it and inherit its state.
        if (!sourceUrl.isNullOrBlank()) {
            loadedList.firstOrNull { it.kind == meta.kind && it.row.sourceUrl == sourceUrl }?.let { return it }
        }
        return loadedList.firstOrNull { it.kind == meta.kind && it.row.name == meta.name && it.namespace == meta.namespace }
    }

    private fun findExistingPackage(m: WebExtPkg.Manifest, sourceUrl: String?): LoadedExt? {
        // Identity only: store id, package identity (Gecko id / Chrome key
        // id), then exact source URL. Name-only matching let a same-name
        // fork overwrite another extension and inherit its wx-state.
        if (!m.storeId.isNullOrBlank()) {
            loadedList.firstOrNull { it.webExt?.storeId == m.storeId }?.let { return it }
        }
        if (!m.identityId.isNullOrBlank()) {
            loadedList.firstOrNull { it.webExt?.identityId == m.identityId }?.let { return it }
        }
        if (!sourceUrl.isNullOrBlank()) {
            loadedList.firstOrNull { it.row.sourceUrl == sourceUrl }?.let { return it }
        }
        return null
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
                if (total > maxBytes) throw SecurityException("Download exceeds ${maxBytes / (1024 * 1024)} MB limit")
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
                conn.setRequestProperty("User-Agent", "ORION-Extensions")
                // Identity: no transparent gzip, so counted bytes are the
                // package bytes themselves (a gzipped XPI counted decompressed).
                conn.setRequestProperty("Accept-Encoding", "identity")
                try {
                    val code = conn.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Empty redirect")
                        nextRedirect = URL(u, loc).toString()
                        break
                    }
                    if (code !in 200..299) throw IllegalStateException("HTTP $code for $curUrl")
                    val declared = conn.contentLengthLong
                    if (declared > maxBytes) throw SecurityException(
                        "Download exceeds ${maxBytes / (1024 * 1024)} MB limit (${declared / (1024 * 1024)} MB from $host)",
                    )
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
                    if (declared > MAX_XHR_BYTES) throw SecurityException("Response exceeds ${MAX_XHR_BYTES / (1024 * 1024)} MB limit")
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

    /** Type-aware block response: media stalls/retries on 204, fetch needs CORS. */
    private fun blockedResp(resType: String): WebResourceResponse =
        if (resType == "media") {
            WebResourceResponse(
                "text/plain", "utf-8", 403, "Blocked by Extension",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(ByteArray(0)),
            )
        } else {
            WebResourceResponse(
                "text/plain", "utf-8", 204, "Blocked by Extension",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(ByteArray(0)),
            )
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
