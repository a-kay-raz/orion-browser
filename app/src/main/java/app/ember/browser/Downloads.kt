package app.ember.browser

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import java.io.File

/**
 * Downloads via Android's DownloadManager (pause/resume/retry handled by the system);
 * blob: and data: URLs are saved directly. UI goes through [Ui] (the island).
 */
class Downloads(private val activity: Activity, private val ui: Ui) {

    internal companion object {
        const val MAX_DATA_URL_BYTES = 25 * 1024 * 1024
        const val MAX_BLOB_BYTES = 256L * 1024 * 1024
        const val MAX_BLOB_CHUNK_B64_CHARS = 4 * 1024 * 1024

        fun exceedsDataUrlCap(bodyLength: Int, isBase64: Boolean, maxBytes: Int = MAX_DATA_URL_BYTES): Boolean {
            if (bodyLength < 0) return true
            val estimated = if (isBase64) (bodyLength.toLong() * 3L) / 4L else bodyLength.toLong()
            return estimated > maxBytes.toLong()
        }
    }

    interface Ui {
        fun askDownload(name: String, onCancel: () -> Unit = {}, go: () -> Unit)
        fun say(text: String)
        /** progress 0..1, or -1 when unknown. done=true once finished. name=null clears. */
        fun downloadState(name: String?, progress: Float, sub: String, done: Boolean)
    }

    @Volatile private var destroyed = false
    private val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val main = Handler(Looper.getMainLooper())
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val activeIds = LinkedHashMap<Long, String>()
    private data class Retry(val url: String, val ua: String?, val mime: String, val cookies: CookieManager?)
    private val retries = mutableMapOf<Long, Retry>()
    private var saving = 0
    private var lastDoneId = -1L
    private val rnd = java.security.SecureRandom()
    private val blobLock = Any()
    private var pendingToken: String? = null
    private var activeToken: String? = null
    private var onBlobDone: (() -> Unit)? = null
    /** The last file saved from a blob: (not through the system downloader), for "Open". */
    private var lastBlob: Pair<Uri, String>? = null

