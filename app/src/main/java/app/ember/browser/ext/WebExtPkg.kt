package app.ember.browser.ext

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Tier 2 WebExtension package loader (`.crx` / `.xpi` / `.zip`, MV2 / MV3):
 * CRX2/CRX3 header stripping, zip-slip & zip-bomb safe extraction, manifest.json + _locales parsing,
 * and install-time compatibility warnings (no permission gate). Pure Kotlin/JDK for JVM unit testing.
 */
object WebExtPkg {

    /** Chrome version this browser claims (UA fallback); minimum_chrome_version above it warns at install. */
    const val CLAIMED_CHROME_VERSION = "131.0.0.0"

    // Sized for real large extensions (uBlock Origin / AdGuard class: filter-list
    // assets unpack well past 25 MB, DNR rulesets/wasm pass 8 MB in one file, and
    // _locales push file counts past 1,000), while still bounding zip-bomb disk
    // use. The archive cap is lower because the package is held in RAM to unpack.
    const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
    const val MAX_UNPACKED_BYTES = 256 * 1024 * 1024
    const val MAX_SINGLE_FILE_BYTES = 64 * 1024 * 1024
    const val MAX_FILE_COUNT = 5_000
    private const val MAX_CRX_HEADER_BYTES = 2 * 1024 * 1024

    /**
     * Permissions that hard-block install. Empty on purpose: nothing is rejected for a
     * permission any more — partially supported APIs install with a warning instead.
     * Kept (rather than deleted) because ExtStoreParser still consults it for store ranking.
     */
    internal val UNSUPPORTED_PERMS: Set<String> = emptySet()

    /** Manifest keys that install fine but only partially work on Android WebView. */
    private val PARTIAL_MANIFEST_KEYS = mapOf(
        "devtools_page" to "Partial support: DevTools panels (devtools_page) are not shown on Android WebView",
        "chrome_url_overrides" to "Partial support: custom new-tab/history overrides (chrome_url_overrides) are not applied",
    )

    /**
     * Permissions whose APIs are only partially implemented (see ExtCompat.PARTIAL_APIS).
     * Fully working ones (cookies, downloads, notifications, history, bookmarks, management,
     * topSites, sessions, idle, power, search, tts, sidePanel, alarms, scripting,
     * webNavigation, declarativeNetRequest, …) deliberately stay out so they don't warn.
     */
    internal val PARTIAL_PERMS = setOf(
        // Blocking header rewriting is approximated by the host, not a true blocking listener.
        "webRequest",
        "webRequestBlocking",
        // Auth flows depend on what the host can broker.
        "identity",
        "offscreen",
        "userScripts",
        // Menu/command registration works; the surrounding UI/keyboard surface is partial.
        "contextMenus",
        "commands",
        // No real implementation behind these yet; they install and degrade instead of rejecting.
        "nativeMessaging",
        "proxy",
        "debugger",
        "tabCapture",
        "desktopCapture",
        "devtools",
    )

    data class ContentScript(
        val matches: List<String>,
        val excludeMatches: List<String> = emptyList(),
        val js: List<String> = emptyList(),
        val css: List<String> = emptyList(),
        val runAt: String = "document_idle",
        val allFrames: Boolean = false,
        val world: String = "ISOLATED",
        val matchAboutBlank: Boolean = false,
        val matchOriginAsFallback: Boolean = false,
        val includeGlobs: List<String> = emptyList(),
        val excludeGlobs: List<String> = emptyList(),
        /** "author" (default) or "user" — cascade origin for injected CSS. */
        val cssOrigin: String = "author",
        /** Registered scripts only; manifest content scripts always persist. */
        val persistAcrossSessions: Boolean = true,
    )

    data class Background(
        val serviceWorker: String? = null,
        val scripts: List<String> = emptyList(),
        val page: String? = null,
        val isModule: Boolean = false,
        /** MV2 default true, MV3 (service worker) default false; manifest value wins. */
        val persistent: Boolean = true,
    )

    data class Action(
        val defaultPopup: String? = null,
        val defaultTitle: String = "",
        val defaultIcon: String? = null,
    )

    data class WebAccessibleEntry(
        val resources: List<String>,
        /** MV3 `matches`; empty when the entry is extension-only. MV2 string lists become `<all_urls>`. */
        val matches: List<String> = emptyList(),
        /** MV3 `extension_ids` ("*" = any extension); empty when the entry is web-only. */
        val extensionIds: List<String> = emptyList(),
    )

    data class DnrRuleset(
        val id: String,
        val enabled: Boolean,
        val path: String,
    )

