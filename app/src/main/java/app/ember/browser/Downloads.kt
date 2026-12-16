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
import app.ember.browser.data.DownloadMethod
import app.ember.browser.data.Prefs
import java.io.File

/**
 * Downloads via the fast parallel engine ([FastDownloads]); blob: and data: URLs are saved
 * directly. UI goes through [Ui] (the island).
 */
class Downloads(private val activity: Activity, private val ui: Ui) {

    interface Ui {
        fun askDownload(name: String, go: () -> Unit)
        /** Ask-every-time picker: true = external app, false = in app. Dismissed = no download. */
        fun askDownloadMethod(name: String, go: (external: Boolean) -> Unit)
        fun say(text: String)
        /** progress 0..1, or -1 when unknown. done=true once finished. name=null clears. */
        fun downloadState(name: String?, progress: Float, sub: String, done: Boolean)
    }

    private val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val main = Handler(Looper.getMainLooper())
    private var activeId = -1L
    private var activeName = ""
    private var lastDoneId = -1L
    /** The last file saved from a blob: (not through the system downloader), for "Open". */
    private var lastBlob: Pair<Uri, String>? = null

    /** [force] overrides the Settings download method (long-press menu); null = follow Settings. */
    fun start(web: WebView, url: String, userAgent: String?, contentDisposition: String?, mime: String?, incognito: Boolean,
              force: DownloadMethod? = null) {
        val referer = web.url?.takeIf { it.startsWith("http") }
        // The name the page gave the link (<a download="…">), recorded by the page script.
        web.evaluateJavascript("(function(){try{return window['${PageScripts.DL}n'](" + q(url) + ")}catch(e){return ''}})()") { r ->
            val pageName = runCatching { org.json.JSONArray("[$r]").optString(0) }.getOrNull()?.takeIf { it.isNotBlank() }
            val name = FileNames.guess(url, contentDisposition, mime, pageName) { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            when {
                // blob:/data: exist only inside this page — no external app can fetch them
                url.startsWith("blob:") -> ui.askDownload(name) { fetchBlob(web, url, name, mime) }
                url.startsWith("data:") -> ui.askDownload(name) { saveDataUrl(url, name) }
                // incognito never hands the link to another app
                incognito -> ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, referer) }
                else -> when (force ?: Prefs.downloadMethod) {
                    DownloadMethod.IN_APP -> ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, referer) }
                    DownloadMethod.EXTERNAL -> ui.askDownload(name) { external(url, name, userAgent, mime, referer) }
                    DownloadMethod.ASK -> ui.askDownloadMethod(name) { ext ->
                        if (ext) external(url, name, userAgent, mime, referer)
                        else enqueue(url, name, userAgent, mime, incognito, referer)
                    }
                }
            }
        }
    }

    private fun typeOf(name: String, mime: String?) = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: mime?.substringBefore(';')?.takeIf { it.isNotBlank() } ?: "*/*"

    /**
     * Hand the link to another app (ADM, 1DM, a browser…) via the system chooser.
     * Referer/UA/filename go as the extras download managers read; cookies never leave the app.
     * No app to take it → fall back to the in-app engine, never lose the download.
     */
    private fun external(url: String, name: String, ua: String?, mime: String?, referer: String?) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), typeOf(name, mime))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        referer?.let { intent.putExtra("Referer", it); intent.putExtra("referer", it) }
        ua?.let { intent.putExtra("User-Agent", it); intent.putExtra("userAgent", it) }
        intent.putExtra("filename", name); intent.putExtra("fileName", name)
        intent.putExtra(Intent.EXTRA_TITLE, name)
        val handlers = runCatching {
            activity.packageManager.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName != activity.packageName }
        }.getOrDefault(emptyList())
        if (handlers.isEmpty()) {
            ui.say("No download app found — downloading in app")
            enqueue(url, name, ua, mime, false, referer); return
        }
        runCatching { activity.startActivity(Intent.createChooser(intent, "Download with")) }
            .onFailure {
                ui.say("No download app found — downloading in app")
                enqueue(url, name, ua, mime, false, referer)
            }
    }

    private fun enqueue(url: String, name: String, ua: String?, mime: String?, incognito: Boolean, referer: String?) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        val type = typeOf(name, mime)
        // cookies only outside incognito, as before; hosts often refuse without UA/Referer
        val cookie = if (incognito) null else CookieManager.getInstance().getCookie(url)
        val j = FastDownloads.start(activity, url, name, type, ua, cookie, referer, incognito)
        activeId = j.id; activeName = name
        ui.downloadState(name, 0f, "Starting", false)
    }

    /** Engine progress for the island: percent ring + size, speed and ETA in the sub line. */
    private fun onJob(j: FastDownloads.Job) {
        if (j.id != activeId) {
            // another download took the pill, or this one was cancelled from the shelf
            if (j.state == FastDownloads.State.DONE) { lastDoneId = j.id; lastBlob = null }
            return
        }
        when (j.state) {
            FastDownloads.State.DONE -> {
                lastDoneId = j.id; activeId = -1; lastBlob = null
                ui.downloadState(j.name, 1f, "Done · tap to open", true)
                main.postDelayed({ if (activeId < 0) ui.downloadState(null, 0f, "", false) }, 4000)
            }
            FastDownloads.State.FAILED -> {
                activeId = -1; ui.downloadState(null, 0f, "", false); ui.say(j.error.ifBlank { "Download failed" })
            }
            FastDownloads.State.PAUSED -> ui.downloadState(j.name, progress(j), "Paused · ${mb(j.done.get())} saved", false)
            else -> {
                val speed = if (j.speed > 0) " · ${mb(j.speed.toLong())}/s" else ""
                val eta = if (j.total > 0 && j.speed > 0) {
                    val s = ((j.total - j.done.get()) / j.speed).toLong()
                    " · " + if (s < 60) "${s}s left" else "${s / 60}m ${s % 60}s left"
                } else ""
                val sub = if (j.total > 0) "${mb(j.done.get())} of ${mb(j.total)}$speed$eta"
                          else "${mb(j.done.get())} downloaded$speed"
                ui.downloadState(j.name, progress(j), sub, false)
            }
        }
    }

    private fun progress(j: FastDownloads.Job) =
        if (j.total > 0) (j.done.get().toFloat() / j.total).coerceIn(0f, 1f) else 0f

    init {
        FastDownloads.init(activity)
        FastDownloads.listener = { onJob(it) }
    }

    private fun mb(b: Long) = if (b < 1_000_000) "${b / 1000} KB" else String.format("%.1f MB", b / 1_000_000.0)

    /** Island tapped on a finished download. */
    fun openLast() {
        lastBlob?.let { (uri, mime) ->
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                .onFailure { ui.say("No app can open this file") }
            ui.downloadState(null, 0f, "", false)
            return
        }
        val id = lastDoneId
        if (id < 0) { (activity as? BrowserActivity)?.openInternal("downloads"); return }
        val job = FastDownloads.jobs.firstOrNull { it.id == id }
        val uri = job?.uri ?: dm.getUriForDownloadedFile(id) ?: return
        val mime = job?.mime?.takeIf { it.isNotBlank() && it != "*/*" } ?: dm.getMimeTypeForDownloadedFile(id) ?: "*/*"
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { ui.say("No app can open this file") }
        ui.downloadState(null, 0f, "", false)
    }

    val isActive get() = activeId >= 0

    /**
     * A blob: file (made by the page, often a video from a downloader site) is read in 2 MB
     * pieces and each piece goes straight into Downloads, with progress in the pill. (Reading it
     * all into one string first kept you waiting with nothing on screen, and big videos ran out
     * of memory.)
     */
    private fun fetchBlob(web: WebView, url: String, name: String, mime: String?) {
        val b = "window['${PageScripts.DL}']"
        val js = """
            (async function(){try{var B=$b;var b=await (await fetch(${q(url)})).blob();
            if(!B.begin(${q(name)},b.type||${q(mime ?: "")},b.size))return;var S=2097152;
            for(var o=0;o<b.size;o+=S){var u=new Uint8Array(await b.slice(o,o+S).arrayBuffer()),s='';
            for(var i=0;i<u.length;i+=32768)s+=String.fromCharCode.apply(null,u.subarray(i,i+32768));
            if(!B.chunk(btoa(s)))return}B.end()}catch(e){$b.fail(String(e))}})();
        """.trimIndent()
        web.evaluateJavascript(js, null)
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    // the blob being written (one at a time); touched only from the page's bridge thread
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
        fun begin(name: String, mime: String, size: Double): Boolean {
            if (sink != null) { activity.runOnUiThread { ui.say("Another file is still saving") }; return false }
            return runCatching {
                val type = mime.substringBefore(';').ifBlank { MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "")) ?: "application/octet-stream" }
                if (Build.VERSION.SDK_INT >= 29) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
                    sinkUri = uri; sink = activity.contentResolver.openOutputStream(uri)
                } else {
                    if (!BrowserActivity.ensureStoragePermission(activity)) error("storage permission needed")
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                    sinkUri = null; sink = File(dir, name).outputStream()
                }
                sinkName = name; sinkMime = type; sinkSize = size.toLong(); sinkDone = 0; lastShown = 0
                activity.runOnUiThread { ui.downloadState(name, 0f, "Starting", false) }
                true
            }.getOrElse { drop(); activity.runOnUiThread { ui.say("Couldn't save the file") }; false }
        }

        @JavascriptInterface
        fun chunk(b64: String): Boolean {
            val out = sink ?: return false
            return runCatching {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                out.write(bytes); sinkDone += bytes.size
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastShown > 250) {
                    lastShown = now
                    val p = if (sinkSize > 0) sinkDone.toFloat() / sinkSize else 0f
                    val sub = if (sinkSize > 0) "${mb(sinkDone)} of ${mb(sinkSize)}" else "${mb(sinkDone)} saved"
                    activity.runOnUiThread { ui.downloadState(sinkName, p, sub, false) }
                }
                true
            }.getOrElse { drop(); activity.runOnUiThread { ui.say("Couldn't save the file") }; false }
        }

        @JavascriptInterface
        fun end() {
            val out = sink ?: return
            runCatching {
                out.close(); sink = null
                sinkUri?.let { activity.contentResolver.update(it, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
                lastBlob = sinkUri?.let { it to sinkMime }
                sinkUri = null
                val name = sinkName
                activity.runOnUiThread {
                    ui.downloadState(name, 1f, "Saved to Downloads", true)
                    main.postDelayed({ if (activeId < 0) ui.downloadState(null, 0f, "", false) }, 4000)
                }
            }.onFailure { drop(); activity.runOnUiThread { ui.say("Couldn't save the file") } }
        }

        @JavascriptInterface
        fun fail(msg: String) {
            drop()
            activity.runOnUiThread { ui.downloadState(null, 0f, "", false); ui.say("Download failed") }
        }
    }

    /** A blob download stopped halfway: remove the partial file. */
    private fun drop() {
        runCatching { sink?.close() }
        sink = null
        sinkUri?.let { u -> runCatching { activity.contentResolver.delete(u, null, null) } }
        sinkUri = null
    }

    private fun saveDataUrl(dataUrl: String, name: String, mimeHint: String? = null) {
        runCatching {
            val header = dataUrl.substringBefore(',')
            val body = dataUrl.substringAfter(',')
            val mime = mimeHint?.takeIf { it.isNotBlank() } ?: header.removePrefix("data:").substringBefore(';').ifBlank { "application/octet-stream" }
            val bytes = if (header.contains(";base64")) Base64.decode(body, Base64.DEFAULT) else Uri.decode(body).toByteArray()
            saveBytes(bytes, name, mime)
            ui.say("✓ Saved to Downloads")
        }.onFailure { ui.say("Couldn't save the file") }
    }

    private fun saveBytes(bytes: ByteArray, name: String, mime: String) {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
            }
            val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
            activity.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        } else {
            if (!BrowserActivity.ensureStoragePermission(activity)) error("storage permission needed")
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            File(dir, name).writeBytes(bytes)
        }
    }
}