    fun destroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        retries.clear()
        io.shutdownNow()
        synchronized(blobLock) {
            onBlobDone = null
            dropLocked()
        }
    }

    private fun uiPost(block: () -> Unit) {
        if (destroyed || activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (!destroyed && !activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    private fun runIo(task: () -> Unit) {
        if (io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun newToken(): String = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun extForMime(mime: String?): String? {
        val map = MimeTypeMap.getSingleton()
        return FileNames.extensionForMime(mime) { map.getExtensionFromMimeType(it) }
    }

    private fun storageMime(name: String, serverMime: String?): String {
        val map = MimeTypeMap.getSingleton()
        return FileNames.storageMimeFor(
            name = name,
            serverMime = serverMime,
            androidMimeForExt = { map.getMimeTypeFromExtension(it) },
            androidExtForMime = { map.getExtensionFromMimeType(it) },
        )
    }

    private fun hasConflictingMime(name: String, serverMime: String?): Boolean {
        val map = MimeTypeMap.getSingleton()
        return FileNames.hasConflictingServerMime(
            name = name,
            serverMime = serverMime,
            androidMimeForExt = { map.getMimeTypeFromExtension(it) },
            androidExtForMime = { map.getExtensionFromMimeType(it) },
        )
    }

    fun start(
        web: WebView,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mime: String?,
        incognito: Boolean,
        profileName: String? = null,
        onWebDone: (() -> Unit)? = null,
    ) {
        val referer = web.url?.takeIf { it.startsWith("http") }
        // An attachment or GitHub asset can arrive on a transient/redirect-only WebView.
        // Do not wait for a page script there. Keep the signed URL byte-for-byte intact.
        val uri = Uri.parse(url)
        if (uri.isHierarchical && uri.scheme in listOf("https", "http") && (FileNames.fromDisposition(contentDisposition) != null ||
                uri.host in AttachmentTransfer.github)) {
            val disposition = contentDisposition?.takeIf { FileNames.fromDisposition(it) != null }
                ?: uri.getQueryParameter("response-content-disposition")
            val name = FileNames.guess(url, disposition, mime) { extForMime(it) }
            onWebDone?.invoke()
            ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, profileName, referer) }
            return
        }
        // HTTP downloads must not depend on a renderer callback after navigation.
        var handled = false
        val fallback = Runnable {
            if (!handled && !destroyed && !activity.isFinishing && !activity.isDestroyed) {
                handled = true
                val name = FileNames.guess(url, contentDisposition, mime) { extForMime(it) }
                onWebDone?.invoke()
                ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, profileName, referer) }
            }
        }
        if (uri.scheme == "https" || uri.scheme == "http") main.postDelayed(fallback, 800L)
        // The name the page gave the link (<a download="…">), recorded by the page script.
        web.evaluateJavascript("(function(){try{return window['${PageScripts.DL}n'](" + q(url) + ")}catch(e){return ''}})()") { r ->
            main.removeCallbacks(fallback)
            if (handled || destroyed || activity.isFinishing || activity.isDestroyed) return@evaluateJavascript
            handled = true
            val pageName = runCatching { org.json.JSONArray("[$r]").optString(0) }.getOrNull()?.takeIf { it.isNotBlank() }
            val name = FileNames.guess(url, contentDisposition, mime, pageName) { extForMime(it) }
            when {
                url.startsWith("blob:") -> ui.askDownload(name, onCancel = { releaseBlob(web, url); onWebDone?.invoke() }) { fetchBlob(web, url, name, mime, onWebDone) }
                url.startsWith("data:") -> { onWebDone?.invoke(); ui.askDownload(name) { saveDataUrl(url, name) } }
                else -> { onWebDone?.invoke(); ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, profileName, referer) } }
            }
        }
    }

    private fun enqueue(
        url: String,
        name: String,
        ua: String?,
        mime: String?,
        incognito: Boolean,
        profileName: String?,
        referer: String?,
    ) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        var fallback: Retry? = null
        runCatching {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val destination = FileNames.available(name) { it in activeIds.values || File(dir, it).exists() }
            val resolvedMime = storageMime(destination, mime)
            val cm = if (incognito) null else if (profileName != null) {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                    runCatching { androidx.webkit.ProfileStore.getInstance().getProfile(profileName)?.cookieManager }.getOrNull()
                } else null
            } else CookieManager.getInstance()
            val parsed = Uri.parse(url)
            // Servers like GitHub send Content-Type: text/plain for .md/.yml/.kt/etc.; DownloadManager
            // passes that server header to MediaProvider, which appends ".txt". Save directly via
            // MediaStore with our extension-matched MIME type so the original filename stays intact.
            if (Build.VERSION.SDK_INT >= 29 && parsed.scheme == "https" && hasConflictingMime(destination, mime)) {
                saveViaMediaStore(
                    id = null,
                    name = destination,
                    request = Retry(url, ua, resolvedMime, cm),
                    reason = DownloadManager.ERROR_UNKNOWN,
                    relativePath = Environment.DIRECTORY_DOWNLOADS,
                    startSub = "Starting",
                )
                return
            }
            val r = DownloadManager.Request(parsed)
                .setTitle(destination)
                .setMimeType(resolvedMime)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, destination)
            if (Build.VERSION.SDK_INT >= 29 && parsed.scheme == "https" && AttachmentTransfer.eligible(parsed.host, destination)) {
                fallback = Retry(url, ua, resolvedMime, cm)
            }
            cm?.getCookie(url)?.let { r.addRequestHeader("Cookie", it) }
            ua?.let { r.addRequestHeader("User-Agent", it) }
            // file hosts often refuse a download that doesn't say which page it came from
            referer?.let { page ->
                val from = Uri.parse(page)
                if (from.scheme == "https" && !from.host.isNullOrBlank() && from.userInfo == null)
                    r.addRequestHeader("Referer", "https://${from.authority}/")
            }
            val id = dm.enqueue(r)
            activeIds[id] = destination
            fallback?.let { retries[id] = it }
            fallback = null
            main.removeCallbacks(poll)
            main.post(poll)
        }.onFailure {
            val retry = fallback
            if (Build.VERSION.SDK_INT >= 29 && retry != null) {
                retryAttachment(null, name, retry, DownloadManager.ERROR_UNKNOWN)
                return
            }
            ui.say(when (it) {
            is IllegalArgumentException -> "Unsupported download link"
            is SecurityException -> "Downloads folder unavailable"
            else -> "Couldn't start download. Try again"
        }) }
    }

    /** Polls active system downloads for the island's progress ring. */
    private val poll = object : Runnable {
        private var queryFailures = 0
        override fun run() {
            if (activeIds.isEmpty()) return
            val ids = activeIds.keys.toLongArray()
            val c = runCatching { dm.query(DownloadManager.Query().setFilterById(*ids)) }.getOrNull()
            if (c == null) {
                // A transient provider outage must not strand the progress indicator.
                if (++queryFailures < 4) main.postDelayed(this, 1000L) else {
                    queryFailures = 0
                    activeIds.clear(); retries.clear()
                    if (!isActive) ui.downloadState(null, 0f, "", false)
                    ui.say("Check Downloads for progress")
                }
                return
            }
            queryFailures = 0
            val seen = HashSet<Long>()
            var showName: String? = null; var showP = 0f; var showSub = ""
            c.use {
                val idCol = it.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                val statusCol = it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                val doneCol = it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalCol = it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val reasonCol = it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                while (it.moveToNext()) {
                    val id = it.getLong(idCol)
                    seen.add(id)
                    val name = activeIds[id] ?: continue
                    val status = it.getInt(statusCol)
                    val done = it.getLong(doneCol)
                    val total = it.getLong(totalCol)
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            activeIds.remove(id)
                            retries.remove(id)
                            lastDoneId = id
                            lastDoneName = name
                            synchronized(blobLock) { lastBlob = null }
                            ui.downloadState(name, 1f, "Done · tap to open", true)
                            if (activeIds.isEmpty()) main.postDelayed({ if (!isActive) ui.downloadState(null, 0f, "", false) }, 4000)
                        }
                        DownloadManager.STATUS_FAILED -> {
                            activeIds.remove(id)
                            val reason = it.getInt(reasonCol)
                            val retry = retries.remove(id)
                            if (Build.VERSION.SDK_INT >= 29 && retry != null && reason !in listOf(401, 404, 410, 429,
                                    DownloadManager.ERROR_INSUFFICIENT_SPACE, DownloadManager.ERROR_DEVICE_NOT_FOUND)) {
                                retryAttachment(id, name, retry, reason)
                            } else {
                                if (!isActive) ui.downloadState(null, 0f, "", false)
                                ui.say(failText(reason))
                            }
                        }
                        else -> {
                            showName = name
                            showP = if (total > 0) done.toFloat() / total else 0f
                            showSub = when {
                                status == DownloadManager.STATUS_PAUSED -> "Paused · waiting for network"
                                total > 0 -> "${mb(done)} of ${mb(total)}"
                                else -> "${mb(done)} downloaded"
                            }
                        }
                    }
                }
            }
            retries.keys.retainAll(seen)
            val disappeared = activeIds.keys.retainAll(seen)
            if (activeIds.isEmpty()) {
                if (disappeared && !isActive) ui.downloadState(null, 0f, "", false)
                return
            }
            showName?.let {
                val n = activeIds.size
                val sub = if (n > 1) "$showSub · $n active" else showSub
                ui.downloadState(it, showP, sub, false)
            }
            main.postDelayed(this, 400)
        }
    }

    @androidx.annotation.RequiresApi(29)
    private fun retryAttachment(id: Long?, name: String, request: Retry, reason: Int) {
        saveViaMediaStore(
            id = id,
            name = name,
            request = request,
            reason = reason,
            // Keep retry output separate from the failed system row's destination.
            relativePath = Environment.DIRECTORY_DOWNLOADS + "/OSIRIS/",
            startSub = "Retrying in OSIRIS",
        )
    }

    @androidx.annotation.RequiresApi(29)
    private fun saveViaMediaStore(
        id: Long?,
        name: String,
        request: Retry,
        reason: Int,
        relativePath: String,
        startSub: String,
    ) {
        val cookie = runCatching { request.cookies?.getCookie(request.url) }.getOrNull()
        val safeMime = storageMime(name, request.mime)
        saving++
        ui.downloadState(name, 0f, startSub, false)
        runIo {
            val resolver = activity.contentResolver
            val result = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, safeMime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                    put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("No storage")
                try {
                    var last = 0L
                    (resolver.openOutputStream(uri) ?: error("No stream")).use { out ->
                        AttachmentTransfer.fetch(request.url, name, request.ua, cookie, out) { n, length ->
                            if (destroyed) throw java.io.IOException("Cancelled")
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - last >= 350) {
                                last = now
                                uiPost { ui.downloadState(name, if (length > 0) n.toFloat() / length else 0f, mb(n), false) }
                            }
                        }
                    }
                    check(!destroyed && resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0)
                    uri
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }; throw e
                }
            }
            if (result.isSuccess && id != null) runCatching { dm.remove(id) }
            uiPost {
                saving--
                result.onSuccess { uri ->
                    synchronized(blobLock) { lastBlob = uri to safeMime }
                    lastDoneName = name
                    ui.downloadState(name, 1f, "Saved to Downloads", true)
                    main.postDelayed({ if (!isActive) ui.downloadState(null, 0f, "", false) }, 4000)
                }.onFailure { error ->
                    if (!isActive) ui.downloadState(null, 0f, "", false)
                    val status = error.message?.removePrefix("HTTP ")?.toIntOrNull()
                    ui.say(when {
                        status != null -> "Download refused (HTTP $status)"
                        error.message in listOf("Unexpected page", "Unexpected file") -> "Site returned a different file. Reopen the page"
                        error is SecurityException -> saveError(error)
                        else -> "${failText(reason)} ($reason)"
                    })
                }
            }
        }
    }

    /** Why a download failed, in words: HTTP status codes or DownloadManager's ERROR_* reasons. */
    private fun failText(reason: Int) = when (reason) {
        401, 403 -> "Download refused by the site"
        404, 410 -> "File not found on the site"
        in 400..499 -> "Site refused the download ($reason)"
        in 500..599 -> "Site error ($reason), try again"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "A file with that name already exists"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Download failed: too many redirects"
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME -> "Connection dropped, try again"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Storage unavailable"
        DownloadManager.ERROR_FILE_ERROR -> "Can't write to Downloads"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Unexpected response from site"
        else -> "Download interrupted. Try again"
    }

    private fun mb(b: Long) = if (b < 1_000_000) "${b / 1000} KB" else String.format("%.1f MB", b / 1_000_000.0)

    /** Island tapped on a finished download. */
    fun openLast() {
        synchronized(blobLock) { lastBlob }?.let { (uri, mime) ->
            openDownloadedUri(uri, mime, lastDoneName ?: "Document.pdf")
            return
        }
        val id = lastDoneId
        if (id < 0) { (activity as? BrowserActivity)?.openInternal("downloads"); return }
        val uri = dm.getUriForDownloadedFile(id) ?: return
        val mime = dm.getMimeTypeForDownloadedFile(id) ?: "*/*"
        openDownloadedUri(uri, mime, activeIds[id] ?: lastDoneName ?: "Document.pdf")
    }

    private var lastDoneName: String? = null

    private fun openDownloadedUri(uri: Uri, mime: String, name: String) {
        val ba = activity as? BrowserActivity
        val isPdf = mime.equals("application/pdf", ignoreCase = true) || name.endsWith(".pdf", ignoreCase = true)
        if (isPdf && ba != null) {
            ba.openPdfUri(uri, name)
            ui.downloadState(null, 0f, "", false)
            return
        }
        if ((Markdown.isMarkdownMime(mime) || Markdown.isMarkdownName(name)) && ba != null) {
            ba.openMarkdownUri(uri, name)
            ui.downloadState(null, 0f, "", false)
            return
        }
        val viewMime = if (mime == "*/*" || FileNames.isGenericMime(mime)) storageMime(name, mime) else mime
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, viewMime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { ui.say("No app can open this file") }
        ui.downloadState(null, 0f, "", false)
    }

    val isActive get() = saving > 0 || activeIds.isNotEmpty() || synchronized(blobLock) { pendingToken != null || activeToken != null }

    private fun releaseBlob(web: WebView, url: String) {
        runCatching { web.evaluateJavascript("window['${PageScripts.DL}r']&&window['${PageScripts.DL}r'](${q(url)})", null) }
    }

    /**
     * A blob: file (made by the page, often a video from a downloader site) is read in 2 MB
     * pieces and each piece goes straight into Downloads, with progress in the pill. (Reading it
     * all into one string first kept you waiting with nothing on screen, and big videos ran out
     * of memory.)
     */
    private fun fetchBlob(web: WebView, url: String, name: String, mime: String?, onWebDone: (() -> Unit)? = null) {
        if (destroyed) return
        val token = newToken()
        val busy = synchronized(blobLock) {
            if (pendingToken != null || activeToken != null) true else {
                pendingToken = token; onBlobDone = onWebDone
                armTimeoutLocked()
                false
            }
        }
        if (busy) {
            ui.say("Another file is still saving")
            onWebDone?.invoke()
            return
        }
        val b = "window['${PageScripts.DL}']"
        val js = """
            (async function(){var T=${q(token)},U=${q(url)},B=$b,stage='source';try{
            var lookup=window['${PageScripts.DL}b'],b=lookup&&lookup(U);
            if(!b){var response=await fetch(U);if(!response.ok)throw Error();b=await response.blob()}
            stage='transfer';
            if(!B.begin(T,${q(name)},b.type||${q(mime ?: "")},b.size))return;var S=2097152;
            for(var o=0;o<b.size;o+=S){var u=new Uint8Array(await b.slice(o,o+S).arrayBuffer()),s='';
            for(var i=0;i<u.length;i+=32768)s+=String.fromCharCode.apply(null,u.subarray(i,i+32768));
            if(!B.chunk(T,btoa(s)))return}B.end(T)}catch(e){B.fail(T,stage)}
            finally{var release=window['${PageScripts.DL}r'];if(release)release(U)}})();
        """.trimIndent()
        runCatching { web.evaluateJavascript(js, null) }.onFailure {
            synchronized(blobLock) { if (pendingToken == token) abortLocked("Reopen the page and try again") }
        }
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    // the blob being written (one at a time); guarded by blobLock
    private var sink: java.io.OutputStream? = null
    private var sinkUri: Uri? = null
    private var legacyPartial: File? = null
    private val blobTimeout = Runnable {
        synchronized(blobLock) {
            if (pendingToken != null || activeToken != null) abortLocked("Download timed out. Request file again")
        }
    }

    private fun armTimeoutLocked() {
        main.removeCallbacks(blobTimeout)
        main.postDelayed(blobTimeout, 60_000L)
    }

    private fun abortLocked(message: String): Boolean {
        val done = onBlobDone; onBlobDone = null
        dropLocked()
        uiPost {
            done?.invoke()
            if (!isActive) ui.downloadState(null, 0f, "", false)
            ui.say(message)
        }
        return false
    }

    private fun saveError(t: Throwable): String = when {
        t is SecurityException -> "Allow storage access, then try again"
        t is kotlin.io.FileAlreadyExistsException -> "File already exists in Downloads"
        t.message?.contains("ENOSPC") == true -> "Not enough storage"
        else -> "Can't save to Downloads"
    }
    private var sinkName = ""
    private var sinkMime = "*/*"
    private var sinkSize = 0L
    private var sinkDone = 0L
    private var lastShown = 0L

    /** Receives blob downloads from page JavaScript, piece by piece. */
    inner class Bridge {
        @JavascriptInterface
        fun begin(token: String, name: String, mime: String, size: Double): Boolean {
            val cleanName = FileNames.clean(name) ?: "download"
            synchronized(blobLock) {
                if (token.isEmpty() || token != pendingToken) return false
                pendingToken = null
                if (!size.isFinite() || size <= 0 || size % 1.0 != 0.0) return abortLocked("Invalid or empty file")
                if (size > MAX_BLOB_BYTES) return abortLocked("File exceeds 256 MB limit")
                armTimeoutLocked()
                return runCatching {
                    val type = storageMime(cleanName, mime)
                    if (Build.VERSION.SDK_INT >= 29) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, cleanName); put(MediaStore.Downloads.MIME_TYPE, type)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
                        sinkUri = uri; sink = activity.contentResolver.openOutputStream(uri) ?: error("no output stream")
                    } else {
                        if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            uiPost { BrowserActivity.ensureStoragePermission(activity) }
                            throw SecurityException()
                        }
                        @Suppress("DEPRECATION")
                        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                        val file = File(dir, FileNames.available(cleanName) { File(dir, it).exists() })
                        if (!file.createNewFile()) throw kotlin.io.FileAlreadyExistsException(file)
                        legacyPartial = file
                        sink = file.outputStream()
                    }
                    activeToken = token
                    sinkName = cleanName; sinkMime = type; sinkSize = size.toLong(); sinkDone = 0; lastShown = 0
                    uiPost { ui.downloadState(cleanName, 0f, "Starting", false) }
                    true
                }.getOrElse { abortLocked(saveError(it)) }
            }
        }

        @JavascriptInterface
        fun chunk(token: String, b64: String): Boolean {
            synchronized(blobLock) {
                if (token.isEmpty() || token != activeToken) return false
                val out = sink ?: return false
                return runCatching {
                    if (b64.length > MAX_BLOB_CHUNK_B64_CHARS) error("chunk too large")
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    if (bytes.isEmpty() || sinkDone + bytes.size > sinkSize) return abortLocked("Invalid file data")
                    out.write(bytes); sinkDone += bytes.size
                    armTimeoutLocked()
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastShown > 250) {
                        lastShown = now
                        val p = if (sinkSize > 0) sinkDone.toFloat() / sinkSize else 0f
                        val sub = if (sinkSize > 0) "${mb(sinkDone)} of ${mb(sinkSize)}" else "${mb(sinkDone)} saved"
                        val name = sinkName
                        uiPost { ui.downloadState(name, p, sub, false) }
                    }
                    true
                }.getOrElse { abortLocked(saveError(it)) }
            }
        }

        @JavascriptInterface
        fun end(token: String) {
            synchronized(blobLock) {
                if (token.isEmpty() || token != activeToken) return
                val out = sink ?: return
                runCatching {
                    if (sinkDone != sinkSize) { abortLocked("Incomplete file. Request it again"); return }
                    out.close(); sink = null; activeToken = null
                    main.removeCallbacks(blobTimeout)
                    sinkUri?.let { uri ->
                        val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                        check(activity.contentResolver.update(uri, ready, null, null) > 0)
                    }
                    if (legacyPartial != null) lastDoneId = -1L
                    legacyPartial = null
                    lastBlob = sinkUri?.let { it to sinkMime }
                    lastDoneName = sinkName
                    sinkUri = null
                    val name = sinkName
                    val done = onBlobDone; onBlobDone = null
                    uiPost {
                        done?.invoke()
                        ui.downloadState(name, 1f, "Saved to Downloads", true)
                        main.postDelayed({ if (!destroyed && !isActive) ui.downloadState(null, 0f, "", false) }, 4000)
                    }
                }.onFailure {
                    abortLocked(saveError(it))
                }
            }
        }

        @JavascriptInterface
        fun fail(token: String, msg: String) {
            synchronized(blobLock) {
                if (token.isEmpty() || (token != activeToken && token != pendingToken)) return
                abortLocked(if (msg == "source") "File unavailable. Request it again" else "File transfer interrupted. Try again")
            }
        }
    }

    /** A blob download stopped halfway: remove the partial file (caller holds blobLock). */
    private fun dropLocked() {
        main.removeCallbacks(blobTimeout)
        pendingToken = null
        activeToken = null
        runCatching { sink?.close() }
        sink = null
        legacyPartial?.let { runCatching { it.delete() } }; legacyPartial = null
        sinkUri?.let { u -> runCatching { activity.contentResolver.delete(u, null, null) } }
        sinkUri = null
    }

    private fun saveDataUrl(dataUrl: String, name: String, mimeHint: String? = null) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        runIo {
            val result = runCatching {
                val comma = dataUrl.indexOf(',')
                if (comma < 0) error("invalid data url")
                val header = dataUrl.substring(0, comma)
                val isBase64 = header.contains(";base64")
                val bodyLen = dataUrl.length - comma - 1
                if (exceedsDataUrlCap(bodyLen, isBase64)) error("data url too large")
                val body = dataUrl.substring(comma + 1)
                val mime = mimeHint?.takeIf { it.isNotBlank() } ?: header.removePrefix("data:").substringBefore(';').ifBlank { "application/octet-stream" }
                val bytes = if (isBase64) Base64.decode(body, Base64.DEFAULT) else Uri.decode(body).toByteArray()
                if (bytes.size > MAX_DATA_URL_BYTES) error("data url too large")
                saveBytes(bytes, name, mime)
            }
            uiPost { ui.say(result.exceptionOrNull()?.let {
                when (it.message) {
                    "data url too large" -> "File exceeds 25 MB limit"
                    "invalid data url" -> "Invalid file data"
                    else -> saveError(it)
                }
            } ?: "✓ Saved to Downloads") }
        }
    }

    private fun saveBytes(bytes: ByteArray, name: String, mime: String) {
        val cleanName = FileNames.clean(name) ?: "download"
        val resolvedMime = storageMime(cleanName, mime)
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
            }
            val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
            try {
                val out = activity.contentResolver.openOutputStream(uri) ?: error("no output stream")
                out.use { it.write(bytes) }
            } catch (t: Throwable) {
                runCatching { activity.contentResolver.delete(uri, null, null) }
                throw t
            }
        } else {
            if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                uiPost { BrowserActivity.ensureStoragePermission(activity) }
                error("storage permission needed")
            }
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            val file = File(dir, cleanName)
            if (!file.createNewFile()) throw kotlin.io.FileAlreadyExistsException(file)
            try { file.writeBytes(bytes) } catch (t: Throwable) { file.delete(); throw t }
        }
    }
}

