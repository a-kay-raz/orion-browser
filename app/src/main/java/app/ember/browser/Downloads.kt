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

    interface Ui {
        fun askDownload(name: String, go: () -> Unit)
        fun say(text: String)
        /** progress 0..1, or -1 when unknown. done=true once finished. name=null clears. */
        fun downloadState(name: String?, progress: Float, sub: String, done: Boolean)
    }

    private val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val main = Handler(Looper.getMainLooper())
    private var activeId = -1L
    private var activeName = ""
    private var lastDoneId = -1L

    fun start(web: WebView, url: String, userAgent: String?, contentDisposition: String?, mime: String?, incognito: Boolean) {
        val referer = web.url?.takeIf { it.startsWith("http") }
        // The name the page gave the link (<a download="…">), recorded by the page script.
        web.evaluateJavascript("(function(){try{return window['${PageScripts.DL}n'](" + q(url) + ")}catch(e){return ''}})()") { r ->
            val pageName = runCatching { org.json.JSONArray("[$r]").optString(0) }.getOrNull()?.takeIf { it.isNotBlank() }
            val name = FileNames.guess(url, contentDisposition, mime, pageName) { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            when {
                url.startsWith("blob:") -> fetchBlob(web, url, name, mime)
                url.startsWith("data:") -> ui.askDownload(name) { saveDataUrl(url, name) }
                else -> ui.askDownload(name) { enqueue(url, name, userAgent, mime, incognito, referer) }
            }
        }
    }

    private fun enqueue(url: String, name: String, ua: String?, mime: String?, incognito: Boolean, referer: String?) {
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
            if (!incognito) CookieManager.getInstance().getCookie(url)?.let { r.addRequestHeader("Cookie", it) }
            ua?.let { r.addRequestHeader("User-Agent", it) }
            // file hosts often refuse a download that doesn't say which page it came from
            referer?.let { r.addRequestHeader("Referer", it) }
            activeId = dm.enqueue(r)
            activeName = name
            main.removeCallbacks(poll)
            main.post(poll)
        }.onFailure { ui.say("Download failed") }
    }

    /** Polls the system download for the island's progress ring. */
    private val poll = object : Runnable {
        override fun run() {
            val id = activeId
            if (id < 0) return
            val c = dm.query(DownloadManager.Query().setFilterById(id)) ?: return
            c.use {
                if (!it.moveToFirst()) { ui.downloadState(null, 0f, "", false); activeId = -1; return }
                val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        lastDoneId = id; activeId = -1
                        ui.downloadState(activeName, 1f, "Done · tap to open", true)
                        main.postDelayed({ if (activeId < 0) ui.downloadState(null, 0f, "", false) }, 4000)
                        return
                    }
                    DownloadManager.STATUS_FAILED -> {
                        val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        activeId = -1; ui.downloadState(null, 0f, "", false); ui.say(failText(reason)); return
                    }
                    else -> {
                        val p = if (total > 0) done.toFloat() / total else 0f
                        val sub = when {
                            status == DownloadManager.STATUS_PAUSED -> "Paused · waiting for network"
                            total > 0 -> "${mb(done)} of ${mb(total)}"
                            else -> "${mb(done)} downloaded"
                        }
                        ui.downloadState(activeName, p, sub, false)
                    }
                }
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
        val id = lastDoneId
        if (id < 0) { (activity as? BrowserActivity)?.openInternal("downloads"); return }
        val uri = dm.getUriForDownloadedFile(id) ?: return
        val mime = dm.getMimeTypeForDownloadedFile(id) ?: "*/*"
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { ui.say("No app can open this file") }
        ui.downloadState(null, 0f, "", false)
    }

    val isActive get() = activeId >= 0

    private fun fetchBlob(web: WebView, url: String, name: String, mime: String?) {
        val js = """
            (function(){fetch(${q(url)}).then(r=>r.blob()).then(b=>{var f=new FileReader();
            f.onloadend=function(){window['${PageScripts.DL}'].save(f.result, ${q(name)}, b.type||${q(mime ?: "")});};
            f.readAsDataURL(b);}).catch(e=>window['${PageScripts.DL}'].fail(String(e)));})();
        """.trimIndent()
        web.evaluateJavascript(js, null)
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    /** Receives blob downloads from page JavaScript. */
    inner class Bridge {
        @JavascriptInterface
        fun save(dataUrl: String, name: String, mime: String) {
            activity.runOnUiThread { ui.askDownload(name) { saveDataUrl(dataUrl, name, mime) } }
        }

        @JavascriptInterface
        fun fail(msg: String) {
            activity.runOnUiThread { ui.say("Download failed") }
        }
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
