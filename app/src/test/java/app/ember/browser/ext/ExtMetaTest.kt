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
        assertEquals(
            setOf("http://youtube.com", "http://*.youtube.com", "https://youtube.com", "https://*.youtube.com"),
            ExtMeta.originRulesFor(listOf("*://*.youtube.com/watch*"), emptyList()),
        )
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
        val readyIdx = js.indexOf("if(!isReady()){")
        val dclIdx = js.lastIndexOf("'DOMContentLoaded'")
        assertTrue(userIdx > 0 && secIdx > userIdx) // user function sits before & outside runtime closure containing secret
        assertTrue(js.contains("delete w[\"_bridge99\"]"))
        assertTrue(readyIdx in 1 until dclIdx)
        assertTrue(js.contains("if(d.readyState==='loading')_dael('DOMContentLoaded',attach"))
        assertTrue(js.contains("var p=d.head||d.documentElement;"))
        assertTrue(js.contains("if(p){p.appendChild(s)"))
    }

    @Test fun pathScopedMatchPermitsNonHelloRpcsUsingStoredUrl() {
        val m = listOf("https://www.youtube.com/watch*")
        assertTrue(ExtMeta.isRpcOriginPermitted("hello", "https://www.youtube.com", "https://www.youtube.com/watch?v=abc", null, null, m, emptyList(), emptyList(), emptyList()))
        assertFalse(ExtMeta.isRpcOriginPermitted("hello", "https://www.youtube.com", "https://www.youtube.com/", null, null, m, emptyList(), emptyList(), emptyList()))
        // Non-hello RPCs don't pass args.url; storedPageUrl must authorize them while rejecting other origins
        assertTrue(ExtMeta.isRpcOriginPermitted("storage.set", "https://www.youtube.com", null, "https://www.youtube.com/watch?v=abc", "https://www.youtube.com", m, emptyList(), emptyList(), emptyList()))
        assertFalse(ExtMeta.isRpcOriginPermitted("storage.set", "https://evil.example", null, "https://www.youtube.com/watch?v=abc", "https://www.youtube.com", m, emptyList(), emptyList(), emptyList()))
    }

    @Test fun connectPolicyEnforcesSelfDomainSubdomainAndWildcard() {
        val page = "https://www.youtube.com/watch?v=1"
        assertTrue(ExtMeta.isConnectAllowed("https://www.youtube.com/api", page, emptyList()))
        assertFalse(ExtMeta.isConnectAllowed("https://sponsor.ajay.app/api", page, emptyList()))
        assertTrue(ExtMeta.isConnectAllowed("https://api.sponsor.ajay.app/v1", page, listOf("ajay.app")))
        assertFalse(ExtMeta.isConnectAllowed("https://badajay.app/v1", page, listOf("ajay.app")))
        assertTrue(ExtMeta.isConnectAllowed("http://cdn.any.org/x", page, listOf("*")))
        assertFalse(ExtMeta.isConnectAllowed("file:///etc/passwd", page, listOf("*")))
    }

    @Test fun userScriptUrlDetectsRawAndExcludesGithubBlob() {
        assertTrue(ExtMeta.isUserScriptUrl("https://greasyfork.org/scripts/123-foo/code/Foo.user.js"))
        assertTrue(ExtMeta.isUserScriptUrl("https://raw.githubusercontent.com/user/repo/main/foo.user.css"))
        assertTrue(ExtMeta.isUserScriptUrl("https://github.com/user/repo/raw/main/foo.user.js"))
        assertFalse(ExtMeta.isUserScriptUrl("https://github.com/user/repo/blob/main/foo.user.js"))
        assertFalse(ExtMeta.isUserScriptUrl("http://greasyfork.org/scripts/123/foo.user.js"))
        assertFalse(ExtMeta.isUserScriptUrl("https://example.com/app.js"))
    }

    @Test fun opaqueAndNonHttpOriginsAreRejected() {
        val all = listOf("<all_urls>", "*://*/*")
        assertFalse(ExtMeta.isRpcOriginPermitted("hello", "null", "https://example.com/", null, null, all, emptyList(), emptyList(), emptyList()))
        assertFalse(ExtMeta.isRpcOriginPermitted("hello", "file://", "file:///etc/passwd", null, null, all, emptyList(), emptyList(), emptyList()))
        assertFalse(ExtMeta.isRpcOriginPermitted("storage.set", "orion://settings", null, null, null, all, emptyList(), emptyList(), emptyList()))
        assertTrue(ExtMeta.isRpcOriginPermitted("hello", "https://example.com", "https://example.com/a", null, null, all, emptyList(), emptyList(), emptyList()))
    }

    @Test fun crossOriginRedirectStripsCredentialsAndConvertsMethods() {
        val hdrs = linkedMapOf(
            "Authorization" to "Bearer secret",
            "proxy-authorization" to "Basic abc",
            "Cookie" to "sid=1",
            "X-Custom" to "keep",
        )
        ExtMeta.stripCrossOriginHeaders(hdrs, "https://a.com:443/1", "https://a.com/2")
        assertEquals(4, hdrs.size)

        ExtMeta.stripCrossOriginHeaders(hdrs, "https://a.com:443/1", "https://b.com/2")
        assertEquals(mapOf("X-Custom" to "keep"), hdrs)

        val hdrs2 = linkedMapOf("Authorization" to "x", "X-Ok" to "1")
        ExtMeta.stripCrossOriginHeaders(hdrs2, "https://a.com/1", "https://a.com:8443/2")
        assertEquals(mapOf("X-Ok" to "1"), hdrs2)

        assertEquals("GET" to null, ExtMeta.redirectMethodAndBody(303, "POST", "body"))
        assertEquals("GET" to null, ExtMeta.redirectMethodAndBody(303, "PUT", "body"))
        assertEquals("GET" to null, ExtMeta.redirectMethodAndBody(301, "POST", "body"))
        assertEquals("GET" to null, ExtMeta.redirectMethodAndBody(302, "POST", "body"))
        assertEquals("PUT" to "body", ExtMeta.redirectMethodAndBody(302, "PUT", "body"))
        assertEquals("POST" to "body", ExtMeta.redirectMethodAndBody(307, "POST", "body"))
        assertEquals("POST" to "body", ExtMeta.redirectMethodAndBody(308, "POST", "body"))
    }

    @Test fun storageQuotasEnforceKeyValueAndTotalLimits() {
        val okKey = "k".repeat(512)
        val tooLongKey = "k".repeat(513)
        ExtMeta.validateKeyValueQuota(okKey, "\"ok\"")
        assertTrue(runCatching { ExtMeta.validateKeyValueQuota(tooLongKey, "\"ok\"") }.isFailure)

        val maxVal = "\"${"x".repeat(256 * 1024 - 2)}\""
        assertEquals(256 * 1024, maxVal.toByteArray(Charsets.UTF_8).size)
        ExtMeta.validateKeyValueQuota("k", maxVal)
        assertTrue(runCatching { ExtMeta.validateKeyValueQuota("k", maxVal + "x") }.isFailure)

        val map = LinkedHashMap<String, String>()
        val chunk = "\"${"a".repeat(250 * 1024)}\"" // ~256 KB
        repeat(20) { i -> map["c$i"] = chunk }
        // 20 * ~256,002 bytes > 5 MB if adding one more large chunk, while overwriting an existing key succeeds cleanly
        ExtMeta.validateInMemoryStorageQuota(map, "c0", chunk)
        assertTrue(runCatching { ExtMeta.validateInMemoryStorageQuota(map, "overflow", chunk) }.isFailure)
    }

    @Test fun apexOriginRulesEmptyPathMatchCaseInsensitiveIncludeAndStandardGrants() {
        val rules = ExtMeta.originRulesFor(listOf("*://*.web.whatsapp.com/*"), emptyList())
        assertTrue("https://web.whatsapp.com" in rules)
        assertTrue("https://*.web.whatsapp.com" in rules)
        assertTrue("http://web.whatsapp.com" in rules)
        assertTrue("http://*.web.whatsapp.com" in rules)

        assertTrue(ExtMeta.matchPattern("*://github.com/*", "https://github.com"))
        assertTrue(ExtMeta.includePattern("https://www.tikTok.com/*", "https://www.tiktok.com/@user/video/1"))
        assertTrue("GM_download" in ExtMeta.SUPPORTED_GRANTS)
        assertTrue("GM_notification" in ExtMeta.SUPPORTED_GRANTS)
        assertTrue("GM_log" in ExtMeta.SUPPORTED_GRANTS)
        assertTrue("GM.xmlhttpRequest" in ExtMeta.SUPPORTED_GRANTS)
    }

    @Test fun downloadAndNotifySanitizersBlockBadUrlsTraversalAndSpamText() {
        assertTrue(ExtMeta.isHttpUrl("https://example.com/v.mp4"))
        assertTrue(ExtMeta.isHttpUrl("http://cdn.example.com/v.mp4"))
        assertFalse(ExtMeta.isHttpUrl("file:///etc/passwd"))
        assertFalse(ExtMeta.isHttpUrl("content://media/1"))
        assertFalse(ExtMeta.isHttpUrl("javascript:alert(1)"))
        assertFalse(ExtMeta.isHttpUrl("https://"))

        assertEquals("evil.mp4", ExtMeta.sanitizeDownloadFilename("../../secret/evil.mp4"))
        assertEquals("clip.mp4", ExtMeta.sanitizeDownloadFilename("dir\\..\\clip.mp4"))
        assertEquals("foobar.mp4", ExtMeta.sanitizeDownloadFilename("foo..bar.mp4"))
        assertEquals(null, ExtMeta.sanitizeDownloadFilename("../.."))

        assertEquals("Hello world", ExtMeta.sanitizeNotifyText("Hello\n\t  world", 60))
        val capped = ExtMeta.sanitizeNotifyText("x".repeat(200), 140)
        assertEquals(140, capped.length)
        assertTrue(capped.endsWith("…"))
    }

    @Test fun grantNoneAndOmittedGrantRunInPageWorldUnlessStyleOrContent() {
        val noGrant = ExtMeta.parse("// ==UserScript==\n// @name A\n// @match https://x.com/*\n// ==/UserScript==\n")
        assertTrue(noGrant.runsInPageWorld)

        val grantNone = ExtMeta.parse("// ==UserScript==\n// @name B\n// @grant none\n// ==/UserScript==\n")
        assertTrue(grantNone.runsInPageWorld)

        val contentForced = ExtMeta.parse("// ==UserScript==\n// @name C\n// @grant none\n// @inject-into content\n// ==/UserScript==\n")
        assertFalse(contentForced.runsInPageWorld)

        val gmGrant = ExtMeta.parse("// ==UserScript==\n// @name D\n// @grant GM_xmlhttpRequest\n// ==/UserScript==\n")
        assertFalse(gmGrant.runsInPageWorld)

        val userStyle = ExtMeta.parse("/* ==UserStyle==\n@name S\n==/UserStyle== */\nbody{}")
        assertFalse(userStyle.runsInPageWorld)
    }

    @Test fun preHelloHttpFetchUsesEnvelopePageUrlNotTargetUrl() {
        val m = listOf("https://www.youtube.com/watch*")
        assertTrue(
            ExtMeta.isRpcOriginPermitted(
                op = "http.fetch",
                originStr = "https://www.youtube.com",
                argsUrl = "https://sponsor.ajay.app/api/skipSegments",
                storedPageUrl = null,
                storedOrigin = null,
                matches = m,
                includes = emptyList(),
                excludes = emptyList(),
                excludeMatches = emptyList(),
                pageUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ),
        )
        assertFalse(
            ExtMeta.isRpcOriginPermitted(
                op = "http.fetch",
                originStr = "https://evil.example",
                argsUrl = "https://www.youtube.com/watch?v=1",
                storedPageUrl = null,
                storedOrigin = null,
                matches = m,
                includes = emptyList(),
                excludes = emptyList(),
                excludeMatches = emptyList(),
                pageUrl = "https://www.youtube.com/watch?v=1",
            ),
        )
    }

    @Test fun xhrWrapperResolvesRelativeUrlsEchoesContextHandlesDocumentAndSpaHooks() {
        val spec = ExtMeta.WrapperSpec(
            id = "e2", secret = "SEC2", name = "XhrTest", version = "1", namespace = "ns",
            matches = listOf("https://www.youtube.com/watch*"), includes = emptyList(),
            excludes = emptyList(), excludeMatches = emptyList(), runAt = "document-start",
            noFrames = true, grants = listOf("GM_xmlhttpRequest", "GM.xmlHttpRequest"),
            connects = emptyList(), resources = emptyMap(), initSnapshotJson = "{}", initTruncated = false,
            codeWithRequires = "GM_xmlhttpRequest({url:'/api'});",
        )
        val js = ExtMeta.buildScriptBundle("_b2", deleteFromWindow = false, specs = listOf(spec))
        assertTrue(js.contains("new _URL(String(d0&&d0.url||''),w.location.href).href"))
        assertTrue(js.contains("r.context=ctx"))
        assertTrue(js.contains("new _DP().parseFromString"))
        assertTrue(js.contains("msg.pageUrl=pu"))
        assertTrue(js.contains("_watchSpa("))
        assertTrue(js.contains("if(rejectOnErr||!(d0&&(d0.onerror||(isTo&&d0.ontimeout))))throw e"))

        val page = "https://www.youtube.com/watch?v=1"
        assertFalse(ExtMeta.isConnectAllowed("https://api.other.org/v1", page, emptyList()))
        assertTrue(ExtMeta.isConnectAllowed("https://api.other.org/v1", page, emptyList(), setOf("api.other.org")))
    }

    @Test fun checkWrappedSocketRejectsBlockedInetAddressesAndChecksPinnedIp() {
        val pinned = InetAddress.getByName("93.184.216.34")
        val sameSocket = object : java.net.Socket() {
            override fun getInetAddress(): InetAddress = pinned
        }
        assertTrue(ExtMeta.checkWrappedSocket(sameSocket, pinned))

        val otherPublic = object : java.net.Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getByName("1.1.1.1")
        }
        assertFalse(ExtMeta.checkWrappedSocket(otherPublic, pinned))

        var closed = false
        val loopbackSocket = object : java.net.Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getByName("127.0.0.1")
            override fun close() { closed = true }
        }
        assertTrue(runCatching { ExtMeta.checkWrappedSocket(loopbackSocket, pinned) }.isFailure)
        assertTrue(closed)

        var closedLan = false
        val lanSocket = object : java.net.Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getByName("10.0.0.5")
            override fun close() { closedLan = true }
        }
        assertTrue(runCatching { ExtMeta.checkWrappedSocket(lanSocket, pinned) }.isFailure)
        assertTrue(closedLan)
    }

    @Test fun bgAndPopupTabIdsDoNotCollideAndRouteIncognitoSpanning() {
        val bgId = ExtMeta.BG_HOST_TAB_ID
        val p1 = ExtMeta.nextPopupTabId()
        val p2 = ExtMeta.nextPopupTabId()
        assertTrue(p1 < bgId && p2 < bgId && p1 != p2)

        val map = linkedMapOf(
            "bg" to bgId,
            "pop1" to p1,
            "pop2" to p2,
        )
        ExtMeta.pruneProxiesByTab(map, p1) { it }
        assertTrue("Background proxy must survive popup prune", "bg" in map)
        assertFalse("Pop1 proxy must be removed", "pop1" in map)
        assertTrue("Pop2 proxy must survive pop1 prune", "pop2" in map)

        // Spanning background communication & tab metadata visibility
        assertTrue(ExtMeta.canRouteRuntimeMessage(p1, true, bgId, false, allowIncognito = true))
        assertFalse(ExtMeta.canRouteRuntimeMessage(p1, true, bgId, false, allowIncognito = false))
        assertFalse(ExtMeta.canRouteRuntimeMessage(p1, true, p2, false, allowIncognito = true))
        assertTrue(ExtMeta.canAccessTabMetadata("https://app.example.com/a", listOf("tabs"), emptyList()))
        assertTrue(ExtMeta.canAccessTabMetadata("https://app.example.com/a", emptyList(), listOf("https://*.example.com/*")))
        assertFalse(ExtMeta.canAccessTabMetadata("https://secret.other.com/", emptyList(), listOf("https://*.example.com/*")))
    }

    @Test fun wxFetchHeaderSanitizationAndCrossOriginRedirectStripping() {
        assertTrue(ExtMeta.isAllowedHttpMethod("GET"))
        assertTrue(ExtMeta.isAllowedHttpMethod("post"))
        assertFalse(ExtMeta.isAllowedHttpMethod("TRACE"))

        val headers = ExtMeta.sanitizeRequestHeaders(
            mapOf(
                "Host" to "evil.com",
                "Connection" to "keep-alive",
                "Content-Length" to "999",
                "Transfer-Encoding" to "chunked",
                "Authorization" to "Bearer tok",
                "Cookie" to "a=1",
                "X-Custom" to "ok",
            ),
        )
        assertFalse("Host" in headers)
        assertFalse("Connection" in headers)
        assertFalse("Content-Length" in headers)
        assertFalse("Transfer-Encoding" in headers)
        assertEquals("Bearer tok", headers["Authorization"])

        ExtMeta.stripCrossOriginHeaders(headers, "https://api.one.com/v1", "https://cdn.two.com/data")
        assertFalse("Authorization" in headers)
        assertFalse("Cookie" in headers)
        assertEquals("ok", headers["X-Custom"])
    }

    @Test fun incognitoConnectDecisionsNeverPersistToDisk() {
        val disk = LinkedHashMap<String, Boolean>()
        val incog = LinkedHashMap<String, Boolean>()
        val diskSet: (String, String, Boolean) -> Unit = { id, h, v -> disk["$id:$h"] = v }
        val diskGet: (String, String) -> Boolean? = { id, h -> disk["$id:$h"] }

        ExtMeta.writeConnectDecision("ext1", "incog.example", true, incognito = true, incogMap = incog, diskSet = diskSet)
        assertTrue(disk.isEmpty())
        assertEquals(true, ExtMeta.readConnectDecision("ext1", "incog.example", incognito = true, incogMap = incog, diskGet = diskGet))
        assertNull(ExtMeta.readConnectDecision("ext1", "incog.example", incognito = false, incogMap = incog, diskGet = diskGet))

        incog.clear()
        assertNull(ExtMeta.readConnectDecision("ext1", "incog.example", incognito = true, incogMap = incog, diskGet = diskGet))
    }
    @Test fun wxStorageQuotasMatchChromeAreas() {
        assertEquals(Triple(102_400, 8_192, 512), ExtMeta.wxStorageQuota("sync"))
        assertEquals(Triple(10 * 1024 * 1024, 4 * 1024 * 1024, 100_000), ExtMeta.wxStorageQuota("local"))
        assertEquals(ExtMeta.wxStorageQuota("local"), ExtMeta.wxStorageQuota("session"))
        // A >256 KB local item (common for filter lists) now fits; sync per-item still caps.
        val big = "\"" + "a".repeat(300_000) + "\""
        ExtMeta.validateInMemoryStorageQuota(emptyMap(), "rules", big, 10 * 1024 * 1024, 4 * 1024 * 1024, 100_000)
        try {
            ExtMeta.validateInMemoryStorageQuota(emptyMap(), "rules", big, 102_400, 8_192, 512)
            org.junit.Assert.fail("Expected sync quota failure")
        } catch (_: IllegalArgumentException) {
            // ok
        }
    }

    @Test fun virtualAssetCallerValidatesOriginAndRefererFallback() {
        val own = "https://ext1.ext.osiris.invalid"
        val m = listOf("https://*.example.com/*")
        val ex = listOf("https://blocked.example.com/*")

        // Concrete Origin matched: allow and echo exact Origin (never "*")
        assertEquals(
            true to "https://app.example.com",
            ExtMeta.checkVirtualAssetCaller("https://app.example.com", null, own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            true to own,
            ExtMeta.checkVirtualAssetCaller(own, null, own, m, emptyList(), emptyList(), ex),
        )
        // Bad Origin rejects even if Referer matches
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller("https://evil.test", "https://app.example.com/page", own, m, emptyList(), emptyList(), ex),
        )
        // CRLF in Origin rejected
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller("https://app.example.com\r\nX-Inject: 1", null, own, m, emptyList(), emptyList(), ex),
        )
        // Missing or "null" Origin falls back to Referer validation without emitting ACAO
        assertEquals(
            true to null,
            ExtMeta.checkVirtualAssetCaller(null, "https://app.example.com/page", own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            true to null,
            ExtMeta.checkVirtualAssetCaller("null", own + "/res.png", own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller(null, "https://blocked.example.com/page", own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller(null, "https://evil.test/page", own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller(null, null, own, m, emptyList(), emptyList(), ex),
        )
        assertEquals(
            false to null,
            ExtMeta.checkVirtualAssetCaller("null", null, own, m, emptyList(), emptyList(), ex),
        )
    }

    @Test
    fun storageSnapshotValidatesJsonAndScriptUsesNullProtoMaps() {
        assertTrue(ExtMeta.isValidJsonValue("null"))
        assertTrue(ExtMeta.isValidJsonValue("true"))
        assertTrue(ExtMeta.isValidJsonValue("-12.34e+2"))
        assertTrue(ExtMeta.isValidJsonValue("""{"a":[1,"x",{"b":false}]}"""))
        assertFalse(ExtMeta.isValidJsonValue("1};alert(1);//"))
        assertFalse(ExtMeta.isValidJsonValue("""{"a":}"""))
        assertFalse(ExtMeta.isValidJsonValue("01"))
        assertFalse(ExtMeta.isValidJsonValue("".padStart(70, '[') + "".padStart(70, ']')))

        val (snap, _) = ExtMeta.capStorageSnapshot(mapOf("ok" to "42", "bad" to "1});alert(1)//"))
        assertEquals("""{"ok":42,"bad":null}""", snap)

        val spec = ExtMeta.WrapperSpec(
            id = "e1", secret = "SEC1", name = "Test", version = "1", namespace = "ns",
            matches = listOf("https://example.com/*"), includes = emptyList(),
            excludes = emptyList(), excludeMatches = emptyList(), runAt = "document-start",
            noFrames = true, grants = listOf("GM_getValue"),
            connects = emptyList(), resources = emptyMap(), initSnapshotJson = "{}", initTruncated = false,
            codeWithRequires = "",
        )
        val js = ExtMeta.buildScriptBundle("_bridge", deleteFromWindow = true, specs = listOf(spec))
        assertTrue(js.contains("_pending=_OC(null),_bySec=_OC(null)"))
        assertTrue(js.contains("var msg=_OC(null);msg.id=id;msg.sec=sec"))
        assertTrue(js.contains("vlis=_OC(null),mSeq=1,mCmds=_OC(null)"))
        assertTrue(js.contains("var gSet=_OC(null)"))
    }
}
