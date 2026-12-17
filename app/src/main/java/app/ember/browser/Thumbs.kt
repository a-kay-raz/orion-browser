package app.ember.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/**
 * Tab previews kept on disk (small WebP, ~30 KB each), so cards still show the page after Orion
 * restarts. Incognito tabs never come here. All file work happens off the main thread.
 */
object Thumbs {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val known = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    @Volatile private var warmed = false

    private fun dir(ctx: Context) = File(ctx.filesDir, "thumbs").apply { mkdirs() }
    private fun file(ctx: Context, key: String) = File(dir(ctx), "$key.webp")

    /** Loads existing thumbnail keys off the main thread so [has] is always lock-free. */
    fun warm(ctx: Context) {
        if (warmed) return
        val app = ctx.applicationContext
        io.execute {
            if (warmed) return@execute
            dir(app).listFiles()?.forEach { known.add(it.name.removeSuffix(".webp")) }
            warmed = true
        }
    }

    fun has(ctx: Context, key: String) = key in known

    fun save(ctx: Context, key: String, bmp: Bitmap) {
        val app = ctx.applicationContext
        io.execute {
            runCatching {
                val f = file(app, key)
                val tmp = File(f.path + ".tmp")
                @Suppress("DEPRECATION")
                val fmt = if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
                val ok = tmp.outputStream().use { bmp.compress(fmt, 70, it) }
                if (ok && tmp.renameTo(f)) known.add(key) else tmp.delete()
            }
        }
    }

    /** Decodes off the main thread; [done] runs on the main thread (null if missing). */
    fun load(ctx: Context, key: String, done: (Bitmap?) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            val b = runCatching { BitmapFactory.decodeFile(file(app, key).path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) }.getOrNull()
            main.post { done(b) }
        }
    }

    fun delete(ctx: Context, key: String) { known.remove(key); val app = ctx.applicationContext; io.execute { file(app, key).delete() } }

    /** Removes previews of tabs that no longer exist. */
    fun keepOnly(ctx: Context, keys: Set<String>) {
        known.retainAll(keys)
        val app = ctx.applicationContext
        io.execute { dir(app).listFiles()?.forEach { if (it.name.removeSuffix(".webp") !in keys) it.delete() } }
    }
}
