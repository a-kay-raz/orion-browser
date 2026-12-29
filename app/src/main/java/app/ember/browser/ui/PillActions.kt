package app.ember.browser.ui

import app.ember.browser.R
import app.ember.browser.data.Prefs

internal data class PillAction(val id: String, val title: String, val icon: Int)
internal object PillActions {
    val items = listOf(
        PillAction("newtab", "New tab", R.drawable.ic_plus),
        PillAction("tabs", "Wallet", R.drawable.ic_tabs),
        PillAction("menu", "Quick Actions", R.drawable.ic_more),
        PillAction("back", "Back", R.drawable.ic_back),
        PillAction("forward", "Forward", R.drawable.ic_forward),
        PillAction("previous", "Previous tab", R.drawable.ic_chevron_down),
        PillAction("next", "Next tab", R.drawable.ic_chevron_right),
        PillAction("reload", "Reload", R.drawable.ic_reload),
        PillAction("incognito", "Incognito tab", R.drawable.ic_incognito),
        PillAction("plusmenu", "New tab menu", R.drawable.ic_grid),
        PillAction("history", "History", R.drawable.ic_history),
        PillAction("bookmarks", "Bookmarks", R.drawable.ic_bookmark),
        PillAction("bookmark", "Toggle bookmark", R.drawable.ic_star),
        PillAction("downloads", "Downloads", R.drawable.ic_download),
        PillAction("save", "Save for later", R.drawable.ic_insert),
        PillAction("share", "Share", R.drawable.ic_share),
        PillAction("copy", "Copy link", R.drawable.ic_link),
        PillAction("scan", "QR scanner", R.drawable.ic_scan),
        PillAction("find", "Find in page", R.drawable.ic_find),
        PillAction("reader", "Reader mode", R.drawable.ic_reader),
        PillAction("translate", "Translate", R.drawable.ic_translate),
        PillAction("desktop", "Desktop mode", R.drawable.ic_desktop),
        PillAction("shield", "Shield", R.drawable.ic_shield),
        PillAction("space", "Move to Space", R.drawable.ic_external),
        PillAction("settings", "Settings", R.drawable.ic_settings),
        PillAction("customize", "Customize pill", R.drawable.ic_palette)
    ).associateBy { it.id }
    val presets = linkedMapOf("OSIRIS" to "newtab,tabs,menu", "Minimal" to "menu", "Classic" to "back,forward,tabs,menu", "Power user" to "reload,bookmark,tabs,menu", "One-handed" to "menu,tabs,newtab")
    val gestures = linkedMapOf("left" to "next", "right" to "previous", "up" to "tabs", "down" to "save", "hold" to "menu", "double" to "newtab", "plusHold" to "plusmenu", "tabsHold" to "incognito")
    val wallet = listOf("history", "bookmarks", "incognito", "downloads", "settings")
    fun enabled(key: String) = Prefs.flag(key, key !in listOf("down", "double", "tabsHold"))
    fun action(key: String) = Prefs.choice(key + "Action", gestures.getValue(key))
    fun buttons() = NavigationLayout.buttons(Prefs.choice("buttons", presets.getValue("OSIRIS")), items.keys)
    fun walletButtons() = Prefs.choice("wallet", "history,bookmarks,incognito").split(',').filter { it in wallet }.distinct().take(3)
    fun run(host: IslandHost, id: String) {
        when (id) {
            "menu" -> host.islandOpenActions()
            "tabs" -> host.islandOpenTabs()
            "previous", "next" -> host.islandSwipeTab(if (id == "next") 1 else -1)
            "back", "forward" -> host.islandPageHistory(if (id == "forward") 1 else -1)
            "save" -> host.islandSwipeDown()
            "customize" -> (host as? app.ember.browser.BrowserActivity)?.let { navigationSettings(it) {} }
            else -> if (id in items) host.islandCommand(id)
        }
    }
}
