package app.ember.browser.data

import android.content.Context
import android.content.SharedPreferences
import app.ember.browser.ui.Theme

/** Search engines: name to (search URL template, suggestion URL template). %s = query. */
enum class SearchEngine(
    val label: String, val search: String, val suggest: String,
    val color: Int, val letter: String, val icon: String,
) {
    GOOGLE("Google", "https://www.google.com/search?q=%s", "https://suggestqueries.google.com/complete/search?client=firefox&q=%s",
        0xFF4285F4.toInt(), "G", "https://www.google.com/favicon.ico"),
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com/?q=%s", "https://duckduckgo.com/ac/?type=list&q=%s",
        0xFFDE5833.toInt(), "D", "https://duckduckgo.com/favicon.ico"),
    BRAVE("Brave Search", "https://search.brave.com/search?q=%s", "https://search.brave.com/api/suggest?q=%s",
        0xFFFB542B.toInt(), "B", "https://brave.com/static-assets/images/brave-favicon.png"),
    BING("Bing", "https://www.bing.com/search?q=%s", "https://api.bing.com/osjson.aspx?query=%s",
        0xFF008373.toInt(), "b", "https://www.bing.com/favicon.ico"),
    STARTPAGE("Startpage", "https://www.startpage.com/do/search?q=%s", "",
        0xFF6573FF.toInt(), "S", "https://www.startpage.com/favicon.ico"),
    CUSTOM("Custom", "", "", 0xFF8E8E93.toInt(), "🔍", "");
}

/** Where downloads go: the fast in-app engine, another app (ADM, 1DM…), or ask each time. */
enum class DownloadMethod(val label: String, val sub: String) {
    IN_APP("In app", "Fast parallel downloading inside ORION"),
    EXTERNAL("External app", "Hand the link to a download app (ADM, 1DM…)"),
    ASK("Ask every time", "Choose in app or external for each download"),
}

object Prefs {
    private lateinit var p: SharedPreferences

    fun init(c: Context) {
        p = c.getSharedPreferences("ember", Context.MODE_PRIVATE)
        // One-time fix for existing installs: "Start on the home screen" used to default
        // on, so a saved true (from ever touching that toggle) kept sending every restart
        // to the home tab even after the default changed. Force it (and tab restore) to
        // the remember-last-tab behaviour once; both toggles work normally afterwards.
        if (!p.getBoolean("lastTabFix1", false)) {
            p.edit().putBoolean("homeOnStart", false).putBoolean("restoreTabs", true)
                .putBoolean("lastTabFix1", true).commit()
        }
        // Asked again 2026-12-22 ("remember tab, restart par wahi khule"): a saved
        // homeOnStart=true / restoreTabs=false from any later toggle touch still sends
        // a restart home (or drops the tabs), so force remember-last-tab once more.
        // Both toggles work normally afterwards, as before.
        if (!p.getBoolean("lastTabFix2", false)) {
            p.edit().putBoolean("homeOnStart", false).putBoolean("restoreTabs", true)
                .putBoolean("lastTabFix2", true).commit()
        }
        // Pill position used to be per-site ("lift"/"nolift" host sets); it is one global
        // setting now, remembered on every tab/window/site. Carry the old choice over
        // once — a set "pill down" anywhere wins, else a set "pill up" — then drop the
        // per-site data so nothing stale can bring a different position back.
        if (p.contains("lift") || p.contains("nolift")) {
            val e = p.edit().remove("lift").remove("nolift")
            if (!p.contains("pillUp")) {
                val down = p.getStringSet("nolift", emptySet()).orEmpty().isNotEmpty()
                val up = p.getStringSet("lift", emptySet()).orEmpty().isNotEmpty()
                if (down || up) e.putBoolean("pillUp", !down)
            }
            e.commit()
        }
        if (!p.contains("pill.v3")) {
            val classic = !p.getBoolean("easyNavigation", true) || (!p.contains("easyNavigation") && seenVersion.isNotEmpty())
            val history = !classic && dockSwipe == "HISTORY"
            val horizontal = if (classic) pillGestures else dockSwipe != "OFF"
            p.edit().putBoolean("pill.v3", true)
                .putString("pill.buttons", if (classic) "newtab,menu" else "newtab,tabs,menu")
                .putBoolean("pill.left", horizontal).putBoolean("pill.right", horizontal)
                .putString("pill.leftAction", if (history) "forward" else "next")
                .putString("pill.rightAction", if (history) "back" else "previous")
                .putBoolean("pill.up", if (classic) pillGestures else dockUp)
                .putBoolean("pill.fan", if (classic) pillGestures else dockUp)
                .putBoolean("pill.down", !classic || pillGestures)
                .putBoolean("shrinkReading", shrinkWhileReading).apply()
        }
        // RC1 wrote both false defaults even for a fresh install. Migrate only that
        // paired baseline once; leave remapped swipes and legacy choices alone.
        if (!p.contains("readingDefaults2")) {
            val edit = p.edit().putBoolean("readingDefaults2", true)
            if (!p.contains("pill.downAction") && !flag("down") && !shrinkWhileReading && pillGestures &&
                !p.contains("easyNavigation")) {
                edit.remove("pill.down").remove("shrinkReading")
            }
            edit.apply()
        }
    }

