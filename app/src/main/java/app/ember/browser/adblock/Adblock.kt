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
    private const val ENGINE_FORMAT = 4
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
        FilterList("ubo-cookies", "uBlock filters – Cookie notices", "$UBO/annoyances-cookies.txt", trusted = true, cookies = true),
        FilterList("easylist-cookies", "EasyList Cookie", "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", cookies = true),
    )

    /** The lists in use with the current settings. */
    val activeLists get() = allLists.filter { !it.cookies || Prefs.hideCookieBanners }
    private fun listsKey() = activeLists.joinToString(",") { it.id }

    private lateinit var dir: File
    private lateinit var app: Context
    private val lock = ReentrantReadWriteLock()
    @Volatile private var handle = 0L
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var status: String = "Starting…"
        private set
    val ready get() = handle != 0L
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val engineListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    /** Called (main thread) after a new engine is in use, e.g. to refresh injected scriptlets. */
    @Volatile var onEngineChanged: (() -> Unit)? = null
    fun addEngineChangedListener(l: () -> Unit) { engineListeners.addIfAbsent(l) }
    fun removeEngineChangedListener(l: () -> Unit) { engineListeners.remove(l) }

    fun onStatusChange(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun offStatusChange(l: () -> Unit) { listeners.remove(l) }
    private fun setStatus(s: String) {
        status = s
        Log.i(TAG, s)
        main.post { listeners.forEach { it() } }
    }

    fun init(c: Context) {
        app = c.applicationContext
        dir = File(c.filesDir, "adblock").apply { mkdirs() }
        io.execute {
            val dat = File(dir, "engine-v$ENGINE_FORMAT.dat")
            if (dat.exists()) {
                val t = System.nanoTime()
                val h = runCatching { AdblockNative.deserialize(dat.readBytes()) }.getOrDefault(0L)
                if (h != 0L) {
                    addResources(h)
                    swap(h)
                    setStatus("Ready (loaded in ${(System.nanoTime() - t) / 1_000_000} ms)")
                }
            }
            if (handle == 0L || System.currentTimeMillis() - Prefs.listsUpdatedAt > UPDATE_EVERY_MS || Prefs.listsKey != listsKey()) {
                updateNow()
            }
        }
    }

    /** Download all lists and rebuild the engine (runs on the adblock thread). */
    fun update() = io.execute { updateNow() }

    private fun updateNow() {
        setStatus("Updating filter lists…")
        val lists = activeLists
        val texts = ArrayList<String>()
        val trusted = ArrayList<Boolean>()
        var failed = 0
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrDefault(JSONObject())
        for (l in lists) {
            val f = File(dir, "${l.id}.txt")
            val txt = runCatching { download(l, f, meta) }.getOrNull()
            val raw = txt ?: if (f.exists()) f.readText() else null
            if (txt == null) failed++
            if (raw != null) { texts += Lists.preprocess(raw) { include(it, l.url) }; trusted += l.trusted }
        }
        writeAtomicText(File(dir, "meta.json"), meta.toString())
        if (texts.isEmpty()) {
            setStatus(if (ready) "Update failed, using saved lists" else "No filter lists yet (offline?)")
            return
        }
        val t = System.nanoTime()
        val h = AdblockNative.createFromLists(texts.toTypedArray(), trusted.toBooleanArray())
        texts.clear()
        val ms = (System.nanoTime() - t) / 1_000_000
        runCatching {
            val bytes = AdblockNative.serialize(h)
            if (bytes != null && bytes.isNotEmpty()) {
                val target = File(dir, "engine-v$ENGINE_FORMAT.dat")
                val tmp = File(dir, "engine-v$ENGINE_FORMAT.dat.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) { target.writeBytes(bytes); tmp.delete() }
                dir.listFiles { f -> f.name.endsWith(".dat") && f.name != target.name }?.forEach { it.delete() }
            }
        }
        addResources(h)
        swap(h)
        Prefs.listsKey = listsKey()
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
            if (txt.length < 100) return null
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
        if (txt != null) writeAtomicText(cache, txt)
        return txt ?: cache.takeIf { it.exists() }?.readText()
    }

    /** uBO's scriptlets and redirect stubs (assets/adblock-resources.json, see tools/gen-resources.mjs). */
    private fun addResources(h: Long) {
        val json = runCatching { app.assets.open("adblock-resources.json").bufferedReader().use { it.readText() } }.getOrNull() ?: return
        val n = AdblockNative.useResources(h, json)
        Log.i(TAG, "resources: $n")
    }

    private fun swap(h: Long) {
        val old = lock.write { val o = handle; handle = h; o }
        if (old != 0L) AdblockNative.destroy(old)
        main.post {
            onEngineChanged?.invoke()
            engineListeners.forEach { it() }
        }
    }

    // ------------------------------------------------------------------ network blocking

    private val EMPTY = ByteArray(0)

    /** Returns an empty response (or a harmless stub) if the request should be blocked, else null. */
    fun intercept(req: WebResourceRequest, pageUrl: String?): WebResourceResponse? {
        if (!Prefs.adblockEnabled || req.isForMainFrame || handle == 0L) return null
        // the #part never reaches the server (an SVG sprite's "icons.svg#search"); as uBO, rules don't see it
        val url = req.url.toString().substringBefore('#')
        if (!url.startsWith("http")) return null
        val source = pageUrl?.takeIf { it.startsWith("http") } ?: url
        if (Prefs.isAdblockDisabledFor(Uri.parse(source).host)) return null
        val type = requestType(req)
        val method = req.method?.takeIf { it.isNotBlank() } ?: "GET"
        val r = lock.read { if (handle != 0L) AdblockNative.check(handle, url, source, type, method) else null } ?: return null
        if (r.startsWith("data:")) dataResponse(r)?.let { return it }
        // A failed-looking reply, as uBO gives; harmless stand-ins only where a rule asks ($redirect, above).
        return WebResourceResponse("text/plain", "utf-8", 200, "OK", CORS, ByteArrayInputStream(EMPTY))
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
            ext in MEDIA || accept.startsWith("video/") || accept.startsWith("audio/") -> "media"
            accept.startsWith("text/html") -> "sub_frame"
            h.keys.any { it.equals("X-Requested-With", true) } -> "xmlhttprequest"
            else -> "other"
        }
    }

    private val IMG = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp")
    private val FONT = setOf("woff", "woff2", "ttf", "otf", "eot")
    private val MEDIA = setOf("mp4", "webm", "m3u8", "mp3", "m4a", "ogg", "ts", "mpd")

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
        @JavascriptInterface
        fun cosmetic(url: String): String {
            if (!Prefs.adblockEnabled || handle == 0L) return "{}"
            if (Prefs.isAdblockDisabledFor(runCatching { Uri.parse(url).host }.getOrNull())) return "{}"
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
        fun generic(classesJson: String, idsJson: String, exceptionsJson: String): String {
            if (!Prefs.adblockEnabled || handle == 0L) return "[]"
            val c = jsonArray(classesJson); val i = jsonArray(idsJson); val e = jsonArray(exceptionsJson)
            return lock.read { if (handle != 0L) AdblockNative.hiddenClassIdSelectors(handle, c, i, e) ?: "[]" else "[]" }
        }

        private fun jsonArray(s: String): Array<String> = runCatching {
            val a = org.json.JSONArray(s); Array(a.length()) { a.getString(it) }
        }.getOrDefault(emptyArray())
    }
}
