package app.ember.browser

import app.ember.browser.ext.ExtMeta

/**
 * Named, color-accented tab workspaces with optional `ProfileStore` cookie/storage isolation.
 * Pure Kotlin (no Android framework dependencies) so serialization and rules are JVM-testable.
 */
data class Space(
    val id: String,
    val name: String,
    val color: Int,
    val isolated: Boolean = false,
    val created: Long = 0L,
)

object Spaces {
    const val DEFAULT_ID = "default"
    const val DEFAULT_NAME = "OSIRIS"
    const val DEFAULT_COLOR = 0xFF4F8EF7.toInt()
    const val INCOGNITO_PROFILE = "incognito"
    const val SPACE_PROFILE_PREFIX = "space_"
    const val MAX_SPACES = 12
    const val MAX_NAME_LEN = 24

    /** Curated accent swatches legible across Black, White, and Paper themes. */
    val COLORS: List<Int> = listOf(
        DEFAULT_COLOR,
        0xFF8B6CF7.toInt(), // violet
        0xFF14B8A6.toInt(), // teal
        0xFF22C55E.toInt(), // emerald
        0xFFF59E0B.toInt(), // amber
        0xFFEF6C4D.toInt(), // coral
        0xFFEC4899.toInt(), // rose
        0xFF64748B.toInt(), // slate
    )

    private val SAFE_CUSTOM_ID = Regex("^[a-f0-9]{8,16}$")

    fun defaultSpace(): Space = Space(
        id = DEFAULT_ID,
        name = DEFAULT_NAME,
        color = DEFAULT_COLOR,
        isolated = false,
        created = 0L,
    )

    fun isSafeCustomId(id: String?): Boolean =
        id != null && id != DEFAULT_ID && id != INCOGNITO_PROFILE && SAFE_CUSTOM_ID.matches(id)

