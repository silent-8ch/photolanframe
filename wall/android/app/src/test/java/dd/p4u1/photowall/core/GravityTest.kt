package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GravityTest {
    private val g = 9.8

    private fun assertVec(ex: Double, ey: Double, ez: Double, v: Vec3?) {
        requireNotNull(v)
        assertEquals(ex, v.x, 1e-9)
        assertEquals(ey, v.y, 1e-9)
        assertEquals(ez, v.z, 1e-9)
    }

    // Sensor readings are the reaction in natural axes (+y toward the natural top), pointing up at rest.

    @Test fun rotation0UprightPointsDownTheScreen() {
        assertVec(0.0, g, 0.0, Gravity.toInterface(0.0, g, 0.0, 0))
    }

    @Test fun rotation90UprightPointsDownTheScreen() {
        // turned a quarter counter-clockwise: the natural right side is now on top
        assertVec(0.0, g, 0.0, Gravity.toInterface(g, 0.0, 0.0, 1))
    }

    @Test fun rotation180UprightPointsDownTheScreen() {
        assertVec(0.0, g, 0.0, Gravity.toInterface(0.0, -g, 0.0, 2))
    }

    @Test fun rotation270UprightPointsDownTheScreen() {
        assertVec(0.0, g, 0.0, Gravity.toInterface(-g, 0.0, 0.0, 3))
    }

    @Test fun rollingTowardTheInterfaceRightInEachRotation() {
        // the ground is toward the interface's +x: the sensor's reaction points toward the interface's -x
        assertVec(g, 0.0, 0.0, Gravity.toInterface(-g, 0.0, 0.0, 0))
        assertVec(g, 0.0, 0.0, Gravity.toInterface(0.0, g, 0.0, 1))
        assertVec(g, 0.0, 0.0, Gravity.toInterface(g, 0.0, 0.0, 2))
        assertVec(g, 0.0, 0.0, Gravity.toInterface(0.0, -g, 0.0, 3))
    }

    @Test fun lyingFlatFaceUp() {
        for (r in 0..3) assertVec(0.0, 0.0, -g, Gravity.toInterface(0.0, 0.0, g, r))
    }

    @Test fun leaningBack() {
        val t = Math.toRadians(20.0)
        // natural portrait, top tilted away from the viewer: reaction gains +z
        assertVec(0.0, g * Math.cos(t), -g * Math.sin(t), Gravity.toInterface(0.0, g * Math.cos(t), g * Math.sin(t), 0))
        assertVec(0.0, g * Math.cos(t), -g * Math.sin(t), Gravity.toInterface(g * Math.cos(t), 0.0, g * Math.sin(t), 1))
    }

    @Test fun rotationWrapsAndRejectsNonFinite() {
        assertVec(0.0, g, 0.0, Gravity.toInterface(g, 0.0, 0.0, 5))
        assertVec(0.0, g, 0.0, Gravity.toInterface(-g, 0.0, 0.0, -1))
        assertNull(Gravity.toInterface(Double.NaN, 0.0, 0.0, 0))
        assertNull(Gravity.toInterface(0.0, Double.POSITIVE_INFINITY, 0.0, 0))
    }

    @Test fun averagerIsNullUntilAReading() {
        val a = GravityAverager(lowPass = false)
        assertNull(a.average())
        a.add(1L, 0.0, g, 0.0)
        assertVec(0.0, g, 0.0, a.average())
        a.clear()
        assertNull(a.average())
    }

    @Test fun averagerAveragesTheLastHalfSecond() {
        val a = GravityAverager(lowPass = false)
        val ms = 1_000_000L
        a.add(0L, 100.0, 0.0, 0.0) // drops out of the window
        a.add(600 * ms, 0.0, 9.0, 0.0)
        a.add(800 * ms, 0.0, 10.0, 1.0)
        a.add(1000 * ms, 0.0, 11.0, 2.0)
        assertVec(0.0, 10.0, 1.0, a.average())
    }

    @Test fun averagerIgnoresBadReadings() {
        val a = GravityAverager(lowPass = false)
        a.add(1000L, 0.0, g, 0.0)
        a.add(2000L, Double.NaN, 0.0, 0.0)
        a.add(500L, 50.0, 0.0, 0.0) // time going back
        assertVec(0.0, g, 0.0, a.average())
    }

    @Test fun lowPassDampsAShake() {
        val a = GravityAverager(lowPass = true)
        val ms = 1_000_000L
        a.add(0L, 0.0, g, 0.0)
        a.add(60 * ms, 20.0, g, 0.0) // one sharp jolt
        val v = a.average()!!
        // unfiltered the window average would be 10; filtered the jolt is cut to under a quarter
        assertTrue("x = ${v.x}", v.x > 0.0 && v.x < 2.5)
        assertEquals(g, v.y, 1e-9)
    }

    @Test fun lowPassSettlesOnASteadyReading() {
        val a = GravityAverager(lowPass = true)
        val ms = 1_000_000L
        a.add(0L, 0.0, 0.0, g)
        for (i in 1..100) a.add(i * 60 * ms, 0.0, g, 0.0)
        val v = a.average()!!
        assertEquals(0.0, v.x, 1e-6)
        assertEquals(g, v.y, 1e-6)
        assertEquals(0.0, v.z, 1e-6)
    }
}
