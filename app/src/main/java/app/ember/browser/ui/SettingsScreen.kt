package app.ember.browser.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.ember.browser.BrowserActivity
import app.ember.browser.EmberApp
import app.ember.browser.R
import app.ember.browser.UserClient
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Db
import app.ember.browser.data.DownloadMethod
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

    override fun create() {
        c = Kit.Colors(this)  // Settings page: official look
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

    /** Values may have changed while another tab was in front: rebuild from Prefs. */
    override fun onShow() {
        visible = true
        Adblock.onStatusChange(onStatus)
        if (shownOnce) { if (::col.isInitialized) { c = Kit.Colors(this); build() } }
        else shownOnce = true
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
        row(R.drawable.ic_palette, "Theme", Prefs.theme.label) { pickTheme() }
        if (Prefs.theme == Theme.GLASS) clarityRow()
        toggle(R.drawable.ic_reader, "Shrink while reading", Prefs.shrinkWhileReading) { Prefs.shrinkWhileReading = it }
        toggle(R.drawable.ic_lift_up, "Lift page above pill", Prefs.liftPage) { Prefs.liftPage = it; (act as? app.ember.browser.BrowserActivity)?.applyLift() }
        toggle(R.drawable.ic_play, "Background play & video popup", Prefs.mediaPopup) { Prefs.mediaPopup = it }
        toggle(R.drawable.ic_moon, "Dark pages", Prefs.darkPages) { Prefs.darkPages = it; (act as? app.ember.browser.BrowserActivity)?.applyDarkPagesAll() }
        toggle(R.drawable.ic_fullscreen, "Full screen", Prefs.fullscreen) { Prefs.fullscreen = it; (act as? app.ember.browser.BrowserActivity)?.applyFullscreen() }

        section()
        row(R.drawable.ic_search, "Search engine", Prefs.searchEngine.label) { pickEngine() }
        toggle(R.drawable.ic_sparkles, "Search suggestions", Prefs.searchSuggestions) { Prefs.searchSuggestions = it }
        row(R.drawable.ic_phone, "User client", UserClient.Preset.fromId(Prefs.userClientId).label) {
            UserClient.openPickerSheet(act, null) { _, _ ->
                build()
                (act as? BrowserActivity)?.applyGlobalUserClient()
            }
        }

        section()
        toggle(R.drawable.ic_shield, "Block ads & trackers", Prefs.adblockEnabled) { Prefs.adblockEnabled = it }
        toggle(R.drawable.ic_external, "Block popups", Prefs.popupBlockerEnabled) { Prefs.popupBlockerEnabled = it }
        toggle(R.drawable.ic_cookie, "Hide cookie banners", Prefs.hideCookieBanners) { Prefs.hideCookieBanners = it; Adblock.update() }
        toggle(R.drawable.ic_lock, "HTTPS first", Prefs.httpsFirst) { Prefs.httpsFirst = it }
        toggle(R.drawable.ic_eye_off, "Block third-party cookies", Prefs.blockThirdPartyCookies) { Prefs.blockThirdPartyCookies = it }
        row(R.drawable.ic_key, "Passwords", app.ember.browser.Passwords.providerName(this) ?: "Off") { app.ember.browser.Passwords.sheet(act) }
        row(R.drawable.ic_extensions, "Extensions", extSummary()) { (act as? BrowserActivity)?.openExtStore() ?: openExtensions() }
        row(R.drawable.ic_refresh, "Filter lists", listsStatus()) { filterListsSheet() }
        row(R.drawable.ic_trash, "Clear browsing data", null) { clearData() }

        section()
        row(R.drawable.ic_download, "Downloads", Prefs.downloadMethod.label) { pickDownloadMethod() }
        if (Prefs.downloadMethod != DownloadMethod.IN_APP)
            row(R.drawable.ic_external, "Default download app",
                app.ember.browser.Downloads.appLabel(this, Prefs.downloadApp) ?: "Ask every time") { pickDownloadApp() }

        section()
        toggle(R.drawable.ic_home, "Start on the home screen", Prefs.homeOnStart) { Prefs.homeOnStart = it }
        toggle(R.drawable.ic_tabs, "Restore tabs", Prefs.restoreTabs) { Prefs.restoreTabs = it }
        row(R.drawable.ic_app, "Default browser", null) { makeDefault() }
        row(R.drawable.ic_globe, "Web apps", webAppsSummary()) { openWebApps() }
        row(R.drawable.ic_sparkles, "Gesture guide", "Replay the pill tour") { (act as? BrowserActivity)?.replayGestureGuide() }

        // about: the OSIRIS mark, then one quiet line
        col.addView(Kit.text(this, "OSIRIS", 11f, c.soft, Kit.FUNKY).apply { gravity = Gravity.CENTER; letterSpacing = 0.3f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(32f) })
        col.addView(Kit.text(this, "${appVersion()} · WebView ${webViewVersion().substringBefore('.')} · What's new", 12f, c.soft).apply {
            gravity = Gravity.CENTER; alpha = 0.78f
            setPadding(dpi(16f), dpi(4f), dpi(16f), dpi(12f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); Changelog.show(act) }
        }, LinearLayout.LayoutParams(-1, -2))
        scroll.post { scroll.scrollTo(0, y) }
    }

    private fun appVersion(): String =
        runCatching { act.packageManager.getPackageInfo(act.packageName, 0).versionName }.getOrNull() ?: "?"

    private fun webAppsSummary(): String {
        val count = app.ember.browser.WebApps.decodeJson(Prefs.webAppsJson).size
        return if (count == 0) "None" else "$count installed"
    }

    private fun openWebApps() {
        val apps = app.ember.browser.WebApps.decodeJson(Prefs.webAppsJson)
        val spaces = app.ember.browser.Spaces.decodeJson(Prefs.spacesJson)
        if (apps.isEmpty()) {
            Sheet(act, "Web apps", "Open a website, hold the pill, and tap Add to Home.")
                .buttons(null, "Done") {}
                .show()
            return
        }
        val s = Sheet(act, "Web apps", "${apps.size} installed")
        val danger = 0xFFFF453A.toInt()
        val listWrap = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val resetCallbacks = ArrayList<() -> Unit>()
        var remainingCount = apps.size

        for (wa in apps) {
            val sp = app.ember.browser.Spaces.findSpace(wa.spaceId, spaces)
            val host = runCatching { android.net.Uri.parse(wa.startUrl).host?.removePrefix("www.") }.getOrNull() ?: wa.startUrl
            val sub = if (sp.isolated) "$host · ${sp.name} (isolated)" else if (sp.id != app.ember.browser.Spaces.DEFAULT_ID) "$host · ${sp.name}" else host
            val bmp = app.ember.browser.WebViewSetup.loadIconBitmap(act, wa)
            val row = LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpi(58f)
                setPadding(dpi(16f), dpi(8f), dpi(12f), dpi(8f))
                background = rounded(Color.TRANSPARENT, dp(18f))
                foreground = rippleRounded(act, c)
                setOnClickListener { Haptics.tap(it); s.dismiss(); openWebAppActions(wa, sp) }
            }
            if (bmp != null) {
                row.addView(ImageView(act).apply {
                    setImageBitmap(bmp)
                    background = rounded(c.raised, act.dp(10f))
                    clipToOutline = true
                }, LinearLayout.LayoutParams(dpi(36f), dpi(36f)))
            } else {
                row.addView(Kit.tile(act, R.drawable.ic_globe, c.raised, 36f, 10f, c.ink), LinearLayout.LayoutParams(dpi(36f), dpi(36f)))
            }
            row.addView(View(act), LinearLayout.LayoutParams(dpi(14f), 1))
            val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(Kit.text(act, wa.name, 16f, c.ink, Kit.MEDIUM))
            texts.addView(Kit.text(act, sub, 13f, c.soft), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(2f) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

            // Two-tap inline delete: trash icon -> "Confirm" pill -> deletes immediately (auto-reverts in 3s).
            var armed = false
            val delWrap = FrameLayout(act).apply {
                clipChildren = false
                clipToPadding = false
            }
            val trashIcon = ImageView(act).apply {
                setImageResource(R.drawable.ic_trash)
                setColorFilter(danger)
                setPadding(dpi(9f), dpi(9f), dpi(9f), dpi(9f))
                background = rounded(Color.TRANSPARENT, act.dp(20f))
                foreground = rippleRounded(act, c)
                contentDescription = "Remove ${wa.name}"
            }
            val confirmChip = Kit.text(act, "Confirm", 12.5f, Color.WHITE, Kit.BOLD).apply {
                gravity = Gravity.CENTER
                visibility = View.GONE
                background = rounded(danger, act.dp(999f))
                setPadding(dpi(12f), dpi(7f), dpi(12f), dpi(7f))
                contentDescription = "Confirm remove ${wa.name}"
            }
            delWrap.addView(trashIcon, FrameLayout.LayoutParams(dpi(40f), dpi(40f), Gravity.END or Gravity.CENTER_VERTICAL))
            delWrap.addView(confirmChip, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))

            val autoRevert = object : Runnable {
                override fun run() {
                    if (!armed) return
                    armed = false
                    confirmChip.animate().cancel()
                    confirmChip.visibility = View.GONE
                    trashIcon.visibility = View.VISIBLE
                    trashIcon.alpha = 0f
                    trashIcon.scaleX = 0.8f
                    trashIcon.scaleY = 0.8f
                    trashIcon.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
                }
            }
            resetCallbacks += { extMain.removeCallbacks(autoRevert); armed = false }

            val onDeleteTap: (View) -> Unit = { v ->
                if (!armed) {
                    Haptics.tick(v)
                    armed = true
                    trashIcon.visibility = View.GONE
                    confirmChip.visibility = View.VISIBLE
                    confirmChip.alpha = 0f
                    confirmChip.scaleX = 0.86f
                    confirmChip.scaleY = 0.86f
                    confirmChip.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(Kit.EASE).start()
                    extMain.removeCallbacks(autoRevert)
                    extMain.postDelayed(autoRevert, 3000L)
                } else {
                    extMain.removeCallbacks(autoRevert)
                    armed = false
                    Haptics.confirm(v)
                    deleteWebApp(wa)
                    remainingCount--
                    row.animate().alpha(0f).translationX(act.dp(24f)).setDuration(160).withEndAction {
                        listWrap.removeView(row)
                        if (remainingCount <= 0) s.dismiss()
                    }.start()
                }
            }
            trashIcon.setOnClickListener(onDeleteTap)
            confirmChip.setOnClickListener(onDeleteTap)
            row.addView(delWrap, LinearLayout.LayoutParams(-2, dpi(40f)).apply { marginStart = dpi(8f) })
            listWrap.addView(row)
        }
        s.add(listWrap)
        s.onDismiss { resetCallbacks.forEach { it() } }
        s.buttons(null, "Done") {}
        s.show()
    }

    private fun deleteWebApp(wa: app.ember.browser.WebApp) {
        val remaining = app.ember.browser.WebApps.decodeJson(Prefs.webAppsJson).filter { it.id != wa.id }
        Prefs.webAppsJson = app.ember.browser.WebApps.encodeJson(remaining)
        app.ember.browser.WebViewSetup.deleteIconFile(act, wa.id, wa.iconPath)
        app.ember.browser.WebViewSetup.disableShortcut(act, wa.id)
        build()
        toast("Removed ${wa.name}")
    }

    private fun confirmRemoveWebApp(wa: app.ember.browser.WebApp) {
        Sheet(act, "Remove ${wa.name}?", "Deletes this app from OSIRIS and disables its home-screen shortcut.")
            .buttons("Cancel", "Remove") { deleteWebApp(wa) }
            .show()
    }

    private fun openWebAppActions(wa: app.ember.browser.WebApp, sp: app.ember.browser.Space) {
        val sub = if (sp.isolated) "${sp.name} · Isolated cookies" else sp.name
        Sheet(act, wa.name, sub)
            .option("Open", "Launch in its own window", R.drawable.ic_external) {
                val i = Intent(act, app.ember.browser.WebAppActivity::class.java).apply {
                    action = app.ember.browser.WebApps.ACTION_OPEN
                    data = android.net.Uri.parse("${app.ember.browser.WebApps.SCHEME_DATA}://${wa.id}")
                    putExtra("pwa_id", wa.id)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                }
                act.startActivity(i)
            }
            .option("Pin to Home screen", "Place a shortcut on your launcher", R.drawable.ic_home) {
                val bmp = app.ember.browser.WebViewSetup.loadIconBitmap(act, wa)
                    ?: app.ember.browser.WebViewSetup.buildAdaptiveIcon(null, false, wa.name.take(1), wa.themeColor)
                val pinned = app.ember.browser.WebViewSetup.pinShortcut(act, wa, bmp)
                toast(if (pinned) "Added ${wa.name} to Home screen" else "Launcher couldn't pin shortcut")
            }
            .option("Remove app", "Delete and disable its shortcut", R.drawable.ic_trash, iconTint = 0xFFFF453A.toInt()) {
                confirmRemoveWebApp(wa)
            }
            .show()
    }

    private fun extSummary(): String {
        val list = app.ember.browser.ext.Extensions.list()
        if (list.isEmpty()) return "None"
        if (!Prefs.extensionsEnabled) return "Off"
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

    private fun listsStatus(): String {
        val on = Adblock.allLists.count { Prefs.filterListEnabled(it.id) }
        val base = "$on/${Adblock.allLists.size} on"
        return if (Adblock.status.startsWith("Updating")) "$base · Updating…" else base
    }

    /** Every inbuilt filter list with its own switch; a change recompiles the
     *  engine without (or with) that list. Cookie lists also follow the
     *  "Hide cookie banners" switch above. */
    private fun filterListsSheet() {
        val s = Sheet(act, "Filter lists",
            "Turn a list off and the engine rebuilds without it. Cookie lists also need \"Hide cookie banners\" on.")
        Adblock.allLists.forEach { l ->
            s.check(l.name, Prefs.filterListEnabled(l.id),
                if (l.cookies) "Cookie banners" else null) { on ->
                Prefs.setFilterListEnabled(l.id, on)
                Adblock.update()
                build()
            }
        }
        s.option("Update now", Adblock.status, R.drawable.ic_refresh) {
            Adblock.update(); build(); toast("Updating filter lists…")
        }
        s.show()
    }

    // ------------------------------------------------------------------ rows

    /** A new rounded group (One UI separates groups by space, not headings). */
    private fun section() {
        group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Kit.surface(this@SettingsScreen, c, Kit.R_GROUP); clipRound(dp(Kit.R_GROUP))
        }
        col.addView(group, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dpi(14f); marginEnd = dpi(14f); topMargin = dpi(14f) })
    }

    private fun baseRow(icon: Int, title: String): LinearLayout {
        val g = group!!
        if (g.childCount > 0) g.addView(View(this).apply { setBackgroundColor(c.line) },
            LinearLayout.LayoutParams(-1, dpi(1f)).apply { marginStart = dpi(72f); marginEnd = dpi(18f) })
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

    private fun row(icon: Int, title: String, value: String?, onClick: () -> Unit) {
        val r = baseRow(icon, title)
        if (!value.isNullOrEmpty()) r.addView(Kit.text(this, value, 14.5f, c.soft).apply {
            maxWidth = dpi(140f); setPadding(0, 0, dpi(6f), 0)
        })
        r.addView(Kit.icon(this, R.drawable.ic_chevron_right, c.soft, 17f))
        r.setOnClickListener { Haptics.tap(it); onClick() }
    }

    private fun toggle(icon: Int, title: String, value: Boolean, onChange: (Boolean) -> Unit) {
        val r = baseRow(icon, title)
        val sw = OSwitch(this, value, c)
        sw.onChange = onChange
        r.addView(sw)
        r.setOnClickListener { sw.toggle() }
    }

    // ------------------------------------------------------------------ pickers (bottom sheets)

    /** Glass clarity slider (Glass theme only): live preview, applies live on release. */
    private fun clarityRow() {
        val g = group!!
        if (g.childCount > 0) g.addView(View(this).apply { setBackgroundColor(c.line) },
            LinearLayout.LayoutParams(-1, 1).apply { marginStart = dpi(72f); marginEnd = dpi(18f) })
        // layout/padding as before the seekbar fix: one row, preview + seek beside the texts
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dpi(60f)
            setPadding(dpi(16f), dpi(6f), dpi(14f), dpi(6f))
        }
        r.addView(Kit.tile(this, R.drawable.ic_palette, c.raised, 30f, 8f, c.ink), LinearLayout.LayoutParams(dpi(40f), dpi(30f)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(16f), 0, dpi(8f), 0) }
        texts.addView(Kit.text(this, "Glass clarity", 16.5f, c.ink, Kit.MEDIUM))
        val value = Kit.text(this, "${Prefs.glassClarity}%", 13f, c.soft)
        texts.addView(value, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(3f) })
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        // preview pill: dark tint + reflection follow the slider live (see Palette)
        fun previewBg(clarity: Int) = Glass(dp(1f), rim = true, clarity = clarity).apply {
            setColor(Palette.glassClear(clarity)); cornerRadius = dp(16f)
        }
        val preview = Kit.text(this, "Aa", 14f, Color.WHITE, Kit.FUNKY).apply {
            gravity = Gravity.CENTER; background = previewBg(Prefs.glassClarity)
        }
        r.addView(preview, LinearLayout.LayoutParams(dpi(54f), dpi(32f)).apply { marginEnd = dpi(10f) })
        val seek = android.widget.SeekBar(this).apply {
            max = 100; progress = Prefs.glassClarity
            contentDescription = "Glass clarity"
            progressTintList = android.content.res.ColorStateList.valueOf(Kit.sky()[1])
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setPadding(dpi(10f), 0, dpi(10f), 0)  // thumb never clips at 0 / 100
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    value.text = "$p%"; preview.background = previewBg(p)
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    val p = sb?.progress ?: return
                    if (p == Prefs.glassClarity) return
                    Prefs.glassClarity = p; EmberApp.applyTheme(this@SettingsScreen)
                    host.screenClarityChanged()  // pill + home follow now, no recreate
                    // rebuild this screen (official surface, seekbar preview follows), scroll kept
                    post { c = Kit.Colors(this@SettingsScreen); build() }
                }
            })
        }
        // 110dp wide as before; 48dp tall touch area fits the 60dp row, thumb padding keeps 0/100 unclipped
        r.addView(seek, LinearLayout.LayoutParams(dpi(110f), dpi(48f)))
        g.addView(r)
    }

    /** The looks: the swatch shows the pill on its page. */
    private fun pickTheme() {
        val s = Sheet(act, "Theme", "The pill, your tabs and every OSIRIS page follow it")
        Theme.values().forEach { t ->
            val sw = when (t) {
                Theme.BLACK -> 0xFF000000.toInt(); Theme.WHITE -> 0xFFFFFFFF.toInt()
                Theme.PAPER -> 0xFFE9D8B4.toInt(); Theme.GLASS -> Palette.glassClear(Prefs.glassClarity)
            }
            val fg = if (t == Theme.BLACK || t == Theme.GLASS) Color.WHITE else 0xFF111113.toInt()
            s.option(t.label, t.sub, R.drawable.ic_palette, sw, t == Prefs.theme, iconTint = fg) {
                if (t != Prefs.theme) { Prefs.theme = t; EmberApp.applyTheme(this); host.screenThemeChanged() }
            }
        }
        s.show()
    }

    private fun webViewVersion(): String =
        runCatching { WebView.getCurrentWebViewPackage()?.versionName ?: "?" }.getOrDefault("?")

    private fun pickDownloadMethod() {
        val s = Sheet(act, "Downloads",
            "Where files download. Blob and data files always stay in app, and incognito downloads never leave OSIRIS.")
        DownloadMethod.values().forEach { m ->
            s.option(m.label, m.sub,
                if (m == DownloadMethod.EXTERNAL) R.drawable.ic_external else R.drawable.ic_download,
                null, m == Prefs.downloadMethod) {
                Prefs.downloadMethod = m; build()
            }
        }
        s.show()
    }

    /** Which app external downloads go to directly; none = system chooser each time. */
    private fun pickDownloadApp() {
        val apps = app.ember.browser.Downloads.downloadApps(this)
        val s = Sheet(act, "Default download app",
            if (apps.isEmpty()) "No download app found on this phone. External downloads will use the system chooser, or download in app."
            else "External downloads go straight to this app, with no chooser.")
        s.option("Ask every time", "System chooser for each download", R.drawable.ic_external, null,
            Prefs.downloadApp.isEmpty() ||
                app.ember.browser.Downloads.appLabel(this, Prefs.downloadApp) == null) {
            Prefs.downloadApp = ""; build()
        }
        apps.forEach { (pkg, label) ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; minimumHeight = dpi(56f)
                setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(8f))
                background = rounded(android.graphics.Color.TRANSPARENT, dp(18f))
                foreground = rippleRounded(this@SettingsScreen, c)
                setOnClickListener { Haptics.tap(it); s.dismiss(); Prefs.downloadApp = pkg; build() }
            }
            row.addView(android.widget.ImageView(this).apply {
                runCatching { setImageDrawable(packageManager.getApplicationIcon(pkg)) }
                clipRound(dp(9f))  // app icons are not all rounded; the tile shape is ours
            }, LinearLayout.LayoutParams(dpi(34f), dpi(34f)))
            row.addView(Kit.text(this, label, 16f, c.ink, Kit.MEDIUM).apply { setPadding(dpi(14f), 0, dpi(8f), 0) },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (pkg == Prefs.downloadApp) row.addView(Kit.icon(this, R.drawable.ic_check, c.accent, 22f))
            s.add(row)
        }
        s.show()
    }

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
        val input = Kit.editText(this, "https://example.com/search?q=%s", Prefs.customSearch, 15f, c.ink, c.soft).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = rounded(c.raised, dp(18f)); setPadding(dpi(16f), 0, dpi(16f), 0)
        }
        Sheet(act, "Custom search", "Use %s where the search words go")
            .add(input, LinearLayout.LayoutParams(-1, dpi(52f)).apply { setMargins(dpi(16f), dpi(8f), dpi(16f), 0) })
            .buttons("Cancel", "Save") {
                val v = input.text.toString().trim()
                if (Prefs.isValidCustomSearch(v)) { Prefs.customSearch = v; Prefs.searchEngine = SearchEngine.CUSTOM; build() }
                else toast("Use an http(s):// address with %s")
            }.show()
    }

    private fun clearData() {
        val checked = booleanArrayOf(true, false, true)
        Sheet(act, "Clear browsing data", "Open and saved tabs, bookmarks and settings stay")
            .check("History", checked[0]) { checked[0] = it }
            .check("Cookies & site data", checked[1], "You will be signed out of websites") { checked[1] = it }
            .check("Cache", checked[2]) { checked[2] = it }
            .buttons("Cancel", "Clear") {
                if (checked[0]) Thread { Db.clearHistory() }.start()
                if (checked[1]) {
                    CookieManager.getInstance().apply { removeAllCookies(null); flush() }
                    WebStorage.getInstance().deleteAllData()
                    // Isolated Space + incognito profiles keep their own
                    // cookies: clear every profile, not just the default.
                    runCatching {
                        val store = androidx.webkit.ProfileStore.getInstance()
                        for (name in store.allProfileNames) {
                            runCatching { store.getProfile(name)?.cookieManager?.apply { removeAllCookies(null); flush() } }
                        }
                    }
                }
                if (checked[2]) runCatching { WebView(this).apply { clearCache(true); destroy() } }
                toast("Cleared")
            }.show()
    }

    @Suppress("DEPRECATION")
    private fun makeDefault() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), 1); return
            }
            if (rm != null && rm.isRoleHeld(RoleManager.ROLE_BROWSER)) { toast("OSIRIS is already your default browser"); return }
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
