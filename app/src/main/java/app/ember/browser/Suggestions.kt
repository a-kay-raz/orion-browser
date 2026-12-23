package app.ember.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.ember.browser.data.Db
import app.ember.browser.data.Prefs
import app.ember.browser.ui.Haptics
import app.ember.browser.ui.Palette
import app.ember.browser.ui.Spring
import app.ember.browser.ui.spring
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/** One row in the address bar dropdown. url == null means "search for text". */
data class Suggestion(val text: String, val url: String?, val sub: String = "", val cmd: String? = null)

/** Address bar suggestions from bookmarks/history plus debounced search engine suggestions. */
class Suggestions(
    private val ctx: Context,
    private val onResult: (List<Suggestion>) -> Unit,
    private val onInsert: (Suggestion) -> Unit = {},
) : BaseAdapter() {
    private val items = ArrayList<Suggestion>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var generation = 0
    private var pendingRemote: Runnable? = null

    /** Commands typed with ">" (filled in by the activity). */
    var commands: List<Pair<String, String>> = emptyList()

    /** Row text colours (the island turns dark in incognito). */
    var ink = Palette.INK
    var soft = Palette.SOFT
    var raised = Palette.RAISED
    var accent = Palette.ACCENT
    var onAccent = Palette.ON_ACCENT

    /** A logo for a site we already know (an open tab's favicon, the search engine's logo), or null. */
    var iconFor: (host: String) -> android.graphics.Bitmap? = { null }

    fun query(q: String, incognito: Boolean) {
        val gen = ++generation
        pendingRemote?.let { main.removeCallbacks(it); pendingRemote = null }
        if (q.startsWith(">")) {
            val f = q.removePrefix(">").trim().lowercase()
            val list = commands.filter { f.isEmpty() || it.first.contains(f) || it.second.lowercase().contains(f) }
                .map { Suggestion(it.second, null, "", it.first) }.reversed()
            applyItems(list)
            return
        }
        if (q.isBlank()) {
            if (incognito) {
                applyItems(emptyList())
                return
            }
            // Nothing typed yet: recent sites, so the panel is never an empty sheet.
            runIo {
                if (gen != generation) return@runIo
                val recent = Db.history("", 40).filter { it.url.startsWith("http") }.distinctBy { it.url }.take(5)
                    .map { Suggestion(it.title.ifBlank { it.url }, it.url, it.url.removePrefix("https://").removePrefix("www.")) }
                post(gen, recent.reversed())
            }
            return
        }
        val needRemote = Prefs.searchSuggestions && !incognito
        // Fetch local immediately; only publish local-only when we have nothing on screen or
        // remote suggestions are off. Otherwise wait briefly for the debounced merged result so
        // typing doesn't shrink/flash the dropdown twice per character.
        runIo {
            if (gen != generation) return@runIo
            // Incognito gets none of the local history.
            val local = if (incognito) emptyList()
                else Db.suggest(q, 4).map { Suggestion(it.title.ifBlank { it.url }, it.url, it.url) }
            if (!needRemote) {
                post(gen, local.reversed())
            } else if (items.isEmpty() && local.isNotEmpty()) {
                post(gen, local.reversed())
            }
        }
        if (!needRemote) return
        val task = Runnable {
            runIo {
                if (gen != generation) return@runIo
                val local = Db.suggest(q, 4).map { Suggestion(it.title.ifBlank { it.url }, it.url, it.url) }
                val remote = fetchRemote(q)
                if (gen != generation) return@runIo
                val merged = local + remote.filter { r -> local.none { it.text.equals(r, ignoreCase = true) } }.take(5).map { Suggestion(it, null) }
                post(gen, merged.reversed())
            }
        }
        pendingRemote = task
        main.postDelayed(task, REMOTE_DEBOUNCE_MS)
    }

    private fun runIo(task: () -> Unit) {
        if (io.isShutdown) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun post(gen: Int, list: List<Suggestion>) = main.post {
        if (gen != generation) return@post
        applyItems(list)
    }

    private fun applyItems(list: List<Suggestion>) {
        if (items == list) {
            onResult(items)
            return
        }
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
        onResult(items)
    }

    private fun fetchRemote(q: String): List<String> = runCatching {
        val tpl = Prefs.searchEngine.suggest.ifBlank { return emptyList() }
        val c = URL(tpl.replace("%s", URLEncoder.encode(q, "UTF-8"))).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 3000; c.readTimeout = 3000
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            c.inputStream.use { inp ->
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    total += n; if (total > 256 * 1024) return emptyList()
                    out.write(buf, 0, n)
                }
            }
            val body = out.toString(Charsets.UTF_8.name())
            val arr = org.json.JSONArray(body).getJSONArray(1)
            List(arr.length()) { arr.getString(it) }
        } finally {
            c.disconnect()
        }
    }.getOrDefault(emptyList())

    fun destroy() {
        generation++
        pendingRemote = null
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
    }

    override fun getCount() = items.size
    override fun getItem(p: Int) = items[p]
    override fun getItemId(p: Int) = p.toLong()

    override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
        val row = (convert as? LinearLayout) ?: LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(9), dp(6), dp(9))
            addView(
                app.ember.browser.ui.FavView(ctx, 34f, 10f, 15f).apply { melt = false },
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(8) },
            )
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, dp(4), 0)
                    addView(TextView(ctx).apply {
                        textSize = 14.5f; setSingleLine(); typeface = app.ember.browser.ui.Kit.BOLD
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(
                        TextView(ctx).apply {
                            textSize = 12f; setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) },
                    )
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_insert)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    contentDescription = "Insert into search bar"
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                },
                LinearLayout.LayoutParams(dp(38), dp(38)),
            )
        }
        val s = items[p]
        val tile = row.getChildAt(0) as app.ember.browser.ui.FavView
        val uri = s.url?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        val host = uri?.host?.removePrefix("www.")?.removePrefix("m.")
        when {
            s.cmd != null -> tile.setIcon(accent, R.drawable.ic_chevron_right, onAccent)
            // searches: just a magnifier, no block
            host.isNullOrEmpty() -> tile.setIcon(0, R.drawable.ic_search, soft)
            else -> {
                val name = host.split('.').let { if (it.size >= 2) it[it.size - 2] else it[0] }
                val icon = iconFor(host)
                val c = Palette.forHost(uri.host)
                tile.set(
                    if (icon != null) (if (Palette.light) 0xFFF0F0F2.toInt() else 0xFF232325.toInt()) else (c and 0x00FFFFFF) or 0x38000000,
                    name.take(1).uppercase(), icon,
                )
                if (icon == null) tile.letterColor(c)
            }
        }
        val texts = row.getChildAt(1) as LinearLayout
        (texts.getChildAt(0) as TextView).apply { text = s.text; setTextColor(ink) }
        (texts.getChildAt(1) as TextView).apply {
            setTextColor(soft)
            text = if (host != null) (host + (uri.path ?: "")).trimEnd('/') else s.sub
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        val insertBtn = row.getChildAt(2) as ImageView
        if (s.cmd != null) {
            insertBtn.visibility = View.GONE
            insertBtn.setOnClickListener(null)
        } else {
            insertBtn.visibility = View.VISIBLE
            insertBtn.imageTintList = android.content.res.ColorStateList.valueOf(soft)
            insertBtn.setOnClickListener { v ->
                Haptics.tick(v)
                v.spring(Spring.SCALE_X, 1f, from = 0.78f, damping = 0.4f)
                v.spring(Spring.SCALE_Y, 1f, from = 0.78f, damping = 0.4f)
                onInsert(s)
            }
        }
        return row
    }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    companion object {
        private const val REMOTE_DEBOUNCE_MS = 160L
    }
}
