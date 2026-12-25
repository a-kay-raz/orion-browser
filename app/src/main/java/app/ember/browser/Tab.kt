package app.ember.browser

import android.graphics.Bitmap
import android.net.Uri
import android.util.Patterns
import android.webkit.WebView
import app.ember.browser.data.Prefs
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Process-wide monotonic tab IDs so BrowserActivity and WebAppActivity never collide in Extensions. */
object TabIds {
    private val next = AtomicLong(1L)
    fun next(): Long = next.getAndIncrement()
}

const val HOME_URL = "file:///android_asset/home.html"
/** Orion's own pages live at orion://settings, orion://history… */
const val ORION_SCHEME = "orion://"
val INTERNAL_PAGES = mapOf(
    "settings" to "Settings", "history" to "History", "bookmarks" to "Bookmarks",
    "downloads" to "Downloads", "extensions" to "Extensions",
)

class Tab(
    val id: Long,
    var url: String,
    var title: String = "",
    val incognito: Boolean = false,
    /** Tab that opened this one (back from the first page closes this tab and returns there). */
    val parentId: Long? = null,
    /** Workspace ID this tab belongs to (always defaults to [Spaces.DEFAULT_ID]). */
    var spaceId: String = Spaces.DEFAULT_ID,
) {
    var webView: WebView? = null
    /** Renderer crash timestamps (loop guard) and extension kill-switch for this tab. */
    val rendererCrashes = ArrayDeque<Long>()
    var noExtensions = false
    /** Kept at the front of the deck; "close all" leaves it. */
    var pinned = false
    /** Stable across restarts (ids are not): names this tab's saved preview. */
    var key: String = java.util.UUID.randomUUID().toString()

    // ---- history tree: where the current page was reached from ----
    /** The last page recorded in this tab (the parent of the next link you follow). */
    var trail: String? = null
    /** The next page was typed / picked (a new root), not clicked from [trail]. */
    var fresh = false
    /** The next page is back/forward: it already has its place in the tree. */
    var jump = false
    /** Opened by another app: Back at the start of its history returns to that app. */
    var fromApp = false
    /** Opened by a page (window.open / target=_blank): the opener page URL, until the popup
     *  check has passed and the redirect window has closed. Null for ordinary tabs.
     *  Volatile: the gate reads/writes these from WebView IO threads (a POST popup
     *  only reaches shouldInterceptRequest) as well as the UI thread. */
    @Volatile var popupFrom: String? = null
    /** When the popup's first allowed page started loading (0 = not landed yet). */
    @Volatile var popupLandedAt = 0L
    /** Host of that first page: a quick cross-host hop from it is still part of the popup. */
    @Volatile var popupFirstHost: String? = null
    /** Last main-frame URL the popup gate judged, so the same navigation arriving via
     *  both shouldOverrideUrlLoading and shouldInterceptRequest is judged once. */
    @Volatile var popupLastUrl: String? = null
    /** First navigation held back because the filter engine was not ready yet;
     *  judged (then loaded or the tab closed) when the engine lands. */
    @Volatile var popupPendingUrl: String? = null
    /** This tab was opened by a page script: only such a tab may window.close() itself. */
    var scriptOpened = false
    /** When this tab last opened a popup tab (popunder-swap + popup-flood guard). */
    @Volatile var lastPopupAt = 0L
    /** Back reached the start and showed home: the next Back leaves instead of looping. */
    var backedHome = false
    /** When Back last went back a page, to spot a page that bounces straight forward again. */
    var backAt = 0L
    /** Non-null while a window.open / target=_blank tab hasn't committed its first real page (for $popup blocking). */
    var popupOpenerUrl: String? = null
    /** Anchor href from `view.hitTestResult` at `onCreateWindow` time, to detect click-hijack popunders. */
    var expectedPopupUrl: String? = null
    /** Size of the video playing in this tab (0 = none / just audio), for the popup window. */
    var videoW = 0; var videoH = 0

    /** Current top-level page URL, read from WebView IO threads for adblock decisions. */
    @Volatile var pageUrl: String? = url
    /** URL of the latest main-frame request (IO threads), to tell main-document SSL errors apart from subresource ones. */
    @Volatile var mainNavUrl: String? = null
    val blocked = AtomicInteger()
    var progress = 100
    var desktop = false

    /** Site color (page theme-color, or a stable warm color per host). */
    var color: Int = 0
    /** Page background (computed body/html colour, else theme-color); null until first load. */
    var pageBg: Int? = null
    var favicon: Bitmap? = null
    /** The page's own picture (og:image), shown full-bleed in the island tile. */
    var art: Bitmap? = null
    var artUrl: String? = null
    /** Reported by the page: true when nothing under the finger is scrolled (pull-to-refresh allowed). */
    @Volatile var atTop = true
    /** True once the current document has painted its first visible frame (`onPageCommitVisible`/`onPageFinished`). */
    @Volatile var pageCommitted = false
    /** Background color reported for the page bottom edge. */
    var bottomBarColor: Int? = null
    /** Small screenshot for the tab cards. */
    var thumb: Bitmap? = null
    /** Estimated reading time of the current page, in minutes. */
    var readMinutes = 0
    /** Back/forward history of a tab whose WebView was released to save memory (restored on open). */
    var saved: android.os.Bundle? = null
    /** When the tab was last shown (least recently used tabs are put to sleep first). */
    var lastUsed = 0L
    /** Last known scroll position, saved with the session so a restart lands mid-page. */
    var scrollY = 0
    /** Scroll to re-apply once, when a tab restored from disk finishes loading its page. */
    var pendingScroll = 0
    /** Host we just switched from http:// to https:// (falls back to http if that fails). */
    var upgradedHost: String? = null
    /** The page is in reader view. */
    var reader = false
    /** Inline PDF viewer state (temp files are deleted when the tab closes). */
    var pdfFile: java.io.File? = null
    var pdfUri: Uri? = null
    var pdfName: String? = null
    var pdfSourceUrl: String? = null
    var pdfIsTemp: Boolean = false

    val host: String? get() = runCatching { Uri.parse(url).host }.getOrNull()
    val isHome get() = url == HOME_URL || url.isEmpty()
    /** Orion's own page shown in this tab ("settings", "history", "bookmarks", "downloads"), or null. */
    val internal: String? get() = if (url.startsWith(ORION_SCHEME)) url.removePrefix(ORION_SCHEME) else null
    /** The view of an [internal] page, built when the tab is first shown. */
    var screen: app.ember.browser.ui.Screen? = null
    /** The site's initial: "en.wikipedia.org" → W, "m.youtube.com" → Y (skips www/m/language prefixes). */
    val letter get() = (host?.split('.')?.let { p ->
        val skip = p.size > 2 && (p[0] == "www" || p[0] == "m" || p[0] == "mobile" || p[0].length == 2)
        (if (skip) p[1] else p[0]).firstOrNull()?.uppercaseChar()
    } ?: '•').toString()
    val displayTitle get() = when {
        isHome -> "New tab"
        title.isNotBlank() -> title
        else -> url
    }
}

