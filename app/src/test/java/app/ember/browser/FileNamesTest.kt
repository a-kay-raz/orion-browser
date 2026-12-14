package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class FileNamesTest {
    private val ext = mapOf("application/pdf" to "pdf", "image/png" to "png")
    private fun g(url: String, cd: String?, mime: String?, page: String? = null) = FileNames.guess(url, cd, mime, page) { ext[it] }

    @Test fun keepsRealExtensionForGenericMime() {
        assertEquals("orion-arm64-v8a.apk", g("https://x/a", "attachment; filename=orion-arm64-v8a.apk", "application/octet-stream"))
        assertEquals("setup.zip", g("https://x/files/setup.zip?t=1", null, "application/octet-stream"))
    }
    @Test fun rfc5987() {
        assertEquals("résumé final.pdf", g("https://x/d", "attachment; filename=\"fallback.pdf\"; filename*=UTF-8''r%C3%A9sum%C3%A9%20final.pdf", null))
    }
    @Test fun quotedWithSemicolon() {
        assertEquals("a;b.txt", g("https://x/d", "attachment; filename=\"a;b.txt\"", "text/plain"))
    }
    @Test fun pageNameWins() {
        assertEquals("export.csv", g("blob:https://x/123", null, "text/csv", "export.csv"))
    }
    @Test fun addsExtensionOnlyWhenMissing() {
        assertEquals("report.pdf", g("https://x/report", null, "application/pdf"))
        assertEquals("download", g("https://x/", null, "application/octet-stream"))
    }
    @Test fun sanitises() {
        assertEquals("passwd", FileNames.clean("../../etc/passwd"))
        assertEquals("a_b_.txt", g("https://x/d", "attachment; filename=\"a:b?.txt\"", null))
    }
}
