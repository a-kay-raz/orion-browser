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
        assertEqualsRegex("/^(?:https?|file|ftp|wss?):\\/\\//i", all)

        val file = WebExtShim.matchPatternToJsRegex("file:///etc/*")
        assertTrue(file.startsWith("/^file:"))
        val bad = WebExtShim.matchPatternToJsRegex("not a pattern")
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
        assertTrue(bundle.contains("globalThis.chrome = _wrappedApi;"))
        assertTrue(bundle.contains("globalThis.browser = _wrappedApi;"))
        assertTrue(bundle.contains("wx.compat.missing"))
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
        assertTrue(shim.contains("wx.action.set"))
        assertTrue(shim.contains("setUninstallURL"))
        assertTrue(shim.contains("alarms: _alarms"))
        assertTrue(shim.contains("permissions: _permissions"))
        assertTrue(shim.contains("fontSettings: _fontSettings"))
    }

    @Test fun multiFileContentScriptsShareScopeWithPerFileTryAndParseManifestSafely() {
        val bundle = WebExtShim.buildContentScriptBundle(
            bridgeName = "__osiris_ext_multi",
            extId = "multi1",
            secret = "secM",
            manifestJson = """{"manifest_version":3,"name":"Multi</script>Demo"}""",
            locales = emptyMap(),
            entries = listOf(
                WebExtShim.ScriptEntry(
                    matches = listOf("https://example.com/*"),
                    excludeMatches = emptyList(),
                    allFrames = false,
                    runAt = "document_end",
                    cssBodies = emptyList(),
                    jsBodies = listOf("const sharedVar = 42", "console.log(sharedVar);"),
                ),
            ),
        )
        assertTrue(bundle.contains("""JSON.parse("{\"manifest_version\":3,\"name\":\"Multi\u003C/script>Demo\"}")"""))
        assertFalse(bundle.contains("</script>"))
        val scriptSection = bundle.substringAfter("const _url = ")
        val entryTryCount = scriptSection.split("      try {\n").size - 1
        assertTrue("Expected one try block per file, got $entryTryCount", entryTryCount == 2)
        assertTrue(bundle.contains("const sharedVar = 42"))
        assertTrue(bundle.contains("console.log(sharedVar);"))
    }

    @Test fun backgroundShimHasCacheStorageSwLifecycleAndAsyncWebRequest() {
        val shim = WebExtShim.buildApiShim(
            bridgeName = "__osirisWxPage",
            extId = "bg456",
            secret = "sec2",
            manifestJson = """{"manifest_version":3,"name":"BgDemo2"}""",
            locales = emptyMap(),
            contextKind = "background",
            includeFetchProxy = true,
        )
        assertTrue(shim.contains("globalThis.caches = {"))
        assertTrue(shim.contains("osiris-caches"))
        assertTrue(shim.contains("_swListeners"))
        assertTrue(shim.contains("globalThis.registration = {"))
        assertTrue(shim.contains("__osirisWebRequestPoll"))
        assertTrue(shim.contains("__pending"))
    }

    @Test fun shimBuffersWakeEventsAndProxiesXhrAndContentFetch() {
        val bg = WebExtShim.buildApiShim(
            bridgeName = "__osirisWxPage",
            extId = "bg789",
            secret = "sec3",
            manifestJson = """{"manifest_version":3,"name":"BgDemo3"}""",
            locales = emptyMap(),
            contextKind = "background",
            includeFetchProxy = true,
        )
        assertTrue(bg.contains("const _onMessage = _makeMessageEvent();"))
        assertTrue(bg.contains("_runtime.onUserScriptMessage = _onUserScriptMessage;"))
        assertTrue(bg.contains("_runtime.onUserScriptConnect = _onUserScriptConnect;"))
        assertTrue(bg.contains("m.userScript ? _onUserScriptMessage : _onMessage"))
        assertTrue(bg.contains("const _onAlarm = _makeEvent(true);"))
        assertTrue(bg.contains("const _actionClicked = _makeEvent(true);"))
        assertTrue(bg.contains("globalThis.XMLHttpRequest = _ProxyXHR;"))
        assertTrue(bg.contains("hadListener: false"))

        val bundle = WebExtShim.buildContentScriptBundle(
            bridgeName = "__osiris_ext_q",
            extId = "q1",
            secret = "secQ",
            manifestJson = """{"manifest_version":3,"name":"Q"}""",
            locales = emptyMap(),
            entries = listOf(
                WebExtShim.ScriptEntry(
                    matches = listOf("https://example.com/watch"),
                    excludeMatches = emptyList(),
                    allFrames = false,
                    runAt = "document_idle",
                    cssBodies = listOf("body { color: red; }"),
                    jsBodies = listOf("console.log(1);"),
                    cssOrigin = "user",
                ),
            ),
            includeFetchProxy = true,
        )
        assertTrue(bundle.contains("const _uMatch = _u.split(/[?#]/)[0];"))
        assertTrue(bundle.contains("r.test(_uMatch)"))
        assertTrue(bundle.contains("_injectCss(\"body { color: red; }\", 'user');"))
        assertTrue(bundle.contains("globalThis.XMLHttpRequest = _ProxyXHR;"))
    }

    @Test fun shimHasWebRequestResourceTypeFilterAndPublicSuffix() {
        val shim = WebExtShim.buildApiShim(
            bridgeName = "__osirisWxPage",
            extId = "ubo1",
            secret = "secU",
            manifestJson = """{"manifest_version":2,"name":"uBO"}""",
            locales = emptyMap(),
            contextKind = "background",
            includeFetchProxy = true,
        )
        assertTrue(shim.contains("ResourceType: {"))
        assertTrue(shim.contains("MAIN_FRAME: 'main_frame'"))
        assertTrue(shim.contains("XMLHTTPREQUEST: 'xmlhttprequest'"))
        assertTrue(shim.contains("filterResponseData(requestId)"))
        assertTrue(shim.contains("__osirisStreamChunk"))
        assertTrue(shim.contains("publicSuffix: _publicSuffix"))
        assertTrue(shim.contains("getDomain(domain, options, cb)"))
        assertTrue(shim.contains("isPublicSuffix(domain, options, cb)"))
        assertTrue(shim.contains("getPublicSuffix(domain, options, cb)"))
    }

    private fun assertEqualsRegex(expected: String, actual: String) {
        assertTrue("Expected $expected but got $actual", expected == actual)
    }
}