    data class Manifest(
        val manifestVersion: Int,
        val name: String,
        val version: String,
        val description: String,
        val defaultLocale: String?,
        val permissions: List<String>,
        val hostPermissions: List<String>,
        val contentScripts: List<ContentScript>,
        val background: Background?,
        val action: Action?,
        val optionsPage: String?,
        val iconPath: String?,
        val webAccessible: List<WebAccessibleEntry>,
        val dnrRulesets: List<DnrRuleset>,
        val locales: Map<String, String>,
        val storeId: String? = null,
        /** Stable package identity: Gecko id, or Chrome id derived from manifest `key`. */
        val identityId: String? = null,
        /** `optional_permissions` (non-host part); NOT merged into [permissions] until granted. */
        val optionalPermissions: List<String> = emptyList(),
        /** `optional_host_permissions` + host patterns from `optional_permissions`; not granted yet. */
        val optionalHostPermissions: List<String> = emptyList(),
        /** `commands`: command name -> description (locale-resolved). */
        val commands: Map<String, String> = emptyMap(),
        /** `side_panel.default_path` (or Firefox `sidebar_action.default_panel`). */
        val sidePanelPath: String? = null,
        val devtoolsPage: String? = null,
        /** `chrome_url_overrides`: page kind ("newtab"/"history"/"bookmarks") -> extension page. */
        val chromeUrlOverrides: Map<String, String> = emptyMap(),
        /** `omnibox.keyword`. */
        val omniboxKeyword: String? = null,
        /** `sandbox.pages`. */
        val sandboxPages: List<String> = emptyList(),
        /** `externally_connectable.matches`. */
        val externallyConnectableMatches: List<String> = emptyList(),
        /** `externally_connectable.ids` ("*" = any extension). */
        val externallyConnectableIds: List<String> = emptyList(),
    )

    sealed class ParseResult {
        data class Accepted(
            val manifest: Manifest,
            val warnings: List<String>,
            val compat: ExtCompat.Report? = null,
        ) : ParseResult()
        data class Rejected(val name: String, val reasons: List<String>) : ParseResult()
    }

    /** True when a filename/URL looks like a WebExtension package (`.crx`, `.xpi`, or `.zip`). */
    fun isPackageName(urlOrName: String): Boolean {
        val clean = urlOrName.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return clean.endsWith(".crx") || clean.endsWith(".xpi") || clean.endsWith(".zip") || clean.endsWith("/crx")
    }

