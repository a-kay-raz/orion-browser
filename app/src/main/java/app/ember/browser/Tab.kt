package app.ember.browser

import android.graphics.Bitmap
import android.net.Uri
import android.util.Patterns
import android.webkit.WebView
import app.ember.browser.data.Prefs
import java.util.concurrent.atomic.AtomicInteger

const val HOME_URL = "file:///android_asset/home.html"

class Tab(
    val id: Long,
    var url: String,
    var title: String = "",
    val incognito: Boolean = false,
    /** Tab that opened this one (back from the first page closes this tab and returns there). */
    val parentId: Long? = null,
) {
    var webView: WebView? = null

    /** Current top-level page URL, read from WebView IO threads for adblock decisions. */
    @Volatile var pageUrl: String? = url
    val blocked = AtomicInteger()
    var progress = 100
    var desktop = false

    /** Site color (page theme-color, or a stable warm color per host). */
    var color: Int = 0
    var favicon: Bitmap? = null
    /** The page's own picture (og:image), shown full-bleed in the island tile. */
    var art: Bitmap? = null
    var artUrl: String? = null
    /** Reported by the page: true when nothing under the finger is scrolled (pull-to-refresh allowed). */
    @Volatile var atTop = true
    /** The page has its own buttons fixed along the bottom (nav bar, "Buy", cookie banner). */
    var bottomBar = 0
    /** Small screenshot for the tab cards. */
    var thumb: Bitmap? = null
    /** Estimated reading time of the current page, in minutes. */
    var readMinutes = 0
    /** Back/forward history of a tab whose WebView was released to save memory (restored on open). */
    var saved: android.os.Bundle? = null
    /** When the tab was last shown (least recently used tabs are put to sleep first). */
    var lastUsed = 0L
    /** Host we just switched from http:// to https:// (falls back to http if that fails). */
    var upgradedHost: String? = null
    /** The page is in reader view. */
    var reader = false

    val host: String? get() = runCatching { Uri.parse(url).host }.getOrNull()
    val isHome get() = url == HOME_URL || url.isEmpty()
    val letter get() = (host?.removePrefix("www.")?.firstOrNull()?.uppercaseChar() ?: '•').toString()
    val displayTitle get() = when {
        isHome -> "New tab"
        title.isNotBlank() -> title
        else -> url
    }
}

object UrlUtil {
    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")

    /** Turns address-bar input into a URL: either the site the user typed, or a search. */
    fun fromInput(input: String): String {
        val s = input.trim()
        if (s.isEmpty()) return HOME_URL
        if (s.contains(' ')) return Prefs.searchUrl(s)
        if (SCHEME.containsMatchIn(s) && (s.startsWith("http") || s.startsWith("file:") || s.startsWith("about:") ||
                s.startsWith("data:") || s.startsWith("javascript:") || s.startsWith("view-source:"))) return s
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
        return if (m.find()) m.group().let { if (it.startsWith("http")) it else "https://$it" } else null
    }
}
