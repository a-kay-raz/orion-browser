package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserCssTest {

    @Test fun parsesVarsAndStylusPreamble() {
        val block = """
            @preprocessor stylus
            @var select cg_theme 'Theme' {
                'Custom': 'custom',
                'GitHub Dark *': 'github-dark',
            }
            @var color cg_bg 'Background' #292929
            @var range cg_fg_sat 'Sat' [0, 0, 100, 0.1, '%']
            @var checkbox cb_color 'Colors' 1
            @var text ui_font 'Font' 'Inter'
        """.trimIndent()
        assertEquals("stylus", UserCss.extractPreprocessor(block))
        val vars = UserCss.parseVars(block)
        assertEquals("github-dark", vars["cg_theme"])
        assertEquals("#292929", vars["cg_bg"])
        assertEquals("0%", vars["cg_fg_sat"])
        assertEquals("1", vars["cb_color"])
        assertEquals("Inter", vars["ui_font"])

        val preamble = UserCss.stylusPreamble(vars)
        assertTrue(preamble.contains("cg_theme = \"github-dark\""))
        assertTrue(preamble.contains("cg_bg = #292929"))
        assertTrue(preamble.contains("cg_fg_sat = 0%"))
    }

    @Test fun splitsMozDocumentAndExtractsRulesCleanly() {
        val css = """
            /* top banner */
            @-moz-document domain('web.whatsapp.com'), regexp('https?://((gist|docs)\\.)?github\\.com(/.*)?') {
              body { background: #111 !important; }
              @media (min-width: 700px) { .a { color: #eee; } }
            }
        """.trimIndent()
        val (matches, includes) = UserCss.extractMozDocRules(css)
        assertEquals(listOf("*://*.web.whatsapp.com/*"), matches)
        assertEquals(listOf("/https?://((gist|docs)\\.)?github\\.com(/.*)?/"), includes)

        val js = UserCss.buildStyleJs(css)
        assertFalse(js.contains("@-moz-document"))
        assertTrue(js.contains("GM_addStyle"))
        assertTrue(js.contains("_h===\"web.whatsapp.com\"||_h.endsWith(\".web.whatsapp.com\")"))
        assertTrue(js.contains("new RegExp"))
        assertTrue(js.contains("__osiris_spa"))
        assertTrue(js.contains(".remove()"))
    }
}