    /**
     * Strip CRX3 or CRX2 binary header if present and return raw ZIP bytes.
     * Supports raw ZIP/XPI (`PK\x03\x04`), CRX3 (`Cr24` v3), and CRX2 (`Cr24` v2).
     */
    fun stripCrxHeader(bytes: ByteArray): ByteArray {
        if (bytes.size < 4) throw IllegalArgumentException("Package is too small")
        if (bytes.size > MAX_ARCHIVE_BYTES) throw SecurityException("Package exceeds ${MAX_ARCHIVE_BYTES / (1024 * 1024)} MB limit (${bytes.size / (1024 * 1024)} MB)")

        // Raw ZIP / XPI
        if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())
        ) {
            return bytes
        }

        // CRX magic "Cr24"
        if (bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte() &&
            bytes[2] == '2'.code.toByte() && bytes[3] == '4'.code.toByte()
        ) {
            if (bytes.size < 12) throw IllegalArgumentException("Truncated CRX header")
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val version = bb.getInt(4)
            val zipOffset = when (version) {
                3 -> {
                    val hdrLen = bb.getInt(8)
                    if (hdrLen < 0 || hdrLen > MAX_CRX_HEADER_BYTES) {
                        throw SecurityException("Invalid CRX3 header length: $hdrLen")
                    }
                    12 + hdrLen
                }
                2 -> {
                    if (bytes.size < 16) throw IllegalArgumentException("Truncated CRX2 header")
                    val pubLen = bb.getInt(8)
                    val sigLen = bb.getInt(12)
                    if (pubLen < 0 || sigLen < 0 || pubLen.toLong() + sigLen.toLong() > MAX_CRX_HEADER_BYTES) {
                        throw SecurityException("Invalid CRX2 header lengths")
                    }
                    16 + pubLen + sigLen
                }
                else -> throw IllegalArgumentException("Unsupported CRX version: $version")
            }
            if (zipOffset >= bytes.size - 4 ||
                bytes[zipOffset] != 0x50.toByte() || bytes[zipOffset + 1] != 0x4B.toByte()
            ) {
                throw IllegalArgumentException("CRX archive payload is not a valid ZIP")
            }
            return bytes.copyOfRange(zipOffset, bytes.size)
        }

        throw IllegalArgumentException("Unsupported package format (expected .crx, .xpi, or .zip)")
    }

    /**
     * Safely unpack [zipBytes] into [destDir] with strict zip-slip canonical path checking
     * and zip-bomb size/count caps.
     */
    fun extractZip(zipBytes: ByteArray, destDir: File) {
        destDir.mkdirs()
        val destCanon = destDir.canonicalPath + File.separator
        var fileCount = 0
        var totalBytes = 0L
        val buf = ByteArray(16 * 1024)

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rawName = entry.name.replace('\\', '/')
                if (rawName.isEmpty() || '\u0000' in rawName || rawName.startsWith("/")) {
                    throw SecurityException("Unsafe zip entry path: $rawName")
                }
                if (rawName.split('/').any { it == ".." }) {
                    throw SecurityException("Zip path traversal blocked: $rawName")
                }
                val outFile = File(destDir, rawName)
                val outCanon = outFile.canonicalPath
                if (!outCanon.startsWith(destCanon) && outCanon != destDir.canonicalPath) {
                    throw SecurityException("Zip-slip blocked: $rawName")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    fileCount++
                    if (fileCount > MAX_FILE_COUNT) {
                        throw SecurityException("Package exceeds $MAX_FILE_COUNT files limit")
                    }
                    outFile.parentFile?.mkdirs()
                    var entryBytes = 0L
                    outFile.outputStream().use { out ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            entryBytes += n
                            totalBytes += n
                            if (entryBytes > MAX_SINGLE_FILE_BYTES) {
                                throw SecurityException("File exceeds ${MAX_SINGLE_FILE_BYTES / (1024 * 1024)} MB limit: $rawName")
                            }
                            if (totalBytes > MAX_UNPACKED_BYTES) {
                                throw SecurityException("Unpacked package exceeds ${MAX_UNPACKED_BYTES / (1024 * 1024)} MB limit")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
    }

    /** Component-wise Chrome version compare ("120" < "120.0.1" < "131"); non-numeric parts count as 0. */
    internal fun compareChromeVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.trim().toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.trim().toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrNull(i) ?: 0) - (pb.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }

    /** Parse `manifest.json` + `_locales` inside [pkgDir] and run the Tier 2 compatibility gate. */
    fun parseAndValidate(pkgDir: File, storeId: String? = null): ParseResult {
        val mf = File(pkgDir, "manifest.json")
        if (!mf.isFile) {
            return ParseResult.Rejected("Extension", listOf("Archive is missing manifest.json"))
        }
        val root = runCatching { MiniJson.parse(stripBom(mf.readText(Charsets.UTF_8))) as? Map<*, *> }.getOrNull()
            ?: return ParseResult.Rejected("Extension", listOf("manifest.json is not a valid JSON object"))

        val mv = (root["manifest_version"] as? Number)?.toInt() ?: 0
        if (mv != 2 && mv != 3) {
            return ParseResult.Rejected("Extension", listOf("Unsupported manifest_version: $mv (expected 2 or 3)"))
        }

        val defaultLocale = str(root["default_locale"])
        val locales = loadLocaleMessages(pkgDir, defaultLocale)
        fun loc(raw: String?): String = resolveMsg(raw.orEmpty(), locales)

        val name = loc(str(root["name"])).ifBlank { "Extension" }
        val version = str(root["version"]).orEmpty()
        val description = loc(str(root["description"]))

        // No install gate beyond a missing/invalid manifest: unsupported or partial
        // APIs install and degrade, surfaced as warnings only.
        val warnings = ArrayList<String>()

        val minChrome = str(root["minimum_chrome_version"])?.takeIf(String::isNotBlank)
        if (minChrome != null && compareChromeVersions(minChrome, CLAIMED_CHROME_VERSION) > 0) {
            warnings += "Requires Chrome $minChrome or newer (this browser claims " +
                "$CLAIMED_CHROME_VERSION); some features may not work"
        }

        for ((k, msg) in PARTIAL_MANIFEST_KEYS) {
            if (root[k] != null) warnings += msg
        }

        // Permissions & host permissions
        val rawPerms = strList(root["permissions"])
        val permissions = ArrayList<String>()
        val hostPerms = LinkedHashSet<String>()
        for (p in rawPerms) {
            if (isHostPattern(p)) hostPerms += p else permissions += p
        }
        for (hp in strList(root["host_permissions"])) {
            hostPerms += hp
        }

        for (p in permissions) {
            if (p in PARTIAL_PERMS) {
                warnings += "Partial support for permission: $p"
            }
        }

        // Optional permissions stay ungranted: kept apart from permissions/hostPermissions
        // so permissions.contains can answer for them without granting anything.
        val optionalPermissions = ArrayList<String>()
        val optionalHostPerms = LinkedHashSet<String>()
        for (p in strList(root["optional_permissions"])) {
            if (isHostPattern(p)) optionalHostPerms += p else optionalPermissions += p
        }
        for (hp in strList(root["optional_host_permissions"])) {
            optionalHostPerms += hp
        }

        // Content scripts
        val contentScripts = ArrayList<ContentScript>()
        for (item in listOfMaps(root["content_scripts"])) {
            val matches = strList(item["matches"])
            if (matches.isEmpty()) continue
            val js = strList(item["js"]).mapNotNull(::cleanRelPath)
            val css = strList(item["css"]).mapNotNull(::cleanRelPath)
            if (js.isEmpty() && css.isEmpty()) continue
            val runAt = str(item["run_at"])?.takeIf { it in setOf("document_start", "document_end", "document_idle") }
                ?: "document_idle"
            val world = if (str(item["world"]).equals("MAIN", ignoreCase = true)) "MAIN" else "ISOLATED"
            contentScripts += ContentScript(
                matches = matches,
                excludeMatches = strList(item["exclude_matches"]),
                js = js,
                css = css,
                runAt = runAt,
                allFrames = item["all_frames"] == true,
                world = world,
                matchAboutBlank = item["match_about_blank"] == true,
                matchOriginAsFallback = item["match_origin_as_fallback"] == true,
                includeGlobs = strList(item["include_globs"]),
                excludeGlobs = strList(item["exclude_globs"]),
                cssOrigin = if (str(item["css_origin"]).equals("user", ignoreCase = true)) "user" else "author",
                persistAcrossSessions = item["persist_across_sessions"] != false,
            )
        }

        // Background
        val bgMap = root["background"] as? Map<*, *>
        val background = if (bgMap != null) {
            val sw = cleanRelPath(str(bgMap["service_worker"]))
            val scripts = strList(bgMap["scripts"]).mapNotNull(::cleanRelPath)
            val page = cleanRelPath(str(bgMap["page"]))
            val isModule = str(bgMap["type"]).equals("module", ignoreCase = true)
            val persistent = (bgMap["persistent"] as? Boolean) ?: (mv == 2)
            if (sw != null || scripts.isNotEmpty() || page != null) {
                Background(serviceWorker = sw, scripts = scripts, page = page, isModule = isModule, persistent = persistent)
            } else null
        } else null

        // A referenced background file that is not in the package can never
        // run: reject at preview instead of installing a zombie extension
        // that looks running but has no background. (Chrome rejects too.)
        if (bgMap != null) {
            val referenced = listOfNotNull(
                str(bgMap["service_worker"])?.takeIf(String::isNotBlank),
                str(bgMap["page"])?.takeIf(String::isNotBlank),
            ) + strList(bgMap["scripts"]).filter(String::isNotBlank)
            val missing = referenced.filter { rel ->
                val clean = cleanRelPath(rel)
                clean == null || !File(pkgDir, clean).isFile
            }
            if (missing.isNotEmpty()) {
                return ParseResult.Rejected(
                    name,
                    missing.map { "Manifest references missing background file: $it" },
                )
            }
        }

        // Action / browser_action / page_action
        val actMap = (root["action"] ?: root["browser_action"] ?: root["page_action"]) as? Map<*, *>
        val action = if (actMap != null) {
            Action(
                defaultPopup = cleanRelPath(str(actMap["default_popup"])),
                defaultTitle = loc(str(actMap["default_title"])).ifBlank { name },
                defaultIcon = pickBestIcon(actMap["default_icon"]),
            )
        } else null

        val optionsPage = cleanRelPath(
            str(root["options_page"]) ?: str((root["options_ui"] as? Map<*, *>)?.get("page")),
        )
        val iconPath = pickBestIcon(root["icons"]) ?: action?.defaultIcon

        // Web accessible resources (MV2 string[] vs MV3 object[])
        val webAccessible = ArrayList<WebAccessibleEntry>()
        val rawWar = root["web_accessible_resources"] as? List<*>
        if (rawWar != null) {
            val mv2Strings = rawWar.mapNotNull { it as? String }.mapNotNull(::cleanRelPath)
            if (mv2Strings.isNotEmpty()) {
                webAccessible += WebAccessibleEntry(resources = mv2Strings, matches = listOf("<all_urls>"))
            }
            for (obj in rawWar.mapNotNull { it as? Map<*, *> }) {
                val res = strList(obj["resources"]).mapNotNull(::cleanRelPath)
                // No matches + extension_ids is an extension-only entry: do NOT widen to <all_urls>.
                val m = strList(obj["matches"])
                val extIds = strList(obj["extension_ids"])
                if (res.isNotEmpty()) {
                    webAccessible += WebAccessibleEntry(resources = res, matches = m, extensionIds = extIds)
                }
            }
        }

        // Static DNR rulesets (block/allow/allowAllRequests/redirect/upgradeScheme/
        // modifyHeaders all evaluate in WebExtDnr; nothing here gates install)
        val dnrRulesets = ArrayList<DnrRuleset>()
        val dnrMap = root["declarative_net_request"] as? Map<*, *>
        for (rs in listOfMaps(dnrMap?.get("rule_resources"))) {
            val id = str(rs["id"]) ?: continue
            val path = cleanRelPath(str(rs["path"])) ?: continue
            val enabled = rs["enabled"] != false
            dnrRulesets += DnrRuleset(id = id, enabled = enabled, path = path)
        }

        // Commands: name -> description (suggested keys are a keyboard surface we don't have)
        val commands = LinkedHashMap<String, String>()
        for ((k, v) in (root["commands"] as? Map<*, *>).orEmpty()) {
            val cmdName = k as? String ?: continue
            commands[cmdName] = loc(str((v as? Map<*, *>)?.get("description")))
        }

        val sidePanelPath = cleanRelPath(
            str((root["side_panel"] as? Map<*, *>)?.get("default_path"))
                ?: str((root["sidebar_action"] as? Map<*, *>)?.get("default_panel")),
        )
        val devtoolsPage = cleanRelPath(str(root["devtools_page"]))
        val chromeUrlOverrides = LinkedHashMap<String, String>()
        for ((k, v) in (root["chrome_url_overrides"] as? Map<*, *>).orEmpty()) {
            val kind = k as? String ?: continue
            val page = cleanRelPath(str(v)) ?: continue
            chromeUrlOverrides[kind] = page
        }
        val omniboxKeyword = str((root["omnibox"] as? Map<*, *>)?.get("keyword"))?.takeIf(String::isNotBlank)
        val sandboxPages = strList((root["sandbox"] as? Map<*, *>)?.get("pages")).mapNotNull(::cleanRelPath)
        val extConnectable = root["externally_connectable"] as? Map<*, *>
        val identityId = run {
            val bss = root["browser_specific_settings"] as? Map<*, *>
            val apps = root["applications"] as? Map<*, *>
            val geckoId = str((bss?.get("gecko") as? Map<*, *>)?.get("id"))
                ?: str((apps?.get("gecko") as? Map<*, *>)?.get("id"))
            geckoId?.takeIf(String::isNotBlank)?.let { "gecko:$it" }
                ?: str(root["key"])?.takeIf(String::isNotBlank)?.let { key ->
                    runCatching {
                        val pub = java.util.Base64.getDecoder().decode(key)
                        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pub)
                        val id = buildString {
                            for (i in 0 until 16) {
                                val b = digest[i].toInt() and 0xFF
                                append('a' + (b shr 4))
                                append('a' + (b and 0x0F))
                            }
                        }
                        "chrome:$id"
                    }.getOrNull()
                }
        }

        val manifest = Manifest(
            manifestVersion = mv,
            name = name,
            version = version,
            description = description,
            defaultLocale = defaultLocale,
            permissions = permissions,
            hostPermissions = hostPerms.toList(),
            contentScripts = contentScripts,
            background = background,
            action = action,
            optionsPage = optionsPage,
            iconPath = iconPath,
            webAccessible = webAccessible,
            dnrRulesets = dnrRulesets,
            locales = locales,
            storeId = storeId,
            identityId = identityId,
            optionalPermissions = optionalPermissions,
            optionalHostPermissions = optionalHostPerms.toList(),
            commands = commands,
            sidePanelPath = sidePanelPath,
            devtoolsPage = devtoolsPage,
            chromeUrlOverrides = chromeUrlOverrides,
            omniboxKeyword = omniboxKeyword,
            sandboxPages = sandboxPages,
            externallyConnectableMatches = strList(extConnectable?.get("matches")),
            externallyConnectableIds = strList(extConnectable?.get("ids")),
        )
        val compat = ExtCompat.checkPackage(pkgDir, manifest, warnings)
        return ParseResult.Accepted(manifest = manifest, warnings = warnings, compat = compat)
    }

    /**
     * Check whether [relPath] is exposed under [entries] to the caller at [originOrUrl]:
     * a web page (MV3 `matches` / MV2 string list) or another extension (MV3
     * `extension_ids`, caller identified by its virtual/`chrome-extension://` origin).
     * An entry grants access when either side matches; an entry with neither grants nothing.
     */
    fun isWebAccessible(relPath: String, originOrUrl: String?, entries: List<WebAccessibleEntry>): Boolean {
        val clean = cleanRelPath(relPath) ?: return false
        val callerExtId = callerExtensionId(originOrUrl)
        for (e in entries) {
            val resMatch = e.resources.any { pat ->
                val p = cleanRelPath(pat) ?: pat.trimStart('/')
                if ('*' in p) globMatches(p, clean) else p == clean
            }
            if (!resMatch) continue
            if (e.matches.any { it == "<all_urls>" }) return true
            if (!originOrUrl.isNullOrBlank() && e.matches.any { ExtMeta.matchPattern(it, originOrUrl) }) {
                return true
            }
            if (callerExtId != null && e.extensionIds.any { it == "*" || it.equals(callerExtId, ignoreCase = true) }) {
                return true
            }
        }
        return false
    }

    /** Extension id behind a caller origin: `https://<id>.ext.osiris.invalid` or `chrome-extension://<id>`. */
    private fun callerExtensionId(originOrUrl: String?): String? {
        if (originOrUrl.isNullOrBlank()) return null
        val uri = runCatching { java.net.URI(originOrUrl.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.US)?.takeIf(String::isNotEmpty) ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)
        return when {
            host.endsWith(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX) ->
                host.removeSuffix(ExtMeta.EXT_VIRTUAL_HOST_SUFFIX).takeIf(String::isNotEmpty)
            scheme == "chrome-extension" || scheme == "moz-extension" -> host
            else -> null
        }
    }

    fun toManifestJson(m: Manifest): JSONObject = JSONObject().apply {
        put("manifestVersion", m.manifestVersion)
        put("name", m.name)
        put("version", m.version)
        put("description", m.description)
        if (m.defaultLocale != null) put("defaultLocale", m.defaultLocale)
        if (m.storeId != null) put("storeId", m.storeId)
        if (m.identityId != null) put("identityId", m.identityId)
        put("permissions", JSONArray(m.permissions))
        put("hostPermissions", JSONArray(m.hostPermissions))
        put("matches", JSONArray(m.contentScripts.flatMap { it.matches }.distinct()))
        put("contentScripts", JSONArray().apply {
            for (cs in m.contentScripts) {
                put(JSONObject().apply {
                    put("matches", JSONArray(cs.matches))
                    put("excludeMatches", JSONArray(cs.excludeMatches))
                    put("js", JSONArray(cs.js))
                    put("css", JSONArray(cs.css))
                    put("runAt", cs.runAt)
                    put("allFrames", cs.allFrames)
                    put("world", cs.world)
                    put("matchAboutBlank", cs.matchAboutBlank)
                    put("matchOriginAsFallback", cs.matchOriginAsFallback)
                    put("includeGlobs", JSONArray(cs.includeGlobs))
                    put("excludeGlobs", JSONArray(cs.excludeGlobs))
                    put("cssOrigin", cs.cssOrigin)
                    put("persistAcrossSessions", cs.persistAcrossSessions)
                })
            }
        })
        m.background?.let { bg ->
            put("background", JSONObject().apply {
                if (bg.serviceWorker != null) put("serviceWorker", bg.serviceWorker)
                put("scripts", JSONArray(bg.scripts))
                if (bg.page != null) put("page", bg.page)
                put("isModule", bg.isModule)
                put("persistent", bg.persistent)
            })
        }
        m.action?.let { a ->
            put("action", JSONObject().apply {
                if (a.defaultPopup != null) put("defaultPopup", a.defaultPopup)
                put("defaultTitle", a.defaultTitle)
                if (a.defaultIcon != null) put("defaultIcon", a.defaultIcon)
            })
        }
        if (m.optionsPage != null) put("optionsPage", m.optionsPage)
        if (m.iconPath != null) put("iconPath", m.iconPath)
        put("webAccessible", JSONArray().apply {
            for (wa in m.webAccessible) {
                put(JSONObject().apply {
                    put("resources", JSONArray(wa.resources))
                    put("matches", JSONArray(wa.matches))
                    put("extensionIds", JSONArray(wa.extensionIds))
                })
            }
        })
        put("dnrRulesets", JSONArray().apply {
            for (rs in m.dnrRulesets) {
                put(JSONObject().apply {
                    put("id", rs.id)
                    put("enabled", rs.enabled)
                    put("path", rs.path)
                })
            }
        })
        put("locales", JSONObject().apply {
            for ((k, v) in m.locales) put(k, v)
        })
        put("optionalPermissions", JSONArray(m.optionalPermissions))
        put("optionalHostPermissions", JSONArray(m.optionalHostPermissions))
        put("commands", JSONObject().apply {
            for ((k, v) in m.commands) put(k, v)
        })
        if (m.sidePanelPath != null) put("sidePanelPath", m.sidePanelPath)
        if (m.devtoolsPage != null) put("devtoolsPage", m.devtoolsPage)
        put("chromeUrlOverrides", JSONObject().apply {
            for ((k, v) in m.chromeUrlOverrides) put(k, v)
        })
        if (m.omniboxKeyword != null) put("omniboxKeyword", m.omniboxKeyword)
        put("sandboxPages", JSONArray(m.sandboxPages))
        put("externallyConnectableMatches", JSONArray(m.externallyConnectableMatches))
        put("externallyConnectableIds", JSONArray(m.externallyConnectableIds))
    }

    fun fromManifestJson(j: JSONObject): Manifest? {
        val mv = j.optInt("manifestVersion", 0)
        if (mv != 2 && mv != 3) return null
        fun sList(a: JSONArray?): List<String> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) }

        val csArr = j.optJSONArray("contentScripts")
        val contentScripts = if (csArr == null) emptyList() else (0 until csArr.length()).mapNotNull { i ->
            val o = csArr.optJSONObject(i) ?: return@mapNotNull null
            ContentScript(
                matches = sList(o.optJSONArray("matches")),
                excludeMatches = sList(o.optJSONArray("excludeMatches")),
                js = sList(o.optJSONArray("js")),
                css = sList(o.optJSONArray("css")),
                runAt = o.optString("runAt", "document_idle"),
                allFrames = o.optBoolean("allFrames", false),
                world = o.optString("world", "ISOLATED"),
                matchAboutBlank = o.optBoolean("matchAboutBlank", false),
                matchOriginAsFallback = o.optBoolean("matchOriginAsFallback", false),
                includeGlobs = sList(o.optJSONArray("includeGlobs")),
                excludeGlobs = sList(o.optJSONArray("excludeGlobs")),
                cssOrigin = if (o.optString("cssOrigin", "author").equals("user", ignoreCase = true)) "user" else "author",
                persistAcrossSessions = o.optBoolean("persistAcrossSessions", true),
            )
        }
        val bgObj = j.optJSONObject("background")
        val background = bgObj?.let {
            Background(
                serviceWorker = it.optString("serviceWorker").takeIf(String::isNotEmpty),
                scripts = sList(it.optJSONArray("scripts")),
                page = it.optString("page").takeIf(String::isNotEmpty),
                isModule = it.optBoolean("isModule", false),
                persistent = it.optBoolean("persistent", mv == 2),
            )
        }
        val actObj = j.optJSONObject("action")
        val action = actObj?.let {
            Action(
                defaultPopup = it.optString("defaultPopup").takeIf(String::isNotEmpty),
                defaultTitle = it.optString("defaultTitle", ""),
                defaultIcon = it.optString("defaultIcon").takeIf(String::isNotEmpty),
            )
        }
        val waArr = j.optJSONArray("webAccessible")
        val webAccessible = if (waArr == null) emptyList() else (0 until waArr.length()).mapNotNull { i ->
            val o = waArr.optJSONObject(i) ?: return@mapNotNull null
            WebAccessibleEntry(
                resources = sList(o.optJSONArray("resources")),
                matches = sList(o.optJSONArray("matches")),
                extensionIds = sList(o.optJSONArray("extensionIds")),
            )
        }
        val dnrArr = j.optJSONArray("dnrRulesets")
        val dnrRulesets = if (dnrArr == null) emptyList() else (0 until dnrArr.length()).mapNotNull { i ->
            val o = dnrArr.optJSONObject(i) ?: return@mapNotNull null
            DnrRuleset(
                id = o.optString("id"),
                enabled = o.optBoolean("enabled", true),
                path = o.optString("path"),
            )
        }
        fun sMap(o: JSONObject?): Map<String, String> {
            if (o == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = o.optString(k, "")
            }
            return out
        }
        val locales = sMap(j.optJSONObject("locales"))
        return Manifest(
            manifestVersion = mv,
            name = j.optString("name", "Extension"),
            version = j.optString("version", ""),
            description = j.optString("description", ""),
            defaultLocale = j.optString("defaultLocale").takeIf(String::isNotEmpty),
            permissions = sList(j.optJSONArray("permissions")),
            hostPermissions = sList(j.optJSONArray("hostPermissions")),
            contentScripts = contentScripts,
            background = background,
            action = action,
            optionsPage = j.optString("optionsPage").takeIf(String::isNotEmpty),
            iconPath = j.optString("iconPath").takeIf(String::isNotEmpty),
            webAccessible = webAccessible,
            dnrRulesets = dnrRulesets,
            locales = locales,
            storeId = j.optString("storeId").takeIf(String::isNotEmpty),
            identityId = j.optString("identityId").takeIf(String::isNotEmpty),
            optionalPermissions = sList(j.optJSONArray("optionalPermissions")),
            optionalHostPermissions = sList(j.optJSONArray("optionalHostPermissions")),
            commands = sMap(j.optJSONObject("commands")),
            sidePanelPath = j.optString("sidePanelPath").takeIf(String::isNotEmpty),
            devtoolsPage = j.optString("devtoolsPage").takeIf(String::isNotEmpty),
            chromeUrlOverrides = sMap(j.optJSONObject("chromeUrlOverrides")),
            omniboxKeyword = j.optString("omniboxKeyword").takeIf(String::isNotEmpty),
            sandboxPages = sList(j.optJSONArray("sandboxPages")),
            externallyConnectableMatches = sList(j.optJSONArray("externallyConnectableMatches")),
            externallyConnectableIds = sList(j.optJSONArray("externallyConnectableIds")),
        )
    }

    private fun loadLocaleMessages(pkgDir: File, defaultLocale: String?): Map<String, String> {
        if (defaultLocale.isNullOrBlank()) return emptyMap()
        val safeLoc = defaultLocale.replace(Regex("[^A-Za-z0-9_-]"), "")
        val f = File(pkgDir, "_locales/$safeLoc/messages.json")
        if (!f.isFile) return emptyMap()
        val parsed = runCatching { MiniJson.parse(stripBom(f.readText(Charsets.UTF_8))) as? Map<*, *> }.getOrNull()
            ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in parsed) {
            val key = k as? String ?: continue
            val entry = v as? Map<*, *> ?: continue
            val msg = entry["message"] as? String ?: continue
            // Placeholders ride along as `message\u0001{"name":"$1",…}` (name -> content)
            // so the shim's i18n.getMessage can substitute $name$; no placeholders = plain.
            val placeholders = entry["placeholders"] as? Map<*, *>
            val phJson = if (placeholders.isNullOrEmpty()) null else {
                val parts = placeholders.entries.mapNotNull { (pk, pv) ->
                    val phName = pk as? String ?: return@mapNotNull null
                    val content = (pv as? Map<*, *>)?.get("content") as? String ?: return@mapNotNull null
                    ExtMeta.jsonQuote(phName) + ":" + ExtMeta.jsonQuote(content)
                }
                if (parts.isEmpty()) null else parts.joinToString(",", "{", "}")
            }
            out[key] = if (phJson == null) msg else msg + "\u0001" + phJson
        }
        return out
    }

    private fun resolveMsg(raw: String, locales: Map<String, String>): String {
        if (!raw.contains("__MSG_") || locales.isEmpty()) return raw
        return Regex("__MSG_([A-Za-z0-9_@-]+)__").replace(raw) { m ->
            val key = m.groupValues[1]
            val hit = locales[key]
                ?: locales.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            // Strip the placeholders encoding: manifest name/description take the plain message.
            hit?.substringBefore('\u0001') ?: m.value
        }
    }

    private fun pickBestIcon(raw: Any?): String? = when (raw) {
        is String -> cleanRelPath(raw)
        is Map<*, *> -> raw.entries
            .mapNotNull { (k, v) ->
                val p = cleanRelPath(v as? String) ?: return@mapNotNull null
                val sz = k.toString().toIntOrNull() ?: 0
                sz to p
            }
            .maxByOrNull { it.first }?.second
        else -> null
    }

    private fun cleanRelPath(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val p = raw.trim().replace('\\', '/').trimStart('/')
        if (p.isEmpty() || '\u0000' in p || p.any { it == '"' || it == '\'' || it == '<' || it == '>' || it == '&' } || p.split('/').any { it == ".." }) return null
        return p
    }

    private fun isHostPattern(p: String): Boolean =
        p == "<all_urls>" || "://" in p

    private fun globMatches(pattern: String, value: String): Boolean {
        val rx = "^" + pattern.split('*').joinToString(".*") { Regex.escape(it) } + "$"
        return Regex(rx).matches(value)
    }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s

    private fun str(v: Any?): String? = v as? String

    private fun strList(v: Any?): List<String> =
        (v as? List<*>)?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()

    private fun listOfMaps(v: Any?): List<Map<*, *>> =
        (v as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()

    /** Minimal RFC 8259 JSON parser (pure Kotlin) so manifest parsing runs in JVM unit tests without org.json stubs. */
    internal object MiniJson {
        fun parse(src: String): Any? {
            val p = Parser(src)
            val v = p.value()
            p.skipWs()
            if (p.pos != src.length) throw IllegalArgumentException("Trailing JSON content at ${p.pos}")
            return v
        }

        private class Parser(private val s: String) {
            var pos = 0

            fun skipWs() {
                while (pos < s.length && s[pos] <= ' ') pos++
            }

            fun value(): Any? {
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
                return when (s[pos]) {
                    '{' -> obj()
                    '[' -> arr()
                    '"' -> str()
                    't' -> literal("true", true)
                    'f' -> literal("false", false)
                    'n' -> literal("null", null)
                    else -> number()
                }
            }

            private fun obj(): Map<String, Any?> {
                pos++ // '{'
                val m = LinkedHashMap<String, Any?>()
                skipWs()
                if (pos < s.length && s[pos] == '}') { pos++; return m }
                while (true) {
                    skipWs()
                    val k = str()
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                    pos++
                    m[k] = value()
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated object")
                    when (s[pos++]) {
                        '}' -> return m
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}")
                    }
                }
            }

            private fun arr(): List<Any?> {
                pos++ // '['
                val l = ArrayList<Any?>()
                skipWs()
                if (pos < s.length && s[pos] == ']') { pos++; return l }
                while (true) {
                    l += value()
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated array")
                    when (s[pos++]) {
                        ']' -> return l
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or ']' at ${pos - 1}")
                    }
                }
            }

            private fun str(): String {
                if (pos >= s.length || s[pos] != '"') throw IllegalArgumentException("Expected '\"' at $pos")
                pos++
                val sb = StringBuilder()
                while (pos < s.length) {
                    val c = s[pos++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Invalid \\u escape")
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape \\$e")
                        }
                    } else {
                        sb.append(c)
                    }
                }
                throw IllegalArgumentException("Unterminated string")
            }

            private fun literal(word: String, res: Any?): Any? {
                if (!s.startsWith(word, pos)) throw IllegalArgumentException("Expected $word at $pos")
                pos += word.length
                return res
            }

            private fun number(): Number {
                val start = pos
                if (pos < s.length && s[pos] == '-') pos++
                while (pos < s.length && s[pos] in '0'..'9') pos++
                var isFloat = false
                if (pos < s.length && s[pos] == '.') {
                    isFloat = true; pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    isFloat = true; pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                val txt = s.substring(start, pos)
                return if (isFloat) txt.toDouble() else txt.toLong()
            }
        }
    }
}
