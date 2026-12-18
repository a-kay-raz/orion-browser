package app.ember.browser.ext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebExtShimTest {

    @Test fun convertsMatchPatternsToJsRegex() {
        val yt = WebExtShim.matchPatternToJsRegex("https://*.youtube.com/watch*")
        assertTrue(yt.startsWith("/^https:\\/\\/(?:[^/]+\\.)?youtube\\.com"))
        assertTrue(yt.endsWith("$/i"))

        val all = WebExtShim.matchPatternToJsRegex("<all_urls>")
        assertEqualsRegex("/^https?:\\/\\//i", all)

        val bad = WebExtShim.matchPatternToJsRegex("file:///etc/passwd")
        assertEqualsRegex("/^(?!)$/", bad)
    }

    @Test fun buildsApiShimAndContentBundle() {
        val bundle = WebExtShim.buildContentScriptBundle(
            bridgeName = "__osiris_ext_abc",
            extId = "abc123",
            secret = "sec999",
            manifestJson = """{"manifest_version":3,"name":"Demo"}""",
            locales = mapOf("hello" to "Hello $1!"),
            entries = listOf(
                WebExtShim.ScriptEntry(
                    matches = listOf("https://*.example.com/*"),
                    excludeMatches = listOf("https://admin.example.com/*"),
                    allFrames = false,
                    runAt = "document_end",
                    cssBodies = listOf("body { background: #111; }"),
                    jsBodies = listOf("console.log(chrome.runtime.getURL('icon.png'));"),
                ),
            ),
        )
        assertTrue(bundle.contains("globalThis.chrome = _api;"))
        assertTrue(bundle.contains("globalThis.browser = _api;"))
        assertTrue(bundle.contains("https://abc123.ext.osiris.invalid"))
        assertTrue(bundle.contains("wx.storage.get"))
        assertTrue(bundle.contains("wx.runtime.sendMessage"))
        assertTrue(bundle.contains("if (!_isTop) return;"))
        assertTrue(bundle.contains("body { background: #111; }"))
        assertFalse(bundle.contains("delete globalThis[\"wrong\"]"))
    }

    @Test fun buildsBackgroundShimWithFetchProxyAndTabsAction() {
        val shim = WebExtShim.buildApiShim(
            bridgeName = "__osirisWxPage",
            extId = "bg123",
            secret = "sec1",
            manifestJson = """{"manifest_version":3,"name":"BgDemo"}""",
            locales = emptyMap(),
            contextKind = "background",
            includeFetchProxy = true,
        )
        assertTrue(shim.contains("wx.http.fetch"))
        assertTrue(shim.contains("globalThis.importScripts"))
        assertTrue(shim.contains("wx.tabs.query"))
        assertTrue(shim.contains("wx.action.setBadgeText"))
    }

    private fun assertEqualsRegex(expected: String, actual: String) {
        assertTrue("Expected $expected but got $actual", expected == actual)
    }
}
