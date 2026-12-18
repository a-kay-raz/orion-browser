package app.ember.browser.ext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtStoreParserTest {

    private fun fake(store: ExtStoreParser.StoreKey, title: String) = ExtStoreParser.StoreItem(
        store = store,
        title = title,
        description = "desc",
        author = "auth",
        meta = "",
        badge = "JS",
        pageUrl = "https://example.com/$title",
        installUrl = "https://example.com/$title.user.js",
    )

    @Test fun interleavesStoresRoundRobin() {
        val gf = listOf(fake(ExtStoreParser.StoreKey.GREASYFORK, "g1"), fake(ExtStoreParser.StoreKey.GREASYFORK, "g2"))
        val us = listOf(fake(ExtStoreParser.StoreKey.USERSTYLES, "u1"))
        val gh = listOf(fake(ExtStoreParser.StoreKey.GITHUB, "h1"), fake(ExtStoreParser.StoreKey.GITHUB, "h2"))

        val merged = ExtStoreParser.roundRobinMerge(listOf(gf, us, emptyList(), gh))
        assertEquals(listOf("g1", "u1", "h1", "g2", "h2"), merged.map { it.title })
    }

    @Test fun formatsCountsCleanly() {
        assertEquals("420", ExtStoreParser.formatCount(420))
        assertEquals("1k", ExtStoreParser.formatCount(1_000))
        assertEquals("14.4k", ExtStoreParser.formatCount(14_397))
        assertEquals("1.2M", ExtStoreParser.formatCount(1_240_000))
    }

    @Test fun extractorsPresentForWebViewStores() {
        assertTrue(ExtStoreParser.extractorJs(ExtStoreParser.StoreKey.GREASYFORK).contains("dd.script-list-author"))
        assertTrue(ExtStoreParser.extractorJs(ExtStoreParser.StoreKey.USERSTYLES).contains("userstyles.world"))
        assertTrue(ExtStoreParser.extractorJs(ExtStoreParser.StoreKey.OPENUSERJS).contains("tr.tr-link"))
    }

    @Test fun parsesUserStylesHtmlAndFormatsMeta() {
        val sample = """
            <div class="card col gap">
              <div class="card-body f:col p:m">
                <small class="fg:3"><time datetime="2026-01-08T01:29:16Z">3 days ago</time></small>
                <a class="name fg:1 f:h3 f:b" href="/style/25983/">Neon Vanguard: YouTube &amp; More</a>
                <span class="author fg:4">by <a class="fg:2" href="/user/kraze">kraze</a></span>
              </div>
              <div class="card-footer flex jc:b py:m px:m">
                <small><span data-tooltip="12450 total views">12.5k views</span></small>
              </div>
            </div>
        """.trimIndent()
        val items = ExtStoreParser.parseUserStylesHtml(sample)
        assertEquals(1, items.size)
        assertEquals("Neon Vanguard: YouTube & More", items[0].title)
        assertEquals("kraze", items[0].author)
        assertEquals("12.5k views", items[0].meta)
        assertEquals("UserCSS theme · Updated 3 days ago", items[0].description)
        assertEquals("https://userstyles.world/api/style/25983.user.css", items[0].installUrl)

        assertEquals("1.3M installs", ExtStoreParser.formatInstallMeta("1331992 installs"))
        assertEquals("14.4k installs", ExtStoreParser.formatInstallMeta("14,397 installs"))
    }

    @Test fun parsesAmoJsonAndCwsIds() {
        val amo = """
            {
              "results": [
                {
                  "name": { "en-US": "Dark Reader" },
                  "summary": { "en-US": "Dark mode for every website." },
                  "url": "https://addons.mozilla.org/en-US/firefox/addon/darkreader/",
                  "average_daily_users": 542000,
                  "authors": [{ "name": "Alexander Shutau" }],
                  "current_version": { "file": { "url": "https://addons.mozilla.org/firefox/downloads/file/123/darkreader.xpi" } }
                }
              ]
            }
        """.trimIndent()
        val items = ExtStoreParser.parseAmoJson(amo)
        assertEquals(1, items.size)
        assertEquals(ExtStoreParser.StoreKey.AMO, items[0].store)
        assertEquals("Dark Reader", items[0].title)
        assertEquals("Alexander Shutau", items[0].author)
        assertEquals("542k users", items[0].meta)
        assertEquals("https://addons.mozilla.org/firefox/downloads/file/123/darkreader.xpi", items[0].installUrl)

        val id = ExtStoreParser.extractCwsId("https://chromewebstore.google.com/detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh?hl=en")
        assertEquals("eimadpbcbfnmbkopoojfekhnkhdbieeh", id)
        assertTrue(WebExtPkg.isPackageName(ExtStoreParser.cwsCrxDownloadUrl(id!!)))
    }
}
