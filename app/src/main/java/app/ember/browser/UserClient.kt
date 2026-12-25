package app.ember.browser

import android.app.Activity
import android.text.InputType
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import app.ember.browser.data.Prefs
import app.ember.browser.ui.Kit
import app.ember.browser.ui.Sheet
import app.ember.browser.ui.dp
import app.ember.browser.ui.rounded

/**
 * Browser client / User-Agent presets + Client Hints metadata + One UI picker sheet.
 * Helps strict web apps like WhatsApp Web, Microsoft 365, and banking portals work cleanly.
 */
object UserClient {

    enum class Preset(
        val id: String,
        val label: String,
        val shortLabel: String,
        val summary: String,
        val isDesktop: Boolean,
    ) {
        DEFAULT("default", "Orion (Android Chrome)", "Default", "Clean Android mobile Chrome", false),
        WINDOWS("windows", "Chrome (Windows)", "Windows", "Best for WhatsApp Web & desktop apps", true),
        MACOS("macos", "Safari (macOS)", "macOS", "Desktop Apple Safari", true),
        LINUX("linux", "Chrome (Linux)", "Linux", "Classic Linux desktop Chrome", true),
        IPHONE("iphone", "Safari (iPhone)", "iPhone", "iOS mobile Safari", false),
        FIREFOX("firefox", "Firefox (Windows)", "Firefox", "Desktop Mozilla Firefox", true),
        CUSTOM("custom", "Custom User-Agent", "Custom", "Enter any custom User-Agent string", false);

        companion object {
            fun fromId(id: String?): Preset = values().firstOrNull { it.id == id } ?: DEFAULT
        }
    }

    data class Resolved(
        val preset: Preset,
        val userAgent: String,
        val desktopViewport: Boolean,
        val platform: String,
        val platformVersion: String,
        val architecture: String,
        val mobileHint: Boolean,
        val bitness: Int,
    )

    fun extractChromeVersion(defaultUa: String): String =
        Regex("Chrome/[\\d.]+").find(defaultUa)?.value ?: "Chrome/131.0.0.0"

    fun sanitizeCustomUa(raw: String?): String =
        raw.orEmpty().replace(Regex("[\\r\\n\\t]+"), " ").trim().take(512)

