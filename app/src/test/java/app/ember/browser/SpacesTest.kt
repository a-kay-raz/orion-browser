package app.ember.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpacesTest {

    private val work = Space("a1b2c3d4e5", "Work", 0xFF8B6CF7.toInt(), isolated = true, created = 100L)
    private val read = Space("1122334455", "Research", 0xFF14B8A6.toInt(), isolated = false, created = 200L)

    @Test fun jsonRoundTripAndCorruptionFallback() {
        val original = listOf(Spaces.defaultSpace(), work, read)
        val encoded = Spaces.encodeJson(original)
        val decoded = Spaces.decodeJson(encoded)
        assertEquals(3, decoded.size)
        assertEquals(Spaces.DEFAULT_ID, decoded[0].id)
        assertFalse(decoded[0].isolated)
        assertEquals("Work", decoded[1].name)
        assertTrue(decoded[1].isolated)
        assertEquals(work.color, decoded[1].color)
        assertEquals("Research", decoded[2].name)
        assertFalse(decoded[2].isolated)

        // Malformed / blank JSON falls back safely to non-isolated default Space.
        assertEquals(listOf(Spaces.defaultSpace()), Spaces.decodeJson(""))
        assertEquals(listOf(Spaces.defaultSpace()), Spaces.decodeJson("not json{{{"))
        assertEquals(listOf(Spaces.defaultSpace()), Spaces.decodeJson("[]"))
    }

    @Test fun sanitizeSpacesProtectsDefaultAndDropsInvalidIds() {
        val bad = listOf(
            Space(Spaces.DEFAULT_ID, "  Main\nSpace  ", 0xFF000000.toInt(), isolated = true),
            Space("incognito", "Bad", 0xFF111111.toInt(), isolated = true),
            Space("../evil", "Bad", 0xFF111111.toInt(), isolated = true),
            work,
            work.copy(name = "Duplicate"),
            Space("deadbeef01", "A".repeat(40), 0xFF222222.toInt(), isolated = false),
        )
        val out = Spaces.sanitizeSpaces(bad)
        assertEquals(listOf(Spaces.DEFAULT_ID, work.id, "deadbeef01"), out.map { it.id })
        assertEquals("Main Space", out[0].name)
        assertFalse(out[0].isolated)
        assertEquals(Spaces.MAX_NAME_LEN, out[2].name.length)
        assertFalse(Spaces.canDelete(Spaces.DEFAULT_ID))
        assertTrue(Spaces.canDelete(work.id))
    }

    @Test fun unknownSpaceFallsBackToDefault() {
        val list = listOf(Spaces.defaultSpace(), work)
        assertEquals(Spaces.DEFAULT_ID, Spaces.resolveSpaceId(null, list))
        assertEquals(Spaces.DEFAULT_ID, Spaces.resolveSpaceId("deleted123", list))
        assertEquals(work.id, Spaces.resolveSpaceId(work.id, list))
        assertEquals(Spaces.DEFAULT_ID, Spaces.nextActiveAfterDelete(work.id, work.id, listOf(Spaces.defaultSpace())))
        assertEquals(read.id, Spaces.nextActiveAfterDelete(read.id, work.id, listOf(Spaces.defaultSpace(), read)))
    }

    @Test fun profileNamingIsolationAndOrphanDetection() {
        assertNull(Spaces.profileNameFor(Spaces.defaultSpace(), incognito = false, multiProfileSupported = true))
        assertNull(Spaces.profileNameFor(read, incognito = false, multiProfileSupported = true))
        assertEquals("space_${work.id}", Spaces.profileNameFor(work, incognito = false, multiProfileSupported = true))
        assertEquals(Spaces.INCOGNITO_PROFILE, Spaces.profileNameFor(work, incognito = true, multiProfileSupported = true))
        assertNull(Spaces.profileNameFor(work, incognito = false, multiProfileSupported = false))
        assertNull(Spaces.profileNameFor(work, incognito = true, multiProfileSupported = false))

        assertTrue(Spaces.needsWebViewRebuild(Spaces.defaultSpace(), work, incognito = false, multiProfileSupported = true))
        assertFalse(Spaces.needsWebViewRebuild(Spaces.defaultSpace(), read, incognito = false, multiProfileSupported = true))
        assertFalse(Spaces.needsWebViewRebuild(Spaces.defaultSpace(), work, incognito = true, multiProfileSupported = true))
        assertFalse(Spaces.needsWebViewRebuild(Spaces.defaultSpace(), work, incognito = false, multiProfileSupported = false))

        assertEquals("i", Spaces.scopeKeyFor(work.id, incognito = true))
        assertEquals("s:${work.id}", Spaces.scopeKeyFor(work.id, incognito = false))

        val live = listOf(Spaces.defaultSpace(), work, read)
        assertFalse(Spaces.isOrphanProfile("space_${work.id}", live))
        assertTrue(Spaces.isOrphanProfile("space_${read.id}", live)) // non-isolated shouldn't hold a disk profile
        assertTrue(Spaces.isOrphanProfile("space_deadbeef99", live))
        assertFalse(Spaces.isOrphanProfile(Spaces.INCOGNITO_PROFILE, live))
    }

    @Test fun reorderWithinSpaceLeavesOtherSpacesUntouched() {
        data class Item(val id: Long, val sp: String)
        val initial = listOf(
            Item(1, "default"),
            Item(2, work.id),
            Item(3, "default"),
            Item(4, work.id),
            Item(5, read.id),
            Item(6, work.id),
        )
        val reordered = Spaces.reorderWithinSpace(initial, listOf(6L, 2L, 4L), work.id, { it.id }, { it.sp })
        assertEquals(listOf(1L, 6L, 3L, 2L, 5L, 4L), reordered.map { it.id })
        assertEquals(listOf(1L, 3L), Spaces.filterTabsForSpace(reordered, "default") { it.sp }.map { it.id })
    }
}
