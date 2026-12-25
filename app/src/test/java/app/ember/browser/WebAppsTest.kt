package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAppsTest {

    @Test
    fun installableUrlChecksSchemeAndLoopback() {
        assertTrue(WebApps.isInstallableUrl("https://app.example.com/home"))
        assertTrue(WebApps.isInstallableUrl("http://localhost:3000/"))
        assertTrue(WebApps.isInstallableUrl("http://127.0.0.1:8080/app"))
        assertFalse(WebApps.isInstallableUrl("http://example.com/"))
        assertFalse(WebApps.isInstallableUrl("file:///android_asset/home.html"))
        assertFalse(WebApps.isInstallableUrl("content://media/external/file/1"))
        assertFalse(WebApps.isInstallableUrl("orion://settings"))
        assertFalse(WebApps.isInstallableUrl("javascript:alert(1)"))
        assertFalse(WebApps.isInstallableUrl("data:text/html,hi"))
        assertFalse(WebApps.isInstallableUrl(null))
    }

    @Test
    fun resolveSafeUrlBlocksDangerousSchemes() {
        val base = "https://example.com/app/manifest.json"
        assertEquals("https://example.com/app/index.html", WebApps.resolveSafeUrl("./index.html", base))
        assertEquals("https://cdn.example.com/icon.png", WebApps.resolveSafeUrl("https://cdn.example.com/icon.png", base))
        assertNull(WebApps.resolveSafeUrl("javascript:alert(1)", base))
        assertNull(WebApps.resolveSafeUrl("file:///etc/passwd", base))
        assertNull(WebApps.resolveSafeUrl("data:image/png;base64,AAAA", base))
        assertNull(WebApps.resolveSafeUrl("http://evil.com/phish", base))
    }

    @Test
    fun scopeMatchingEnforcesOriginAndSegmentBoundary() {
        assertTrue(WebApps.isInScope("https://example.com/app", "https://example.com/app"))
        assertTrue(WebApps.isInScope("https://example.com/app/inbox?tab=1", "https://example.com/app"))
        assertFalse(WebApps.isInScope("https://example.com/apple", "https://example.com/app"))
        assertFalse(WebApps.isInScope("https://accounts.google.com/o/oauth2", "https://example.com/"))
        assertFalse(WebApps.isInScope("https://example.com:8443/app", "https://example.com/app"))
        assertTrue(WebApps.isInScope("https://example.com:443/app/page", "https://example.com/app/"))
        assertFalse(WebApps.isInScope("https://example.com/app/../admin", "https://example.com/app/"))
        assertFalse(WebApps.isInScope("https://example.com/app/%2e%2e/admin", "https://example.com/app/"))
        assertFalse(WebApps.isInScope("https://example.com/app/..%2fadmin", "https://example.com/app/"))
    }

    @Test
    fun parseManifestEnforcesSameOriginStartAndScopeAndFiltersSvg() {
        val manifest = """
            {
              "name": "Example Very Long Application Name",
              "short_name": "ExApp",
              "start_url": "https://evil.example/hijack",
              "scope": "https://evil.example/",
              "theme_color": "#1a2b3c",
              "background_color": "#fefefe",
              "display": "minimal-ui",
              "icons": [
                {"src": "https://cdn.example.com/logo.svg", "sizes": "any", "type": "image/svg+xml"},
                {"src": "icons/favicon.ico", "sizes": "16x16", "type": "image/x-icon"},
                {"src": "icons/any-192.png", "sizes": "192x192", "type": "image/png"},
                {"src": "icons/mask-512.png", "sizes": "512x512", "type": "image/png", "purpose": "any maskable"}
              ]
            }
        """.trimIndent()

        val parsed = WebApps.parseManifest(
            json = manifest,
            manifestUrl = "https://app.example.com/sub/manifest.webmanifest",
            pageUrl = "https://app.example.com/sub/home",
            fallbackName = "Fallback",
            fallbackColor = 0xFF000000.toInt(),
        )
        assertEquals("ExApp", parsed.name)
        assertEquals("https://app.example.com/sub/home", parsed.startUrl)
        assertEquals("https://app.example.com/sub/", parsed.scope)
        assertEquals(0xFF1A2B3C.toInt(), parsed.themeColor)
        assertEquals(0xFFFEFEFE.toInt(), parsed.backgroundColor)
        assertEquals("minimal-ui", parsed.display)
        assertEquals(3, parsed.icons.size)
        assertEquals("https://app.example.com/sub/icons/mask-512.png", parsed.icons[0].url)
        assertTrue(parsed.icons[0].maskable)
        assertTrue(parsed.icons.none { it.url.endsWith(".svg") })
    }

    @Test
    fun parseHexColorSupportsShortSixAndEightDigitCss() {
        assertEquals(0xFFFF00AA.toInt(), WebApps.parseHexColor("#f0a"))
        assertEquals(0xFF123456.toInt(), WebApps.parseHexColor("#123456"))
        assertEquals(0x80123456.toInt(), WebApps.parseHexColor("#12345680"))
        assertNull(WebApps.parseHexColor("rgb(0,0,0)"))
    }

    @Test
    fun normalizeStartUrlStripsSpotifyPwaInstallParamOnly() {
        assertEquals("https://open.spotify.com/", WebApps.normalizeStartUrl("https://open.spotify.com/?utm_source=pwa_install"))
        assertEquals("https://open.spotify.com/?foo=a%20b#top", WebApps.normalizeStartUrl("https://open.spotify.com/?utm_source=pwa_install&foo=a%20b#top"))
        assertEquals("https://open.spotify.com/", WebApps.normalizeStartUrl("https://open.spotify.com/"))
        assertEquals("https://example.com/?utm_source=pwa_install", WebApps.normalizeStartUrl("https://example.com/?utm_source=pwa_install"))
    }

    @Test
    fun upsertDeduplicatesByNormalizedStartUrlAndSpaceId() {
        val a1 = WebApp("aaaa1111", "Old", "https://app.example.com/home/#frag", "https://app.example.com/", 0xFF111111.toInt(), spaceId = "default", createdAt = 100L)
        val a2 = WebApp("bbbb2222", "New", "https://app.example.com/home", "https://app.example.com/", 0xFF222222.toInt(), spaceId = "default", createdAt = 200L)
        val a3 = WebApp("cccc3333", "Work", "https://app.example.com/home", "https://app.example.com/", 0xFF333333.toInt(), spaceId = "deadbeef", createdAt = 300L)

        val (l1, saved1) = WebApps.upsert(emptyList(), a1)
        assertEquals(1, l1.size)
        assertEquals("aaaa1111", saved1.id)

        val (l2, saved2) = WebApps.upsert(l1, a2)
        assertEquals(1, l2.size)
        assertEquals("aaaa1111", saved2.id)
        assertEquals("New", saved2.name)
        assertEquals(100L, saved2.createdAt)

        val (l3, _) = WebApps.upsert(l2, a3)
        assertEquals(2, l3.size)
    }

    @Test
    fun remapSpaceAndJsonRoundTrip() {
        val apps = listOf(
            WebApp("aaaa1111", "Personal", "https://a.example/", "https://a.example/", 0xFF4F8EF7.toInt(), backgroundColor = 0xFFFFFFFF.toInt(), spaceId = "default", iconPath = "/x/a.png", createdAt = 1L),
            WebApp("bbbb2222", "Work", "https://b.example/", "https://b.example/", 0xFF22C55E.toInt(), backgroundColor = 0, spaceId = "deadbeef", iconPath = "/x/b.png", createdAt = 2L),
        )
        val encoded = WebApps.encodeJson(apps)
        val decoded = WebApps.decodeJson(encoded)
        assertEquals(apps, decoded)

        assertEquals(0xFFFFFFFF.toInt(), WebApps.resolveSplashColor(decoded[0], 0xFF000000.toInt()))
        assertEquals(0xFF22C55E.toInt(), WebApps.resolveSplashColor(decoded[1], 0xFF000000.toInt()))
        assertEquals(0xFF111111.toInt(), WebApps.resolveSplashColor(decoded[1].copy(themeColor = 0), 0xFF111111.toInt()))

        val legacy = """[{"id":"cccc3333","name":"Legacy","startUrl":"https://c.example/","scope":"https://c.example/","themeColor":-16777216}]"""
        assertEquals(0, WebApps.decodeJson(legacy).single().backgroundColor)

        val (remapped, count) = WebApps.remapSpace(decoded, "deadbeef")
        assertEquals(1, count)
        assertEquals(Spaces.DEFAULT_ID, remapped[1].spaceId)
    }

    @Test
    fun cookieAndIconDimensionGuards() {
        assertTrue(WebApps.shouldAttachCookies("https://app.example.com/manifest.json", "https://app.example.com"))
        assertFalse(WebApps.shouldAttachCookies("https://cdn.example.com/icon.png", "https://app.example.com"))
        assertTrue(WebApps.isSafeIconDimensions(512, 512))
        assertFalse(WebApps.isSafeIconDimensions(0, 512))
        assertFalse(WebApps.isSafeIconDimensions(8192, 8192))
    }
}
