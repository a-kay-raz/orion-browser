package app.ember.browser.adblock

import app.ember.browser.UserClient
import java.net.URI

/**
 * Pure-Kotlin matcher for `$popup` filter rules from EasyList, uBO, and AdGuard lists.
 *
 * `adblock-rust 0.13.6` does not implement `RequestType::Popup` (it drops `$popup` rules during
 * parsing). Keeping this matcher in pure Kotlin avoids JNI/ABI changes, compiles cleanly from the
 * same downloaded filter lists, caches as a tiny `popups-v1.txt`, and is fully JVM unit-tested.
 */
class PopupBlocker private constructor(
    private val hostBlocks: Map<String, List<Rule>>,
    private val hostAllows: Map<String, List<Rule>>,
    private val generalBlocks: List<Rule>,
    private val generalAllows: List<Rule>,
) {
    val ruleCount: Int =
        hostBlocks.values.sumOf { it.size } + hostAllows.values.sumOf { it.size } +
            generalBlocks.size + generalAllows.size

    private class Rule(
        val hostAnchor: String?,      // non-null for `||host...` rules (exact or subdomain match)
        val pathPattern: String,      // pattern after hostAnchor, or full URL pattern when hostAnchor == null
        val thirdPartyOnly: Boolean,
        val firstPartyOnly: Boolean,
        val includeDomains: List<String>,
        val excludeDomains: List<String>,
        val toIncludeDomains: List<String>,
        val toExcludeDomains: List<String>,
    ) {
        @Volatile private var regex: Regex? = null
        private val hasMeta = pathPattern.contains('*') || pathPattern.contains('^') || pathPattern.endsWith('|')

        fun matchesModifiers(targetHost: String, openerHost: String?): Boolean {
            val crossSite = openerHost != null &&
                UserClient.siteKey(targetHost) != UserClient.siteKey(openerHost)
            if (thirdPartyOnly && !crossSite) return false
            if (firstPartyOnly && crossSite) return false
            if (includeDomains.isNotEmpty() || excludeDomains.isNotEmpty()) {
                val src = openerHost ?: return false
                if (excludeDomains.any { hostMatchesPattern(src, it) }) return false
                if (includeDomains.isNotEmpty() && includeDomains.none { hostMatchesPattern(src, it) }) return false
            }
            if (toExcludeDomains.any { targetMatchesPattern(targetHost, it) }) return false
            if (toIncludeDomains.isNotEmpty() && toIncludeDomains.none { targetMatchesPattern(targetHost, it) }) return false
            return true
        }

        fun matchesUrl(urlLower: String, targetHost: String, pathAndQueryLower: String): Boolean {
            if (hostAnchor != null) {
                if (targetHost != hostAnchor && !targetHost.endsWith(".$hostAnchor")) return false
                if (pathPattern.isEmpty() || pathPattern == "^") return true
                return matchPattern(pathAndQueryLower, pathPattern, anchoredToStart = pathPattern.startsWith("^") || pathPattern.startsWith("/"))
            }
            return matchPattern(urlLower, pathPattern, anchoredToStart = false)
        }

        private fun matchPattern(haystack: String, pat: String, anchoredToStart: Boolean): Boolean {
            val cleanPat = pat.trimStart('^').let { if (it.endsWith('|')) it.dropLast(1) else it }
            if (cleanPat.isEmpty()) return true
            if (!hasMeta) {
                return if (anchoredToStart && pat.startsWith("/")) haystack.startsWith(cleanPat)
                else haystack.contains(cleanPat)
            }
            val rx = regex ?: compileAdblockPattern(pat).also { regex = it }
            return rx.containsMatchIn(haystack)
        }
    }

    /** Returns true if [targetUrl] opened from [openerUrl] matches a `$popup` block rule (and no exception). */
    fun matches(targetUrl: String, openerUrl: String?): Boolean {
        val tUri = runCatching { URI(targetUrl) }.getOrNull() ?: return false
        val tScheme = tUri.scheme?.lowercase() ?: return false
        if (tScheme != "http" && tScheme != "https") return false
        val targetHost = tUri.host?.lowercase() ?: return false
        val openerHost = openerUrl?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
        val urlLower = targetUrl.substringBefore('#').lowercase()
        val pathAndQuery = buildString {
            append(tUri.rawPath.orEmpty())
            tUri.rawQuery?.let { append('?').append(it) }
        }.lowercase()

        // Exceptions (`@@`) always win over block rules.
        if (anyMatch(hostAllows, targetHost, urlLower, pathAndQuery, openerHost)) return false
        if (generalAllows.any { it.matchesModifiers(targetHost, openerHost) && it.matchesUrl(urlLower, targetHost, pathAndQuery) }) return false

        if (anyMatch(hostBlocks, targetHost, urlLower, pathAndQuery, openerHost)) return true
        return generalBlocks.any { it.matchesModifiers(targetHost, openerHost) && it.matchesUrl(urlLower, targetHost, pathAndQuery) }
    }

    private fun anyMatch(
        map: Map<String, List<Rule>>,
        targetHost: String,
        urlLower: String,
        pathAndQuery: String,
        openerHost: String?,
    ): Boolean {
        if (map.isEmpty()) return false
        var h = targetHost
        while (true) {
            val bucket = map[h]
            if (bucket != null) {
                for (r in bucket) {
                    if (r.matchesModifiers(targetHost, openerHost) && r.matchesUrl(urlLower, targetHost, pathAndQuery)) {
                        return true
                    }
                }
            }
            val dot = h.indexOf('.')
            if (dot < 0 || dot + 1 >= h.length) break
            h = h.substring(dot + 1)
        }
        return false
    }

    companion object {
        val EMPTY = PopupBlocker(emptyMap(), emptyMap(), emptyList(), emptyList())

        /** Extract only `$popup` lines from full filter lists so the cached file stays tiny (~120 KB). */
        fun extractLines(listTexts: Iterable<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (text in listTexts) {
                for (raw in text.lineSequence()) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith('!') || line.startsWith('[')) continue
                    if (line.contains("##") || line.contains("#@#") || line.contains("#?#")) continue
                    val dollar = line.lastIndexOf('$')
                    if (dollar <= 0) continue
                    val opts = line.substring(dollar + 1).lowercase()
                    if (opts.contains("badfilter")) continue
                    if (opts.split(',').any { it.trim() == "popup" }) out += line
                }
            }
            return out.toList()
        }

        fun compile(popupLines: Iterable<String>): PopupBlocker {
            val hBlocks = HashMap<String, MutableList<Rule>>()
            val hAllows = HashMap<String, MutableList<Rule>>()
            val gBlocks = ArrayList<Rule>()
            val gAllows = ArrayList<Rule>()

            for (raw in popupLines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('!')) continue
                val isAllow = line.startsWith("@@")
                val body = if (isAllow) line.substring(2) else line
                val dollar = body.lastIndexOf('$')
                if (dollar <= 0) continue
                val patRaw = body.substring(0, dollar)
                val optsRaw = body.substring(dollar + 1)

                // Skip regex patterns to guarantee linear-time matching with zero backtracking risk.
                if (patRaw.length >= 2 && patRaw.startsWith('/') && patRaw.endsWith('/')) continue
                if (patRaw.isEmpty()) continue

                val opts = optsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (opts.none { it.equals("popup", ignoreCase = true) }) continue
                if (opts.any { it.equals("badfilter", ignoreCase = true) || it.equals("~popup", ignoreCase = true) }) continue

                var thirdOnly = false
                var firstOnly = false
                val inc = ArrayList<String>()
                val exc = ArrayList<String>()
                val toInc = ArrayList<String>()
                val toExc = ArrayList<String>()
                var unsupported = false
                for (opt in opts) {
                    val low = opt.lowercase()
                    when {
                        low == "popup" || low == "important" ||
                            low == "doc" || low == "document" ||
                            low == "frame" || low == "subdocument" ||
                            low == "xhr" || low == "xmlhttprequest" ||
                            low == "script" -> Unit
                        low == "third-party" || low == "3p" || low == "strict3p" -> thirdOnly = true
                        low == "first-party" || low == "1p" || low == "~third-party" || low == "~3p" -> firstOnly = true
                        low.startsWith("domain=") -> parseDomainList(low.substring(7), inc, exc)
                        low.startsWith("from=") -> parseDomainList(low.substring(5), inc, exc)
                        low.startsWith("to=") -> parseDomainList(low.substring(3), toInc, toExc)
                        // Fail-safe: never widen a rule by dropping an unknown/unsupported modifier.
                        else -> unsupported = true
                    }
                }
                if (unsupported) continue

                val patLower = patRaw.lowercase()
                var hostAnchor: String? = null
                var pathPat = patLower
                if (patLower.startsWith("||")) {
                    val rest = patLower.substring(2)
                    val sep = rest.indexOfFirst { it == '^' || it == '/' || it == '?' || it == ':' }
                    val candidate = if (sep < 0) rest else rest.substring(0, sep)
                    // Only index clean host anchors without wildcards.
                    if (candidate.isNotEmpty() && !candidate.contains('*') && candidate.contains('.')) {
                        hostAnchor = candidate
                        pathPat = if (sep < 0) "" else rest.substring(sep)
                    }
                }

                // Never compile a pure-wildcard rule without a positive host, `domain=`/`from=`, or `to=` anchor.
                if (hostAnchor == null && pathPat == "*" && inc.isEmpty() && toInc.isEmpty()) continue

                val rule = Rule(hostAnchor, pathPat, thirdOnly, firstOnly, inc, exc, toInc, toExc)
                if (hostAnchor != null) {
                    val target = if (isAllow) hAllows else hBlocks
                    target.getOrPut(hostAnchor) { ArrayList(2) }.add(rule)
                } else {
                    if (isAllow) gAllows.add(rule) else gBlocks.add(rule)
                }
            }
            return PopupBlocker(hBlocks, hAllows, gBlocks, gAllows)
        }

        private fun parseDomainList(raw: String, inc: MutableList<String>, exc: MutableList<String>) {
            for (d in raw.split('|')) {
                val dd = d.trim()
                if (dd.isEmpty()) continue
                if (dd.startsWith('~')) exc += dd.substring(1) else inc += dd
            }
        }

        private fun hostMatchesPattern(host: String, pattern: String): Boolean {
            if (pattern.endsWith(".*")) {
                val base = pattern.dropLast(2)
                return host.startsWith("$base.") || host.contains(".$base.")
            }
            return host == pattern || host.endsWith(".$pattern")
        }

        private fun targetMatchesPattern(host: String, pattern: String): Boolean {
            // Bare TLD in `to=` rules (e.g. `to=~com|~io|cfd`) matches any host ending in `.$tld`.
            if (!pattern.contains('.')) return host.endsWith(".$pattern")
            return hostMatchesPattern(host, pattern)
        }

        private fun compileAdblockPattern(pat: String): Regex {
            val anchoredEnd = pat.endsWith('|')
            val body = if (anchoredEnd) pat.dropLast(1) else pat
            val sb = StringBuilder()
            if (body.startsWith('/') || body.startsWith('^')) sb.append('^')
            val src = if (body.startsWith('^')) body.substring(1) else body
            for (ch in src) {
                when (ch) {
                    '*' -> sb.append(".*")
                    '^' -> sb.append("(?:[^a-z0-9_.%-]|$)")
                    else -> if (ch in "\\.+?()[]{}|$") sb.append('\\').append(ch) else sb.append(ch)
                }
            }
            if (anchoredEnd) sb.append('$')
            return Regex(sb.toString())
        }
    }
}
