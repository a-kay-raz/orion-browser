package app.ember.browser.ui

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.LinearLayout
import app.ember.browser.R
import app.ember.browser.Tab
import app.ember.browser.ext.ExtCompat
import app.ember.browser.ext.ExtMeta
import app.ember.browser.ext.Extensions
import app.ember.browser.ext.WebExtPkg

/** Shared One UI bottom sheets for managing, toggling, and preview-installing extensions. */
object ExtUi {

    private const val MAX_IMPORT_BYTES = 8 * 1024 * 1024

    fun openManagerSheet(
        act: Activity,
        tabs: List<Tab>,
        onImportClick: () -> Unit,
        onOpenStore: (siteHost: String?) -> Unit,
        onChanged: (reloadExtId: String?) -> Unit,
        siteHost: String? = null,
    ) {
        val list = Extensions.list()
        val sub = if (list.isEmpty()) "Experimental · browse 6 sources or import" else "Experimental · ${list.count { it.row.enabled }} of ${list.size} active"
        val s = Sheet(act, "Extensions", sub)
        s.option("Open Extension Store", "Six sources · scripts, styles & add-ons", R.drawable.ic_globe) {
            onOpenStore(siteHost)
        }
        s.option("Import from device", "Pick a local .user.js or .user.css file", R.drawable.ic_plus) { onImportClick() }
        for (ext in list) {
            val rules = when {
                "*://*/*" in ext.matches || "<all_urls>" in ext.matches -> "All sites"
                ext.matches.isNotEmpty() -> "${ext.matches.size} site rule${if (ext.matches.size == 1) "" else "s"}"
                else -> "${ext.includes.size} rule${if (ext.includes.size == 1) "" else "s"}"
            }
            val ver = ext.row.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
            val inc = if (ext.row.incognito) " · Incognito" else ""
            val st = if (ext.row.enabled) "On" else "Off"
            s.option(ext.row.name, "$ver$rules · $st$inc", R.drawable.ic_extensions, selected = ext.row.enabled) {
                openDetailSheet(act, ext, tabs, onChanged)
            }
        }
        s.show()
    }

