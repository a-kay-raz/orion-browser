package app.ember.browser

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import app.ember.browser.data.Prefs
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Updates from GitHub releases (no server needed): the latest release's tag is compared with the
 * installed version; the APK for this phone's CPU is downloaded into the cache and handed to
 * Android's package installer. A background job checks twice a day and posts a notification.
 */
object Updater {
    const val REPO = "gouravraghuwanshi/osiris-browser"
    const val ACTION_UPDATE = "app.ember.browser.UPDATE"
    private const val CHANNEL = "updates"
    private const val JOB_ID = 4201
    private const val NOTIFY_ID = 4202
    private const val MAX_API_BYTES = 1 * 1024 * 1024
    internal const val MAX_APK_BYTES = 64L * 1024 * 1024

    data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long, val sha256: String? = null)

    private fun sanitizeVersion(raw: String): String =
        raw.removePrefix("v").replace(Regex("[^A-Za-z0-9._+-]"), "").replace("..", ".")

    fun installedVersion(c: Context): String =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "0"

    /**
     * Dev builds never check for updates: they carry a different applicationId (".dev") and a
     * "-dev" versionName, so offering the release APK would install a second, separate app —
     * and semver (release > prerelease) makes a dev build of the current version look outdated.
     */
    fun shouldCheck(packageName: String, debuggable: Boolean, versionName: String): Boolean =
        !debuggable && !packageName.endsWith(".dev") && !versionName.contains("-dev")

    fun shouldCheck(c: Context): Boolean = shouldCheck(
        c.packageName,
        c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
        installedVersion(c),
    )

    /** a > b for dotted versions ("0.10.0" > "0.9.1", release > prerelease). */
    fun isNewer(a: String, b: String): Boolean {
        fun parse(v: String): Pair<List<Int>, String> {
            val core = v.substringBefore('-').substringBefore('+')
            val pre = v.substringAfter('-', "").substringBefore('+')
            return core.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 } to pre
        }
        val (x, preA) = parse(a)
        val (y, preB) = parse(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        if (preA.isEmpty() != preB.isEmpty()) return preA.isEmpty()
        return preA > preB
    }

    /** Pick the ABI-matching APK asset index, falling back to a universal APK asset. */
    internal fun pickAssetIndex(names: List<String>, abi: String): Int {
        val abiIdx = names.indexOfFirst { it.contains(abi) && it.endsWith(".apk") }
        if (abiIdx >= 0) return abiIdx
        return names.indexOfFirst { it.contains("universal") && it.endsWith(".apk") }
    }

    /** Read up to [maxBytes] from [inp], returning null if the stream exceeds the cap. */
    internal fun readBounded(inp: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Latest release if it's newer than what's installed. Blocking: call off the main thread. */
    fun check(c: Context): Release? {
        if (!shouldCheck(c)) return null
        return runCatching {
            val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8000; conn.readTimeout = 8000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "OSIRIS-Updater")
                val body = conn.inputStream.use { readBounded(it, MAX_API_BYTES) } ?: return@runCatching null
                val o = JSONObject(String(body, Charsets.UTF_8))
                Prefs.lastUpdateCheck = System.currentTimeMillis()
                val version = sanitizeVersion(o.getString("tag_name"))
                if (version.isEmpty() || !isNewer(version, installedVersion(c))) return@runCatching null
                val assets = o.getJSONArray("assets")
                val items = (0 until assets.length()).map { assets.getJSONObject(it) }
                // the APK built for this CPU, else the universal APK
                val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
                val pickIdx = pickAssetIndex(items.map { it.getString("name") }, abi)
                if (pickIdx < 0) return@runCatching null
                val pick = items[pickIdx]
                val apkUrl = pick.getString("browser_download_url")
                if (!apkUrl.startsWith("https://", ignoreCase = true)) return@runCatching null
                val digest = pick.optString("digest").takeIf { it.startsWith("sha256:", ignoreCase = true) }
                    ?.substringAfter(':')?.lowercase(Locale.US)?.takeIf { it.length == 64 }
                Release(version, o.optString("body"), apkUrl, pick.optLong("size"), digest)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /** Download into the cache and verify HTTPS, HTTP 200, optional SHA-256, and matching signing cert. Blocking. */
    fun download(c: Context, r: Release, progress: (Float) -> Unit): File? = runCatching {
        val safeVersion = sanitizeVersion(r.version)
        if (safeVersion.isEmpty()) return@runCatching null
        if (!r.apkUrl.startsWith("https://", ignoreCase = true)) return@runCatching null
        val dir = File(c.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "orion-$safeVersion.apk")
        var currentUrl = URL(r.apkUrl)
        var conn: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) return@runCatching null
                val next = (currentUrl.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 10000
                    readTimeout = 20000
                    setRequestProperty("User-Agent", "OSIRIS-Updater")
                }
                val code = next.responseCode
                if (code in 300..399) {
                    val loc = next.getHeaderField("Location")
                    next.disconnect()
                    if (loc.isNullOrBlank() || ++hops > 5) return@runCatching null
                    val target = URL(currentUrl, loc)
                    if (!target.protocol.equals("https", ignoreCase = true)) return@runCatching null
                    currentUrl = target
                    continue
                }
                conn = next
                if (code != HttpURLConnection.HTTP_OK) return@runCatching null
                break
            }
            val contentLen = conn.contentLengthLong
            if (contentLen > MAX_APK_BYTES) return@runCatching null
            val total = contentLen.takeIf { it > 0 } ?: r.size
            val md = MessageDigest.getInstance("SHA-256")
            var overflow = false
            conn.inputStream.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        done += n
                        if (done > MAX_APK_BYTES) { overflow = true; break }
                        o.write(buf, 0, n); md.update(buf, 0, n)
                        if (total > 0 && done - last > 64 * 1024) { last = done; progress(done.toFloat() / total) }
                    }
                }
            }
            if (overflow) {
                out.delete()
                return@runCatching null
            }
            val gotHex = md.digest().joinToString("") { "%02x".format(it) }
            if (r.sha256 != null && !MessageDigest.isEqual(gotHex.toByteArray(Charsets.US_ASCII), r.sha256.toByteArray(Charsets.US_ASCII))) {
                out.delete()
                return@runCatching null
            }
            if (!verifyApkMatchesInstalled(c, out)) {
                out.delete()
                return@runCatching null
            }
            progress(1f)
            out
        } finally {
            conn?.disconnect()
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun certDigests(pm: PackageManager, pkgInfo: android.content.pm.PackageInfo?): Set<String> {
        if (pkgInfo == null) return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val si = pkgInfo.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else {
            pkgInfo.signatures
        } ?: return emptySet()
        return sigs.mapTo(HashSet()) { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkMatchesInstalled(c: Context, apk: File): Boolean {
        val pm = c.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = runCatching { pm.getPackageInfo(c.packageName, flags) }.getOrNull() ?: return false
        val archive = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull() ?: return false
        if (archive.packageName != c.packageName) return false
        val installedVer = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
        val archiveVer = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        if (archiveVer <= installedVer) return false
        val expected = certDigests(pm, installed)
        val actual = certDigests(pm, archive)
        return expected.isNotEmpty() && actual.isNotEmpty() && expected.any { it in actual }
    }

    /** Hand the APK to Android's installer (asks once to allow installs from Orion). */
    fun install(c: Context, apk: File) {
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", apk)
        c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ------------------------------------------------------------ notification

    private fun channel(c: Context) {
        if (Build.VERSION.SDK_INT >= 26) c.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When a new version of OSIRIS is out"
            })
    }

    fun notify(c: Context, r: Release) {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        channel(c)
        val open = PendingIntent.getActivity(c, 0,
            Intent(c, BrowserActivity::class.java).setAction(ACTION_UPDATE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val firstLine = r.notes.lineSequence().map { it.trim().trimStart('-', '*', ' ') }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("Download") } ?: "Tap to update"
        val n = android.app.Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_osiris)
            .setContentTitle("OSIRIS ${r.version} is available")
            .setContentText(firstLine)
            .setStyle(android.app.Notification.BigTextStyle().bigText(firstLine))
            .setContentIntent(open)
            .addAction(android.app.Notification.Action.Builder(null, "Update", open).build())
            .setAutoCancel(true)
            .build()
        c.getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, n)
    }

    fun clearNotification(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID)

    // ------------------------------------------------------------ background check

    fun schedule(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java)
        if (!Prefs.updateNotify) { js.cancel(JOB_ID); return }
        if (js.getPendingJob(JOB_ID) != null) return
        js.schedule(JobInfo.Builder(JOB_ID, ComponentName(c, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(12 * 60 * 60 * 1000L)
            .setPersisted(true)
            .build())
    }
}

/** Runs about twice a day: notifies once per new version. */
class UpdateJob : JobService() {
    @Volatile private var worker: Thread? = null
    @Volatile private var stopped = false

    override fun onStartJob(p: JobParameters): Boolean {
        stopped = false
        worker = Thread {
            try {
                val r = Updater.check(this)
                if (!stopped && !Thread.currentThread().isInterrupted && r != null && r.version != Prefs.notifiedVersion && Prefs.updateNotify) {
                    Prefs.notifiedVersion = r.version
                    Updater.notify(this, r)
                }
            } finally {
                worker = null
                if (!stopped) jobFinished(p, false)
            }
        }.apply { start() }
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean {
        stopped = true
        worker?.interrupt()
        worker = null
        return true
    }
}
