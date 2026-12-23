package app.ember.browser.adblock

/**
 * A filter list. [trusted] = published by uBlock Origin itself, so its rules may use uBO's
 * "trusted-*" scriptlets (as in uBO). [cookies] = only used while "Hide cookie banners" is on.
 */
data class FilterList(val id: String, val name: String, val url: String, val trusted: Boolean = false, val cookies: Boolean = false)

/** Filter-list text handling and pure adblock URL helpers that need no Android (unit-tested). */
object Lists {
    private const val UBO = "https://ublockorigin.github.io/uAssets/filters"

    val allLists = listOf(
        FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt"),
        FilterList("easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt"),
        FilterList("ubo-filters", "uBlock filters", "$UBO/filters.txt", trusted = true),
        FilterList("ubo-privacy", "uBlock filters – Privacy", "$UBO/privacy.txt", trusted = true),
        FilterList("ubo-unbreak", "uBlock filters – Unbreak", "$UBO/unbreak.txt", trusted = true),
        FilterList("ubo-quick", "uBlock filters – Quick fixes", "$UBO/quick-fixes.txt", trusted = true),
        FilterList("ubo-badware", "uBlock filters – Badware risks", "$UBO/badware.txt", trusted = true),
        FilterList("ubo-annoyances", "uBlock filters – Annoyances", "$UBO/annoyances-others.txt", trusted = true),
        FilterList("adguard-mobile", "AdGuard Mobile Ads", "https://filters.adtidy.org/extension/ublock/filters/11.txt"),
        FilterList("adguard-popups", "AdGuard Popups", "https://filters.adtidy.org/extension/ublock/filters/19.txt"),
        FilterList("pgl", "Peter Lowe's list", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=1&mimetype=plaintext"),
        FilterList("ubo-cookies", "uBlock filters – Cookie notices", "$UBO/annoyances-cookies.txt", trusted = true, cookies = true),
        FilterList("easylist-cookies", "EasyList Cookie", "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", cookies = true),
    )

    /** Prefer an HTTP(S) Referer so iframe subresources match `$third-party` and frame-scoped rules accurately. */
    fun resolveSourceUrl(referer: String?, pageUrl: String?, reqUrl: String): String {
        val ref = referer?.trim()?.substringBefore('#')
        if (ref != null && (ref.startsWith("https://") || ref.startsWith("http://"))) return ref
        val page = pageUrl?.trim()?.substringBefore('#')
        if (page != null && (page.startsWith("https://") || page.startsWith("http://"))) return page
        return reqUrl
    }

    /** What Orion is, in uBO's `!#if` terms: Chromium on a phone, without Firefox-only abilities. */
    val ENV = setOf("env_chromium", "env_mobile")

    /**
     * Applies uBO's `!#if` / `!#else` / `!#endif` and `!#include` the way uBO on mobile Chromium
     * does. adblock-rust skips the directive lines but keeps every rule inside them, so without this
     * Orion would use rules meant for Safari, Firefox or uBO Lite, which break sites.
     *
     * Exception: inside an exact `!#if env_safari` block, keep ONLY regex network rules (`/.../`
     * and `@@/.../`). `adblock-rust` uses Rust's `regex` crate (no lookaheads), so it silently drops
     * uBO's lookahead-based Chromium regexes; uBO already supplies hand-unrolled lookahead-free
     * equivalents in `!#if env_safari`, while Safari-only cosmetic/scriptlet/workaround rules stay
     * excluded.
     */
    fun preprocess(text: String, depth: Int = 0, include: (String) -> String?): String {
        val out = StringBuilder(text.length)
        val stack = ArrayList<Pair<Boolean, Boolean>>() // (activeForChromium, isExactSafariBlock)
        fun on() = stack.all { it.first }
        fun safariRegexFallback() = stack.isNotEmpty() &&
            stack.last().second &&
            !stack.last().first &&
            stack.dropLast(1).all { it.first }
        for (line in text.lineSequence()) {
            when {
                line.startsWith("!#if ") -> {
                    val expr = line.substring(5).trim()
                    stack += evalCond(expr) to (expr == "env_safari")
                }
                line.startsWith("!#else") -> {
                    if (stack.isNotEmpty()) {
                        val (active, _) = stack.removeAt(stack.lastIndex)
                        stack += (!active) to false
                    }
                }
                line.startsWith("!#endif") -> { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
                line.startsWith("!#include ") -> if (on() && depth < 3) {
                    val name = line.substring(10).trim()
                    include(name)?.let { out.append(preprocess(it, depth + 1, include)).append('\n') }
                }
                on() -> out.append(line).append('\n')
                safariRegexFallback() -> {
                    val s = line.trim()
                    if (s.startsWith("/") || s.startsWith("@@/")) out.append(line).append('\n')
                }
            }
        }
        return out.toString()
    }

    /** Wrap a scriptlet bundle in an isolated IIFE providing uBO's `scriptletGlobals` object. */
    fun wrapScriptlets(script: String): String =
        if (script.isEmpty()) "" else "(function(){const scriptletGlobals={};$script\n})();"

    /** `!#if` expression: names, `!`, `&&`, `||`, parentheses. Unknown names are false, as in uBO. */
    fun evalCond(expr: String): Boolean {
        val t = Regex("!|&&|\\|\\||\\(|\\)|[A-Za-z_0-9]+").findAll(expr).map { it.value }.toList()
        var i = 0
        fun or(): Boolean {
            fun unary(): Boolean = when (val tok = t.getOrNull(i++)) {
                "!" -> !unary()
                "(" -> or().also { if (t.getOrNull(i) == ")") i++ }
                null -> false
                else -> tok in ENV
            }
            fun and(): Boolean { var v = unary(); while (t.getOrNull(i) == "&&") { i++; v = unary() && v }; return v }
            var v = and(); while (t.getOrNull(i) == "||") { i++; v = and() || v }; return v
        }
        return or()
    }
}