    fun openDetailSheet(
        act: Activity,
        ext: Extensions.LoadedExt,
        tabs: List<Tab>,
        onChanged: (reloadExtId: String?) -> Unit,
    ) {
        val live = Extensions.list().firstOrNull { it.row.id == ext.row.id } ?: ext
        val desc = live.row.description.ifBlank { (live.matches + live.includes).take(3).joinToString(", ") }
        val s = Sheet(act, live.row.name, desc)
        var enabled = live.row.enabled
        var incog = live.row.incognito
        s.check("Enabled", enabled) { on ->
            enabled = on
            Extensions.setEnabled(live.row.id, on)
            onChanged(live.row.id)
        }
        s.check("Allow in Incognito", incog) { on ->
            incog = on
            Extensions.setIncognito(live.row.id, on)
            onChanged(live.row.id)
        }
        if (live.kind == "webext") {
            val (missing, errs) = Extensions.runtimeReport(live.row.id)
            when {
                missing.isNotEmpty() || errs.isNotEmpty() -> {
                    val lines = buildList {
                        if (missing.isNotEmpty()) add("Missing APIs called: ${missing.take(6).joinToString(", ")}" + if (missing.size > 6) " +${missing.size - 6}" else "")
                        if (errs.isNotEmpty()) add("Runtime errors:\n• ${errs.take(3).joinToString("\n• ")}")
                    }
                    addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF59E0B.toInt()), lines.joinToString("\n"))
                }
                else -> addInfoRow(act, s, R.drawable.ic_check, compatColor(s, 0xFF2FBF71.toInt()),
                    "Experimental WebExtension · no missing APIs or errors seen yet")
            }
        }
        if (live.warnings.isNotEmpty()) {
            addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF5862D.toInt()), live.warnings.joinToString("\n"))
        }
        s.option("Remove", "Deletes script and saved extension storage", R.drawable.ic_trash) {
            Sheet(act, "Remove ${live.row.name}?", "This removes the script and its stored data.")
                .buttons("Cancel", "Remove") {
                    Extensions.uninstall(live.row.id)
                    onChanged(live.row.id)
                }.show()
        }
        s.show()
    }

    fun openTabSheet(
        act: Activity,
        tab: Tab?,
        tabs: List<Tab>,
        onImportClick: () -> Unit,
        onOpenStore: (siteHost: String?) -> Unit,
        onChanged: (reloadExtId: String?) -> Unit,
        onOpenPopup: ((Extensions.LoadedExt) -> Unit)? = null,
    ) {
        val url = tab?.url ?: ""
        val cmds = if (tab != null) Extensions.menuCommands(tab.id) else emptyList()
        val popupExts = if (onOpenPopup != null) {
            Extensions.list().filter { ext ->
                ext.row.enabled && ext.kind == "webext" &&
                    (tab == null || !tab.incognito || ext.row.incognito) &&
                    (!ext.webExt?.action?.defaultPopup.isNullOrBlank() || !ext.webExt?.optionsPage.isNullOrBlank())
            }
        } else emptyList()
        val matching = if (tab != null && url.startsWith("http")) {
            Extensions.list().filter { ext ->
                (!tab.incognito || ext.row.incognito) &&
                    ExtMeta.matchesUrl(url, ext.matches, ext.includes, ext.excludes, ext.excludeMatches)
            }
        } else emptyList()

        val siteHost = tab?.takeIf { url.startsWith("http") }?.host?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotBlank() }
        val titleHost = siteHost ?: "this page"
        val sub = when {
            popupExts.isNotEmpty() -> "Experimental · ${popupExts.size} popup(s) · ${matching.count { it.row.enabled }} active"
            cmds.isNotEmpty() -> "Experimental · ${cmds.size} page command(s)"
            matching.isNotEmpty() -> "Experimental · ${matching.count { it.row.enabled }} active on $titleHost"
            else -> "Experimental · no scripts match $titleHost"
        }
        val s = Sheet(act, "Extensions", sub)
        for (ext in popupExts) {
            val badge = Extensions.actionBadge(ext.row.id).takeIf(String::isNotBlank)?.let { " [$it]" } ?: ""
            val title = Extensions.actionTitle(ext.row.id, ext.webExt?.action?.defaultTitle ?: ext.row.name)
            val subText = if (!ext.webExt?.action?.defaultPopup.isNullOrBlank()) "Open extension popup" else "Open extension options"
            s.option("$title$badge", subText, R.drawable.ic_extensions) {
                onOpenPopup?.invoke(ext)
            }
        }
        for (cmd in cmds) {
            s.option(cmd.label, cmd.extName, R.drawable.ic_extensions) {
                Extensions.invokeMenuCommand(cmd)
            }
        }
        for (ext in matching) {
            s.check(ext.row.name, ext.row.enabled) { on ->
                Extensions.setEnabled(ext.row.id, on)
                onChanged(ext.row.id)
            }
        }
        s.option(
            if (siteHost != null) "Find scripts for $siteHost" else "Open Extension Store",
            "All 6 stores in one page",
            R.drawable.ic_globe,
        ) {
            onOpenStore(siteHost)
        }
        val total = Extensions.list().size
        s.option("Manage installed", if (total == 0) "Import file or view installed" else "$total installed", R.drawable.ic_settings) {
            openManagerSheet(act, tabs, onImportClick, onOpenStore, onChanged, siteHost)
        }
        s.show()
    }

    fun openInstallPreview(
        act: Activity,
        preview: Extensions.InstallPreview,
        onCommit: (incognito: Boolean) -> Unit,
    ) {
        val m = preview.meta
        val ver = m.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
        val targets = (m.matches + m.includes).take(3).joinToString(", ")
        val title = if (preview.existingId != null) "Update ${m.name}" else "Install ${m.name}"
        val s = Sheet(act, title, "$ver${m.kind} · Runs on: $targets")

        if (m.description.isNotBlank()) {
            addInfoRow(act, s, R.drawable.ic_info, s.col.soft, m.description)
        }
        preview.compat?.let { addCompatRow(act, s, it) }
        val caps = describeCapabilities(m)
        if (caps.isNotEmpty()) {
            addInfoRow(act, s, R.drawable.ic_shield, s.col.accent, "Capabilities:\n" + caps.joinToString(" · "))
        }
        if (preview.requires.isNotEmpty() || preview.resources.isNotEmpty()) {
            addInfoRow(act, s, R.drawable.ic_lock, compatColor(s, 0xFF34B35B.toInt()),
                "Pinned ${preview.requires.size} library + ${preview.resources.size} resource hash(es)")
        }
        val extraWarnings = preview.warnings.filterNot { preview.compat?.notes?.contains(it) == true }
        if (extraWarnings.isNotEmpty()) {
            addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF5862D.toInt()), extraWarnings.joinToString("\n"))
        }

        var allowIncognito = preview.existingId?.let { id -> Extensions.list().firstOrNull { it.row.id == id }?.row?.incognito } ?: false
        s.check("Allow in Incognito", allowIncognito) { allowIncognito = it }
        s.buttons("Cancel", if (preview.existingId != null) "Update" else "Install") {
            onCommit(allowIncognito)
        }
        s.show()
    }

    fun openConnectConfirmSheet(
        act: Activity,
        extName: String,
        targetHost: String,
        pageHost: String?,
        onResult: (Boolean) -> Unit,
    ) {
        if (act.isFinishing || act.isDestroyed) {
            onResult(false)
            return
        }
        var answered = false
        val finish: (Boolean) -> Unit = { allow ->
            if (!answered) {
                answered = true
                onResult(allow)
            }
        }
        val sub = if (!pageHost.isNullOrBlank()) "$extName (on $pageHost)" else extName
        val s = Sheet(act, "Allow connection?", sub)
        addInfoRow(act, s, R.drawable.ic_shield, s.col.accent,
            "This extension omitted @connect and wants to request data from:\n$targetHost")
        s.buttons("Deny", "Allow host") { finish(true) }
        s.onClose { finish(false) }
        s.show()
    }

    fun showErrorSheet(act: Activity, title: String, message: String) {
        if (act.isFinishing || act.isDestroyed) return
        val s = Sheet(act, title, null)
        addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFE5534B.toInt()), message)
        s.buttons(null, "Got it") {}
        s.show()
    }

    private fun compatColor(s: Sheet, argb: Int): Int {
        if (s.col.dark) return argb
        val f = 0.66f
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(argb) * f).toInt(),
            (android.graphics.Color.green(argb) * f).toInt(),
            (android.graphics.Color.blue(argb) * f).toInt(),
        )
    }

    private fun addCompatRow(act: Activity, s: Sheet, report: ExtCompat.Report) {
        val (icon, rawTint) = when (report.verdict) {
            ExtCompat.Verdict.WORKS -> R.drawable.ic_check to 0xFF2FBF71.toInt()
            ExtCompat.Verdict.PARTIAL -> R.drawable.ic_alert to 0xFFF59E0B.toInt()
            ExtCompat.Verdict.BLOCKED -> R.drawable.ic_alert to 0xFFE5534B.toInt()
        }
        val lines = buildList {
            add("Compatibility: ${report.verdict.label} — ${report.summary}")
            if (report.missingApis.isNotEmpty()) {
                val sample = report.missingApis.take(6).joinToString(", ")
                val more = if (report.missingApis.size > 6) " +${report.missingApis.size - 6}" else ""
                add("Missing: $sample$more")
            }
            if (report.partialApis.isNotEmpty()) {
                val sample = report.partialApis.take(6).joinToString(", ")
                val more = if (report.partialApis.size > 6) " +${report.partialApis.size - 6}" else ""
                add("Partial/stubbed: $sample$more")
            }
            report.notes.take(4).forEach { add("• $it") }
        }
        addInfoRow(act, s, icon, compatColor(s, rawTint), lines.joinToString("\n"))
    }

    private fun addInfoRow(act: Activity, s: Sheet, iconRes: Int, iconTint: Int, text: String) {
        val row = LinearLayout(act).apply {
            gravity = Gravity.TOP
            setPadding(act.dp(16f).toInt(), act.dp(8f).toInt(), act.dp(16f).toInt(), act.dp(8f).toInt())
        }
        row.addView(Kit.icon(act, iconRes, iconTint, 18f),
            LinearLayout.LayoutParams(act.dp(20f).toInt(), act.dp(20f).toInt()).apply { topMargin = act.dp(2f).toInt(); marginEnd = act.dp(12f).toInt() })
        row.addView(Kit.text(act, text, 13f, s.col.soft, lines = 12), LinearLayout.LayoutParams(0, -2, 1f))
        s.add(row)
    }

    private fun describeCapabilities(m: ExtMeta.ParsedMeta): List<String> {
        val out = LinkedHashSet<String>()
        for (g in m.grants) {
            when {
                g.startsWith("GM_getValue") || g.startsWith("GM.getValue") || g.startsWith("GM_setValue") || g.startsWith("GM.setValue") -> out += "Store extension data"
                g.contains("xmlhttpRequest", ignoreCase = true) -> out += "Cross-site requests"
                g == "GM_addStyle" || g == "GM.addStyle" -> out += "Inject CSS styles"
                g.contains("MenuCommand") -> out += "Add page menu actions"
                g.contains("openInTab", ignoreCase = true) -> out += "Open tabs"
                g.contains("Clipboard", ignoreCase = true) -> out += "Write clipboard"
                g.contains("download", ignoreCase = true) -> out += "Download files"
                g.contains("notification", ignoreCase = true) -> out += "Show notifications"
                g == "unsafeWindow" -> out += "Page JS global access"
            }
        }
        if (m.kind == "userstyle") out += "Inject CSS styles"
        return out.toList()
    }

    fun buildImportIntent(): android.content.Intent =
        android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(
                android.content.Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "text/javascript",
                    "application/javascript",
                    "text/css",
                    "text/plain",
                    "application/zip",
                    "application/x-chrome-extension",
                    "application/x-xpinstall",
                    "application/octet-stream",
                ),
            )

    /** Shared read -> prepareInstall -> install preview -> commit flow for local URIs (.user.js/.user.css/.crx/.xpi/.zip). */
    fun importFromUri(
        act: Activity,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        uri: Uri,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
    ) {
        io.execute {
            val picked = runCatching { readPickedBytes(act, uri) }
            picked.onFailure { err ->
                main.post {
                    if (!act.isFinishing && !act.isDestroyed) {
                        onError("Install failed: ${err.message ?: "invalid file"}")
                    }
                }
                return@execute
            }
            val (name, bytes) = picked.getOrThrow()
            val isPkg = WebExtPkg.isPackageName(name) || looksLikeArchive(bytes)
            if (isPkg) {
                val res = runCatching { Extensions.preparePackageInstall(bytes, sourceUrl = null) }
                main.post {
                    if (act.isFinishing || act.isDestroyed) {
                        res.getOrNull()?.let(Extensions::discardPackagePreview)
                        return@post
                    }
                    res.onFailure { onError("Install failed: ${it.message ?: "invalid package"}") }
                        .onSuccess { preview ->
                            openPackagePreview(act, preview, io, main, onError, onInstalled)
                        }
                }
            } else {
                if (bytes.size > MAX_IMPORT_BYTES) {
                    main.post {
                        if (!act.isFinishing && !act.isDestroyed) onError("Install failed: File exceeds ${MAX_IMPORT_BYTES / (1024 * 1024)} MB limit")
                    }
                    return@execute
                }
                val text = bytes.toString(Charsets.UTF_8)
                val isStyle = name.endsWith(".user.css", ignoreCase = true) || name.endsWith(".css", ignoreCase = true)
                val res = runCatching {
                    Extensions.prepareInstall(text, sourceUrl = null, isStyleHint = isStyle).let { prev ->
                        if (prev.meta.name == "Script" && name.isNotBlank()) {
                            val cleaned = name.removeSuffix(".user.js").removeSuffix(".user.css")
                            prev.copy(meta = prev.meta.copy(name = cleaned))
                        } else prev
                    }
                }
                main.post {
                    if (act.isFinishing || act.isDestroyed) return@post
                    res.onFailure { onError("Install failed: ${it.message ?: "invalid script"}") }
                        .onSuccess { preview ->
                            openInstallPreview(act, preview) { allowIncog ->
                                io.execute {
                                    val saved = runCatching { Extensions.commitInstall(preview, incognito = allowIncog) }
                                    main.post {
                                        if (act.isFinishing || act.isDestroyed) return@post
                                        saved.onFailure { onError("Install failed: ${it.message ?: "error"}") }
                                            .onSuccess { ext -> onInstalled(ext) }
                                    }
                                }
                            }
                        }
                }
            }
        }
    }

    fun installPackageFromUrl(
        act: Activity,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        url: String,
        storeId: String? = null,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
    ) {
        io.execute {
            val res = runCatching {
                val bytes = Extensions.fetchPackageBytes(url)
                Extensions.preparePackageInstall(bytes, sourceUrl = url, storeId = storeId)
            }
            main.post {
                if (act.isFinishing || act.isDestroyed) {
                    res.getOrNull()?.let(Extensions::discardPackagePreview)
                    return@post
                }
                res.onFailure { onError("Install failed: ${it.message ?: "invalid package"}") }
                    .onSuccess { preview ->
                        openPackagePreview(act, preview, io, main, onError, onInstalled)
                    }
            }
        }
    }

    private fun openPackagePreview(
        act: Activity,
        preview: Extensions.PackageInstallPreview,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
    ) {
        when (val r = preview.result) {
            is WebExtPkg.ParseResult.Rejected -> {
                Extensions.discardPackagePreview(preview)
                val s = Sheet(act, "Incompatible extension", r.name)
                addInfoRow(
                    act, s, R.drawable.ic_alert, compatColor(s, 0xFFE5534B.toInt()),
                    "This extension cannot run on Android WebView:\n• " + r.reasons.joinToString("\n• "),
                )
                s.buttons(null, "Got it") {}
                s.show()
            }
            is WebExtPkg.ParseResult.Accepted -> {
                val m = r.manifest
                val ver = m.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
                val title = if (preview.existingId != null) "Update ${m.name}" else "Install ${m.name}"
                val s = Sheet(act, title, "${ver}MV${m.manifestVersion} WebExtension · Experimental")
                if (m.description.isNotBlank()) {
                    addInfoRow(act, s, R.drawable.ic_info, s.col.soft, m.description)
                }
                r.compat?.let { addCompatRow(act, s, it) }
                if (m.permissions.isNotEmpty()) {
                    addInfoRow(act, s, R.drawable.ic_shield, s.col.accent, "Permissions:\n" + m.permissions.joinToString(" · "))
                }
                if (m.hostPermissions.isNotEmpty()) {
                    addInfoRow(act, s, R.drawable.ic_globe, s.col.accent, "Site access:\n" + m.hostPermissions.take(4).joinToString(", "))
                }
                if (r.compat == null && r.warnings.isNotEmpty()) {
                    addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF5862D.toInt()), r.warnings.joinToString("\n"))
                }
                var committed = false
                var allowIncognito = preview.existingId?.let { id -> Extensions.list().firstOrNull { it.row.id == id }?.row?.incognito } ?: false
                s.check("Allow in Incognito", allowIncognito) { allowIncognito = it }
                s.buttons("Cancel", if (preview.existingId != null) "Update" else "Install") {
                    committed = true
                    if ((io as? java.util.concurrent.ExecutorService)?.isShutdown != true) runCatching {
                        io.execute {
                            val saved = runCatching { Extensions.commitPackageInstall(preview, incognito = allowIncognito) }
                            main.post {
                                if (act.isFinishing || act.isDestroyed) return@post
                                saved.onFailure { onError("Install failed: ${it.message ?: "error"}") }
                                    .onSuccess { ext -> onInstalled(ext) }
                            }
                        }
                    }
                }
                s.onClose {
                    if (!committed && (io as? java.util.concurrent.ExecutorService)?.isShutdown != true) {
                        runCatching { io.execute { Extensions.discardPackagePreview(preview) } }
                    }
                }
                s.show()
            }
        }
    }

    private fun looksLikeArchive(bytes: ByteArray): Boolean = bytes.size >= 4 && (
        (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) ||
            (bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte() && bytes[2] == '2'.code.toByte() && bytes[3] == '4'.code.toByte())
        )

    private fun readPickedBytes(c: Context, uri: Uri): Pair<String, ByteArray> {
        var displayName = uri.lastPathSegment ?: "extension"
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) displayName = cur.getString(0) ?: displayName
        }
        val maxBytes = WebExtPkg.MAX_ARCHIVE_BYTES
        val bytes = c.contentResolver.openInputStream(uri)?.use { inp ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw SecurityException("File exceeds ${maxBytes / (1024 * 1024)} MB limit")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("Could not open file")
        return displayName to bytes
    }

    fun installFromUrl(
        act: Activity,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        url: String,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
    ) = runPrepareAndInstall(act, io, main, onError, onInstalled) {
        val (text, isStyle) = Extensions.fetchInstallText(url)
        Extensions.prepareInstall(text, sourceUrl = url, isStyleHint = isStyle)
    }

    private fun runPrepareAndInstall(
        act: Activity,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
        loader: () -> Extensions.InstallPreview,
    ) {
        io.execute {
            val res = runCatching(loader)
            main.post {
                if (act.isFinishing || act.isDestroyed) return@post
                res.onFailure { onError("Install failed: ${it.message ?: "invalid script"}") }
                    .onSuccess { preview ->
                        openInstallPreview(act, preview) { allowIncog ->
                            io.execute {
                                val saved = runCatching { Extensions.commitInstall(preview, incognito = allowIncog) }
                                main.post {
                                    if (act.isFinishing || act.isDestroyed) return@post
                                    saved.onFailure { onError("Install failed: ${it.message ?: "error"}") }
                                        .onSuccess { ext -> onInstalled(ext) }
                                }
                            }
                        }
                    }
            }
        }
    }

    /** Read a picked local .user.js/.user.css file off the main thread with strict size limit. */
    fun readPickedScript(c: Context, uri: Uri): Triple<String, String, Boolean> {
        var displayName = uri.lastPathSegment ?: "script.user.js"
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) displayName = cur.getString(0) ?: displayName
        }
        val bytes = c.contentResolver.openInputStream(uri)?.use { inp ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_IMPORT_BYTES) throw SecurityException("File exceeds ${MAX_IMPORT_BYTES / (1024 * 1024)} MB limit")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("Could not open file")
        val text = bytes.toString(Charsets.UTF_8)
        val isStyle = displayName.endsWith(".user.css", ignoreCase = true) || displayName.endsWith(".css", ignoreCase = true)
        return Triple(displayName, text, isStyle)
    }
}
