package app.ember.browser.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import app.ember.browser.R
import app.ember.browser.data.Db
import app.ember.browser.data.Entry

/**
 * Bookmarks or history, in the same One UI style as Settings: big title, a rounded search field,
 * rows with the site's colour tile. Returns the chosen URL as extra "url".
 */
class ListScreen(act: Activity, host: ScreenHost, private val startMode: String) : Screen(act, host) {
    private companion object {
        const val REQ_EXPORT = 1
        const val REQ_IMPORT = 2
        /** History tree: column spacing (dp) and how deep branches indent before they stop moving in. */
        const val COL = 18f
        const val MAX_DEPTH = 5
    }

    private lateinit var mode: String
    private val items = ArrayList<Entry>()
    private lateinit var adapter: BaseAdapter
    private lateinit var search: EditText
    private lateinit var empty: TextView
    private var clearAllBtn: HoldButton? = null
    private lateinit var c: Kit.Colors
    private val fieldWrap = FrameLayout(act)
    private val moreWrap = FrameLayout(act)
    private var selectedSpaceId: String? = null
    private lateinit var spaceBar: android.widget.HorizontalScrollView
    private lateinit var spaceChipRow: LinearLayout
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var loadGen = 0
    private val historyPageSize = 500
    private var historyHasMore = false
    private var historyLoadingMore = false

    override fun onShow() {
        if (mode != "bookmarks") {
            rebuildSpaceChips()
            reload()
        }
    }

    override fun onDestroy() { loadGen++; main.removeCallbacksAndMessages(null); io.shutdownNow() }

