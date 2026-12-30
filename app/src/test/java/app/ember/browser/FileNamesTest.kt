package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class FileNamesTest {
    @Test fun duplicateApkKeepsExtension() {
        val used = setOf("OSIRIS.apk", "OSIRIS (1).apk")
        assertEquals("OSIRIS (2).apk", FileNames.available("OSIRIS.apk", used::contains))
        assertEquals("archive (1)", FileNames.available("archive") { it == "archive" })
    }
    @Test fun githubReleaseUsesAttachmentInsteadOfAssetId() {
        assertEquals("OSIRIS V4.apk", FileNames.guess("https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?x=1", "attachment; filename*=UTF-8''OSIRIS%20V4.apk", "application/octet-stream"))
    }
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
    @Test fun githubMarkdownAndMismatchedMimesKeepExtension() {
        val androidMimeForExt = mapOf("txt" to "text/plain", "zip" to "application/zip", "apk" to "application/vnd.android.package-archive", "jpeg" to "image/jpeg", "ts" to "video/mp2ts")
        val androidExtForMime = mapOf("text/plain" to "txt", "application/zip" to "zip", "image/jpeg" to "jpg", "video/mp2ts" to "ts")

        assertEquals("text/markdown", FileNames.storageMimeFor("README.md", "text/plain; charset=utf-8", androidMimeForExt::get, androidExtForMime::get))
        assertEquals(true, FileNames.hasConflictingServerMime("README.md", "text/plain; charset=utf-8", androidMimeForExt::get, androidExtForMime::get))
        assertEquals("application/octet-stream", FileNames.storageMimeFor("workflow.yml", "text/plain", androidMimeForExt::get, androidExtForMime::get))
        assertEquals("application/octet-stream", FileNames.storageMimeFor("notes.customext", "text/plain", androidMimeForExt::get, androidExtForMime::get))
        assertEquals("application/octet-stream", FileNames.storageMimeFor("index.ts", "text/plain", androidMimeForExt::get, androidExtForMime::get))
        assertEquals("application/vnd.android.package-archive", FileNames.storageMimeFor("app.apk", "application/zip", androidMimeForExt::get, androidExtForMime::get))
        assertEquals(true, FileNames.hasConflictingServerMime("app.apk", "application/zip", androidMimeForExt::get, androidExtForMime::get))
        assertEquals(false, FileNames.hasConflictingServerMime("app.apk", "application/octet-stream", androidMimeForExt::get, androidExtForMime::get))
        assertEquals(false, FileNames.hasConflictingServerMime("photo.jpeg", "image/jpeg", androidMimeForExt::get, androidExtForMime::get))
        assertEquals(false, FileNames.hasConflictingServerMime("notes.txt", "text/plain", androidMimeForExt::get, androidExtForMime::get))
        assertEquals("md", FileNames.extensionForMime("text/markdown; charset=utf-8") { "markdown" })
        assertEquals("README.md", FileNames.guess("https://x/README", null, "text/markdown") { "markdown" })
        assertEquals(
            "application/octet-stream",
            FileNames.storageMimeFor("README.md", "text/plain", { null }, { if (it == "text/markdown") "markdown" else null }),
        )
    }
}
