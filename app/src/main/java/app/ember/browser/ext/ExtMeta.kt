package app.ember.browser.ext

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** Pure Kotlin metadata parser, matcher, security filters, and JS wrapper builder (JVM-testable). */
object ExtMeta {

    const val SNAPSHOT_MAX_BYTES = 64 * 1024
    const val EXT_MAX_KEY_CHARS = 512
    const val EXT_MAX_VAL_BYTES = 4 * 1024 * 1024
    const val EXT_MAX_TOTAL_BYTES = 10 * 1024 * 1024
    const val EXT_VIRTUAL_HOST_SUFFIX = ".ext.osiris.invalid"
    const val BG_HOST_TAB_ID = -2L
    private val popupTabIdSeq = java.util.concurrent.atomic.AtomicLong(-100L)
    private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "HEAD", "PUT", "DELETE", "PATCH", "OPTIONS")
    private val HOP_BY_HOP_HEADERS = setOf("host", "connection", "content-length", "transfer-encoding")

    /** Allocate a unique negative pseudo-tabId for a WebExtension popup/options WebView (never collides with [BG_HOST_TAB_ID]). */
    fun nextPopupTabId(): Long = popupTabIdSeq.getAndDecrement()

    /** Remove all proxy entries belonging to [tabId] cleanly without affecting other tabs or [BG_HOST_TAB_ID]. */
    fun <T> pruneProxiesByTab(map: MutableMap<String, T>, tabId: Long, tabIdOf: (T) -> Long): Boolean =
        map.entries.removeIf { tabIdOf(it.value) == tabId }

    /** Spanning-mode routing between tabs/popups and the shared background host ([BG_HOST_TAB_ID]). */
    fun canRouteRuntimeMessage(
        senderTabId: Long,
        senderIncognito: Boolean,
        targetTabId: Long,
        targetIncognito: Boolean,
        allowIncognito: Boolean,
    ): Boolean {
        if (senderTabId == BG_HOST_TAB_ID) return !targetIncognito || allowIncognito
        if (targetTabId == BG_HOST_TAB_ID) return !senderIncognito || allowIncognito
        return senderIncognito == targetIncognito && (!senderIncognito || allowIncognito)
    }

    /** True if extension permissions grant reading a tab's `url`/`title`. */
    fun canAccessTabMetadata(tabUrl: String, permissions: List<String>, hostPermissions: List<String>): Boolean =
        "tabs" in permissions || hostPermissions.any { matchPattern(it, tabUrl) }

    fun isAllowedHttpMethod(method: String): Boolean = method.uppercase(Locale.US) in ALLOWED_HTTP_METHODS

    fun sanitizeRequestHeaders(headers: Map<String, String>): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            if (k.lowercase(Locale.US) !in HOP_BY_HOP_HEADERS) out[k] = v
        }
        return out
    }

    fun readConnectDecision(
        extId: String,
        host: String,
        incognito: Boolean,
        incogMap: Map<String, Boolean>,
        diskGet: (String, String) -> Boolean?,
    ): Boolean? = if (incognito) incogMap["$extId:$host"] else diskGet(extId, host)

    fun writeConnectDecision(
        extId: String,
        host: String,
        allow: Boolean,
        incognito: Boolean,
        incogMap: MutableMap<String, Boolean>,
        diskSet: (String, String, Boolean) -> Unit,
    ) {
        if (incognito) incogMap["$extId:$host"] = allow else diskSet(extId, host, allow)
    }

    val SUPPORTED_GRANTS = setOf(
        "none",
        "unsafeWindow",
        "GM_getValue", "GM.getValue",
        "GM_setValue", "GM.setValue",
        "GM_deleteValue", "GM.deleteValue",
        "GM_listValues", "GM.listValues",
        "GM_addValueChangeListener", "GM_removeValueChangeListener",
        "GM_addStyle", "GM.addStyle",
        "GM_registerMenuCommand", "GM.registerMenuCommand",
        "GM_unregisterMenuCommand",
        "GM_getResourceText", "GM_getResourceURL", "GM.getResourceUrl",
        "GM_xmlhttpRequest", "GM.xmlHttpRequest", "GM.xmlhttpRequest",
        "GM_download", "GM.download",
        "GM_notification", "GM.notification",
        "GM_log",
        "GM_openInTab", "GM.openInTab",
        "GM_setClipboard", "GM.setClipboard",
        "GM_info",
    )

    data class ResourceSpec(
        val name: String,
        val url: String,
        val expectedSha256: String? = null,
    )

    data class RequireSpec(
        val url: String,
        val expectedSha256: String? = null,
    )

    data class ParsedMeta(
        val kind: String,
        val name: String,
        val namespace: String,
        val version: String,
        val description: String,
        val author: String,
        val homepage: String,
        val matches: List<String>,
        val includes: List<String>,
        val excludes: List<String>,
        val excludeMatches: List<String>,
        val runAt: String,
        val injectInto: String,
        val noFrames: Boolean,
        val grants: List<String>,
        val connects: List<String>,
        val requires: List<RequireSpec>,
        val resources: List<ResourceSpec>,
        val webAccessible: List<String>,
        val warnings: List<String>,
        val body: String,
        val preprocessor: String = "default",
    ) {
        val runsInPageWorld: Boolean
            get() = kind == "userscript" && (
                injectInto == "page" ||
                    (injectInto != "content" && (grants.isEmpty() || "none" in grants || "unsafeWindow" in grants))
                )
    }

    /** Parse a .user.js (==UserScript==) or .user.css (==UserStyle==) script and collect warnings. */
    fun parse(raw: String, fallbackName: String = "Untitled script", isStyleHint: Boolean = false): ParsedMeta {
        val text = raw.removePrefix("\uFEFF")
        val us = Regex("==UserScript==([\\s\\S]*?)==/UserScript==").find(text)
        val css = if (us == null) Regex("==UserStyle==([\\s\\S]*?)==/UserStyle==").find(text) else null
        val kind = if (css != null || (us == null && isStyleHint)) "userstyle" else "userscript"
        val block = (us ?: css)?.groupValues?.get(1).orEmpty()
        val preprocessor = if (kind == "userstyle") UserCss.extractPreprocessor(block) else "default"

        var name = ""; var ns = ""; var ver = ""; var desc = ""; var author = ""; var home = ""
        var runAt = if (kind == "userstyle") "document-start" else "document-idle"
        var injectInto = "auto"
        var noFrames = false
        val matches = ArrayList<String>()
        val includes = ArrayList<String>()
        val excludes = ArrayList<String>()
        val excludeMatches = ArrayList<String>()
        val grants = LinkedHashSet<String>()
        val connects = LinkedHashSet<String>()
        val requires = ArrayList<RequireSpec>()
        val resources = ArrayList<ResourceSpec>()
        val webAccessible = ArrayList<String>()
        val warnings = ArrayList<String>()

        for (line in block.lineSequence()) {
            val m = Regex("^\\s*(?://|/\\*|\\*)?\\s*@([A-Za-z0-9_.-]+)(?:\\s+(.*?))?\\s*(?:\\*/)?$").find(line) ?: continue
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = m.groupValues[2].trim()
            when (k) {
                "name" -> if (name.isEmpty()) name = v
                "namespace" -> if (ns.isEmpty()) ns = v
                "version" -> if (ver.isEmpty()) ver = v
                "description" -> if (desc.isEmpty()) desc = v
                "author" -> if (author.isEmpty()) author = v
                "homepage", "homepageurl", "website", "source" -> if (home.isEmpty()) home = v
                "match" -> if (v.isNotEmpty()) matches += v
                "include" -> if (v.isNotEmpty()) includes += v
                "exclude" -> if (v.isNotEmpty()) excludes += v
                "exclude-match" -> if (v.isNotEmpty()) excludeMatches += v
                "run-at" -> if (v in setOf("document-start", "document-end", "document-idle")) runAt = v
                "inject-into" -> if (v in setOf("auto", "page", "content")) injectInto = v
                "noframes" -> noFrames = true
                "grant" -> if (v.isNotEmpty()) grants += v
                "connect" -> if (v.isNotEmpty()) connects += v.lowercase(Locale.US)
                "web-accessible-resource" -> if (v.isNotEmpty()) webAccessible += v
                "require" -> {
                    val req = parseHashSpec(v)
                    if (!req.first.startsWith("https://", ignoreCase = true)) {
                        warnings += "Ignored non-HTTPS @require: ${req.first}"
                    } else {
                        requires += RequireSpec(req.first, req.second)
                    }
                }
                "resource" -> {
                    val parts = v.split(Regex("\\s+"), limit = 2)
                    if (parts.size == 2) {
                        val res = parseHashSpec(parts[1].trim())
                        if (!res.first.startsWith("https://", ignoreCase = true)) {
                            warnings += "Ignored non-HTTPS @resource ${parts[0]}: ${res.first}"
                        } else {
                            resources += ResourceSpec(parts[0], res.first, res.second)
                        }
                    }
                }
            }
        }

        if (kind == "userstyle" && matches.isEmpty() && includes.isEmpty()) {
            val (mm, inc) = UserCss.extractMozDocRules(text)
            matches += mm
            includes += inc
        }
        if (kind == "userstyle" && preprocessor !in setOf("default", "uso", "stylus")) {
            warnings += "Unsupported UserStyle preprocessor: $preprocessor"
        }
        if (matches.isEmpty() && includes.isEmpty()) {
            matches += "*://*/*"
            warnings += "Runs on all websites (no @match specified)"
        }
        for (g in grants) {
            if (g !in SUPPORTED_GRANTS) warnings += "Unsupported @grant: $g"
        }
        if ("*" in connects) warnings += "Allows cross-site requests to any host (@connect *)"
        if (injectInto == "page" || (injectInto != "content" && "unsafeWindow" in grants)) {
            warnings += "Requests access to page JavaScript context (unsafeWindow)"
        }
        if (name.isBlank()) name = fallbackName
        if ("none" in grants && grants.size > 1) grants.remove("none")
        if ("unsafeWindow" in grants && grants.size == 1) grants += "GM_info"

        return ParsedMeta(
            kind = kind, name = name, namespace = ns, version = ver, description = desc,
            author = author, homepage = home, matches = matches, includes = includes,
            excludes = excludes, excludeMatches = excludeMatches, runAt = runAt,
            injectInto = injectInto, noFrames = noFrames, grants = grants.toList(),
            connects = connects.toList(), requires = requires, resources = resources,
            webAccessible = webAccessible, warnings = warnings.distinct(), body = text, preprocessor = preprocessor,
        )
    }

    /** Extract optional `#sha256=<hex|b64>` / `#sri=sha256-...` pin from @require/@resource URL. */
    fun parseHashSpec(rawUrl: String): Pair<String, String?> {
        val hashIdx = rawUrl.indexOf('#')
        if (hashIdx < 0) return rawUrl to null
        val base = rawUrl.substring(0, hashIdx)
        val frag = rawUrl.substring(hashIdx + 1)
        val m = Regex("(?:sha256|sha-256)[=:-]([A-Za-z0-9+/=_-]+)", RegexOption.IGNORE_CASE).find(frag)
            ?: return rawUrl to null
        val rawHash = m.groupValues[1]
        val hex = when {
            rawHash.length == 64 && rawHash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ->
                rawHash.lowercase(Locale.US)
            else -> runCatching {
                val decoded = java.util.Base64.getDecoder().decode(rawHash.replace('-', '+').replace('_', '/'))
                if (decoded.size == 32) decoded.joinToString("") { "%02x".format(it) } else null
            }.getOrNull()
        }
        return (if (hex != null) base else rawUrl) to hex
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Convert @match/@include patterns into AndroidX WebView `allowedOriginRules` (exact schemes or "*"). */
    fun originRulesFor(matches: List<String>, includes: List<String>): Set<String> {
        val rules = LinkedHashSet<String>()
        for (pat in matches + includes) {
            val p = pat.trim()
            if (p.isEmpty()) continue
            if (p == "*" || p == "<all_urls>" || (p.startsWith("/") && p.endsWith("/"))) return setOf("*")
            val schemeEnd = p.indexOf("://")
            if (schemeEnd <= 0) return setOf("*")
            val scheme = p.substring(0, schemeEnd).lowercase(Locale.US)
            val rest = p.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val hostPort = (if (slash >= 0) rest.substring(0, slash) else rest).lowercase(Locale.US)
            val host = hostPort.substringBefore(':')
            val port = if (':' in hostPort) ":" + hostPort.substringAfter(':') else ""
            if (host.isEmpty() || host == "*" || port.contains('*')) return setOf("*")
            val innerHost = if (host.startsWith("*.")) host.substring(2) else host
            // WebView only supports wildcard on the leftmost subdomain label ("*.example.com").
            if (innerHost.contains('*')) return setOf("*")
            // WebView wildcard "*.example.com" does not match apex "example.com", so include both
            // (matching Tampermonkey / UserStyles @match & @-moz-document domain() semantics).
            val normWild = if (host.startsWith("*.")) "*.$innerHost$port" else null
            val normApex = "$innerHost$port"
            when (scheme) {
                "http", "https" -> {
                    rules += "$scheme://$normApex"
                    if (normWild != null) rules += "$scheme://$normWild"
                }
                "*" -> {
                    rules += "http://$normApex"
                    rules += "https://$normApex"
                    if (normWild != null) {
                        rules += "http://$normWild"
                        rules += "https://$normWild"
                    }
                }
                // file/ftp/ws/wss and anything else WebView origin rules can't express.
                else -> return setOf("*")
            }
        }
        return if (rules.isEmpty()) setOf("*") else rules
    }

    /**
     * Official userscript @match semantics, verbatim: path+query matched,
     * port ignored, <all_urls> is http/https only. The wrapper JS (_matchPat)
     * uses the same rules, so Kotlin origin validation agrees with JS boot.
     * Chrome matchPattern below stays for WebExtensions only.
     */
    fun officialMatchPattern(pattern: String, url: String): Boolean {
        val p = pattern.trim()
        if (p == "<all_urls>") return url.startsWith("http://") || url.startsWith("https://")
        val schemeEnd = p.indexOf("://")
        if (schemeEnd <= 0) return false
        val pScheme = p.substring(0, schemeEnd)
        val rest = p.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        val pHost = if (slash >= 0) rest.substring(0, slash) else rest
        val pPath = if (slash >= 0) rest.substring(slash) else "/*"
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        val uScheme = u.scheme?.lowercase(Locale.US) ?: return false
        val uHost = u.host?.lowercase(Locale.US) ?: return false
        when (pScheme.lowercase(Locale.US)) {
            "*" -> if (uScheme != "http" && uScheme != "https") return false
            else -> if (uScheme != pScheme.lowercase(Locale.US)) return false
        }
        val lh = pHost.lowercase(Locale.US).substringBefore(':')
        val hostOk = when {
            lh == "*" -> true
            lh.startsWith("*.") -> {
                val base = lh.substring(2)
                uHost == base || uHost.endsWith(".$base")
            }
            else -> uHost == lh
        }
        if (!hostOk) return false
        val pathPart = u.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val uPath = pathPart + (u.rawQuery?.let { "?$it" } ?: "")
        return globMatches(pPath, uPath)
    }

    /** Exact URL matching used by both JS match rules and Kotlin origin validation. */
    fun matchesUrl(url: String, matches: List<String>, includes: List<String>, excludes: List<String>, excludeMatches: List<String>): Boolean {
        val hit = matches.any { officialMatchPattern(it, url) } || includes.any { includePattern(it, url) }
        if (!hit) return false
        if (excludeMatches.any { officialMatchPattern(it, url) }) return false
        if (excludes.any { includePattern(it, url) }) return false
        return true
    }

    fun sameOrigin(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val ua = runCatching { URI(a) }.getOrNull() ?: return false
        val ub = runCatching { URI(b) }.getOrNull() ?: return false
        val sa = ua.scheme
        val sb = ub.scheme
        val ha = ua.host
        val hb = ub.host
        if (sa.isNullOrEmpty() || sb.isNullOrEmpty() || ha.isNullOrEmpty() || hb.isNullOrEmpty()) return false
        val pa = if (ua.port > 0) ua.port else defaultPort(sa)
        val pb = if (ub.port > 0) ub.port else defaultPort(sb)
        return sa.equals(sb, ignoreCase = true) &&
            ha.equals(hb, ignoreCase = true) &&
            pa == pb
    }

    private fun defaultPort(scheme: String?): Int = when (scheme?.lowercase(Locale.US)) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        "ftp" -> 21
        else -> -1
    }

    /**
     * Authorize an incoming RPC call's origin & path. Rejects opaque (`"null"`) and non-HTTP(S) origins.
     * `hello` validates the supplied full `args.url` against `sourceOrigin` + `@match`;
     * subsequent RPCs validate against the frame's verified `storedPageUrl` (so path-scoped
     * `@match` rules like `youtube.com/watch*` don't fail when `args.url` is omitted).
     */
    fun isRpcOriginPermitted(
        op: String,
        originStr: String,
        argsUrl: String?,
        storedPageUrl: String?,
        storedOrigin: String?,
        matches: List<String>,
        includes: List<String>,
        excludes: List<String>,
        excludeMatches: List<String>,
        pageUrl: String? = null,
        ownVirtualOrigin: String? = null,
    ): Boolean {
        if (originStr == "null" || (!originStr.startsWith("http://", ignoreCase = true) && !originStr.startsWith("https://", ignoreCase = true))) {
            return false
        }
        // Own extension page: same origin, not string-equal — the WebView
        // may report the origin with a trailing slash or explicit port,
        // and an exact match then refused every popup/background RPC.
        if (ownVirtualOrigin != null && sameOrigin(originStr, ownVirtualOrigin)) {
            return true
        }
        // SPA route change: the content script was injected legitimately and
        // the origin never changed, only the path left the match pattern.
        // Chrome keeps its RPC alive; cutting it here killed sendMessage on
        // every SPA navigation outside the matched path.
        if (op != "hello" && storedPageUrl != null &&
            (storedOrigin == null || sameOrigin(originStr, storedOrigin)) &&
            sameOrigin(originStr, storedPageUrl) &&
            matchesUrl(storedPageUrl, matches, includes, excludes, excludeMatches)
        ) return true
        val envPage = pageUrl?.takeIf { sameOrigin(originStr, it) }
        val checkUrl = when {
            op == "hello" -> (envPage ?: argsUrl?.takeIf { sameOrigin(originStr, it) }) ?: "$originStr/"
            envPage != null -> envPage
            storedPageUrl != null && (storedOrigin == null || sameOrigin(originStr, storedOrigin)) -> storedPageUrl
            op != "http.fetch" && argsUrl != null && sameOrigin(originStr, argsUrl) -> argsUrl
            else -> "$originStr/"
        }
        return matchesUrl(checkUrl, matches, includes, excludes, excludeMatches)
    }

    /** Chrome storage quotas: (total bytes, per-item bytes, max items) per area. */
    fun wxStorageQuota(area: String, unlimited: Boolean = false): Triple<Int, Int, Int> =
        when {
            area == "sync" -> Triple(102_400, 8_192, 512)
            // unlimitedStorage must actually lift the local cap: uBO's
            // compiled/selfie cache lives in storage.local and rejecting it
            // forced a full recompile (long boot window) on every start.
            unlimited && area == "local" -> Triple(256 * 1024 * 1024, 64 * 1024 * 1024, 100_000)
            else -> Triple(EXT_MAX_TOTAL_BYTES, EXT_MAX_VAL_BYTES, 100_000)
        }

    fun validateKeyValueQuota(
        key: String,
        valueJson: String,
        maxValueBytes: Int = EXT_MAX_VAL_BYTES,
    ) {
        if (key.length > EXT_MAX_KEY_CHARS) {
            throw IllegalArgumentException("Storage key exceeds $EXT_MAX_KEY_CHARS chars")
        }
        val valueBytes = valueJson.toByteArray(Charsets.UTF_8).size
        if (key.toByteArray(Charsets.UTF_8).size + valueBytes > maxValueBytes) {
            throw IllegalArgumentException("Storage item exceeds $maxValueBytes byte limit")
        }
    }

    fun validateInMemoryStorageQuota(
        map: Map<String, String>,
        key: String,
        valueJson: String,
        maxTotalBytes: Int = EXT_MAX_TOTAL_BYTES,
        maxValueBytes: Int = EXT_MAX_VAL_BYTES,
        maxItems: Int = Int.MAX_VALUE,
    ) {
        validateKeyValueQuota(key, valueJson, maxValueBytes)
        if (key !in map && map.size >= maxItems) {
            throw IllegalArgumentException("Extension storage item limit ($maxItems) exceeded")
        }
        var total = 0L
        for ((k, v) in map) {
            if (k == key) continue
            total += k.toByteArray(Charsets.UTF_8).size + v.toByteArray(Charsets.UTF_8).size
        }
        total += key.toByteArray(Charsets.UTF_8).size + valueJson.toByteArray(Charsets.UTF_8).size
        if (total > maxTotalBytes) {
            throw IllegalArgumentException("Extension storage quota ($maxTotalBytes bytes) exceeded")
        }
    }

    /** Strip Authorization / Proxy-Authorization / Cookie headers when a redirect changes (scheme, host, port). */
    fun stripCrossOriginHeaders(headers: MutableMap<String, String>, initialUrl: String, nextUrl: String) {
        if (sameOrigin(initialUrl, nextUrl)) return
        headers.keys.removeIf { k ->
            val lk = k.lowercase(Locale.US)
            lk == "authorization" || lk == "proxy-authorization" || lk == "cookie"
        }
    }

    /** Apply RFC 9110 redirect semantics: 303 -> GET (drop body), 301/302 on POST -> GET (drop body), 307/308 preserve. */
    fun redirectMethodAndBody(code: Int, currentMethod: String, currentBody: String?): Pair<String, String?> = when (code) {
        303 -> "GET" to null
        301, 302 -> if (currentMethod.equals("POST", ignoreCase = true)) "GET" to null else currentMethod to currentBody
        else -> currentMethod to currentBody
    }

    /**
     * Enforce Tampermonkey `@connect` policy on [targetUrl] (scheme http/https only).
     * When `connects` is empty, restricts requests to same-host as [pageUrl] ("self").
     */
    fun isConnectAllowed(
        targetUrl: String,
        pageUrl: String?,
        connects: List<String>,
        approvedHosts: Set<String> = emptySet(),
    ): Boolean {
        val tu = runCatching { URI(targetUrl) }.getOrNull() ?: return false
        val scheme = tu.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val tHost = tu.host?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return false
        val pHost = pageUrl?.let { runCatching { URI(it).host?.lowercase(Locale.US) }.getOrNull() }
        if (connects.isEmpty()) {
            return (pHost != null && tHost == pHost) || tHost in approvedHosts
        }
        for (rawRule in connects) {
            val rule = rawRule.trim().lowercase(Locale.US)
            if (rule.isEmpty()) continue
            if (rule == "*") return true
            if (rule == "self") {
                if (pHost != null && tHost == pHost) return true
                continue
            }
            if (tHost == rule || tHost.endsWith(".$rule")) return true
        }
        return false
    }

    /** Detect HTTPS `.user.js` / `.user.css` script download/raw URLs (excluding GitHub/GitLab HTML `/blob/` views). */
    fun isUserScriptUrl(url: String): Boolean {
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        if (!"https".equals(u.scheme, ignoreCase = true)) return false
        val host = u.host?.lowercase(Locale.US) ?: ""
        val path = (u.rawPath ?: "").lowercase(Locale.US)
        if (!(path.endsWith(".user.js") || path.endsWith(".user.css"))) return false
        if ((host == "github.com" || host == "www.github.com") && "/blob/" in path) return false
        if ("/-/blob/" in path) return false
        return true
    }

    /** Schemes a match pattern can name explicitly; `<all_urls>` covers all of them. */
    private val MATCH_SCHEMES = setOf("http", "https", "file", "ftp", "ws", "wss")

    fun matchPattern(pattern: String, url: String): Boolean {
        val p = pattern.trim()
        // <all_urls> is what blocking extensions register; it runs per
        // stage per resource, so answer from the scheme prefix instead of
        // parsing the whole URL into a URI every time.
        if (p == "<all_urls>") {
            val colon = url.indexOf(':')
            if (colon <= 0) return false
            return url.substring(0, colon).trim().lowercase(Locale.US) in MATCH_SCHEMES
        }
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val uScheme = u.scheme?.lowercase(Locale.US) ?: return false
        val schemeEnd = p.indexOf("://")
        if (schemeEnd <= 0) return false
        val pScheme = p.substring(0, schemeEnd).lowercase(Locale.US)
        val rest = p.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        val pHostPort = if (slash >= 0) rest.substring(0, slash) else rest
        val pPath = if (slash >= 0) rest.substring(slash) else "/*"

        when (pScheme) {
            // "*" is http/https only in Chrome; file/ftp/ws/wss must be named explicitly.
            "*" -> if (uScheme != "http" && uScheme != "https") return false
            in MATCH_SCHEMES -> if (uScheme != pScheme) return false
            else -> return false
        }

        // Split host[:port]; port may be "*" (any) or a number that must match the
        // URL's effective port (explicit or scheme default).
        val bracketEnd = if (pHostPort.startsWith("[")) pHostPort.indexOf(']') else -1
        val portSep = if (bracketEnd >= 0) {
            if (bracketEnd + 1 < pHostPort.length && pHostPort[bracketEnd + 1] == ':') bracketEnd + 1 else -1
        } else {
            pHostPort.lastIndexOf(':')
        }
        val lh = (if (portSep >= 0) pHostPort.substring(0, portSep) else pHostPort)
            .lowercase(Locale.US).removeSurrounding("[", "]")
        val pPort = if (portSep >= 0) pHostPort.substring(portSep + 1) else null
        if (pPort != null && pPort != "*") {
            val want = pPort.toIntOrNull() ?: return false
            val have = if (u.port > 0) u.port else defaultPort(uScheme)
            if (have != want) return false
        }

        // file:// URLs have an empty (or localhost) host; other schemes need a real host.
        val uHost = u.host?.lowercase(Locale.US).orEmpty()
        val hostOk = when {
            lh == "*" -> true
            lh.isEmpty() -> uHost.isEmpty() || uHost == "localhost"
            lh.startsWith("*.") -> {
                val base = lh.substring(2)
                uHost == base || uHost.endsWith(".$base")
            }
            else -> uHost == lh
        }
        if (!hostOk) return false
        // Chrome match-pattern paths carry no query: match the path only, ignore ?query.
        val uPath = u.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        return globMatches(pPath, uPath)
    }

    fun includePattern(pattern: String, url: String): Boolean {
        val p = pattern.trim()
        if (p.length >= 2 && p.startsWith("/") && p.endsWith("/")) {
            return runCatching { Regex(p.substring(1, p.length - 1)).containsMatchIn(url) }.getOrDefault(false)
        }
        return globMatches(p, url, ignoreCase = true)
    }

    private fun globMatches(glob: String, value: String, ignoreCase: Boolean = false): Boolean {
        if (glob == "*") return true
        val rx = buildString {
            append('^')
            for (ch in glob) {
                when (ch) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append('\\').append(ch)
                    else -> append(ch)
                }
            }
            append('$')
        }
        return (if (ignoreCase) Regex(rx, RegexOption.IGNORE_CASE) else Regex(rx)).matches(value)
    }

    /** Block loopback, private LAN, CGNAT, link-local, multicast, unspecified, and IPv4-mapped IPv6. */
    fun isBlockedIp(addrBytes: ByteArray): Boolean {
        if (addrBytes.size == 4) {
            val b0 = addrBytes[0].toInt() and 0xFF
            val b1 = addrBytes[1].toInt() and 0xFF
            return when {
                b0 == 0 -> true // 0.0.0.0/8
                b0 == 10 -> true // 10.0.0.0/8
                b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 CGNAT
                b0 == 127 -> true // 127.0.0.0/8 loopback
                b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local / cloud metadata
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
                b0 >= 224 -> true // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
                else -> false
            }
        }
        if (addrBytes.size == 16) {
            val allZeroPrefix10 = (0..9).all { addrBytes[it].toInt() == 0 }
            // IPv4-mapped ::ffff:a.b.c.d or IPv4-compatible ::a.b.c.d
            if (allZeroPrefix10 && (
                    (addrBytes[10].toInt() and 0xFF) == 0xFF && (addrBytes[11].toInt() and 0xFF) == 0xFF ||
                        addrBytes[10].toInt() == 0 && addrBytes[11].toInt() == 0
                    )
            ) {
                val tail4 = addrBytes.copyOfRange(12, 16)
                if (addrBytes[10].toInt() == 0 && tail4.all { it.toInt() == 0 }) return true // :: unspecified
                if (addrBytes[10].toInt() == 0 && tail4[0].toInt() == 0 && tail4[1].toInt() == 0 && tail4[2].toInt() == 0 && (tail4[3].toInt() and 0xFF) == 1) return true // ::1
                return isBlockedIp(tail4)
            }
            val b0 = addrBytes[0].toInt() and 0xFF
            val b1 = addrBytes[1].toInt() and 0xFF
            val b2 = addrBytes[2].toInt() and 0xFF
            val b3 = addrBytes[3].toInt() and 0xFF
            // NAT64 well-known prefix 64:ff9b::/96 -> validate embedded IPv4 in last 4 bytes
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && (4..11).all { addrBytes[it].toInt() == 0 }) {
                return isBlockedIp(addrBytes.copyOfRange(12, 16))
            }
            // NAT64 local-use prefix 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && addrBytes[4].toInt() == 0 && addrBytes[5].toInt() == 1) {
                return true
            }
            // 6to4 prefix 2002::/16 -> validate embedded IPv4 in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) return isBlockedIp(addrBytes.copyOfRange(2, 6))
            // Teredo prefix 2001::/32 -> XOR last 4 bytes with 0xFF to inspect embedded client IPv4 (and block transition tunneling)
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
            if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 unique local
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
            if (b0 == 0xFF) return true // ff00::/8 multicast
            return false
        }
        return true
    }

    /**
     * Validate a pre-connected platform [java.net.Socket] wrapped by `PinnedIpSslFactory`.
     * Rejects null/private/loopback addresses (closing [s] and throwing [SecurityException]),
     * and returns `true` only when [s.inetAddress] equals [pinnedIp].
     */
    fun checkWrappedSocket(s: java.net.Socket?, pinnedIp: java.net.InetAddress? = null): Boolean {
        val addr = s?.inetAddress
        if (addr == null || isBlockedIp(addr.address)) {
            runCatching { s?.close() }
            throw SecurityException("Blocked private or invalid IP: ${addr?.hostAddress}")
        }
        return pinnedIp == null || addr == pinnedIp
    }

    /** Canonicalize relative extension asset path, block traversal, and verify web_accessible_resources allowlist. */
    fun safeAssetRelPath(rawPath: String?, webAccessible: List<String>): String? {
        if (rawPath.isNullOrEmpty() || webAccessible.isEmpty()) return null
        if (rawPath.indexOf('\u0000') >= 0 || rawPath.indexOf('\\') >= 0 || rawPath.indexOf('%') >= 0) return null
        val trimmed = rawPath.trimStart('/')
        if (trimmed.isEmpty()) return null
        val segs = trimmed.split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." }) return null
        val rel = segs.joinToString("/")
        if (webAccessible.none { globMatches(it.trimStart('/'), rel) }) return null
        return rel
    }

    /**
     * Validate `Origin` (or fallback `Referer` when `Origin` is absent/`null`) for virtual-origin
     * `@resource` serving. Returns `(allowed, corsOrigin)`; `corsOrigin` is non-null only when a
     * concrete `Origin` header matched.
     */
    fun checkVirtualAssetCaller(
        originHeader: String?,
        refererHeader: String?,
        ownOrigin: String,
        matches: List<String>,
        includes: List<String>,
        excludes: List<String>,
        excludeMatches: List<String>,
    ): Pair<Boolean, String?> {
        val hdrOrigin = originHeader?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        if (hdrOrigin != null) {
            if (hdrOrigin.any { it == '\r' || it == '\n' }) return false to null
            val ok = hdrOrigin.equals(ownOrigin, ignoreCase = true) ||
                matchesUrl("$hdrOrigin/", matches, includes, excludes, excludeMatches)
            return if (ok) true to hdrOrigin else false to null
        }
        val ref = refererHeader?.trim()?.takeIf { it.isNotEmpty() && isHttpUrl(it) } ?: return false to null
        val ok = sameOrigin(ownOrigin, ref) ||
            matchesUrl(ref, matches, includes, excludes, excludeMatches)
        return ok to null
    }

    /** Pure-Kotlin strict JSON value validator (depth-capped) so untrusted storage strings can never break out of JS closures. */
    fun isValidJsonValue(raw: String, maxDepth: Int = 64): Boolean {
        val s = raw.trim()
        if (s.isEmpty()) return false
        var i = 0
        fun skipWs() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun parseString(): Boolean {
            if (i >= s.length || s[i] != '"') return false
            i++
            while (i < s.length) {
                val ch = s[i++]
                if (ch == '"') return true
                if (ch.code < 0x20) return false
                if (ch == '\\') {
                    if (i >= s.length) return false
                    when (val e = s[i++]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        'u' -> {
                            if (i + 4 > s.length) return false
                            for (k in 0 until 4) if (s[i++].digitToIntOrNull(16) == null) return false
                        }
                        else -> return false
                    }
                }
            }
            return false
        }
        fun parseNumber(): Boolean {
            if (i < s.length && s[i] == '-') i++
            if (i >= s.length) return false
            if (s[i] == '0') i++
            else if (s[i] in '1'..'9') { while (i < s.length && s[i].isDigit()) i++ }
            else return false
            if (i < s.length && s[i] == '.') {
                i++
                val fs = i
                while (i < s.length && s[i].isDigit()) i++
                if (i == fs) return false
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                val es = i
                while (i < s.length && s[i].isDigit()) i++
                if (i == es) return false
            }
            return true
        }
        fun parseValue(depth: Int): Boolean {
            if (depth > maxDepth) return false
            skipWs()
            if (i >= s.length) return false
            return when (s[i]) {
                '"' -> parseString()
                't' -> if (s.startsWith("true", i)) { i += 4; true } else false
                'f' -> if (s.startsWith("false", i)) { i += 5; true } else false
                'n' -> if (s.startsWith("null", i)) { i += 4; true } else false
                '[' -> {
                    i++; skipWs()
                    if (i < s.length && s[i] == ']') { i++; return true }
                    while (true) {
                        if (!parseValue(depth + 1)) return false
                        skipWs()
                        if (i >= s.length) return false
                        when (s[i++]) {
                            ',' -> continue
                            ']' -> return true
                            else -> return false
                        }
                    }
                    false
                }
                '{' -> {
                    i++; skipWs()
                    if (i < s.length && s[i] == '}') { i++; return true }
                    while (true) {
                        skipWs()
                        if (!parseString()) return false
                        skipWs()
                        if (i >= s.length || s[i++] != ':') return false
                        if (!parseValue(depth + 1)) return false
                        skipWs()
                        if (i >= s.length) return false
                        when (s[i++]) {
                            ',' -> continue
                            '}' -> return true
                            else -> return false
                        }
                    }
                    false
                }
                '-', in '0'..'9' -> parseNumber()
                else -> false
            }
        }
        if (!parseValue(0)) return false
        skipWs()
        return i == s.length
    }

    /** Build a capped UTF-8 JSON object string for storage preload. Values are already JSON-encoded strings. */
    fun capStorageSnapshot(entries: Map<String, String>, maxBytes: Int = SNAPSHOT_MAX_BYTES): Pair<String, Boolean> {
        val sb = StringBuilder(256)
        sb.append('{')
        var used = 2 // {}
        var first = true
        var truncated = false
        for ((k, v) in entries) {
            val cleanVal = if (v.isBlank() || !isValidJsonValue(v)) "null" else v.trim()
            val piece = (if (first) "" else ",") + jsonQuote(k) + ":" + cleanVal
            val bytes = piece.toByteArray(Charsets.UTF_8).size
            if (used + bytes > maxBytes) {
                truncated = true
                continue
            }
            sb.append(piece)
            used += bytes
            first = false
        }
        sb.append('}')
        return sb.toString() to truncated
    }

    fun jsonQuote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '<' -> append("\\u003c") // safe inside <script> or HTML contexts
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    fun jsonStringList(items: List<String>): String =
        items.joinToString(",", "[", "]") { jsonQuote(it) }

    fun sanitizeCssToJs(cssText: String): String =
        UserCss.buildStyleJs(cssText)

    fun isHttpUrl(raw: String?): Boolean {
        val s = raw?.trim() ?: return false
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) return false
        val uri = runCatching { URI(s) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    fun sanitizeDownloadFilename(raw: String?): String? {
        val base = raw?.trim().orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "")
            .replace(Regex("""[/\\\u0000-\u001f\u007f"*;]"""), "")
            .trim('.', ' ')
            .take(120)
            .trim('.', ' ')
        return base.ifEmpty { null }
    }

    fun sanitizeNotifyText(raw: String?, maxLen: Int): String {
        val collapsed = raw.orEmpty()
            .replace(Regex("""[\u0000-\u001f\u007f]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return if (collapsed.length <= maxLen) collapsed else collapsed.take(maxLen - 1).trimEnd() + "…"
    }

    /**
     * Build JS runner for one extension in its isolated world, or combine multiple scripts for PAGE_WORLD fallback.
     * Crucially: user code is declared in `_users = [...]` completely outside the runtime closure so `secret`
     * and the raw WebMessage bridge object are unreachable from any user script.
     */
    data class WrapperSpec(
        val id: String,
        val secret: String,
        val name: String,
        val version: String,
        val namespace: String,
        val matches: List<String>,
        val includes: List<String>,
        val excludes: List<String>,
        val excludeMatches: List<String>,
        val runAt: String,
        val noFrames: Boolean,
        val grants: List<String>,
        val connects: List<String>,
        val resources: Map<String, Pair<String, String>>, // name -> (text, virtualUrl)
        val initSnapshotJson: String,
        val initTruncated: Boolean,
        val codeWithRequires: String,
    )

    fun buildScriptBundle(bridgeName: String, deleteFromWindow: Boolean, specs: List<WrapperSpec>): String {
        if (specs.isEmpty()) return ""
        val sb = StringBuilder(4096)
        // Neutral top-level wrapper containing ONLY user code functions: zero bridge or secrets in scope chain!
        sb.append("(function(){\n")
        sb.append("var _users = [\n")
        for ((idx, sp) in specs.withIndex()) {
            if (idx > 0) sb.append(",\n")
            sb.append("function(GM_info,GM_getValue,GM_setValue,GM_deleteValue,GM_listValues,GM_addValueChangeListener,GM_removeValueChangeListener,GM_addStyle,GM_registerMenuCommand,GM_unregisterMenuCommand,GM_getResourceText,GM_getResourceURL,GM_xmlhttpRequest,GM_openInTab,GM_setClipboard,GM_download,GM_notification,GM_log,unsafeWindow,GM){\n")
            sb.append(sp.codeWithRequires)
            sb.append("\n}")
        }
        sb.append("\n];\n")

        // Separate sealed runtime IIFE holding the bridge and per-extension secrets:
        sb.append("(function(users){\n")
        sb.append("var w=window,d=document,_b=w[").append(jsonQuote(bridgeName)).append("];\n")
        sb.append("if(!_b)return;\n")
        if (deleteFromWindow) {
            sb.append("try{delete w[").append(jsonQuote(bridgeName)).append("];}catch(e){}\n")
        }
        sb.append("var _pm=_b.postMessage.bind(_b),_JP=JSON.parse,_JS=JSON.stringify,_OC=Object.create,_P=Promise,_OK=Object.keys,_ce=d.createElement.bind(d),_ael=w.addEventListener.bind(w),_dael=d.addEventListener.bind(d),_fnCall=Function.prototype.call.bind(Function.prototype.call),_URL=w.URL,_Blob=w.Blob,_DP=w.DOMParser,_atob=w.atob,_U8=w.Uint8Array;\n")
        sb.append("""
var _seq=1,_pending=_OC(null),_bySec=_OC(null);
function _b64ToBuf(b64){
  var s=_atob(b64),u=new _U8(s.length);
  for(var i=0;i<s.length;i++)u[i]=s.charCodeAt(i);
  return u.buffer;
}
function _ctMime(h){
  var m=h&&/(?:^|\n)content-type:\s*([^\r\n;]+)/i.exec(h);
  return m?m[1].trim():'';
}
function _finishXhrRes(r,rt){
  if(r&&r._b64!=null){
    var buf=_b64ToBuf(r._b64);delete r._b64;
    r.response=(rt==='blob')?new _Blob([buf],{type:_ctMime(r.responseHeaders)}):buf;
  }else if(r&&rt==='json'&&typeof r.responseText==='string'){
    try{r.response=_JP(r.responseText)}catch(e){r.response=null}
  }else if(r&&rt==='document'&&typeof r.responseText==='string'){
    try{
      var ct=_ctMime(r.responseHeaders);
      var mime=(ct&&/xml/i.test(ct)&&!/html/i.test(ct))?'text/xml':'text/html';
      r.responseXML=new _DP().parseFromString(r.responseText,mime);
      r.response=r.responseXML;
    }catch(e){r.response=null;r.responseXML=null}
  }else if(r&&r.response===undefined&&r.responseText!==undefined){
    r.response=r.responseText;
  }
  return r;
}
_b.onmessage=function(ev){
  var m=ev.data;
  if(typeof ArrayBuffer!=='undefined'&&m instanceof ArrayBuffer){
    if(m.byteLength<4)return;
    var dv=new DataView(m),jl=dv.getInt32(0,false);
    if(jl<=0||4+jl>m.byteLength)return;
    var meta=_JP(new TextDecoder().decode(new _U8(m,4,jl)));
    var buf=m.slice(4+jl);
    var px=_pending[meta.replyId];
    if(px){delete _pending[meta.replyId];var r=meta.res||{};r.response=(px.rt==='blob')?new _Blob([buf],{type:_ctMime(r.responseHeaders)}):buf;px.rs(r)}
    return;
  }
  if(typeof m==='string'){try{m=_JP(m)}catch(e){return}}
  if(!m||typeof m!=='object')return;
  if(m.replyId){var p=_pending[m.replyId];if(p){delete _pending[m.replyId];if(m.err)p.rj(new Error(m.err));else p.rs(_finishXhrRes(m.res,p.rt))}return}
  var rt=_bySec[m.sec];if(rt)rt.push(m);
};
function _call(sec,op,args,rt){
  var pu='';try{pu=w.location.href}catch(e){}
  return new _P(function(rs,rj){
    var id=_seq++;_pending[id]={rs:rs,rj:rj,rt:rt||''};
    var msg=_OC(null);msg.id=id;msg.sec=sec;msg.op=op;msg.pageUrl=pu;msg.args=args||null;
    try{_pm(_JS(msg))}catch(e){delete _pending[id];rj(e)}
  });
}
function _globRx(g,ci){return new RegExp('^'+g.replace(/[.+^${'$'}{}()|[\]\\]/g,'\\${'$'}&').replace(/\*/g,'.*').replace(/\?/g,'.')+'${'$'}',ci?'i':'')}
function _matchHost(p,u){
  p=p.trim();if(p==='<all_urls>')return /^https?:\/\//.test(u);
  var i=p.indexOf('://');if(i<=0)return false;
  var ps=p.slice(0,i).toLowerCase(),rest=p.slice(i+3),sl=rest.indexOf('/');
  var ph=(sl>=0?rest.slice(0,sl):rest).toLowerCase().split(':')[0];
  var a;try{a=new URL(u)}catch(e){return false}
  var us=a.protocol.slice(0,-1).toLowerCase(),uh=a.hostname.toLowerCase();
  if(ps!=='*'&&us!==ps)return false;if(ps==='*'&&us!=='http'&&us!=='https')return false;
  return ph==='*'||(ph.indexOf('*.')===0?(uh===ph.slice(2)||uh.endsWith('.'+ph.slice(2))):uh===ph);
}
function _matchPat(p,u){
  if(!_matchHost(p,u))return false;
  p=p.trim();if(p==='<all_urls>')return true;
  var rest=p.slice(p.indexOf('://')+3),sl=rest.indexOf('/'),pp=sl>=0?rest.slice(sl):'/*';
  var a=new URL(u);
  return _globRx(pp).test((a.pathname||'/')+(a.search||''));
}
function _incPat(p,u){
  p=p.trim();if(p.length>=2&&p[0]==='/'&&p[p.length-1]==='/'){try{return new RegExp(p.slice(1,-1)).test(u)}catch(e){return false}}
  return _globRx(p,true).test(u);
}
function _hostOk(cfg,u){
  return cfg.m.some(function(p){return _matchHost(p,u)})||cfg.i.some(function(p){
    p=p.trim();if(!p)return false;
    if(p[0]==='/'||p.indexOf('://')<0)return true;
    return _matchHost(p,u);
  });
}
function _urlOk(cfg,u){
  var hit=cfg.m.some(function(p){return _matchPat(p,u)})||cfg.i.some(function(p){return _incPat(p,u)});
  if(!hit)return false;
  if(cfg.em.some(function(p){return _matchPat(p,u)}))return false;
  if(cfg.e.some(function(p){return _incPat(p,u)}))return false;
  return true;
}
var _spaCbs=[],_spaHooked=false,_spaPoll=0,_lastSpaUrl='';
function _checkSpaUrl(u){
  var nu=typeof u==='string'&&u?u:'';
  if(!nu){try{nu=w.location.href}catch(e){return}}
  if(!nu||nu===_lastSpaUrl)return;
  _lastSpaUrl=nu;
  try{w.dispatchEvent(new CustomEvent('__osiris_spa',{detail:nu}))}catch(_){}
  for(var i=_spaCbs.length-1;i>=0;i--){
    var done=false;
    try{done=_spaCbs[i](nu)===true}catch(_){}
    if(done)_spaCbs.splice(i,1);
  }
  if(_spaCbs.length===0&&_spaPoll){clearInterval(_spaPoll);_spaPoll=0}
}
function _watchSpa(cb){
  _spaCbs.push(cb);
  if(!_spaPoll){_spaPoll=setInterval(function(){_checkSpaUrl()},450)}
  if(_spaHooked)return;
  _spaHooked=true;
  try{_lastSpaUrl=w.location.href}catch(_){}
  function sched(u){if(typeof u==='string'&&u)_checkSpaUrl(u);else setTimeout(function(){_checkSpaUrl()},0)}
  try{
    if(w.history){
      var ops=w.history.pushState,ors=w.history.replaceState;
      if(typeof ops==='function')w.history.pushState=function(){var r=ops.apply(this,arguments);sched();return r};
      if(typeof ors==='function')w.history.replaceState=function(){var r=ors.apply(this,arguments);sched();return r};
    }
  }catch(_){}
  try{
    if(w.navigation&&w.navigation.addEventListener){
      w.navigation.addEventListener('navigate',function(ev){if(ev&&ev.destination&&ev.destination.url)sched(ev.destination.url)});
      w.navigation.addEventListener('navigatesuccess',function(){sched()});
    }
  }catch(_){}
  _ael('popstate',function(){sched()});
  _ael('hashchange',function(){sched()});
  try{
    if(typeof MutationObserver!=='undefined'){
      var _hmo=new MutationObserver(function(){sched()});
      var _ah=function(){try{if(d.head)_hmo.observe(d.head,{childList:true})}catch(_){}};
      if(d.head)_ah();else _dael('DOMContentLoaded',_ah,{once:true});
    }
  }catch(_){}
}
function _boot(cfg,fn){
  if(cfg.nf&&w!==w.top)return;
  var url='';try{url=w.location.href}catch(e){return}
  var sec=cfg.sec,cache=_OC(null),trunc=cfg.tr,vSeq=1,vlis=_OC(null),mSeq=1,mCmds=_OC(null);
  function _loadSnap(s,isTrunc){
    trunc=!!isTrunc;
    if(!s)return;
    for(var k in cache)delete cache[k];
    var ks=_OK(s);for(var j=0;j<ks.length;j++)cache[ks[j]]=s[ks[j]];
  }
  if(cfg.ra==='document-start'&&cfg.sn)_loadSnap(cfg.sn,cfg.tr);
  function _notify(k,ov,nv,remote){
    var ks=_OK(vlis);
    for(var j=0;j<ks.length;j++){var l=vlis[ks[j]];if(l&&l.k===k){try{l.fn(k,ov,nv,!!remote)}catch(e){}}}
  }
  _bySec[sec]={push:function(m){
    if(m.push==='menuInvoke'){var cb=mCmds[m.cmdId];if(cb)try{cb()}catch(e){}}
    else if(m.push==='storageDelta'){
      var ov=cache[m.key];
      if(m.del){delete cache[m.key];_notify(m.key,ov,undefined,true)}
      else{var nv;try{nv=_JP(m.vj)}catch(e){nv=undefined}cache[m.key]=nv;_notify(m.key,ov,nv,true)}
    }
  }};
  var gSet=_OC(null);for(var gi=0;gi<cfg.g.length;gi++)gSet[cfg.g[gi]]=1;
  var allowMinimal=cfg.g.length===0||!!gSet['none'];
  function hasG(a,b){return !!gSet[a]||(b&&!!gSet[b])}
  var gmInfo={script:{name:cfg.n,version:cfg.v,namespace:cfg.ns,runAt:cfg.ra},scriptHandler:'ORION',version:'1.0'};
  var getVal=hasG('GM_getValue','GM.getValue')?function(k,def){return (k in cache)?cache[k]:def}:undefined;
  var setVal=hasG('GM_setValue','GM.setValue')?function(k,v){
    var ov=cache[k],vj=_JS(v===undefined?null:v);cache[k]=_JP(vj);
    _notify(k,ov,cache[k],false);
    return _call(sec,'storage.set',{key:String(k),valueJson:vj}).catch(function(){});
  }:undefined;
  var setValAsync=hasG('GM.setValue','GM_setValue')?function(k,v){
    var ov=cache[k],vj=_JS(v===undefined?null:v);cache[k]=_JP(vj);
    _notify(k,ov,cache[k],false);
    return _call(sec,'storage.set',{key:String(k),valueJson:vj});
  }:undefined;
  var delVal=hasG('GM_deleteValue','GM.deleteValue')?function(k){
    var ov=cache[k];delete cache[k];
    _notify(k,ov,undefined,false);
    return _call(sec,'storage.del',{key:String(k)}).catch(function(){});
  }:undefined;
  var delValAsync=hasG('GM.deleteValue','GM_deleteValue')?function(k){
    var ov=cache[k];delete cache[k];
    _notify(k,ov,undefined,false);
    return _call(sec,'storage.del',{key:String(k)});
  }:undefined;
  var listVals=hasG('GM_listValues','GM.listValues')?function(){return _OK(cache)}:undefined;
  var addVcl=hasG('GM_addValueChangeListener')?function(k,fn){var id=vSeq++;vlis[id]={k:String(k),fn:fn};return id}:undefined;
  var remVcl=hasG('GM_removeValueChangeListener')?function(id){delete vlis[id]}:undefined;
  var addStyle=(allowMinimal||hasG('GM_addStyle','GM.addStyle'))?function(css){
    var t=String(css==null?'':css),cspBlocked=false;
    try{
      var s=_ce('style');s.textContent=t;
      var p=d.head||d.documentElement;
      if(p){p.appendChild(s);if(s.sheet)return s;cspBlocked=true;try{s.remove()}catch(_){}}
    }catch(e){}
    if(cspBlocked){
      try{if(typeof CSSStyleSheet!=='undefined'&&d.adoptedStyleSheets){var sh=new CSSStyleSheet();sh.replaceSync(t);d.adoptedStyleSheets=d.adoptedStyleSheets.concat([sh]);return {sheet:sh,remove:function(){d.adoptedStyleSheets=d.adoptedStyleSheets.filter(function(x){return x!==sh})}}}}catch(e2){}
    }
    var s2=_ce('style'),sh2=null,removed=false;s2.textContent=t;
    var _origRem=s2.remove?s2.remove.bind(s2):null;
    s2.remove=function(){
      removed=true;
      if(_origRem)try{_origRem()}catch(_){}
      if(sh2&&d.adoptedStyleSheets)try{d.adoptedStyleSheets=d.adoptedStyleSheets.filter(function(x){return x!==sh2});sh2=null}catch(_){}
    };
    var attach=function(){
      if(removed)return;
      try{
        var p2=d.head||d.documentElement;
        if(p2){p2.appendChild(s2);if(s2.sheet||typeof CSSStyleSheet==='undefined'||!d.adoptedStyleSheets)return;try{if(_origRem)_origRem()}catch(_){}}
        sh2=new CSSStyleSheet();sh2.replaceSync(t);d.adoptedStyleSheets=d.adoptedStyleSheets.concat([sh2]);
      }catch(_){}
    };
    if(d.readyState==='loading')_dael('DOMContentLoaded',attach,{once:true});else attach();
    return s2;
  }:undefined;
  var regMenu=hasG('GM_registerMenuCommand','GM.registerMenuCommand')?function(cap,cb){
    var id=mSeq++;mCmds[id]=cb;_call(sec,'menu.register',{cmdId:id,label:String(cap)}).catch(function(){});return id;
  }:undefined;
  var unregMenu=hasG('GM_unregisterMenuCommand')?function(id){
    delete mCmds[id];_call(sec,'menu.unregister',{cmdId:id}).catch(function(){});
  }:undefined;
  var resTxt=hasG('GM_getResourceText')?function(n){var r=cfg.res[n];return r?r.t:undefined}:undefined;
  var resUrl=hasG('GM_getResourceURL','GM.getResourceUrl')?function(n){var r=cfg.res[n];return r?r.u:undefined}:undefined;
  function makeXhr(rejectOnErr){
    return function(d0){
      var rt=(d0&&d0.responseType?String(d0.responseType):'').toLowerCase(),aborted=false,settled=false,hid=_seq;
      var ctx=d0?d0.context:undefined;
      var reqUrl='';try{reqUrl=new _URL(String(d0&&d0.url||''),w.location.href).href}catch(_){reqUrl=String(d0&&d0.url||'')}
      var p=_call(sec,'http.fetch',{
        url:reqUrl,
        method:d0&&d0.method||'GET',
        headers:d0&&d0.headers||{},
        data:d0&&d0.data!=null?String(d0.data):null,
        responseType:rt,
        anonymous:!!(d0&&d0.anonymous),
        timeout:d0&&typeof d0.timeout==='number'?d0.timeout:0
      },rt).then(
        function(r){
          settled=true;
          if(r&&ctx!==undefined)r.context=ctx;
          if(aborted)return r;
          if(r)r.readyState=4;
          if(d0&&d0.onreadystatechange)try{d0.onreadystatechange(r)}catch(_){}
          if(d0&&d0.onload)d0.onload(r);
          if(d0&&d0.onloadend)try{d0.onloadend(r)}catch(_){}
          return r;
        },
        function(e){
          settled=true;
          var errObj={error:String(e),readyState:4,status:0};
          if(ctx!==undefined)errObj.context=ctx;
          if(aborted){errObj.aborted=true;return errObj}
          var isTo=/timed?\s*out|SocketTimeout/i.test(errObj.error);
          if(d0&&d0.onreadystatechange)try{d0.onreadystatechange(errObj)}catch(_){}
          if(isTo&&d0&&d0.ontimeout){d0.ontimeout(errObj)}
          else if(d0&&d0.onerror){d0.onerror(errObj)}
          if(d0&&d0.onloadend)try{d0.onloadend(errObj)}catch(_){}
          if(rejectOnErr||!(d0&&(d0.onerror||(isTo&&d0.ontimeout))))throw e;
          return errObj;
        }
      );
      p.abort=function(){
        if(aborted||settled)return;
        aborted=true;
        var am=_OC(null),aa=_OC(null);aa.callId=hid;am.id=0;am.sec=sec;am.op='http.abort';am.args=aa;
        try{_pm(_JS(am))}catch(_){}
        var aObj={readyState:4,status:0};
        if(ctx!==undefined)aObj.context=ctx;
        if(d0&&d0.onabort)try{d0.onabort(aObj)}catch(_){}
      };
      return p;
    };
  }
  var xhrFn=hasG('GM_xmlhttpRequest','GM.xmlHttpRequest')||hasG('GM.xmlhttpRequest','GM.xmlHttpRequest')?makeXhr(false):undefined;
  var xhrAsyncFn=hasG('GM.xmlHttpRequest','GM_xmlhttpRequest')||hasG('GM.xmlhttpRequest','GM.xmlhttpRequest')?makeXhr(true):undefined;
  var openTab=hasG('GM_openInTab','GM.openInTab')?function(u,opt){_call(sec,'tabs.open',{url:String(u),active:!(opt===true||(opt&&opt.active===false))}).catch(function(){})}:undefined;
  var setClip=hasG('GM_setClipboard','GM.setClipboard')?function(t){_call(sec,'clip.set',{text:String(t)}).catch(function(){})}:undefined;
  var dlFn=hasG('GM_download','GM.download')?function(u,name){
    var o=(u&&typeof u==='object')?u:{url:String(u),name:name};
    return _call(sec,'dl.start',{url:String(o.url||''),name:o.name?String(o.name):''}).then(
      function(r){if(o.onload)try{o.onload(r)}catch(_){}return r},
      function(e){if(o.onerror)try{o.onerror({error:String(e)})}catch(_){}throw e}
    );
  }:undefined;
  var notifFn=hasG('GM_notification','GM.notification')?function(t,title){
    var o=(t&&typeof t==='object')?t:{text:String(t||''),title:title?String(title):cfg.n};
    return _call(sec,'notify',{title:String(o.title||cfg.n),text:String(o.text||'')}).then(function(r){if(o.ondone)try{o.ondone()}catch(_){}return r});
  }:undefined;
  var logFn=hasG('GM_log')?console.log.bind(console):undefined;
  var addStyleFn=(allowMinimal||hasG('GM_addStyle','GM.addStyle'))?addStyle:undefined;
  var gmObj={
    info:gmInfo,
    getValue:hasG('GM.getValue','GM_getValue')?function(k,def){if(!trunc||(k in cache))return _P.resolve((k in cache)?cache[k]:def);return _call(sec,'storage.get',{key:String(k)}).then(function(r){return r&&r.found?r.val:def})}:undefined,
    setValue:setValAsync,deleteValue:delValAsync,
    listValues:listVals?function(){if(!trunc)return _P.resolve(_OK(cache));return _call(sec,'storage.list',{}).then(function(r){return (r&&r.keys)||_OK(cache)})}:undefined,
    addStyle:addStyleFn,
    registerMenuCommand:regMenu,getResourceUrl:resUrl?function(n){return _P.resolve(resUrl(n))}:undefined,
    xmlHttpRequest:xhrAsyncFn,xmlhttpRequest:xhrAsyncFn,
    download:dlFn,notification:notifFn,
    openInTab:openTab,setClipboard:setClip
  };
  function _invoke(){
    try{_fnCall(fn,w,gmInfo,getVal,setVal,delVal,listVals,addVcl,remVcl,addStyleFn,regMenu,unregMenu,resTxt,resUrl,xhrFn,openTab,setClip,dlFn,notifFn,logFn,w,gmObj)}catch(e){console.error('[ORION ext]',cfg.n,e)}
  }
  function _start(startUrl){
    var helloP=_call(sec,'hello',{url:startUrl,isTop:w===w.top,wantSnap:cfg.ra!=='document-start'});
    if(cfg.ra==='document-start'){helloP.catch(function(){});_invoke();return}
    var ran=false,helloDone=false;
    function isReady(){var s=d.readyState;return cfg.ra==='document-end'?(s==='interactive'||s==='complete'):(s==='complete')}
    function tryRun(){if(!ran&&helloDone&&isReady()){ran=true;_invoke()}}
    helloP.then(function(res){if(res&&res.snap)_loadSnap(res.snap,res.trunc);helloDone=true;tryRun()},function(){helloDone=true;tryRun()});
    if(!isReady()){
      if(cfg.ra==='document-end'){_dael('DOMContentLoaded',tryRun,{once:true})}
      else{_ael('load',tryRun,{once:true})}
    }
  }
  var booted=false,lastBootUrl=url;
  if(_urlOk(cfg,url)){
    booted=true;
    _start(url);
  }else if(_hostOk(cfg,url)){
    _watchSpa(function(nu){
      if(booted)return true;
      if(nu===lastBootUrl)return false;
      lastBootUrl=nu;
      if(_urlOk(cfg,nu)){booted=true;_start(nu);return true}
      return false;
    });
  }
}
""".trimIndent())

        for ((idx, sp) in specs.withIndex()) {
            val resJson = buildString {
                append('{')
                var first = true
                for ((rName, pair) in sp.resources) {
                    if (!first) append(',')
                    append(jsonQuote(rName)).append(":{t:").append(jsonQuote(pair.first))
                        .append(",u:").append(jsonQuote(pair.second)).append('}')
                    first = false
                }
                append('}')
            }
            sb.append("_boot({")
                .append("sec:").append(jsonQuote(sp.secret))
                .append(",n:").append(jsonQuote(sp.name))
                .append(",v:").append(jsonQuote(sp.version))
                .append(",ns:").append(jsonQuote(sp.namespace))
                .append(",m:").append(jsonStringList(sp.matches))
                .append(",i:").append(jsonStringList(sp.includes))
                .append(",e:").append(jsonStringList(sp.excludes))
                .append(",em:").append(jsonStringList(sp.excludeMatches))
                .append(",ra:").append(jsonQuote(sp.runAt))
                .append(",nf:").append(sp.noFrames)
                .append(",g:").append(jsonStringList(sp.grants))
                .append(",res:").append(resJson)
                .append(",sn:").append(if (sp.runAt == "document-start") sp.initSnapshotJson else "null")
                .append(",tr:").append(sp.initTruncated)
                .append("},users[").append(idx).append("]);\n")
        }
        sb.append("})(_users);\n})();")
        return sb.toString()
    }
}
