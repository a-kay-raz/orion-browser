package app.ember.browser.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.ember.browser.BrowserActivity
import app.ember.browser.EmberApp
import app.ember.browser.R
import app.ember.browser.UserClient
import app.ember.browser.Updater
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Db
import app.ember.browser.data.Prefs
import app.ember.browser.data.SearchEngine

/**
 * Settings, laid out like One UI: a big title with room above it (easy to reach one-handed),
 * then grouped rounded cards. Rows have a colour tile, a title, a value or a switch.
 * Choices open as bottom sheets.
 */
class SettingsScreen(act: Activity, host: ScreenHost) : Screen(act, host) {
    private lateinit var col: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var c: Kit.Colors
    private lateinit var bigTitle: TextView
    private lateinit var smallTitle: TextView
    private var group: LinearLayout? = null
    private var insetTop = 0
    private var visible = false
    private var shownOnce = false
    private val extIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val extMain = android.os.Handler(android.os.Looper.getMainLooper())
    private val onStatus: () -> Unit = { if (visible && !act.isFinishing && !act.isDestroyed) build() }

    // tile colours, One UI-ish
    private val BLUE = 0xFF3E82F7.toInt(); private val GREEN = 0xFF34B35B.toInt(); private val ORANGE = 0xFFF5862D.toInt()
    private val PURPLE = 0xFF8C62F2.toInt(); private val RED = 0xFFF0503F.toInt(); private val GREY = 0xFF8A8A92.toInt()
    private val TEAL = 0xFF1FA9B8.toInt(); private val PINK = 0xFFE9548E.toInt(); private val YELLOW = 0xFFE8A92A.toInt()

