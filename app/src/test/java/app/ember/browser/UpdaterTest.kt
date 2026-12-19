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

    @Test fun devBuildsNeverCheckForUpdates() {
        // Release app: checks normally.
        assertTrue(Updater.shouldCheck("app.ember.browser", debuggable = false, versionName = "0.9.15"))
        // Debug buildType: .dev applicationId, -dev versionName, debuggable — all three signals.
        assertFalse(Updater.shouldCheck("app.ember.browser.dev", debuggable = true, versionName = "0.9.15-dev"))
        assertFalse(Updater.shouldCheck("app.ember.browser", debuggable = true, versionName = "0.9.15"))
        assertFalse(Updater.shouldCheck("app.ember.browser", debuggable = false, versionName = "0.9.15-dev"))
        assertFalse(Updater.shouldCheck("app.ember.browser.dev", debuggable = false, versionName = "0.9.15"))
    }
}
