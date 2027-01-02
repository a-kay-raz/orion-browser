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

    @Test fun transformModifyCombineAndInvalidWinnerFallback() {
        val json = """
            [
              { "id": 1, "priority": 5,
                "action": { "type": "redirect", "redirect": { "transform": {
                  "scheme": "https", "host": "clean.example.com",
                  "queryTransform": { "removeParams": ["utm_source"],
                    "addOrReplaceParams": [{ "key": "ref", "value": "ext" }] } } } },
                "condition": { "urlFilter": "||dirty.example.com^" } },
              { "id": 2, "priority": 1,
                "action": { "type": "modifyHeaders",
                  "requestHeaders": [{ "header": "X-One", "operation": "set", "value": "1" }] },
                "condition": { "urlFilter": "||api.example.com^" } },
              { "id": 3, "priority": 2,
                "action": { "type": "modifyHeaders",
                  "responseHeaders": [{ "header": "X-Two", "operation": "set", "value": "2" }] },
                "condition": { "urlFilter": "||api.example.com^" } },
              { "id": 4, "priority": 9,
                "action": { "type": "upgradeScheme" },
                "condition": { "urlFilter": "||both.example.com^" } },
              { "id": 5, "priority": 1,
                "action": { "type": "block" },
                "condition": { "urlFilter": "||both.example.com^" } }
            ]
        """.trimIndent()
        val rules = WebExtDnr.parseRulesJson("ext42", json)

        val t = WebExtDnr.evaluate(
            rules, "http://dirty.example.com/p?utm_source=x&a=1", "https://news.site/", "main_frame",
        )
        assertEquals(
            WebExtDnr.Decision.Redirect("ext42", 1, "https://clean.example.com/p?a=1&ref=ext"), t,
        )

        val m = WebExtDnr.evaluate(rules, "https://api.example.com/v1", "https://news.site/", "xmlhttprequest")
        assertTrue(m is WebExtDnr.Decision.ModifyHeaders)
        m as WebExtDnr.Decision.ModifyHeaders
        assertEquals(listOf("X-One"), m.requestHeaders.map { it.header })
        assertEquals(listOf("X-Two"), m.responseHeaders.map { it.header })

        // upgradeScheme cannot win on https: the lower-priority block applies.
        val b = WebExtDnr.evaluate(rules, "https://both.example.com/x.js", "https://news.site/", "script")
        assertTrue(b is WebExtDnr.Decision.Block && b.ruleId == 5)
    }

    @Test fun allowedCheckedOncePerExtensionAndDecisionCached() {
        val json = (1..200).joinToString(",", "[", "]") { i ->
            """{"id":$i,"priority":1,"action":{"type":"block"},
               "condition":{"urlFilter":"*generic-literal-$i/banner*"}}"""
        }
        val index = WebExtDnr.IndexedRules(WebExtDnr.parseRulesJson("ext42", json))
        var allowedCalls = 0
        val first = WebExtDnr.evaluate(
            index, "https://cdn.example.com/generic-literal-7/banner.js",
            "https://news.site/", "script",
        ) { allowedCalls++; true }
        assertTrue(first is WebExtDnr.Decision.Block && first.ruleId == 7)
        // Per-extension, never per-rule (200 rules, one extension).
        assertEquals(1, allowedCalls)
        val second = WebExtDnr.evaluate(
            index, "https://cdn.example.com/generic-literal-7/banner.js",
            "https://news.site/", "script",
        ) { allowedCalls++; true }
        assertEquals(first, second)
        val miss = WebExtDnr.evaluate(
            index, "https://cdn.example.com/other.js", "https://news.site/", "script",
        ) { true }
        assertEquals(WebExtDnr.Decision.None, miss)
        // A disallowed extension decides nothing, cache key keeps it apart.
        val denied = WebExtDnr.evaluate(
            index, "https://cdn.example.com/generic-literal-7/banner.js",
            "https://news.site/", "script",
        ) { false }
        assertEquals(WebExtDnr.Decision.None, denied)
    }
}
