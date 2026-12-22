package app.ember.browser.ext

import org.json.JSONArray
import org.json.JSONObject

/** Pure parsing, formatting, merge, and DOM-extractor helpers for the 4-store Osiris Extension Store. */
object ExtStoreParser {

    enum class StoreKey(val key: String, val label: String, val accentRgb: Int) {
        GREASYFORK("greasyfork", "Greasy Fork", 0xFF2FBF71.toInt()),
        USERSTYLES("userstyles", "UserStyles", 0xFF9B6BFF.toInt()),
        OPENUSERJS("openuserjs", "OpenUserJS", 0xFFF59E0B.toInt()),
        GITHUB("github", "GitHub", 0xFF38BDF8.toInt()),
        AMO("amo", "Firefox Add-ons", 0xFFFF7139.toInt()),
        CWS("cws", "Chrome Store", 0xFF4285F4.toInt()),
    }

    data class StoreItem(
        val store: StoreKey,
        val title: String,
        val description: String,
        val author: String,
        val meta: String,
        val badge: String,
        val pageUrl: String,
        val installUrl: String?,
        val fullName: String = "",
        val compatHint: String? = null, // "likely" | "partial" | "blocked"
        val compatRank: Int = 2,        // 0 = likely, 1 = partial, 2 = unknown, 3 = blocked
        /** Stable store identity: "amo:<guid>" or the Chrome Web Store id. */
        val storeId: String? = null,
        val version: String = "",
    )

    data class ExtractResult(
        val status: String, // "ok", "challenge", "loading"
        val items: List<StoreItem>,
    )

