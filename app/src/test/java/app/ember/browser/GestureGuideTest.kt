package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureGuideTest {

    @Test
    fun freshInstallGetsFullOrderedTour() {
        val (seeded, seen) = GestureGuide.seedIfNeeded(
            wasSeeded = false,
            currentSeen = emptySet(),
            isExistingUser = false,
        )
        assertTrue(seeded)
        assertTrue(seen.isEmpty())
        val steps = GestureGuide.pendingSteps(seen)
        assertEquals(GestureGuide.ALL_STEPS.size, steps.size)
        assertEquals("tap_search", steps.first().id)
        assertEquals("swipe_up_hold_space_fan", steps.last().id)
    }

    @Test
    fun upgradingUserOnlySeesNewGestures() {
        val (seeded, seen) = GestureGuide.seedIfNeeded(
            wasSeeded = false,
            currentSeen = emptySet(),
            isExistingUser = true,
        )
        assertTrue(seeded)
        assertEquals(GestureGuide.BASELINE_IDS, seen)
        val pending = GestureGuide.pendingSteps(seen).map { it.id }
        assertEquals(listOf("chevron_back_fwd", "swipe_up_hold_space_fan"), pending)
    }

    @Test
    fun alreadySeededEmptySetDoesNotReSeedAsExisting() {
        val (seeded, seen) = GestureGuide.seedIfNeeded(
            wasSeeded = true,
            currentSeen = emptySet(),
            isExistingUser = true,
        )
        assertTrue(seeded)
        assertTrue(seen.isEmpty())
        assertEquals(GestureGuide.ALL_STEPS.size, GestureGuide.pendingSteps(seen).size)
    }

    @Test
    fun skipMarksEntireQueueSeenAndReplayIgnoresSeen() {
        val queue = GestureGuide.pendingSteps(GestureGuide.BASELINE_IDS)
        assertEquals(2, queue.size)
        val updated = GestureGuide.markSeen(GestureGuide.BASELINE_IDS, queue.map { it.id })
        assertTrue(GestureGuide.pendingSteps(updated).isEmpty())

        val replay = GestureGuide.pendingSteps(updated, replayAll = true)
        assertEquals(GestureGuide.ALL_STEPS.size, replay.size)
    }

    @Test
    fun futureAddedGestureShowsOnlyThatStepToUpdatedUsers() {
        val seenAllCurrent = GestureGuide.ALL_STEPS.map { it.id }.toSet()
        val futureStep = GestureStep(
            id = "pinch_tabs",
            title = "Pinch for grid",
            desc = "Pinch in anywhere to open Wallet.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.HOLD,
            isBaseline = false,
        )
        val pending = GestureGuide.pendingSteps(seenAllCurrent, catalog = GestureGuide.ALL_STEPS + futureStep)
        assertEquals(listOf("pinch_tabs"), pending.map { it.id })
    }

    @Test
    fun catalogHasUniqueIdsAndNonEmptyCopy() {
        val ids = GestureGuide.ALL_STEPS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(GestureGuide.ALL_STEPS.all { it.title.isNotBlank() && it.desc.isNotBlank() })
        assertFalse(GestureGuide.BASELINE_IDS.contains("chevron_back_fwd"))
        assertFalse(GestureGuide.BASELINE_IDS.contains("swipe_up_hold_space_fan"))
    }
}