object UrlUtil {
    /** Tracking junk that rides along on shared links (utm_…, fbclid, gclid, si…). */
    private val TRACKERS = Regex("^(utm_.*|fbclid|gclid|dclid|gbraid|wbraid|msclkid|yclid|twclid|ttclid|igshid|igsh|mc_cid|mc_eid|_ga|_gl|si|ref_src|ref_url|spm|share_id|mkt_tok)$", RegexOption.IGNORE_CASE)

    /** The link without tracking parameters; anything that isn't a web link comes back as is. */
    fun clean(url: String): String {
        if (!url.startsWith("http")) return url
        val u = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return url
        val names = u.queryParameterNames
        if (names.none { TRACKERS.matches(it) }) return url
        val b = u.buildUpon().clearQuery()
        names.filterNot { TRACKERS.matches(it) }.forEach { n -> u.getQueryParameters(n).forEach { b.appendQueryParameter(n, it) } }
        return b.build().toString()
    }

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

    /** Turns address-bar input into a URL: either the site the user typed, or a search. */
    fun fromInput(input: String, allowLocalSchemes: Boolean = true): String {
        val s = input.trim()
        if (s.isEmpty()) return HOME_URL
        if (s.contains(' ')) return Prefs.searchUrl(s)
        val local = allowLocalSchemes && (s.startsWith("file:", true) || s.startsWith("about:", true) ||
            s.startsWith("data:", true) || s.startsWith("javascript:", true) || s.startsWith("view-source:", true))
        if (SCHEME.containsMatchIn(s) && (s.startsWith("http:", true) || s.startsWith("https:", true) || local)) return s
        if (s.startsWith("localhost") || Patterns.IP_ADDRESS.matcher(s.substringBefore(':').substringBefore('/')).matches())
            return "http://$s"
        val hostPart = s.substringBefore('/').substringBefore('?')
        if (hostPart.contains('.') && !hostPart.endsWith('.') && Patterns.WEB_URL.matcher(s).matches()) return "https://$s"
        return Prefs.searchUrl(s)
    }

    /** What to show in the address bar for a URL (empty for the home page). */
    fun display(url: String?): String = when {
        url == null || url == HOME_URL -> ""
        else -> url
    }

    /** Pull the first URL out of shared text, if any. */
    fun firstUrl(text: String): String? {
        val m = Patterns.WEB_URL.matcher(text)
        return if (m.find()) m.group().let {
            if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it"
        } else null
    }
}
