package app.ember.browser.adblock

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import app.ember.browser.data.Prefs
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A filter list. [trusted] = published by uBlock Origin itself, so its rules may use uBO's
 * "trusted-*" scriptlets (as in uBO). [cookies] = only used while "Hide cookie banners" is on.
 */
data class FilterList(val id: String, val name: String, val url: String, val trusted: Boolean = false, val cookies: Boolean = false)

/**
 * Owns the native adblock engine: loading the cached engine at startup, downloading and
 * compiling filter lists, and answering block / cosmetic queries from WebView threads.
 */
object Adblock {
    private const val TAG = "EmberAdblock"
    /** Bump when the Rust side changes the serialized format or how lists are parsed. */
    private const val ENGINE_FORMAT = 5
    private const val UPDATE_EVERY_MS = 4L * 24 * 3600 * 1000
    private const val UBO = "https://ublockorigin.github.io/uAssets/filters"

    val allLists = listOf(
        FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt"),
        FilterList("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt"),
        FilterList("ubo-filters", "uBlock filters", "$UBO/filters.txt", trusted = true),
        FilterList("ubo-privacy", "uBlock filters – Privacy", "$UBO/privacy.txt", trusted = true),
        FilterList("ubo-unbreak", "uBlock filters – Unbreak", "$UBO/unbreak.txt", trusted = true),
        FilterList("ubo-quick", "uBlock filters – Quick fixes", "$UBO/quick-fixes.txt", trusted = true),
        FilterList("ubo-badware", "uBlock filters – Badware risks", "$UBO/badware.txt", trusted = true),
        FilterList("pgl", "Peter Lowe's list", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=1&mimetype=plaintext"),
        FilterList("adguard-mobile", "AdGuard Mobile ads filter", "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_11_Mobile/filter.txt"),
        FilterList("indianlist", "IndianList", "https://easylist-downloads.adblockplus.org/indianlist.txt"),
        FilterList("ubo-cookies", "uBlock filters – Cookie notices", "$UBO/annoyances-cookies.txt", trusted = true, cookies = true),
        FilterList("easylist-cookies", "EasyList Cookie", "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", cookies = true),
    )

    /** The lists in use with the current settings: per-list switch on, and cookie
     *  lists only while "Hide cookie banners" is on. */
    val activeLists get() = allLists.filter { Prefs.filterListEnabled(it.id) && (!it.cookies || Prefs.hideCookieBanners) }
    private fun listsKey() = activeLists.joinToString(",") { it.id }

    private lateinit var dir: File
    private lateinit var app: Context
    private val lock = ReentrantReadWriteLock()
    @Volatile private var handle = 0L
    /** Second engine holding only the lists' $popup/$popunder rules (see Lists.popupRules). */
    @Volatile private var popupHandle = 0L
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var status: String = "Starting…"
        private set
    val ready get() = handle != 0L
    /** Lists are switched on but no engine has landed yet (first launch / rebuild):
     *  a popup opened now cannot be judged yet, so the caller holds it instead of
     *  waving it through. All lists off is not pending — that is a choice. */
    val enginePending get() = handle == 0L && activeLists.isNotEmpty()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    /** Called (main thread) after a new engine is in use, e.g. to refresh injected scriptlets. */
    @Volatile var onEngineChanged: (() -> Unit)? = null

    fun onStatusChange(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeStatusListener(l: () -> Unit) { listeners.remove(l) }
    fun offStatusChange(l: () -> Unit) { listeners.remove(l) }
    private fun setStatus(s: String) {
        status = s
        Log.i(TAG, s)
        main.post { listeners.toList().forEach { it() } }
    }

    fun init(c: Context) {
        app = c.applicationContext
        dir = File(c.filesDir, "adblock").apply { mkdirs() }
        io.execute {
            val dat = File(dir, "engine-v$ENGINE_FORMAT.dat")
            // Only serve the cached engine if it was built from the lists now in use;
            // a stale set (cookie lists toggled) is rebuilt below instead of served.
            if (dat.exists() && activeLists.isNotEmpty() && Prefs.listsKey == listsKey()) {
                val t = System.nanoTime()
                val h = runCatching { AdblockNative.deserialize(dat.readBytes()) }.getOrDefault(0L)
                if (h != 0L) {
                    addResources(h)
                    val pdat = File(dir, "engine-popup-v$ENGINE_FORMAT.dat")
                    val ph = if (pdat.exists())
                        runCatching { AdblockNative.deserialize(pdat.readBytes()) }.getOrDefault(0L) else 0L
                    swap(h, ph)
                    setStatus("Ready (loaded in ${(System.nanoTime() - t) / 1_000_000} ms)")
                }
            }
            val lastTry = maxOf(Prefs.listsUpdatedAt, Prefs.listsAttemptAt)
            // popupHandle == 0 with a main engine up means the cache predates the popup
            // engine: rebuild once so $popup rules exist (list texts are already saved).
            if (handle == 0L || (popupHandle == 0L && activeLists.isNotEmpty()) ||
                System.currentTimeMillis() - lastTry > UPDATE_EVERY_MS || Prefs.listsKey != listsKey()) {
                update()
            }
        }
    }

    private val updateLock = Any()
    private var updateRunning = false
    private var updatePending = false

    /**
     * Download all lists and rebuild the engine (runs on the adblock thread). Calls made
     * while an update runs coalesce into one rerun afterwards (settings may have changed
     * meanwhile), instead of queueing a full rebuild each.
     */
    fun update() {
        synchronized(updateLock) {
            if (updateRunning) { updatePending = true; return }
            updateRunning = true
        }
        io.execute {
            while (true) {
                runCatching { updateNow() }.onFailure {
                    Log.w(TAG, "update failed", it)
                    setStatus(if (ready) "Update failed, using saved lists" else "No filter lists yet (offline?)")
                }
                synchronized(updateLock) {
                    if (updatePending) updatePending = false
                    else { updateRunning = false; return@execute }
                }
            }
        }
    }

    private fun updateNow() {
        val lists = activeLists
        if (lists.isEmpty()) {
            // Every list switched off: no engine at all, and no stale cached
            // engine may come back on the next start.
            swap(0L, 0L)
            runCatching { File(dir, "engine-v$ENGINE_FORMAT.dat").delete() }
            runCatching { File(dir, "engine-popup-v$ENGINE_FORMAT.dat").delete() }
            Prefs.listsKey = listsKey()
            Prefs.listsAttemptAt = System.currentTimeMillis()
            setStatus("All filter lists off")
            return
        }
        setStatus("Updating filter lists…")
        val texts = ArrayList<String>()
        val popupTexts = ArrayList<String>()
        val trusted = ArrayList<Boolean>()
        var failed = 0
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrDefault(JSONObject())
        for (l in lists) {
            val f = File(dir, "${l.id}.txt")
            val txt = runCatching { download(l, f, meta) }.getOrNull()
            val raw = txt ?: if (f.exists()) f.readText() else null
            if (txt == null) failed++
            if (raw != null) {
                val clean = Lists.preprocess(raw) { include(it, l.url) }
                texts += clean; popupTexts += Lists.popupRules(clean); trusted += l.trusted
            }
        }
        writeAtomicText(File(dir, "meta.json"), meta.toString())
        if (texts.isEmpty()) {
            if (ready) Prefs.listsAttemptAt = System.currentTimeMillis()
            setStatus(if (ready) "Update failed, using saved lists" else "No filter lists yet (offline?)")
            return
        }
        val t = System.nanoTime()
        val h = AdblockNative.createFromLists(texts.toTypedArray(), trusted.toBooleanArray())
        texts.clear()
        val ph = AdblockNative.createFromLists(popupTexts.toTypedArray(), trusted.toBooleanArray())
        popupTexts.clear()
        val ms = (System.nanoTime() - t) / 1_000_000
        saveEngine(h, "engine-v$ENGINE_FORMAT.dat")
        saveEngine(ph, "engine-popup-v$ENGINE_FORMAT.dat")
        dir.listFiles { f -> f.name.endsWith(".dat") && !f.name.endsWith("-v$ENGINE_FORMAT.dat") }
            ?.forEach { it.delete() }
        addResources(h)
        swap(h, ph)
        Prefs.listsKey = listsKey()
        Prefs.listsAttemptAt = System.currentTimeMillis()
        if (failed == 0) Prefs.listsUpdatedAt = System.currentTimeMillis()
        setStatus("Ready · ${lists.size - failed}/${lists.size} lists updated · built in $ms ms")
    }

    /**
     * Fetches a list, or returns the saved copy when the server says it hasn't changed
     * (ETag / Last-Modified), so a routine update downloads almost nothing.
     */
    private fun download(l: FilterList, saved: File, meta: JSONObject): String? {
        val c = URL(l.url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "OSIRIS")
            val m = meta.optJSONObject(l.id)
            if (saved.exists() && m != null) {
                m.optString("etag").takeIf { it.isNotEmpty() }?.let { c.setRequestProperty("If-None-Match", it) }
                m.optString("lm").takeIf { it.isNotEmpty() }?.let { c.setRequestProperty("If-Modified-Since", it) }
            }
            if (c.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED && saved.exists()) return saved.readText()
            if (c.responseCode != 200) return null
            val txt = readBoundedText(c.inputStream, 32 * 1024 * 1024) ?: return null
            if (txt.length < 100 || looksHtml(txt)) return null // captive portal / error page: keep the saved copy
            writeAtomicText(saved, txt)
            meta.put(l.id, JSONObject().put("etag", c.getHeaderField("ETag") ?: "").put("lm", c.getHeaderField("Last-Modified") ?: ""))
            return txt
        } finally {
            c.disconnect()
        }
    }

    private fun readBoundedText(inp: java.io.InputStream, maxBytes: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        inp.use {
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun writeAtomicText(target: File, text: String) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) { target.writeText(text); tmp.delete() }
        }
    }

