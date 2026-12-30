package app.ember.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Prefs
import app.ember.browser.ui.Kit
import app.ember.browser.ui.Palette
import app.ember.browser.ui.Theme
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * In-memory, single-use handoff token for "Open in ORION" from [WebAppActivity].
 * Avoids trusting raw `space_id` extras on exported [BrowserActivity] intents.
 */
object OrionHandoff {
    const val ACTION_HANDOFF = "app.ember.browser.action.HANDOFF"
    const val EXTRA_TOKEN = "handoff_token"
    private const val TTL_MS = 30_000L

    private data class Entry(val url: String, val spaceId: String, val createdAt: Long)

    private val pending = ConcurrentHashMap<String, Entry>()
    private val rng = SecureRandom()

    fun create(url: String, spaceId: String): String {
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now - it.value.createdAt > TTL_MS }
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        pending[token] = Entry(url, spaceId, now)
        return token
    }

    fun consume(token: String?): Pair<String, String>? {
        if (token.isNullOrBlank()) return null
        val entry = pending.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAt > TTL_MS) return null
        return entry.url to entry.spaceId
    }
}

/**
 * Shared WebView hardening, scriptlet management, manifest/icon fetching, and adaptive-icon
 * shortcut helpers reused by both [BrowserActivity] and [WebAppActivity].
 */
object WebViewSetup {
    const val ADAPTIVE_ICON_PX = 216 // 108dp @ 2x
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    val BLOCKED_NAV_SCHEMES = setOf("file", "data", "javascript", "vbscript", "content", "blob", "about", "orion")

