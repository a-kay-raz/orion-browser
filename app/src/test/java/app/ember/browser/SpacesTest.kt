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

        // Float timestamps/numbers in JSON must not wipe custom Spaces.
        val withFloat = """[{"id":"default","name":"OSIRIS","color":-11563273,"isolated":false,"created":0.0},{"id":"a1b2c3d4e5","name":"Work","color":-7639817,"isolated":true,"created":1.5e2}]"""
        val parsedFloat = Spaces.decodeJson(withFloat)
        assertEquals(2, parsedFloat.size)
        assertEquals("Work", parsedFloat[1].name)
        assertEquals(150L, parsedFloat[1].created)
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
        assertEquals(Spaces.DEFAULT_NAME, out[0].name)
        assertFalse(out[0].isolated)
        assertEquals(Spaces.MAX_NAME_LEN, out[2].name.length)
        assertFalse(Spaces.canDelete(Spaces.DEFAULT_ID))
        assertTrue(Spaces.canDelete(work.id))
    }

    @Test fun unpinnedInSpaceLeavesOtherSpacesAndPinnedUntouched() {
        data class Item(val id: Long, val sp: String, val pinned: Boolean)
        val all = listOf(
            Item(1, "default", false),
            Item(2, "default", true),
            Item(3, work.id, false),
            Item(4, work.id, true),
            Item(5, read.id, false),
        )
        assertEquals(listOf(3L), Spaces.unpinnedInSpace(all, work.id, { it.sp }, { it.pinned }).map { it.id })
        assertEquals(listOf(1L), Spaces.unpinnedInSpace(all, "default", { it.sp }, { it.pinned }).map { it.id })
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

    @Test fun spaceFanModeAndReleaseOutcomes() {
        assertEquals(SpaceFanMath.FanMode.SWITCH, SpaceFanMath.fanModeFor(isHome = false, isInternal = false, incognito = false))
        assertEquals(SpaceFanMath.FanMode.SWITCH, SpaceFanMath.fanModeFor(isHome = true, isInternal = false, incognito = false))
        assertEquals(SpaceFanMath.FanMode.SWITCH, SpaceFanMath.fanModeFor(isHome = false, isInternal = true, incognito = false))
        assertEquals(SpaceFanMath.FanMode.SWITCH, SpaceFanMath.fanModeFor(isHome = false, isInternal = false, incognito = true))

        assertEquals(
            SpaceFanMath.FanAction.MOVE,
            SpaceFanMath.resolveFanRelease(work.id, Spaces.DEFAULT_ID, pulledUp = true, SpaceFanMath.FanMode.MOVE),
        )
        assertEquals(
            SpaceFanMath.FanAction.SWITCH,
            SpaceFanMath.resolveFanRelease(work.id, Spaces.DEFAULT_ID, pulledUp = true, SpaceFanMath.FanMode.SWITCH),
        )
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveFanRelease(Spaces.DEFAULT_ID, Spaces.DEFAULT_ID, pulledUp = true, SpaceFanMath.FanMode.MOVE),
        )
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveFanRelease(null, Spaces.DEFAULT_ID, pulledUp = false, SpaceFanMath.FanMode.MOVE),
        )
        // Empty release once the fan is open cancels (no Wallet fallback); Wallet is flick-only.
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveFanRelease(null, Spaces.DEFAULT_ID, pulledUp = true, SpaceFanMath.FanMode.MOVE),
        )
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveFanRelease(null, Spaces.DEFAULT_ID, pulledUp = true, SpaceFanMath.FanMode.SWITCH),
        )
    }

    @Test fun spaceFanLayoutArcWrapsAndHitTests() {
        // 4 orbs form a single symmetric arc where middle orbs lift higher than outer orbs.
        val arc = SpaceFanMath.computeOrbCenters(
            count = 4, centerX = 180f, anchorBottomY = 600f, maxWidth = 332f, orbSize = 46f, gap = 14f,
        )
        assertEquals(4, arc.size)
        assertTrue(arc[1].y < arc[0].y)
        assertEquals(arc[0].y, arc[3].y, 0.01f)
        assertTrue(arc.all { it.x in 37f..323f })

        // 10 orbs split into two non-overlapping rows within screen bounds.
        val twoRows = SpaceFanMath.computeOrbCenters(
            count = 10, centerX = 180f, anchorBottomY = 600f, maxWidth = 332f, orbSize = 46f, gap = 14f,
        )
        assertEquals(10, twoRows.size)
        assertTrue(twoRows.take(5).all { it.y < twoRows.drop(5).minOf { b -> b.y } })
        assertTrue(twoRows.all { it.x in 37f..323f })

        assertEquals(1, SpaceFanMath.hitTestOrb(arc[1].x + 5f, arc[1].y - 4f, arc, hitRadius = 36f))
        assertEquals(-1, SpaceFanMath.hitTestOrb(arc[1].x, arc[1].y - 80f, arc, hitRadius = 36f))
        assertEquals(-1, SpaceFanMath.hitTestOrb(0f, 0f, emptyList(), hitRadius = 36f))

        // Single-Space pull-up-and-hold "+" Create Space release rules.
        assertEquals(
            SpaceFanMath.FanAction.CREATE_SPACE,
            SpaceFanMath.resolveCreateRelease(hoveredCreate = true, pulledUp = true),
        )
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveCreateRelease(hoveredCreate = false, pulledUp = true),
        )
        assertEquals(
            SpaceFanMath.FanAction.CANCEL,
            SpaceFanMath.resolveCreateRelease(hoveredCreate = false, pulledUp = false),
        )
    }
}
