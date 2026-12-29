package app.ember.browser.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class NavigationLayoutTest {
    @Test fun dropReordersOrAdds() {
        val ids = listOf("tabs", "menu")
        assertEquals(listOf("tabs", "reload", "menu"), NavigationLayout.drop(ids, "reload", "menu"))
        assertEquals(listOf("menu", "tabs"), NavigationLayout.drop(ids, "tabs", "menu"))
    }
    @Test fun fullPillProtectsMenuAndReplacesOnlyTarget() {
        val ids = listOf("newtab", "tabs", "back", "menu")
        assertEquals(null, NavigationLayout.drop(ids, "reload", "menu"))
        assertEquals(null, NavigationLayout.drop(ids, "reload", null))
        assertEquals(listOf("newtab", "tabs", "reload", "menu"), NavigationLayout.drop(ids, "reload", "back"))
    }
    private val available = setOf("menu", "tabs", "reload", "newtab", "back")
    @Test fun menuSurvivesEmptyOrInvalidLayouts() {
        assertEquals(listOf("menu"), NavigationLayout.buttons("", available))
        assertEquals(listOf("tabs", "menu"), NavigationLayout.buttons("bad,tabs,tabs", available))
    }
    @Test fun menuKeepsItsPosition() {
        assertEquals(listOf("menu", "tabs"), NavigationLayout.buttons("menu,tabs,menu", available))
    }
    @Test fun overfullLayoutsReserveMenuSlot() {
        assertEquals(listOf("back", "tabs", "newtab", "menu"), NavigationLayout.buttons("back,tabs,newtab,reload,menu", available))
    }
    @Test fun individualDirectionsRespectThresholds() {
        assertEquals("left", NavigationLayout.direction(-48f, 0f, 48))
        assertEquals("right", NavigationLayout.direction(48f, 2f, 48))
        assertEquals("up", NavigationLayout.direction(4f, -72f, 72))
        assertEquals("down", NavigationLayout.direction(0f, 32f, 32))
        assertEquals(null, NavigationLayout.direction(50f, 49f, 48))
        assertEquals(null, NavigationLayout.direction(-47f, 0f, 48))
    }
    @Test fun compactDockLeavesSpaceForMedia() {
        assertEquals(280f, NavigationLayout.dockWidth(320f, 0f), 0f)
        assertEquals(234f, NavigationLayout.dockWidth(320f, 46f), 0f)
    }
    @Test fun wideWindowsKeepControlsTogether() {
        assertEquals(400f, NavigationLayout.dockWidth(920f, 0f), 0f)
    }
    @Test fun compactClearanceTracksSizeAndGap() {
        assertEquals(54, NavigationLayout.clearance(true))
        assertEquals(72, NavigationLayout.clearance(true, 54, 12))
        assertEquals(60, NavigationLayout.clearance(false))
    }
    @Test fun leftAndRightChangeTabs() {
        assertEquals(NavigationLayout.Action.NEXT, NavigationLayout.gesture(-48f, 8f, NavigationLayout.Swipe.TABS, true, 48))
        assertEquals(NavigationLayout.Action.PREVIOUS, NavigationLayout.gesture(48f, 8f, NavigationLayout.Swipe.TABS, true, 48))
    }
    @Test fun historyStaysSeparateFromTabs() {
        assertEquals(NavigationLayout.Action.BACK, NavigationLayout.gesture(60f, 0f, NavigationLayout.Swipe.HISTORY, true, 48))
        assertEquals(NavigationLayout.Action.FORWARD, NavigationLayout.gesture(-60f, 0f, NavigationLayout.Swipe.HISTORY, true, 48))
    }
    @Test fun shortAndDiagonalDragsDoNothing() {
        assertEquals(null, NavigationLayout.gesture(60f, 0f, NavigationLayout.Swipe.TABS, true, 72))
        assertEquals(null, NavigationLayout.gesture(60f, -60f, NavigationLayout.Swipe.TABS, true, 48))
    }
    @Test fun walletAndHorizontalSwipesAreIndependent() {
        assertEquals(NavigationLayout.Action.WALLET, NavigationLayout.gesture(8f, -64f, NavigationLayout.Swipe.OFF, true, 48))
        assertEquals(null, NavigationLayout.gesture(8f, -64f, NavigationLayout.Swipe.TABS, false, 48))
        assertEquals(null, NavigationLayout.gesture(64f, 0f, NavigationLayout.Swipe.OFF, true, 48))
    }
    @Test fun hostTakesPrecedenceOverPageTitle() {
        assertEquals("example.org", NavigationLayout.addressLabel("www.example.org", "Another site"))
        assertEquals("Search", NavigationLayout.addressLabel(null, "Search"))
    }
}
