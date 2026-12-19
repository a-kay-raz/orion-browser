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

    data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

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

    /** Latest release if it's newer than what's installed. Blocking: call off the main thread. */
    fun check(c: Context): Release? {
        if (!shouldCheck(c)) return null
        return runCatching {
        val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        conn.connectTimeout = 8000; conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "OSIRIS-Updater")
        val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        Prefs.lastUpdateCheck = System.currentTimeMillis()
        val version = o.getString("tag_name").removePrefix("v")
        if (!isNewer(version, installedVersion(c))) return null
        val assets = o.getJSONArray("assets")
        val names = (0 until assets.length()).map { assets.getJSONObject(it) }
        // the APK built for this CPU, else the universal one
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val pick = names.firstOrNull { it.getString("name").contains(abi) && it.getString("name").endsWith(".apk") }
            ?: names.firstOrNull { it.getString("name").contains("universal") }
            ?: return null
        Release(version, o.optString("body"), pick.getString("browser_download_url"), pick.optLong("size"))
        }.getOrNull()
    }

    /** Download into the cache. progress: 0..1. Blocking. */
    fun download(c: Context, r: Release, progress: (Float) -> Unit): File? = runCatching {
        val dir = File(c.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "orion-${r.version}.apk")
        val conn = URL(r.apkUrl).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 10000; conn.readTimeout = 20000
        conn.setRequestProperty("User-Agent", "OSIRIS-Updater")
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.size
        conn.inputStream.use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    o.write(buf, 0, n); done += n
                    if (total > 0 && done - last > 64 * 1024) { last = done; progress(done.toFloat() / total) }
                }
            }
        }
        progress(1f)
        out
    }.getOrNull()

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
