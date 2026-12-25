package app.ember.browser

import app.ember.browser.ext.ExtMeta
import java.net.URI
import java.util.Locale

/**
 * Installed standalone web apps (PWAs / "Add to Home screen").
 * Pure Kotlin (no Android framework dependencies) so manifest parsing, URL/scope safety,
 * icon selection, deduplication, and persistence are all JVM-testable.
 */
data class WebApp(
    val id: String,
    val name: String,
    val startUrl: String,
    val scope: String,
    val themeColor: Int,
    val backgroundColor: Int = 0,
    val display: String = "standalone",
    val spaceId: String = Spaces.DEFAULT_ID,
    val iconPath: String = "",
    val createdAt: Long = 0L,
)

object WebApps {
    const val MAX_WEB_APPS = 64
    const val MAX_NAME_LEN = 32
    const val MAX_MANIFEST_BYTES = 256 * 1024
    const val MAX_ICON_BYTES = 1024 * 1024
    const val MAX_ICON_DIM = 4096
    const val MAX_REDIRECTS = 3
    const val SHORTCUT_PREFIX = "pwa_"
    const val ACTION_OPEN = "app.ember.browser.action.OPEN_WEBAPP"
    const val SCHEME_DATA = "osiris-pwa"

    private val SAFE_ID = Regex("^[a-f0-9]{8,16}$")
    private val VALID_DISPLAY = setOf("standalone", "minimal-ui", "fullscreen", "browser")
    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]", "::1")
    private val BLOCKED_SCHEMES = setOf(
        "javascript", "data", "file", "content", "about", "orion", "vbscript", "blob",
    )

    data class IconCandidate(
        val url: String,
        val size: Int = 0,
        val maskable: Boolean = false,
        val type: String = "",
        val fromManifest: Boolean = true,
    )

    data class ManifestData(
        val name: String,
        val startUrl: String,
        val scope: String,
        val themeColor: Int,
        val backgroundColor: Int = 0,
        val display: String,
        val icons: List<IconCandidate>,
    )

    /** Splash screen color: manifest `background_color`, else `themeColor`, else OSIRIS theme bg. */
    fun resolveSplashColor(app: WebApp, themeBg: Int): Int = when {
        app.backgroundColor != 0 -> app.backgroundColor or 0xFF000000.toInt()
        app.themeColor != 0 -> app.themeColor or 0xFF000000.toInt()
        else -> themeBg
    }

    fun isSafeId(id: String?): Boolean = id != null && SAFE_ID.matches(id)

    fun shortcutId(appId: String): String = SHORTCUT_PREFIX + appId

    fun isSafeIconDimensions(width: Int, height: Int): Boolean =
        width in 1..MAX_ICON_DIM && height in 1..MAX_ICON_DIM

    fun sanitizeName(raw: String?): String {
        val clean = raw.orEmpty()
            .replace(Regex("""[\u0000-\u001f\u007f]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(MAX_NAME_LEN)
            .trim()
        return clean.ifEmpty { "Web app" }
    }

    /** True only for `https://` URLs with a host, or local dev `http://localhost` / `127.0.0.1` / `[::1]`. */
    fun isInstallableUrl(raw: String?): Boolean {
        val u = parseUri(raw) ?: return false
        val scheme = u.scheme?.lowercase(Locale.US) ?: return false
        val host = u.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return false
        return when (scheme) {
            "https" -> true
            "http" -> host in LOOPBACK_HOSTS
            else -> false
        }
    }

    /**
     * Resolve [raw] against [baseUrl] and allow only safe web URLs (`https://`, or loopback `http://`).
     * Rejects `javascript:`, `data:`, `file:`, `content:`, `about:`, `orion:`, and unknown schemes.
     */
    fun resolveSafeUrl(raw: String?, baseUrl: String): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val base = parseUri(baseUrl) ?: return null
        val resolved = runCatching { base.resolve(trimmed) }.getOrNull() ?: return null
        val scheme = resolved.scheme?.lowercase(Locale.US) ?: return null
        if (scheme in BLOCKED_SCHEMES) return null
        val host = resolved.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        val ok = when (scheme) {
            "https" -> true
            "http" -> host in LOOPBACK_HOSTS
            else -> false
        }
        return if (ok) resolved.toASCIIString() else null
    }

    /** Canonical lowercase `scheme://host[:non-default-port]`, or null if invalid. */
    fun originOf(raw: String?): String? {
        val u = parseUri(raw) ?: return null
        val scheme = u.scheme?.lowercase(Locale.US) ?: return null
        val host = u.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        val port = u.port
        val showPort = port > 0 && !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))
        return if (showPort) "$scheme://$host:$port" else "$scheme://$host"
    }

    fun isSameOrigin(a: String?, b: String?): Boolean {
        val oa = originOf(a) ?: return false
        val ob = originOf(b) ?: return false
        return oa == ob
    }

    /** Attach Space cookies ONLY to same-origin manifest/icon requests (never cross-origin redirects/CDNs). */
    fun shouldAttachCookies(requestUrl: String, pageOrigin: String?): Boolean {
        if (pageOrigin == null) return false
        return originOf(requestUrl) == pageOrigin
    }

    /** Canonical URL for deduplication (drops `#fragment` and trailing slash on non-root paths). */
    fun normalizeUrlForDedup(raw: String): String {
        val u = parseUri(raw) ?: return raw.trim()
        val origin = originOf(raw) ?: return raw.trim()
        var path = u.rawPath.orEmpty().ifEmpty { "/" }
        if (path.length > 1 && path.endsWith('/')) path = path.trimEnd('/')
        val query = u.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        return origin + path + query
    }

    /** Same-origin prefix match respecting normalized path segment boundaries (`/app` matches `/app/foo`, not `/apple` or `/app/../admin`). */
    fun isInScope(candidateUrl: String?, scopeUrl: String): Boolean {
        if (!isSameOrigin(candidateUrl, scopeUrl)) return false
        val candRaw = parseUri(candidateUrl)?.rawPath.orEmpty()
        if (candRaw.contains("%2f", ignoreCase = true) || candRaw.contains("%5c", ignoreCase = true) || candRaw.contains("%2e", ignoreCase = true)) return false
        val cand = parseUri(candidateUrl)?.normalize() ?: return false
        val scope = parseUri(scopeUrl)?.normalize() ?: return false
        val candPath = cand.rawPath.orEmpty().ifEmpty { "/" }
        var scopePath = scope.rawPath.orEmpty().ifEmpty { "/" }
        if (scopePath == "/") return true
        if (scopePath.endsWith('/')) return candPath.startsWith(scopePath)
        return candPath == scopePath || candPath.startsWith("$scopePath/")
    }

    private fun defaultScopeFor(startUrl: String): String {
        val origin = originOf(startUrl) ?: return startUrl
        val u = parseUri(startUrl) ?: return "$origin/"
        val path = u.rawPath.orEmpty().ifEmpty { "/" }
        val dir = path.substringBeforeLast('/', "")
        return if (dir.isEmpty()) "$origin/" else "$origin$dir/"
    }

    /** Parse `#RGB`, `#RRGGBB`, or `#AARRGGBB` hex colors. */
    fun parseHexColor(raw: String?): Int? {
        val s = raw?.trim()?.removePrefix("#") ?: return null
        return when (s.length) {
            3 -> {
                val r = s[0].digitToIntOrNull(16) ?: return null
                val g = s[1].digitToIntOrNull(16) ?: return null
                val b = s[2].digitToIntOrNull(16) ?: return null
                ((0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17))
            }
            6 -> {
                val rgb = s.toLongOrNull(16) ?: return null
                (0xFF000000L or rgb).toInt()
            }
            8 -> {
                // CSS #RRGGBBAA -> Android 0xAARRGGBB
                val rrggbbaa = s.toLongOrNull(16) ?: return null
                val rrggbb = (rrggbbaa shr 8) and 0xFFFFFFL
                val aa = rrggbbaa and 0xFFL
                ((aa shl 24) or rrggbb).toInt()
            }
            else -> null
        }
    }

    fun isSvgIcon(url: String, type: String = ""): Boolean {
        if (type.contains("svg", ignoreCase = true)) return true
        val path = parseUri(url)?.rawPath?.lowercase(Locale.US) ?: url.lowercase(Locale.US)
        return path.endsWith(".svg") || path.endsWith(".svgz")
    }

    private fun parseLargestSize(sizes: String?): Int {
        if (sizes.isNullOrBlank()) return 0
        var best = 0
        for (tok in sizes.split(Regex("\\s+"))) {
            val parts = tok.lowercase(Locale.US).split('x')
            if (parts.size == 2) {
                val w = parts[0].toIntOrNull() ?: continue
                val h = parts[1].toIntOrNull() ?: continue
                val side = minOf(w, h)
                if (side > best) best = side
            }
        }
        return best
    }

    /** Sort icon candidates best-first, dropping SVGs and unsafe schemes. */
    fun pickBestIcons(candidates: List<IconCandidate>): List<IconCandidate> {
        val seen = HashSet<String>()
        return candidates
            .asSequence()
            .filter { isInstallableUrl(it.url) && !isSvgIcon(it.url, it.type) }
            .filter { seen.add(it.url) }
            .sortedByDescending { scoreIcon(it) }
            .toList()
    }

    private fun scoreIcon(c: IconCandidate): Int {
        var score = 0
        val lowerUrl = c.url.lowercase(Locale.US)
        val isIco = c.type.contains("icon", true) || lowerUrl.endsWith(".ico")
        if (c.fromManifest) score += 200
        if (c.maskable && c.size >= 192) score += 300
        else if (c.maskable) score += 120
        score += when {
            c.size in 192..512 -> 400 + (c.size / 16)
            c.size > 512 -> 340
            c.size in 128..191 -> 260
            c.size in 64..127 -> 180
            c.size in 1..63 -> 60
            else -> if (c.fromManifest) 140 else 100
        }
        if (c.type.contains("png", true) || lowerUrl.endsWith(".png")) score += 40
        if (c.type.contains("webp", true) || lowerUrl.endsWith(".webp")) score += 30
        if (isIco) score -= 220
        return score
    }

    /**
     * Normalize known manifest `start_url` quirks before persisting or launching a web app.
     * Spotify's mobile manifest sets `?utm_source=pwa_install`, which Spotify's backend routes
     * to the desktop web player even on an Android mobile User-Agent.
     */
    fun normalizeStartUrl(url: String): String {
        val u = runCatching { URI(url) }.getOrNull() ?: return url
        val host = u.host?.lowercase(Locale.US) ?: return url
        if (host != "open.spotify.com") return url
        val query = u.rawQuery ?: return url
        val parts = query.split('&').filter { it.isNotEmpty() }
        val kept = parts.filterNot { it.equals("utm_source=pwa_install", ignoreCase = true) }
        if (kept.size == parts.size) return url
        return buildString {
            append(u.scheme).append("://").append(u.rawAuthority)
            append(u.rawPath ?: "")
            if (kept.isNotEmpty()) append('?').append(kept.joinToString("&"))
            u.rawFragment?.let { append('#').append(it) }
        }
    }

    /** Parse a Web App Manifest JSON string safely.
     * - Relative `start_url`, `scope`, and `icons` resolve against [manifestUrl].
     * - `start_url` and `scope` are enforced same-origin with [pageUrl].
     * - `icons` may be served from a cross-origin `https://` CDN (cookies stripped by caller).
     */
    fun parseManifest(
        json: String,
        manifestUrl: String,
        pageUrl: String,
        fallbackName: String,
        fallbackColor: Int,
        fallbackIcons: List<IconCandidate> = emptyList(),
    ): ManifestData {
        val obj = runCatching { MiniJson.parseObject(json) }.getOrNull()
            ?: return fallbackManifest(pageUrl, fallbackName, fallbackColor, fallbackIcons)

        val shortName = (obj["short_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val longName = (obj["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val rawName = when {
            longName != null && longName.length <= 18 -> longName
            shortName != null -> shortName
            longName != null -> longName
            else -> fallbackName
        }

        val rawStart = resolveSafeUrl(obj["start_url"] as? String, manifestUrl)
        val startUrl = normalizeStartUrl(if (rawStart != null && isSameOrigin(rawStart, pageUrl)) rawStart else pageUrl)

        val rawScope = resolveSafeUrl(obj["scope"] as? String, manifestUrl)
        val scope = if (rawScope != null && isSameOrigin(rawScope, pageUrl) && isInScope(startUrl, rawScope)) {
            rawScope
        } else {
            defaultScopeFor(startUrl)
        }

        val themeColor = parseHexColor(obj["theme_color"] as? String) ?: fallbackColor
        val backgroundColor = parseHexColor(obj["background_color"] as? String) ?: themeColor
        val display = (obj["display"] as? String)?.lowercase(Locale.US)?.takeIf { it in VALID_DISPLAY } ?: "standalone"

        val parsedIcons = ArrayList<IconCandidate>()
        val iconArr = obj["icons"] as? List<*>
        iconArr?.forEach { entry ->
            val m = entry as? Map<*, *> ?: return@forEach
            val src = resolveSafeUrl(m["src"] as? String, manifestUrl) ?: return@forEach
            val type = (m["type"] as? String).orEmpty()
            if (isSvgIcon(src, type)) return@forEach
            val purpose = (m["purpose"] as? String).orEmpty().lowercase(Locale.US)
            val maskable = purpose.split(Regex("\\s+")).contains("maskable")
            val size = parseLargestSize(m["sizes"] as? String)
            parsedIcons += IconCandidate(src, size = size, maskable = maskable, type = type, fromManifest = true)
        }
        val allIcons = pickBestIcons(parsedIcons + fallbackIcons)

        return ManifestData(
            name = sanitizeName(rawName),
            startUrl = startUrl,
            scope = scope,
            themeColor = themeColor,
            backgroundColor = backgroundColor,
            display = display,
            icons = allIcons,
        )
    }

    fun fallbackManifest(
        pageUrl: String,
        fallbackName: String,
        fallbackColor: Int,
        fallbackIcons: List<IconCandidate> = emptyList(),
    ): ManifestData = ManifestData(
        name = sanitizeName(fallbackName),
        startUrl = pageUrl,
        scope = defaultScopeFor(pageUrl),
        themeColor = fallbackColor,
        backgroundColor = 0,
        display = "standalone",
        icons = pickBestIcons(fallbackIcons),
    )

    /**
     * Insert or update a [WebApp], deduplicating by normalized `startUrl` + `spaceId`.
     * Returns `(updatedList, savedApp)`.
     */
    fun upsert(existing: List<WebApp>, incoming: WebApp): Pair<List<WebApp>, WebApp> {
        val norm = normalizeUrlForDedup(incoming.startUrl)
        val idx = existing.indexOfFirst {
            it.spaceId == incoming.spaceId && normalizeUrlForDedup(it.startUrl) == norm
        }
        if (idx >= 0) {
            val prev = existing[idx]
            val merged = incoming.copy(id = prev.id, createdAt = prev.createdAt)
            val out = existing.toMutableList()
            out[idx] = merged
            return out to merged
        }
        val out = (existing + incoming).takeLast(MAX_WEB_APPS)
        return out to incoming
    }

    /** Remap any installed web apps bound to [deletedSpaceId] onto [Spaces.DEFAULT_ID]. */
    fun remapSpace(existing: List<WebApp>, deletedSpaceId: String): Pair<List<WebApp>, Int> {
        var count = 0
        val out = existing.map { app ->
            if (app.spaceId == deletedSpaceId) {
                count++
                app.copy(spaceId = Spaces.DEFAULT_ID)
            } else app
        }
        return out to count
    }

    fun findById(list: List<WebApp>, id: String?): WebApp? =
        if (id == null) null else list.firstOrNull { it.id == id }

    // ---- Pure Kotlin JSON codec (JUnit 4 testable without org.json stubs) ----

    fun encodeJson(list: List<WebApp>): String = buildString {
        append('[')
        var first = true
        for (a in list.take(MAX_WEB_APPS)) {
            if (!isSafeId(a.id) || !isInstallableUrl(a.startUrl)) continue
            if (!first) append(',')
            first = false
            append('{')
            append("\"id\":").append(ExtMeta.jsonQuote(a.id))
            append(",\"name\":").append(ExtMeta.jsonQuote(sanitizeName(a.name)))
            append(",\"startUrl\":").append(ExtMeta.jsonQuote(a.startUrl))
            append(",\"scope\":").append(ExtMeta.jsonQuote(a.scope))
            append(",\"themeColor\":").append(a.themeColor)
            append(",\"backgroundColor\":").append(a.backgroundColor)
            append(",\"display\":").append(ExtMeta.jsonQuote(a.display))
            append(",\"spaceId\":").append(ExtMeta.jsonQuote(a.spaceId))
            append(",\"iconPath\":").append(ExtMeta.jsonQuote(a.iconPath))
            append(",\"createdAt\":").append(a.createdAt)
            append('}')
        }
        append(']')
    }

    fun decodeJson(raw: String?): List<WebApp> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { MiniJson.parseArray(raw) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<WebApp>(minOf(arr.size, MAX_WEB_APPS))
        for (entry in arr) {
            if (out.size >= MAX_WEB_APPS) break
            val m = entry as? Map<*, *> ?: continue
            val id = m["id"] as? String ?: continue
            if (!isSafeId(id) || !seen.add(id)) continue
            val startUrl = m["startUrl"] as? String ?: continue
            if (!isInstallableUrl(startUrl)) continue
            val scope = (m["scope"] as? String)?.takeIf { isSameOrigin(it, startUrl) } ?: defaultScopeFor(startUrl)
            val name = sanitizeName(m["name"] as? String)
            val color = (m["themeColor"] as? Number)?.toInt() ?: Spaces.DEFAULT_COLOR
            val bgColor = (m["backgroundColor"] as? Number)?.toInt() ?: 0
            val display = (m["display"] as? String)?.takeIf { it in VALID_DISPLAY } ?: "standalone"
            val spaceId = (m["spaceId"] as? String)?.takeIf { it.isNotBlank() } ?: Spaces.DEFAULT_ID
            val iconPath = (m["iconPath"] as? String).orEmpty()
            val createdAt = (m["createdAt"] as? Number)?.toLong() ?: 0L
            out += WebApp(id, name, startUrl, scope, color, bgColor, display, spaceId, iconPath, createdAt)
        }
        return out
    }

    private fun parseUri(raw: String?): URI? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { URI(it) }.getOrNull() }

    /** Minimal recursive-descent JSON parser (objects, arrays, strings, numbers, bools, null). */
    internal object MiniJson {
        fun parseObject(s: String): Map<String, Any?>? {
            val p = Parser(s)
            p.skipWs()
            if (p.peek() != '{') return null
            return p.readObject()
        }

        fun parseArray(s: String): List<Any?>? {
            val p = Parser(s)
            p.skipWs()
            if (p.peek() != '[') return null
            return p.readArray()
        }

        private class Parser(private val s: String) {
            private var i = 0
            fun peek(): Char? = if (i < s.length) s[i] else null
            fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
            private fun consume(c: Char): Boolean {
                if (i < s.length && s[i] == c) { i++; return true }
                return false
            }
            private fun expect(c: Char) {
                if (!consume(c)) throw IllegalArgumentException("Expected '$c' at $i")
            }

            fun readObject(): Map<String, Any?> {
                expect('{')
                val map = LinkedHashMap<String, Any?>()
                skipWs()
                if (consume('}')) return map
                while (true) {
                    skipWs()
                    val key = readString()
                    skipWs()
                    expect(':')
                    skipWs()
                    map[key] = readValue()
                    skipWs()
                    when {
                        consume(',') -> continue
                        consume('}') -> return map
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $i")
                    }
                }
            }

            fun readArray(): List<Any?> {
                expect('[')
                val list = ArrayList<Any?>()
                skipWs()
                if (consume(']')) return list
                while (true) {
                    skipWs()
                    list += readValue()
                    skipWs()
                    when {
                        consume(',') -> continue
                        consume(']') -> return list
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $i")
                    }
                }
            }

            private fun readValue(): Any? {
                val ch = peek() ?: throw IllegalArgumentException("Unexpected EOF")
                return when {
                    ch == '{' -> readObject()
                    ch == '[' -> readArray()
                    ch == '"' -> readString()
                    s.startsWith("true", i) -> { i += 4; true }
                    s.startsWith("false", i) -> { i += 5; false }
                    s.startsWith("null", i) -> { i += 4; null }
                    ch == '-' || ch.isDigit() -> readNumber()
                    else -> throw IllegalArgumentException("Unexpected '$ch' at $i")
                }
            }

            private fun readNumber(): Number {
                val start = i
                if (peek() == '-') i++
                while (i < s.length && s[i].isDigit()) i++
                var isFloat = false
                if (peek() == '.') {
                    isFloat = true; i++
                    while (i < s.length && s[i].isDigit()) i++
                }
                if (peek() == 'e' || peek() == 'E') {
                    isFloat = true; i++
                    if (peek() == '+' || peek() == '-') i++
                    while (i < s.length && s[i].isDigit()) i++
                }
                val tok = s.substring(start, i)
                return if (isFloat) tok.toDouble() else tok.toLong()
            }

            private fun readString(): String {
                expect('"')
                val sb = StringBuilder()
                while (i < s.length) {
                    val ch = s[i++]
                    if (ch == '"') return sb.toString()
                    if (ch == '\\') {
                        if (i >= s.length) throw IllegalArgumentException("Truncated escape")
                        when (val esc = s[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("Short unicode escape")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else sb.append(ch)
                }
                throw IllegalArgumentException("Unterminated string")
            }
        }
    }
}
