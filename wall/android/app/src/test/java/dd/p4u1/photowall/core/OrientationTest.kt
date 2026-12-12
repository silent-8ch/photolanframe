package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationTest {
    @Test fun planForcesTheWantedOrientationWhenAllowed() {
        for (r in listOf(0, 90, 180, 270)) {
            assertEquals(OrientationPlan(r, 0), Orientation.plan(r, upsideDownRefused = false))
        }
    }

    @Test fun planTurnsTheContentWhenUpsideDownIsRefused() {
        assertEquals(OrientationPlan(0, 180), Orientation.plan(180, upsideDownRefused = true))
        // the other rotations are untouched on such a phone
        assertEquals(OrientationPlan(0, 0), Orientation.plan(0, upsideDownRefused = true))
        assertEquals(OrientationPlan(90, 0), Orientation.plan(90, upsideDownRefused = true))
        assertEquals(OrientationPlan(270, 0), Orientation.plan(270, upsideDownRefused = true))
    }

    @Test fun planTreatsInvalidRotationAsUpright() {
        assertEquals(OrientationPlan(0, 0), Orientation.plan(45, upsideDownRefused = false))
        assertEquals(OrientationPlan(0, 0), Orientation.plan(-180, upsideDownRefused = true))
    }

    @Test fun naturalPortraitFromCurrentRotationAndSize() {
        assertTrue(Orientation.naturalPortrait(0, 1080, 2400))
        assertTrue(Orientation.naturalPortrait(2, 1080, 2400))
        assertTrue(Orientation.naturalPortrait(1, 2400, 1080))
        assertTrue(Orientation.naturalPortrait(3, 2400, 1080))
        // a tablet whose rotation 0 is landscape
        assertFalse(Orientation.naturalPortrait(0, 2560, 1600))
        assertFalse(Orientation.naturalPortrait(1, 1600, 2560))
        assertFalse(Orientation.naturalPortrait(0, 1000, 1000))
    }

    @Test fun refusalIsSeenOnlyWhenUpsideDownWasWantedAndDidNotHappen() {
        // stayed upright, or stuck in the previous landscape
        assertTrue(Orientation.refusesUpsideDown(180, 0, 1080, 2400))
        assertTrue(Orientation.refusesUpsideDown(180, 1, 2400, 1080))
        assertTrue(Orientation.refusesUpsideDown(180, 3, 2400, 1080))
        // honoured
        assertFalse(Orientation.refusesUpsideDown(180, 2, 1080, 2400))
        // not asked for
        assertFalse(Orientation.refusesUpsideDown(0, 0, 1080, 2400))
        assertFalse(Orientation.refusesUpsideDown(90, 3, 2400, 1080))
        // natural-landscape display: never decided
        assertFalse(Orientation.refusesUpsideDown(180, 0, 2560, 1600))
        assertFalse(Orientation.refusesUpsideDown(180, 1, 1600, 2560))
    }

    @Test fun effectiveRotationAddsTheContentTurn() {
        assertEquals(0, Orientation.effectiveRotation(0, 0))
        assertEquals(2, Orientation.effectiveRotation(0, 180))
        assertEquals(3, Orientation.effectiveRotation(1, 180))
        assertEquals(0, Orientation.effectiveRotation(2, 180))
        assertEquals(1, Orientation.effectiveRotation(3, 180))
        assertEquals(3, Orientation.effectiveRotation(-1, 0))
    }

    @Test fun gravityFollowsTheContentTurn() {
        // phone upright, content turned 180°: "down" on the content is the opposite of "down" on the display
        val display = Gravity.toInterface(0.0, 9.81, 0.0, 0)!!
        val content = Gravity.toInterface(0.0, 9.81, 0.0, Orientation.effectiveRotation(0, 180))!!
        assertEquals(-display.x, content.x, 1e-9)
        assertEquals(-display.y, content.y, 1e-9)
        assertEquals(display.z, content.z, 1e-9)
    }
}
