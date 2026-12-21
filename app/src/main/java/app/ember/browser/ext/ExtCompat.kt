package app.ember.browser.ext

/**
 * Static compatibility checker for userscripts and userstyles.
 * Pure Kotlin/JDK (no Android runtime calls) so it stays fast and JVM unit-testable.
 */
object ExtCompat {

    enum class Verdict(val label: String) {
        WORKS("Works"),
        PARTIAL("Partial"),
        BLOCKED("Won't work"),
    }

    data class Report(
        val verdict: Verdict,
        val summary: String,
        val missingApis: List<String> = emptyList(),
        val partialApis: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
    )

    private val GM_CALL_RE = Regex("""\b(GM_[a-zA-Z0-9_]+|GM\.[a-zA-Z0-9_]+)\b""")

    /** Extract `GM_*` / `GM.*` calls from userscript source, skipping comments. */
    fun scanGmCalls(js: String): Set<String> {
        val cleaned = stripComments(js)
        val out = LinkedHashSet<String>()
        for (m in GM_CALL_RE.findAll(cleaned)) {
            val name = m.groupValues[1]
            if (name == "GM_info" || name == "GM.info") continue
            out += name
        }
        return out
    }

    /** Evaluate a userscript or userstyle from its parsed metadata and source body. */
    fun checkScript(meta: ExtMeta.ParsedMeta, body: String): Report {
        if (meta.kind == "userstyle") {
            val notes = meta.warnings.distinct()
            return if (notes.isEmpty()) {
                Report(Verdict.WORKS, "All style features supported")
            } else {
                Report(Verdict.PARTIAL, "${notes.size} note${if (notes.size == 1) "" else "s"}", notes = notes)
            }
        }
        val missing = LinkedHashSet<String>()
        for (g in meta.grants) {
            if (g !in ExtMeta.SUPPORTED_GRANTS) missing += g
        }
        for (call in scanGmCalls(body)) {
            if (call !in ExtMeta.SUPPORTED_GRANTS) missing += call
        }
        val notes = meta.warnings.filterNot { it.startsWith("Unsupported @grant:") }.distinct()
        return buildReport(missing.toList().sorted(), emptyList(), notes)
    }

    private fun buildReport(
        missing: List<String>,
        partial: List<String>,
        notes: List<String>,
    ): Report {
        if (missing.isEmpty() && partial.isEmpty() && notes.isEmpty()) {
            return Report(Verdict.WORKS, "All detected APIs supported")
        }
        val parts = ArrayList<String>(3)
        if (missing.isNotEmpty()) parts += "${missing.size} missing"
        if (partial.isNotEmpty()) parts += "${partial.size} partial"
        if (notes.isNotEmpty() && missing.isEmpty() && partial.isEmpty()) parts += "${notes.size} note${if (notes.size == 1) "" else "s"}"
        return Report(
            verdict = Verdict.PARTIAL,
            summary = parts.joinToString(" · "),
            missingApis = missing,
            partialApis = partial,
            notes = notes,
        )
    }

    /** Strip `//` and `/* ... */` comments while preserving string literals roughly so URLs aren't mangled. */
    internal fun stripComments(src: String): String {
        val sb = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val ch = src[i]
            if (ch == '"' || ch == '\'' || ch == '`') {
                val quote = ch
                sb.append(ch); i++
                while (i < n) {
                    val c = src[i]
                    sb.append(c)
                    if (c == '\\' && i + 1 < n) {
                        sb.append(src[i + 1]); i += 2; continue
                    }
                    i++
                    if (c == quote) break
                }
                continue
            }
            if (ch == '/' && i + 1 < n) {
                val next = src[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < n && src[i] != '\n') i++
                    continue
                }
                if (next == '*') {
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                    sb.append(' ')
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }
}
