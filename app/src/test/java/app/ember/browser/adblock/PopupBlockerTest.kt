package app.ember.browser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupBlockerTest {

    @Test
    fun extractsAndMatchesDomainAnchorRulesAndExceptions() {
        val raw = listOf(
            """
            ! comment
            ||badpop.example^${'$'}popup,doc
            ||ads.example/pop.php?z=${'$'}popup,third-party
            @@||accounts.google.com^${'$'}popup
            ||accounts.google.com^${'$'}popup
            ||normal.example^${'$'}script
            example.com##.banner
            ||skipme.example^${'$'}popup,badfilter
            """.trimIndent(),
        )
        val lines = PopupBlocker.extractLines(raw)
        assertEquals(4, lines.size)
        val pb = PopupBlocker.compile(lines)

        assertTrue(pb.matches("https://badpop.example/landing", "https://movie.example/"))
        assertTrue(pb.matches("https://sub.badpop.example/x", "https://movie.example/"))
        assertTrue(pb.matches("https://ads.example/pop.php?z=123", "https://movie.example/"))
        // Same-site should not trigger `third-party` rule.
        assertFalse(pb.matches("https://ads.example/pop.php?z=123", "https://ads.example/home"))
        // `@@` exception always wins.
        assertFalse(pb.matches("https://accounts.google.com/o/oauth2", "https://movie.example/"))
        // Unrelated domains stay untouched.
        assertFalse(pb.matches("https://fast-dl.one/dl/09c3b5", "https://nexdrive.love/"))
    }

    @Test
    fun matchesPathWildcardsAndDomainRestrictions() {
        val pb = PopupBlocker.compile(
            listOf(
                "&zoneid=*&direct=${'$'}popup",
                "||onlyhere.example^${'$'}popup,domain=nexdrive.*|~nexdrive.safe",
                "/ad/window.php?${'$'}popup",
            ),
        )
        assertTrue(pb.matches("https://rand.xyz/go?a=1&zoneid=99&direct=1", "https://site.example/"))
        assertFalse(pb.matches("https://rand.xyz/go?a=1&zoneid=99", "https://site.example/"))
        assertTrue(pb.matches("https://onlyhere.example/x", "https://nexdrive.love/genxfm"))
        assertFalse(pb.matches("https://onlyhere.example/x", "https://other.example/"))
        assertTrue(pb.matches("https://foo.example/ad/window.php?id=5", "https://site.example/"))
    }

    @Test
    fun skipsRegexRulesSafely() {
        val pb = PopupBlocker.compile(listOf("/^https?:\\/\\/evil\\.example/${'$'}popup"))
        assertEquals(0, pb.ruleCount)
    }

    @Test
    fun respectsFromToAndSkipsUnknownModifiers() {
        val pb = PopupBlocker.compile(
            listOf(
                "*${'$'}3p,popup,to=~com|~mixdrop.ag,from=1cloudfile.com|akirabox.com",
                "*${'$'}popup,future_modifier=1",
                "*${'$'}popup,3p",
                "://p.*/go/${'$'}popup,3p",
                "||onlycom.com^${'$'}popup,to=com|net",
            ),
        )
        // Only the `from=/to=` rule, `://p.*/go/`, and `onlycom.com` compile; unknown-mod & bare `*` are skipped.
        assertEquals(3, pb.ruleCount)
        // Real regression from AdGuard Popups: unrelated third-party popups must NEVER be blocked.
        assertFalse(pb.matches("https://nexdrive.love/genxfm669816440745860/", "https://dotmovies.pics/104355.html"))
        // On a matching `from=` opener, non-excluded TLDs are blocked while excluded TLDs/hosts stay allowed.
        assertTrue(pb.matches("https://badpop.xyz/go", "https://1cloudfile.com/abc"))
        assertFalse(pb.matches("https://legit.com/file", "https://1cloudfile.com/abc"))
        assertFalse(pb.matches("https://mixdrop.ag/f/123", "https://akirabox.com/abc"))
        // `to=` bare TLD check.
        assertTrue(pb.matches("https://onlycom.com/x", "https://other.site/"))
        assertFalse(pb.matches("https://onlycom.com.evil/x", "https://other.site/"))
    }
}
