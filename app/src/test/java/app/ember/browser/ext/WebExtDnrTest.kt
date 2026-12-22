package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebExtDnrTest {

    @Test fun blocksAndAllowsWithPriorityAndDomainConditions() {
        val json = """
            [
              {
                "id": 1,
                "priority": 1,
                "action": { "type": "block" },
                "condition": { "urlFilter": "||ads.example.com^", "resourceTypes": ["script", "xmlhttprequest"] }
              },
              {
                "id": 2,
                "priority": 1,
                "action": { "type": "allow" },
                "condition": { "urlFilter": "||ads.example.com/safe.js", "initiatorDomains": ["trusted.org"] }
              },
              {
                "id": 3,
                "priority": 2,
                "action": { "type": "upgradeScheme" },
                "condition": { "requestDomains": ["legacy.test"] }
              },
              {
                "id": 4,
                "priority": 1,
                "action": { "type": "redirect", "redirect": { "extensionPath": "/empty.js" } },
                "condition": { "urlFilter": "||tracker.net/p.js", "domainType": "thirdParty" }
              }
            ]
        """.trimIndent()

        val rules = WebExtDnr.parseRulesJson("ext42", json)
        assertEquals(4, rules.size)

        // Rule 1 blocks third-party ad script
        val d1 = WebExtDnr.evaluate(rules, "https://sub.ads.example.com/banner.js", "https://news.site/", "script")
        assertTrue(d1 is WebExtDnr.Decision.Block && d1.ruleId == 1)

        // Rule 1 does not match image resourceType
        val dImg = WebExtDnr.evaluate(rules, "https://ads.example.com/px.png", "https://news.site/", "image")
        assertEquals(WebExtDnr.Decision.None, dImg)

        // Rule 2 allow beats rule 1 block at equal priority on trusted.org
        val d2 = WebExtDnr.evaluate(rules, "https://ads.example.com/safe.js", "https://trusted.org/app", "script")
        assertTrue(d2 is WebExtDnr.Decision.Allow && d2.ruleId == 2)

        // Rule 3 upgrades http -> https
        val d3 = WebExtDnr.evaluate(rules, "http://legacy.test/page", "https://legacy.test/", "main_frame")
        assertEquals(WebExtDnr.Decision.Redirect("ext42", 3, "https://legacy.test/page"), d3)

        // Rule 4 redirects only when third-party
        val d4Third = WebExtDnr.evaluate(rules, "https://tracker.net/p.js", "https://other.com/", "script")
        assertEquals(
            WebExtDnr.Decision.Redirect("ext42", 4, "https://ext42.ext.osiris.invalid/empty.js"),
            d4Third,
        )
        val d4First = WebExtDnr.evaluate(rules, "https://tracker.net/p.js", "https://www.tracker.net/", "script")
        assertEquals(WebExtDnr.Decision.None, d4First)

        // User site-access: a disallowed extension's rules never match.
        val denied = WebExtDnr.evaluate(
            WebExtDnr.IndexedRules(rules),
            "https://sub.ads.example.com/banner.js", "https://news.site/", "script",
        ) { extId -> extId != "ext42" }
        assertEquals(WebExtDnr.Decision.None, denied)
    }
}