    var searchEngine: SearchEngine
        get() = runCatching { SearchEngine.valueOf(p.getString("engine", "GOOGLE")!!) }.getOrDefault(SearchEngine.GOOGLE)
        set(v) { p.edit().putString("engine", v.name).commit() }

    /** Custom search URL with %s for the query. */
    var customSearch: String
        get() = p.getString("customSearch", "") ?: ""
        set(v) { p.edit().putString("customSearch", v).commit() }

    /** Black (default), White or Glass. Paper is temporarily disabled; fall back to Black if previously saved. Older installs with the white pill style start on White. */
    var theme: Theme
        get() = runCatching { Theme.valueOf(p.getString("theme", null) ?: if (p.getString("islandStyle2", "") == "WHITE") "WHITE" else "BLACK") }
            .getOrDefault(Theme.BLACK)
            .let { if (it == Theme.PAPER) Theme.BLACK else it }
        set(v) { p.edit().putString("theme", if (v == Theme.PAPER) Theme.BLACK.name else v.name).commit() }

    /** Glass theme clarity 0..100: navigation pill only — higher = lighter tint, halka blur. */
    var glassClarity: Int
        get() = p.getInt("glassClarity", 50).coerceIn(0, 100)
        set(v) { p.edit().putInt("glassClarity", v.coerceIn(0, 100)).commit() }

    var searchSuggestions: Boolean
        get() = p.getBoolean("suggest", true)
        set(v) { p.edit().putBoolean("suggest", v).commit() }

    var adblockEnabled: Boolean
        get() = p.getBoolean("adblock", true)
        set(v) { p.edit().putBoolean("adblock", v).commit() }

    /** Inbuilt popup/popunder blocker. Default on, as it always behaved. */
    var popupBlockerEnabled: Boolean
        get() = p.getBoolean("popupBlocker", true)
        set(v) { p.edit().putBoolean("popupBlocker", v).commit() }

    /** Filter lists the user turned off by id; empty (the default) = every list on. */
    fun filterListEnabled(id: String) = id !in p.getStringSet("filterListsOff", emptySet()).orEmpty()
    @Synchronized
    fun setFilterListEnabled(id: String, on: Boolean) {
        val s = HashSet(p.getStringSet("filterListsOff", emptySet()).orEmpty())
        if (on) s.remove(id) else s.add(id)
        p.edit().putStringSet("filterListsOff", s).commit()
    }

    var blockThirdPartyCookies: Boolean
        get() = p.getBoolean("block3pc", true)
        set(v) { p.edit().putBoolean("block3pc", v).commit() }

    /** Master extension switch: off stops every extension running and hides the store
     *  behind the "Not Baked" gate. Default off for a fresh install with none installed. */
    var extensionsEnabled: Boolean
        get() = p.getBoolean("extEnabled", false)
        set(v) { p.edit().putBoolean("extEnabled", v).commit() }

