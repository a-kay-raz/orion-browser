package app.ember.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun comparesVersionsAndPrereleases() {
        assertTrue(Updater.isNewer("0.10.0", "0.9.1"))
        assertFalse(Updater.isNewer("0.9.15-rc1", "0.9.15"))
        assertTrue(Updater.isNewer("0.9.15", "0.9.15-rc1"))
        assertTrue(Updater.isNewer("0.9.15-rc2", "0.9.15-rc1"))
        assertTrue(Updater.isNewer("0.9.15-rc1", "0.9.14"))
        assertFalse(Updater.isNewer("1.0.0+build1", "1.0.0+build2"))
    }
}
