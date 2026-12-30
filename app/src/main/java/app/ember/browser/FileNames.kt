package app.ember.browser

import java.net.URLDecoder

/**
 * Download file names, the way Chrome picks them. Android's URLUtil.guessFileName swaps a real
 * extension for ".bin" whenever the server says application/octet-stream (most file hosts do),
 * and ignores RFC 5987 `filename*=UTF-8''…`.
 */
object FileNames {
    private val GENERIC = setOf("application/octet-stream", "binary/octet-stream", "application/force-download", "application/download", "application/x-download", "")

    /** [pageName]: the page's `<a download="…">`; [extFor]: mime type → extension (MimeTypeMap on Android). */
    fun guess(url: String, disposition: String?, mime: String?, pageName: String? = null, extFor: (String) -> String? = { null }): String {
        val m = mime?.substringBefore(';')?.trim()?.lowercase() ?: ""
        var name = clean(pageName) ?: clean(fromDisposition(disposition)) ?: clean(fromUrl(url)) ?: "download"
        // Only add an extension when there is none; never replace one (that's the .bin bug).
        if (!name.contains('.') && m !in GENERIC) extFor(m)?.let { name += ".$it" }
        return name
    }

    // Files a tap downloads instead of rendering. Renderable media (mp4/webm/mp3/image/txt)
    // is deliberately absent: those links peek/open like any page.
    private val DOWNLOAD_EXT = setOf(
        "apk", "aab", "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso", "img",
        "dmg", "pkg", "exe", "msi", "deb", "rpm", "cab", "arj", "lz4", "pdf", "epub", "mobi",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "csv",
        "mkv", "avi", "mov", "wmv", "flv", "torrent", "bin", "jar", "war", "ear", "crx", "xpi",
        "vsix", "nupkg", "whl", "gem")

    /** True when the URL itself names a downloadable file (path or `filename=`/`name=` query). */
    fun isDownloadUrl(url: String): Boolean {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        if (path.endsWith(".user.js") || path.endsWith(".user.css")) return true
        if (path.substringAfterLast('/').substringAfterLast('.', "") in DOWNLOAD_EXT) return true
        val q = url.substringBefore('#').substringAfter('?', "")
        for (part in q.split('&')) {
            val kv = part.split('=', limit = 2)
            if (kv.size == 2 && (kv[0].equals("filename", true) || kv[0].equals("name", true))) {
                val v = runCatching { URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1]).lowercase()
                if (v.substringAfterLast('.', "") in DOWNLOAD_EXT) return true
            }
        }
        return false
    }

    /** First free variant of [name] ("file (1).apk", …); throws when 999 are taken. */
    fun available(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val split = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (n in 1..999) {
            val candidate = name.take(split) + " ($n)" + name.substring(split)
            if (!taken(candidate)) return candidate
        }
        throw java.io.IOException("No free download name")
    }

    fun fromDisposition(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*([\w-]+)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { r ->
            runCatching { return URLDecoder.decode(r.groupValues[2].trim().trim('"').replace("+", "%2B"), r.groupValues[1]) }
        }
        Regex("""filename\s*=\s*("((?:[^"\\]|\\.)*)"|[^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { r ->
            val v = if (r.groupValues[2].isNotEmpty() || r.groupValues[1].startsWith('"')) r.groupValues[2].replace(Regex("""\\(.)"""), "$1") else r.groupValues[1].trim()
            // Some servers percent-encode the plain form too.
            return if (Regex("%[0-9A-Fa-f]{2}").containsMatchIn(v)) runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v) else v
        }
        return null
    }

    private fun fromUrl(url: String): String? {
        if (url.startsWith("data:") || url.startsWith("blob:")) return null
        val path = url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/', "")
        val last = path.substringAfterLast('/')
        return runCatching { URLDecoder.decode(last.replace("+", "%2B"), "UTF-8") }.getOrDefault(last).ifEmpty { null }
    }

    /** No folders, no characters file systems refuse, not too long; null if nothing is left. */
    fun clean(n: String?): String? {
        if (n == null) return null
        var s = n.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069:*?"<>|]"""), "_").trim().trim('.', ' ')
        if (s.isEmpty()) return null
        if (s.length > 120) {
            val ext = s.substringAfterLast('.', "").take(10)
            var head = s.take(120 - ext.length - 1).trimEnd()
            if (head.isNotEmpty() && head.last().isHighSurrogate()) head = head.dropLast(1) // never split an emoji/unicode pair
            s = head + if (ext.isNotEmpty()) ".$ext" else ""
        }
        return s
    }
}
