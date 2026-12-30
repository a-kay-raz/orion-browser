package app.ember.browser

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** One foreground fallback after Android's system downloader has failed. No persisted URLs. */
internal object AttachmentTransfer {
    val github = setOf("github.com", "raw.githubusercontent.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "codeload.github.com", "github-releases.githubusercontent.com")
    fun eligible(host: String?, name: String) = host in github || host == "flipkart.com" ||
        host?.endsWith(".flipkart.com") == true || name.endsWith(".pdf", true)

    fun sameOrigin(a: URL, b: URL) = a.protocol == b.protocol && a.host.equals(b.host, true) &&
        (if (a.port < 0) a.defaultPort else a.port) == (if (b.port < 0) b.defaultPort else b.port)

    fun checkResponse(code: Int, type: String?, name: String) {
        if (code != 200) throw IOException("HTTP $code")
        val mime = type?.substringBefore(';')?.trim()?.lowercase()
        if (mime == "text/html" && !name.endsWith(".html", true)) throw IOException("Unexpected page")
    }

    fun copy(input: InputStream, out: OutputStream, length: Long, name: String, progress: (Long, Long) -> Unit) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        val signature = when (name.substringAfterLast('.').lowercase()) {
            "pdf" -> "%PDF-"
            "apk" -> "PK\u0003\u0004"
            else -> ""
        }.toByteArray()
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("Cancelled")
            val n = input.read(buf)
            if (n < 0) break
            if (total < signature.size) {
                for (i in 0 until minOf(n, signature.size - total.toInt())) {
                    if (buf[i] != signature[total.toInt() + i]) throw IOException("Unexpected file")
                }
            }
            out.write(buf, 0, n); total += n
            progress(total, length)
        }
        if (total == 0L || total < signature.size || (length >= 0 && total != length)) throw IOException("Incomplete file")
    }

    fun fetch(url: String, name: String, ua: String?, cookie: String?, out: OutputStream, progress: (Long, Long) -> Unit) {
        val origin = URL(url)
        var next = origin
        repeat(6) {
            if (next.protocol != "https" || next.userInfo != null) throw IOException("Invalid redirect")
            val conn = next.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false; conn.useCaches = false
                conn.connectTimeout = 15_000; conn.readTimeout = 30_000
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (!ua.isNullOrBlank()) conn.setRequestProperty("User-Agent", ua)
                if (!cookie.isNullOrBlank() && sameOrigin(origin, next)) conn.setRequestProperty("Cookie", cookie)
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    next = URL(next, conn.getHeaderField("Location") ?: throw IOException("No redirect URL"))
                } else {
                    checkResponse(code, conn.contentType, name)
                    conn.inputStream.use { input -> copy(input, out, conn.contentLengthLong, name, progress) }
                    return
                }
            } finally { conn.disconnect() }
        }
        throw IOException("Too many redirects")
    }
}
