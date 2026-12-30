package app.ember.browser.ui

import org.junit.Assert.assertEquals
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

    @Test
    fun fittedRectCentersLetterboxedPage() {
        val rect = PdfViewer.computeFittedRect(pageW = 500f, pageH = 1000f, viewW = 1000f, viewH = 1000f)
        assertEquals(250f, rect.left, 0.01f)
        assertEquals(0f, rect.top, 0.01f)
        assertEquals(750f, rect.right, 0.01f)
        assertEquals(1000f, rect.bottom, 0.01f)
    }

    @Test
    fun clampPagePointMapsAndBoundsCoordinates() {
        val fitted = PdfViewer.FittedRect(100f, 0f, 600f, 1000f)
        assertEquals(0 to 0, PdfViewer.clampPagePoint(0f, -50f, fitted, 500, 1000))
        assertEquals(250 to 500, PdfViewer.clampPagePoint(350f, 500f, fitted, 500, 1000))
        assertEquals(500 to 1000, PdfViewer.clampPagePoint(900f, 1400f, fitted, 500, 1000))
    }

    @Test
    fun joinSelectedTextAvoidsDuplicateNewlines() {
        assertEquals("Hello\nWorld", PdfViewer.joinSelectedText(listOf("Hello", "World")))
        assertEquals("Hello\nWorld", PdfViewer.joinSelectedText(listOf("Hello\n", "World")))
        assertEquals("Single line", PdfViewer.joinSelectedText(listOf("", "Single line", "")))
    }
}
