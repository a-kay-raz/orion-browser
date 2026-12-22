package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserClientTest {

    private val mobileUa = "Mozilla/5.0 (Linux; Android 15; SM-S931B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val chrome = "Chrome/131.0.0.0"

    @Test fun resolvesMobileViewportIndependentlyOfPreset() {
        val mob = UserClient.resolve("default", desktopToggle = false, customUa = null, mobileUa = mobileUa, chromeVersion = chrome)
        assertEquals(mobileUa, mob.userAgent)
        assertFalse(mob.desktopViewport)
        assertTrue(mob.mobileHint)
        assertEquals("Android", mob.platform)

        // Desktop toggle wins the viewport only; the UA stays the chosen preset's.
        val desk = UserClient.resolve("default", desktopToggle = true, customUa = null, mobileUa = mobileUa, chromeVersion = chrome)
        assertEquals(mobileUa, desk.userAgent)
        assertTrue(desk.desktopViewport)
        assertTrue(desk.mobileHint)
        assertEquals("Android", desk.platform)
    }

    @Test fun resolvesPresetsAndSanitizesCustomUa() {
        val mac = UserClient.resolve("macos", desktopToggle = false, customUa = null, mobileUa = mobileUa, chromeVersion = chrome)
        assertTrue(mac.userAgent.contains("Macintosh"))
        assertFalse(mac.desktopViewport)
        assertEquals("macOS", mac.platform)

        val custom = UserClient.resolve("custom", desktopToggle = false, customUa = "MyClient/2.0\nEvilHeader: x\t", mobileUa = mobileUa, chromeVersion = chrome)
        assertEquals("MyClient/2.0 EvilHeader: x", custom.userAgent)
        assertFalse(custom.userAgent.contains("\n"))
        assertFalse(custom.desktopViewport)
    }

    @Test fun siteKeyGroupsSubdomainsAndIsolatesMultiTenantHosts() {
        assertEquals("vercel.com", UserClient.siteKey("vercel.com"))
        assertEquals("vercel.com", UserClient.siteKey("app.vercel.com"))
        assertEquals("vercel.com", UserClient.siteKey("docs.sso.vercel.com"))
        assertEquals("youtube.com", UserClient.siteKey("m.youtube.com"))
        assertEquals("youtube.com", UserClient.siteKey("music.youtube.com"))
        assertEquals("bbc.co.uk", UserClient.siteKey("www.news.bbc.co.uk"))
        assertEquals("demo.vercel.app", UserClient.siteKey("demo.vercel.app"))
        assertEquals("other.vercel.app", UserClient.siteKey("sub.other.vercel.app"))
        assertEquals("user.github.io", UserClient.siteKey("user.github.io"))
        assertEquals("localhost", UserClient.siteKey("localhost"))
        assertEquals("127.0.0.1", UserClient.siteKey("127.0.0.1"))
    }
}
