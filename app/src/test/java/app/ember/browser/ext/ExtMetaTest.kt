package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ExtMetaTest {

    @Test fun parsesUserScriptAndSecurityWarnings() {
        val raw = """
            // ==UserScript==
            // @name         YT Tweaks
            // @version      1.2.3
            // @match        https://*.youtube.com/watch*
            // @exclude-match https://music.youtube.com/*
            // @run-at       document-end
            // @noframes
            // @grant        GM_getValue
            // @grant        GM_cookie
            // @connect      *
            // @require      http://insecure.example/lib.js
            // @require      https://cdn.example/lib.js#sha256=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
            // ==/UserScript==
            console.log('hi');
        """.trimIndent()
        val m = ExtMeta.parse(raw)
        assertEquals("userscript", m.kind)
        assertEquals("YT Tweaks", m.name)
        assertEquals("document-end", m.runAt)
        assertTrue(m.noFrames)
        assertFalse(m.runsInPageWorld)
        assertEquals(1, m.requires.size)
        assertEquals("https://cdn.example/lib.js", m.requires[0].url)
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", m.requires[0].expectedSha256)
        assertTrue(m.warnings.any { "non-HTTPS" in it })
        assertTrue(m.warnings.any { "Unsupported @grant: GM_cookie" in it })
        assertTrue(m.warnings.any { "@connect *" in it })
    }

    @Test fun originRulesAndUrlMatchingRespectExcludes() {
        assertEquals(setOf("http://*.youtube.com", "https://*.youtube.com"), ExtMeta.originRulesFor(listOf("*://*.youtube.com/watch*"), emptyList()))
        assertEquals(setOf("*"), ExtMeta.originRulesFor(listOf("https://*.google.*/*"), emptyList()))

        val m = listOf("https://*.example.com/app/*")
        val em = listOf("https://admin.example.com/*")
        val ex = listOf("*logout*")
        assertTrue(ExtMeta.matchesUrl("https://app.example.com/app/home", m, emptyList(), ex, em))
        assertFalse(ExtMeta.matchesUrl("https://admin.example.com/app/home", m, emptyList(), ex, em))
        assertFalse(ExtMeta.matchesUrl("https://app.example.com/app/logout", m, emptyList(), ex, em))
    }

    @Test fun ssrfBlocksPrivateAndMappedRanges() {
        val blocked = listOf(
            "127.0.0.1", "0.0.0.1", "10.1.2.3", "100.64.0.1",
            "172.16.5.1", "192.168.1.50", "169.254.169.254",
            "::1", "::", "fc00::1", "fd12:3456::1", "fe80::1",
        )
        for (ip in blocked) {
            assertTrue("Should block $ip", ExtMeta.isBlockedIp(InetAddress.getByName(ip).address))
        }
        // Raw IPv4-mapped IPv6 bytes (::ffff:127.0.0.1 and ::ffff:10.0.0.1)
        val mappedLoop = ByteArray(16).apply { this[10] = 0xFF.toByte(); this[11] = 0xFF.toByte(); this[12] = 127; this[15] = 1 }
        val mappedLan = ByteArray(16).apply { this[10] = 0xFF.toByte(); this[11] = 0xFF.toByte(); this[12] = 10; this[15] = 5 }
        assertTrue(ExtMeta.isBlockedIp(mappedLoop))
        assertTrue(ExtMeta.isBlockedIp(mappedLan))

        assertFalse(ExtMeta.isBlockedIp(InetAddress.getByName("8.8.8.8").address))
        assertFalse(ExtMeta.isBlockedIp(InetAddress.getByName("2606:4700:4700::1111").address))
    }

    @Test fun virtualOriginPathCanonicalizerRejectsTraversal() {
        val allow = listOf("res_*.png", "icons/*")
        assertEquals("res_0_abc.png", ExtMeta.safeAssetRelPath("/res_0_abc.png", allow))
        assertEquals("icons/logo.svg", ExtMeta.safeAssetRelPath("icons/logo.svg", allow))
        assertNull(ExtMeta.safeAssetRelPath("/../script.user.js", allow))
        assertNull(ExtMeta.safeAssetRelPath("/icons/../../x.png", allow))
        assertNull(ExtMeta.safeAssetRelPath("/icons/%2e%2e/x.png", allow))
        assertNull(ExtMeta.safeAssetRelPath("/icons\\x.png", allow))
        assertNull(ExtMeta.safeAssetRelPath("/script.user.js", allow))
    }

    @Test fun storageSnapshotRespectsByteCap() {
        val big = "\"${"a".repeat(200)}\""
        val entries = (1..10).associate { "k$it" to big }
        val (json, trunc) = ExtMeta.capStorageSnapshot(entries, maxBytes = 600)
        assertTrue(trunc)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= 600)
    }

    @Test fun wrapperIsolatesSecretAndChecksReadyStateBeforeDomContentLoaded() {
        val spec = ExtMeta.WrapperSpec(
            id = "ext1", secret = "TOP_SECRET_999", name = "Test", version = "1.0", namespace = "ns",
            matches = listOf("https://example.com/*"), includes = emptyList(), excludes = emptyList(), excludeMatches = emptyList(),
            runAt = "document-end", noFrames = true, grants = listOf("GM_getValue", "GM_addStyle"),
            connects = emptyList(), resources = emptyMap(), initSnapshotJson = "{}", initTruncated = false,
            codeWithRequires = "window.__ran = GM_getValue('x', 42);",
        )
        val js = ExtMeta.buildScriptBundle("_bridge99", deleteFromWindow = true, specs = listOf(spec))
        val userIdx = js.indexOf("window.__ran = GM_getValue")
        val secIdx = js.indexOf("TOP_SECRET_999")
        val readyIdx = js.indexOf("isReady()")
        val dclIdx = js.indexOf("'DOMContentLoaded'")
        assertTrue(userIdx > 0 && secIdx > userIdx) // user function sits before & outside runtime closure containing secret
        assertTrue(js.contains("delete w[\"_bridge99\"]"))
        assertTrue(readyIdx in 1 until dclIdx)
    }
}