    fun sanitizeName(raw: String?): String {
        val clean = raw.orEmpty()
            .replace(Regex("""[\u0000-\u001f\u007f]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(MAX_NAME_LEN)
            .trim()
        return clean.ifEmpty { "Space" }
    }

    /** Guarantee `"default"` exists at index 0 named `"OSIRIS"` (non-isolated), drop invalid/duplicate IDs, and cap count. */
    fun sanitizeSpaces(raw: List<Space>): List<Space> {
        val def = raw.firstOrNull { it.id == DEFAULT_ID }?.let {
            it.copy(name = DEFAULT_NAME, isolated = false)
        } ?: defaultSpace()
        val out = ArrayList<Space>(MAX_SPACES)
        out += def
        val seen = HashSet<String>().apply { add(DEFAULT_ID) }
        for (s in raw) {
            if (out.size >= MAX_SPACES) break
            if (!isSafeCustomId(s.id) || !seen.add(s.id)) continue
            out += s.copy(name = sanitizeName(s.name))
        }
        return out
    }

    fun resolveSpaceId(candidate: String?, spaces: List<Space>): String =
        if (candidate != null && spaces.any { it.id == candidate }) candidate else DEFAULT_ID

    fun findSpace(id: String?, spaces: List<Space>): Space {
        val resolved = resolveSpaceId(id, spaces)
        return spaces.firstOrNull { it.id == resolved } ?: defaultSpace()
    }

    /**
     * WebView `ProfileStore` profile name for a tab, or `null` for the default profile.
     * Incognito always uses [INCOGNITO_PROFILE] (never a Space profile).
     */
    fun profileNameFor(space: Space?, incognito: Boolean, multiProfileSupported: Boolean): String? {
        if (!multiProfileSupported) return null
        if (incognito) return INCOGNITO_PROFILE
        if (space != null && space.isolated && isSafeCustomId(space.id)) {
            return SPACE_PROFILE_PREFIX + space.id
        }
        return null
    }

    /** Session-scoped key for `httpFallbackSet` / `sslBypassHosts` so isolated Spaces never bleed. */
    fun scopeKeyFor(spaceId: String, incognito: Boolean): String =
        if (incognito) "i" else "s:$spaceId"

    /** True if [profileName] is an orphaned `"space_<id>"` not owned by any live isolated Space. */
    fun isOrphanProfile(profileName: String, spaces: List<Space>): Boolean {
        if (!profileName.startsWith(SPACE_PROFILE_PREFIX)) return false
        val id = profileName.removePrefix(SPACE_PROFILE_PREFIX)
        return spaces.none { it.isolated && it.id == id }
    }

    /** True when changing a tab from [fromSpace] to [toSpace] crosses a WebView profile boundary. */
    fun needsWebViewRebuild(fromSpace: Space?, toSpace: Space?, incognito: Boolean, multiProfileSupported: Boolean): Boolean {
        if (incognito || !multiProfileSupported) return false
        return profileNameFor(fromSpace, incognito = false, multiProfileSupported = true) !=
            profileNameFor(toSpace, incognito = false, multiProfileSupported = true)
    }

    fun <T> filterTabsForSpace(tabs: List<T>, spaceId: String, spaceIdOf: (T) -> String): List<T> =
        tabs.filter { spaceIdOf(it) == spaceId }

    /** Return only unpinned tabs belonging to [spaceId] so close-all never touches other Spaces. */
    fun <T> unpinnedInSpace(
        tabs: List<T>,
        spaceId: String,
        spaceIdOf: (T) -> String,
        pinnedOf: (T) -> Boolean,
    ): List<T> = tabs.filter { spaceIdOf(it) == spaceId && !pinnedOf(it) }

    /** Reorder only tabs belonging to [spaceId], preserving every other Space's relative order and slots. */
    fun <T> reorderWithinSpace(
        tabs: List<T>,
        orderedSpaceIds: List<Long>,
        spaceId: String,
        idOf: (T) -> Long,
        spaceIdOf: (T) -> String,
    ): List<T> {
        val inSpace = tabs.filter { spaceIdOf(it) == spaceId }
        if (inSpace.size <= 1) return tabs
        val pos = orderedSpaceIds.withIndex().associate { it.value to it.index }
        val sorted = inSpace.sortedBy { pos[idOf(it)] ?: Int.MAX_VALUE }
        var k = 0
        return tabs.map { item -> if (spaceIdOf(item) == spaceId) sorted[k++] else item }
    }

    /** Return whether [id] is allowed to be deleted (`"default"` cannot be deleted). */
    fun canDelete(id: String): Boolean = id != DEFAULT_ID

    /** Compute the next active Space ID after deleting [deletedId]. */
    fun nextActiveAfterDelete(activeId: String, deletedId: String, remaining: List<Space>): String =
        if (activeId == deletedId) DEFAULT_ID else resolveSpaceId(activeId, remaining)

    // ---- Pure Kotlin JSON codec (no org.json dependency so JUnit 4 tests work without stubs) ----

    fun encodeJson(spaces: List<Space>): String = buildString {
        append('[')
        sanitizeSpaces(spaces).forEachIndexed { idx, s ->
            if (idx > 0) append(',')
            append('{')
            append("\"id\":").append(ExtMeta.jsonQuote(s.id))
            append(",\"name\":").append(ExtMeta.jsonQuote(s.name))
            append(",\"color\":").append(s.color)
            append(",\"isolated\":").append(s.isolated)
            append(",\"created\":").append(s.created)
            append('}')
        }
        append(']')
    }

    fun decodeJson(raw: String?): List<Space> {
        if (raw.isNullOrBlank()) return listOf(defaultSpace())
        val parsed = runCatching { JsonMini.parseArray(raw) }.getOrNull() ?: return listOf(defaultSpace())
        val list = parsed.mapNotNull { m ->
            val id = m["id"] as? String ?: return@mapNotNull null
            val name = m["name"] as? String ?: return@mapNotNull null
            val color = (m["color"] as? Number)?.toInt() ?: DEFAULT_COLOR
            val isolated = (m["isolated"] as? Boolean) ?: false
            val created = (m["created"] as? Number)?.toLong() ?: 0L
            Space(id = id, name = name, color = color, isolated = isolated, created = created)
        }
        return sanitizeSpaces(list)
    }

    private object JsonMini {
        fun parseArray(s: String): List<Map<String, Any?>> {
            val p = Parser(s)
            p.skipWs()
            if (!p.consume('[')) return emptyList()
            val out = ArrayList<Map<String, Any?>>()
            p.skipWs()
            if (p.peek() == ']') return out
            while (true) {
                p.skipWs()
                out += p.readObject()
                p.skipWs()
                when {
                    p.consume(',') -> continue
                    p.consume(']') -> return out
                    else -> throw IllegalArgumentException("Expected ',' or ']'")
                }
            }
        }

        private class Parser(private val s: String) {
            private var i = 0
            fun peek(): Char? = if (i < s.length) s[i] else null
            fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
            fun consume(c: Char): Boolean {
                if (i < s.length && s[i] == c) { i++; return true }
                return false
            }
            fun expect(c: Char) { if (!consume(c)) throw IllegalArgumentException("Expected '$c'") }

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
                        else -> throw IllegalArgumentException("Expected ',' or '}'")
                    }
                }
            }

            fun readValue(): Any? {
                val ch = peek() ?: throw IllegalArgumentException("Unexpected EOF")
                return when {
                    ch == '"' -> readString()
                    s.startsWith("true", i) -> { i += 4; true }
                    s.startsWith("false", i) -> { i += 5; false }
                    s.startsWith("null", i) -> { i += 4; null }
                    ch == '-' || ch.isDigit() -> readNumber()
                    else -> throw IllegalArgumentException("Unexpected char '$ch'")
                }
            }

            fun readNumber(): Number {
                val start = i
                if (peek() == '-') i++
                val intStart = i
                while (i < s.length && s[i].isDigit()) i++
                if (i == intStart) throw IllegalArgumentException("Invalid number")
                var isFloat = false
                if (peek() == '.') {
                    isFloat = true
                    i++
                    val fracStart = i
                    while (i < s.length && s[i].isDigit()) i++
                    if (i == fracStart) throw IllegalArgumentException("Invalid fraction")
                }
                if (peek() == 'e' || peek() == 'E') {
                    isFloat = true
                    i++
                    if (peek() == '+' || peek() == '-') i++
                    val expStart = i
                    while (i < s.length && s[i].isDigit()) i++
                    if (i == expStart) throw IllegalArgumentException("Invalid exponent")
                }
                val tok = s.substring(start, i)
                return if (isFloat) tok.toDouble() else tok.toLongOrNull() ?: tok.toDouble()
            }

            fun readString(): String {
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

/** Pure geometry, hit-testing, and release rules for the swipe-up-and-hold Space fan. */
object SpaceFanMath {
    enum class FanMode { MOVE, SWITCH }
    enum class FanAction { MOVE, SWITCH, CANCEL, OPEN_WALLET, CREATE_SPACE }
    data class OrbCenter(val x: Float, val y: Float)

    fun fanModeFor(isHome: Boolean, isInternal: Boolean, incognito: Boolean): FanMode = FanMode.SWITCH

    /**
     * Lay out [count] orbs above [anchorBottomY]. Uses a gentle single arc for <= 6 orbs,
     * and two compact staggered rows for 7..12 orbs so nothing clips off narrow screens.
     */
    fun computeOrbCenters(
        count: Int,
        centerX: Float,
        anchorBottomY: Float,
        maxWidth: Float,
        orbSize: Float,
        gap: Float,
    ): List<OrbCenter> {
        if (count <= 0) return emptyList()
        val half = orbSize / 2f
        val safeW = (maxWidth - orbSize).coerceAtLeast(0f)
        fun row(n: Int, baseY: Float, arcLift: Float): List<OrbCenter> {
            if (n == 1) return listOf(OrbCenter(centerX, baseY - arcLift))
            val idealSpan = (n - 1) * (orbSize + gap)
            val span = idealSpan.coerceAtMost(safeW)
            val step = span / (n - 1)
            val startX = centerX - span / 2f
            val mid = (n - 1) / 2f
            return List(n) { i ->
                val norm = if (mid == 0f) 0f else (i - mid) / mid // -1..1
                val lift = (1f - norm * norm) * arcLift
                OrbCenter(startX + i * step, baseY - lift)
            }
        }
        if (count <= 6) {
            return row(count, anchorBottomY - half, arcLift = if (count >= 3) orbSize * 0.32f else 0f)
        }
        val topCount = count / 2
        val botCount = count - topCount
        val rowPitch = orbSize + gap * 1.1f
        val bot = row(botCount, anchorBottomY - half, arcLift = orbSize * 0.14f)
        val top = row(topCount, anchorBottomY - half - rowPitch, arcLift = orbSize * 0.18f)
        return top + bot
    }

    /** Nearest orb center within [hitRadius], or `-1` if outside every orb's magnetic zone. */
    fun hitTestOrb(touchX: Float, touchY: Float, centers: List<OrbCenter>, hitRadius: Float): Int {
        if (centers.isEmpty() || hitRadius <= 0f) return -1
        val maxD2 = hitRadius * hitRadius
        var bestIdx = -1
        var bestD2 = maxD2
        for (i in centers.indices) {
            val dx = touchX - centers[i].x
            val dy = touchY - centers[i].y
            val d2 = dx * dx + dy * dy
            if (d2 <= bestD2) {
                bestD2 = d2
                bestIdx = i
            }
        }
        return bestIdx
    }

    // Once the fan is open, releasing on empty space cancels — Wallet is only for a quick flick
    // that never armed the fan (handled in Island). `pulledUp` kept for call-site compatibility.
    fun resolveFanRelease(
        hoveredSpaceId: String?,
        currentSpaceId: String,
        pulledUp: Boolean,
        mode: FanMode,
    ): FanAction = when {
        hoveredSpaceId != null && hoveredSpaceId == currentSpaceId -> FanAction.CANCEL
        hoveredSpaceId != null -> if (mode == FanMode.MOVE) FanAction.MOVE else FanAction.SWITCH
        else -> FanAction.CANCEL
    }

    /** Release rule for the single `+` Create Space orb shown when only the default Space exists. */
    fun resolveCreateRelease(hoveredCreate: Boolean, pulledUp: Boolean): FanAction = when {
        hoveredCreate -> FanAction.CREATE_SPACE
        else -> FanAction.CANCEL
    }
}
