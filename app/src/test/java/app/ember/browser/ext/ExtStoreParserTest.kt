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
                  "guid": "addon@darkreader.org",
                  "url": "https://addons.mozilla.org/en-US/firefox/addon/darkreader/",
                  "average_daily_users": 542000,
                  "authors": [{ "name": "Alexander Shutau" }],
                  "current_version": { "version": "4.9.100", "file": { "url": "https://addons.mozilla.org/firefox/downloads/file/123/darkreader.xpi" } }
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
        assertEquals("amo:addon@darkreader.org", items[0].storeId)
        assertEquals("4.9.100", items[0].version)

        val id = ExtStoreParser.extractCwsId("https://chromewebstore.google.com/detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh?hl=en")
        assertEquals("eimadpbcbfnmbkopoojfekhnkhdbieeh", id)
        assertTrue(WebExtPkg.isPackageName(ExtStoreParser.cwsCrxDownloadUrl(id!!)))
    }

    @Test fun ranksAmoByCompatibility() {
        val amo = """
            {
              "results": [
                {
                  "name": { "en-US": "BlockedExt" },
                  "url": "https://addons.mozilla.org/addon/blocked/",
                  "average_daily_users": 9000000,
                  "current_version": { "file": { "url": "https://addons.mozilla.org/a.xpi", "size": 1000, "permissions": ["webRequestBlocking", "storage"] } }
                },
                {
                  "name": { "en-US": "PartialExt" },
                  "url": "https://addons.mozilla.org/addon/partial/",
                  "average_daily_users": 500000,
                  "current_version": { "file": { "url": "https://addons.mozilla.org/b.xpi", "size": 1000, "permissions": ["alarms", "storage"] } }
                },
                {
                  "name": { "en-US": "LikelyExt" },
                  "url": "https://addons.mozilla.org/addon/likely/",
                  "average_daily_users": 100000,
                  "current_version": { "file": { "url": "https://addons.mozilla.org/c.xpi", "size": 1000, "permissions": ["storage", "https://*/*"] } }
                }
              ]
            }
        """.trimIndent()
        val items = ExtStoreParser.parseAmoJson(amo)
        assertEquals(listOf("LikelyExt", "BlockedExt", "PartialExt"), items.map { it.title })
        assertEquals(listOf("likely", "partial", "partial"), items.map { it.compatHint })
    }

    @Test fun parsesCwsHtmlForSearchAndCategoryMarkup() {
        val html = """
            <div data-item-id="eimadpbcbfnmbkopoojfekhnkhdbieeh">
              <a href="./detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh"></a>
              <h2 class="CiI2if">Dark Reader</h2>
              <span class="cJI8ee P0ukfb">darkreader.org/</span>
              <span class="Vq0ZA">4.3</span>
              <p class="g3IrHd">Dark mode for every website.</p>
            </div>
            <div data-item-id="nkabooldphfdjcbhcodblkfmigmpchhi">
              <a href="./detail/pinterest-love/nkabooldphfdjcbhcodblkfmigmpchhi"></a>
              <p class="GzKZcb">Pinterest Love &amp; More</p>
              <span class="Vq0ZA">4.5</span>
              <p class="Uufqmb">Save screenshots quickly.</p>
            </div>
        """.trimIndent()
        val items = ExtStoreParser.parseCwsHtml(html)
        assertEquals(2, items.size)
        assertEquals("Dark Reader", items[0].title)
        assertEquals("darkreader.org", items[0].author)
        assertEquals("4.3 ★", items[0].meta)
        assertEquals("CRX", items[0].badge)
        assertEquals("Dark mode for every website.", items[0].description)
        assertEquals("https://chromewebstore.google.com/detail/dark-reader/eimadpbcbfnmbkopoojfekhnkhdbieeh", items[0].pageUrl)
        assertTrue(items[0].installUrl!!.contains("eimadpbcbfnmbkopoojfekhnkhdbieeh"))
        assertEquals("eimadpbcbfnmbkopoojfekhnkhdbieeh", items[0].storeId)

        assertEquals("Pinterest Love & More", items[1].title)
        assertEquals("4.5 ★", items[1].meta)
        assertEquals("Save screenshots quickly.", items[1].description)
    }
}
