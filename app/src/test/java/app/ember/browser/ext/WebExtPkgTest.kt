package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WebExtPkgTest {

    private fun makeZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun wrapCrx3(zip: ByteArray, headerBytes: ByteArray = ByteArray(16) { 7 }): ByteArray {
        val bb = ByteBuffer.allocate(12 + headerBytes.size + zip.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Cr24".toByteArray(Charsets.US_ASCII))
        bb.putInt(3)
        bb.putInt(headerBytes.size)
        bb.put(headerBytes)
        bb.put(zip)
        return bb.array()
    }

    private fun wrapCrx2(zip: ByteArray): ByteArray {
        val pub = ByteArray(8) { 1 }
        val sig = ByteArray(12) { 2 }
        val bb = ByteBuffer.allocate(16 + pub.size + sig.size + zip.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Cr24".toByteArray(Charsets.US_ASCII))
        bb.putInt(2)
        bb.putInt(pub.size)
        bb.putInt(sig.size)
        bb.put(pub)
        bb.put(sig)
        bb.put(zip)
        return bb.array()
    }

    @Test fun stripsCrx3Crx2AndPassesRawZip() {
        val zip = makeZip(mapOf("manifest.json" to """{"manifest_version":3,"name":"Test","version":"1.0"}"""))
        assertTrue(WebExtPkg.stripCrxHeader(zip).contentEquals(zip))
        assertTrue(WebExtPkg.stripCrxHeader(wrapCrx3(zip)).contentEquals(zip))
        assertTrue(WebExtPkg.stripCrxHeader(wrapCrx2(zip)).contentEquals(zip))

        try {
            WebExtPkg.stripCrxHeader("not-a-package".toByteArray())
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // ok
        }
    }

    @Test fun blocksZipSlipTraversal() {
        val evilZip = makeZip(mapOf("../escape.js" to "alert(1)"))
        val tmp = Files.createTempDirectory("osiris_zipslip").toFile()
        try {
            try {
                WebExtPkg.extractZip(evilZip, tmp)
                fail("Expected SecurityException on zip-slip")
            } catch (_: SecurityException) {
                // ok
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test fun parsesMv3ManifestWithLocalesAndDnr() {
        val zip = makeZip(
            mapOf(
                "manifest.json" to """
                    {
                      "manifest_version": 3,
                      "name": "__MSG_extName__",
                      "version": "4.9.100",
                      "description": "__MSG_extDesc__",
                      "default_locale": "en",
                      "permissions": ["storage", "alarms"],
                      "host_permissions": ["https://*.youtube.com/*"],
                      "background": { "service_worker": "bg/sw.js", "type": "module" },
                      "action": { "default_popup": "ui/popup.html", "default_title": "__MSG_extName__" },
                      "icons": { "48": "icons/48.png", "128": "icons/128.png" },
                      "content_scripts": [
                        {
                          "matches": ["https://*.youtube.com/*"],
                          "js": ["content/main.js"],
                          "css": ["content/style.css"],
                          "run_at": "document_start",
                          "world": "MAIN"
                        }
                      ],
                      "web_accessible_resources": [
                        { "resources": ["assets/*.svg"], "matches": ["https://*.youtube.com/*"] }
                      ],
                      "declarative_net_request": {
                        "rule_resources": [
                          { "id": "ruleset_1", "enabled": true, "path": "rules.json" }
                        ]
                      }
                    }
                """.trimIndent(),
                "_locales/en/messages.json" to """
                    {
                      "extName": { "message": "SponsorBlock" },
                      "extDesc": { "message": "Skip sponsor segments" }
                    }
                """.trimIndent(),
                "rules.json" to """
                    [
                      { "id": 1, "action": { "type": "block" }, "condition": { "urlFilter": "||ads.example.com^" } }
                    ]
                """.trimIndent(),
            ),
        )
        val tmp = Files.createTempDirectory("osiris_mv3").toFile()
        try {
            WebExtPkg.extractZip(WebExtPkg.stripCrxHeader(wrapCrx3(zip)), tmp)
            val res = WebExtPkg.parseAndValidate(tmp, storeId = "mnjggcdmjocbbbhaepdhchncahnbgone")
            assertTrue(res is WebExtPkg.ParseResult.Accepted)
            val acc = res as WebExtPkg.ParseResult.Accepted
            val m = acc.manifest
            assertEquals(3, m.manifestVersion)
            assertEquals("SponsorBlock", m.name)
            assertEquals("Skip sponsor segments", m.description)
            assertEquals("icons/128.png", m.iconPath)
            assertEquals("bg/sw.js", m.background?.serviceWorker)
            assertTrue(m.background?.isModule == true)
            assertEquals("ui/popup.html", m.action?.defaultPopup)
            assertEquals(1, m.contentScripts.size)
            assertEquals("MAIN", m.contentScripts[0].world)
            assertEquals(listOf("https://*.youtube.com/*"), m.hostPermissions)
            assertEquals(1, m.dnrRulesets.size)
            assertTrue(acc.warnings.none { it.contains("alarms") })

            assertTrue(WebExtPkg.isWebAccessible("assets/icon.svg", "https://www.youtube.com/watch?v=1", m.webAccessible))
            assertFalse(WebExtPkg.isWebAccessible("assets/icon.svg", "https://evil.example/", m.webAccessible))
            assertFalse(WebExtPkg.isWebAccessible("bg/sw.js", "https://www.youtube.com/", m.webAccessible))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test fun parsesMv2AndRejectsUnsupportedApis() {
        val goodMv2 = makeZip(
            mapOf(
                "manifest.json" to """
                    {
                      "manifest_version": 2,
                      "name": "Dark Reader",
                      "version": "4.9",
                      "permissions": ["storage", "<all_urls>"],
                      "background": { "scripts": ["background/index.js"] },
                      "browser_action": { "default_popup": "ui/popup/index.html" },
                      "web_accessible_resources": ["inject/fallback.css"]
                    }
                """.trimIndent(),
            ),
        )
        val badMv2 = makeZip(
            mapOf(
                "manifest.json" to """
                    {
                      "manifest_version": 2,
                      "name": "Cookie Debugger",
                      "version": "1.0",
                      "permissions": ["webRequestBlocking", "debugger", "cookies"],
                      "devtools_page": "devtools.html"
                    }
                """.trimIndent(),
            ),
        )
        val tmp1 = Files.createTempDirectory("osiris_mv2_ok").toFile()
        val tmp2 = Files.createTempDirectory("osiris_mv2_bad").toFile()
        try {
            WebExtPkg.extractZip(goodMv2, tmp1)
            val ok = WebExtPkg.parseAndValidate(tmp1)
            assertTrue(ok is WebExtPkg.ParseResult.Accepted)
            val m = (ok as WebExtPkg.ParseResult.Accepted).manifest
            assertEquals(2, m.manifestVersion)
            assertEquals(listOf("<all_urls>"), m.hostPermissions)
            assertEquals(listOf("background/index.js"), m.background?.scripts)
            assertNotNull(m.action?.defaultPopup)
            assertTrue(WebExtPkg.isWebAccessible("inject/fallback.css", "https://any.example/", m.webAccessible))

            // Formerly hard-rejected permissions now install with partial-support warnings.
            WebExtPkg.extractZip(badMv2, tmp2)
            val acc = WebExtPkg.parseAndValidate(tmp2)
            assertTrue(acc is WebExtPkg.ParseResult.Accepted)
            val warnings = (acc as WebExtPkg.ParseResult.Accepted).warnings
            assertTrue(warnings.any { it.contains("webRequestBlocking") })
            assertTrue(warnings.any { it.contains("debugger") })
            assertTrue(warnings.any { it.contains("devtools_page") })
        } finally {
            tmp1.deleteRecursively()
            tmp2.deleteRecursively()
        }
    }

    @Test fun parsesStablePackageIdentity() {
        val geckoZip = makeZip(mapOf(
            "manifest.json" to """{"manifest_version":3,"name":"G","version":"1",
              "browser_specific_settings":{"gecko":{"id":"g@example.org"}}}""",
        ))
        val keyZip = makeZip(mapOf(
            "manifest.json" to """{"manifest_version":3,"name":"K","version":"1",
              "key":"AQID"}""",
        ))
        val tmp1 = Files.createTempDirectory("osiris_gecko_id").toFile()
        val tmp2 = Files.createTempDirectory("osiris_key_id").toFile()
        try {
            WebExtPkg.extractZip(geckoZip, tmp1)
            val g = (WebExtPkg.parseAndValidate(tmp1) as WebExtPkg.ParseResult.Accepted).manifest
            assertEquals("gecko:g@example.org", g.identityId)
            val roundTrip = WebExtPkg.fromManifestJson(WebExtPkg.toManifestJson(g))
            assertEquals("gecko:g@example.org", roundTrip?.identityId)

            WebExtPkg.extractZip(keyZip, tmp2)
            val k = (WebExtPkg.parseAndValidate(tmp2) as WebExtPkg.ParseResult.Accepted).manifest
            assertTrue(k.identityId!!.startsWith("chrome:"))
            assertEquals(39, k.identityId!!.length)
        } finally {
            tmp1.deleteRecursively()
            tmp2.deleteRecursively()
        }
    }

    @Test fun isPackageNameDetectsAmoXpiAndCwsCrx() {
        assertTrue(WebExtPkg.isPackageName("https://addons.mozilla.org/firefox/downloads/file/123/darkreader-4.9.100.xpi?src=dp-btn-primary"))
        assertTrue(WebExtPkg.isPackageName("https://clients2.google.com/service/update2/crx?response=redirect&x=id%3Deimadpbcbfnmbkopoojfekhnkhdbieeh%26uc"))
        assertTrue(WebExtPkg.isPackageName("extension.zip"))
        assertFalse(WebExtPkg.isPackageName("https://greasyfork.org/scripts/123/code/script.user.js"))
        assertFalse(WebExtPkg.isPackageName("https://userstyles.world/api/style/99.user.css"))
    }
}