    private fun sslCertSha256(error: android.net.http.SslError): String? = runCatching {
        val cert = error.certificate ?: return@runCatching null
        // Android 8–9 only expose the DER bytes in the saved certificate state.
        val encoded = if (Build.VERSION.SDK_INT >= 29) cert.x509Certificate?.encoded
            else android.net.http.SslCertificate.saveState(cert)?.getByteArray("x509-certificate")
        if (encoded == null || encoded.isEmpty()) return@runCatching null
        java.security.MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    fun sslBypassKey(errUrl: String, spaceId: String, incognito: Boolean, error: android.net.http.SslError): String? {
        val u = runCatching { Uri.parse(errUrl) }.getOrNull() ?: return null
        val host = u.host?.lowercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        val scheme = u.scheme?.lowercase(java.util.Locale.US) ?: "https"
        val port = if (u.port > 0) u.port else if (scheme == "http") 80 else 443
        val fingerprint = sslCertSha256(error) ?: return null
        return "${Spaces.scopeKeyFor(spaceId, incognito)}|$scheme|$host|$port|${error.primaryError}|$fingerprint"
    }

    /** Same document? Compares scheme/host/path (query and fragment can differ across redirects). */
    fun sslSameUrl(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        val ua = runCatching { Uri.parse(a) }.getOrNull() ?: return a == b
        val ub = runCatching { Uri.parse(b) }.getOrNull() ?: return a == b
        return ua.scheme == ub.scheme && ua.host != null && ua.host == ub.host &&
            (ua.path ?: "") == (ub.path ?: "")
    }

    fun isMultiProfileSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun profileNameForSpace(spaceId: String, incognito: Boolean, spaces: List<Space>): String? =
        Spaces.profileNameFor(
            space = Spaces.findSpace(spaceId, spaces),
            incognito = incognito,
            multiProfileSupported = isMultiProfileSupported(),
        )

    fun passkeysAllowed(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 34 ||
            ctx.checkSelfPermission("android.permission.CREDENTIAL_MANAGER_SET_ORIGIN") == PackageManager.PERMISSION_GRANTED

    /** Shared WebView canvas color preventing black flashes on light pages while honoring Paper/Incognito/Dark pages. */
    fun webBackgroundColor(ctx: Context, url: String?, incognito: Boolean, committed: Boolean = false): Int {
        val isAppPage = url == null || url == HOME_URL || url.startsWith("file:///android_asset/")
        if (isAppPage) {
            return Kit.Colors(ctx, incognito).bg
        }
        // Keep dark background while loading if Dark pages is on; on commit, WebView's
        // algorithmic darkening expects a white canvas underneath.
        if (!committed && Prefs.darkPages) return Kit.Colors(ctx, incognito).bg
        return Color.WHITE
    }

    fun applyDarkPages(w: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(w.settings, Prefs.darkPages)
        }
    }

    /** Bind a WebView to its isolated `ProfileStore` profile (if any) and apply third-party cookie preference. */
    fun bindProfileAndCookies(w: WebView, profileName: String?) {
        val cm = if (profileName != null && isMultiProfileSupported()) {
            ProfileStore.getInstance().getOrCreateProfile(profileName)
            WebViewCompat.setProfile(w, profileName)
            runCatching { ProfileStore.getInstance().getOrCreateProfile(profileName).cookieManager }.getOrNull()
                ?: CookieManager.getInstance()
        } else {
            CookieManager.getInstance()
        }
        cm.setAcceptThirdPartyCookies(w, !Prefs.blockThirdPartyCookies)
    }

    /** Return the CookieManager scoped to [profileName] (or the default profile when null). */
    fun cookieManagerFor(profileName: String?): CookieManager {
        if (profileName != null && isMultiProfileSupported()) {
            runCatching { ProfileStore.getInstance().getProfile(profileName)?.cookieManager }.getOrNull()?.let { return it }
        }
        return CookieManager.getInstance()
    }

    /** Apply standard ORION hardening and browser capabilities to a WebView. */
    fun configureBaseSettings(
        ctx: Context,
        w: WebView,
        incognito: Boolean,
        onDefaultUaMeta: ((UserAgentMetadata) -> Unit)? = null,
        captureUaMeta: Boolean = false,
    ) {
        val multiProfile = isMultiProfileSupported()
        w.settings.setOffscreenPreRaster(true)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = !incognito || multiProfile
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
            if (captureUaMeta && WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                runCatching { WebSettingsCompat.getUserAgentMetadata(this) }.getOrNull()?.let { onDefaultUaMeta?.invoke(it) }
            }
            if (incognito && !multiProfile) cacheMode = WebSettings.LOAD_NO_CACHE
        }
        if (passkeysAllowed(ctx) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            WebSettingsCompat.setWebAuthenticationSupport(w.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
        }
        applyDarkPages(w)
    }

    fun attachDocumentStartScripts(
        w: WebView,
        docStartScripts: Boolean,
        handles: MutableMap<WebView, List<ScriptHandler>>,
    ) {
        if (!docStartScripts) return
        WebViewCompat.addDocumentStartJavaScript(w, PageScripts.main, setOf("*"))
        attachScriptlets(w, docStartScripts, handles)
    }

    fun attachScriptlets(
        w: WebView,
        docStartScripts: Boolean,
        handles: MutableMap<WebView, List<ScriptHandler>>,
    ) {
        if (!docStartScripts) return
        val list = ArrayList<ScriptHandler>()
        for (o in Prefs.cspOrigins) {
            val js = Adblock.scriptletsFor(o)
            if (js.isNotEmpty()) runCatching { list += WebViewCompat.addDocumentStartJavaScript(w, js, setOf(o)) }
        }
        handles[w] = list
    }

    fun refreshScriptlets(
        webViews: Iterable<WebView>,
        docStartScripts: Boolean,
        handles: MutableMap<WebView, List<ScriptHandler>>,
    ) {
        if (!docStartScripts) return
        for (w in webViews) {
            handles.remove(w)?.forEach { runCatching { it.remove() } }
            attachScriptlets(w, docStartScripts, handles)
        }
    }

    // ---- Manifest & Icon Fetching (bounded, redirect-safe, same-origin cookies only) ----

    fun fetchBytesBounded(
        startUrl: String,
        maxBytes: Int,
        pageOrigin: String?,
        profileName: String?,
        userAgent: String? = null,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val ok = fetchToStreamBounded(
            startUrl = startUrl,
            maxBytes = maxBytes,
            output = out,
            cookieOrigin = pageOrigin,
            profileName = profileName,
            userAgent = userAgent,
            referer = null,
            maxRedirects = WebApps.MAX_REDIRECTS,
            strictPwaUrl = true,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
        return if (ok) out.toByteArray() else null
    }

    /**
     * Bounded, manual-redirect `http`/`https` fetcher that strips `Cookie` on cross-origin
     * redirects and rejects HTTPS -> HTTP downgrades.
     */
    fun fetchToStreamBounded(
        startUrl: String,
        maxBytes: Int,
        output: java.io.OutputStream,
        cookieOrigin: String?,
        profileName: String?,
        userAgent: String? = null,
        referer: String? = null,
        maxRedirects: Int = 5,
        strictPwaUrl: Boolean = false,
        readTimeoutMs: Int = 20_000,
        allowEmpty: Boolean = false,
    ): Boolean {
        val startScheme = runCatching { java.net.URI(startUrl).scheme?.lowercase(java.util.Locale.US) }.getOrNull()
        var cur = startUrl
        var redirects = 0
        while (redirects <= maxRedirects) {
            val schemeOk = if (strictPwaUrl) {
                WebApps.isInstallableUrl(cur)
            } else {
                cur.startsWith("https://", true) || (startScheme == "http" && cur.startsWith("http://", true))
            }
            if (!schemeOk) return false
            val conn = runCatching { URL(cur).openConnection() as HttpURLConnection }.getOrNull() ?: return false
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 10_000
                conn.readTimeout = readTimeoutMs
                conn.useCaches = true
                if (!userAgent.isNullOrBlank()) conn.setRequestProperty("User-Agent", userAgent)
                if (!referer.isNullOrBlank() && WebApps.shouldAttachCookies(cur, cookieOrigin)) {
                    conn.setRequestProperty("Referer", referer)
                }
                if (WebApps.shouldAttachCookies(cur, cookieOrigin)) {
                    runCatching { cookieManagerFor(profileName).getCookie(cur) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { conn.setRequestProperty("Cookie", it) }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return false
                    val next = runCatching { java.net.URI(cur).resolve(loc).toASCIIString() }.getOrNull() ?: return false
                    if (strictPwaUrl) {
                        if (!WebApps.isInstallableUrl(next)) return false
                    } else {
                        val curS = runCatching { java.net.URI(cur).scheme?.lowercase(java.util.Locale.US) }.getOrNull()
                        val nextS = runCatching { java.net.URI(next).scheme?.lowercase(java.util.Locale.US) }.getOrNull()
                        if (nextS != "https" && !(curS == "http" && nextS == "http")) return false
                    }
                    cur = next
                    redirects++
                    continue
                }
                if (code !in 200..299) return false
                val len = conn.contentLengthLong
                if (len > maxBytes.toLong()) return false
                val buf = ByteArray(16 * 1024)
                var total = 0
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) return false
                        output.write(buf, 0, n)
                    }
                }
                return allowEmpty || total > 0
            } catch (_: Exception) {
                return false
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return false
    }

    /** Decode image bytes safely with dimension bounds (prevents decompression bombs). */
    fun decodeSafeBitmap(bytes: ByteArray, maxDimOut: Int = 512): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (!WebApps.isSafeIconDimensions(w, h)) return null
        var sample = 1
        while (max(w / sample, h / sample) > maxDimOut * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (max(bmp.width, bmp.height) <= maxDimOut) return bmp
        val scale = maxDimOut.toFloat() / max(bmp.width, bmp.height)
        val scaled = Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * scale).roundToInt().coerceAtLeast(1),
            (bmp.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== bmp) bmp.recycle()
        return scaled
    }

