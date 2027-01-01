package app.ember.browser.ui

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.ember.browser.R
import app.ember.browser.data.Prefs
import java.util.concurrent.Executors

/**
 * Downloads shelf: switchable between 2-column glow cards and compact horizontal rows.
 * Includes live search, multi-select mode (button or long-press), batch share, and
 * danger-red Hold-to-delete right in the bottom bar.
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
    private val allItems = ArrayList<Item>()
    private val items = ArrayList<Item>()
    private val selected = LinkedHashSet<Long>()
    private var selecting = false
    private var listView = false
    private lateinit var grid: GridView
    private lateinit var adapter: BaseAdapter
    private lateinit var emptyTitle: TextView
    private lateinit var emptySub: TextView
    private lateinit var empty: View
    private lateinit var viewToggleIcon: ImageView
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var selectToggleBtn: FrameLayout
    private lateinit var selectBar: LinearLayout
    private lateinit var selectCountLabel: TextView
    private lateinit var shareSelectedBtn: FrameLayout
    private lateinit var deleteHoldBtn: HoldButton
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
        listView = Prefs.downloadsListView

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = c.background() }

        // Header: title on left, Grid / Row toggle button on right
        val top = LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            setPadding(dpi(26f), 0, dpi(16f), dpi(14f))
        }
        top.addView(
            Kit.text(this, "Downloads", 30f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        viewToggleIcon = Kit.icon(this, if (listView) R.drawable.ic_grid else R.drawable.ic_list, c.ink, 20f)
        val viewToggle = FrameLayout(this).apply {
            background = glass(12f)
            elevation = dp(4f)
            contentDescription = if (listView) "Show as grid" else "Show as rows"
            addView(viewToggleIcon, FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
            Kit.pressable(this, 0.92f)
            setOnClickListener {
                Haptics.tap(it)
                listView = !listView
                Prefs.downloadsListView = listView
                viewToggleIcon.setImageResource(if (listView) R.drawable.ic_grid else R.drawable.ic_list)
                contentDescription = if (listView) "Show as grid" else "Show as rows"
                applyLayoutMode()
            }
        }
        top.addView(viewToggle, LinearLayout.LayoutParams(dpi(42f), dpi(42f)).apply { bottomMargin = dpi(2f) })
        root.addView(top, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.17f).toInt()))

        // Grid / List body
        val frame = FrameLayout(this)
        grid = GridView(this).apply {
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = rounded(0, 0f)
            setPadding(dpi(14f), 0, dpi(14f), dpi(12f))
            clipToPadding = false
            isVerticalScrollBarEnabled = false
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int) = items[p]
            override fun getItemId(p: Int) = items[p].id
            override fun getViewTypeCount() = 2
            override fun getItemViewType(p: Int) = if (listView) 1 else 0
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                val item = items[p]
                return if (listView) rowCell(cv as? RowCell, item)
                else gridCell(cv as? GridCell, item, (parent.width - dpi(38f)) / 2)
            }
        }
        grid.adapter = adapter
        grid.setOnItemClickListener { _, v, p, _ ->
            val item = items.getOrNull(p) ?: return@setOnItemClickListener
            if (selecting) {
                toggleSelect(item, v)
            } else {
                v.spring(Spring.SCALE_X, 1f, from = 0.96f)
                v.spring(Spring.SCALE_Y, 1f, from = 0.96f)
                open(item)
            }
        }
        grid.setOnItemLongClickListener { _, v, p, _ ->
            val item = items.getOrNull(p) ?: return@setOnItemLongClickListener false
            Haptics.long(v)
            if (!selecting && item.fast && (item.running || item.paused || item.failed)) {
                menu(item)
            } else if (!selecting) {
                enterSelectMode(item.id)
            } else {
                toggleSelect(item, v)
            }
            true
        }
        applyLayoutMode()
        frame.addView(grid)

        emptyTitle = Kit.text(this, "Nothing yet", 24f, c.ink, Kit.FUNKY).apply { gravity = Gravity.CENTER }
        emptySub = Kit.text(this, "Files you download land here.", 14f, c.soft).apply { gravity = Gravity.CENTER }
        empty = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE
            addView(emptyTitle)
            addView(emptySub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(8f) })
        }
        frame.addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { bottomMargin = dpi(72f) })
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))

        // Bottom bar: matches ListScreen's 16dp rounded-rectangle search bar + action button
        val bottomWrap = FrameLayout(this).apply {
            clipToPadding = false
            setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(12f))
        }
        searchBar = buildSearchBar()
        selectBar = buildSelectBar()
        bottomWrap.addView(searchBar, FrameLayout.LayoutParams(-1, dpi(56f)))
        bottomWrap.addView(selectBar, FrameLayout.LayoutParams(-1, dpi(56f)))
        root.addView(bottomWrap)

        setContentView(root)
        root.setPadding(0, 0, 0, dpi(Screen.PILL_ROOM))
    }

    private fun buildSearchBar(): LinearLayout {
        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glass(16f)
            elevation = dp(8f)
            setPadding(dpi(18f), 0, dpi(10f), 0)
        }
        field.addView(Kit.icon(this, R.drawable.ic_search, c.soft, 20f))
        val clearSearch = Kit.icon(this, R.drawable.ic_close, c.soft, 18f).apply {
            contentDescription = "Clear search"
            visibility = View.GONE
            setPadding(dpi(6f), dpi(6f), dpi(6f), dpi(6f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); searchInput.setText("") }
        }
        searchInput = Kit.editText(this, "Search downloads", sp = 15.5f, color = c.ink, hintColor = c.soft).apply {
            background = null
            setPadding(dpi(10f), 0, dpi(4f), 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH) {
                    getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
                    v.clearFocus()
                    applyFilter()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    clearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    applyFilter()
                }
            })
        }
        field.addView(searchInput, LinearLayout.LayoutParams(0, -1, 1f))
        field.addView(clearSearch, LinearLayout.LayoutParams(dpi(38f), dpi(38f)))

        selectToggleBtn = FrameLayout(this).apply {
            background = glass(16f)
            elevation = dp(8f)
            contentDescription = "Select multiple files"
            addView(Kit.icon(this@DownloadsScreen, R.drawable.ic_check_square, c.ink, 21f), FrameLayout.LayoutParams(dpi(21f), dpi(21f), Gravity.CENTER))
            Kit.pressable(this, 0.94f)
            setOnClickListener {
                Haptics.tap(it)
                if (items.isNotEmpty()) enterSelectMode(null)
            }
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipToPadding = false
            addView(field, LinearLayout.LayoutParams(0, dpi(56f), 1f))
            addView(selectToggleBtn, LinearLayout.LayoutParams(dpi(56f), dpi(56f)).apply { marginStart = dpi(10f) })
        }
    }

    private fun buildSelectBar(): LinearLayout {
        val cancelBtn = FrameLayout(this).apply {
            background = glass(16f)
            elevation = dp(8f)
            contentDescription = "Cancel selection"
            addView(Kit.icon(this@DownloadsScreen, R.drawable.ic_close, c.ink, 20f), FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
            Kit.pressable(this, 0.92f)
            setOnClickListener { Haptics.tap(it); exitSelectMode() }
        }
        selectCountLabel = Kit.text(this, "0 selected", 14.5f, c.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = glass(16f)
            elevation = dp(8f)
            setPadding(dpi(12f), 0, dpi(12f), 0)
            Kit.pressable(this, 0.96f)
            setOnClickListener {
                Haptics.tap(it)
                if (items.isEmpty()) return@setOnClickListener
                if (selected.size >= items.size) selected.clear()
                else items.forEach { selected += it.id }
                updateSelectionUi()
                adapter.notifyDataSetChanged()
            }
        }
        shareSelectedBtn = FrameLayout(this).apply {
            background = glass(16f)
            elevation = dp(8f)
            contentDescription = "Share selected"
            addView(Kit.icon(this@DownloadsScreen, R.drawable.ic_share, c.ink, 19f), FrameLayout.LayoutParams(dpi(19f), dpi(19f), Gravity.CENTER))
            Kit.pressable(this, 0.92f)
            setOnClickListener { Haptics.tap(it); shareSelected() }
        }
        deleteHoldBtn = HoldButton(
            ctx = this,
            label = "Delete",
            col = c,
            durationMs = 800L,
            iconRes = R.drawable.ic_trash,
            opaqueBg = true,
            cornerRadiusPx = dp(16f),
        ) {
            deleteSelected()
        }.apply {
            elevation = dp(8f)
            contentDescription = "Hold to delete selected downloads"
        }
        return LinearLayout(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER_VERTICAL
            clipToPadding = false
            addView(cancelBtn, LinearLayout.LayoutParams(dpi(50f), dpi(56f)))
            addView(selectCountLabel, LinearLayout.LayoutParams(0, dpi(56f), 1f).apply { marginStart = dpi(8f) })
            addView(shareSelectedBtn, LinearLayout.LayoutParams(dpi(50f), dpi(56f)).apply { marginStart = dpi(8f) })
            addView(deleteHoldBtn, LinearLayout.LayoutParams(dpi(114f), dpi(56f)).apply { marginStart = dpi(8f) })
        }
    }

    private fun glass(radiusDp: Float) = Glass(dp(1f), rim = false, border = if (c.dark) 0x1FFFFFFF else 0x14000000).apply {
        setColor(if (c.dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt())
        cornerRadius = dp(radiusDp)
    }

    private fun applyLayoutMode() {
        if (listView) {
            grid.numColumns = 1
            grid.horizontalSpacing = 0
            grid.verticalSpacing = dpi(8f)
        } else {
            grid.numColumns = 2
            grid.horizontalSpacing = dpi(10f)
            grid.verticalSpacing = dpi(10f)
        }
        grid.adapter = adapter
        adapter.notifyDataSetChanged()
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
            // App-written blob and fallback files do not have DownloadManager rows.
            if (android.os.Build.VERSION.SDK_INT >= 29) runCatching {
                val store = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val columns = arrayOf("_id", "_display_name", "_size", "date_added", "mime_type")
                val systemFiles = list.filter { it.status == DownloadManager.STATUS_SUCCESSFUL }
                    .flatMap { listOf(it.name to it.size, it.name to it.done) }.toSet()
                contentResolver.query(store, columns, "owner_package_name = ? AND is_pending = 0", arrayOf(packageName), null)?.use { rows ->
                    while (rows.moveToNext()) {
                        val id = rows.getLong(0); val name = rows.getString(1) ?: continue; val size = rows.getLong(2)
                        if ((name to size) in systemFiles) continue
                        list += Item(-id, name, size, size, DownloadManager.STATUS_SUCCESSFUL, rows.getLong(3) * 1000,
                            rows.getString(4) ?: "*/*", android.content.ContentUris.withAppendedId(store, id), null)
                    }
                }
            }
            list.sortByDescending { it.time }
            main.post {
                if (g != loadGen || act.isFinishing || act.isDestroyed) return@post
                allItems.clear(); allItems.addAll(list)
                val liveIds = allItems.mapTo(HashSet()) { it.id }
                selected.retainAll(liveIds)
                applyFilter()
                main.removeCallbacks(tick)
                if (allItems.any { it.running }) main.postDelayed(tick, 500)
            }
        }
    }

    private fun applyFilter() {
        val q = searchInput.text?.toString()?.trim().orEmpty()
        items.clear()
        if (q.isEmpty()) {
            items.addAll(allItems)
        } else {
            val lq = q.lowercase()
            allItems.filterTo(items) {
                it.name.lowercase().contains(lq) || it.ext.lowercase().contains(lq) || it.mime.lowercase().contains(lq)
            }
        }
        adapter.notifyDataSetChanged()
        emptyTitle.text = if (q.isEmpty()) "Nothing yet" else "No matches"
        emptySub.text = if (q.isEmpty()) "Files you download land here." else "Nothing matches \"$q\"."
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val hasItems = items.isNotEmpty()
        selectToggleBtn.isEnabled = hasItems
        selectToggleBtn.alpha = if (hasItems) 1f else 0.42f
        if (selecting) {
            if (items.isEmpty() && allItems.isEmpty()) exitSelectMode()
            else updateSelectionUi()
        }
    }

    // ------------------------------------------------------------------ multi-select

    private fun enterSelectMode(firstId: Long?) {
        selecting = true
        selected.clear()
        if (firstId != null) selected += firstId
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
        deleteHoldBtn.reset()
        searchBar.visibility = View.GONE
        selectBar.visibility = View.VISIBLE
        selectBar.alpha = 0f
        selectBar.translationY = dp(12f)
        selectBar.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(Kit.EASE).start()
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    /** Cancel multi-select mode on Back press; returns true if handled. */
    fun cancelSelectIfActive(): Boolean {
        if (!selecting) return false
        exitSelectMode()
        return true
    }

    private fun exitSelectMode() {
        selecting = false
        selected.clear()
        deleteHoldBtn.reset()
        selectBar.animate().cancel()
        selectBar.visibility = View.GONE
        searchBar.visibility = View.VISIBLE
        searchBar.alpha = 0f
        searchBar.animate().alpha(1f).setDuration(160).setInterpolator(Kit.EASE).start()
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelect(item: Item, v: View) {
        Haptics.tick(v)
        if (!selected.add(item.id)) selected.remove(item.id)
        v.spring(Spring.SCALE_X, 1f, 520f, 0.65f, from = 0.96f)
        v.spring(Spring.SCALE_Y, 1f, 520f, 0.65f, from = 0.96f)
        updateSelectionUi()
        adapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        val count = selected.size
        val allSelected = items.isNotEmpty() && count >= items.size
        selectCountLabel.text = when {
            count == 0 -> "Select all"
            allSelected -> "$count · Clear all"
            else -> "$count · All"
        }
        val canShare = allItems.any { it.id in selected && it.uri != null }
        shareSelectedBtn.isEnabled = canShare
        shareSelectedBtn.alpha = if (canShare) 1f else 0.38f
        deleteHoldBtn.isEnabled = count > 0
        deleteHoldBtn.alpha = if (count > 0) 1f else 0.40f
    }

    private fun shareSelected() {
        val uris = ArrayList<Uri>()
        var singleMime = "*/*"
        for (it in allItems) {
            if (it.id in selected && it.uri != null) {
                uris += it.uri
                singleMime = app.ember.browser.Downloads.typeOf(it.name, it.mime)
            }
        }
        if (uris.isEmpty()) return
        runCatching {
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).setType(singleMime)
                    .putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, null))
        }
    }

    private fun deleteSelected() {
        val ids = selected.toLongArray()
        if (ids.isEmpty()) { exitSelectMode(); return }
        val picked = allItems.filter { it.id in selected }
        // system rows (id >= 0, not fast) go through DownloadManager, app-written
        // MediaStore files (id < 0) through the resolver, fast jobs through the engine
        val system = picked.filter { !it.fast && it.id >= 0 }.map { it.id }.toLongArray()
        var n = if (system.isEmpty()) 0 else runCatching { dm.remove(*system) }.getOrDefault(0)
        for (i in picked) when {
            i.fast -> {
                if (i.running || i.paused) app.ember.browser.FastDownloads.cancel(this, i.id)
                else app.ember.browser.FastDownloads.forget(this, i.id)
                n++
            }
            i.id < 0 -> i.uri?.let { uri -> n += runCatching { contentResolver.delete(uri, null, null) }.getOrDefault(0) }
        }
        ids.forEach { thumbs.remove(it); failedThumbs.remove(it) }
        exitSelectMode()
        toast(if (n == 1) "Deleted 1 file" else "Deleted $n files")
        reload()
    }

    // ------------------------------------------------------------------ shared helpers

    private fun typeColor(i: Item): Int = when {
        i.mime.startsWith("image/") -> 0xFF3DB8F5.toInt()
        i.mime.startsWith("video/") -> 0xFFF0503F.toInt()
        i.mime.startsWith("audio/") -> 0xFFE9548E.toInt()
        i.mime == "application/pdf" -> 0xFFF5862D.toInt()
        i.mime.contains("android.package") -> 0xFF34B35B.toInt()
        i.mime.contains("zip") || i.mime.contains("compressed") || i.ext in setOf("ZIP", "RAR", "7Z", "TAR", "GZ") -> 0xFFE8A92A.toInt()
        else -> 0xFF8C62F2.toInt()
    }

    private fun metaText(i: Item): CharSequence = when {
        i.failed -> if (i.fast) "Didn't finish · hold to retry" else "Didn't finish · tap to retry"
        i.paused -> "Paused · ${Formatter.formatShortFileSize(this, i.done)} saved"
        i.running -> "${if (i.size > 0) (100 * i.done / i.size) else 0}% · ${Formatter.formatShortFileSize(this, i.done)}"
        i.size > 0 -> "${Formatter.formatShortFileSize(this, i.size)} · ${DateUtils.getRelativeTimeSpanString(i.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}"
        else -> DateUtils.getRelativeTimeSpanString(i.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    }

    private fun bindThumb(i: Item, pic: ImageView, scrim: View?) {
        if (i.mime.startsWith("image/") && i.uri != null) {
            val cached = thumbs.get(i.id)
            if (cached != null) {
                pic.setImageBitmap(cached)
                pic.visibility = View.VISIBLE
                scrim?.visibility = View.VISIBLE
            } else {
                pic.visibility = View.GONE
                scrim?.visibility = View.GONE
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
                            if (bmp != null && allItems.any { it.id == i.id }) {
                                failedThumbs.remove(i.id)
                                thumbs.put(i.id, bmp)
                                adapter.notifyDataSetChanged()
                            }
                        }
                    }
                }
            }
        } else {
            pic.visibility = View.GONE
            scrim?.visibility = View.GONE
        }
    }

    private fun makeCheckBadge(): FrameLayout = FrameLayout(this).apply {
        addView(Kit.icon(this@DownloadsScreen, R.drawable.ic_check, Color.WHITE, 14f), FrameLayout.LayoutParams(dpi(14f), dpi(14f), Gravity.CENTER))
    }

    private fun styleCheckBadge(badge: FrameLayout, visible: Boolean, checked: Boolean, onDark: Boolean) {
        badge.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        val icon = badge.getChildAt(0) as ImageView
        if (checked) {
            val fill = if (onDark) Color.WHITE else c.ink
            val tick = if (onDark) 0xFF111113.toInt() else c.card
            badge.background = rounded(fill, dp(13f))
            icon.imageTintList = android.content.res.ColorStateList.valueOf(tick)
            icon.visibility = View.VISIBLE
        } else {
            val stroke = if (onDark) 0xB3FFFFFF.toInt() else (c.soft and 0x00FFFFFF) or 0x99000000.toInt()
            val bg = if (onDark) 0x55000000 else Color.TRANSPARENT
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bg)
                setStroke(dpi(1.8f), stroke)
            }
            icon.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------ Grid card

    private inner class GridCell(ctx: android.content.Context) : FrameLayout(ctx) {
        val pic = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        val scrim = View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xB3000000.toInt()))
            visibility = View.GONE
        }
        val fill = FillView(ctx)
        val type = Kit.text(ctx, "", 30f, Color.WHITE, Kit.FUNKY).apply { letterSpacing = -0.01f }
        val name = Kit.text(ctx, "", 13f, Color.WHITE, Kit.MEDIUM, lines = 2).apply { ellipsize = TextUtils.TruncateAt.MIDDLE; maxLines = 2 }
        val meta = Kit.text(ctx, "", 11.5f, 0xCCFFFFFF.toInt())
        val check = makeCheckBadge()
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
            addView(check, LayoutParams(dpi(24f), dpi(24f), Gravity.TOP or Gravity.END).apply {
                topMargin = dpi(12f); marginEnd = dpi(12f)
            })
        }
    }

    private fun gridCell(cv: GridCell?, i: Item, w: Int): View {
        val v = cv ?: GridCell(this)
        v.layoutParams = AbsListView.LayoutParams(-1, (w * 1.05f).toInt())
        val isSel = selecting && i.id in selected
        val color = typeColor(i)
        v.background = CardArt(color, i.ext.hashCode(), dp(Kit.R_CARD), cardBase = 0xFF1C1C1E.toInt())
        v.foreground = rounded(if (isSel) 0x22FFFFFF else 0, dp(Kit.R_CARD)).apply {
            setStroke(dpi(if (isSel) 2.2f else 1f), if (isSel) Color.WHITE else 0x1FFFFFFF)
        }
        val cachedThumb = if (i.mime.startsWith("image/") && i.uri != null) thumbs.get(i.id) else null
        v.type.text = when {
            i.failed -> "Oops"
            cachedThumb != null -> "" // only a thumb that actually decoded replaces the type text
            else -> i.ext
        }
        v.name.text = i.name
        v.meta.text = metaText(i)
        v.fill.color = 0x26FFFFFF
        v.fill.p = if ((i.running || i.paused) && i.size > 0) i.done.toFloat() / i.size else 0f
        v.forId = i.id
        bindThumb(i, v.pic, v.scrim)
        styleCheckBadge(v.check, selecting, isSel, onDark = true)
        return v
    }

    // ------------------------------------------------------------------ Row card

    private inner class RowCell(ctx: android.content.Context) : FrameLayout(ctx) {
        val fill = FillView(ctx)
        val thumbFrame = FrameLayout(ctx).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, o: Outline) = o.setRoundRect(0, 0, view.width, view.height, dp(13f))
            }
        }
        val pic = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        val extLabel = Kit.text(ctx, "", 10.5f, Color.WHITE, Kit.FUNKY).apply { gravity = Gravity.CENTER }
        val name = Kit.text(ctx, "", 14.5f, c.ink, Kit.MEDIUM, lines = 1).apply { ellipsize = TextUtils.TruncateAt.MIDDLE }
        val meta = Kit.text(ctx, "", 12f, c.soft)
        val check = makeCheckBadge()
        var forId = -1L

        init {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, o: Outline) = o.setRoundRect(0, 0, view.width, view.height, dp(16f))
            }
            addView(fill, LayoutParams(-1, -1))
            thumbFrame.addView(extLabel, LayoutParams(-1, -1))
            thumbFrame.addView(pic, LayoutParams(-1, -1))
            val content = LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpi(12f), dpi(10f), dpi(14f), dpi(10f))
                addView(thumbFrame, LinearLayout.LayoutParams(dpi(50f), dpi(50f)))
                val txt = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dpi(14f), 0, dpi(10f), 0)
                    addView(name)
                    addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(3f) })
                }
                addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
                addView(check, LinearLayout.LayoutParams(dpi(24f), dpi(24f)))
            }
            addView(content, LayoutParams(-1, -1))
        }
    }

    private fun rowCell(cv: RowCell?, i: Item): View {
        val v = cv ?: RowCell(this)
        v.layoutParams = AbsListView.LayoutParams(-1, dpi(70f))
        val isSel = selecting && i.id in selected
        val color = typeColor(i)
        v.background = rounded(c.card, dp(16f))
        v.foreground = rounded(if (isSel) (if (c.dark) 0x1AFFFFFF else 0x10000000) else 0, dp(16f)).apply {
            setStroke(dpi(if (isSel) 1.8f else 1f), if (isSel) c.ink else c.line)
        }
        v.thumbFrame.background = CardArt(color, i.ext.hashCode(), dp(13f), cardBase = 0xFF1C1C1E.toInt())
        v.extLabel.text = if (i.failed) "!" else i.ext
        v.name.text = i.name
        v.meta.text = metaText(i)
        v.fill.color = if (c.dark) 0x1AFFFFFF else 0x12000000
        v.fill.p = if ((i.running || i.paused) && i.size > 0) i.done.toFloat() / i.size else 0f
        v.forId = i.id
        bindThumb(i, v.pic, null)
        styleCheckBadge(v.check, selecting, isSel, onDark = c.dark)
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
        // PDFs and Markdown open in ORION itself; everything else goes through openFile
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
        val mimeMap = android.webkit.MimeTypeMap.getSingleton()
        val viewMime = if (i.mime == "*/*" || app.ember.browser.FileNames.isGenericMime(i.mime)) {
            app.ember.browser.FileNames.storageMimeFor(
                i.name,
                i.mime,
                androidMimeForExt = { mimeMap.getMimeTypeFromExtension(it) },
                androidExtForMime = { mimeMap.getExtensionFromMimeType(it) },
            )
        } else i.mime
        // APK install permission, chooser, grant flags and failure reasons live in one place
        app.ember.browser.Downloads.openFile(act, i.uri, i.name, viewMime) { toast(it) }
    }

    private fun retry(i: Item) {
        val url = i.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (url == null) { toast("Can't retry this download"); return }
        if (android.os.Build.VERSION.SDK_INT < 29 && !app.ember.browser.BrowserActivity.ensureStoragePermission(act)) {
            toast("Allow storage access, then try again"); return
        }
        val clean = app.ember.browser.FileNames.clean(i.name) ?: "download"
        val mimeMap = android.webkit.MimeTypeMap.getSingleton()
        val resolvedMime = app.ember.browser.FileNames.storageMimeFor(
            clean,
            i.mime.takeIf { it.isNotBlank() && it != "*/*" },
            androidMimeForExt = { mimeMap.getMimeTypeFromExtension(it) },
            androidExtForMime = { mimeMap.getExtensionFromMimeType(it) },
        )
        runCatching {
            val r = DownloadManager.Request(Uri.parse(url))
                .setTitle(clean)
                .setMimeType(resolvedMime)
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
