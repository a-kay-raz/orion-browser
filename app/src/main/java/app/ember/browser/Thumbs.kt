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

    private fun dir(ctx: Context) = File(ctx.filesDir, "thumbs").apply { mkdirs() }
    private fun file(ctx: Context, key: String) = File(dir(ctx), "$key.webp")

    fun has(ctx: Context, key: String) = file(ctx, key).exists()

    fun save(ctx: Context, key: String, bmp: Bitmap) {
        val app = ctx.applicationContext
        io.execute {
            runCatching {
                val f = file(app, key)
                val tmp = File(f.path + ".tmp")
                tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 70, it) }
                tmp.renameTo(f)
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

    fun delete(ctx: Context, key: String) { val app = ctx.applicationContext; io.execute { file(app, key).delete() } }

    /** Removes previews of tabs that no longer exist. */
    fun keepOnly(ctx: Context, keys: Set<String>) {
        val app = ctx.applicationContext
        io.execute { dir(app).listFiles()?.forEach { if (it.name.removeSuffix(".webp") !in keys) it.delete() } }
    }
}
