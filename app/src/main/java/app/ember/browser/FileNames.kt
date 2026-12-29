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
            s = s.take(120 - ext.length - 1).trimEnd() + if (ext.isNotEmpty()) ".$ext" else ""
        }
        return s
    }
}
