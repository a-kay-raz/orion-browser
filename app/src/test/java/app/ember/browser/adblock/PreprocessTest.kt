package app.ember.browser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreprocessTest {
    @Test fun conditions() {
        assertTrue(Lists.evalCond("env_mobile"))
        assertFalse(Lists.evalCond("cap_html_filtering"))
        assertTrue(Lists.evalCond("!cap_html_filtering"))
        assertTrue(Lists.evalCond("env_chromium && !ext_ubol"))
        assertFalse(Lists.evalCond("env_firefox || env_safari"))
        assertTrue(Lists.evalCond("(env_firefox || env_mobile) && !env_safari"))
    }

    @Test fun blocks() {
        val list = """
            a
            !#if env_safari
            safari
            !#else
            notsafari
            !#endif
            !#if env_mobile
            mobile
            !#if cap_html_filtering
            html
            !#endif
            !#endif
            z
        """.trimIndent()
        assertEquals("a\nnotsafari\nmobile\nz\n", Lists.preprocess(list) { null })
    }

    @Test fun adguardOnlyModifiers() {
        // AdGuard-only modifiers in the modifier section: drop the rule whole
        assertTrue(Lists.adguardOnly("||youtube.com^\$app=com.apkpure.aegon"))
        assertTrue(Lists.adguardOnly("||example.com^\$script,cookie=foo"))
        assertTrue(Lists.adguardOnly("@@||example.com^\$network"))
        assertTrue(Lists.adguardOnly("/ads[0-9]+/\$app=com.example"))
        // ",app=" etc. inside the pattern is not a modifier: keep the rule
        assertFalse(Lists.adguardOnly("||example.com/path,app=1.js"))
        assertFalse(Lists.adguardOnly("||example.com/x,cookie=1,network=2"))
        assertFalse(Lists.adguardOnly("/foo,app=bar/"))
        assertFalse(Lists.adguardOnly("||example.com^\$domain=app.example.com"))
        assertFalse(Lists.adguardOnly("||example.com^\$script"))
        // cosmetic / HTML rules are untouched, whatever they contain
        assertFalse(Lists.adguardOnly("example.com##.ad,app=1"))
        assertFalse(Lists.adguardOnly("example.com#\$#.ad { color: red }"))
        assertFalse(Lists.adguardOnly("example.com#%#//scriptlet('x', ',cookie=1')"))
        assertFalse(Lists.adguardOnly("example.com\$\$div[data-x=',app=1']"))
    }

    @Test fun popupRulesLiftedAsDocument() {
        val list = """
            ||ads.example^${'$'}popup
            ||under.example^${'$'}popunder,domain=site.example
            @@||login.example^${'$'}popup,domain=site.example
            *${'$'}popup,domain=spam.example
            ||both.example^${'$'}popup,popunder
            ||all.example^${'$'}all
            /banner[0-9]+/${'$'}popup
            ||plain.example^
            ||script.example^${'$'}script
            ||notpopup.example^${'$'}~popup
            ||path.example/popup,popunder=1
            site.example##.popup
            ! ||comment.example^${'$'}popup
        """.trimIndent()
        assertEquals(
            "||ads.example^${'$'}document\n" +
                "||under.example^${'$'}document,domain=site.example\n" +
                "@@||login.example^${'$'}document,domain=site.example\n" +
                "*${'$'}document,domain=spam.example\n" +
                "||both.example^${'$'}document,document\n" +
                "||all.example^${'$'}document\n" +
                "/banner[0-9]+/${'$'}document\n",
            Lists.popupRules(list),
        )
    }
}
