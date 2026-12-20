package app.ember.browser.ext

import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Pure-Kotlin MV3 `declarativeNetRequest` static ruleset evaluator.
 *
 * Evaluates `block`, `allow`, `redirect`, and `upgradeScheme` rules from enabled
 * WebExtensions before Adblock runs — toggling an extension updates rules immediately
 * with zero native engine recompilation.
 */
object WebExtDnr {

    private const val MAX_RULES_PER_EXT = 5_000
    internal const val MAX_JSON_BYTES = 4 * 1024 * 1024

    enum class ActionType { BLOCK, ALLOW, REDIRECT, UPGRADE_SCHEME }

    data class Rule(
        val extId: String,
        val id: Int,
        val priority: Int,
        val action: ActionType,
        val redirectUrl: String? = null,
        val redirectExtensionPath: String? = null,
        val urlRegex: Regex? = null,
        val initiatorDomains: Set<String> = emptySet(),
        val excludedInitiatorDomains: Set<String> = emptySet(),
        val requestDomains: Set<String> = emptySet(),
        val excludedRequestDomains: Set<String> = emptySet(),
        val resourceTypes: Set<String> = emptySet(),
        val excludedResourceTypes: Set<String> = emptySet(),
        val domainType: String? = null, // "firstParty" | "thirdParty"
    )

    sealed class Decision {
        data object None : Decision()
        data object Allow : Decision()
        data class Block(val extId: String, val ruleId: Int) : Decision()
        data class Redirect(val extId: String, val ruleId: Int, val targetUrl: String) : Decision()
    }

