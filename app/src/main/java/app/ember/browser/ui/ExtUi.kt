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
    private val io = java.util.concurrent.Executors.newCachedThreadPool()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun openManagerSheet(
        act: Activity,
        tabs: List<Tab>,
        onImportClick: () -> Unit,
        onOpenStore: (siteHost: String?) -> Unit,
        onChanged: (reloadExtId: String?) -> Unit,
        siteHost: String? = null,
    ) {
        val list = Extensions.list()
        val sub = if (list.isEmpty()) "Experimental · browse 6 sources or import" else "Experimental · ${list.count { Extensions.running(it) }} of ${list.size} active"
        val s = Sheet(act, "Extensions", sub)
        s.option("Open Extension Store", "Six sources · scripts, styles & add-ons", R.drawable.ic_globe) {
            onOpenStore(siteHost)
        }
        s.option("Import from device", "Pick a .crx, .xpi, .zip, .user.js or .user.css file", R.drawable.ic_plus) { onImportClick() }
        for (ext in list.sortedByDescending { Extensions.config(it.row.id).pinned }) {
            val rules = when {
                "*://*/*" in ext.matches || "<all_urls>" in ext.matches -> "All sites"
                ext.matches.isNotEmpty() -> "${ext.matches.size} site rule${if (ext.matches.size == 1) "" else "s"}"
                else -> "${ext.includes.size} rule${if (ext.includes.size == 1) "" else "s"}"
            }
            val ver = ext.row.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
            val inc = if (ext.row.incognito) " · Incognito" else ""
            val pin = if (Extensions.config(ext.row.id).pinned) " · Pinned" else ""
            val st = when {
                Extensions.running(ext) -> "On"
                ext.row.enabled -> "Paused"
                else -> "Off"
            }
            s.option(ext.row.name, "$ver$rules · $st$inc$pin", R.drawable.ic_extensions, selected = Extensions.running(ext)) {
                openDetailSheet(act, ext, tabs, siteHost, onChanged)
            }
        }
        s.show()
    }

    fun openDetailSheet(
        act: Activity,
        ext: Extensions.LoadedExt,
        tabs: List<Tab>,
        siteHost: String? = null,
        onChanged: (reloadExtId: String?) -> Unit,
    ) {
        val live = Extensions.list().firstOrNull { it.row.id == ext.row.id } ?: ext
        val cfg = Extensions.config(live.row.id)
        val kindLabel = when (live.kind) {
            "webext" -> "WebExtension MV${live.webExt?.manifestVersion ?: 3}"
            "userstyle" -> "UserStyle"
            else -> "Userscript"
        }
        val ver = live.row.version.takeIf { it.isNotEmpty() }?.let { "v$it · " } ?: ""
        val desc = live.row.description.ifBlank { (live.matches + live.includes).take(3).joinToString(", ") }
        val s = Sheet(act, live.row.name, "$ver$kindLabel" + if (desc.isNotBlank()) "\n$desc" else "")
        // Only the site the caller actually came from. Guessing "the first http
        // tab" put the Run-on switch on whatever site happened to be first in
        // the tab list, so flipping it changed a different site than shown.
        val curHost = siteHost?.takeIf { it.isNotBlank() }?.removePrefix("www.")

        s.check("Enabled", live.row.enabled) { on ->
            Extensions.setEnabled(live.row.id, on)
            onChanged(live.row.id)
        }
        s.check("Allow in Incognito", live.row.incognito) { on ->
            Extensions.setIncognito(live.row.id, on)
            onChanged(live.row.id)
        }
        s.check("Pin to toolbar", cfg.pinned) { on ->
            Extensions.saveConfig(live.row.id, Extensions.config(live.row.id).copy(pinned = on))
            onChanged(live.row.id)
        }
        if (!live.row.sourceUrl.isNullOrBlank()) {
            s.check("Auto-update", Extensions.autoUpdateOn(live)) { on ->
                Extensions.saveConfig(live.row.id, Extensions.config(live.row.id).copy(autoUpdate = on))
            }
        }

        // Site access (Chrome-style): all / specific / on click, plus per-site block.
        val accessLabel = when (cfg.siteAccess) {
            "specific" -> "Specific sites (${cfg.siteHosts.size})"
            "click" -> if (live.kind == "webext") "On click only" else "Specific sites (${cfg.siteHosts.size})"
            else -> "All sites it matches"
        }
        s.option("Site access", accessLabel, R.drawable.ic_globe) {
            openSiteAccessSheet(act, live, curHost, onChanged)
        }
        if (curHost != null) {
            s.check("Run on $curHost", curHost !in cfg.deniedHosts && Extensions.siteAllowed(live, curHost)) { on ->
                val c0 = Extensions.config(live.row.id)
                val next = if (on) {
                    c0.copy(
                        // Parent-domain deny covers this host too: lift
                        // every denied entry that matches, or switch lies.
                        deniedHosts = c0.deniedHosts.filterNot { d ->
                            val dd = d.removePrefix("*.")
                            curHost == dd || curHost.endsWith(".$dd")
                        },
                        siteHosts = if (c0.siteAccess == "specific") (c0.siteHosts + curHost).distinct() else c0.siteHosts,
                        siteAccess = if (c0.siteAccess == "click") "specific" else c0.siteAccess,
                    )
                } else c0.copy(deniedHosts = (c0.deniedHosts + curHost).distinct())
                Extensions.saveConfig(live.row.id, next)
                onChanged(live.row.id)
            }
        }

        if (live.kind == "webext") {
            val popup = Extensions.actionPopup(live)
            val options = live.webExt?.optionsPage?.takeIf(String::isNotBlank)
            val sidePanel = live.webExt?.sidePanelPath?.takeIf(String::isNotBlank)
            val badge = Extensions.actionBadge(live.row.id)
            if (Extensions.running(live)) {
                if (popup != null) {
                    s.option("Open popup", if (badge.isNotBlank()) "Badge: $badge" else null, R.drawable.ic_extensions) {
                        Extensions.onWxOpenExtPage?.invoke(live, popup)
                    }
                }
                if (options != null) {
                    s.option("Extension options", "Its own settings page", R.drawable.ic_settings) {
                        Extensions.onWxOpenExtPage?.invoke(live, options)
                    }
                }
                if (sidePanel != null) {
                    s.option("Open side panel", "Its side panel page", R.drawable.ic_extensions) {
                        Extensions.onWxOpenExtPage?.invoke(live, sidePanel)
                    }
                }
            } else if (popup != null || options != null || sidePanel != null) {
                addInfoRow(act, s, R.drawable.ic_info, s.col.soft,
                    if (live.row.enabled) "Extension pages open after Enable extensions is turned on in Settings."
                    else "Extension pages open after this extension is enabled.")
            }
            // Permissions with plain-language meaning; tap toggles revoke/grant.
            val m = live.webExt
            if (m != null && (m.permissions.isNotEmpty() || m.optionalPermissions.isNotEmpty())) {
                addInfoRow(act, s, R.drawable.ic_shield, s.col.accent,
                    "Permissions — tap one to revoke or allow it again. Revoked APIs refuse to run.")
                val effectivePerms = Extensions.effectivePerms(live).first
                val allPerms = (m.permissions + m.optionalPermissions).distinct()
                for (perm in allPerms) {
                    val granted = perm in effectivePerms
                    val revoked = perm in cfg.revokedPerms
                    val optional = perm in m.optionalPermissions && perm !in m.permissions
                    s.option(
                        perm + when {
                            revoked -> " (revoked)"
                            !granted -> " (not granted)"
                            else -> ""
                        },
                        permissionMeaning(perm) + if (optional) " · optional" else "",
                        R.drawable.ic_lock, selected = granted,
                    ) {
                        Extensions.setPermissionAllowed(live, perm, !granted)
                        onChanged(live.row.id)
                        openDetailSheet(act, live, tabs, siteHost = curHost, onChanged = onChanged)
                    }
                }
            }
            if (m != null && (m.hostPermissions.isNotEmpty() || m.optionalHostPermissions.isNotEmpty())) {
                addInfoRow(act, s, R.drawable.ic_globe, s.col.accent,
                    "Site permissions — tap one to revoke or allow it again.")
                val effectiveOrigins = Extensions.effectivePerms(live).second
                for (origin in (m.hostPermissions + m.optionalHostPermissions).distinct()) {
                    val granted = origin in effectiveOrigins
                    val revoked = origin in cfg.revokedOrigins
                    val optional = origin in m.optionalHostPermissions && origin !in m.hostPermissions
                    s.option(
                        origin + when {
                            revoked -> " (revoked)"
                            !granted -> " (not granted)"
                            else -> ""
                        },
                        if (optional) "Optional site permission" else "Site permission",
                        R.drawable.ic_globe, selected = granted,
                    ) {
                        Extensions.setOriginAllowed(live, origin, !granted)
                        onChanged(live.row.id)
                        openDetailSheet(act, live, tabs, siteHost = curHost, onChanged = onChanged)
                    }
                }
            }
            if (m != null && m.commands.isNotEmpty()) {
                addInfoRow(act, s, R.drawable.ic_info, s.col.soft,
                    "Keyboard shortcuts:\n" + m.commands.entries.joinToString("\n") { "• ${it.key}" + if (it.value.isNotBlank()) " — ${it.value}" else "" } +
                        "\n(No hardware keyboard shortcuts on phone; commands still work from the extension.)")
            }
            val (missing, errs) = Extensions.runtimeReport(live.row.id)
            when {
                missing.isNotEmpty() || errs.isNotEmpty() -> {
                    val lines = buildList {
                        if (missing.isNotEmpty()) add("Missing APIs called: ${missing.joinToString(", ")}")
                        if (errs.isNotEmpty()) add("Runtime errors:\n• ${errs.joinToString("\n• ")}")
                    }
                    addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF59E0B.toInt()), lines.joinToString("\n"))
                    s.option("Clear error log", null, R.drawable.ic_trash) {
                        Extensions.clearRuntimeLog(live.row.id)
                        openDetailSheet(act, live, tabs, siteHost = curHost, onChanged = onChanged)
                    }
                }
                else -> addInfoRow(act, s, R.drawable.ic_check, compatColor(s, 0xFF2FBF71.toInt()),
                    "No missing APIs or errors seen yet")
            }
        } else {
            // Userscript / UserStyle configuration.
            val caps = describeCapabilities(live.grants, live.kind)
            val info = buildList {
                if (live.matches.isNotEmpty()) add("Runs on:\n" + live.matches.joinToString("\n") { "• $it" })
                if (live.includes.isNotEmpty()) add("Includes:\n" + live.includes.joinToString("\n") { "• $it" })
                if (live.excludes.isNotEmpty() || live.excludeMatches.isNotEmpty())
                    add("Never on:\n" + (live.excludes + live.excludeMatches).joinToString("\n") { "• $it" })
                if (live.grants.isNotEmpty()) add("Grants: " + live.grants.joinToString(", "))
                if (caps.isNotEmpty()) add("Capabilities: " + caps.joinToString(" · "))
                if (live.connects.isNotEmpty()) add("Connects to: " + live.connects.joinToString(", "))
                add("Run at: ${live.runAt}")
            }
            addInfoRow(act, s, R.drawable.ic_info, s.col.soft, info.joinToString("\n"))
            s.option("Edit code", "Change the script/style source", R.drawable.ic_edit) {
                openEditSheet(act, live, tabs, onChanged)
            }
        }

        if (live.warnings.isNotEmpty()) {
            addInfoRow(act, s, R.drawable.ic_alert, compatColor(s, 0xFFF5862D.toInt()), live.warnings.joinToString("\n"))
        }

        // Storage + dates + source.
        val fmt = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.US)
        val metaLines = buildList {
            add("Storage used: ${formatBytes(Extensions.storageUsageBytes(live.row.id))}")
            add("Installed: ${fmt.format(java.util.Date(live.row.installedAt))}")
            if (live.row.updatedAt > live.row.installedAt) add("Updated: ${fmt.format(java.util.Date(live.row.updatedAt))}")
            live.row.sourceUrl?.takeIf { it.isNotBlank() }?.let { add("Source: $it") }
        }
        addInfoRow(act, s, R.drawable.ic_info, s.col.soft, metaLines.joinToString("\n"))

        s.option("Check for update", "Fetch the latest version from its source", R.drawable.ic_refresh) {
            checkUpdate(act, live, onChanged)
        }
        s.option("Clear data", "Saved storage and settings the extension made", R.drawable.ic_trash) {
            Sheet(act, "Clear data for ${live.row.name}?", "Its saved storage is deleted. The extension and your settings stay.")
                .buttons("Cancel", "Clear") {
                    Extensions.clearExtData(live.row.id)
                    onChanged(live.row.id)
                }.show()
        }
        s.holdButtons(null, "Hold to remove") {
            Extensions.uninstall(live.row.id)
            onChanged(live.row.id)
        }
        s.show()
    }

    private fun openSiteAccessSheet(
        act: Activity,
        live: Extensions.LoadedExt,
        curHost: String?,
        onChanged: (reloadExtId: String?) -> Unit,
    ) {
        val cfg = Extensions.config(live.row.id)
        val s = Sheet(act, "Site access", live.row.name)
        fun pick(mode: String) {
            Extensions.saveConfig(live.row.id, Extensions.config(live.row.id).copy(siteAccess = mode))
            onChanged(live.row.id)
        }
        s.option("All sites it matches", "Runs wherever its rules say", R.drawable.ic_globe,
            selected = cfg.siteAccess == "all") { pick("all") }
        s.option("Specific sites", "Only the sites listed below", R.drawable.ic_lock,
            selected = cfg.siteAccess == "specific" || (cfg.siteAccess == "click" && live.kind != "webext")) { pick("specific") }
        // No popup tap exists for a script/style, so click mode could never
        // grant it a site; official had no such mode for them either.
        if (live.kind == "webext") {
            s.option("On click only", "Never runs by itself; popup still opens", R.drawable.ic_eye_off,
                selected = cfg.siteAccess == "click") { pick("click") }
        }
        if (curHost != null && curHost !in cfg.siteHosts) {
            s.option("Add $curHost", "Allow this site in Specific mode", R.drawable.ic_plus) {
                val c0 = Extensions.config(live.row.id)
                Extensions.saveConfig(live.row.id, c0.copy(
                    siteAccess = "specific",
                    siteHosts = (c0.siteHosts + curHost).distinct(),
                    deniedHosts = c0.deniedHosts - curHost,
                ))
                onChanged(live.row.id)
            }
        }
        for (host in cfg.siteHosts) {
            s.option(host, "Tap to remove from allowed sites", R.drawable.ic_check) {
                val c0 = Extensions.config(live.row.id)
                Extensions.saveConfig(live.row.id, c0.copy(siteHosts = c0.siteHosts - host))
                onChanged(live.row.id)
            }
        }
        for (host in cfg.deniedHosts) {
            s.option("Blocked: $host", "Tap to unblock", R.drawable.ic_shield_off) {
                val c0 = Extensions.config(live.row.id)
                Extensions.saveConfig(live.row.id, c0.copy(deniedHosts = c0.deniedHosts - host))
                onChanged(live.row.id)
            }
        }
        s.show()
    }

    private fun openEditSheet(
        act: Activity,
        live: Extensions.LoadedExt,
        tabs: List<Tab>,
        onChanged: (reloadExtId: String?) -> Unit,
    ) {
        val src = Extensions.scriptSource(live)
        if (src == null) {
            showErrorSheet(act, "Cannot edit", "Source file not found.")
            return
        }
        val s = Sheet(act, "Edit ${live.row.name}", "Saved code replaces the current version")
        val editor = Kit.editText(act, "", src, 13f, s.col.ink, s.col.soft).apply {
            gravity = Gravity.TOP
            isSingleLine = false
            minLines = 10
            maxLines = 18
            typeface = android.graphics.Typeface.MONOSPACE
        }
        s.add(editor, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = act.dp(16f).toInt(); marginEnd = act.dp(16f).toInt()
        })
        s.buttons("Cancel", "Save") {
            val text = editor.text.toString()
            runIo(io) {
                val res = runCatching {
                    val prev = Extensions.prepareInstall(text, sourceUrl = live.row.sourceUrl,
                        isStyleHint = live.kind == "userstyle")
                    val done = Extensions.commitInstall(prev, incognito = live.row.incognito)
                    // An edit is the user's code now: silent auto-update must
                    // not overwrite it on the next start.
                    Extensions.saveConfig(done.row.id,
                        Extensions.config(done.row.id).copy(autoUpdate = false))
                    done
                }
                main.post {
                    if (act.isFinishing || act.isDestroyed) return@post
                    res.onFailure { showErrorSheet(act, "Save failed", it.message ?: "Invalid code") }
                        .onSuccess { onChanged(it.row.id) }
                }
            }
        }
        s.show()
    }

    private fun checkUpdate(
        act: Activity,
        live: Extensions.LoadedExt,
        onChanged: (reloadExtId: String?) -> Unit,
    ) {
        val onError: (String) -> Unit = { showErrorSheet(act, "Update failed", it) }
        val onInstalled: (Extensions.LoadedExt) -> Unit = { onChanged(it.row.id) }
        runIo(io) {
            val result = runCatching { Extensions.checkForUpdate(live) }
                .getOrElse { Extensions.UpdateCheck.Failed(it.message ?: "Update check failed") }
            main.post {
                if (act.isFinishing || act.isDestroyed) {
                    (result as? Extensions.UpdateCheck.PackageAvailable)
                        ?.let { Extensions.discardPackagePreview(it.preview) }
                    return@post
                }
                when (result) {
                    is Extensions.UpdateCheck.UpToDate -> {
                        val s = Sheet(act, "Up to date", live.row.name)
                        addInfoRow(act, s, R.drawable.ic_check, s.col.accent,
                            "v${result.version} is the latest version from its source.")
                        s.buttons(null, "Got it") {}
                        s.show()
                    }
                    is Extensions.UpdateCheck.NoSource ->
                        showErrorSheet(act, "No update source",
                            "This extension was installed from a file, so there is no source to check. Install a newer package over it to update.")
                    is Extensions.UpdateCheck.Failed -> onError(result.message)
                    is Extensions.UpdateCheck.PackageAvailable ->
                        openPackagePreview(act, result.preview, io, main, onError, onInstalled)
                    is Extensions.UpdateCheck.ScriptAvailable ->
                        openInstallPreview(act, result.preview) { allowIncog ->
                            runIo(io) {
                                val saved = runCatching {
                                    Extensions.commitInstall(result.preview, incognito = allowIncog)
                                }
                                main.post {
                                    if (act.isFinishing || act.isDestroyed) return@post
                                    saved.onFailure { onError("Update failed: ${it.message ?: "error"}") }
                                        .onSuccess { ext -> onInstalled(ext) }
                                }
                            }
                        }
                }
            }
        }
    }

    private fun formatBytes(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "${n / 1024} KB"
        else -> String.format(java.util.Locale.US, "%.1f MB", n / (1024.0 * 1024.0))
    }

    private fun permissionMeaning(perm: String): String = when (perm) {
        "tabs" -> "See open tabs and their addresses"
        "activeTab" -> "Access the current tab when tapped"
        "storage" -> "Save its own data"
        "cookies" -> "Read and change cookies"
        "scripting" -> "Run code on pages"
        "declarativeNetRequest", "declarativeNetRequestWithHostAccess" -> "Block or change network requests"
        "declarativeNetRequestFeedback" -> "See which requests it blocked"
        "webRequest" -> "Watch network requests"
        "webRequestBlocking" -> "Block or change network requests"
        "contextMenus" -> "Add long-press menu items"
        "alarms" -> "Run on a timer"
        "notifications" -> "Show notifications"
        "downloads" -> "Download files"
        "history" -> "Read browsing history"
        "bookmarks" -> "Read and change bookmarks"
        "topSites" -> "See most-visited sites"
        "sessions" -> "See recently closed tabs"
        "management" -> "See and manage other extensions"
        "clipboardRead" -> "Read the clipboard"
        "clipboardWrite" -> "Write the clipboard"
        "geolocation" -> "Use your location"
        "identity" -> "Sign-in identity"
        "offscreen" -> "Hidden background page"
        "userScripts" -> "Run user scripts"
        "sidePanel" -> "Side panel page"
        "unlimitedStorage" -> "Unlimited saved data"
        "webNavigation" -> "Watch page navigation"
        "commands" -> "Keyboard shortcuts"
        else -> "Extension permission"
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
            Extensions.list().sortedByDescending { Extensions.config(it.row.id).pinned }.filter { ext ->
                Extensions.running(ext) && ext.kind == "webext" &&
                    (tab == null || !tab.incognito || ext.row.incognito) &&
                    (ext.webExt?.action != null || !ext.webExt?.optionsPage.isNullOrBlank())
            }
        } else emptyList()
        val matching = if (tab != null && url.startsWith("http")) {
            Extensions.list().filter { ext ->
                (!tab.incognito || ext.row.incognito) &&
                    Extensions.siteAllowed(ext, tab.host) &&
                    ExtMeta.matchesUrl(url, ext.matches, ext.includes, ext.excludes, ext.excludeMatches)
            }
        } else emptyList()

        val siteHost = tab?.takeIf { url.startsWith("http") }?.host?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotBlank() }
        val titleHost = siteHost ?: "this page"
        val sub = when {
            popupExts.isNotEmpty() -> "Experimental · ${popupExts.size} popup(s) · ${matching.count { Extensions.running(it) }} active"
            cmds.isNotEmpty() -> "Experimental · ${cmds.size} page command(s)"
            matching.isNotEmpty() -> "Experimental · ${matching.count { Extensions.running(it) }} active on $titleHost"
            else -> "Experimental · no scripts match $titleHost"
        }
        val s = Sheet(act, "Extensions", sub)
        for (ext in popupExts) {
            val badge = Extensions.actionBadge(ext.row.id, tab?.id ?: -1L).takeIf(String::isNotBlank)?.let { " [$it]" } ?: ""
            val title = Extensions.actionTitle(ext.row.id, ext.webExt?.action?.defaultTitle ?: ext.row.name, tab?.id ?: -1L)
            val subText = when {
                !ext.webExt?.action?.defaultPopup.isNullOrBlank() -> "Open extension popup"
                ext.webExt?.action == null && !ext.webExt?.optionsPage.isNullOrBlank() -> "Open extension options"
                else -> "Run extension"
            }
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
        val caps = describeCapabilities(m.grants, m.kind)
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

    private fun describeCapabilities(grants: List<String>, kind: String): List<String> {
        val out = LinkedHashSet<String>()
        for (g in grants) {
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
        if (kind == "userstyle") out += "Inject CSS styles"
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

    private fun runIo(io: java.util.concurrent.Executor, task: () -> Unit) {
        if ((io as? java.util.concurrent.ExecutorService)?.isShutdown == true) return
        try {
            io.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /** Shared read -> prepareInstall -> install preview -> commit flow for local URIs (.user.js/.user.css/.crx/.xpi/.zip). */
    fun importFromUri(
        act: Activity,
        io: java.util.concurrent.Executor,
        main: android.os.Handler,
        uri: Uri,
        onError: (String) -> Unit,
        onInstalled: (Extensions.LoadedExt) -> Unit,
    ) {
        runIo(io) {
            val picked = runCatching { readPickedBytes(act, uri) }
            picked.onFailure { err ->
                main.post {
                    if (!act.isFinishing && !act.isDestroyed) {
                        onError("Install failed: ${err.message ?: "invalid file"}")
                    }
                }
                return@runIo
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
                    return@runIo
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
                                runIo(io) {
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
        runIo(io) {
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
                    addInfoRow(act, s, R.drawable.ic_shield, s.col.accent,
                        "Permissions:\n" + m.permissions.joinToString("\n") { "• $it — ${permissionMeaning(it)}" })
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
        runIo(io) {
            val res = runCatching(loader)
            main.post {
                if (act.isFinishing || act.isDestroyed) return@post
                res.onFailure { onError("Install failed: ${it.message ?: "invalid script"}") }
                    .onSuccess { preview ->
                        openInstallPreview(act, preview) { allowIncog ->
                            runIo(io) {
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