    private val TWO_PART_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "co.in", "net.in", "org.in", "ac.in", "gov.in",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
        "co.nz", "org.nz", "co.za", "com.br", "com.mx",
        "com.sg", "com.hk", "com.tw", "co.kr", "com.tr",
    )

    // Multi-tenant app hosts: each subdomain is a distinct site, so keep 3 labels.
    private val MULTI_TENANT_SUFFIXES = setOf(
        "vercel.app", "github.io", "gitlab.io", "netlify.app",
        "pages.dev", "workers.dev", "web.app", "firebaseapp.com",
        "herokuapp.com", "onrender.com", "fly.dev", "railway.app",
        "blogspot.com", "wordpress.com", "substack.com",
    )

    /**
     * Canonical site key for persisting Desktop mode across subdomains (e.g. `app.vercel.com` ->
     * `vercel.com`, `m.youtube.com` -> `youtube.com`), while keeping multi-tenant subdomains
     * (e.g. `demo.vercel.app`) isolated.
     */
    fun siteKey(host: String): String {
        val h = host.lowercase(java.util.Locale.US)
            .trim()
            .trimEnd('.')
            .removePrefix("www.")
            .removePrefix("m.")
            .removePrefix("mobile.")
            .replace(".m.", ".")
        if (h.isEmpty() || h == "localhost" || h.all { it.isDigit() || it == '.' } || h.contains(':')) return h
        val parts = h.split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        val keep = if (lastTwo in TWO_PART_SUFFIXES || lastTwo in MULTI_TENANT_SUFFIXES) 3 else 2
        return if (parts.size <= keep) parts.joinToString(".") else parts.takeLast(keep).joinToString(".")
    }

    fun looksMobile(ua: String): Boolean =
        ua.contains("Mobile", ignoreCase = true) || ua.contains("Android", ignoreCase = true)

    fun resolve(
        presetId: String?,
        desktopToggle: Boolean,
        customUa: String?,
        mobileUa: String,
        chromeVersion: String,
    ): Resolved {
        // UA identity and viewport width are independent choices: an explicit preset only picks
        // the User-Agent (+ Sec-CH-UA hints); the Desktop toggle alone controls desktopViewport.
        // Sole exception: the DEFAULT preset with Desktop ON promotes to a desktop Chrome UA
        // (Sec-CH-UA-Mobile ?0) so the plain Desktop button still gets real desktop sites from
        // UA-sniffing servers (YouTube, Wikipedia, Amazon).
        val rawPreset = Preset.fromId(presetId)
        val effective = if (desktopToggle && rawPreset == Preset.DEFAULT) Preset.WINDOWS else rawPreset
        return when (effective) {
            Preset.DEFAULT -> Resolved(
                preset = Preset.DEFAULT,
                userAgent = mobileUa,
                desktopViewport = desktopToggle,
                platform = "Android",
                platformVersion = "",
                architecture = "",
                mobileHint = true,
                bitness = 0,
            )
            Preset.WINDOWS -> Resolved(
                preset = Preset.WINDOWS,
                userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) $chromeVersion Safari/537.36",
                desktopViewport = desktopToggle,
                platform = "Windows",
                platformVersion = "10.0.0",
                architecture = "x86",
                mobileHint = false,
                bitness = 64,
            )
            Preset.MACOS -> Resolved(
                preset = Preset.MACOS,
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15",
                desktopViewport = desktopToggle,
                platform = "macOS",
                platformVersion = "14.7.0",
                architecture = "x86",
                mobileHint = false,
                bitness = 64,
            )
            Preset.LINUX -> Resolved(
                preset = Preset.LINUX,
                userAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chromeVersion Safari/537.36",
                desktopViewport = desktopToggle,
                platform = "Linux",
                platformVersion = "",
                architecture = "x86",
                mobileHint = false,
                bitness = 64,
            )
            Preset.IPHONE -> Resolved(
                preset = Preset.IPHONE,
                userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1",
                desktopViewport = desktopToggle,
                platform = "iOS",
                platformVersion = "18.0.0",
                architecture = "",
                mobileHint = !desktopToggle,
                bitness = 0,
            )
            Preset.FIREFOX -> Resolved(
                preset = Preset.FIREFOX,
                userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0",
                desktopViewport = desktopToggle,
                platform = "Windows",
                platformVersion = "10.0.0",
                architecture = "x86",
                mobileHint = false,
                bitness = 64,
            )
            Preset.CUSTOM -> {
                val clean = sanitizeCustomUa(customUa).ifEmpty { mobileUa }
                val desktop = desktopToggle
                Resolved(
                    preset = Preset.CUSTOM,
                    userAgent = clean,
                    desktopViewport = desktop,
                    platform = if (desktop) "Windows" else "Android",
                    platformVersion = if (desktop) "10.0.0" else "",
                    architecture = if (desktop) "x86" else "",
                    mobileHint = !desktop,
                    bitness = if (desktop) 64 else 0,
                )
            }
        }
    }

    /**
     * Keep wide viewport enabled when Desktop site is ON or when using a mobile preset
     * (so responsive `<meta name="viewport">` tags work as expected), while keeping phone
     * width for desktop UAs with Desktop site OFF (avoiding 980px fallbacks on Google Search).
     */
    fun shouldUseWideViewport(r: Resolved): Boolean = r.desktopViewport || !r.preset.isDesktop

    /** Apply UA string, desktop viewport sizing, and Sec-CH-UA metadata to [w]. */
    fun applyToWebView(w: WebView, r: Resolved, defaultMeta: UserAgentMetadata? = null) {
        val s = w.settings
        if (s.userAgentString != r.userAgent) s.userAgentString = r.userAgent
        val wide = shouldUseWideViewport(r)
        s.useWideViewPort = wide
        s.loadWithOverviewMode = wide
        w.setInitialScale(0)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            runCatching {
                val meta = if (r.preset == Preset.DEFAULT && defaultMeta != null) {
                    defaultMeta
                } else {
                    val base = defaultMeta ?: WebSettingsCompat.getUserAgentMetadata(s)
                    // Passing emptyList() makes AndroidX WebKit revert to the raw list including
                    // "Android WebView". Strip WebView explicitly for every spoofed preset.
                    val brands = base.brandVersionList.filterNot { it.brand.contains("WebView", ignoreCase = true) }
                    UserAgentMetadata.Builder(base)
                        .setBrandVersionList(brands)
                        .setPlatform(r.platform)
                        .setPlatformVersion(r.platformVersion)
                        .setArchitecture(r.architecture)
                        .setModel(if (r.mobileHint && !base.model.isNullOrEmpty()) base.model else "")
                        .setMobile(r.mobileHint)
                        .setBitness(r.bitness)
                        .setWow64(false)
                        .build()
                }
                WebSettingsCompat.setUserAgentMetadata(s, meta)
            }
        }
    }

    /**
     * One UI picker sheet shared between Settings (global client) and page Quick Actions (site or global).
     * [onApplied] receives (siteOnly, chosenPreset).
     */
    fun openPickerSheet(
        act: Activity,
        host: String?,
        siteOnlyInit: Boolean? = null,
        onApplied: (siteOnly: Boolean, preset: Preset) -> Unit,
    ) {
        val cleanHost = host?.removePrefix("www.")
        val siteOverride = Prefs.userClientFor(host)
        val globalPreset = Preset.fromId(Prefs.userClientId)
        var siteOnly = siteOnlyInit ?: (host != null)
        // The tick must show what the current scope actually uses: site scope
        // shows the site override (or global), global scope shows the global.
        val activePreset = Preset.fromId(if (siteOnly) siteOverride ?: Prefs.userClientId else Prefs.userClientId)
        val sub = if (cleanHost != null) {
            "Current on $cleanHost: ${activePreset.label}"
        } else {
            "Default browser identity sent to websites"
        }

        val s = Sheet(act, "User client", sub)
        val col = Kit.Colors(act)
        s.add(
            Kit.text(act, "Safari & Firefox identities can break some Google and YouTube playback.", 12.5f, col.soft, Kit.REGULAR, lines = 2),
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(act.dp(16f).toInt(), act.dp(2f).toInt(), act.dp(16f).toInt(), act.dp(6f).toInt())
            },
        )
        if (cleanHost != null) {
            // Flipping scope reopens the sheet so the tick moves to the preset
            // that scope really uses; before, it stayed on the other scope's.
            s.check("Only for $cleanHost", siteOnly) { on ->
                s.dismiss()
                openPickerSheet(act, host, siteOnlyInit = on, onApplied = onApplied)
            }
            if (siteOverride != null) {
                s.option("Use global (${globalPreset.shortLabel})", "Clear override for $cleanHost", R.drawable.ic_phone, selected = false) {
                    Prefs.setUserClientFor(host, null)
                    Prefs.setCustomUserAgentFor(host, null)
                    onApplied(true, globalPreset)
                }
            }
        }
        Preset.values().forEach { p ->
            val selected = p == activePreset
            val icon = if (p.isDesktop) R.drawable.ic_desktop else R.drawable.ic_phone
            s.option(p.label, p.summary, icon, selected = selected) {
                if (p == Preset.CUSTOM) {
                    openCustomDialog(act, if (siteOnly) host else null) {
                        onApplied(siteOnly && host != null, Preset.CUSTOM)
                    }
                } else {
                    saveSelection(host, siteOnly, p, customUa = null)
                    onApplied(siteOnly && host != null, p)
                }
            }
        }
        s.show()
    }

    private fun saveSelection(host: String?, siteOnly: Boolean, p: Preset, customUa: String?) {
        if (siteOnly && host != null) {
            // Persist explicit "default" override instead of null so picking Orion (Android Chrome)
            // for one site actually overrides a non-default global client (e.g. macOS Safari).
            Prefs.setUserClientFor(host, p.id)
            if (customUa != null) Prefs.setCustomUserAgentFor(host, customUa)
            else if (p != Preset.CUSTOM) Prefs.setCustomUserAgentFor(host, null)
        } else {
            Prefs.userClientId = p.id
            if (customUa != null) Prefs.customUserAgent = customUa
        }
    }

    private fun openCustomDialog(act: Activity, siteHost: String?, onSaved: () -> Unit) {
        val c = Kit.Colors(act)
        val current = (if (siteHost != null) Prefs.customUserAgentFor(siteHost) else null)
            ?.takeIf { it.isNotBlank() }
            ?: Prefs.customUserAgent.takeIf { it.isNotBlank() }
            ?: WebSettings.getDefaultUserAgent(act).replace("; wv)", ")")
        val input = EditText(act).apply {
            hint = "Mozilla/5.0 (...)"
            setText(current)
            setSingleLine(false)
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(c.ink)
            setHintTextColor(c.soft)
            textSize = 13.5f
            background = rounded(c.raised, act.dp(16f))
            setPadding(act.dp(14f).toInt(), act.dp(12f).toInt(), act.dp(14f).toInt(), act.dp(12f).toInt())
        }
        val title = if (siteHost != null) "Custom client (${siteHost.removePrefix("www.")})" else "Custom User-Agent"
        Sheet(act, title, "Paste a Desktop, Mobile, or app-specific User-Agent")
            .add(
                input,
                LinearLayout.LayoutParams(-1, -2).apply {
                    setMargins(act.dp(16f).toInt(), act.dp(8f).toInt(), act.dp(16f).toInt(), 0)
                },
            )
            .buttons("Cancel", "Save") {
                val ua = sanitizeCustomUa(input.text.toString())
                if (ua.isNotEmpty()) {
                    saveSelection(siteHost, siteHost != null, Preset.CUSTOM, ua)
                    onSaved()
                }
            }
            .show()
    }
}