    /** Load all enabled static DNR rulesets from an extension's `pkg/` directory. */
    fun loadRulesForExtension(extId: String, pkgDir: File, rulesets: List<WebExtPkg.DnrRuleset>): List<Rule> {
        if (rulesets.isEmpty()) return emptyList()
        val out = ArrayList<Rule>()
        val canonPkg = pkgDir.canonicalFile
        for (rs in rulesets) {
            if (!rs.enabled) continue
            val f = File(pkgDir, rs.path)
            val canonF = runCatching { f.canonicalFile }.getOrNull() ?: continue
            if (!canonF.path.startsWith(canonPkg.path + File.separator) || !canonF.isFile) continue
            if (canonF.length() > MAX_JSON_BYTES) continue
            val text = runCatching { canonF.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            out += parseRulesJson(extId, text, MAX_RULES_PER_EXT - out.size)
            if (out.size >= MAX_RULES_PER_EXT) break
        }
        return out
    }

    /** Parse a MV3 DNR rules JSON array string into [Rule]s. Pure Kotlin (JVM-testable). */
    fun parseRulesJson(extId: String, jsonText: String, maxRules: Int = MAX_RULES_PER_EXT): List<Rule> {
        if (maxRules <= 0) return emptyList()
        val raw = runCatching { WebExtPkg.MiniJson.parse(jsonText.trimStart('\uFEFF')) }.getOrNull() as? List<*>
            ?: return emptyList()
        val out = ArrayList<Rule>(raw.size.coerceAtMost(maxRules))
        for (entry in raw) {
            if (out.size >= maxRules) break
            val o = entry as? Map<*, *> ?: continue
            val id = (o["id"] as? Number)?.toInt() ?: continue
            val priority = (o["priority"] as? Number)?.toInt() ?: 1
            val actMap = o["action"] as? Map<*, *> ?: continue
            val actType = when (actMap["type"] as? String) {
                "block" -> ActionType.BLOCK
                "allow", "allowAllRequests" -> ActionType.ALLOW
                "redirect" -> ActionType.REDIRECT
                "upgradeScheme" -> ActionType.UPGRADE_SCHEME
                else -> continue
            }
            val redirMap = actMap["redirect"] as? Map<*, *>
            val redirUrl = redirMap?.get("url") as? String
            val redirExtPath = (redirMap?.get("extensionPath") as? String)?.trimStart('/')

            val cond = o["condition"] as? Map<*, *> ?: emptyMap<String, Any>()
            val caseSensitive = cond["isUrlFilterCaseSensitive"] as? Boolean ?: false
            val urlFilter = cond["urlFilter"] as? String
            val regexFilter = cond["regexFilter"] as? String

            val compiledRegex = when {
                !regexFilter.isNullOrEmpty() -> compileSafeRegex(regexFilter, caseSensitive) ?: continue
                !urlFilter.isNullOrEmpty() -> compileUrlFilter(urlFilter, caseSensitive)
                else -> null
            }

            val initDoms = (strSet(cond["initiatorDomains"]) + strSet(cond["domains"]))
            val exclInitDoms = (strSet(cond["excludedInitiatorDomains"]) + strSet(cond["excludedDomains"]))
            val reqDoms = strSet(cond["requestDomains"])
            val exclReqDoms = strSet(cond["excludedRequestDomains"])
            val resTypes = strSet(cond["resourceTypes"])
            val exclResTypes = strSet(cond["excludedResourceTypes"])
            val domType = (cond["domainType"] as? String)?.takeIf { it == "firstParty" || it == "thirdParty" }

            out += Rule(
                extId = extId,
                id = id,
                priority = priority,
                action = actType,
                redirectUrl = redirUrl,
                redirectExtensionPath = redirExtPath,
                urlRegex = compiledRegex,
                initiatorDomains = initDoms,
                excludedInitiatorDomains = exclInitDoms,
                requestDomains = reqDoms,
                excludedRequestDomains = exclReqDoms,
                resourceTypes = resTypes,
                excludedResourceTypes = exclResTypes,
                domainType = domType,
            )
        }
        return out
    }

    /** Evaluate [rules] against a request and return the winning MV3 decision. */
    fun evaluate(
        rules: List<Rule>,
        requestUrl: String,
        initiatorUrl: String?,
        resourceType: String,
    ): Decision {
        if (rules.isEmpty()) return Decision.None
        val reqUri = runCatching { URI(requestUrl) }.getOrNull() ?: return Decision.None
        val reqHost = reqUri.host?.lowercase(Locale.US) ?: return Decision.None
        val initHost = initiatorUrl?.let { runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() }
        val isThirdParty = initHost != null && !sameSite(reqHost, initHost)

        var best: Rule? = null
        for (r in rules) {
            if (!matchesRule(r, requestUrl, reqHost, initHost, resourceType, isThirdParty)) continue
            val prev = best
            if (prev == null ||
                r.priority > prev.priority ||
                (r.priority == prev.priority && actionRank(r.action) > actionRank(prev.action))
            ) {
                best = r
            }
        }
        val win = best ?: return Decision.None
        return when (win.action) {
            ActionType.ALLOW -> Decision.Allow
            ActionType.BLOCK -> Decision.Block(win.extId, win.id)
            ActionType.UPGRADE_SCHEME -> {
                if (requestUrl.startsWith("http://", ignoreCase = true)) {
                    Decision.Redirect(win.extId, win.id, "https://" + requestUrl.substring(7))
                } else Decision.None
            }
            ActionType.REDIRECT -> {
                val target = when {
                    !win.redirectUrl.isNullOrBlank() -> win.redirectUrl
                    !win.redirectExtensionPath.isNullOrBlank() ->
                        "https://${win.extId}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/${win.redirectExtensionPath}"
                    else -> null
                }
                if (target != null && (target.startsWith("https://", true) || target.startsWith("http://", true))) {
                    Decision.Redirect(win.extId, win.id, target)
                } else Decision.None
            }
        }
    }

    /** MV3 tie-breaking at equal priority: allow > redirect/upgradeScheme > block. */
    private fun actionRank(a: ActionType): Int = when (a) {
        ActionType.ALLOW -> 3
        ActionType.UPGRADE_SCHEME, ActionType.REDIRECT -> 2
        ActionType.BLOCK -> 1
    }

    private fun matchesRule(
        r: Rule,
        requestUrl: String,
        reqHost: String,
        initHost: String?,
        resourceType: String,
        isThirdParty: Boolean,
    ): Boolean {
        if (r.resourceTypes.isNotEmpty() && resourceType !in r.resourceTypes) return false
        if (r.excludedResourceTypes.isNotEmpty() && resourceType in r.excludedResourceTypes) return false
        if (r.domainType == "thirdParty" && !isThirdParty) return false
        if (r.domainType == "firstParty" && isThirdParty) return false
        if (r.requestDomains.isNotEmpty() && !domainMatchesAny(reqHost, r.requestDomains)) return false
        if (r.excludedRequestDomains.isNotEmpty() && domainMatchesAny(reqHost, r.excludedRequestDomains)) return false
        if (r.initiatorDomains.isNotEmpty()) {
            if (initHost == null || !domainMatchesAny(initHost, r.initiatorDomains)) return false
        }
        if (r.excludedInitiatorDomains.isNotEmpty() && initHost != null && domainMatchesAny(initHost, r.excludedInitiatorDomains)) {
            return false
        }
        if (r.urlRegex != null) {
            val hit = runCatching { r.urlRegex.containsMatchIn(TimedCharSequence(requestUrl, 25L, true)) }.getOrDefault(false)
            if (!hit) return false
        }
        return true
    }

    private fun domainMatchesAny(host: String, domains: Set<String>): Boolean =
        domains.any { d -> host == d || host.endsWith(".$d") }

    private val MULTI_PART_TLDS = setOf(
        "co.uk", "org.uk", "gov.uk", "ac.uk", "net.uk",
        "co.in", "org.in", "net.in", "gov.in", "ac.in",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "co.jp", "ne.jp", "or.jp", "go.jp", "ac.jp",
        "co.nz", "net.nz", "org.nz", "com.br", "net.br", "org.br",
        "co.za", "com.cn", "net.cn", "org.cn", "com.mx", "com.sg", "com.hk",
        "co.kr", "com.tr", "com.ar", "com.tw", "com.ua", "co.il", "co.id",
    )

    private fun registrableDomain(host: String): String {
        val parts = host.trim('.').lowercase(Locale.US).split('.')
        if (parts.size <= 2) return parts.joinToString(".")
        val last2 = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (last2 in MULTI_PART_TLDS && parts.size >= 3) {
            "${parts[parts.size - 3]}.$last2"
        } else {
            last2
        }
    }

    private fun sameSite(a: String, b: String): Boolean {
        if (a == b) return true
        val pa = a.split('.'); val pb = b.split('.')
        if (pa.size < 2 || pb.size < 2) return false
        return registrableDomain(a) == registrableDomain(b)
    }

    /** Compile MV3 `urlFilter` (`||`, `|`, `*`, `^`) into a Kotlin [Regex]. */
    internal fun compileUrlFilter(filter: String, caseSensitive: Boolean): Regex {
        var s = filter
        val sb = StringBuilder()
        if (s.startsWith("||")) {
            sb.append("^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/?#@]*\\.)?")
            s = s.substring(2)
        } else if (s.startsWith("|")) {
            sb.append("^")
            s = s.substring(1)
        }
        val anchorEnd = s.endsWith("|")
        if (anchorEnd) s = s.dropLast(1)

        for (ch in s) {
            when (ch) {
                '*' -> sb.append(".*")
                '^' -> sb.append("(?:[^a-zA-Z0-9_.%-]|$)")
                else -> sb.append(Regex.escape(ch.toString()))
            }
        }
        if (anchorEnd) sb.append("$")
        val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return Regex(sb.toString(), opts)
    }

    /** Bounds regex matching time so pathological DNR regexFilters can't stall WebView IO threads. */
    private class TimedCharSequence(
        private val inner: CharSequence,
        private val deadline: Long,
    ) : CharSequence {
        constructor(inner: CharSequence, timeoutMs: Long, isTimeout: Boolean) :
            this(inner, System.nanoTime() + timeoutMs * 1_000_000L)
        override val length: Int get() = inner.length
        override fun get(index: Int): Char {
            if (System.nanoTime() > deadline) throw IllegalStateException("Regex timeout")
            return inner[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            TimedCharSequence(inner.subSequence(startIndex, endIndex), deadline)
    }

    private fun hasNestedQuantifier(pattern: String): Boolean {
        var inClass = false
        var escaped = false
        val groupHasQuantifier = ArrayDeque<Boolean>()
        var curHasQuant = false
        for (i in pattern.indices) {
            val ch = pattern[i]
            if (escaped) { escaped = false; continue }
            if (ch == '\\') { escaped = true; continue }
            if (inClass) { if (ch == ']') inClass = false; continue }
            when (ch) {
                '[' -> inClass = true
                '(' -> { groupHasQuantifier.addLast(curHasQuant); curHasQuant = false }
                ')' -> {
                    val innerQuant = curHasQuant
                    val prevQuant = groupHasQuantifier.removeLastOrNull() ?: false
                    val next = pattern.getOrNull(i + 1)
                    if (innerQuant && (next == '+' || next == '*' || next == '{')) return true
                    curHasQuant = prevQuant || innerQuant
                }
                '+', '*', '{' -> curHasQuant = true
            }
        }
        return false
    }

    private fun compileSafeRegex(pattern: String, caseSensitive: Boolean): Regex? {
        if (pattern.length > 512 || hasNestedQuantifier(pattern)) return null
        val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return runCatching { Regex(pattern, opts) }.getOrNull()
    }

    private fun strSet(v: Any?): Set<String> =
        (v as? List<*>)?.mapNotNull { (it as? String)?.trim()?.lowercase(Locale.US)?.takeIf(String::isNotEmpty) }?.toSet().orEmpty()
}
