package app.ember.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadsTest {
    @Test fun exceedsDataUrlCapChecksBase64AndRawLengths() {
        assertFalse(Downloads.exceedsDataUrlCap(100, isBase64 = true, maxBytes = 75))
        assertTrue(Downloads.exceedsDataUrlCap(102, isBase64 = true, maxBytes = 75))
        assertFalse(Downloads.exceedsDataUrlCap(75, isBase64 = false, maxBytes = 75))
        assertTrue(Downloads.exceedsDataUrlCap(76, isBase64 = false, maxBytes = 75))
        assertTrue(Downloads.exceedsDataUrlCap(-1, isBase64 = false, maxBytes = 75))
    }
}
