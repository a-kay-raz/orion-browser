package app.ember.browser

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import org.junit.Assert.*
import org.junit.Test

class AttachmentTransferTest {
    private fun copy(name: String, bytes: String, length: Long) = ByteArrayOutputStream().also { out ->
        AttachmentTransfer.copy(bytes.byteInputStream(), out, length, name) { _, _ -> }
    }.toString("UTF-8")
    @Test fun invoiceWithoutLengthAndApkWithLength() {
        assertEquals("%PDF-test", copy("invoice.pdf", "%PDF-test", -1))
        assertEquals("PK\u0003\u0004test", copy("app.apk", "PK\u0003\u0004test", 8))
    }
    @Test fun htmlAndShortWritesAreNotSaved() {
        assertThrows(IOException::class.java) { copy("file.pdf", "<html>", -1) }
        assertThrows(IOException::class.java) { copy("file.apk", "PK\u0003\u0004", 90) }
        assertThrows(IOException::class.java) { copy("file.apk", "PK", -1) }
        assertThrows(IOException::class.java) { AttachmentTransfer.checkResponse(200, "text/html; charset=utf-8", "file.zip") }
        assertThrows(IOException::class.java) { AttachmentTransfer.checkResponse(206, null, "file.zip") }
    }
    @Test fun redirectsDoNotShareOriginAcrossHostsOrPorts() {
        val from = URL("https://github.com/a")
        assertTrue(AttachmentTransfer.sameOrigin(from, URL("https://github.com:443/b")))
        assertFalse(AttachmentTransfer.sameOrigin(from, URL("https://github.com:8443/a")))
        assertFalse(AttachmentTransfer.sameOrigin(from, URL("https://release-assets.githubusercontent.com/a")))
    }
    @Test fun fallbackMatchesExactSitesAndPdf() {
        assertTrue(AttachmentTransfer.eligible("raw.githubusercontent.com", "osiris.apk"))
        assertTrue(AttachmentTransfer.eligible("www.flipkart.com", "invoice"))
        assertTrue(AttachmentTransfer.eligible("example.org", "Invoice.PDF"))
        assertFalse(AttachmentTransfer.eligible("notflipkart.com", "file.zip"))
    }
}
