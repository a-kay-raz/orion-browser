package app.ember.browser

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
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
        fun askDownload(name: String, onCancel: () -> Unit = {}, go: () -> Unit)
        /** Ask-every-time picker: true = external app, false = in app. Dismissed = no download. */
        fun askDownloadMethod(name: String, go: (external: Boolean) -> Unit)
        /** External chosen but the site set cookies the other app can't use:
         *  true = external anyway, false = in app (cookies work there). */
        fun askCookieDownload(name: String, go: (external: Boolean) -> Unit)
        fun say(text: String)
        /** progress 0..1, or -1 when unknown. done=true once finished. name=null clears. */
        fun downloadState(name: String?, progress: Float, sub: String, done: Boolean)
    }

    @Volatile private var destroyed = false
    private val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val main = Handler(Looper.getMainLooper())
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    // fast jobs eligible for the official one-shot AttachmentTransfer recovery
    private val retryIds = mutableSetOf<Long>()
    private var saving = 0 // AttachmentTransfer retries in flight
    // guards the blob sink below (bridge thread writes, main thread times it out / cancels)
    private val blobLock = Any()
    @Volatile private var onBlobDone: (() -> Unit)? = null
    private var activeId = -1L
    private var activeName = ""
    private var lastDoneId = -1L
    private var lastDoneName: String? = null
    /** The last file saved from a blob: (not through the system downloader), for "Open". */
    private var lastBlob: Triple<Uri, String, String>? = null // uri, name, mime
    // FastDownloads holds the listener weakly (it captures the activity); this is the strong ref
    private val jobListener: (FastDownloads.Job) -> Unit = { onJob(it) }

    fun destroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        retryIds.clear()
        io.shutdownNow()
        synchronized(blobLock) { armedToken = null; onBlobDone = null; drop() }
        if (FastDownloads.listener === jobListener) FastDownloads.listener = null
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

    /** Cookies for [url] from the tab's own profile (upstream multi-profile), default jar otherwise. */
    private fun cookieFor(url: String, profileName: String?): String? {
        val cm = if (profileName != null && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
            runCatching { androidx.webkit.ProfileStore.getInstance().getProfile(profileName)?.cookieManager }.getOrNull()
        } else {
            CookieManager.getInstance()
        }
        return cm?.getCookie(url)
    }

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


    /** [force] overrides the Settings download method (long-press menu); null = follow Settings.
     *  [onWebDone] fires once the page is no longer needed: at once for http/data (the ask /
     *  external hand-off follows), after the blob has been read (or failed) for blob:. */
    fun start(web: WebView, url: String, userAgent: String?, contentDisposition: String?, mime: String?, incognito: Boolean,
              profileName: String? = null, force: DownloadMethod? = null, onWebDone: (() -> Unit)? = null) {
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
            offer(url, name, userAgent, mime, incognito, profileName, force, referer)
            return
        }
        // HTTP downloads must not depend on a renderer callback after navigation.
        var handled = false
        val fallback = Runnable {
            if (!handled && !destroyed && !activity.isFinishing && !activity.isDestroyed) {
                handled = true
                val name = FileNames.guess(url, contentDisposition, mime) { extForMime(it) }
                onWebDone?.invoke()
                offer(url, name, userAgent, mime, incognito, profileName, force, referer)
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
                // blob:/data: exist only inside this page — no external app can fetch them
                url.startsWith("blob:") -> ui.askDownload(name, onCancel = { releaseBlob(web, url); onWebDone?.invoke() }) { fetchBlob(web, url, name, mime, onWebDone) }
                url.startsWith("data:") -> { onWebDone?.invoke(); ui.askDownload(name) { saveDataUrl(url, name) } }
                else -> { onWebDone?.invoke(); offer(url, name, userAgent, mime, incognito, profileName, force, referer) }
            }
        }
    }

    /** Method dispatch for every http(s) download, however it was detected:
     *  incognito never hands the link to another app; external/ask with site
     *  cookies asks first (cookies never leave the app). */
    private fun offer(url: String, name: String, ua: String?, mime: String?, incognito: Boolean,
                      profileName: String?, force: DownloadMethod?, referer: String?) {
        if (incognito) {
            ui.askDownload(name) { enqueue(url, name, ua, mime, true, profileName, referer) }
            return
        }
        when (force ?: Prefs.downloadMethod) {
            DownloadMethod.IN_APP -> ui.askDownload(name) { enqueue(url, name, ua, mime, false, profileName, referer) }
            DownloadMethod.EXTERNAL, DownloadMethod.ASK ->
                if (!cookieFor(url, profileName).isNullOrBlank())
                    ui.askCookieDownload(name) { ext ->
                        if (ext) external(url, name, ua, mime, profileName, referer)
                        else enqueue(url, name, ua, mime, false, profileName, referer)
                    }
                else if ((force ?: Prefs.downloadMethod) == DownloadMethod.EXTERNAL)
                    ui.askDownload(name) { external(url, name, ua, mime, profileName, referer) }
                else ui.askDownloadMethod(name) { ext ->
                    if (ext) external(url, name, ua, mime, profileName, referer)
                    else enqueue(url, name, ua, mime, false, profileName, referer)
                }
        }
    }

    private fun typeOf(name: String, mime: String?) = Companion.typeOf(name, mime)

    /**
     * Hand the link to another app (ADM, 1DM…). The user's default download app
     * (Settings → Downloads) takes it directly when set and still installed;
     * otherwise the system chooser (ORION itself excluded, picking it would loop).
     * Referer/UA/filename go as the extras download managers read; cookies never leave the app.
     * No app to take it → fall back to the in-app engine, never lose the download.
     */
    private fun external(url: String, name: String, ua: String?, mime: String?, profileName: String?, referer: String?) {
        // a raw space/quote in the link breaks some download managers' parsers
        val uri = Uri.parse(url.replace(" ", "%20"))
        val web = url.startsWith("http://", true) || url.startsWith("https://", true)
        fun base(type: String?, browsable: Boolean): Intent {
            val i = Intent(Intent.ACTION_VIEW)
            if (type != null) i.setDataAndType(uri, type) else i.data = uri
            if (browsable) i.addCategory(Intent.CATEGORY_BROWSABLE)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            referer?.let { i.putExtra("Referer", it); i.putExtra("referer", it) }
            ua?.let { i.putExtra("User-Agent", it); i.putExtra("userAgent", it) }
            i.putExtra("filename", name); i.putExtra("fileName", name)
            i.putExtra("url", url)
            i.putExtra(Intent.EXTRA_TITLE, name)
            return i
        }
        // Download managers differ: some need BROWSABLE, some refuse it, some only
        // claim octet-stream and miss an extensionless link typed */*. Try each
        // shape; the first that a real download app (not a browser, which would
        // just open the page again) can take is the one handed out.
        val type = typeOf(name, mime)
        val shapes = if (web) listOf(
            type to true, type to false,
            "application/octet-stream" to false, null to false,
        ).distinct() else listOf(null to false)
        val browsers = if (!web) emptySet() else runCatching {
            activity.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse("https://example.com/"), "text/html")
                    .addCategory(Intent.CATEGORY_BROWSABLE), 0)
                .map { it.activityInfo.packageName }.toSet()
        }.getOrDefault(emptySet())
        val dlApps = if (web) downloadApps(activity).map { it.first }.toSet() else emptySet()
        fun handlers(i: Intent) = runCatching {
            activity.packageManager.queryIntentActivities(i, 0).filter {
                val pkg = it.activityInfo.packageName
                pkg != activity.packageName && (pkg !in browsers || pkg in dlApps)
            }
        }.getOrDefault(emptyList())

        // default app first: only if still installed, enabled, and able to take this link
        val def = Prefs.downloadApp
        if (def.isNotEmpty() && def != activity.packageName) {
            val direct = shapes.map { (t, b) -> base(t, b).setPackage(def) }.firstOrNull { t ->
                runCatching {
                    val ai = activity.packageManager.getApplicationInfo(def, 0)
                    ai.enabled && activity.packageManager.resolveActivity(t, 0) != null
                }.getOrDefault(false)
            }
            if (direct != null && runCatching { activity.startActivity(direct) }.isSuccess) {
                appLabel(activity, def)?.let { ui.say("Downloading with $it") }
                return
            }
            // app gone/disabled/refused: say so, then the chooser below — never silent
            ui.say("Default download app couldn't take it")
        }
        val picked = shapes.map { (t, b) -> base(t, b) }
            .map { it to handlers(it) }.firstOrNull { it.second.isNotEmpty() }
        if (picked == null) {
            if (web) {
                ui.say("No download app found — downloading in app")
                enqueue(url, name, ua, mime, false, profileName, referer)
            } else ui.say("No app can open this link")
            return
        }
        val (intent, found) = picked
        val chooser = Intent.createChooser(intent, "Download with")
        if (Build.VERSION.SDK_INT >= 24) {
            // keep browsers (and ORION itself) out of the chooser: picking one
            // just reopens the page and the download looks lost
            val all = runCatching { activity.packageManager.queryIntentActivities(intent, 0) }
                .getOrDefault(emptyList())
            val keep = found.map { it.activityInfo.packageName + "/" + it.activityInfo.name }.toSet()
            val exclude = all.filter {
                it.activityInfo.packageName + "/" + it.activityInfo.name !in keep
            }.map { android.content.ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
            if (exclude.isNotEmpty())
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, exclude.toTypedArray())
        }
        runCatching { activity.startActivity(chooser) }
            .onFailure {
                if (web) {
                    ui.say("No download app found — downloading in app")
                    enqueue(url, name, ua, mime, false, profileName, referer)
                } else ui.say("No app can open this link")
            }
    }

    companion object {
        const val MAX_DATA_URL_BYTES = 25 * 1024 * 1024
        const val MAX_BLOB_BYTES = 256L * 1024 * 1024
        const val MAX_BLOB_CHUNK_B64_CHARS = 4 * 1024 * 1024

        fun exceedsDataUrlCap(bodyLength: Int, isBase64: Boolean, maxBytes: Int = MAX_DATA_URL_BYTES): Boolean {
            if (bodyLength < 0) return true
            val estimated = if (isBase64) (bodyLength.toLong() * 3L) / 4L else bodyLength.toLong()
            return estimated > maxBytes.toLong()
        }

        // extensions MimeTypeMap misses on many phones; a wrong */* or octet-stream
        // type makes download managers and "open file" pickers refuse the file
        private val EXTRA_TYPES = mapOf(
            "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo",
            "flac" to "audio/flac", "opus" to "audio/opus", "m4a" to "audio/mp4",
            "apk" to "application/vnd.android.package-archive", "xapk" to "application/vnd.android.package-archive",
            "rar" to "application/vnd.rar", "7z" to "application/x-7z-compressed",
            "tar" to "application/x-tar", "gz" to "application/gzip", "xz" to "application/x-xz",
            "epub" to "application/epub+zip", "mobi" to "application/x-mobipocket-ebook",
            "iso" to "application/x-iso9660-image", "torrent" to "application/x-bittorrent",
            "srt" to "application/x-subrip", "ass" to "text/x-ssa",
        )

        /** Best MIME for a file: its extension first, then a non-generic server type. */
        fun typeOf(name: String, mime: String?): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            EXTRA_TYPES[ext]?.let { return it }
            val m = mime?.substringBefore(';')?.trim()?.lowercase()
            return if (!m.isNullOrBlank() && m != "application/octet-stream" && m != "binary/octet-stream") m else "*/*"
        }

        /** Label of an installed, enabled app; null when it is gone or disabled. */
        fun appLabel(c: Context, pkg: String): String? = runCatching {
            val ai = c.packageManager.getApplicationInfo(pkg, 0)
            if (!ai.enabled) null else c.packageManager.getApplicationLabel(ai).toString()
        }.getOrNull()


        // APK tapped before "install unknown apps" was granted: reopen it on return
        // from the system settings screen instead of making the user tap again.
        private var pendingInstall: Triple<Uri, String, String?>? = null

        fun retryPendingInstall(activity: Activity, say: (String) -> Unit) {
            val p = pendingInstall ?: return
            if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) return
            pendingInstall = null
            openFile(activity, p.first, p.second, p.third, say)
        }

        /**
         * Open a downloaded file (shelf tap, island "Open", long-press Open).
         * APKs go to the installer — that needs REQUEST_INSTALL_PACKAGES declared
         * (it was removed with the updater, which silently broke installs) plus the
         * user's per-app grant; without the grant we send them to the system toggle
         * and reopen the APK when they come back. Other files get a chooser only
         * when more than one app can take them. Failures always say why.
         */
        fun openFile(activity: Activity, uri: Uri, name: String, mime: String?, say: (String) -> Unit) {
            val type = typeOf(name, mime)
            val isApk = type == "application/vnd.android.package-archive"
            // pre-Android-10 downloads are plain files; a file:// Uri sent to another
            // app throws FileUriExposedException, so hand out a provider Uri instead
            val openUri = if (uri.scheme == "file") runCatching {
                androidx.core.content.FileProvider.getUriForFile(
                    activity, activity.packageName + ".files", File(uri.path!!))
            }.getOrElse { say("Couldn't open this file"); return } else uri
            if (isApk && Build.VERSION.SDK_INT >= 26 &&
                !activity.packageManager.canRequestPackageInstalls()) {
                pendingInstall = Triple(uri, name, mime)
                say("Allow ORION to install apps")
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { pendingInstall = null; say("Couldn't open install settings") }
                return
            }
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(openUri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val handlers = runCatching {
                activity.packageManager.queryIntentActivities(view, 0)
                    .filter { it.activityInfo.packageName != activity.packageName }
            }.getOrDefault(emptyList())
            if (handlers.isEmpty()) { say("No app can open this file"); return }
            val go = if (!isApk && handlers.size > 1) Intent.createChooser(view, "Open with")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK) else view
            runCatching { activity.startActivity(go) }
                .onFailure { say(if (isApk) "Couldn't start the installer" else "No app can open this file") }
        }

        /**
         * Apps that can take a download link, for the default-app picker: union of
         * ACTION_VIEW https handlers for common download types (download managers
         * register these; plain browsers, which only claim web pages, stay out).
         * Package to label, sorted by label, ORION itself excluded.
         */
        fun downloadApps(c: Context): List<Pair<String, String>> {
            val types = listOf("application/octet-stream", "application/zip",
                "application/vnd.android.package-archive", "video/mp4", "audio/mpeg", "application/pdf",
                "video/x-matroska", "application/x-bittorrent")
            val found = LinkedHashMap<String, String>()
            for (t in types) {
                // no BROWSABLE: several download managers don't declare it
                val i = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse("https://example.com/file"), t)
                runCatching { c.packageManager.queryIntentActivities(i, 0) }.getOrDefault(emptyList())
                    .forEach { r ->
                        val pkg = r.activityInfo.packageName
                        if (pkg != c.packageName && pkg !in found)
                            found[pkg] = r.loadLabel(c.packageManager).toString()
                    }
            }
            return found.entries.map { it.key to it.value }.sortedBy { it.second.lowercase() }
        }
    }

    private fun enqueue(url: String, name: String, ua: String?, mime: String?, incognito: Boolean, profileName: String?, referer: String?) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        // Extension-matched MIME (official): a conflicting server type (GitHub .md as
        // text/plain) must not make MediaProvider append an extra extension.
        val type = storageMime(name, mime)
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !Prefs.askedDownloadNotifications) {
            Prefs.askedDownloadNotifications = true
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 13)
        }
        // cookies only outside incognito, as before; hosts often refuse without UA/Referer
        val cookie = if (incognito) null else cookieFor(url, profileName)
        val parsed = Uri.parse(url)
        val eligible = Build.VERSION.SDK_INT >= 29 && parsed.scheme == "https" &&
            AttachmentTransfer.eligible(parsed.host, name)
        runCatching { FastDownloads.start(activity, url, name, type, ua, cookie, referer, incognito) }
            .onSuccess { j ->
                if (eligible) retryIds += j.id
                activeId = j.id; activeName = name
                ui.downloadState(name, 0f, "Starting", false)
            }
            .onFailure {
                if (eligible) retryAttachment(null, url, name, type, ua, cookie, "Couldn't start download. Try again")
                else ui.say(when (it) {
                    is IllegalArgumentException -> "Unsupported download link"
                    is SecurityException -> "Downloads folder unavailable"
                    else -> "Couldn't start download. Try again"
                })
            }
    }

    /** Engine progress for the island: percent ring + size, speed and ETA in the sub line. */
    private fun onJob(j: FastDownloads.Job) {
        if (synchronized(FastDownloads.jobs) { FastDownloads.jobs.none { it.id == j.id } }) {
            // cancelled or deleted from the shelf: no more updates will come for it
            retryIds.remove(j.id)
            if (lastDoneId == j.id) lastDoneId = -1
            if (activeId == j.id) { activeId = -1; ui.downloadState(null, 0f, "", false) }
            return
        }
        if (j.state == FastDownloads.State.FAILED) {
            // official recovery: one foreground AttachmentTransfer attempt for an
            // eligible attachment/GitHub/Flipkart/PDF link the engine could not fetch.
            // Refusals, missing files, busy sites and full storage would fail again.
            val eligible = retryIds.remove(j.id)
            val hopeless = listOf("(401)", "(404)", "(410)", "(429)").any { it in j.error } ||
                j.error.startsWith("Download refused") || j.error.startsWith("File not found") ||
                j.error.startsWith("Not enough storage") || j.error.startsWith("Site is busy")
            if (eligible && !hopeless && Build.VERSION.SDK_INT >= 29) {
                if (activeId == j.id) activeId = -1
                retryAttachment(j.id, j.url, j.name, j.mime, j.ua, j.cookie,
                    j.error.ifBlank { "Download failed" })
                return
            }
            if (j.id != activeId) return
            activeId = -1; ui.downloadState(null, 0f, "", false); ui.say(j.error.ifBlank { "Download failed" })
            return
        }
        if (j.id != activeId) {
            // another download took the pill, or this one was cancelled from the shelf
            if (j.state == FastDownloads.State.DONE) {
                retryIds.remove(j.id)
                lastDoneId = j.id; lastDoneName = j.name; lastBlob = null
            }
            return
        }
        when (j.state) {
            FastDownloads.State.DONE -> {
                retryIds.remove(j.id)
                lastDoneId = j.id; lastDoneName = j.name; activeId = -1; lastBlob = null
                ui.downloadState(j.name, 1f, "Done · tap to open", true)
                main.postDelayed({ if (!destroyed && activeId < 0) ui.downloadState(null, 0f, "", false) }, 4000)
            }
            FastDownloads.State.PAUSED -> ui.downloadState(j.name, progress(j), "Paused · ${mb(j.done.get())} saved", false)
            else -> {
                val speed = if (j.speed > 0) " · ${mb(j.speed.toLong())}/s" else ""
                val eta = if (j.total > 0 && j.speed > 0) {
                    val sec = ((j.total - j.done.get()) / j.speed).toLong()
                    " · " + if (sec < 60) "${sec}s left" else "${sec / 60}m ${sec % 60}s left"
                } else ""
                val sub = if (j.total > 0) "${mb(j.done.get())} of ${mb(j.total)}$speed$eta"
                          else "${mb(j.done.get())} downloaded$speed"
                ui.downloadState(j.name, progress(j), sub, false)
            }
        }
    }

    /** Official AttachmentTransfer recovery, on our engine's failure instead of
     *  DownloadManager's: single foreground stream into Downloads/ORION, signature-
     *  checked; success drops the failed fast card, failure keeps it for shelf retry. */
    @androidx.annotation.RequiresApi(29)
    private fun retryAttachment(failedId: Long?, url: String, name: String, mime: String,
                                ua: String?, cookie: String?, origError: String) {
        val safeMime = storageMime(name, mime)
        saving++
        if (activeId < 0) ui.downloadState(name, 0f, "Retrying in ORION", false)
        runIo {
            val resolver = activity.contentResolver
            val result = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, safeMime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                    // Keep retry output separate from the failed job's destination.
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ORION/")
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("No storage")
                try {
                    var last = 0L
                    (resolver.openOutputStream(uri) ?: error("No stream")).use { out ->
                        AttachmentTransfer.fetch(url, name, ua, cookie, out) { n, length ->
                            if (destroyed) throw java.io.IOException("Cancelled")
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - last >= 350) {
                                last = now
                                uiPost {
                                    if (activeId < 0) ui.downloadState(name,
                                        if (length > 0) n.toFloat() / length else 0f, mb(n), false)
                                }
                            }
                        }
                    }
                    check(!destroyed && resolver.update(uri, ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }, null, null) > 0)
                    uri
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }; throw e
                }
            }
            uiPost {
                saving--
                result.onSuccess { uri ->
                    failedId?.let { FastDownloads.forget(activity, it) }
                    synchronized(blobLock) { lastBlob = Triple(uri, name, safeMime) }
                    lastDoneId = -1L; lastDoneName = name
                    if (activeId < 0) {
                        ui.downloadState(name, 1f, "Saved to Downloads", true)
                        main.postDelayed({ if (!isActive) ui.downloadState(null, 0f, "", false) }, 4000)
                    } else ui.say("Saved to Downloads")
                }.onFailure { error ->
                    if (activeId < 0 && !isActive) ui.downloadState(null, 0f, "", false)
                    val status = error.message?.removePrefix("HTTP ")?.toIntOrNull()
                    ui.say(when {
                        status != null -> "Download refused (HTTP $status)"
                        error.message in listOf("Unexpected page", "Unexpected file") ->
                            "Site returned a different file. Reopen the page"
                        error is SecurityException -> saveError(error)
                        else -> origError
                    })
                }
            }
        }
    }

    private fun progress(j: FastDownloads.Job) =
        if (j.total > 0) (j.done.get().toFloat() / j.total).coerceIn(0f, 1f) else 0f

    init {
        FastDownloads.init(activity)
        FastDownloads.listener = jobListener
    }

    private fun mb(b: Long) = if (b < 1_000_000) "${b / 1000} KB" else String.format("%.1f MB", b / 1_000_000.0)

    /** Island tapped on a finished download. */
    fun openLast() {
        synchronized(blobLock) { lastBlob }?.let { (uri, name, mime) ->
            openDownloadedUri(uri, mime, name)
            return
        }
        val id = lastDoneId
        if (id < 0) { (activity as? BrowserActivity)?.openInternal("downloads"); return }
        val job = synchronized(FastDownloads.jobs) { FastDownloads.jobs.firstOrNull { it.id == id } }
        val uri = job?.uri ?: dm.getUriForDownloadedFile(id)
        if (uri == null) { ui.say("File is gone"); ui.downloadState(null, 0f, "", false); return }
        openDownloadedUri(uri, job?.mime ?: dm.getMimeTypeForDownloadedFile(id),
            job?.name ?: lastDoneName ?: "download")
    }

    /** PDFs and Markdown open in the in-app viewers (upstream); everything else keeps
     *  our openFile (APK installer + grant flow, chooser only when several apps can take it). */
    private fun openDownloadedUri(uri: Uri, mime: String?, name: String) {
        val isPdf = mime.equals("application/pdf", ignoreCase = true) || name.endsWith(".pdf", ignoreCase = true)
        val ba = activity as? BrowserActivity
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
        openFile(activity, uri, name, viewMime) { ui.say(it) }
        ui.downloadState(null, 0f, "", false)
    }

    val isActive get() = saving > 0 || activeId >= 0 || sinkToken != null || armedToken != null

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
        if (destroyed) { onWebDone?.invoke(); return }
        // The bridge object stays reachable from the page (random window name), so it
        // only works when armed: a one-time token minted here, for this name, passed
        // solely inside this injected script. A page calling begin() itself has no
        // token and gets nothing.
        val token = java.util.UUID.randomUUID().toString()
        val busy = synchronized(blobLock) {
            if (sink != null) true else {
                fireBlobDone() // a previous blob never finished: its page is done waiting either way
                armedToken = token; armedName = name; armedAt = android.os.SystemClock.uptimeMillis()
                onBlobDone = onWebDone
                armBlobTimeout()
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
            var lookup=window['${PageScripts.DL}b'],blob=lookup&&lookup(U);
            if(!blob){var response=await fetch(U);if(!response.ok)throw Error();blob=await response.blob()}
            stage='transfer';
            if(!B.begin(T,${q(name)},blob.type||${q(mime ?: "")},blob.size))return;var S=2097152;
            for(var o=0;o<blob.size;o+=S){var u=new Uint8Array(await blob.slice(o,o+S).arrayBuffer()),s='';
            for(var i=0;i<u.length;i+=32768)s+=String.fromCharCode.apply(null,u.subarray(i,i+32768));
            if(!B.chunk(T,btoa(s)))return}B.end(T)}catch(e){B.fail(T,stage)}
            finally{var release=window['${PageScripts.DL}r'];if(release)release(U)}})();
        """.trimIndent()
        runCatching { web.evaluateJavascript(js, null) }.onFailure {
            synchronized(blobLock) { if (armedToken == token) abortLocked("Reopen the page and try again") }
        }
    }

    private fun q(s: String) = org.json.JSONObject.quote(s)

    // the blob being written (one at a time); bridge thread writes, main thread times it out
    @Volatile private var sink: java.io.OutputStream? = null
    @Volatile private var sinkUri: Uri? = null
    private var sinkName = ""
    private var sinkMime = "*/*"
    private var sinkSize = 0L
    private var sinkDone = 0L
    private var lastShown = 0L
    @Volatile private var armedToken: String? = null
    @Volatile private var armedName = ""
    @Volatile private var armedAt = 0L
    @Volatile private var sinkToken: String? = null
    @Volatile private var sinkAt = 0L

    /** The blob's page is no longer needed (saved, failed or abandoned): tell the caller, on main. */
    private fun fireBlobDone() {
        val d = onBlobDone; onBlobDone = null
        if (d != null) main.post { if (!destroyed) d() }
    }

    /** Page navigated away / activity going: abandon a half-written blob. */
    fun cancelBlob() {
        synchronized(blobLock) { armedToken = null; drop(); fireBlobDone() }
        ui.downloadState(null, 0f, "", false)
    }

    // a blob that stops arriving (navigation, dead page) must not hold the sink
    // forever: 60s without a chunk (or without begin) aborts it, partial deleted
    private val blobTimeout = Runnable {
        synchronized(blobLock) {
            if (armedToken != null || sinkToken != null)
                abortLocked("Download timed out. Request file again")
        }
    }

    private fun armBlobTimeout() {
        main.removeCallbacks(blobTimeout)
        main.postDelayed(blobTimeout, 60_000L)
    }

    /** Blob save failed: drop the partial, release the page, say why. Caller holds
     *  [blobLock] and owns the armed/sink token (never another download's sink). */
    private fun abortLocked(message: String): Boolean {
        drop()
        fireBlobDone()
        uiPost {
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

    /** Receives blob downloads from page JavaScript, piece by piece. Every call must
     *  carry the one-time token fetchBlob armed; anything else is ignored. */
    inner class Bridge {
        @JavascriptInterface
        fun begin(token: String, name: String, mime: String, size: Double): Boolean = synchronized(blobLock) {
            val armed = armedToken
            if (armed == null || token != armed || name != armedName ||
                android.os.SystemClock.uptimeMillis() - armedAt > 300_000) return false
            armedToken = null // one-time: consumed even if saving then fails
            if (sink != null) {
                fireBlobDone()
                uiPost { ui.say("Another file is still saving") }; return false
            }
            if (!size.isFinite() || size <= 0 || size % 1.0 != 0.0) return abortLocked("Invalid or empty file")
            if (size > MAX_BLOB_BYTES) return abortLocked("File exceeds 256 MB limit")
            val safeName = FileNames.clean(name) ?: "download"
            return runCatching {
                val type = storageMime(safeName, mime)
                if (Build.VERSION.SDK_INT >= 29) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName); put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
                    sinkUri = uri
                    sink = activity.contentResolver.openOutputStream(uri) ?: error("no storage")
                } else {
                    if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        uiPost { BrowserActivity.ensureStoragePermission(activity) }
                        throw SecurityException()
                    }
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                    val dest = uniqueFile(dir, safeName)
                    if (!dest.createNewFile()) throw kotlin.io.FileAlreadyExistsException(dest)
                    sinkUri = Uri.fromFile(dest); sink = dest.outputStream()
                }
                sinkName = safeName; sinkMime = type; sinkSize = size.toLong(); sinkDone = 0; lastShown = 0
                sinkToken = token; sinkAt = android.os.SystemClock.uptimeMillis()
                armBlobTimeout()
                uiPost { ui.downloadState(safeName, 0f, "Starting", false) }
                true
            }.getOrElse { abortLocked(saveError(it)) }
        }

        @JavascriptInterface
        fun chunk(token: String, b64: String): Boolean = synchronized(blobLock) {
            if (token != sinkToken) return false
            val out = sink ?: return false
            return runCatching {
                if (b64.length > MAX_BLOB_CHUNK_B64_CHARS) error("chunk too large")
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                if (bytes.isEmpty() || sinkDone + bytes.size > sinkSize) return abortLocked("Invalid file data")
                out.write(bytes); sinkDone += bytes.size
                sinkAt = android.os.SystemClock.uptimeMillis()
                armBlobTimeout()
                if (sinkAt - lastShown > 250) {
                    lastShown = sinkAt
                    val p = if (sinkSize > 0) sinkDone.toFloat() / sinkSize else 0f
                    val sub = if (sinkSize > 0) "${mb(sinkDone)} of ${mb(sinkSize)}" else "${mb(sinkDone)} saved"
                    uiPost { ui.downloadState(sinkName, p, sub, false) }
                }
                true
            }.getOrElse { abortLocked(saveError(it)) }
        }

        @JavascriptInterface
        fun end(token: String) {
            synchronized(blobLock) {
            if (token != sinkToken) return
            val out = sink ?: return
            if (sinkDone != sinkSize) { // truncated or padded: not the file promised
                abortLocked("Incomplete file. Request it again")
                return
            }
            runCatching {
                out.close(); sink = null; sinkToken = null
                main.removeCallbacks(blobTimeout)
                sinkUri?.takeIf { it.scheme != "file" }?.let { uri ->
                    val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    check(activity.contentResolver.update(uri, ready, null, null) > 0)
                }
                lastBlob = sinkUri?.let { Triple(it, sinkName, sinkMime) }
                lastDoneName = sinkName
                sinkUri = null
                val name = sinkName
                val done = onBlobDone; onBlobDone = null
                uiPost {
                    done?.invoke()
                    ui.downloadState(name, 1f, "Saved to Downloads", true)
                    main.postDelayed({ if (!destroyed && !isActive) ui.downloadState(null, 0f, "", false) }, 4000)
                }
            }.onFailure { abortLocked(saveError(it)) }
            }
        }

        @JavascriptInterface
        fun fail(token: String, msg: String) {
            synchronized(blobLock) {
                if (token != sinkToken && token != armedToken) return
                abortLocked(if (msg == "source") "File unavailable. Request it again"
                            else "File transfer interrupted. Try again")
            }
        }
    }

    /** A blob download stopped halfway: remove the partial file. Callers hold [blobLock]
     *  (or take it here: the monitor is reentrant). */
    private fun drop() = synchronized(blobLock) {
        main.removeCallbacks(blobTimeout)
        armedToken = null
        runCatching { sink?.close() }
        sink = null; sinkToken = null
        sinkUri?.let { u -> runCatching {
            if (u.scheme == "file") u.path?.let { File(it).delete() }
            else activity.contentResolver.delete(u, null, null)
        } }
        sinkUri = null
    }

    private fun uniqueFile(dir: File, name: String): File =
        File(dir, FileNames.available(name) { File(dir, it).exists() })

    private fun saveDataUrl(dataUrl: String, name: String, mimeHint: String? = null) {
        if (Build.VERSION.SDK_INT < 29 && !BrowserActivity.ensureStoragePermission(activity)) {
            ui.say("Allow storage access, then try again"); return
        }
        // decode + write off the UI thread: a big data: URL must not freeze the page
        runIo {
            val result = runCatching {
                require(dataUrl.contains(',')) { "invalid data url" }
                val header = dataUrl.substringBefore(',')
                val body = dataUrl.substringAfter(',')
                val params = header.removePrefix("data:").split(';')
                val mime = mimeHint?.takeIf { it.isNotBlank() }
                    ?: params.firstOrNull()?.trim()?.lowercase()?.ifBlank { null } ?: "application/octet-stream"
                val isB64 = params.drop(1).any { it.trim().equals("base64", true) }
                require(!exceedsDataUrlCap(body.length, isB64)) { "data url too large" }
                val bytes = if (isB64) {
                    Base64.decode(body, Base64.DEFAULT)
                } else {
                    val charset = params.drop(1).firstOrNull { it.trim().startsWith("charset=", true) }
                        ?.substringAfter('=')?.trim()
                        ?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() }
                        ?: Charsets.UTF_8
                    Uri.decode(body).toByteArray(charset)
                }
                require(bytes.size <= MAX_DATA_URL_BYTES) { "data url too large" }
                Triple(saveBytes(bytes, name, mime), name, mime)
            }
            uiPost {
                if (result.isSuccess) {
                    lastBlob = result.getOrNull(); lastDoneName = name
                    ui.say("✓ Saved to Downloads")
                } else ui.say(result.exceptionOrNull()?.let {
                    when (it.message) {
                        "data url too large" -> "File exceeds 25 MB limit"
                        "invalid data url" -> "Invalid file data"
                        else -> saveError(it)
                    }
                } ?: "Couldn't save the file")
            }
        }
    }

    private fun saveBytes(bytes: ByteArray, name: String, mime: String): Uri {
        val safeName = FileNames.clean(name) ?: "download"
        val resolvedMime = storageMime(safeName, mime)
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: error("no storage")
            try {
                val out = activity.contentResolver.openOutputStream(uri) ?: error("no output stream")
                out.use { it.write(bytes) }
                check(activity.contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }, null, null) > 0)
                return uri
            } catch (t: Throwable) {
                runCatching { activity.contentResolver.delete(uri, null, null) }
                throw t
            }
        } else {
            if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                uiPost { BrowserActivity.ensureStoragePermission(activity) }
                throw SecurityException()
            }
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            val dest = uniqueFile(dir, safeName)
            if (!dest.createNewFile()) throw kotlin.io.FileAlreadyExistsException(dest)
            try { dest.writeBytes(bytes) } catch (t: Throwable) { dest.delete(); throw t }
            return Uri.fromFile(dest)
        }
    }
}
