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
}