    fun parseGitHubJson(json: String): List<StoreItem> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<StoreItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fullName = o.optString("full_name").trim()
            val name = o.optString("name").trim().ifEmpty { fullName }
            val htmlUrl = o.optString("html_url").trim()
            if (name.isEmpty() || htmlUrl.isEmpty()) continue
            val desc = o.optString("description").let { if (it == "null") "" else it.trim() }
            val owner = o.optJSONObject("owner")?.optString("login")?.trim().orEmpty()
            val stars = o.optLong("stargazers_count", 0L)
            val lang = o.optString("language").let { if (it == "null") "" else it.trim() }
            out += StoreItem(
                store = StoreKey.GITHUB,
                title = name,
                description = desc,
                author = owner.ifEmpty { fullName.substringBefore('/') },
                meta = if (stars > 0) "★ ${formatCount(stars)}" else "",
                badge = lang.ifEmpty { "Repo" },
                pageUrl = htmlUrl,
                installUrl = null,
                fullName = fullName,
            )
        }
        return out
    }

    /** Parse Mozilla Add-ons (AMO) v5 search JSON into StoreItems with direct `.xpi` install URLs. */
    fun parseAmoJson(json: String): List<StoreItem> {
        val root = runCatching { WebExtPkg.MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return emptyList()
        val arr = root["results"] as? List<*> ?: return emptyList()
        val out = ArrayList<StoreItem>(arr.size)
        for (entry in arr) {
            val o = entry as? Map<*, *> ?: continue
            val name = pickLocalized(o["name"]).trim()
            val pageUrl = (o["url"] as? String)?.trim().orEmpty()
            if (name.isEmpty() || pageUrl.isEmpty()) continue
            val summary = pickLocalized(o["summary"]).trim()
            val authors = o["authors"] as? List<*>
            val author = ((authors?.firstOrNull() as? Map<*, *>)?.get("name") as? String)?.trim().orEmpty()
            val users = (o["average_daily_users"] as? Number)?.toLong() ?: 0L
            val guid = (o["guid"] as? String)?.trim().orEmpty()
            val curVer = o["current_version"] as? Map<*, *>
            val version = (curVer?.get("version") as? String)?.trim().orEmpty()
            val fileObj = curVer?.get("file") as? Map<*, *>
            val xpiUrl = (fileObj?.get("url") as? String)?.trim()?.takeIf { it.startsWith("https://", true) }
            val (compatHint, compatRank) = classifyAmoFile(fileObj)
            val sizeBytes = (fileObj?.get("size") as? Number)?.toLong() ?: 0L
            val sizeMeta = if (sizeBytes >= 1024 * 1024) "${sizeBytes / (1024 * 1024)} MB" else ""
            out += StoreItem(
                store = StoreKey.AMO,
                title = name,
                description = summary,
                author = author,
                meta = listOf(
                    if (users > 0) "${formatCount(users)} users" else "",
                    sizeMeta,
                ).filter { it.isNotEmpty() }.joinToString(" · "),
                badge = "XPI",
                pageUrl = pageUrl,
                installUrl = xpiUrl,
                compatHint = compatHint,
                compatRank = compatRank,
                storeId = guid.takeIf(String::isNotEmpty)?.let { "amo:$it" },
                version = version,
            )
        }
        // Most likely to work first, keeping AMO's user-count order inside each bucket.
        return out.sortedBy { it.compatRank }
    }

    private fun classifyAmoFile(fileObj: Map<*, *>?): Pair<String?, Int> {
        if (fileObj == null) return null to 2
        val rawPerms = (fileObj["permissions"] as? List<*>) ?: return null to 2
        val perms = rawPerms.mapNotNull { it as? String }.filter { "://" !in it && it != "<all_urls>" }
        val size = (fileObj["size"] as? Number)?.toLong() ?: 0L
        val hasUnsupported = perms.any { it in WebExtPkg.UNSUPPORTED_PERMS || it == "devtools" }
        return when {
            hasUnsupported || size > WebExtPkg.MAX_ARCHIVE_BYTES -> "blocked" to 3
            perms.any { it in WebExtPkg.PARTIAL_PERMS } -> "partial" to 1
            else -> "likely" to 0
        }
    }

    private fun pickLocalized(raw: Any?): String = when (raw) {
        is String -> raw
        is Map<*, *> -> (raw["en-US"] as? String)?.takeIf(String::isNotBlank)
            ?: raw.values.firstNotNullOfOrNull { (it as? String)?.takeIf(String::isNotBlank) }.orEmpty()
        else -> ""
    }

    /** Extract the 32-char extension ID from a Chrome Web Store detail URL. */
    fun extractCwsId(url: String): String? {
        val m = Regex("""chromewebstore\.google\.com/detail/(?:[^/]+/)?([a-p]{32})(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
            .find(url)
        return m?.groupValues?.get(1)?.lowercase()
    }

    /** Direct CRX3 download endpoint for a Chrome Web Store extension ID. */
    fun cwsCrxDownloadUrl(extId: String): String =
        "https://clients2.google.com/service/update2/crx?response=redirect&prodversion=134.0&acceptformat=crx3&x=id%3D${extId}%26installsource%3Dondemand%26uc"

    /** Parse Chrome Web Store SSR HTML (`/category/extensions` or `/search/<q>`) into StoreItems with direct CRX3 install URLs. */
    fun parseCwsHtml(html: String, limit: Int = 25): List<StoreItem> {
        val parts = html.split("data-item-id=\"")
        if (parts.size <= 1) return emptyList()
        val idRe = Regex("""^([a-p]{32})"""", RegexOption.IGNORE_CASE)
        val hrefRe = Regex("""href="\./(detail/[^"]+)"""")
        val titleRe = Regex("""<(?:h2[^>]*class="CiI2if"|p[^>]*class="GzKZcb")[^>]*>([^<]+)</(?:h2|p)>""")
        val descRe = Regex("""<p[^>]*class="(?:g3IrHd|Uufqmb)"[^>]*>([^<]+)</p>""")
        val authorRe = Regex("""<span[^>]*class="cJI8ee[^"]*"[^>]*>([^<]+)</span>""")
        val ratingRe = Regex("""<span[^>]*class="Vq0ZA"[^>]*>([\d.]+)</span>""")
        val seen = HashSet<String>()
        val out = ArrayList<StoreItem>(limit.coerceAtMost(parts.size))
        for (i in 1 until parts.size) {
            if (out.size >= limit) break
            val seg = parts[i].let { if (it.length > 7000) it.substring(0, 7000) else it }
            val extId = idRe.find(seg)?.groupValues?.get(1)?.lowercase() ?: continue
            if (!seen.add(extId)) continue
            val title = titleRe.find(seg)?.groupValues?.get(1)?.let(::decodeHtml)?.trim().orEmpty()
            if (title.isEmpty()) continue
            val relHref = hrefRe.find(seg)?.groupValues?.get(1) ?: "detail/$extId"
            val desc = descRe.find(seg)?.groupValues?.get(1)?.let(::decodeHtml)?.trim().orEmpty()
            val author = authorRe.find(seg)?.groupValues?.get(1)?.let(::decodeHtml)?.trim()?.trimEnd('/').orEmpty()
            val rating = ratingRe.find(seg)?.groupValues?.get(1)?.trim().orEmpty()
            out += StoreItem(
                store = StoreKey.CWS,
                title = title,
                description = desc,
                author = author,
                meta = if (rating.isNotEmpty()) "$rating ★" else "",
                badge = "CRX",
                pageUrl = "https://chromewebstore.google.com/$relHref",
                installUrl = cwsCrxDownloadUrl(extId),
                storeId = extId,
            )
        }
        return out
    }

    /** Parse `userstyles.world` SSR listing HTML (`/explore` or `/search?q=...`) directly into StoreItems. */
    fun parseUserStylesHtml(html: String, limit: Int = 25): List<StoreItem> {
        val parts = html.split("<div class=\"card col gap\"")
        if (parts.size <= 1) return emptyList()
        val out = ArrayList<StoreItem>(limit.coerceAtMost(parts.size))
        val seen = HashSet<String>()
        val nameRx = Regex("""<a\s+class="name[^"]*"\s+href="(/style/(\d+)[^"]*)">\s*([^<]+?)\s*</a>""")
        val authRx = Regex("""class="author[^"]*"[\s\S]*?(?:<a[^>]*>([^<]+)</a>|by\s+([^<\n]+))""")
        val timeRx = Regex("""<time[^>]*>\s*([^<]+?)\s*</time>""")
        val viewsRx = Regex("""data-tooltip="(\d+)\s+total views"|>\s*([\d.,]+[kKmM]?\s+views)\s*<""")

        for (i in 1 until parts.size) {
            if (out.size >= limit) break
            val block = parts[i].take(3500)
            val nm = nameRx.find(block) ?: continue
            val href = nm.groupValues[1]
            val id = nm.groupValues[2]
            val title = decodeHtml(nm.groupValues[3].trim())
            if (title.isEmpty() || !seen.add(id)) continue

            val author = authRx.find(block)?.let {
                decodeHtml((it.groupValues[1].ifEmpty { it.groupValues[2] }).trim())
            }.orEmpty()
            val updated = timeRx.find(block)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            val vm = viewsRx.find(block)
            val viewsMeta = when {
                vm == null -> ""
                vm.groupValues[1].isNotEmpty() -> vm.groupValues[1].toLongOrNull()?.let { "${formatCount(it)} views" } ?: ""
                else -> vm.groupValues[2].trim()
            }

            out += StoreItem(
                store = StoreKey.USERSTYLES,
                title = title,
                description = if (updated.isNotEmpty()) "UserCSS theme · Updated $updated" else "UserCSS theme",
                author = author,
                meta = viewsMeta.ifEmpty { "CSS" },
                badge = "CSS",
                pageUrl = "https://userstyles.world$href",
                installUrl = "https://userstyles.world/api/style/$id.user.css",
            )
        }
        return out
    }

    /** Pick the best `.user.js` or `.user.css` `download_url` from GitHub `/repos/<owner>/<repo>/contents` JSON. */
    fun pickGitHubScriptDownloadUrl(contentsJson: String): String? {
        val arr = runCatching { JSONArray(contentsJson) }.getOrNull() ?: return null
        var fallbackCss: String? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") != "file") continue
            val name = o.optString("name")
            val dl = o.optString("download_url").takeIf { it.startsWith("https://") } ?: continue
            if (name.endsWith(".user.js", ignoreCase = true)) return dl
            if (fallbackCss == null && name.endsWith(".user.css", ignoreCase = true)) fallbackCss = dl
        }
        return fallbackCss
    }

    private val STORE_HOSTS = mapOf(
        StoreKey.GREASYFORK to setOf("greasyfork.org"),
        StoreKey.USERSTYLES to setOf("userstyles.world"),
        StoreKey.OPENUSERJS to setOf("openuserjs.org"),
        StoreKey.GITHUB to setOf("github.com", "raw.githubusercontent.com", "gist.github.com"),
        StoreKey.AMO to setOf("addons.mozilla.org", "addons.cdn.mozilla.net"),
        StoreKey.CWS to setOf("chromewebstore.google.com", "clients2.google.com", "clients2.googleusercontent.com"),
    )

    fun isAllowedStoreUrl(store: StoreKey, rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val uri = runCatching { java.net.URI(rawUrl) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(java.util.Locale.US) ?: return false
        val allowed = STORE_HOSTS[store] ?: return false
        return allowed.any { host == it || host.endsWith(".$it") }
    }

    fun isValidGitHubRepo(fullName: String): Boolean =
        Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(fullName) && !fullName.contains("..")

    fun parseExtractedJson(store: StoreKey, rawEvalResult: String?): ExtractResult {
        val unwrapped = unwrapJsString(rawEvalResult) ?: return ExtractResult("ok", emptyList())
        val obj = runCatching { JSONObject(unwrapped) }.getOrNull() ?: return ExtractResult("ok", emptyList())
        val status = obj.optString("status", "ok")
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val seen = HashSet<String>(arr.length())
        val out = ArrayList<StoreItem>(arr.length())
        val defaultBadge = if (store == StoreKey.USERSTYLES) "CSS" else "JS"
        for (i in 0 until arr.length()) {
            val o = objItem(arr, i) ?: continue
            val title = o.optString("title").trim()
            val pageUrl = o.optString("pageUrl").trim()
            if (title.isEmpty() || !isAllowedStoreUrl(store, pageUrl) || !seen.add(pageUrl)) continue
            val installUrl = o.optString("installUrl").trim().takeIf { isAllowedStoreUrl(store, it) }
            out += StoreItem(
                store = store,
                title = title,
                description = o.optString("description").trim(),
                author = o.optString("author").trim(),
                meta = formatInstallMeta(o.optString("meta").trim()),
                badge = o.optString("badge").trim().ifEmpty { defaultBadge },
                pageUrl = pageUrl,
                installUrl = installUrl,
            )
        }
        return ExtractResult(status, out)
    }

    private fun objItem(arr: JSONArray, i: Int): JSONObject? = arr.optJSONObject(i)

    /** Turn raw numbers like "14,397 installs" or "1331992 installs" into "14.4k installs" / "1.3M installs". */
    fun formatInstallMeta(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val numMatch = Regex("^([\\d,]+)(?:\\s+(.*))?$").find(s) ?: return s
        val num = numMatch.groupValues[1].replace(",", "").toLongOrNull() ?: return s
        val suffix = numMatch.groupValues[2].trim()
        val formatted = formatCount(num)
        return if (suffix.isNotEmpty()) "$formatted $suffix" else formatted
    }

    /** Interleave items across stores cleanly so the "All" feed shows variety up top. */
    fun roundRobinMerge(buckets: List<List<StoreItem>>): List<StoreItem> {
        val max = buckets.maxOfOrNull { it.size } ?: 0
        if (max == 0) return emptyList()
        val out = ArrayList<StoreItem>(buckets.sumOf { it.size })
        for (i in 0 until max) {
            for (b in buckets) {
                if (i < b.size) out += b[i]
            }
        }
        return out
    }

    fun formatCount(n: Long): String = when {
        n >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
        n >= 1_000L -> String.format(java.util.Locale.US, "%.1fk", n / 1_000.0).replace(".0k", "k")
        else -> n.toString()
    }

    fun extractorJs(store: StoreKey): String = when (store) {
        StoreKey.GREASYFORK -> GREASYFORK_JS
        StoreKey.USERSTYLES -> USERSTYLES_JS
        StoreKey.OPENUSERJS -> OPENUSERJS_JS
        StoreKey.GITHUB -> ""
        StoreKey.AMO -> ""
        StoreKey.CWS -> ""
    }

    private fun decodeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")

    private fun unwrapJsString(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s == "null" || s.isEmpty()) return null
        return if (s.startsWith("\"")) {
            runCatching { JSONArray("[$s]").getString(0) }.getOrNull()
        } else s
    }

    private const val CHALLENGE_CHECK_JS =
        "var t=(document.title||'').toLowerCase();" +
            "if(t.indexOf('just a moment')>=0||t.indexOf('attention required')>=0||document.querySelector('#challenge-running,#cf-challenge-running,.cf-turnstile'))" +
            "{return JSON.stringify({status:'challenge',items:[]});}"

    // Note: use strictly dd.script-list-* so <dt> label headers ("Author", "Total installs") are never matched first.
    private const val GREASYFORK_JS = """(function(){try{
$CHALLENGE_CHECK_JS
var rows=document.querySelectorAll('ol#browse-script-list > li[data-script-id], li[data-script-id]');
var items=[];
for(var i=0;i<rows.length&&items.length<25;i++){
  var r=rows[i];
  var a=r.querySelector('a.script-link');
  if(!a)continue;
  var id=r.getAttribute('data-script-id')||'';
  var d=r.querySelector('span.script-description, .script-description, .description');
  var au=r.querySelector('dd.script-list-author');
  var ti=r.querySelector('dd.script-list-total-installs');
  var di=r.querySelector('dd.script-list-daily-installs');
  var tiTxt=ti?(ti.textContent||'').trim():'';
  var diTxt=di?(di.textContent||'').trim():'';
  var m=/^\d[\d,]*$/.test(tiTxt)?(tiTxt+' installs'):(/^\d[\d,]*$/.test(diTxt)?(diTxt+' /day'):'');
  items.push({
    title:(a.textContent||'').trim(),
    description:d?(d.textContent||'').trim():'',
    author:au?(au.textContent||'').trim():'',
    meta:m,
    badge:'JS',
    pageUrl:a.href||'',
    installUrl:id?('https://greasyfork.org/scripts/'+id+'/code/script.user.js'):''
  });
}
return JSON.stringify({status:'ok',items:items});
}catch(e){return JSON.stringify({status:'ok',items:[]});}})();"""

    private const val USERSTYLES_JS = """(function(){try{
$CHALLENGE_CHECK_JS
var cards=document.querySelectorAll('.card');
var items=[];
for(var i=0;i<cards.length&&items.length<25;i++){
  var c=cards[i];
  var a=c.querySelector('a.name, a[href*="/style/"]');
  if(!a)continue;
  var href=a.getAttribute('href')||'';
  var m=href.match(/\/style\/(\d+)/);
  if(!m)continue;
  var au=c.querySelector('.author a, .author');
  var tm=c.querySelector('time');
  var ft=c.querySelectorAll('.card-footer small');
  var views=ft.length>0?(ft[0].textContent||'').replace(/\s+/g,' ').trim():'';
  var upd=tm?(tm.textContent||'').replace(/\s+/g,' ').trim():'';
  var rawEl=c.querySelector('.description, p');
  var rawDesc=rawEl?(rawEl.textContent||'').trim():'';
  items.push({
    title:(a.textContent||'').trim(),
    description:rawDesc||(upd?'UserCSS theme · Updated '+upd:'UserCSS theme'),
    author:au?(au.textContent||'').replace(/^\s*by\s+/i,'').trim():'',
    meta:views||'CSS',
    badge:'CSS',
    pageUrl:a.href||('https://userstyles.world'+href),
    installUrl:'https://userstyles.world/api/style/'+m[1]+'.user.css'
  });
}
return JSON.stringify({status:'ok',items:items});
}catch(e){return JSON.stringify({status:'ok',items:[]});}})();"""

    private const val OPENUSERJS_JS = """(function(){try{
$CHALLENGE_CHECK_JS
var rows=document.querySelectorAll('tr.tr-link');
var items=[];
for(var i=0;i<rows.length&&items.length<25;i++){
  var tr=rows[i];
  var a=tr.querySelector('a.tr-link-a');
  if(!a)continue;
  var href=a.getAttribute('href')||'';
  var m=href.match(/\/scripts\/([^\/?#]+)\/([^\/?#]+)/);
  if(!m)continue;
  var au=tr.querySelector('a[href^="/users/"]');
  var descEl=tr.querySelector('p, .script-description, .text-muted');
  var tds=tr.querySelectorAll('td');
  var installs='';
  for(var j=1;j<tds.length;j++){
    var txt=(tds[j].textContent||'').trim();
    if(/^\d[\d,]*$/.test(txt)){installs=txt+' installs';break;}
  }
  items.push({
    title:(a.textContent||'').trim(),
    description:descEl?(descEl.textContent||'').trim():'',
    author:au?(au.textContent||'').trim():decodeURIComponent(m[1]),
    meta:installs,
    badge:'JS',
    pageUrl:a.href||('https://openuserjs.org'+href),
    installUrl:'https://openuserjs.org/install/'+m[1]+'/'+m[2]+'.user.js'
  });
}
return JSON.stringify({status:'ok',items:items});
}catch(e){return JSON.stringify({status:'ok',items:[]});}})();"""
}