    /** An `!#include`d sub-list from the parent's folder, cached for offline rebuilds. */
    private fun include(name: String, parentUrl: String): String? {
        if (name.contains('/') || name.contains("..")) return null // shortcut: uBO only includes siblings; widen if a list nests folders
        val scope = java.security.MessageDigest.getInstance("SHA-256").digest(parentUrl.substringBeforeLast('/').toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }
        val clean = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cache = File(dir, "inc-$scope-$clean")
        val txt = runCatching {
            val c = URL(parentUrl.substringBeforeLast('/') + "/" + name).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 15000; c.readTimeout = 30000
                if (c.responseCode == 200) readBoundedText(c.inputStream, 32 * 1024 * 1024) else null
            } finally { c.disconnect() }
        }.getOrNull()
        if (txt != null && !looksHtml(txt)) writeAtomicText(cache, txt)
        return txt?.takeIf { !looksHtml(it) } ?: cache.takeIf { it.exists() }?.readText()
    }

    /** A web page instead of a filter list (captive portal, CDN error): never save it as a list. */
    private fun looksHtml(txt: String): Boolean {
        val head = txt.trimStart().take(64).lowercase()
        return head.startsWith("<!doctype") || head.startsWith("<html")
    }

    /** uBO's scriptlets and redirect stubs (assets/adblock-resources.json, see tools/gen-resources.mjs). */
    private fun addResources(h: Long) {
        val json = runCatching { app.assets.open("adblock-resources.json").bufferedReader().use { it.readText() } }.getOrNull() ?: return
        val n = AdblockNative.useResources(h, json)
        Log.i(TAG, "resources: $n")
    }

    private fun saveEngine(h: Long, name: String) {
        runCatching {
            val bytes = AdblockNative.serialize(h)
            if (bytes != null && bytes.isNotEmpty()) {
                val target = File(dir, name)
                val tmp = File(dir, "$name.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) { target.writeBytes(bytes); tmp.delete() }
            }
        }
    }

    private fun swap(h: Long, ph: Long) {
        val (old, oldPopup) = lock.write {
            val o = handle to popupHandle; handle = h; popupHandle = ph; o
        }
        if (old != 0L) AdblockNative.destroy(old)
        if (oldPopup != 0L) AdblockNative.destroy(oldPopup)
        main.post { onEngineChanged?.invoke() }
    }

    // ------------------------------------------------------------------ network blocking

    private val EMPTY = ByteArray(0)

    /** Returns an empty response (or a harmless stub) if the request should be blocked, else null. */
    fun intercept(req: WebResourceRequest, pageUrl: String?): WebResourceResponse? {
        if (!Prefs.adblockEnabled || req.isForMainFrame || handle == 0L) return null
        // the #part never reaches the server (an SVG sprite's "icons.svg#search"); as uBO, rules don't see it
        val url = req.url.toString().substringBefore('#')
        if (!url.startsWith("http")) return null
        // The frame that asked: Referer names it (an embed player's origin), where the top
        // page URL would make every player request look first/third-party wrongly.
        val referer = req.requestHeaders["Referer"] ?: req.requestHeaders["referer"]
        val source = referer?.takeIf { it.startsWith("http") }
            ?: pageUrl?.takeIf { it.startsWith("http") } ?: url
        // Per-site off covers the whole tab: the frame that asked, and the top page
        // (a cross-origin iframe on an adblock-off site stays unblocked too).
        if (Prefs.isAdblockDisabledFor(Uri.parse(source).host) ||
            Prefs.isAdblockDisabledFor(pageUrl?.let { runCatching { Uri.parse(it).host }.getOrNull() })) return null
        val type = requestType(req)
        val method = req.method?.takeIf { it.isNotBlank() } ?: "GET"
        val r = lock.read { if (handle != 0L) AdblockNative.check(handle, url, source, type, method) else null } ?: return null
        if (r == "@@") return null // an exception rule matched: allow, whatever else matched
        if (r.startsWith("data:")) dataResponse(r)?.let { return it }
        // A failed-looking reply, as uBO gives; harmless stand-ins only where a rule asks
        // ($redirect, above). Media gets a real error: a 200-empty segment makes HLS/DASH
        // players stall and retry forever instead of skipping/erroring cleanly.
        return if (type == "media")
            WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", CORS, ByteArrayInputStream(EMPTY))
        else WebResourceResponse("text/plain", "utf-8", 200, "OK", CORS, ByteArrayInputStream(EMPTY))
    }

    /**
     * Should a popup/popunder tab headed to [url] (opened from [sourceUrl]) be blocked?
     * Two checks, both as type "document" (adblock-rust has no "popup" type — asking for
     * it silently matched $other rules and never a $popup rule):
     *  1. the popup engine: the lists' $popup/$popunder rules, rewritten to $document.
     *     An @@…$popup exception there allows the popup outright.
     *  2. unless [popupRulesOnly], the main engine: $document rules and plain
     *     ||ads.example^ domain rules as "document", plus generic patterns
     *     (||ads.example/banner^) as "other" — adblock-rust only upgrades the
     *     exact host-anchor shape to document, and a popup tab is not a page
     *     the user typed, so generic list patterns should still stop it.
     * [popupRulesOnly] is for hops that stay on the opener's own site, where a plain
     * subresource rule matching a path must not kill a legit same-site new tab.
     * A redirect stub counts as blocked — a popup has nowhere to serve a stub.
     * Main-frame loads in ordinary tabs are never checked; only tabs a page opened.
     */
    fun isPopupBlocked(url: String, sourceUrl: String?, method: String = "GET",
                       popupRulesOnly: Boolean = false): Boolean {
        // Its own switch, independent of the master adblock toggle: the lists
        // still decide what counts as a popup, so no lists on = nothing blocked.
        if (!Prefs.popupBlockerEnabled) return false
        val u = url.substringBefore('#')
        if (!u.startsWith("http")) return false
        val source = sourceUrl?.takeIf { it.startsWith("http") } ?: u
        // Per-site adblock off trusts the site both ways: popups it opens, and
        // popups headed to it (a trusted download/login host a plain rule names).
        if (Prefs.isAdblockDisabledFor(runCatching { Uri.parse(source).host }.getOrNull()) ||
            Prefs.isAdblockDisabledFor(runCatching { Uri.parse(u).host }.getOrNull())) return false
        val m = method.takeIf { it.isNotBlank() } ?: "GET"
        return lock.read {
            val pr = if (popupHandle != 0L) AdblockNative.check(popupHandle, u, source, "document", m) else null
            when {
                pr == "@@" -> false
                pr != null -> true
                popupRulesOnly || handle == 0L -> false
                else -> {
                    val r = AdblockNative.check(handle, u, source, "document", m)
                    if (r == "@@") false
                    else if (r != null) true
                    else {
                        val o = AdblockNative.check(handle, u, source, "other", m)
                        o != null && o != "@@"
                    }
                }
            }
        }
    }

    /** Stubs are fetched cross-origin by the page, so let it read them. */
    private val CORS = mapOf("Access-Control-Allow-Origin" to "*")

    private fun dataResponse(dataUrl: String): WebResourceResponse? = runCatching {
        val header = dataUrl.substring(5, dataUrl.indexOf(','))
        val body = dataUrl.substring(dataUrl.indexOf(',') + 1)
        val mime = header.substringBefore(';').ifEmpty { "text/plain" }
        val bytes = if (header.endsWith(";base64")) Base64.decode(body, Base64.DEFAULT) else Uri.decode(body).toByteArray()
        WebResourceResponse(mime, if (mime.startsWith("text/") || mime.endsWith("javascript") || mime.endsWith("json")) "utf-8" else null,
            200, "OK", CORS, ByteArrayInputStream(bytes))
    }.getOrNull()

    /** WebView doesn't report resource types, so infer them from Sec-Fetch-Dest, Accept, and file extension. */
    private fun requestType(req: WebResourceRequest): String {
        val h = req.requestHeaders
        val dest = h.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value?.lowercase()
        when (dest) {
            "script", "worker", "sharedworker", "serviceworker" -> return "script"
            "style" -> return "stylesheet"
            "image" -> return "image"
            "font" -> return "font"
            "audio", "video", "track" -> return "media"
            "iframe", "frame" -> return "sub_frame"
            "object", "embed" -> return "object"
        }
        val accept = (h.entries.firstOrNull { it.key.equals("Accept", true) }?.value ?: "").lowercase()
        val path = (req.url.path ?: "").lowercase()
        val ext = path.substringAfterLast('.', "")
        return when {
            accept.startsWith("text/css") || ext == "css" -> "stylesheet"
            accept.startsWith("image/") || ext in IMG -> "image"
            ext == "js" || ext == "mjs" -> "script"
            ext in FONT -> "font"
            ext in MEDIA || path.contains("videoplayback") || (req.url.host?.contains("googlevideo.com") == true) ||
                accept.startsWith("video/") || accept.startsWith("audio/") ||
                accept.contains("mpegurl") || accept.contains("dash+xml") -> "media"
            accept.startsWith("text/html") -> "sub_frame"
            h.keys.any { it.equals("X-Requested-With", true) } -> "xmlhttprequest"
            else -> "other"
        }
    }

    private val IMG = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp")
    private val FONT = setOf("woff", "woff2", "ttf", "otf", "eot")
    private val MEDIA = setOf("mp4", "webm", "m3u8", "mp3", "m4a", "ogg", "ts", "mpd",
        "m4s", "m4v", "mov", "mkv", "avi", "3gp", "aac", "opus", "flac", "wav", "oga", "ogv", "m4b", "cmfv", "cmfa")

    // ------------------------------------------------------------------ scriptlets under strict CSP

    /**
     * Origins whose Content-Security-Policy (or Trusted Types) refused the inline <script> that
     * carries scriptlets. For these the app registers the scriptlets as its own document-start
     * script, which CSP doesn't apply to. Remembered across restarts.
     */
    fun isCspOrigin(origin: String) = origin in Prefs.cspOrigins

    fun originOf(url: String): String? = runCatching {
        val u = Uri.parse(url)
        val scheme = u.scheme ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = u.host ?: return null
        if (u.port != -1) "$scheme://$host:${u.port}" else "$scheme://$host"
    }.getOrNull()

    /** The scriptlet code for a site ("" if none, or blocking is off there). */
    fun scriptletsFor(origin: String): String {
        if (!Prefs.adblockEnabled || handle == 0L) return ""
        if (Prefs.isAdblockDisabledFor(Uri.parse(origin).host)) return ""
        val json = lock.read { if (handle != 0L) AdblockNative.cosmetic(handle, "$origin/") ?: "{}" else "{}" }
        return runCatching { JSONObject(json).optString("script") }.getOrDefault("")
    }

    // ------------------------------------------------------------------ cosmetic filtering

    /**
     * Page side of the engine (cosmetic.js). One per WebView; [onCsp] is told when a page
     * refused the scriptlet <script> (called on a WebView thread).
     */
    class Bridge(private val docStart: Boolean, private val onCsp: (String) -> Unit) {
        /** Host of the tab's top page (one Bridge per WebView): per-site off covers its iframes. */
        @Volatile private var topHost: String? = null

        private fun offFor(url: String) =
            Prefs.isAdblockDisabledFor(runCatching { Uri.parse(url).host }.getOrNull()) ||
                Prefs.isAdblockDisabledFor(topHost)

        @JavascriptInterface
        fun cosmetic(url: String, isTop: Boolean): String {
            if (isTop) topHost = runCatching { Uri.parse(url).host }.getOrNull()
            if (!Prefs.adblockEnabled || handle == 0L) return "{}"
            if (offFor(url)) return "{}"
            val json = lock.read { if (handle != 0L) AdblockNative.cosmetic(handle, url) ?: "{}" else "{}" }
            // The app already injects this site's scriptlets itself (strict CSP).
            val origin = originOf(url)
            if (docStart && origin != null && isCspOrigin(origin)) {
                return runCatching { JSONObject(json).put("script", "").toString() }.getOrDefault(json)
            }
            return json
        }

        @JavascriptInterface
        fun cspBlocked(url: String) {
            if (docStart) onCsp(url)
        }

        @JavascriptInterface
        fun generic(url: String, classesJson: String, idsJson: String, exceptionsJson: String): String {
            if (!Prefs.adblockEnabled || handle == 0L) return "[]"
            if (offFor(url)) return "[]"
            val c = jsonArray(classesJson); val i = jsonArray(idsJson); val e = jsonArray(exceptionsJson)
            return lock.read { if (handle != 0L) AdblockNative.hiddenClassIdSelectors(handle, c, i, e) ?: "[]" else "[]" }
        }

        private fun jsonArray(s: String): Array<String> = runCatching {
            val a = org.json.JSONArray(s); Array(a.length()) { a.getString(it) }
        }.getOrDefault(emptyArray())
    }
}
