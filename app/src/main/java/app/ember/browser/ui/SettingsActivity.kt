package app.ember.browser.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import app.ember.browser.R
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Db
import app.ember.browser.data.Prefs
import app.ember.browser.Updater
import app.ember.browser.BrowserActivity
import app.ember.browser.data.SearchEngine
import app.ember.browser.EmberApp
import app.ember.browser.ui.ACCENTS
import app.ember.browser.ui.IslandStyle

/** Basic settings screen (placeholder UI, built in code). */
class SettingsActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply { setBackgroundColor(getColor(R.color.bg)) }
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(24)) }
        scroll.addView(col)
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            scroll.setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left, b.top, b.right, b.bottom); insets
            }
        }
        build()
    }

    private fun build() {
        col.removeAllViews()
        title("Settings")

        header("Appearance")
        row("Island style", Prefs.islandStyle.label) { pickStyle() }
        toggle("Shrink while reading", "The pill gets small as you scroll down a page", Prefs.shrinkWhileReading) { Prefs.shrinkWhileReading = it }
        toggle("Dark pages", "Darken bright sites when the phone is in dark mode", Prefs.darkPages) { Prefs.darkPages = it }
        row("Accent colour", ACCENTS.firstOrNull { it.second == Prefs.accent }?.first ?: "Custom") { pickAccent() }

        header("Search")
        row("Search engine", Prefs.searchEngine.label) { pickEngine() }
        toggle("Search suggestions", "Ask the search engine while you type", Prefs.searchSuggestions) { Prefs.searchSuggestions = it }

        header("Privacy & ad blocking")
        toggle("Block ads & trackers", "Uses Brave's adblock engine", Prefs.adblockEnabled) { Prefs.adblockEnabled = it }
        row("Filter lists", Adblock.status + "\nTap to update now") {
            Adblock.update(); Toast.makeText(this, "Updating filter lists…", Toast.LENGTH_SHORT).show()
        }
        toggle("Hide cookie banners", "Adds the uBlock and EasyList cookie-notice lists", Prefs.hideCookieBanners) {
            Prefs.hideCookieBanners = it; Adblock.update()
        }
        toggle("HTTPS first", "Try the secure version of sites that link with http://", Prefs.httpsFirst) { Prefs.httpsFirst = it }
        toggle("Block third-party cookies", "Applies to newly opened tabs", Prefs.blockThirdPartyCookies) { Prefs.blockThirdPartyCookies = it }
        row("Clear browsing data", "History, cookies, cache, site storage") { clearData() }

        header("Home screen widgets")
        Prefs.WIDGETS.forEach { (id, label) -> toggle(label, widgetHint(id), Prefs.widgetOn(id)) { Prefs.setWidget(id, it) } }

        header("General")
        toggle("Start on home screen", "Open the home screen when Orion starts fresh", Prefs.homeOnStart) { Prefs.homeOnStart = it }
        toggle("Restore tabs", "Reopen your tabs when Orion starts", Prefs.restoreTabs) { Prefs.restoreTabs = it }
        row("Set as default browser", "Open links from other apps in Orion") { makeDefault() }
        header("Updates")
        row("Check for updates", "Orion ${Updater.installedVersion(this)} · new versions come from GitHub") {
            startActivity(Intent(this, BrowserActivity::class.java).setAction(Updater.ACTION_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
        toggle("Update notifications", "Tell me when a new version is out (checks twice a day)", Prefs.updateNotify) {
            Prefs.updateNotify = it; Updater.schedule(this)
        }

        row("About", "Orion ${packageManager.getPackageInfo(packageName, 0).versionName} · WebView ${webViewVersion()}") {}
    }

    private fun pickStyle() {
        val all = IslandStyle.values()
        AlertDialog.Builder(this).setTitle("Island style")
            .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(Prefs.islandStyle)) { d, i ->
                d.dismiss(); Prefs.islandStyle = all[i]; EmberApp.applyTheme(this); build()
            }.show()
    }

    private fun pickAccent() {
        val names = ACCENTS.map { (name, color) ->
            android.text.SpannableString("●   $name").apply {
                setSpan(android.text.style.ForegroundColorSpan(color), 0, 1, 0)
                setSpan(android.text.style.RelativeSizeSpan(1.4f), 0, 1, 0)
            }
        }.toTypedArray<CharSequence>()
        AlertDialog.Builder(this).setTitle("Accent colour")
            .setSingleChoiceItems(names, ACCENTS.indexOfFirst { it.second == Prefs.accent }) { d, i ->
                d.dismiss(); Prefs.accent = ACCENTS[i].second; EmberApp.applyTheme(this); build()
            }.show()
    }

    private fun webViewVersion(): String =
        runCatching { WebView.getCurrentWebViewPackage()?.versionName ?: "?" }.getOrDefault("?")

    private fun pickEngine() {
        val all = SearchEngine.values()
        AlertDialog.Builder(this).setTitle("Search engine")
            .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(Prefs.searchEngine)) { d, i ->
                d.dismiss()
                if (all[i] == SearchEngine.CUSTOM) {
                    val input = EditText(this).apply { hint = "https://example.com/search?q=%s"; setText(Prefs.customSearch) }
                    AlertDialog.Builder(this).setTitle("Custom search URL").setMessage("Use %s where the search words go").setView(input)
                        .setPositiveButton("Save") { _, _ ->
                            val v = input.text.toString().trim()
                            if (v.contains("%s")) { Prefs.customSearch = v; Prefs.searchEngine = SearchEngine.CUSTOM; build() }
                            else Toast.makeText(this, "The address needs %s", Toast.LENGTH_LONG).show()
                        }.setNegativeButton("Cancel", null).show()
                } else { Prefs.searchEngine = all[i]; build() }
            }.show()
    }

    private fun clearData() {
        val opts = arrayOf("History", "Cookies & site data", "Cache")
        val checked = booleanArrayOf(true, false, true)
        AlertDialog.Builder(this).setTitle("Clear browsing data")
            .setMultiChoiceItems(opts, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Clear") { _, _ ->
                if (checked[0]) Db.clearHistory()
                if (checked[1]) { CookieManager.getInstance().removeAllCookies(null); WebStorage.getInstance().deleteAllData() }
                if (checked[2]) WebView(this).apply { clearCache(true); destroy() }
                Toast.makeText(this, "Cleared", Toast.LENGTH_SHORT).show()
            }.setNegativeButton("Cancel", null).show()
    }

    @Suppress("DEPRECATION")
    private fun makeDefault() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 1); return
            }
            if (rm.isRoleHeld(RoleManager.ROLE_BROWSER)) { Toast.makeText(this, "Orion is already your default browser", Toast.LENGTH_SHORT).show(); return }
        }
        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
    }

    // ---------- tiny view helpers ----------
    private fun title(t: String) = col.addView(TextView(this).apply {
        text = t; textSize = 26f; setTextColor(getColor(R.color.ink)); setPadding(dp(20), dp(12), dp(20), dp(8))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })

    private fun header(t: String) = col.addView(TextView(this).apply {
        text = t.uppercase(); textSize = 12f; letterSpacing = 0.08f; setTextColor(getColor(R.color.soft))
        setPadding(dp(20), dp(18), dp(20), dp(6)); setTypeface(typeface, android.graphics.Typeface.BOLD)
    })

    private fun row(t: String, sub: String, onClick: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12))
            val tv = android.util.TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { onClick() }
        }
        r.addView(TextView(this).apply { text = t; textSize = 16f; setTextColor(getColor(R.color.ink)) })
        r.addView(TextView(this).apply { text = sub; textSize = 13f; setTextColor(getColor(R.color.soft)) })
        col.addView(r)
    }

    private fun widgetHint(id: String) = when (id) {
        "sky" -> "Live sky that follows the time of day, with the clock"
        "search" -> "Search bar with your search engine"
        "sites" -> "The sites you visit most"
        "tabs" -> "Your other open tabs"
        "shield" -> "Ads and trackers blocked"
        "moon" -> "Tonight's moon"
        "day" -> "How much of the day is left"
        else -> "A note that stays on your home screen"
    }

    private fun toggle(t: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit) {
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(12), dp(12), dp(12)) }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply { text = t; textSize = 16f; setTextColor(getColor(R.color.ink)) })
        texts.addView(TextView(this).apply { text = sub; textSize = 13f; setTextColor(getColor(R.color.soft)) })
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Switch(this).apply { isChecked = value; setOnCheckedChangeListener { _, c -> onChange(c) } }
        r.addView(sw)
        r.setOnClickListener { sw.toggle() }
        col.addView(r)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
