package app.ember.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import app.ember.browser.data.SearchEngine
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Search engine logos: fetched once from the engine's own site, cached in filesDir/engines. */
object EngineIcons {
    private const val MAX_ICON_BYTES = 512 * 1024
    private val cache = HashMap<SearchEngine, Bitmap?>()
    private val pending = HashMap<SearchEngine, MutableList<() -> Unit>>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun readBounded(inp: java.io.InputStream, maxBytes: Int): ByteArray? {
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

    /** Cached logo, or null (and [ready] is called once it arrives). */
    fun get(ctx: Context, e: SearchEngine, ready: () -> Unit): Bitmap? {
        cache[e]?.let { return it }
        if (e.icon.isEmpty()) return null
        val waiters = pending[e]
        if (waiters != null) { waiters += ready; return null }
        pending[e] = mutableListOf(ready)
        val f = File(ctx.filesDir, "engines/${e.name}.png")
        io.execute {
            var bmp = if (f.exists()) BitmapFactory.decodeFile(f.path) else null
            if (bmp == null) bmp = runCatching {
                val c = URL(e.icon).openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 5000; c.readTimeout = 5000
                    val bytes = c.inputStream.use { readBounded(it, MAX_ICON_BYTES) } ?: return@runCatching null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { b ->
                        f.parentFile?.mkdirs()
                        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
            main.post {
                if (bmp != null) cache[e] = bmp
                val list = pending.remove(e).orEmpty()
                if (bmp != null) list.forEach { it() }
            }
        }
        return null
    }
}
