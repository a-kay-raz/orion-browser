package app.ember.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopNavigationTest {
    @Test fun crossSiteLinksCarryDesktopThroughMultipleHops() {
        var desktop = true
        repeat(3) {
            desktop = DesktopNavigation.useDesktop(siteEnabled = false, sourceDesktop = desktop, followingLink = true)
            assertTrue(desktop)
        }
    }

    @Test fun freshAddressDoesNotInheritDesktop() {
        assertFalse(DesktopNavigation.useDesktop(siteEnabled = false, sourceDesktop = true, followingLink = false))
    }

    @Test fun turningDesktopOffStopsInheritance() {
        assertFalse(DesktopNavigation.useDesktop(siteEnabled = false, sourceDesktop = false, followingLink = true))
    }

    @Test fun savedDesktopStillAppliesToLinksAndDirectVisits() {
        assertTrue(DesktopNavigation.useDesktop(siteEnabled = true, sourceDesktop = false, followingLink = true))
        assertTrue(DesktopNavigation.useDesktop(siteEnabled = true, sourceDesktop = false, followingLink = false))
    }
}
