package app.ember.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Fast downloads: parallel HTTP Range chunks (the system DownloadManager is single-connection,
 * which file hosts throttle hard). Falls back to one stream when the server has no Range.
 * Partial files + chunk offsets are kept on disk, so pause/resume and process death resume
 * where they left off instead of starting over.
 */
object FastDownloads {

    enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED }

    class Job(
        val id: Long,
        var url: String,
        var name: String,
        var mime: String,
        val ua: String?,
        val cookie: String?,
        val referer: String?,
        val incognito: Boolean,
    ) {
        @Volatile var state = State.QUEUED
        @Volatile var total = -1L
        val done = AtomicLong(0)
        @Volatile var speed = 0.0 // bytes/sec, smoothed
        @Volatile var error = ""
        @Volatile var uri: Uri? = null
        @Volatile var created = System.currentTimeMillis()
        @Volatile var cancel = false
        @Volatile var pause = false
        @Volatile var abort = false // a sibling chunk failed: stop the rest, keep the error
        @Volatile var etag: String? = null // resume identity: the file must not change under us
        @Volatile var lastMod: String? = null
        // chunk i covers [starts[i], ends[i]] inclusive; pos[i] = next byte to fetch
        var starts = LongArray(0); var ends = LongArray(0); var pos = LongArray(0)
        val conns = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())
        val running get() = state == State.RUNNING || state == State.QUEUED
    }

    private const val MAX_JOBS = 2          // downloads at once
    private const val MAX_CHUNKS = 8        // connections per download
    private const val MIN_CHUNK = 2L shl 20 // don't split below 2 MB pieces
    private const val BUFFER = 256 * 1024
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fast-dl").apply { isDaemon = true } }
    val jobs = Collections.synchronizedList(mutableListOf<Job>())
    private val nextId = AtomicLong(System.currentTimeMillis())
    // weak: the listener captures the activity (via Downloads), a strong static would leak it.
    // Downloads keeps the strong reference to its listener lambda.
    private var listenerRef: java.lang.ref.WeakReference<(Job) -> Unit>? = null
    var listener: ((Job) -> Unit)?
        get() = listenerRef?.get()
        set(v) { listenerRef = v?.let { java.lang.ref.WeakReference(it) } }
    private var app: Context? = null
    private var loaded = false

    private fun dir(c: Context) = File(c.cacheDir, "fastdl").apply { mkdirs() }
    private fun partFile(c: Context, id: Long) = File(dir(c), "$id.part")
    private fun metaFile(c: Context, id: Long) = File(dir(c), "$id.json")

    fun init(c: Context) {
        app = c.applicationContext
        synchronized(this) {
            if (loaded) return; loaded = true
            // bring back paused/interrupted downloads so they can resume; one corrupt
            // meta must not lose the rest, and orphans (meta without part, part without
            // meta, incognito leftovers from older builds) are deleted, not restored
            val metas = dir(c).listFiles { f -> f.name.endsWith(".json") }?.toList() ?: emptyList()
            val keepParts = mutableSetOf<String>()
            for (f in metas) runCatching {
                val o = JSONObject(f.readText())
                val id = o.getLong("id")
                if (o.optBoolean("incognito")) { f.delete(); partFile(c, id).delete(); return@runCatching }
                val j = Job(id, o.getString("url"), o.getString("name"), o.optString("mime", "*/*"),
                    o.optString("ua").ifEmpty { null }, o.optString("cookie").ifEmpty { null },
                    o.optString("referer").ifEmpty { null }, false)
                j.total = o.optLong("total", -1); j.created = o.optLong("created", j.created)
                j.etag = o.optString("etag").ifEmpty { null }; j.lastMod = o.optString("lastMod").ifEmpty { null }
                j.starts = o.getJSONArray("starts").longs(); j.ends = o.getJSONArray("ends").longs(); j.pos = o.getJSONArray("pos").longs()
                val n = j.starts.size
                require(j.ends.size == n && j.pos.size == n) { "chunk arrays differ" }
                for (i in 0 until n) require(j.starts[i] >= 0 && j.ends[i] >= j.starts[i] &&
                    j.pos[i] >= j.starts[i] && (j.ends[i] == Long.MAX_VALUE || j.pos[i] <= j.ends[i] + 1)) { "bad chunk $i" }
                if (!partFile(c, id).exists()) { f.delete(); return@runCatching } // orphan meta
                j.done.set(j.pos.indices.sumOf { j.pos[it] - j.starts[it] })
                j.state = State.PAUSED
                synchronized(jobs) { if (jobs.none { it.id == id }) jobs.add(j) }
                keepParts += "$id.part"
            }.onFailure { f.delete() }
            dir(c).listFiles()?.forEach { f ->
                if ((f.name.endsWith(".part") && f.name !in keepParts) || f.name.endsWith(".json.tmp")) f.delete()
            }
        }
    }

    private fun JSONArray.longs() = LongArray(length()) { getLong(it) }

    private fun saveMeta(c: Context, j: Job) {
        // incognito downloads live in memory only: url/referer/name never touch disk,
        // so process death drops them instead of restoring them into the shelf
        if (j.incognito || j.cancel) return
        synchronized(j) {
            if (j.cancel) return
            runCatching {
                val o = JSONObject()
                    .put("id", j.id).put("url", j.url).put("name", j.name).put("mime", j.mime)
                    .put("ua", j.ua ?: "").put("cookie", j.cookie ?: "").put("referer", j.referer ?: "")
                    .put("incognito", false).put("total", j.total).put("created", j.created)
                    .put("etag", j.etag ?: "").put("lastMod", j.lastMod ?: "")
                    .put("starts", JSONArray(j.starts.toList())).put("ends", JSONArray(j.ends.toList()))
                    .put("pos", JSONArray(j.pos.toList()))
                val tmp = File(dir(c), "${j.id}.json.tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(metaFile(c, j.id))) { metaFile(c, j.id).delete(); tmp.renameTo(metaFile(c, j.id)) }
                tmp.delete()
            }
        }
    }

    fun start(c: Context, url: String, name: String, mime: String, ua: String?, cookie: String?, referer: String?, incognito: Boolean): Job {
        init(c)
        val j = Job(nextId.getAndIncrement(), url, name, mime, ua, cookie, referer, incognito)
        synchronized(jobs) { jobs.add(0, j) }
        if (!incognito) { runCatching { partFile(c, j.id).createNewFile() }; saveMeta(c, j) }
        DownloadService.ensure(c)
        pump(c)
        notifyUi(j)
        return j
    }

    fun pause(id: Long) = synchronized(jobs) { jobs.firstOrNull { it.id == id } }?.let { j ->
        if (j.state == State.QUEUED) { // never started: stays paused, probe only on resume
            j.pause = true; j.state = State.PAUSED
            app?.let { saveMeta(it, j) }; notifyUi(j)
        } else if (j.running) { j.pause = true; j.conns.toList().forEach { runCatching { it.disconnect() } } }
    }

    fun resume(c: Context, id: Long) = synchronized(jobs) { jobs.firstOrNull { it.id == id } }?.let { j ->
        if (j.state == State.PAUSED || j.state == State.FAILED) {
            j.pause = false; j.cancel = false; j.abort = false; j.error = ""; j.state = State.QUEUED
            DownloadService.ensure(c); pump(c); notifyUi(j)
        }
    }

    fun cancel(c: Context, id: Long) {
        val j = synchronized(jobs) { jobs.firstOrNull { it.id == id }?.also { jobs.remove(it) } } ?: return
        j.cancel = true
        j.conns.toList().forEach { runCatching { it.disconnect() } }
        partFile(c, id).delete(); metaFile(c, id).delete()
        notifyUi(j); pump(c)
    }

    fun forget(c: Context, id: Long) { // done/failed card deleted from the shelf: file goes too
        val j = synchronized(jobs) { jobs.firstOrNull { it.id == id }?.also { jobs.remove(it) } }
        j?.uri?.let { u ->
            runCatching {
                if (u.scheme == "file") u.path?.let { File(it).delete() }
                else c.contentResolver.delete(u, null, null)
            }
        }
        partFile(c, id).delete(); metaFile(c, id).delete()
        j?.let { notifyUi(it) }
    }

    private fun pump(c: Context) {
        synchronized(jobs) {
            val active = jobs.count { it.state == State.RUNNING }
            var slots = MAX_JOBS - active
            for (j in jobs) {
                if (slots <= 0) break
                if (j.state == State.QUEUED && !j.pause) {
                    j.state = State.RUNNING; slots--
                    pool.execute { run(c, j) }
                }
            }
        }
        DownloadService.refresh(c)
    }

    private fun notifyUi(j: Job) { main.post { listener?.invoke(j) } }

    // ------------------------------------------------------------------ engine

    private fun open(j: Job, url: String, range: String?): HttpURLConnection {
        val orig = URL(url)
        var u = url
        var hops = 0
        while (true) {
            val target = URL(u)
            val conn = target.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000; conn.readTimeout = 30_000
            conn.setRequestProperty("Accept-Encoding", "identity") // ranges need raw bytes
            j.ua?.let { conn.setRequestProperty("User-Agent", it) }
            // cookie/referer belong to the original site: same host (or its sub/parent
            // domain) over no weaker scheme only — never across hosts or https->http
            val a = orig.host.lowercase(); val b = target.host.lowercase()
            val sameSite = (a == b || a.endsWith(".$b") || b.endsWith(".$a")) &&
                !(orig.protocol == "https" && target.protocol != "https")
            if (sameSite) {
                j.cookie?.let { conn.setRequestProperty("Cookie", it) }
                j.referer?.let { conn.setRequestProperty("Referer", it) }
            }
            range?.let { conn.setRequestProperty("Range", it) }
            j.conns.add(conn)
            val code = try { conn.responseCode } catch (e: Exception) {
                j.conns.remove(conn); runCatching { conn.disconnect() }; throw e
            }
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                j.conns.remove(conn); conn.disconnect()
                if (loc.isNullOrBlank() || ++hops > 10) throw Fail("Too many redirects")
                u = URL(URL(u), loc).toString()
                continue
            }
            return conn
        }
    }

    private class Fail(msg: String) : Exception(msg)

    private fun run(c: Context, j: Job) {
        try {
            if (j.cancel || j.pause) return finish(c, j) // paused while queued: no probe until resume
            j.abort = false
            if (j.starts.isEmpty()) probe(c, j)
            if (j.cancel || j.pause) return finish(c, j)
            val part = partFile(c, j.id)
            if (j.starts.size == 1 && j.pos[0] == 0L) {
                // single stream (re)starting from zero: drop any stale tail of an older attempt
                RandomAccessFile(part, "rw").use { it.setLength(if (j.total > 0) j.total else 0) }
            } else if (j.total > 0 && (!part.exists() || part.length() != j.total)) {
                RandomAccessFile(part, "rw").use { it.setLength(j.total) }
            }
            val raf = RandomAccessFile(part, "rw")
            val channel = raf.channel
            val errors = Collections.synchronizedList(mutableListOf<Exception>())
            val threads = j.starts.indices.map { i ->
                Thread {
                    try { chunk(j, channel, i) } catch (e: Exception) {
                        if (!j.cancel && !j.pause && !j.abort) {
                            errors.add(e); j.abort = true // one chunk failed: stop the siblings now
                            j.conns.toList().forEach { runCatching { it.disconnect() } }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
            // progress + speed ticker while chunks run
            var lastBytes = j.done.get(); var lastAt = System.currentTimeMillis(); var lastSave = 0L
            while (threads.any { it.isAlive }) {
                Thread.sleep(250)
                val now = System.currentTimeMillis(); val bytes = j.done.get()
                val inst = (bytes - lastBytes) * 1000.0 / maxOf(1, now - lastAt)
                j.speed = if (j.speed == 0.0) inst else j.speed * 0.7 + inst * 0.3
                lastBytes = bytes; lastAt = now
                if (now - lastSave > 2000) { lastSave = now; saveMeta(c, j) }
                notifyUi(j); DownloadService.refresh(c)
            }
            threads.forEach { it.join() }
            runCatching { channel.close() }; runCatching { raf.close() }
            if (j.cancel || j.pause) return finish(c, j)
            if (errors.isNotEmpty()) throw errors[0]
            if (j.total > 0 && j.done.get() < j.total) throw Fail("Connection dropped, try again")
            publish(c, j, part)
            j.state = State.DONE; j.speed = 0.0
            part.delete(); metaFile(c, j.id).delete()
        } catch (e: Exception) {
            if (j.cancel || j.pause) return finish(c, j)
            j.state = State.FAILED
            j.error = when (e) {
                is Fail -> e.message ?: "Download failed"
                else -> "Connection dropped, try again"
            }
            saveMeta(c, j) // keep partial: retry resumes
        }
        notifyUi(j); pump(c)
    }

    private fun finish(c: Context, j: Job) {
        if (!j.cancel) { j.state = State.PAUSED; saveMeta(c, j) }
        j.speed = 0.0
        notifyUi(j); pump(c)
    }

    /** One 1-byte range request tells us size + whether the server honours Range at all. */
    private fun probe(c: Context, j: Job) {
        val conn = open(j, j.url, "bytes=0-0")
        try {
            when (conn.responseCode) {
                206 -> {
                    val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1
                    j.total = total; adoptValidators(j, conn)
                    adoptName(j, conn)
                    val enc = conn.getHeaderField("Content-Encoding")
                    if (!enc.isNullOrBlank() && !enc.equals("identity", true)) single(j) // ranges of a gzipped entity don't assemble
                    else
                    if (total > 0) {
                        val n = minOf(MAX_CHUNKS.toLong(), maxOf(1, total / MIN_CHUNK)).toInt()
                        val size = (total + n - 1) / n
                        j.starts = LongArray(n) { it * size }
                        j.ends = LongArray(n) { minOf(total - 1, (it + 1) * size - 1) }
                        j.pos = j.starts.copyOf()
                    } else single(j)
                }
                200 -> { // no Range support: single stream, size may still be known
                    j.total = conn.contentLengthLong; adoptValidators(j, conn)
                    adoptName(j, conn)
                    single(j)
                }
                405, 416 -> { // Range refused outright: plain single stream
                    j.conns.remove(conn); conn.disconnect()
                    val plain = open(j, j.url, null)
                    try {
                        if (plain.responseCode !in 200..299) throw Fail("Download failed (${plain.responseCode})")
                        j.total = plain.contentLengthLong; adoptValidators(j, plain); adoptName(j, plain); single(j)
                        if (j.mime == "*/*" || j.mime.isBlank())
                            plain.contentType?.substringBefore(';')?.takeIf { it.isNotBlank() }?.let { j.mime = it }
                    } finally { j.conns.remove(plain); plain.disconnect() }
                    saveMeta(c, j); return
                }
                401, 403 -> throw Fail("Download refused by the site")
                404, 410 -> throw Fail("File not found on the site")
                in 400..499 -> throw Fail("Site refused the download (${conn.responseCode})")
                in 500..599 -> throw Fail("Site error (${conn.responseCode}), try again")
                else -> throw Fail("Download failed (${conn.responseCode})")
            }
            if (j.mime == "*/*" || j.mime.isBlank())
                conn.contentType?.substringBefore(';')?.takeIf { it.isNotBlank() }?.let { j.mime = it }
        } finally {
            j.conns.remove(conn); conn.disconnect()
        }
        saveMeta(c, j)
    }

    private fun single(j: Job) {
        j.starts = longArrayOf(0)
        j.ends = longArrayOf(if (j.total > 0) j.total - 1 else Long.MAX_VALUE)
        j.pos = longArrayOf(0)
    }

    private fun adoptName(j: Job, conn: HttpURLConnection) {
        // guessed name has no extension but the server names the file: take the server's,
        // sanitized like every other name (no folders, no refused characters)
        if ('.' in j.name) return
        val cd = conn.getHeaderField("Content-Disposition") ?: return
        FileNames.clean(FileNames.fromDisposition(cd))?.let { j.name = it }
    }

    private fun adoptValidators(j: Job, conn: HttpURLConnection) {
        conn.getHeaderField("ETag")?.takeIf { it.isNotBlank() }?.let { j.etag = it }
        conn.getHeaderField("Last-Modified")?.takeIf { it.isNotBlank() }?.let { j.lastMod = it }
    }

    /** The file changed on the site since the partial was fetched: never splice two versions. */
    private fun checkValidators(j: Job, conn: HttpURLConnection, strict: Boolean) {
        // strict only when this chunk already holds bytes from an earlier attempt;
        // a fresh chunk just adopts the validators (some servers mint ETags per request)
        val et = conn.getHeaderField("ETag")?.takeIf { it.isNotBlank() }
        val strong = { v: String? -> v != null && !v.startsWith("W/") }
        if (strict && strong(j.etag) && strong(et)) {
            if (j.etag != et) throw Fail("File changed on the site — delete it and download again")
            return
        }
        val lm = conn.getHeaderField("Last-Modified")?.takeIf { it.isNotBlank() }
        if (strict && j.lastMod != null && lm != null && j.lastMod != lm)
            throw Fail("File changed on the site — delete it and download again")
        if (j.etag == null) j.etag = et
        if (j.lastMod == null) j.lastMod = lm
    }

    private fun chunk(j: Job, channel: java.nio.channels.FileChannel, i: Int) {
        var attempt = 0
        var mark = j.pos[i] // progress since the last failure resets the retry budget
        while (j.pos[i] <= j.ends[i]) {
            if (j.cancel || j.pause || j.abort) return
            try {
                val ranged = j.starts.size > 1 || j.pos[i] > 0
                val want = j.pos[i]
                val conn = open(j, j.url, if (ranged) "bytes=$want-${if (j.ends[i] == Long.MAX_VALUE) "" else j.ends[i].toString()}" else null)
                try {
                    val code = conn.responseCode
                    if (code == 200 && ranged) {
                        // server ignored Range: a chunk of a split download can never take
                        // the whole body (it would overwrite its neighbours); a single
                        // stream restarts from zero, truncating the old partial
                        if (j.starts.size > 1) throw Fail("Site refused the download")
                        checkValidators(j, conn, want > j.starts[i])
                        j.done.addAndGet(-(j.pos[i] - j.starts[i])); j.pos[i] = j.starts[i]
                        channel.truncate(0)
                        j.total = conn.contentLengthLong
                        j.ends[i] = if (j.total > 0) j.total - 1 else Long.MAX_VALUE
                    } else if (code == 206 && ranged) {
                        // verify the server sent exactly the slice asked for, of the same file
                        val cr = conn.getHeaderField("Content-Range")
                            ?.let { Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").find(it) }
                            ?: throw Fail("Site refused the download")
                        val crStart = cr.groupValues[1].toLong()
                        val crTotal = cr.groupValues[3].toLongOrNull() ?: -1
                        if (crStart != want) throw Fail("Site refused the download")
                        if (crTotal > 0) {
                            if (j.total > 0 && crTotal != j.total)
                                throw Fail("File changed on the site — delete it and download again")
                            if (j.total < 0) { j.total = crTotal; if (j.starts.size == 1) j.ends[i] = crTotal - 1 }
                        }
                        checkValidators(j, conn, want > j.starts[i])
                    } else if (code != 200 && code != 206) {
                        throw Fail(when (code) {
                            401, 403 -> "Download refused by the site"
                            404, 410 -> "File not found on the site"
                            in 500..599 -> "Site error ($code), try again"
                            else -> "Download failed ($code)"
                        })
                    } else checkValidators(j, conn, want > j.starts[i])
                    if (j.total < 0 && conn.contentLengthLong > 0 && !ranged) {
                        j.total = conn.contentLengthLong
                        if (j.starts.size == 1 && j.ends[i] == Long.MAX_VALUE) j.ends[i] = j.total - 1
                    }
                    conn.inputStream.use { input ->
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            if (j.cancel || j.pause || j.abort) return
                            val read = input.read(buf)
                            if (read < 0) break
                            // never write past this chunk's end, whatever the server sends
                            val room = if (j.ends[i] == Long.MAX_VALUE) read.toLong() else j.ends[i] - j.pos[i] + 1
                            if (room <= 0) break
                            val n = minOf(read.toLong(), room).toInt()
                            var off = 0
                            while (off < n) off += channel.write(ByteBuffer.wrap(buf, off, n - off), j.pos[i] + off)
                            j.pos[i] += n; j.done.addAndGet(n.toLong())
                            if (n < read) break // body ran past the chunk: chunk is complete
                        }
                    }
                } finally {
                    j.conns.remove(conn); conn.disconnect()
                }
                if (j.pos[i] <= j.ends[i] && j.ends[i] != Long.MAX_VALUE) throw java.io.IOException("short read")
            } catch (e: Fail) {
                throw e
            } catch (e: Exception) {
                if (j.cancel || j.pause || j.abort) return
                if (j.pos[i] > mark) attempt = 0
                mark = j.pos[i]
                if (++attempt > 3) throw e
                Thread.sleep(1000L shl attempt) // 2s, 4s, 8s — resume from pos, not from zero
            }
        }
    }

    /** Move the finished part file into public Downloads (MediaStore auto-renames on clash). */
    private fun publish(c: Context, j: Job, part: File) {
        val type = j.mime.substringBefore(';').ifBlank { "application/octet-stream" }
        val safeName = FileNames.clean(j.name) ?: "download"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, type)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Fail("Couldn't save the file")
            try {
                c.contentResolver.openOutputStream(uri)!!.use { out ->
                    part.inputStream().use { it.copyTo(out, 1024 * 1024) }
                }
                c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                j.uri = uri
            } catch (e: Exception) {
                runCatching { c.contentResolver.delete(uri, null, null) }
                throw Fail("Not enough storage")
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            var dest = File(dir, safeName); var n = 1
            while (dest.exists()) {
                val base = safeName.substringBeforeLast('.'); val ext = safeName.substringAfterLast('.', "")
                dest = File(dir, if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"); n++
            }
            part.copyTo(dest, overwrite = false)
            j.uri = Uri.fromFile(dest)
        }
    }
}

/** Keeps downloads alive with the app in the background; one notification for all of them. */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { up = false; super.onDestroy() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            intent.getLongExtra("id", -1).takeIf { it >= 0 }?.let { FastDownloads.cancel(this, it) }
        }
        // started via startForegroundService: startForeground must happen before any
        // stopSelf, even if the last download just finished or was cancelled
        val n = build(this)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(ID, n ?: fallback(this), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n ?: fallback(this))
        }.isSuccess
        if (n == null || !started) { up = false; stopSelf(startId); return START_NOT_STICKY }
        up = true
        return START_STICKY
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 9
        private const val ACTION_CANCEL = "app.ember.browser.DL_CANCEL"

        private var lastEnsure = 0L

        fun ensure(c: Context) {
            // a denied foreground start (background restrictions) must not fail the
            // download itself; refresh() retries, throttled so it cannot spam
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastEnsure < 5_000) return
            lastEnsure = now
            runCatching {
                val i = Intent(c, DownloadService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
            }
        }

        @Volatile var up = false

        fun refresh(c: Context) {
            val active = synchronized(FastDownloads.jobs) { FastDownloads.jobs.any { it.running } }
            if (active) {
                if (!up) ensure(c)
                else build(c)?.let {
                    (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID, it)
                }
            } else if (up) runCatching { c.stopService(Intent(c, DownloadService::class.java)) }
        }

        private fun channel(c: Context) {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }

        /** Placeholder so startForeground can run when nothing is left to show. */
        private fun fallback(c: Context): Notification {
            channel(c)
            return Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_download).setContentTitle("Downloads").build()
        }

        private fun build(c: Context): Notification? {
            val active = synchronized(FastDownloads.jobs) { FastDownloads.jobs.filter { it.running } }
            if (active.isEmpty()) return null
            channel(c)
            val j = active.first()
            val open = PendingIntent.getActivity(c, 0,
                Intent(c, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val cancel = PendingIntent.getService(c, j.id.toInt(),
                Intent(c, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra("id", j.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val pct = if (j.total > 0) (100 * j.done.get() / j.total).toInt() else 0
            val b = Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(when {
                    active.size > 1 -> "${active.size} downloads"
                    j.incognito -> "Downloading" // incognito names stay off the lock screen
                    else -> j.name
                })
                .setContentText(if (j.total > 0) "$pct%" else "Downloading")
                .setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            if (j.total > 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
            return b.build()
        }
    }
}