    override fun create() {
        c = Kit.Colors(this)
        val frame = FrameLayout(this).apply { background = c.background() }
        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        frame.addView(scroll)
        // small title that fades in once the big one scrolls away (One UI's collapsing header)
        smallTitle = Kit.text(this, "Settings", 16f, c.ink, Kit.FUNKY).apply {
            gravity = Gravity.CENTER_VERTICAL; alpha = 0f; setBackgroundColor(c.bg)
            setPadding(dpi(24f), 0, dpi(24f), 0)
        }
        frame.addView(smallTitle, FrameLayout.LayoutParams(-1, dpi(56f)))
        setContentView(frame)
        // the browser already keeps us below the status bar; leave room for the pill at the bottom
        insetTop = 0
        col.setPadding(0, 0, 0, dpi(Screen.PILL_ROOM + 20f))
        build()
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            val fade = ((y - dpi(80f)).toFloat() / dpi(60f)).coerceIn(0f, 1f)
            smallTitle.alpha = fade
            if (::bigTitle.isInitialized) bigTitle.alpha = 1f - fade
        }
    }

    override fun onShow() {
        visible = true
        Adblock.onStatusChange(onStatus)
        if (shownOnce) build() else shownOnce = true
    }

    override fun onHide() { visible = false; Adblock.offStatusChange(onStatus) }
    override fun onDestroy() { visible = false; Adblock.offStatusChange(onStatus); extIo.shutdownNow(); extMain.removeCallbacksAndMessages(null) }

    private fun build() {
        val y = scroll.scrollY
        col.removeAllViews()
        // One UI: the title sits low, so the top of the screen is empty and easy to reach
        bigTitle = Kit.text(this, "Settings", 30f, c.ink, Kit.FUNKY).apply { letterSpacing = -0.01f; Kit.skyText(this) }
        col.addView(bigTitle, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = insetTop + (resources.displayMetrics.heightPixels * 0.14f).toInt()
            marginStart = dpi(26f); bottomMargin = dpi(14f)
        })

        section()
        row(R.drawable.ic_palette, PURPLE, "Theme", Prefs.theme.label) { pickTheme() }
        toggle(R.drawable.ic_reader, ORANGE, "Shrink while reading", Prefs.shrinkWhileReading) { Prefs.shrinkWhileReading = it }
        toggle(R.drawable.ic_play, ORANGE, "Background play & video popup", Prefs.mediaPopup) { Prefs.mediaPopup = it }
        toggle(R.drawable.ic_moon, GREY, "Dark pages", Prefs.darkPages) { Prefs.darkPages = it }
        toggle(R.drawable.ic_fullscreen, GREY, "Full screen", Prefs.fullscreen) { Prefs.fullscreen = it; (act as? app.ember.browser.BrowserActivity)?.applyFullscreen() }

        section()
        row(R.drawable.ic_search, BLUE, "Search engine", Prefs.searchEngine.label) { pickEngine() }
        toggle(R.drawable.ic_sparkles, TEAL, "Search suggestions", Prefs.searchSuggestions) { Prefs.searchSuggestions = it }
        row(R.drawable.ic_phone, ORANGE, "User client", UserClient.Preset.fromId(Prefs.userClientId).label) {
            UserClient.openPickerSheet(act, null) { _, _ ->
                build()
                (act as? BrowserActivity)?.applyGlobalUserClient()
            }
        }

        section()
        toggle(R.drawable.ic_shield, GREEN, "Block ads & trackers", Prefs.adblockEnabled) { Prefs.adblockEnabled = it }
        toggle(R.drawable.ic_cookie, YELLOW, "Hide cookie banners", Prefs.hideCookieBanners) { Prefs.hideCookieBanners = it; Adblock.update() }
        toggle(R.drawable.ic_lock, BLUE, "HTTPS first", Prefs.httpsFirst) { Prefs.httpsFirst = it }
        toggle(R.drawable.ic_eye_off, PURPLE, "Block third-party cookies", Prefs.blockThirdPartyCookies) { Prefs.blockThirdPartyCookies = it }
        row(R.drawable.ic_key, BLUE, "Passwords", app.ember.browser.Passwords.providerName(this) ?: "Off") { app.ember.browser.Passwords.sheet(act) }
        row(R.drawable.ic_extensions, TEAL, "Extensions", extSummary()) { (act as? BrowserActivity)?.openExtStore() ?: openExtensions() }
        row(R.drawable.ic_refresh, GREEN, "Filter lists", listsStatus()) { Adblock.update(); build(); toast("Updating filter lists…") }
        row(R.drawable.ic_trash, RED, "Clear browsing data", null) { clearData() }

        section()
        toggle(R.drawable.ic_home, ORANGE, "Start on the home screen", Prefs.homeOnStart) { Prefs.homeOnStart = it }
        toggle(R.drawable.ic_tabs, TEAL, "Restore tabs", Prefs.restoreTabs) { Prefs.restoreTabs = it }
        row(R.drawable.ic_app, BLUE, "Default browser", null) { makeDefault() }
        row(R.drawable.ic_download, GREEN, "Updates", if (Prefs.updateNotify) "Notify me" else "Off") { pickUpdates() }

        // about: the OSIRIS mark, then one quiet line
        col.addView(Kit.text(this, "OSIRIS", 11f, c.soft, Kit.FUNKY).apply { gravity = Gravity.CENTER; letterSpacing = 0.3f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(32f) })
        col.addView(Kit.text(this, "${Updater.installedVersion(this)} · WebView ${webViewVersion().substringBefore('.')}", 12f, c.soft).apply {
            gravity = Gravity.CENTER; alpha = 0.7f
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(4f) })
        scroll.post { scroll.scrollTo(0, y) }
    }

    private fun extSummary(): String {
        val list = app.ember.browser.ext.Extensions.list()
        if (list.isEmpty()) return "None"
        return "${list.count { it.row.enabled }} active"
    }

    private fun openExtensions() {
        val ba = act as? BrowserActivity
        ExtUi.openManagerSheet(
            act = act,
            tabs = ba?.openTabsSnapshot().orEmpty(),
            onImportClick = { startActivityForResult(ExtUi.buildImportIntent(), 2) },
            onOpenStore = { site -> ba?.openExtStore(siteHost = site) },
            onChanged = { extId ->
                build()
                ba?.onExtensionsChanged(extId, fromSettings = true)
            },
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            ExtUi.importFromUri(act, extIo, extMain, uri, onError = { toast(it) }) { ext ->
                build()
                toast("${ext.row.name} installed")
                (act as? BrowserActivity)?.onExtensionsChanged(ext.row.id, fromSettings = true)
            }
        }
    }

    private fun listsStatus() = Adblock.status.let {
        when {
            it.startsWith("Ready") -> "Up to date"
            it.startsWith("Updating") -> "Updating…"
            else -> it
        }
    }

    private fun pickUpdates() {
        Sheet(act, "Updates", "OSIRIS ${Updater.installedVersion(this)} · new versions come from GitHub")
            .check("Tell me when there's a new version", Prefs.updateNotify) { Prefs.updateNotify = it; Updater.schedule(this); build() }
            .buttons(null, "Check now") {
                startActivity(Intent(this, BrowserActivity::class.java).setAction(Updater.ACTION_UPDATE).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }.show()
    }

    // ------------------------------------------------------------------ rows

    /** A new rounded group (One UI separates groups by space, not headings). */
    private fun section() {
        group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c.card, dp(26f)); clipToOutline = true
        }
        col.addView(group, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dpi(14f); marginEnd = dpi(14f); topMargin = dpi(14f) })
    }

    private fun baseRow(icon: Int, tint: Int, title: String): LinearLayout {
        val g = group!!
        if (g.childCount > 0) g.addView(View(this).apply { setBackgroundColor(c.line) },
            LinearLayout.LayoutParams(-1, 1).apply { marginStart = dpi(72f); marginEnd = dpi(18f) })
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dpi(60f)
            setPadding(dpi(16f), dpi(6f), dpi(14f), dpi(6f))
            foreground = rippleRounded(this@SettingsScreen, c)
        }
        // Orion's tiles: one quiet graphite, the Now Bar's wide shape; colour is saved for content
        r.addView(Kit.tile(this, icon, c.raised, 30f, 8f, c.ink), LinearLayout.LayoutParams(dpi(40f), dpi(30f)))
        r.addView(Kit.text(this, title, 16.5f, c.ink, Kit.MEDIUM).apply { setPadding(dpi(16f), 0, dpi(8f), 0) },
            LinearLayout.LayoutParams(0, -2, 1f))
        g.addView(r)
        return r
    }

    private fun row(icon: Int, tint: Int, title: String, value: String?, onClick: () -> Unit) {
        val r = baseRow(icon, tint, title)
        if (!value.isNullOrEmpty()) r.addView(Kit.text(this, value, 14.5f, c.soft).apply { setPadding(0, 0, dpi(6f), 0) })
        r.addView(Kit.icon(this, R.drawable.ic_chevron_right, c.soft, 17f))
        r.setOnClickListener { Haptics.tap(it); onClick() }
    }

    private fun toggle(icon: Int, tint: Int, title: String, value: Boolean, onChange: (Boolean) -> Unit) {
        val r = baseRow(icon, tint, title)
        val sw = OSwitch(this, value, Kit.sky()[1], c.raised)
        sw.onChange = onChange
        r.addView(sw)
        r.setOnClickListener { sw.toggle() }
    }

    // ------------------------------------------------------------------ pickers (bottom sheets)

    /** Three looks: the swatch shows the pill on its page. */
    private fun pickTheme() {
        val s = Sheet(act, "Theme", "The pill, your tabs and every OSIRIS page follow it")
        Theme.values().forEach { t ->
            val sw = when (t) { Theme.BLACK -> 0xFF000000.toInt(); Theme.WHITE -> 0xFFFFFFFF.toInt(); Theme.PAPER -> 0xFFE9D8B4.toInt() }
            s.option(t.label, t.sub, R.drawable.ic_palette, sw, t == Prefs.theme) {
                if (t != Prefs.theme) { Prefs.theme = t; EmberApp.applyTheme(this); host.screenThemeChanged() }
            }
        }
        s.show()
    }

    private fun webViewVersion(): String =
        runCatching { WebView.getCurrentWebViewPackage()?.versionName ?: "?" }.getOrDefault("?")

    private fun pickEngine() {
        val s = Sheet(act, "Search engine")
        SearchEngine.values().forEach { e ->
            s.option(e.label, if (e == SearchEngine.CUSTOM) Prefs.customSearch.ifEmpty { "Your own search address" } else null,
                R.drawable.ic_search, e.color, e == Prefs.searchEngine) {
                if (e == SearchEngine.CUSTOM) customEngine() else { Prefs.searchEngine = e; build() }
            }
        }
        s.show()
    }

    private fun customEngine() {
        val input = EditText(this).apply {
            hint = "https://example.com/search?q=%s"; setText(Prefs.customSearch); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(c.ink); setHintTextColor(c.soft); textSize = 15f
            background = rounded(c.raised, dp(18f)); setPadding(dpi(16f), 0, dpi(16f), 0)
        }
        Sheet(act, "Custom search", "Use %s where the search words go")
            .add(input, LinearLayout.LayoutParams(-1, dpi(52f)).apply { setMargins(dpi(16f), dpi(8f), dpi(16f), 0) })
            .buttons("Cancel", "Save") {
                val v = input.text.toString().trim()
                if (v.contains("%s")) { Prefs.customSearch = v; Prefs.searchEngine = SearchEngine.CUSTOM; build() }
                else toast("The address needs %s")
            }.show()
    }

    private fun clearData() {
        val checked = booleanArrayOf(true, false, true)
        Sheet(act, "Clear browsing data")
            .check("History", checked[0]) { checked[0] = it }
            .check("Cookies & site data", checked[1]) { checked[1] = it }
            .check("Cache", checked[2]) { checked[2] = it }
            .buttons("Cancel", "Clear") {
                if (checked[0]) Db.clearHistory()
                if (checked[1]) { CookieManager.getInstance().apply { removeAllCookies(null); flush() }; WebStorage.getInstance().deleteAllData() }
                if (checked[2]) WebView(this).apply { clearCache(true); destroy() }
                toast("Cleared")
            }.show()
    }

    @Suppress("DEPRECATION")
    private fun makeDefault() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 1); return
            }
            if (rm.isRoleHeld(RoleManager.ROLE_BROWSER)) { toast("OSIRIS is already your default browser"); return }
        }
        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
    }

    /** A small pill-shaped note at the bottom (no system toast). */
    private fun toast(msg: String) {
        val root = window.decorView as FrameLayout
        val t = Kit.text(this, msg, 14f, if (c.dark) 0xFF111113.toInt() else Color.WHITE, Kit.BOLD).apply {
            gravity = Gravity.CENTER; setPadding(dpi(20f), 0, dpi(20f), 0)
            background = rounded(if (c.dark) 0xFFF5F5F7.toInt() else 0xFF111113.toInt(), dp(22f)); elevation = dp(6f)
            alpha = 0f; translationY = dp(20f)
        }
        root.addView(t, FrameLayout.LayoutParams(-2, dpi(44f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(48f) })
        t.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(Kit.EASE).start()
        t.postDelayed({ t.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(t) }.start() }, 1800)
    }

    private fun dpi(v: Float) = dp(v).toInt()
}
