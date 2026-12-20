package app.ember.browser.ext

import java.io.File

/**
 * Static compatibility checker for WebExtensions and userscripts/userstyles.
 * Pure Kotlin/JDK (no Android runtime calls) so it stays fast and JVM unit-testable.
 *
 * The capability tables mirror what [WebExtShim] actually implements today — including
 * honest distinction between working APIs and stubbed/no-op methods.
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

    private const val MAX_SCAN_FILE_BYTES = 2 * 1024 * 1024
    private const val MAX_SCAN_FILES = 25

    /** Working or stubbed members currently exposed on `chrome.*` / `browser.*` by [WebExtShim]. */
    val SHIMMED_APIS: Map<String, Set<String>> = mapOf(
        "runtime" to setOf(
            "id", "lastError", "getURL", "getManifest", "setUninstallURL", "openOptionsPage",
            "sendMessage", "connect", "onMessage", "onConnect", "onInstalled", "onStartup",
        ),
        "storage" to setOf("local", "sync", "session", "onChanged"),
        "tabs" to setOf(
            "query", "create", "update", "reload", "remove",
            "executeScript", "insertCSS", "removeCSS", "sendMessage",
            "onUpdated", "onActivated", "onRemoved",
        ),
        "action" to setOf("setBadgeText", "setBadgeBackgroundColor", "setTitle", "setIcon", "onClicked"),
        "browserAction" to setOf("setBadgeText", "setBadgeBackgroundColor", "setTitle", "setIcon", "onClicked"),
        "alarms" to setOf("create", "get", "getAll", "clear", "clearAll", "onAlarm"),
        "permissions" to setOf("contains", "getAll", "request", "remove", "onAdded", "onRemoved"),
        "commands" to setOf("getAll", "onCommand"),
        "contextMenus" to setOf("create", "update", "remove", "removeAll", "onClicked"),
        "fontSettings" to setOf("getFontList"),
        "windows" to setOf("getCurrent", "getLastFocused", "create", "update"),
        "scripting" to setOf("executeScript", "insertCSS", "removeCSS"),
        "i18n" to setOf("getMessage", "getUILanguage"),
        "extension" to setOf("getURL", "isAllowedFileSchemeAccess", "isAllowedIncognitoAccess"),
    )

    /** Shimmed members that are currently no-ops or incomplete stubs inside [WebExtShim]. */
    val PARTIAL_APIS: Set<String> = setOf(
        "runtime.openOptionsPage",
        "tabs.update", "tabs.reload", "tabs.remove",
        "tabs.executeScript", "tabs.insertCSS", "tabs.removeCSS",
        "scripting.executeScript", "scripting.insertCSS", "scripting.removeCSS",
        "contextMenus.create", "contextMenus.update", "contextMenus.remove", "contextMenus.removeAll",
        "commands.getAll",
        "permissions.remove",
        "windows.update",
        "alarms.create",
    )

    /** Namespaces known to be WebExtension APIs (so bare `chrome.cookies` accesses are caught too). */
    private val KNOWN_NAMESPACES: Set<String> = SHIMMED_APIS.keys + setOf(
        "webRequest", "declarativeNetRequest", "cookies", "proxy", "debugger",
        "nativeMessaging", "identity", "offscreen", "sidePanel", "devtools",
        "downloads", "history", "bookmarks", "sessions", "idle", "privacy",
        "management", "topSites", "omnibox", "tabCapture", "desktopCapture",
        "userScripts", "webNavigation", "notifications", "pageAction", "clipboard",
        "browsingData", "search", "tts",
    )

    private val API_CALL_RE = Regex("""\b(?:chrome|browser)\.([a-zA-Z_][a-zA-Z0-9_]*)(?:\.([a-zA-Z_][a-zA-Z0-9_]*))?""")
    private val GM_CALL_RE = Regex("""\b(GM_[a-zA-Z0-9_]+|GM\.[a-zA-Z0-9_]+)\b""")

    /** Extract `(namespace, member?)` references from JS source, skipping comments. */
    fun scanJsApis(js: String): Set<String> {
        val cleaned = stripComments(js)
        val out = LinkedHashSet<String>()
        for (m in API_CALL_RE.findAll(cleaned)) {
            val ns = m.groupValues[1]
            if (ns !in KNOWN_NAMESPACES) continue
            val member = m.groupValues[2]
            if (member.isEmpty()) out += ns else out += "$ns.$member"
        }
        return out
    }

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

    /**
     * Evaluate a parsed WebExtension package by inspecting its referenced JS files plus manifest notes.
     */
    fun checkPackage(
        pkgDir: File,
        manifest: WebExtPkg.Manifest,
        baseWarnings: List<String> = emptyList(),
    ): Report {
        val relPaths = LinkedHashSet<String>()
        manifest.background?.serviceWorker?.let(relPaths::add)
        manifest.background?.scripts?.forEach(relPaths::add)
        manifest.contentScripts.forEach { cs -> cs.js.forEach(relPaths::add) }

        val refs = LinkedHashSet<String>()
        val rootCanonical = runCatching { pkgDir.canonicalPath }.getOrNull()
        var scanned = 0
        for (rel in relPaths) {
            if (scanned >= MAX_SCAN_FILES) break
            val f = File(pkgDir, rel)
            if (!f.isFile || !f.name.endsWith(".js", ignoreCase = true) && !f.name.endsWith(".mjs", ignoreCase = true)) continue
            if (rootCanonical != null) {
                val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
                if (!fc.startsWith(rootCanonical + File.separator)) continue
            }
            if (f.length() > MAX_SCAN_FILE_BYTES) continue
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            refs += scanJsApis(text)
            scanned++
        }

        val missing = LinkedHashSet<String>()
        val partial = LinkedHashSet<String>()
        for (ref in refs) {
            val dot = ref.indexOf('.')
            if (dot < 0) {
                if (ref !in SHIMMED_APIS) missing += ref
                continue
            }
            val ns = ref.substring(0, dot)
            val member = ref.substring(dot + 1)
            val supportedMembers = SHIMMED_APIS[ns]
            when {
                supportedMembers == null -> missing += ref
                member !in supportedMembers -> missing += ref
                ref in PARTIAL_APIS -> partial += ref
            }
        }

        val notes = LinkedHashSet<String>()
        notes += baseWarnings
        if (manifest.background?.isModule == true) {
            notes += "ES module background script (check runtime if imports fail)"
        }
        if (manifest.contentScripts.any { it.world == "MAIN" }) {
            notes += "Uses MAIN-world content script injection"
        }

        val missingList = missing.toList().sorted()
        val partialList = partial.toList().sorted()
        val noteList = notes.toList()
        return buildReport(missingList, partialList, noteList)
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
