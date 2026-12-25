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
        // The name the page gave the link (<a download="…">), recorded by the page script.
        web.evaluateJavascript("(function(){try{return window['${PageScripts.DL}n'](" + q(url) + ")}catch(e){return ''}})()") { r ->
            if (destroyed || activity.isFinishing || activity.isDestroyed) return@evaluateJavascript
            val pageName = runCatching { org.json.JSONArray("[$r]").optString(0) }.getOrNull()?.takeIf { it.isNotBlank() }
            val name = FileNames.guess(url, contentDisposition, mime, pageName) { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            when {
                url.startsWith("blob:") -> ui.askDownload(name, onCancel = { onWebDone?.invoke() }) { fetchBlob(web, url, name, mime, onWebDone) }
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
        runCatching {
            val r = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                // the file's own type when the server only says "binary", so it opens in the right app
                .setMimeType(MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                    ?: mime?.substringBefore(';')?.takeIf { it.isNotBlank() })
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            if (!incognito) {
                val cm = if (profileName != null && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                    runCatching { androidx.webkit.ProfileStore.getInstance().getProfile(profileName)?.cookieManager }.getOrNull()
                } else {
                    CookieManager.getInstance()
                }
                cm?.getCookie(url)?.let { r.addRequestHeader("Cookie", it) }
            }
            ua?.let { r.addRequestHeader("User-Agent", it) }
            // file hosts often refuse a download that doesn't say which page it came from
            referer?.let { r.addRequestHeader("Referer", it) }
            activeIds[dm.enqueue(r)] = name
            main.removeCallbacks(poll)
            main.post(poll)
        }.onFailure { ui.say("Download failed") }
    }

    /** Polls active system downloads for the island's progress ring. */
    private val poll = object : Runnable {
        override fun run() {
            if (activeIds.isEmpty()) return
            val ids = activeIds.keys.toLongArray()
            val c = dm.query(DownloadManager.Query().setFilterById(*ids)) ?: return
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
                            lastDoneId = id
                            lastDoneName = name
                            synchronized(blobLock) { lastBlob = null }
                            ui.downloadState(name, 1f, "Done · tap to open", true)
                            if (activeIds.isEmpty()) main.postDelayed({ if (activeIds.isEmpty()) ui.downloadState(null, 0f, "", false) }, 4000)
                        }
                        DownloadManager.STATUS_FAILED -> {
                            activeIds.remove(id)
                            if (activeIds.isEmpty()) ui.downloadState(null, 0f, "", false)
                            ui.say(failText(it.getInt(reasonCol)))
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
            activeIds.keys.retainAll(seen)
            if (activeIds.isEmpty()) {
                if (lastDoneId < 0) ui.downloadState(null, 0f, "", false)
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
        else -> "Download failed"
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
        val isPdf = mime.equals("application/pdf", ignoreCase = true) || name.endsWith(".pdf", ignoreCase = true)
        if (isPdf) {
            val ba = activity as? BrowserActivity
            if (ba != null) {
                ba.openPdfUri(uri, name)
                ui.downloadState(null, 0f, "", false)
                return
            }
        }
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { ui.say("No app can open this file") }
        ui.downloadState(null, 0f, "", false)
    }

    val isActive get() = activeIds.isNotEmpty() || synchronized(blobLock) { activeToken != null }

    /**
     * A blob: file (made by the page, often a video from a downloader site) is read in 2 MB
     * pieces and each piece goes straight into Downloads, with progress in the pill. (Reading it
     * all into one string first kept you waiting with nothing on screen, and big videos ran out
     * of memory.)
     */
    private fun fetchBlob(web: WebView, url: String, name: String, mime: String?, onWebDone: (() -> Unit)? = null) {
        val token = newToken()
        synchronized(blobLock) { pendingToken = token; onBlobDone = onWebDone }
        val b = "window['${PageScripts.DL}']"
        val js = """
            (async function(){var T=${q(token)};try{var B=$b;var b=await (await fetch(${q(url)})).blob();
            if(!B.begin(T,${q(name)},b.type||${q(mime ?: "")},b.size))return;var S=2097152;
            for(var o=0;o<b.size;o+=S){var u=new Uint8Array(await b.slice(o,o+S).arrayBuffer()),s='';
            for(var i=0;i<u.length;i+=32768)s+=String.fromCharCode.apply(null,u.subarray(i,i+32768));
            if(!B.chunk(T,btoa(s)))return}B.end(T)}catch(e){$b.fail(T,String(e))}})();
        """.trimIndent()
        web.evaluateJavascript(js, null)
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    // the blob being written (one at a time); guarded by blobLock
    private var sink: java.io.OutputStream? = null
    private var sinkUri: Uri? = null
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
                if (sink != null) { activity.runOnUiThread { ui.say("Another file is still saving") }; return false }
                return runCatching {
                    val type = mime.substringBefore(';').ifBlank { MimeTypeMap.getSingleton().getMimeTypeFromExtension(cleanName.substringAfterLast('.', "")) ?: "application/octet-stream" }
                    if (Build.VERSION.SDK_INT >= 29) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, cleanName); put(MediaStore.Downloads.MIME_TYPE, type)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
                        sinkUri = uri; sink = activity.contentResolver.openOutputStream(uri)
                    } else {
                        if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        uiPost { BrowserActivity.ensureStoragePermission(activity) }
                        error("storage permission needed")
                    }
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                    sinkUri = null; sink = File(dir, cleanName).outputStream()
                }
                activeToken = token
                sinkName = cleanName; sinkMime = type; sinkSize = size.toLong(); sinkDone = 0; lastShown = 0
                uiPost { ui.downloadState(cleanName, 0f, "Starting", false) }
                true
            }.getOrElse { dropLocked(); uiPost { ui.say("Couldn't save the file") }; false }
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
                    if (sinkDone + bytes.size > MAX_BLOB_BYTES) error("file exceeds size limit")
                    out.write(bytes); sinkDone += bytes.size
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastShown > 250) {
                        lastShown = now
                        val p = if (sinkSize > 0) sinkDone.toFloat() / sinkSize else 0f
                        val sub = if (sinkSize > 0) "${mb(sinkDone)} of ${mb(sinkSize)}" else "${mb(sinkDone)} saved"
                        val name = sinkName
                        uiPost { ui.downloadState(name, p, sub, false) }
                    }
                    true
                }.getOrElse { dropLocked(); uiPost { ui.say("Couldn't save the file") }; false }
            }
        }

        @JavascriptInterface
        fun end(token: String) {
            synchronized(blobLock) {
                if (token.isEmpty() || token != activeToken) return
                val out = sink ?: return
                runCatching {
                    out.close(); sink = null; activeToken = null
                    sinkUri?.let { activity.contentResolver.update(it, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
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
                    val done = onBlobDone; onBlobDone = null
                    dropLocked()
                    uiPost { done?.invoke(); ui.say("Couldn't save the file") }
                }
            }
        }

        @JavascriptInterface
        fun fail(token: String, msg: String) {
            val done = synchronized(blobLock) {
                if (token.isEmpty() || (token != activeToken && token != pendingToken)) return
                if (token == pendingToken) pendingToken = null
                dropLocked()
                val d = onBlobDone; onBlobDone = null; d
            }
            uiPost { done?.invoke(); ui.downloadState(null, 0f, "", false); ui.say("Download failed") }
        }
    }

    /** A blob download stopped halfway: remove the partial file (caller holds blobLock). */
    private fun dropLocked() {
        activeToken = null
        runCatching { sink?.close() }
        sink = null
        sinkUri?.let { u -> runCatching { activity.contentResolver.delete(u, null, null) } }
        sinkUri = null
    }

    private fun saveDataUrl(dataUrl: String, name: String, mimeHint: String? = null) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        runIo {
            val ok = runCatching {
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
            }.isSuccess
            uiPost { ui.say(if (ok) "✓ Saved to Downloads" else "Couldn't save the file") }
        }
    }

    private fun saveBytes(bytes: ByteArray, name: String, mime: String) {
        val cleanName = FileNames.clean(name) ?: "download"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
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
            File(dir, cleanName).writeBytes(bytes)
        }
    }
}