    /** One-time: this switch used to only show/hide the store while installed extensions
     *  kept running either way. Now it is the master switch, so an existing install with
     *  extensions must not have them silently stop on update — carry "they were running"
     *  over as on. Afterwards the switch is the user's, exactly as set. */
    fun migrateExtensionsMaster(hasInstalled: Boolean) {
        if (p.getBoolean("extMasterFix1", false)) return
        val e = p.edit().putBoolean("extMasterFix1", true)
        if (hasInstalled && !p.getBoolean("extEnabled", false)) e.putBoolean("extEnabled", true)
        e.commit()
    }

    /** Home screen widgets (all off by default: a clean home). They live in one swipeable stack. */
    val WIDGETS = listOf(
        "crushed" to "Ads crushed", "moon" to "Moon tonight", "note" to "Sticky note", "back" to "Jump back in", "later" to "Read later",
    )
    fun widgetOn(id: String) = p.getBoolean("w_$id", false)
    fun setWidget(id: String, on: Boolean) { p.edit().putBoolean("w_$id", on).commit() }

    /** Pages saved for later (swipe the pill down): JSON [{u, t}], newest first. */
    var readLater: List<Pair<String, String>>
        get() = runCatching {
            val a = org.json.JSONArray(p.getString("later", "[]"))
            buildList {
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val u = o.optString("u").takeIf { it.isNotEmpty() } ?: continue
                    add(u to o.optString("t"))
                }
            }
        }.getOrDefault(emptyList())
        set(v) = p.edit().putString("later", org.json.JSONArray(v.take(30).map { org.json.JSONObject().put("u", it.first).put("t", it.second) }).toString()).apply()

    /** Favourite sites pinned to the home screen: JSON [{u, t}], at most [MAX_FAVS]. */
    const val MAX_FAVS = 6
    var favs: List<Pair<String, String>>
        get() = runCatching {
            val a = org.json.JSONArray(p.getString("favs", "[]"))
            buildList {
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val u = o.optString("u").takeIf { it.isNotEmpty() } ?: continue
                    add(u to o.optString("t"))
                }
            }
        }.getOrDefault(emptyList())
        set(v) = p.edit().putString("favs", org.json.JSONArray(v.map { org.json.JSONObject().put("u", it.first).put("t", it.second) }).toString()).apply()
    private fun hostOf(u: String) = runCatching { android.net.Uri.parse(u).host?.removePrefix("www.") }.getOrNull() ?: u
    /** Pin or unpin a site (one tile per site). Returns false when the home is already full. */
    @Synchronized
    fun setFav(url: String, title: String, on: Boolean): Boolean {
        val now = favs.filter { hostOf(it.first) != hostOf(url) }
        if (on && now.size >= MAX_FAVS) return false
        favs = if (on) now + (url to title) else now
        return true
    }

    /** Start on the home screen when Orion is opened fresh (tabs are still kept).
     *  Default off: a restart returns to the tab that was current when the app was left. */
    var homeOnStart: Boolean
        get() = p.getBoolean("homeOnStart", false)
        set(v) { p.edit().putBoolean("homeOnStart", v).commit() }

    /** The version whose "What's new" was last shown ("" = never: a fresh install skips it). */
    // An absent key is the first launch after installing or upgrading to dual navigation.
    fun flag(key: String, default: Boolean = true) = !::p.isInitialized || p.getBoolean("pill.$key", default)
    fun choice(key: String, default: String) = p.getString("pill.$key", default) ?: default
    fun setFlag(key: String, value: Boolean) = p.edit().putBoolean("pill.$key", value).apply()
    fun setChoice(key: String, value: String) = p.edit().putString("pill.$key", value).apply()
    fun resetPill() {
        val edit = p.edit()
        p.all.keys.filter { it.startsWith("pill.") && it != "pill.v3" }.forEach { edit.remove(it) }
        edit.remove("dockHeight").remove("dockGap").remove("dockThreshold").remove("shrinkReading").apply()
    }

    var dockHeight: Int
        get() = p.getInt("dockHeight", 42).coerceIn(38, 54)
        set(v) = p.edit().putInt("dockHeight", v).apply()
    var dockGap: Int
        get() = p.getInt("dockGap", 6).coerceIn(2, 16)
        set(v) = p.edit().putInt("dockGap", v).apply()
    var dockSwipe: String
        get() = p.getString("dockSwipe", "TABS") ?: "TABS"
        set(v) = p.edit().putString("dockSwipe", v).apply()
    var dockUp: Boolean
        get() = p.getBoolean("dockUp", true)
        set(v) = p.edit().putBoolean("dockUp", v).apply()
    var dockThreshold: Int
        get() = p.getInt("dockThreshold", 48).coerceIn(32, 72)
        set(v) = p.edit().putInt("dockThreshold", v).apply()

    var seenVersion: String
        get() = p.getString("seenVersion", "") ?: ""
        set(v) = p.edit().putString("seenVersion", v).apply()

    /** True once initial gesture-guide seeding ran (fresh vs. upgrading user). */
    var gesturesSeeded: Boolean
        get() = p.getBoolean("gesturesSeeded", false)
        set(v) = p.edit().putBoolean("gesturesSeeded", v).apply()

    /** Per-gesture IDs the user has already seen or skipped (always copied to avoid SharedPrefs mutation). */
    var seenGestures: Set<String>
        get() = p.getStringSet("seenGestures", emptySet())?.toSet() ?: emptySet()
        set(v) = p.edit().putStringSet("seenGestures", HashSet(v)).apply()

    /** Orion always runs full screen: status and navigation bars hidden (an edge swipe shows them for a moment). */
    var fullscreen: Boolean
        get() = p.getBoolean("fullscreen", false)
        set(v) { p.edit().putBoolean("fullscreen", v).commit() }

    /** Lift webpage content above the bottom pill by default. A pill position
     *  the user set in the menu ([pillUp]) always wins over this. */
    var liftPage: Boolean
        get() = p.getBoolean("liftPage", true)
        set(v) { p.edit().putBoolean("liftPage", v).commit() }

    /** Quick actions (hold the pill) the user took out of the menu. */
    // Menu build reads this on the main thread every open; getStringSet copies
    // the set each call, so keep the parsed copy and refresh it on write.
    @Volatile private var hiddenActionsCache: Set<String>? = null
    var hiddenActions: Set<String>
        get() = hiddenActionsCache ?: (p.getStringSet("hiddenActions", emptySet())?.toSet() ?: emptySet())
            .also { hiddenActionsCache = it }
        set(v) { hiddenActionsCache = v.toSet(); p.edit().putStringSet("hiddenActions", v).commit() }

    var restoreTabs: Boolean
        get() = p.getBoolean("restoreTabs", true)
        set(v) { p.edit().putBoolean("restoreTabs", v).commit() }

    /** Auto-close untouched tabs after this many days (0 = Off). */
    var autoCloseDays: Int
        get() = p.getInt("autoCloseDays", 0) // Off by default: remember-tab wins until the user opts in
        set(v) = p.edit().putInt("autoCloseDays", v).apply()

    /** Downloads screen layout: true = horizontal rows, false = 2-column card grid. */
    var downloadsListView: Boolean
        get() = p.getBoolean("downloadsListView", false)
        set(v) { p.edit().putBoolean("downloadsListView", v).commit() }

    var savedTabs: String
        get() = p.getString("tabs", "") ?: ""
        set(v) = p.edit().putString("tabs", v).apply()

    /** Synchronous saved-tabs write for onPause: a swipe-kill from recents must not
     *  lose the session to a still-queued apply(). */
    fun commitSavedTabs(v: String) { p.edit().putString("tabs", v).commit() }

    // ---- spaces (workspaces) ----
    var spacesJson: String
        get() = p.getString("spacesJson", "") ?: ""
        set(v) = p.edit().putString("spacesJson", v).apply()

    var activeSpaceId: String
        get() = p.getString("activeSpaceId", app.ember.browser.Spaces.DEFAULT_ID) ?: app.ember.browser.Spaces.DEFAULT_ID
        set(v) = p.edit().putString("activeSpaceId", v).apply()

    var listsUpdatedAt: Long
        get() = p.getLong("listsUpdatedAt", 0)
        set(v) = p.edit().putLong("listsUpdatedAt", v).apply()

    /** Last update attempt that produced an engine, even if some lists failed: one dead
     *  list must not make every cold start re-download everything. */
    var listsAttemptAt: Long
        get() = p.getLong("listsAttemptAt", 0)
        set(v) = p.edit().putLong("listsAttemptAt", v).apply()

    /** Which lists the saved engine was built from (rebuild when the set changes). */
    var listsKey: String
        get() = p.getString("listsKey", "") ?: ""
        set(v) = p.edit().putString("listsKey", v).apply()

    /** Cookie-notice filter lists (uBO + EasyList Cookie). */
    var hideCookieBanners: Boolean
        get() = p.getBoolean("hideCookies", true)
        set(v) { p.edit().putBoolean("hideCookies", v).commit() }

    /** Sites whose CSP refused the scriptlet <script>: the app injects scriptlets there itself (LRU-capped). */
    private const val MAX_CSP_ORIGINS = 64
    val cspOrigins: Set<String>
        @Synchronized get() {
            val raw = p.getString("cspOriginsLru", null) ?: return p.getStringSet("cspOrigins", emptySet())?.toSet() ?: emptySet()
            return runCatching {
                val a = org.json.JSONArray(raw)
                LinkedHashSet<String>(a.length()).apply { for (i in 0 until a.length()) add(a.getString(i)) }
            }.getOrDefault(emptySet())
        }

    @Synchronized fun addCspOrigin(o: String) {
        val list = ArrayList(cspOrigins)
        list.remove(o)
        list.add(o)
        while (list.size > MAX_CSP_ORIGINS) list.removeAt(0)
        p.edit().putString("cspOriginsLru", org.json.JSONArray(list).toString()).remove("cspOrigins").apply()
    }

    /** Darken light pages when the phone is in dark mode. */
    var darkPages: Boolean
        get() = p.getBoolean("darkPages", false)
        set(v) { p.edit().putBoolean("darkPages", v).commit() }

    /** Try https:// first for links and addresses that say http://. */
    var httpsFirst: Boolean
        get() = p.getBoolean("httpsFirst", true)
        set(v) { p.edit().putBoolean("httpsFirst", v).commit() }

    /** Download method (Settings → Downloads). Default in-app, as before. */
    var downloadMethod: DownloadMethod
        get() = runCatching { DownloadMethod.valueOf(p.getString("downloadMethod", "IN_APP")!!) }.getOrDefault(DownloadMethod.IN_APP)
        set(v) { p.edit().putString("downloadMethod", v.name).commit() }

    /** Default external download app (package name); "" = system chooser every time. */
    var downloadApp: String
        get() = p.getString("downloadApp", "") ?: ""
        set(v) { p.edit().putString("downloadApp", v).commit() }

    /** Media keeps playing in the background with a notification, and videos pop out when you leave. */
    var mediaPopup: Boolean
        get() = p.getBoolean("mediaPopup", true)
        set(v) { p.edit().putBoolean("mediaPopup", v).commit() }

    /** Asked once for the download notification permission (Android 13+), never nagged again. */
    var askedDownloadNotifications: Boolean
        get() = p.getBoolean("askedDownloadNotif", false)
        set(v) = p.edit().putBoolean("askedDownloadNotif", v).apply()

    /** Asked once for the media notification permission (Android 13+), never nagged again. */
    var askedNotifications: Boolean
        get() = p.getBoolean("askedNotif", false)
        set(v) = p.edit().putBoolean("askedNotif", v).apply()
    var askedMediaNotifications: Boolean
        get() = p.getBoolean("askedMediaNotif", false)
        set(v) = p.edit().putBoolean("askedMediaNotif", v).apply()

    /** The pill shrinks out of the way while you scroll down a page.
     *  Cached: the scroll handler reads this on every scroll event, and a
     *  SharedPreferences lookup is a synchronized map hit each time. */
    @Volatile private var shrinkCache: Boolean? = null
    var shrinkWhileReading: Boolean
        get() = shrinkCache ?: p.getBoolean("shrinkReading", true).also { shrinkCache = it }
        set(v) { shrinkCache = v; p.edit().putBoolean("shrinkReading", v).commit() }

    /** Allow horizontal/vertical swipe and pull gestures on the bottom pill (tap & hold remain active). */
    var pillGestures: Boolean
        get() = p.getBoolean("pillGestures", true)
        set(v) = p.edit().putBoolean("pillGestures", v).apply()

    /** Translate target language (ISO code); empty = the phone's language. */
    var translateTo: String
        get() = p.getString("translateTo", "") ?: ""
        set(v) = p.edit().putString("translateTo", v).apply()

    /** The last link another app opened in Orion (to tell a replayed launch link from a new one). */
    var lastLink: String
        get() = p.getString("lastLink", "") ?: ""
        set(v) = p.edit().putString("lastLink", v).apply()

    var totalBlocked: Long
        get() = p.getLong("totalBlocked", 0)
        set(v) = p.edit().putLong("totalBlocked", v).apply()

    // ---- per-site settings (host based) ----
    private fun hostSet(key: String): Set<String> = p.getStringSet(key, emptySet()).orEmpty()
    @Synchronized
    private fun toggleHost(key: String, host: String, on: Boolean) {
        val s = HashSet(hostSet(key))
        if (on) s.add(host) else s.remove(host)
        p.edit().putStringSet(key, s).commit()
    }

    // www.x and x are the same site for the per-site toggle: store/check without the
    // leading "www." only (other subdomains stay distinct).
    private fun normHost(h: String) = h.lowercase().removePrefix("www.")
    // Checked twice per subresource request on the IO thread; the raw pref
    // read copies the whole set and re-normalizes every entry each time.
    // Cache the normalized set once, refresh it on write.
    @Volatile private var abOffCache: Set<String>? = null
    private fun abOff(): Set<String> = abOffCache
        ?: hostSet("abOff").mapTo(HashSet()) { normHost(it) }.also { abOffCache = it }
    fun isAdblockDisabledFor(host: String?) =
        host != null && normHost(host) in abOff()
    fun setAdblockDisabledFor(host: String, disabled: Boolean) {
        val s = HashSet(hostSet("abOff"))
        s.removeAll { normHost(it) == normHost(host) } // also drops a legacy www. entry
        if (disabled) s.add(normHost(host))
        abOffCache = s.mapTo(HashSet()) { normHost(it) }
        p.edit().putStringSet("abOff", s).commit()
    }

    /** Site permissions the user allowed (kind: cam / mic / geo / drm), remembered per site. */
    fun permAllowed(host: String?, kind: String) = host != null && host in hostSet("perm_$kind")
    fun allowPerm(host: String, kind: String) = toggleHost("perm_$kind", host, true)

    private fun desktopBase(host: String) =
        app.ember.browser.UserClient.siteKey(host)

    fun isDesktopFor(host: String?): Boolean {
        if (host == null) return false
        val s = hostSet("desktop")
        return host in s || host.lowercase(java.util.Locale.US) in s || desktopBase(host) in s
    }

    fun setDesktopFor(host: String, on: Boolean) {
        val base = desktopBase(host)
        val raw = host.lowercase(java.util.Locale.US)
        toggleHost("desktop", base, on)
        if (!on) {
            if (host != base) toggleHost("desktop", host, false)
            if (raw != base && raw != host) toggleHost("desktop", raw, false)
        }
    }

    /** Global User client preset ID (see [app.ember.browser.UserClient.Preset]). */
    var userClientId: String
        get() = p.getString("userClient", "default") ?: "default"
        set(v) { p.edit().putString("userClient", v).commit() }

    /** Global custom User-Agent string when [userClientId] == "custom". */
    var customUserAgent: String
        get() = p.getString("customUa", "") ?: ""
        set(v) { p.edit().putString("customUa", v).commit() }

    /** Per-site User client override (null = use global [userClientId]). */
    fun userClientFor(host: String?): String? {
        if (host == null) return null
        return p.getString("ua_${desktopBase(host)}", null) ?: p.getString("ua_$host", null)
    }

    fun setUserClientFor(host: String, id: String?) {
        val base = desktopBase(host)
        val e = p.edit()
        if (id == null) {
            e.remove("ua_$base").remove("ua_$host")
        } else {
            e.putString("ua_$base", id)
        }
        e.commit()
    }

    fun customUserAgentFor(host: String?): String? {
        if (host == null) return null
        return p.getString("uac_${desktopBase(host)}", null) ?: p.getString("uac_$host", null)
    }

    fun setCustomUserAgentFor(host: String, ua: String?) {
        val base = desktopBase(host)
        val e = p.edit()
        if (ua.isNullOrBlank()) {
            e.remove("uac_$base").remove("uac_$host")
        } else {
            e.putString("uac_$base", ua)
        }
        e.commit()
    }

    /** Global pill position the user set: true = pill up, false = pill down, null = auto
     *  (never set — docked, collapsing while reading). One setting for every tab, window
     *  and site, incognito included; committed so it survives an immediate kill/restart. */
    var pillUp: Boolean?
        get() = if (p.contains("pillUp")) p.getBoolean("pillUp", true) else null
        set(v) {
            val e = p.edit()
            if (v == null) e.remove("pillUp") else e.putBoolean("pillUp", v)
            e.commit()
        }

    /** Per-site override for making room above the island: true = always, false = never, null = auto.
     *  Only consulted while the global [pillUp] position was never set. */
    fun liftFor(host: String?): Boolean? = when {
        host == null -> null
        host in hostSet("lift") -> true
        host in hostSet("nolift") -> false
        else -> null
    }
    fun setLiftFor(host: String, v: Boolean) { toggleHost("lift", host, v); toggleHost("nolift", host, !v) }

    /** Text size per site, in percent (100 = the site's own). */
    fun textZoomFor(host: String?): Int = if (host == null) 100 else p.getInt("zoom_$host", 100)
    fun setTextZoomFor(host: String, pct: Int) {
        if (pct == 100) p.edit().remove("zoom_$host").commit() else p.edit().putInt("zoom_$host", pct).commit()
    }

    /** Hosts where https:// didn't work, so Orion stays on http:// there. */
    fun isHttpOnly(host: String?) = host != null && host in hostSet("httpOnly")
    fun setHttpOnly(host: String) = toggleHost("httpOnly", host, true)

    /** Per-extension user consent for `@connect`-omitted cross-origin XHR targets (true=allow, false=deny, null=ask). */
    fun extConnectDecision(extId: String, host: String): Boolean? {
        if (!::p.isInitialized) return null
        val key = "ext_conn|$extId|${host.lowercase(java.util.Locale.US)}"
        return if (p.contains(key)) p.getBoolean(key, false) else null
    }

    fun setExtConnectDecision(extId: String, host: String, allow: Boolean) {
        if (!::p.isInitialized) return
        p.edit().putBoolean("ext_conn|$extId|${host.lowercase(java.util.Locale.US)}", allow).apply()
    }

    fun clearExtConnectDecisions(extId: String) {
        if (!::p.isInitialized) return
        val prefix = "ext_conn|$extId|"
        val e = p.edit()
        for (k in p.all.keys) if (k.startsWith(prefix)) e.remove(k)
        e.apply()
    }

    /** Installed standalone web apps (PWAs) serialized via [app.ember.browser.WebApps]. */
    var webAppsJson: String
        get() = p.getString("webAppsJson", "") ?: ""
        set(v) = p.edit().putString("webAppsJson", v).apply()

    /** Home screen clock style and sticky note, shared across tabs/Spaces and safe from site-data clears. */
    var homeClock: String
        get() = p.getString("homeClock", "") ?: ""
        set(v) = p.edit().putString("homeClock", v).apply()

    var homeNote: String
        get() = p.getString("homeNote", "") ?: ""
        set(v) = p.edit().putString("homeNote", v).apply()

    fun isValidCustomSearch(raw: String): Boolean {
        val v = raw.trim()
        if (!v.contains("%s")) return false
        if (!v.startsWith("http://", ignoreCase = true) && !v.startsWith("https://", ignoreCase = true)) return false
        val uri = runCatching { java.net.URI(v.replace("%s", "q")) }.getOrNull() ?: return false
        return !uri.host.isNullOrBlank()
    }

    fun searchUrl(query: String): String {
        val enc = java.net.URLEncoder.encode(query, "UTF-8")
        val tpl = if (searchEngine == SearchEngine.CUSTOM && isValidCustomSearch(customSearch)) customSearch.trim()
        else if (searchEngine == SearchEngine.CUSTOM) SearchEngine.GOOGLE.search
        else searchEngine.search
        return tpl.replace("%s", enc)
    }
}
