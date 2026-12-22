package app.ember.browser.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class PdfViewerTest {

    @Test
    fun renderSizeCapsExtremeTallPages() {
        val (w, h) = PdfViewer.computeRenderSize(pageW = 100, pageH = 20_000, targetW = 1080)
        assertTrue("width=$w must be > 0", w > 0)
        assertTrue("height=$h must be <= ${PdfViewer.MAX_RENDER_HEIGHT}", h <= PdfViewer.MAX_RENDER_HEIGHT)
        assertTrue("pixels=${w.toLong() * h} must be <= ${PdfViewer.MAX_RENDER_PIXELS}", w.toLong() * h <= PdfViewer.MAX_RENDER_PIXELS)
    }

    @Test
    fun renderSizeKeepsNormalA4Sharp() {
        val (w, h) = PdfViewer.computeRenderSize(pageW = 595, pageH = 842, targetW = 1080)
        assertTrue(w == 1080)
        assertTrue(h in 1500..1560)
    }
}
