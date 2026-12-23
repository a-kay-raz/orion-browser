package app.ember.browser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdblockHelpersTest {

    @Test
    fun resolveSourceUrlPrefersHttpRefererThenPageThenRequest() {
        assertEquals(
            "https://embed.example/player",
            Lists.resolveSourceUrl(
                referer = "https://embed.example/player#frag",
                pageUrl = "https://movie.example/watch",
                reqUrl = "https://ads.example/pop.js",
            ),
        )
        assertEquals(
            "https://movie.example/watch",
            Lists.resolveSourceUrl(
                referer = "about:blank",
                pageUrl = "https://movie.example/watch#top",
                reqUrl = "https://ads.example/pop.js",
            ),
        )
        assertEquals(
            "https://ads.example/pop.js",
            Lists.resolveSourceUrl(
                referer = null,
                pageUrl = "file:///android_asset/home.html",
                reqUrl = "https://ads.example/pop.js",
            ),
        )
    }

    @Test
    fun filterListsAreUniqueHttpsAndTrustOnlyUbo() {
        val ids = Lists.allLists.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (l in Lists.allLists) {
            assertTrue("non-HTTPS list: ${l.url}", l.url.startsWith("https://"))
            if (l.trusted) {
                assertTrue("only uBO lists may be trusted: ${l.id}", l.url.contains("ublockorigin.github.io"))
            }
        }
        assertFalse(Lists.allLists.none { it.id == "ubo-annoyances" })
        assertFalse(Lists.allLists.none { it.id == "adguard-mobile" })
        assertFalse(Lists.allLists.none { it.id == "adguard-popups" })
    }

    @Test
    fun wrapScriptletsProvidesIsolatedScriptletGlobalsAndNewlineBeforeClose() {
        assertEquals("", Lists.wrapScriptlets(""))
        val wrapped = Lists.wrapScriptlets("trustedSetCookie('a','b') // trailing comment")
        assertTrue(wrapped.startsWith("(function(){const scriptletGlobals={};"))
        assertTrue(wrapped.contains("trustedSetCookie('a','b') // trailing comment\n})();"))
    }

    @Test
    fun preprocessKeepsLookaheadFreeSafariRegexesOnly() {
        val input = """
            !#if env_chromium
            ||keep.example^
            !#endif
            !#if env_safari
            /^https?:\/\/[a-z]+\.com\/[a-z]{10,}\/\d{3,6}$/${'$'}script,3p,match-case,important
            @@/^https?:\/\/ok\.example\/img\.jpg$/${'$'}image
            simplywall.st###root:style(filter: none !important;)
            ||com/|${'$'}xhr,3p,domain=foo.com
            !#else
            ||else-branch.example^
            !#endif
            !#if !env_safari
            ||non-safari.example^
            !#endif
        """.trimIndent()
        val out = Lists.preprocess(input) { null }
        assertTrue(out.contains("||keep.example^"))
        assertTrue(out.contains("/^https?:\\/\\/[a-z]+\\.com\\/[a-z]{10,}\\/\\d{3,6}$/${'$'}script,3p,match-case,important"))
        assertTrue(out.contains("@@/^https?:\\/\\/ok\\.example\\/img\\.jpg$/${'$'}image"))
        assertTrue(out.contains("||else-branch.example^"))
        assertTrue(out.contains("||non-safari.example^"))
        assertFalse(out.contains("simplywall.st"))
        assertFalse(out.contains("||com/|"))
    }
}
