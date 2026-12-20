package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ExtCompatTest {

    @Test fun scanJsApisDetectsRealRefsAndSkipsComments() {
        val js = """
            // chrome.debugger.attach should be ignored in line comment
            /* browser.proxy.settings should be ignored in block comment */
            const url = "https://example.com//not-a-comment";
            chrome.storage.local.get(['a']);
            browser.cookies.get({ name: 'sid' });
            chrome.tabs.captureVisibleTab();
            if (chrome.sidePanel) { /* bare namespace */ }
            chrome.notARealApi.foo();
        """.trimIndent()
        val found = ExtCompat.scanJsApis(js)
        assertTrue("storage.local" in found)
        assertTrue("cookies.get" in found)
        assertTrue("tabs.captureVisibleTab" in found)
        assertTrue("sidePanel" in found)
        assertFalse("debugger.attach" in found)
        assertFalse("proxy.settings" in found)
        assertFalse("notARealApi.foo" in found)
    }

    @Test fun checkPackageReturnsWorksForFullyShimmedExtension() {
        val dir = Files.createTempDirectory("osiris_compat_ok").toFile()
        try {
            File(dir, "content.js").writeText(
                "chrome.storage.local.get('k'); chrome.runtime.sendMessage({ ok: true }); const u = chrome.i18n.getMessage('hi');",
            )
            val m = WebExtPkg.Manifest(
                manifestVersion = 3,
                name = "Clean",
                version = "1.0",
                description = "",
                defaultLocale = null,
                permissions = listOf("storage"),
                hostPermissions = listOf("https://example.com/*"),
                contentScripts = listOf(
                    WebExtPkg.ContentScript(matches = listOf("https://example.com/*"), js = listOf("content.js")),
                ),
                background = null,
                action = null,
                optionsPage = null,
                iconPath = null,
                webAccessible = emptyList(),
                dnrRulesets = emptyList(),
                locales = emptyMap(),
            )
            val r = ExtCompat.checkPackage(dir, m)
            assertEquals(ExtCompat.Verdict.WORKS, r.verdict)
            assertTrue(r.missingApis.isEmpty())
            assertTrue(r.partialApis.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun checkPackageFlagsMissingPartialAndNotes() {
        val dir = Files.createTempDirectory("osiris_compat_partial").toFile()
        try {
            File(dir, "sw.js").writeText(
                """
                    chrome.scripting.executeScript({ target: { tabId: 1 } });
                    chrome.cookies.getAll({ domain: 'example.com' });
                    chrome.contextMenus.create({ id: 'm1' });
                """.trimIndent(),
            )
            val m = WebExtPkg.Manifest(
                manifestVersion = 3,
                name = "Mixed",
                version = "1.0",
                description = "",
                defaultLocale = null,
                permissions = listOf("scripting", "contextMenus"),
                hostPermissions = emptyList(),
                contentScripts = listOf(
                    WebExtPkg.ContentScript(matches = listOf("https://example.com/*"), js = listOf(), world = "MAIN"),
                ),
                background = WebExtPkg.Background(serviceWorker = "sw.js", isModule = true),
                action = null,
                optionsPage = null,
                iconPath = null,
                webAccessible = emptyList(),
                dnrRulesets = emptyList(),
                locales = emptyMap(),
            )
            val r = ExtCompat.checkPackage(dir, m, baseWarnings = listOf("Partial support for permission: contextMenus"))
            assertEquals(ExtCompat.Verdict.PARTIAL, r.verdict)
            assertTrue("cookies.getAll" !in r.missingApis)
            assertTrue("scripting.executeScript" !in r.partialApis)
            assertTrue("contextMenus.create" in r.partialApis)
            assertTrue(r.notes.any { it.contains("module", ignoreCase = true) })
            assertTrue(r.notes.any { it.contains("MAIN-world") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun checkScriptGradesUserscriptsAndUserstyles() {
        val okScript = ExtMeta.parse(
            """
                // ==UserScript==
                // @name Ok
                // @match https://example.com/*
                // @grant GM_getValue
                // ==/UserScript==
                console.log(GM_getValue('a'));
            """.trimIndent(),
        )
        assertEquals(ExtCompat.Verdict.WORKS, ExtCompat.checkScript(okScript, okScript.body).verdict)

        val badScript = ExtMeta.parse(
            """
                // ==UserScript==
                // @name Partial
                // @match https://example.com/*
                // @grant GM_setValue
                // @grant GM_cookie
                // ==/UserScript==
                GM_webRequest();
            """.trimIndent(),
        )
        val r = ExtCompat.checkScript(badScript, badScript.body)
        assertEquals(ExtCompat.Verdict.PARTIAL, r.verdict)
        assertTrue("GM_cookie" in r.missingApis)
        assertTrue("GM_webRequest" in r.missingApis)

        val okStyle = ExtMeta.parse(
            """
                /* ==UserStyle==
                @name Dark
                @namespace test
                ==/UserStyle== */
                @-moz-document domain("example.com") {
                    body { color: #eee; }
                }
            """.trimIndent(),
            isStyleHint = true,
        )
        assertEquals(ExtCompat.Verdict.WORKS, ExtCompat.checkScript(okStyle, okStyle.body).verdict)

        val lessStyle = ExtMeta.parse(
            """
                /* ==UserStyle==
                @name LessStyle
                @namespace test
                @preprocessor less
                ==/UserStyle== */
                @-moz-document domain("example.com") {
                    body { color: #eee; }
                }
            """.trimIndent(),
            isStyleHint = true,
        )
        assertEquals(ExtCompat.Verdict.PARTIAL, ExtCompat.checkScript(lessStyle, lessStyle.body).verdict)
    }
}
