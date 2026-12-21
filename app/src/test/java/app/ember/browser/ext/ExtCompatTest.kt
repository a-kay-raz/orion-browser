package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtCompatTest {

    @Test fun scanGmCallsDetectsRealRefsAndSkipsCommentsAndInfo() {
        val js = """
            // GM_cookie should be ignored in line comment
            /* GM_download should be ignored in block comment */
            const u = "https://example.com//not-a-comment";
            GM_getValue('a');
            GM.setValue('b', 1);
            console.log(GM_info.script.name, GM.info.version);
        """.trimIndent()
        val found = ExtCompat.scanGmCalls(js)
        assertTrue("GM_getValue" in found)
        assertTrue("GM.setValue" in found)
        assertFalse("GM_cookie" in found)
        assertFalse("GM_download" in found)
        assertFalse("GM_info" in found)
        assertFalse("GM.info" in found)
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
