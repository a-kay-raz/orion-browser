package app.ember.browser.ui

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import app.ember.browser.R
import java.util.concurrent.Executors

/**
 * Downloads as a shelf: a grid of quiet cards (same glow-from-the-corner art as the tab cards).
 * Each file shows its type written big in Unbounded — PDF, ZIP, APK — or its picture; a download
 * in progress fills its card like the pill does. Tap opens, hold for share / delete.
 */
class DownloadsScreen(act: Activity, host: ScreenHost) : Screen(act, host) {
    private data class Item(
        val id: Long, val name: String, val size: Long, val done: Long, val status: Int,
        val time: Long, val mime: String, val uri: Uri?, val url: String? = null, val fast: Boolean = false,
    ) {
        val running get() = status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING
        val paused get() = status == DownloadManager.STATUS_PAUSED
        val failed get() = status == DownloadManager.STATUS_FAILED
        val ext get() = name.substringAfterLast('.', "").uppercase().take(4).ifEmpty { "FILE" }
    }

    private lateinit var dm: DownloadManager
    private lateinit var c: Kit.Colors
    private val items = ArrayList<Item>()
    private lateinit var adapter: BaseAdapter
    private lateinit var empty: View
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = android.util.LruCache<Long, Bitmap>(64)
    private val failedThumbs = HashSet<Long>()
    private var loadGen = 0