    /**
     * Render a `216×216` (`108dp @ 2x`) adaptive-icon canvas.
     * - Maskable icons fill full bleed.
     * - Regular/transparent icons sit comfortably inside the `66dp` safe zone on [themeColor].
     */
    fun buildAdaptiveIcon(source: Bitmap?, maskable: Boolean, fallbackLetter: String, themeColor: Int): Bitmap {
        val size = ADAPTIVE_ICON_PX
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val bgColor = (themeColor or 0xFF000000.toInt())
        canvas.drawColor(bgColor)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (source != null && source.width > 0 && source.height > 0) {
            if (maskable) {
                val scale = max(size.toFloat() / source.width, size.toFloat() / source.height)
                val dw = source.width * scale
                val dh = source.height * scale
                val dx = (size - dw) / 2f
                val dy = (size - dh) / 2f
                canvas.drawBitmap(source, null, RectF(dx, dy, dx + dw, dy + dh), paint)
            } else {
                // Keep non-maskable icons inside the ~64% adaptive safe zone so launchers never clip edges.
                val target = size * 0.60f
                val scale = minOf(target / source.width, target / source.height)
                val dw = source.width * scale
                val dh = source.height * scale
                val dx = (size - dw) / 2f
                val dy = (size - dh) / 2f
                // Subtle light backing only when the icon has very dark strokes on a dark themeColor.
                canvas.drawBitmap(source, null, RectF(dx, dy, dx + dw, dy + dh), paint)
            }
        } else {
            val luma = (0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) + 0.114 * Color.blue(bgColor)) / 255.0
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (luma > 0.65) 0xFF111113.toInt() else Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = size * 0.34f
                isFakeBoldText = true
            }
            val letter = fallbackLetter.take(1).uppercase().ifBlank { "W" }
            val fm = textPaint.fontMetrics
            canvas.drawText(letter, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, textPaint)
        }
        return out
    }

    fun iconFile(ctx: Context, appId: String): File {
        val dir = File(ctx.filesDir, "pwa_icons").apply { mkdirs() }
        return File(dir, "$appId.png")
    }

    fun saveIconPng(ctx: Context, appId: String, bmp: Bitmap): String {
        val file = iconFile(ctx, appId)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
        return file.absolutePath
    }

    fun loadIconBitmap(ctx: Context, app: WebApp): Bitmap? {
        val file = if (app.iconPath.isNotBlank()) File(app.iconPath) else iconFile(ctx, app.id)
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun deleteIconFile(ctx: Context, appId: String, iconPath: String = "") {
        runCatching { iconFile(ctx, appId).delete() }
        if (iconPath.isNotBlank()) runCatching { File(iconPath).delete() }
    }

    /** Request a pinned home-screen shortcut launching [WebAppActivity] in its own Recents card. */
    fun pinShortcut(ctx: Context, app: WebApp, adaptiveBitmap: Bitmap): Boolean {
        val sm = ctx.getSystemService(ShortcutManager::class.java) ?: return false
        if (!sm.isRequestPinShortcutSupported) return false
        val launchIntent = Intent(ctx, WebAppActivity::class.java).apply {
            action = WebApps.ACTION_OPEN
            data = Uri.parse("${WebApps.SCHEME_DATA}://${app.id}")
            putExtra("pwa_id", app.id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
        }
        val info = ShortcutInfo.Builder(ctx, WebApps.shortcutId(app.id))
            .setShortLabel(app.name)
            .setLongLabel(app.name)
            .setIcon(Icon.createWithAdaptiveBitmap(adaptiveBitmap))
            .setIntent(launchIntent)
            .build()
        return runCatching { sm.requestPinShortcut(info, null) }.getOrDefault(false)
    }

    /** Disable a removed web app's home-screen shortcut so any leftover icon greys out cleanly. */
    fun disableShortcut(ctx: Context, appId: String) {
        val sm = ctx.getSystemService(ShortcutManager::class.java) ?: return
        runCatching { sm.disableShortcuts(listOf(WebApps.shortcutId(appId)), "Removed from ORION") }
    }

    fun makeRandomId(): String =
        ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
