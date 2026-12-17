package app.ember.browser.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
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
    private lateinit var c: Kit.Colors
    // Kyant0 blurred list behind the floating search bar (Glass theme only).
    private val fieldBackdrop = KyantBackdrop(act)
    private val moreBackdrop = KyantBackdrop(act)
    private val fieldWrap = FrameLayout(act)
    private val moreWrap = FrameLayout(act)
    private val main = Handler(Looper.getMainLooper())
    private val sampleGlass = Runnable {
        val win = act.window
        if (!::c.isInitialized || !c.glass || win == null) return@Runnable
        KyantGlass.captureAbove(win, fieldWrap, main) { bmp ->
            if (fieldBackdrop.setSample(bmp)) fieldBackdrop.refreshAlpha()
        }
        KyantGlass.captureAbove(win, moreWrap, main) { bmp ->
            if (moreBackdrop.setSample(bmp)) moreBackdrop.refreshAlpha()
        }
    }
    private fun scheduleGlass() {
        if (!::c.isInitialized || !c.glass || !KyantGlass.supported) return
        main.removeCallbacks(sampleGlass); main.postDelayed(sampleGlass, 500)  // throttled, at rest
    }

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

        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(18f), 0, dpi(12f), 0)
        }
        fieldWrap.apply {
            background = barBg(); elevation = dp(8f); clipRound(dp(28f))
            fieldBackdrop.radii = floatArrayOf(dp(28f), dp(28f), dp(28f), dp(28f))
            addView(fieldBackdrop, FrameLayout.LayoutParams(-1, -1))
            addView(field, FrameLayout.LayoutParams(-1, -1))
        }
        field.addView(Kit.icon(this, R.drawable.ic_search, c.soft, 20f))
        search = EditText(this).apply {
            hint = if (isBm) "Search bookmarks" else "Search history"; setSingleLine(); background = null
            setPadding(dpi(10f), 0, 0, 0); textSize = 15.5f
            setTextColor(c.ink); setHintTextColor(c.soft)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = reload()
            })
        }
        field.addView(search, LinearLayout.LayoutParams(0, -1, 1f))
        val more = FrameLayout(this).apply {
            contentDescription = "More"
            addView(Kit.icon(this@ListScreen, R.drawable.ic_more, c.ink, 22f), FrameLayout.LayoutParams(dpi(22f), dpi(22f), Gravity.CENTER))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); moreMenu() }
        }
        moreWrap.apply {
            background = barBg(); elevation = dp(8f); clipRound(dp(28f))
            moreBackdrop.radii = floatArrayOf(dp(28f), dp(28f), dp(28f), dp(28f))
            addView(moreBackdrop, FrameLayout.LayoutParams(-1, -1))
            addView(more, FrameLayout.LayoutParams(-1, -1))
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; clipToPadding = false; setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(12f))
            addView(fieldWrap, LinearLayout.LayoutParams(0, dpi(56f), 1f))
            addView(moreWrap, LinearLayout.LayoutParams(dpi(56f), dpi(56f)).apply { marginStart = dpi(10f) })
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
        list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, s: Int) {
                if (s == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_IDLE) scheduleGlass()
            }
            override fun onScroll(v: android.widget.AbsListView?, f: Int, n: Int, t: Int) {}
        })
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
        scheduleGlass()
    }

    /** One UI 9.5's floating bar: Glass drawable in Glass theme only, plain
     *  fill + hairline border in the other themes. */
    private fun barBg(): android.graphics.drawable.GradientDrawable =
        if (c.glass) Glass(dp(1f), rim = true).apply { setColor(Palette.SOLID); cornerRadius = dp(28f) }
        else android.graphics.drawable.GradientDrawable().apply {
            setColor(if (c.dark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()); cornerRadius = dp(28f)
            setStroke(dp(1f).toInt().coerceAtLeast(1), if (c.dark) 0x1FFFFFFF else 0x14000000)
        }

    private fun whenText(t: Long): CharSequence =
        if (System.currentTimeMillis() - t < 60_000) "Just now"
        else DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)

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

    private fun dayLabel(t: Long): String {
        val now = java.util.Calendar.getInstance(); val d = java.util.Calendar.getInstance().apply { timeInMillis = t }
        val days = (startOfDay(now) - startOfDay(d)) / 86_400_000L
        return when (days) {
            0L -> "Today"; 1L -> "Yesterday"
            in 2..6 -> java.text.SimpleDateFormat("EEEE", java.util.Locale.getDefault()).format(java.util.Date(t))
            else -> java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault()).format(java.util.Date(t))
        }
    }
    private fun startOfDay(c: java.util.Calendar) = (c.clone() as java.util.Calendar).apply {
        set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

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
        fun set(sky: IntArray, r: Row.Visit, bg: Int) { this.sky = sky; this.r = r; this.bg = bg; invalidate() }

        override fun onDraw(cv: android.graphics.Canvas) {
            val r = r ?: return
            val dn = resources.displayMetrics.density
            val h = height.toFloat(); val y = h / 2
            val d = r.depth.coerceAtMost(MAX_DEPTH)
            fun col(k: Int) = (13f + k * COL) * dn
            p.strokeWidth = 2.5f * dn
            p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h, sky[0], sky[1], android.graphics.Shader.TileMode.CLAMP)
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
    private fun buildTree(list: List<Entry>) {
        val byUrl = list.associateBy { it.url }
        val kids = list.filter { it.parent != null && it.parent != it.url && byUrl.containsKey(it.parent) }
            .groupBy { it.parent!! }.mapValues { (_, v) -> v.sortedBy { it.time } }
        val seen = HashSet<String>()
        val roots = list.filter { it.parent == null || it.parent == it.url || !byUrl.containsKey(it.parent) }.toMutableList()
        fun walk(e: Entry, depth: Int, rails: BooleanArray, next: Boolean, first: Boolean) {
            if (!seen.add(e.url)) return
            val ch = kids[e.url].orEmpty().filter { it.url !in seen }
            rows += Row.Visit(e, depth, rails, next, ch.isNotEmpty(), first)
            val inner = rails + next
            ch.forEachIndexed { i, c -> walk(c, depth + 1, inner, i < ch.size - 1, false) }
        }
        roots.forEachIndexed { i, e -> walk(e, 0, BooleanArray(0), i < roots.size - 1, i == 0) }
        // anything caught in a loop (A → B → A) still shows, as its own root
        list.filter { it.url !in seen }.forEach { walk(it, 0, BooleanArray(0), false, false) }
    }

    override fun onShow() { scheduleGlass() }
    override fun onHide() {
        main.removeCallbacks(sampleGlass)
        fieldBackdrop.clear(); moreBackdrop.clear()
    }

    private fun reload() {
        val q = search.text.toString()
        items.clear()
        items.addAll(if (mode == "bookmarks") Db.bookmarks(q) else Db.history(q))
        rows.clear()
        if (mode == "bookmarks") items.forEach { rows += Row.Visit(it) }
        else items.groupBy { startOfDay(java.util.Calendar.getInstance().apply { timeInMillis = it.time }) }
            .forEach { (_, list) -> // grouped by the actual date, not the label (weekday names repeat)
                rows += Row.Day(dayLabel(list[0].time), list.size)
                buildTree(list)
            }
        adapter.notifyDataSetChanged()
        empty.text = if (q.isNotBlank()) "No results for \"$q\""
            else if (mode == "bookmarks") "No bookmarks yet.\nHold the pill and tap Bookmark to save a page."
            else "Nothing here yet."
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        scheduleGlass()  // rows behind the bar changed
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

    private fun field(text: String, hint: String) = EditText(this).apply {
        setText(text); this.hint = hint; setSingleLine(); textSize = 15f
        setTextColor(c.ink); setHintTextColor(c.soft)
        background = rounded(c.raised, dp(18f)); setPadding(dpi(16f), 0, dpi(16f), 0)
    }

    private fun edit(e: Entry) {
        val title = field(e.title, "Name")
        val url = field(e.url, "Address")
        val lp = { LinearLayout.LayoutParams(-1, dpi(52f)).apply { setMargins(dpi(16f), dpi(8f), dpi(16f), 0) } }
        Sheet(act, "Edit bookmark").add(title, lp()).add(url, lp())
            .buttons("Cancel", "Save") {
                val u = url.text.toString().trim()
                if (u.isEmpty()) toast("Address can't be empty")
                else { Db.renameBookmark(e.id, title.text.toString(), u); reload() }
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
            s.option("Clear all history", null, R.drawable.ic_trash) {
                Sheet(act, "Clear all history?", "This can't be undone.")
                    .buttons("Cancel", "Clear") { Db.clearHistory(); reload() }.show()
            }
        }
        s.show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (resultCode != Activity.RESULT_OK) return
        // file + database work off the UI thread; only the toast/reload come back to it
        Thread {
            runCatching {
                when (requestCode) {
                    REQ_EXPORT -> {
                        contentResolver.openOutputStream(uri)!!.use { it.write(Db.exportBookmarksHtml().toByteArray()) }
                        runOnUiThread { toast("Bookmarks exported") }
                    }
                    REQ_IMPORT -> {
                        val html = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
                        val n = Db.importBookmarksHtml(html)
                        runOnUiThread { toast("Imported $n bookmarks"); reload() }
                    }
                }
            }.onFailure { e -> runOnUiThread { Toast.makeText(this, "Failed: ${e.message}", Toast.LENGTH_LONG).show() } }
        }.start()
    }

    private fun dpi(v: Float) = dp(v).toInt()
}