    private fun runIo(task: () -> Unit) {
        if (act.isDestroyed || io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    override fun create() {
        c = Kit.Colors(this)
        dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = c.background() }
        val top = LinearLayout(this).apply { gravity = Gravity.BOTTOM; setPadding(dpi(26f), 0, dpi(14f), dpi(16f)) }
        top.addView(Kit.text(this, "Downloads", 30f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.17f).toInt()))

        val frame = FrameLayout(this)
        val grid = GridView(this).apply {
            numColumns = 2; horizontalSpacing = dpi(10f); verticalSpacing = dpi(10f)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH; selector = rounded(0, 0f)
            setPadding(dpi(14f), 0, dpi(14f), dpi(24f)); clipToPadding = false; isVerticalScrollBarEnabled = false
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int) = items[p]
            override fun getItemId(p: Int) = items[p].id
            override fun getView(p: Int, cv: View?, parent: ViewGroup) = cell(cv as? Cell, items[p], (parent.width - dpi(38f)) / 2)
        }
        grid.adapter = adapter
        grid.setOnItemClickListener { _, v, p, _ -> v.spring(Spring.SCALE_X, 1f, from = 0.94f); v.spring(Spring.SCALE_Y, 1f, from = 0.94f); open(items[p]) }
        grid.setOnItemLongClickListener { _, v, p, _ -> Haptics.long(v); menu(items[p]); true }
        frame.addView(grid)
        empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE
            addView(Kit.text(context, "Nothing yet", 24f, c.ink, Kit.FUNKY).apply { gravity = Gravity.CENTER })
            addView(Kit.text(context, "Files you download land here.", 14f, c.soft).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(8f) })
        }
        frame.addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { bottomMargin = dpi(80f) })
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.setPadding(0, 0, 0, dpi(Screen.PILL_ROOM))
    }

    override fun onShow() { reload() }
    override fun onHide() { loadGen++; main.removeCallbacks(tick); failedThumbs.clear() } // failed thumbs retry on the next show
    override fun onDestroy() { loadGen++; main.removeCallbacksAndMessages(null); io.shutdownNow(); thumbs.evictAll(); failedThumbs.clear() }

    private val tick = Runnable { reload() }

    private fun reload() {
        val g = ++loadGen
        runIo {
            val list = ArrayList<Item>()
            runCatching {
                dm.query(DownloadManager.Query()).use { q ->
                    fun col(n: String) = q.getColumnIndex(n)
                    val idCol = col(DownloadManager.COLUMN_ID)
                    val statusCol = col(DownloadManager.COLUMN_STATUS)
                    val titleCol = col(DownloadManager.COLUMN_TITLE)
                    val sizeCol = col(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val doneCol = col(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val timeCol = col(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)
                    val mimeCol = col(DownloadManager.COLUMN_MEDIA_TYPE)
                    val uriCol = col(DownloadManager.COLUMN_URI)
                    while (q.moveToNext()) {
                        if (idCol < 0 || statusCol < 0) continue
                        val id = q.getLong(idCol)
                        val status = q.getInt(statusCol)
                        list += Item(
                            id,
                            if (titleCol >= 0) q.getString(titleCol) ?: "Download" else "Download",
                            if (sizeCol >= 0) q.getLong(sizeCol) else 0L,
                            if (doneCol >= 0) q.getLong(doneCol) else 0L,
                            status,
                            if (timeCol >= 0) q.getLong(timeCol) else 0L,
                            if (mimeCol >= 0) q.getString(mimeCol) ?: "*/*" else "*/*",
                            if (status == DownloadManager.STATUS_SUCCESSFUL) dm.getUriForDownloadedFile(id) else null,
                            if (uriCol >= 0) q.getString(uriCol) else null,
                        )
                    }
                }
            }
            // fast-engine downloads (running, paused, failed, just finished) sit with the rest
            app.ember.browser.FastDownloads.init(this)
            for (j in synchronized(app.ember.browser.FastDownloads.jobs) { app.ember.browser.FastDownloads.jobs.toList() }) {
                val st = when (j.state) {
                    app.ember.browser.FastDownloads.State.RUNNING, app.ember.browser.FastDownloads.State.QUEUED -> DownloadManager.STATUS_RUNNING
                    app.ember.browser.FastDownloads.State.PAUSED -> DownloadManager.STATUS_PAUSED
                    app.ember.browser.FastDownloads.State.FAILED -> DownloadManager.STATUS_FAILED
                    app.ember.browser.FastDownloads.State.DONE -> DownloadManager.STATUS_SUCCESSFUL
                }
                list += Item(j.id, j.name, j.total, j.done.get(), st, j.created, j.mime, j.uri, fast = true)
            }
            list.sortByDescending { it.time }
            main.post {
                if (g != loadGen || act.isFinishing || act.isDestroyed) return@post
                items.clear(); items.addAll(list)
                adapter.notifyDataSetChanged()
                empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                main.removeCallbacks(tick)
                if (items.any { it.running }) main.postDelayed(tick, 500)
            }
        }
    }

    // ------------------------------------------------------------------ the card

    private inner class Cell(ctx: android.content.Context) : FrameLayout(ctx) {
        val pic = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        val scrim = View(ctx).apply {
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xB3000000.toInt()))
            visibility = View.GONE
        }
        val fill = FillView(ctx)
        val type = Kit.text(ctx, "", 30f, android.graphics.Color.WHITE, Kit.FUNKY).apply { letterSpacing = -0.01f }
        val name = Kit.text(ctx, "", 13f, android.graphics.Color.WHITE, Kit.MEDIUM, lines = 2).apply { ellipsize = TextUtils.TruncateAt.MIDDLE; maxLines = 2 }
        val meta = Kit.text(ctx, "", 11.5f, 0xCCFFFFFF.toInt())
        var forId = -1L
        init {
            clipRound(dp(Kit.R_CARD))
            pic.clipRound(dp(Kit.R_CARD))
            fill.radius = dp(Kit.R_CARD)
            addView(pic, LayoutParams(-1, -1))
            addView(scrim, LayoutParams(-1, -1))
            addView(fill, LayoutParams(-1, -1))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dpi(16f), dpi(16f), dpi(16f), dpi(16f))
                addView(type)
                addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))
                addView(name)
                addView(meta, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(4f) })
            }, LayoutParams(-1, -1))
        }
    }

    /** File-type colour, so a shelf of PDFs and images reads at a glance. */
    private fun typeColor(i: Item): Int = when {
        i.mime.startsWith("image/") -> 0xFF3DB8F5.toInt()
        i.mime.startsWith("video/") -> 0xFFF0503F.toInt()
        i.mime.startsWith("audio/") -> 0xFFE9548E.toInt()
        i.mime == "application/pdf" -> 0xFFF5862D.toInt()
        i.mime.contains("android.package") -> 0xFF34B35B.toInt()
        i.mime.contains("zip") || i.mime.contains("compressed") || i.ext in setOf("ZIP", "RAR", "7Z", "TAR", "GZ") -> 0xFFE8A92A.toInt()
        else -> 0xFF8C62F2.toInt()
    }

    private fun cell(cv: Cell?, i: Item, w: Int): View {
        val v = cv ?: Cell(this)
        v.layoutParams = android.widget.AbsListView.LayoutParams(-1, (w * 1.05f).toInt())
        val color = typeColor(i)
        v.background = CardArt(color, i.ext.hashCode(), dp(Kit.R_CARD), cardBase = 0xFF1C1C1E.toInt())
        v.foreground = rounded(0, dp(Kit.R_CARD)).apply { setStroke(dpi(1f), 0x1FFFFFFF) }
        val cachedThumb = if (i.mime.startsWith("image/") && i.uri != null) thumbs.get(i.id) else null
        v.type.text = when {
            i.failed -> "Oops"
            cachedThumb != null -> "" // only a thumb that actually decoded replaces the type text
            else -> i.ext
        }
        v.name.text = i.name
        v.meta.text = when {
            i.failed -> if (i.fast) "Didn't finish · hold to retry" else "Didn't finish · tap to retry"
            i.paused -> "Paused · ${Formatter.formatShortFileSize(this, i.done)} saved"
            i.running -> "${if (i.size > 0) (100 * i.done / i.size) else 0}% · ${Formatter.formatShortFileSize(this, i.done)}"
            i.size > 0 -> "${Formatter.formatShortFileSize(this, i.size)} · ${DateUtils.getRelativeTimeSpanString(i.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}"
            else -> DateUtils.getRelativeTimeSpanString(i.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        }
        // progress: the card fills with light, like the pill
        v.fill.color = 0x26FFFFFF
        v.fill.p = if ((i.running || i.paused) && i.size > 0) i.done.toFloat() / i.size else 0f
        // pictures show themselves
        v.forId = i.id
        if (i.mime.startsWith("image/") && i.uri != null) {
            if (cachedThumb != null) { v.pic.setImageBitmap(cachedThumb); v.pic.visibility = View.VISIBLE; v.scrim.visibility = View.VISIBLE }
            else {
                v.pic.visibility = View.GONE; v.scrim.visibility = View.GONE
                if (i.id !in failedThumbs) {
                    failedThumbs += i.id
                    runIo {
                        val bmp = runCatching {
                            // bounds first, then sample down to ~512px instead of a fixed guess
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            contentResolver.openInputStream(i.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                            var sample = 1
                            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2
                            contentResolver.openInputStream(i.uri)?.use { s ->
                                BitmapFactory.decodeStream(s, null, BitmapFactory.Options().apply { inSampleSize = sample })
                            }
                        }.getOrNull()
                        main.post {
                            if (act.isDestroyed) return@post
                            // a deleted entry must not come back from a late decode
                            if (bmp != null && items.any { it.id == i.id }) { failedThumbs.remove(i.id); thumbs.put(i.id, bmp); adapter.notifyDataSetChanged() }
                        }
                    }
                }
            }
        } else { v.pic.visibility = View.GONE; v.scrim.visibility = View.GONE }
        return v
    }

    // ------------------------------------------------------------------ actions

    private fun open(i: Item) {
        if (i.failed && !i.fast) { retry(i); return } // system downloads retry on tap; fast ones resume from the hold menu
        if (i.uri == null) {
            toast(when {
                i.running -> "Still downloading…"
                i.paused -> "Paused — hold to resume"
                i.failed -> "Didn't finish — hold to retry"
                else -> "File is gone"
            }); return
        }
        // PDFs and Markdown open in OSIRIS itself; everything else goes through openFile
        val isPdf = i.mime.equals("application/pdf", ignoreCase = true) || i.name.endsWith(".pdf", ignoreCase = true)
        if (isPdf) {
            (act as? app.ember.browser.BrowserActivity)?.let {
                it.openPdfUri(i.uri, i.name)
                return
            }
        }
        if (app.ember.browser.Markdown.isMarkdownMime(i.mime) || app.ember.browser.Markdown.isMarkdownName(i.name)) {
            (act as? app.ember.browser.BrowserActivity)?.let {
                it.openMarkdownUri(i.uri, i.name)
                return
            }
        }
        // APK install permission, chooser, grant flags and failure reasons live in one place
        app.ember.browser.Downloads.openFile(act, i.uri, i.name, i.mime) { toast(it) }
    }

    private fun retry(i: Item) {
        val url = i.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (url == null) { toast("Can't retry this download"); return }
        if (android.os.Build.VERSION.SDK_INT < 29 && !app.ember.browser.BrowserActivity.ensureStoragePermission(act)) {
            toast("Allow storage access, then try again"); return
        }
        val clean = app.ember.browser.FileNames.clean(i.name) ?: "download"
        runCatching {
            val r = DownloadManager.Request(Uri.parse(url))
                .setTitle(clean)
                .setMimeType(i.mime.takeIf { it.isNotBlank() && it != "*/*" })
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, clean)
            dm.enqueue(r)
            dm.remove(i.id)
            thumbs.remove(i.id)
            reload()
            toast("Retrying download…")
        }.onFailure { toast("Couldn't retry download") }
    }

    private fun menu(i: Item) {
        val s = Sheet(act, i.name, if (i.size > 0) Formatter.formatShortFileSize(this, i.size) else null)
        if (i.uri != null) {
            s.option("Open", null, R.drawable.ic_external) { open(i) }
            s.option("Share", null, R.drawable.ic_share) {
                runCatching {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(app.ember.browser.Downloads.typeOf(i.name, i.mime))
                        .putExtra(Intent.EXTRA_STREAM, i.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                }
            }
        }
        if (i.fast && i.running) s.option("Pause", null, R.drawable.ic_download) { app.ember.browser.FastDownloads.pause(i.id); reload() }
        if (i.fast && (i.paused || i.failed)) s.option(if (i.failed) "Retry" else "Resume", null, R.drawable.ic_download) {
            app.ember.browser.FastDownloads.resume(this, i.id); reload()
        }
        s.option(if (i.running || i.paused) "Cancel" else "Delete", null, R.drawable.ic_trash) {
            if (i.fast) {
                if (i.running || i.paused) app.ember.browser.FastDownloads.cancel(this, i.id)
                else app.ember.browser.FastDownloads.forget(this, i.id)
            } else dm.remove(i.id)
            thumbs.remove(i.id); reload()
        }
        s.show()
    }

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    private fun dpi(v: Float) = dp(v).toInt()
}
