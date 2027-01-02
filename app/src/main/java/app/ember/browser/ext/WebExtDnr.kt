package app.ember.browser.ext

import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Pure-Kotlin MV3 `declarativeNetRequest` static ruleset evaluator.
 *
 * Evaluates `block`, `allow`, `allowAllRequests`, `redirect`, `upgradeScheme`, and
 * `modifyHeaders` rules from enabled WebExtensions before Adblock runs — toggling an
 * extension updates rules immediately with zero native engine recompilation.
 */
object WebExtDnr {

    // uBO Lite class extensions ship tens of thousands of static rules; the old 5k cap
    // silently kept only the first ruleset(s). Indexing below keeps evaluation fast.
    const val MAX_RULES_PER_EXT = 60_000
    // Aligned with WebExtPkg single-file cap; big rulesets pass 4 MB and were silently skipped.
    internal const val MAX_JSON_BYTES = 64 * 1024 * 1024

    enum class ActionType { BLOCK, ALLOW, ALLOW_ALL, REDIRECT, UPGRADE_SCHEME, MODIFY_HEADERS }

    /** One `modifyHeaders` header operation; [operation] is "set", "remove", or "append". */
    data class HeaderOp(
        val header: String,
        val operation: String,
        val value: String? = null,
    )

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
        /** Chrome 145 `topDomains`: match only under these top-frame domains. */
        val topDomains: Set<String> = emptySet(),
        val excludedTopDomains: Set<String> = emptySet(),
        val requestDomains: Set<String> = emptySet(),
        val excludedRequestDomains: Set<String> = emptySet(),
        val resourceTypes: Set<String> = emptySet(),
        val excludedResourceTypes: Set<String> = emptySet(),
        val domainType: String? = null, // "firstParty" | "thirdParty"
        val rulesetId: String = "_dynamic",
        val requestMethods: Set<String> = emptySet(),
        val excludedRequestMethods: Set<String> = emptySet(),
        val tabIds: Set<Int> = emptySet(),
        val excludedTabIds: Set<Int> = emptySet(),
        val redirectRegexSubstitution: String? = null,
        /** `redirect.transform` parts (scheme/host/port/path/query/fragment + param ops). */
        val redirectTransform: Map<String, Any?>? = null,
        val indexHost: String? = null,
        val requestHeaderOps: List<HeaderOp> = emptyList(),
        val responseHeaderOps: List<HeaderOp> = emptyList(),
        /** Longest literal run of the urlFilter: cheap pre-check before regex (most
         *  generic rules die here instead of regex-scanning every request). */
        val requiredLiteral: String? = null,
        /** Hash of the literal's first 4 chars: gram-set pre-check before the
         *  substring scan, so thousands of generic rules die on one hash
         *  lookup instead of scanning the whole URL each. */
        val literalGram: Int = 0,
        /** urlFilter-compiled regex (bounded pattern): match on the plain
         *  String instead of the timed CharSequence wrapper, which defeats
         *  the regex engine's fast paths. regexFilter keeps the wrapper. */
        val plainUrlRegex: Boolean = false,
    )

    /** Rules bucketed so a request only regex-checks plausible candidates, not all 30k. */
    class IndexedRules(val all: List<Rule>) {
        val extIds: Set<String> = all.mapTo(HashSet()) { it.extId }
        val hasLiteralRules: Boolean = all.any { it.requiredLiteral != null }
        /** Decision cache living with this index: a rules reload builds a
         *  fresh index, so no stale decision can outlive its rules. Only
         *  complete scans are cached (never a deadline-cut partial). */
        val decisionCache = object : LinkedHashMap<String, Decision>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Decision>) = size > 2048
        }
        val always = ArrayList<Rule>()
        val byRequestHost = HashMap<String, MutableList<Rule>>()
        val byInitiatorHost = HashMap<String, MutableList<Rule>>()
        init {
            for (r in all) {
                when {
                    r.requestDomains.isNotEmpty() ->
                        for (d in r.requestDomains) byRequestHost.getOrPut(d) { ArrayList() } += r
                    r.indexHost != null ->
                        byRequestHost.getOrPut(r.indexHost) { ArrayList() } += r
                    r.initiatorDomains.isNotEmpty() ->
                        for (d in r.initiatorDomains) byInitiatorHost.getOrPut(d) { ArrayList() } += r
                    else -> always += r
                }
            }
        }
        /** Host buckets first, always-bucket last: the evaluation budget must
         *  never expire inside thousands of generic rules before reaching the
         *  specific ||host block rule. Buckets deduped by identity. */
        fun forEachCandidate(reqHost: String, initHost: String?, fn: (Rule) -> Boolean) {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Rule, Boolean>())
            var h: String? = reqHost
            while (h != null) {
                byRequestHost[h]?.let { bucket ->
                    for (r in bucket) if (seen.add(r) && !fn(r)) return
                }
                val dot = h.indexOf('.')
                h = if (dot < 0) null else h.substring(dot + 1).takeIf { it.isNotEmpty() }
            }
            var i: String? = initHost
            while (i != null) {
                byInitiatorHost[i]?.let { bucket ->
                    for (r in bucket) if (seen.add(r) && !fn(r)) return
                }
                val dot = i.indexOf('.')
                i = if (dot < 0) null else i.substring(dot + 1).takeIf { it.isNotEmpty() }
            }
            for (r in always) if (!fn(r)) return
        }
    }

    sealed class Decision {
        data object None : Decision()

        /**
         * [allRequests] = an `allowAllRequests` rule won: when that happens on a
         * main_frame/sub_frame request the host also allows the frame's subresources.
         */
        data class Allow(
            val extId: String,
            val ruleId: Int,
            val rulesetId: String = "_dynamic",
            val allRequests: Boolean = false,
        ) : Decision()
        data class Block(val extId: String, val ruleId: Int, val rulesetId: String = "_dynamic") : Decision()
        data class Redirect(val extId: String, val ruleId: Int, val targetUrl: String, val rulesetId: String = "_dynamic") : Decision()
        data class ModifyHeaders(
            val extId: String,
            val ruleId: Int,
            val rulesetId: String = "_dynamic",
            val requestHeaders: List<HeaderOp> = emptyList(),
            val responseHeaders: List<HeaderOp> = emptyList(),
        ) : Decision()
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
            out += parseRulesJson(extId, text, MAX_RULES_PER_EXT - out.size, rs.id)
            if (out.size >= MAX_RULES_PER_EXT) break
        }
        return out
    }

    /** Parse a MV3 DNR rules JSON array string into [Rule]s. Pure Kotlin (JVM-testable). */
    fun parseRulesJson(extId: String, jsonText: String, maxRules: Int = MAX_RULES_PER_EXT, rulesetId: String = "_dynamic"): List<Rule> {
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
                "allow" -> ActionType.ALLOW
                "allowAllRequests" -> ActionType.ALLOW_ALL
                "redirect" -> ActionType.REDIRECT
                "upgradeScheme" -> ActionType.UPGRADE_SCHEME
                "modifyHeaders" -> ActionType.MODIFY_HEADERS
                else -> continue
            }
            val redirMap = actMap["redirect"] as? Map<*, *>
            val redirUrl = redirMap?.get("url") as? String
            val redirRegexSub = redirMap?.get("regexSubstitution") as? String
            val redirExtPath = (redirMap?.get("extensionPath") as? String)?.trimStart('/')
            @Suppress("UNCHECKED_CAST")
            val redirTransform = redirMap?.get("transform") as? Map<String, Any?>

            val cond = o["condition"] as? Map<*, *> ?: emptyMap<String, Any>()
            val caseSensitive = cond["isUrlFilterCaseSensitive"] as? Boolean ?: false
            val urlFilter = cond["urlFilter"] as? String
            val regexFilter = cond["regexFilter"] as? String

            val compiledRegex = when {
                !regexFilter.isNullOrEmpty() -> compileSafeRegex(regexFilter, caseSensitive) ?: continue
                !urlFilter.isNullOrEmpty() ->
                    runCatching { compileUrlFilter(urlFilter, caseSensitive) }.getOrNull() ?: continue
                else -> null
            }

            val initDoms = (strSet(cond["initiatorDomains"]) + strSet(cond["domains"]))
            val exclInitDoms = (strSet(cond["excludedInitiatorDomains"]) + strSet(cond["excludedDomains"]))
            val topDoms = strSet(cond["topDomains"])
            val exclTopDoms = strSet(cond["excludedTopDomains"])
            val reqDoms = strSet(cond["requestDomains"])
            val exclReqDoms = strSet(cond["excludedRequestDomains"])
            val resTypes = strSet(cond["resourceTypes"])
            val exclResTypes = strSet(cond["excludedResourceTypes"])
            val domType = (cond["domainType"] as? String)?.takeIf { it == "firstParty" || it == "thirdParty" }
            val reqMethods = strSet(cond["requestMethods"])
            val exclReqMethods = strSet(cond["excludedRequestMethods"])
            fun intSet(v: Any?): Set<Int> =
                (v as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }?.toSet().orEmpty()
            val requiredLiteral = urlFilter?.let { f ->
                f.split('*', '^', '|').maxByOrNull { it.length }
                    ?.takeIf { it.length >= 4 }?.lowercase(Locale.US)
            }
            val indexHost = urlFilter?.takeIf { it.startsWith("||") }?.let { f ->
                val host = f.substring(2).takeWhile { it !in "^/*:|" }.lowercase(Locale.US)
                host.takeIf { it.contains('.') && '*' !in it }
            }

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
                topDomains = topDoms,
                excludedTopDomains = exclTopDoms,
                requestDomains = reqDoms,
                excludedRequestDomains = exclReqDoms,
                resourceTypes = resTypes,
                excludedResourceTypes = exclResTypes,
                domainType = domType,
                rulesetId = rulesetId,
                requestMethods = reqMethods,
                excludedRequestMethods = exclReqMethods,
                tabIds = intSet(cond["tabIds"]),
                excludedTabIds = intSet(cond["excludedTabIds"]),
                redirectRegexSubstitution = redirRegexSub,
                redirectTransform = redirTransform,
                indexHost = indexHost,
                requestHeaderOps = headerOps(actMap["requestHeaders"]),
                responseHeaderOps = headerOps(actMap["responseHeaders"]),
                requiredLiteral = requiredLiteral,
                literalGram = requiredLiteral?.let { gramHash(it, 0) } ?: 0,
                plainUrlRegex = regexFilter.isNullOrEmpty() && !urlFilter.isNullOrEmpty() &&
                    urlFilter.count { it == '*' } <= 2,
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
        method: String? = null,
        tabId: Int = -1,
    ): Decision = evaluate(IndexedRules(rules), requestUrl, initiatorUrl, resourceType, method, tabId)

    fun evaluate(
        index: IndexedRules,
        requestUrl: String,
        initiatorUrl: String?,
        resourceType: String,
        method: String? = null,
        tabId: Int = -1,
        /** Top-frame URL for `topDomains` conditions; defaults to the initiator. */
        topUrl: String? = null,
        extAllowed: (String) -> Boolean = { true },
    ): Decision {
        if (index.all.isEmpty()) return Decision.None
        val reqUri = runCatching { URI(requestUrl) }.getOrNull() ?: return Decision.None
        // URI.host is null for underscore hosts; parse the authority manually
        // so those requests are still judged instead of skipping all DNR.
        val reqHost = reqUri.host?.lowercase(Locale.US)
            ?: authorityHost(requestUrl) ?: return Decision.None
        val initHost = initiatorUrl?.let {
            runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() ?: authorityHost(it)
        }
        val topHost = (topUrl ?: initiatorUrl)?.let {
            runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() ?: authorityHost(it)
        }
        val isThirdParty = initHost != null && !sameSite(reqHost, initHost)

        // extAllowed is per-extension, not per-rule: the caller's lambda
        // parses page/site URLs, and calling it for every one of tens of
        // thousands of candidate rules was the whole DNR cost (~39ms per
        // request on device, burning the full budget every time).
        val allowed = HashMap<String, Boolean>(index.extIds.size)
        for (id in index.extIds) allowed[id] = extAllowed(id)
        val cacheKey = buildString {
            append(requestUrl).append('\u0001').append(resourceType).append('\u0001')
            append(method).append('\u0001').append(tabId).append('\u0001')
            append(initHost).append('\u0001').append(topHost).append('\u0001')
            for (id in index.extIds) if (allowed[id] == true) append(id).append(',')
        }
        synchronized(index.decisionCache) { index.decisionCache[cacheKey] }?.let { return it }
        val matched = ArrayList<Rule>()
        val urlLower = requestUrl.lowercase(Locale.US)
        val grams: Set<Int>? = if (index.hasLiteralRules && urlLower.length >= 4) {
            val set = HashSet<Int>(urlLower.length * 2)
            for (i in 0..urlLower.length - 4) set += gramHash(urlLower, i)
            set
        } else null
        val methodLower = method?.lowercase(Locale.US)
        var scanComplete = true
        // Hard budget: a pathological ruleset must never stall page load. On
        // expiry the best decision found so far wins; the request proceeds.
        val deadline = System.nanoTime() + 40_000_000L
        var checked = 0
        index.forEachCandidate(reqHost, initHost) { r ->
            if (allowed[r.extId] != true) return@forEachCandidate true
            if ((++checked and 0xF) == 0 && System.nanoTime() > deadline) {
                scanComplete = false
                return@forEachCandidate false
            }
            if (r.requiredLiteral != null) {
                if (grams != null && r.literalGram !in grams) return@forEachCandidate true
                if (r.requiredLiteral !in urlLower) return@forEachCandidate true
            }
            if (matchesRule(r, requestUrl, reqHost, initHost, resourceType, isThirdParty, methodLower, tabId, deadline, topHost)) {
                matched += r
            }
            true
        }
        fun finish(d: Decision): Decision {
            if (scanComplete) synchronized(index.decisionCache) { index.decisionCache[cacheKey] = d }
            return d
        }
        if (matched.isEmpty()) return finish(Decision.None)
        // Highest priority first; action rank breaks ties. An invalid winner
        // (upgradeScheme on https, redirect with no usable target) falls
        // through to the next rule instead of suppressing the whole decision.
        val ordered = matched.sortedWith(
            compareByDescending<Rule> { it.priority }.thenByDescending { actionRank(it.action) },
        )
        val modifyRules = ordered.filter { it.action == ActionType.MODIFY_HEADERS }
        val modifyMax = modifyRules.maxOfOrNull { it.priority }
        for (win in ordered) {
            if (win.action == ActionType.MODIFY_HEADERS) {
                // All matching modifyHeaders combine (priority order, later wins
                // per header in the host's applyHeaderOps), unless a stronger
                // non-modify rule already won above.
                val ops = modifyRules.sortedBy { it.priority }
                return finish(Decision.ModifyHeaders(
                    win.extId, win.id, win.rulesetId,
                    ops.flatMap { it.requestHeaderOps },
                    ops.flatMap { it.responseHeaderOps },
                ))
            }
            // A modifyHeaders rule outranking this winner applies instead.
            if (modifyMax != null && modifyMax > win.priority) continue
            val decision = when (win.action) {
                ActionType.ALLOW -> Decision.Allow(win.extId, win.id, win.rulesetId)
                ActionType.ALLOW_ALL -> Decision.Allow(win.extId, win.id, win.rulesetId, allRequests = true)
                ActionType.BLOCK -> Decision.Block(win.extId, win.id, win.rulesetId)
                ActionType.UPGRADE_SCHEME -> {
                    if (requestUrl.startsWith("http://", ignoreCase = true)) {
                        Decision.Redirect(win.extId, win.id, "https://" + requestUrl.substring(7), win.rulesetId)
                    } else null
                }
                ActionType.REDIRECT -> {
                    val target = when {
                        win.redirectTransform != null -> applyTransform(requestUrl, win.redirectTransform)
                        !win.redirectRegexSubstitution.isNullOrBlank() && win.urlRegex != null -> {
                            val m = runCatching {
                                win.urlRegex.find(TimedCharSequence(requestUrl, deadline))
                            }.getOrNull()
                            if (m == null) null else win.redirectRegexSubstitution.replace(Regex("\\\\(\\d)")) { g ->
                                m.groupValues.getOrNull(g.groupValues[1].toInt()) ?: ""
                            }
                        }
                        !win.redirectUrl.isNullOrBlank() -> win.redirectUrl
                        !win.redirectExtensionPath.isNullOrBlank() ->
                            "https://${win.extId}${ExtMeta.EXT_VIRTUAL_HOST_SUFFIX}/${win.redirectExtensionPath}"
                        else -> null
                    }
                    if (target != null && (target.startsWith("https://", true) || target.startsWith("http://", true))) {
                        Decision.Redirect(win.extId, win.id, target, win.rulesetId)
                    } else null
                }
                ActionType.MODIFY_HEADERS -> null // handled above
            }
            if (decision != null) return finish(decision)
        }
        // Only modifyHeaders matched but a stronger invalid winner suppressed
        // them in the loop: they still apply.
        if (modifyRules.isNotEmpty()) {
            val ops = modifyRules.sortedBy { it.priority }
            val win = ops.last()
            return finish(Decision.ModifyHeaders(
                win.extId, win.id, win.rulesetId,
                ops.flatMap { it.requestHeaderOps },
                ops.flatMap { it.responseHeaderOps },
            ))
        }
        return finish(Decision.None)
    }

    /** Apply a DNR `redirect.transform` to [requestUrl]; null when unusable. */
    private fun applyTransform(requestUrl: String, t: Map<String, Any?>): String? = runCatching {
        val u = URI(requestUrl)
        val scheme = (t["scheme"] as? String)?.takeIf(String::isNotBlank) ?: u.scheme ?: return null
        val host = (t["host"] as? String)?.takeIf(String::isNotBlank) ?: u.host ?: return null
        val port = (t["port"] as? String)?.toIntOrNull() ?: u.port
        var path = (t["path"] as? String) ?: u.rawPath ?: "/"
        if (!path.startsWith("/")) path = "/$path"
        var query = (t["query"] as? String)?.removePrefix("?") ?: u.rawQuery
        @Suppress("UNCHECKED_CAST")
        val qt = t["queryTransform"] as? Map<String, Any?>
        if (qt != null) {
            val params = LinkedHashMap<String, String?>()
            query?.split('&')?.filter(String::isNotEmpty)?.forEach { pair ->
                params[pair.substringBefore('=')] = pair.substringAfter('=', "").takeIf { '=' in pair }
            }
            (qt["removeParams"] as? List<*>)?.forEach { (it as? String)?.let(params::remove) }
            (qt["addOrReplaceParams"] as? List<*>)?.forEach { entry ->
                val m = entry as? Map<*, *> ?: return@forEach
                val k = m["key"] as? String ?: return@forEach
                params[k] = m["value"] as? String
            }
            query = params.entries.joinToString("&") { (k, v) -> if (v == null) k else "$k=$v" }
                .takeIf(String::isNotEmpty)
        }
        val fragment = (t["fragment"] as? String)?.removePrefix("#") ?: u.rawFragment
        buildString {
            append(scheme).append("://").append(host)
            if (port > 0) append(':').append(port)
            append(path)
            if (!query.isNullOrEmpty()) append('?').append(query)
            if (!fragment.isNullOrEmpty()) append('#').append(fragment)
        }
    }.getOrNull()

    /**
     * Tie-breaking at equal priority: allowAllRequests > allow > redirect/upgradeScheme >
     * block > modifyHeaders. Single-decision model: a winning block/allow drops a
     * same-priority modifyHeaders rule instead of applying both like Chrome does.
     */
    private fun actionRank(a: ActionType): Int = when (a) {
        ActionType.ALLOW_ALL -> 4
        ActionType.ALLOW -> 3
        ActionType.UPGRADE_SCHEME, ActionType.REDIRECT -> 2
        ActionType.BLOCK -> 1
        ActionType.MODIFY_HEADERS -> 0
    }

    private fun matchesRule(
        r: Rule,
        requestUrl: String,
        reqHost: String,
        initHost: String?,
        resourceType: String,
        isThirdParty: Boolean,
        method: String? = null,
        tabId: Int = -1,
        deadline: Long = System.nanoTime() + 25_000_000L,
        topHost: String? = null,
    ): Boolean {
        val m = method // caller lowercases once per request, not per rule
        if (r.requestMethods.isNotEmpty() && (m == null || m !in r.requestMethods)) return false
        if (r.excludedRequestMethods.isNotEmpty() && m != null && m in r.excludedRequestMethods) return false
        if (r.tabIds.isNotEmpty() && tabId !in r.tabIds) return false
        if (r.excludedTabIds.isNotEmpty() && tabId in r.excludedTabIds) return false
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
        if (r.topDomains.isNotEmpty()) {
            if (topHost == null || !domainMatchesAny(topHost, r.topDomains)) return false
        }
        if (r.excludedTopDomains.isNotEmpty() && topHost != null && domainMatchesAny(topHost, r.excludedTopDomains)) {
            return false
        }
        if (r.urlRegex != null) {
            // Per-rule cap AND the evaluate() deadline, whichever ends
            // first: 255 pathological regexes must not each burn 25 ms
            // before the deadline is noticed.
            val ruleDeadline = minOf(deadline, System.nanoTime() + 25_000_000L)
            val hit = runCatching {
                if (r.plainUrlRegex) r.urlRegex.containsMatchIn(requestUrl)
                else r.urlRegex.containsMatchIn(TimedCharSequence(requestUrl, ruleDeadline))
            }.getOrDefault(false)
            if (!hit) return false
        }
        return true
    }

    private fun authorityHost(url: String): String? {
        val afterScheme = url.substringAfter("://", "")
        if (afterScheme.isEmpty()) return null
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]"
            else authority.substringBefore(':')
        return host.lowercase(Locale.US).takeIf(String::isNotEmpty)
    }

    private fun domainMatchesAny(host: String, domains: Set<String>): Boolean =
        domains.any { d ->
            host == d || (host.length > d.length && host.endsWith(d) &&
                host[host.length - d.length - 1] == '.')
        }

    /** 4-char gram hash; collisions only cost a substring check. */
    private fun gramHash(s: String, at: Int): Int =
        ((s[at].code * 31 + s[at + 1].code) * 31 + s[at + 2].code) * 31 + s[at + 3].code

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
        private var accesses = 0
        override fun get(index: Int): Char {
            // nanoTime() per char made every regex match crawl; sample instead.
            if ((++accesses and 0xF) == 0 && System.nanoTime() > deadline) {
                throw IllegalStateException("Regex timeout")
            }
            return inner[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            TimedCharSequence(inner.subSequence(startIndex, endIndex), deadline)
        // MatchResult.groupValues stringifies subSequences: without this
        // the redirect substitution would embed an Object identity string.
        override fun toString(): String = inner.toString()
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

    /** Parse `action.requestHeaders` / `action.responseHeaders` arrays into [HeaderOp]s. */
    private fun headerOps(v: Any?): List<HeaderOp> =
        (v as? List<*>)?.mapNotNull { entry ->
            val o = entry as? Map<*, *> ?: return@mapNotNull null
            val header = (o["header"] as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val operation = (o["operation"] as? String)?.lowercase(Locale.US)
                ?.takeIf { it == "set" || it == "remove" || it == "append" } ?: return@mapNotNull null
            HeaderOp(header = header, operation = operation, value = o["value"] as? String)
        }.orEmpty()

    private fun strSet(v: Any?): Set<String> =
        (v as? List<*>)?.mapNotNull { (it as? String)?.trim()?.lowercase(Locale.US)?.takeIf(String::isNotEmpty) }?.toSet().orEmpty()
}