    override fun create() {
        c = Kit.Colors(this)
        mode = startMode
        val isBm = mode == "bookmarks"

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = c.background() }
        // Only the title stays up top; everything you touch lives at the bottom (One UI 9.5 moved
        // search into the floating bar for one-handed use).
        val top = LinearLayout(this).apply { gravity = Gravity.BOTTOM; setPadding(dpi(26f), 0, dpi(14f), dpi(14f)) }
        top.addView(Kit.text(this, if (isBm) "Bookmarks" else "History", 30f, c.ink, Kit.FUNKY).apply { Kit.skyText(this) }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.17f).toInt()))

        spaceChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(18f), 0, dpi(18f), dpi(8f))
        }
        spaceBar = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            addView(spaceChipRow)
        }
        root.addView(spaceBar, LinearLayout.LayoutParams(-1, -2))
        if (!isBm) rebuildSpaceChips()

        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(18f), 0, dpi(12f), 0)
        }
        fieldWrap.apply {
            background = barBg(); elevation = dp(8f); clipRound(dp(16f))
            addView(field, FrameLayout.LayoutParams(-1, -1))
        }
        field.addView(Kit.icon(this, R.drawable.ic_search, c.soft, 20f))
        search = Kit.editText(this, if (isBm) "Search bookmarks" else "Search history", sp = 15.5f, color = c.ink, hintColor = c.soft).apply {
            background = null; setPadding(dpi(10f), 0, 0, 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            val clearBtn = Kit.icon(this@ListScreen, R.drawable.ic_close, c.soft, 18f).apply {
                contentDescription = "Clear search"
                visibility = View.GONE
                setPadding(dpi(6f), dpi(6f), dpi(6f), dpi(6f))
                Kit.pressable(this)
                setOnClickListener { Haptics.tap(it); setText(""); reload() }
            }
            field.addView(clearBtn, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
            setOnEditorActionListener { v, id, _ ->
                if (id == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        ?.hideSoftInputFromWindow(v.windowToken, 0)
                    v.clearFocus(); reload(); true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    clearBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    reload()
                }
            })
        }
        field.addView(search, 1, LinearLayout.LayoutParams(0, -1, 1f))
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; clipToPadding = false; setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(12f))
            addView(fieldWrap, LinearLayout.LayoutParams(0, dpi(56f), 1f))
            if (isBm) {
                val more = FrameLayout(this@ListScreen).apply {
                    contentDescription = "More"
                    addView(Kit.icon(this@ListScreen, R.drawable.ic_more, c.ink, 22f), FrameLayout.LayoutParams(dpi(22f), dpi(22f), Gravity.CENTER))
                    Kit.pressable(this)
                    setOnClickListener { Haptics.tap(it); moreMenu() }
                }
                moreWrap.apply {
                    background = barBg(); elevation = dp(8f); clipRound(dp(16f))
                    addView(more, FrameLayout.LayoutParams(-1, -1))
                }
                addView(moreWrap, LinearLayout.LayoutParams(dpi(56f), dpi(56f)).apply { marginStart = dpi(10f) })
            } else {
                val clearBtn = HoldButton(
                    ctx = this@ListScreen,
                    label = "Clear",
                    col = c,
                    durationMs = 800L,
                    iconRes = R.drawable.ic_trash,
                    opaqueBg = true,
                    cornerRadiusPx = dp(16f),
                ) {
                    if (io.isShutdown) return@HoldButton
                    val qNow = search.text.toString()
                    val spNow = selectedSpaceId
                    val scope = historyClearScope(qNow, spNow)
                    io.execute {
                        val n = Db.clearHistoryFiltered(qNow, spNow)
                        main.post {
                            if (act.isFinishing || act.isDestroyed) return@post
                            clearAllBtn?.reset()
                            toast(if (qNow.isBlank() && spNow == null) "History cleared" else "Cleared $n from $scope")
                            reload()
                        }
                    }
                }.apply {
                    elevation = dp(8f)
                    contentDescription = "Hold to clear all history"
                }
                clearAllBtn = clearBtn
                addView(clearBtn, LinearLayout.LayoutParams(dpi(108f), dpi(56f)).apply { marginStart = dpi(10f) })
            }
        }

        val listFrame = FrameLayout(this)
        val list = ListView(this).apply {
            divider = null; selector = rounded(0, 0f); isVerticalScrollBarEnabled = false; clipToPadding = false
            setPadding(dpi(8f), 0, dpi(8f), dpi(8f)); isStackFromBottom = false
        }
        adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(p: Int) = rows[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(p: Int) = if (rows[p] is Row.Day) 0 else 1
            override fun isEnabled(p: Int) = rows[p] is Row.Visit
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View = when (val r = rows[p]) {
                is Row.Day -> dayView(cv, r)
                is Row.Visit -> visitView(cv, r, isBm)
            }
        }
        list.adapter = adapter
        if (!isBm) {
            list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: android.widget.AbsListView, scrollState: Int) {}
                override fun onScroll(view: android.widget.AbsListView, first: Int, visible: Int, total: Int) {
                    if (historyHasMore && !historyLoadingMore && total > 0 && first + visible >= total - 30) {
                        loadMoreHistory()
                    }
                }
            })
        }
        list.setOnItemClickListener { _, _, p, _ ->
            val e = (rows[p] as? Row.Visit)?.e ?: return@setOnItemClickListener
            openUrl(e.url)
        }
        list.setOnItemLongClickListener { _, v, p, _ ->
            val e = (rows[p] as? Row.Visit)?.e ?: return@setOnItemLongClickListener false
            Haptics.long(v); itemMenu(e); true
        }
        listFrame.addView(list)
        empty = Kit.text(this, if (isBm) "No bookmarks yet.\nHold the pill and tap Bookmark to save a page." else "Nothing here yet.",
            15f, c.soft, lines = 3).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        listFrame.addView(empty, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { bottomMargin = dpi(80f) })
        root.addView(listFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bar)
        setContentView(root)

        root.setPadding(0, 0, 0, dpi(Screen.PILL_ROOM))
        reload()
    }

    /** One UI 9.5's floating bar: plain official fill + hairline border. */
    private fun barBg(): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(if (c.dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()); cornerRadius = dp(16f)
            setStroke(dp(1f).toInt().coerceAtLeast(1), if (c.dark) 0x1FFFFFFF else 0x14000000)
        }

    private sealed class Row {
        class Day(val label: String, val count: Int) : Row()
        /**
         * [depth] in the tree; [rails] = which ancestor columns keep running through this row;
         * [next] = a sibling follows below; [kids] = branches grow from this page; [first] = top of the trunk.
         */
        class Visit(val e: Entry, val depth: Int = 0, val rails: BooleanArray = BooleanArray(0),
                    val next: Boolean = false, val kids: Boolean = false, val first: Boolean = false) : Row()
    }
    private val rows = ArrayList<Row>()

    private fun dayLabel(d: java.time.LocalDate, today: java.time.LocalDate): String {
        val days = java.time.temporal.ChronoUnit.DAYS.between(d, today)
        val loc = java.util.Locale.getDefault()
        return when {
            days == 0L -> "Today"
            days == 1L -> "Yesterday"
            days in 2L..6L -> d.format(java.time.format.DateTimeFormatter.ofPattern("EEEE", loc))
            d.year == today.year -> d.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", loc))
            else -> d.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM yyyy", loc))
        }
    }

    /** A day: its name big in Unbounded, how many pages on the right. */
    private fun dayView(cv: View?, r: Row.Day): View {
        val v = (cv as? LinearLayout) ?: LinearLayout(this).apply {
            gravity = Gravity.BOTTOM; setPadding(dpi(18f), dpi(22f), dpi(18f), dpi(8f))
            addView(Kit.text(context, "", 21f, c.ink, Kit.FUNKY), LinearLayout.LayoutParams(0, -2, 1f))
            addView(Kit.text(context, "", 12.5f, c.soft, Kit.MEDIUM))
        }
        (v.getChildAt(0) as TextView).text = r.label
        (v.getChildAt(1) as TextView).text = if (r.count == 1) "1 page" else "${r.count} pages"
        return v
    }

    /**
     * A visit on the day's timeline: time · a line coloured like the sky at that hour (the home
     * clock's palette: gold mornings, blue days, violet nights) with the site's dot · tile · title.
     */
    private fun visitView(cv: View?, r: Row.Visit, isBm: Boolean): View {
        val e = r.e
        val row = (cv as? LinearLayout) ?: LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dpi(62f)
            setPadding(dpi(10f), 0, dpi(12f), 0)
            foreground = rippleRounded(this@ListScreen, c)
            addView(Kit.text(context, "", 11.5f, c.soft, Kit.MEDIUM).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dpi(40f), -2))
            addView(Timeline(context), LinearLayout.LayoutParams(dpi(26f), -1))
            addView(FavView(context, 28f, 7f, 12f, widthDp = 44f))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dpi(12f), 0, 0, 0)
                addView(Kit.text(context, "", 15f, c.ink, Kit.MEDIUM))
                addView(Kit.text(context, "", 12f, c.soft), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(2f) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val host = runCatching { Uri.parse(e.url).host?.removePrefix("www.") }.getOrNull() ?: ""
        val color = Palette.forHost(host)
        val time = row.getChildAt(0) as TextView
        val line = row.getChildAt(1) as Timeline
        time.visibility = if (isBm) View.GONE else View.VISIBLE
        line.visibility = if (isBm) View.GONE else View.VISIBLE
        if (!isBm) {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = e.time }
            time.text = if (System.currentTimeMillis() - e.time < 60_000) "now"
                else java.text.SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(this)) "H:mm" else "h:mm",
                    java.util.Locale.getDefault()).format(java.util.Date(e.time))
            val d = r.depth.coerceAtMost(MAX_DEPTH)
            (line.layoutParams as LinearLayout.LayoutParams).width = dpi(26f + d * COL)
            line.requestLayout()
            line.set(Kit.skyAt(cal.get(java.util.Calendar.HOUR_OF_DAY)), r, c.bg)
        }
        (row.getChildAt(2) as FavView).set(color, host.split('.').let { p -> if (p.size > 2 && p[0].length <= 2) p[1] else p[0] }
            .firstOrNull()?.uppercase() ?: "•", null)
        val texts = row.getChildAt(3) as LinearLayout
        (texts.getChildAt(0) as TextView).text = Kit.cleanTitle(e.title) ?: e.title.ifBlank { host.ifEmpty { e.url } }
        (texts.getChildAt(1) as TextView).text = host
        return row
    }

    /**
     * The day's tree, drawn per row: the trunk (pages you typed or picked) runs down the left in
     * the sky's colour for that hour; a page you clicked into branches off the page it came from
     * with a soft curve, one column further in.
     */
    private class Timeline(ctx: android.content.Context) : View(ctx) {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private val dotP = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val path = android.graphics.Path()
        private var sky = intArrayOf(0, 0); private var r: Row.Visit? = null; private var bg = 0
        private var gradH = 0f; private var gradC0 = 0; private var gradC1 = 0
        private var grad: android.graphics.LinearGradient? = null
        fun set(sky: IntArray, r: Row.Visit, bg: Int) { this.sky = sky; this.r = r; this.bg = bg; invalidate() }

        override fun onDraw(cv: android.graphics.Canvas) {
            val r = r ?: return
            val dn = resources.displayMetrics.density
            val h = height.toFloat(); val y = h / 2
            val d = r.depth.coerceAtMost(MAX_DEPTH)
            fun col(k: Int) = (13f + k * COL) * dn
            p.strokeWidth = 2.5f * dn
            if (grad == null || gradH != h || gradC0 != sky[0] || gradC1 != sky[1]) {
                gradH = h; gradC0 = sky[0]; gradC1 = sky[1]
                grad = android.graphics.LinearGradient(0f, 0f, 0f, h, sky[0], sky[1], android.graphics.Shader.TileMode.CLAMP)
            }
            p.shader = grad
            // ancestors' lines passing through
            for (k in 0 until minOf(d, r.rails.size)) if (r.rails[k] && k < d - 1) cv.drawLine(col(k), 0f, col(k), h, p)
            if (d == 0) {
                cv.drawLine(col(0), if (r.first) y else 0f, col(0), if (r.next) h else y, p)
            } else {
                // the branch: down from the parent's column, curving into this page's dot
                val px = col(d - 1); val x = col(d)
                path.reset(); path.moveTo(px, 0f); path.lineTo(px, y - 10 * dn)
                path.quadTo(px, y, px + 10 * dn, y); path.lineTo(x, y)
                cv.drawPath(path, p)
                // the parent's column keeps going if a sibling (or the parent's own sibling) follows
                val more = r.next || (d - 1 < r.rails.size && r.rails[d - 1])
                if (more) cv.drawLine(px, y - 10 * dn, px, h, p)
            }
            if (r.kids) cv.drawLine(col(d), y, col(d), h, p)
            p.shader = null
            val x = col(d)
            val big = if (d == 0) 1f else 0.8f
            dotP.color = bg; cv.drawCircle(x, y, 6.5f * dn * big, dotP)
            dotP.color = sky[1]; cv.drawCircle(x, y, 5f * dn * big, dotP)
            dotP.color = bg; cv.drawCircle(x, y, 2.4f * dn * big, dotP)
        }
    }

    /** One day's visits as a tree: roots newest first, each page's branches in the order you took them. */
    private fun buildTree(list: List<Entry>, out: MutableList<Row>) {
        val byUrl = list.associateBy { it.url }
        val kids = list.filter { it.parent != null && it.parent != it.url && byUrl.containsKey(it.parent) }
            .groupBy { it.parent!! }.mapValues { (_, v) -> v.sortedBy { it.time } }
        val seen = HashSet<String>()
        val roots = list.filter { it.parent == null || it.parent == it.url || !byUrl.containsKey(it.parent) }
        data class Frame(val e: Entry, val depth: Int, val rails: BooleanArray, val next: Boolean, val first: Boolean)
        val stack = ArrayDeque<Frame>()
        fun drain(initial: List<Frame>) {
            for (i in initial.indices.reversed()) stack.addLast(initial[i])
            while (stack.isNotEmpty()) {
                val f = stack.removeLast()
                if (!seen.add(f.e.url)) continue
                val ch = kids[f.e.url].orEmpty().filter { it.url !in seen }
                out += Row.Visit(f.e, f.depth, f.rails, f.next, ch.isNotEmpty(), f.first)
                val inner = f.rails + f.next
                for (i in ch.indices.reversed()) {
                    stack.addLast(Frame(ch[i], f.depth + 1, inner, i < ch.size - 1, false))
                }
            }
        }
        drain(roots.mapIndexed { i, e -> Frame(e, 0, BooleanArray(0), i < roots.size - 1, i == 0) })
        // anything caught in a loop (A → B → A) still shows, as its own root
        for (e in list) if (e.url !in seen) drain(listOf(Frame(e, 0, BooleanArray(0), false, false)))
    }

    private fun rebuildSpaceChips() {
        val spaces = app.ember.browser.Spaces.decodeJson(app.ember.browser.data.Prefs.spacesJson)
        if (spaces.size < 2) {
            selectedSpaceId = null
            spaceBar.visibility = View.GONE
            return
        }
        if (selectedSpaceId != null && spaces.none { it.id == selectedSpaceId }) selectedSpaceId = null
        spaceChipRow.removeAllViews()
        spaceBar.visibility = View.VISIBLE
        fun addChip(label: String, id: String?, dotColor: Int?) {
            val active = selectedSpaceId == id
            val chipInk = if (active) (if (c.dark) 0xFF111113.toInt() else android.graphics.Color.WHITE) else c.ink
            val chipBg = if (active) (if (c.dark) 0xFFF2F2F7.toInt() else 0xFF111113.toInt()) else (if (c.dark) 0x22FFFFFF else 0x10000000)
            val chip = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
                background = rounded(chipBg, dp(16f))
                if (dotColor != null) {
                    addView(View(context).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(dotColor)
                        }
                    }, LinearLayout.LayoutParams(dpi(8f), dpi(8f)).apply { marginEnd = dpi(6f) })
                }
                addView(Kit.text(context, label, 12.5f, chipInk, if (active) Kit.FUNKY else Kit.MEDIUM))
                Kit.pressable(this)
                setOnClickListener {
                    Haptics.tap(it)
                    if (selectedSpaceId == id) return@setOnClickListener
                    selectedSpaceId = id
                    rebuildSpaceChips()
                    reload()
                }
            }
            spaceChipRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                if (spaceChipRow.childCount > 0) marginStart = dpi(6f)
            })
        }
        addChip("All", null, null)
        spaces.forEach { addChip(it.name, it.id, it.color) }
    }

    private fun buildHistoryRows(list: List<Entry>): ArrayList<Row> {
        val built = ArrayList<Row>()
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        list.groupBy { java.time.Instant.ofEpochMilli(it.time).atZone(zone).toLocalDate() }
            .forEach { (date, dayItems) ->
                built += Row.Day(dayLabel(date, today), dayItems.size)
                buildTree(dayItems, built)
            }
        return built
    }

    private fun loadMoreHistory() {
        if (mode == "bookmarks" || !historyHasMore || historyLoadingMore || io.isShutdown) return
        historyLoadingMore = true
        val q = search.text.toString()
        val spFilter = selectedSpaceId
        val offset = items.size
        val baseSnapshot = ArrayList(items)
        val g = loadGen
        try {
            io.execute {
                val extra = Db.history(q, limit = historyPageSize, spaceId = spFilter, offset = offset)
                val merged = ArrayList<Entry>(baseSnapshot.size + extra.size)
                merged.addAll(baseSnapshot)
                merged.addAll(extra)
                val built = buildHistoryRows(merged)
                main.post {
                    historyLoadingMore = false
                    if (g != loadGen || act.isFinishing || act.isDestroyed) return@post
                    historyHasMore = extra.size >= historyPageSize
                    if (extra.isNotEmpty()) {
                        items.addAll(extra)
                        rows.clear(); rows.addAll(built)
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            historyLoadingMore = false
        }
    }

    private fun reload() {
        val q = search.text.toString()
        val m = mode
        val spFilter = if (m == "bookmarks") null else selectedSpaceId
        val g = ++loadGen
        historyLoadingMore = false
        if (io.isShutdown) return
        try {
            io.execute {
                val loaded = if (m == "bookmarks") Db.bookmarks(q) else Db.history(q, limit = historyPageSize, spaceId = spFilter, offset = 0)
                val built = if (m == "bookmarks") ArrayList<Row>().apply { loaded.forEach { this += Row.Visit(it) } } else buildHistoryRows(loaded)
                main.post {
                    if (g != loadGen || act.isFinishing || act.isDestroyed) return@post
                    historyHasMore = m != "bookmarks" && loaded.size >= historyPageSize
                    items.clear(); items.addAll(loaded)
                    rows.clear(); rows.addAll(built)
                    adapter.notifyDataSetChanged()
                    empty.text = when {
                        q.isNotBlank() -> "No matches for \"$q\""
                        m == "bookmarks" -> "No bookmarks yet.\nHold the pill and tap Bookmark to save a page."
                        else -> "Nothing here yet."
                    }
                    empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                    clearAllBtn?.let { btn ->
                        val hasAny = items.isNotEmpty()
                        val filtered = q.isNotBlank() || spFilter != null
                        btn.setLabel(if (filtered) "Filtered" else "Clear")
                        btn.contentDescription = "Hold to clear ${historyClearScope(q, spFilter)}"
                        btn.isEnabled = hasAny
                        btn.alpha = if (hasAny) 1f else 0.42f
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun itemMenu(e: Entry) {
        val s = Sheet(act, e.title.ifBlank { e.url }, e.url)
        if (mode == "bookmarks") s.option("Edit", null, R.drawable.ic_bookmark) { edit(e) }
        else s.option("Bookmark", null, R.drawable.ic_star) { Db.addBookmark(e.url, e.title); toast("Bookmarked") }
        s.option("Copy link", null, R.drawable.ic_link) {
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("link", e.url)); toast("Link copied")
        }
        s.option("Delete", null, R.drawable.ic_trash) {
            if (mode == "bookmarks") Db.deleteBookmark(e.id) else Db.deleteHistory(e.id); reload()
        }
        s.show()
    }

    private fun field(text: String, hint: String) = Kit.editText(this, hint, text, 15f, c.ink, c.soft).apply {
        background = rounded(c.raised, dp(18f)); setPadding(dpi(16f), 0, dpi(16f), 0)
    }

    private fun edit(e: Entry) {
        val title = field(e.title, "Name")
        val url = field(e.url, "Address")
        val lp = { LinearLayout.LayoutParams(-1, dpi(52f)).apply { setMargins(dpi(16f), dpi(8f), dpi(16f), 0) } }
        Sheet(act, "Edit bookmark").add(title, lp()).add(url, lp())
            .buttons("Cancel", "Save") {
                val u = url.text.toString().trim()
                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                    toast("Use an http:// or https:// address")
                } else {
                    Db.renameBookmark(e.id, title.text.toString(), u); reload()
                }
            }.show()
    }

    private fun moreMenu() {
        val s = Sheet(act, if (mode == "bookmarks") "Bookmarks" else "History")
        if (mode == "bookmarks") {
            s.option("Export", "Save as an HTML file Chrome and Firefox can import", R.drawable.ic_external) {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/html").putExtra(Intent.EXTRA_TITLE, "orion-bookmarks.html"), REQ_EXPORT)
            }
            s.option("Import", "From an HTML bookmarks file", R.drawable.ic_download) {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/html"), REQ_IMPORT)
            }
        } else {
            val qNow = search.text.toString()
            val spNow = selectedSpaceId
            val scope = historyClearScope(qNow, spNow)
            val filtered = qNow.isNotBlank() || spNow != null
            val title = if (filtered) "Clear $scope?" else "Clear all history?"
            val sub = if (filtered) "Only matching entries shown here will be deleted. This can't be undone." else "This can't be undone."
            s.option(title.removeSuffix("?"), null, R.drawable.ic_trash) {
                Sheet(act, title, sub)
                    .holdButtons("Cancel", "Hold to clear") {
                        Db.clearHistoryFiltered(qNow, spNow); reload()
                    }.show()
            }
        }
        s.show()
    }

    private fun historyClearScope(q: String, spaceId: String?): String {
        val spName = spaceId?.let { id ->
            app.ember.browser.Spaces.decodeJson(app.ember.browser.data.Prefs.spacesJson).firstOrNull { it.id == id }?.name
        }
        return when {
            spName != null && q.isNotBlank() -> "\"$q\" in $spName"
            spName != null -> "$spName history"
            q.isNotBlank() -> "matches for \"$q\""
            else -> "all history"
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (resultCode != Activity.RESULT_OK) return
        // file + database work off the UI thread; only the toast/reload come back to it
        when (requestCode) {
            REQ_EXPORT -> io.execute {
                val res = runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(Db.exportBookmarksHtml().toByteArray()) } }
                main.post {
                    if (act.isFinishing || act.isDestroyed) return@post
                    res.onSuccess { toast("Bookmarks exported") }
                        .onFailure { Toast.makeText(this, "Failed: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
            REQ_IMPORT -> io.execute {
                val res = runCatching {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    contentResolver.openInputStream(uri)!!.use { inp ->
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            total += n; if (total > 10 * 1024 * 1024) error("Bookmark file too large (>10 MB)")
                            out.write(buf, 0, n)
                        }
                    }
                    Db.importBookmarksHtml(out.toString(Charsets.UTF_8.name()))
                }
                main.post {
                    if (act.isFinishing || act.isDestroyed) return@post
                    res.onSuccess { n -> toast("Imported $n bookmarks"); reload() }
                        .onFailure { Toast.makeText(this, "Failed: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun dpi(v: Float) = dp(v).toInt()
}
