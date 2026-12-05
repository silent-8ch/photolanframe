package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TiltTest {
    private val eps = 1e-9

    @Test fun senseCarriesOnlyGravity() {
        val o = JSONObject(Tilt.encode(Vec3(0.004, 9.806, -1.2345)))
        assertEquals("sense", o.getString("type"))
        assertEquals(setOf("type", "gravity"), o.keys().asSequence().toSet())
        val g = o.getJSONArray("gravity")
        assertEquals(0.0, g.getDouble(0), eps); assertEquals(9.81, g.getDouble(1), eps); assertEquals(-1.23, g.getDouble(2), eps)
        val none = JSONObject(Tilt.encode(null))
        assertTrue(none.has("gravity") && none.isNull("gravity"))
        assertEquals(Vec3(0.0, 9.81, -1.23), Tilt.decodeGravity(o))
    }

    @Test fun gravityIsValidated() {
        fun g(v: String) = Tilt.decodeGravity(JSONObject("{\"type\":\"sense\",\"gravity\":$v}"))
        assertEquals(Vec3(0.0, 9.8, 0.0), g("[0,9.8,0]"))
        assertEquals(Vec3(0.0, 2.0, 0.0), g("[0,2,0]"))
        assertEquals(Vec3(0.0, 0.0, -20.0), g("[0,0,-20]"))
        assertNull(g("[0,1.9,0]"))   // too short
        assertNull(g("[0,20.1,0]"))  // too long
        assertNull(g("[0,9.8]"))
        assertNull(g("[0,9.8,0,0]"))
        assertNull(g("[0,\"9.8\",0]"))
        assertNull(g("[0,null,0]"))
        assertNull(g("null"))
        assertNull(g("9.8"))
        assertNull(Tilt.decodeGravity(JSONObject("{\"type\":\"sense\"}")))
        // anything else an older client sends is not looked at
        assertEquals(Vec3(0.0, 9.8, 0.0), Tilt.decodeGravity(JSONObject("{\"status\":\"ok\",\"faces\":[{}],\"gravity\":[0,9.8,0]}")))
    }

    @Test fun downIsTheUnitAverage() {
        assertNull(Tilt.down(emptyList()))
        val one = Tilt.down(listOf(Vec3(0.0, 9.8, 0.0)))!!
        assertEquals(Vec3(0.0, 1.0, 0.0), one)
        // each vector counts the same whatever its length
        val two = Tilt.down(listOf(Vec3(0.0, 5.0, 0.0), Vec3(0.0, 0.0, -15.0)))!!
        assertEquals(0.0, two.x, eps); assertEquals(Math.sqrt(0.5), two.y, eps); assertEquals(-Math.sqrt(0.5), two.z, eps)
        // opposite vectors cancel out: no direction
        assertNull(Tilt.down(listOf(Vec3(0.0, 9.8, 0.0), Vec3(0.0, -9.8, 0.0))))
        assertNull(Tilt.down(listOf(Vec3(0.0, 0.0, 0.0))))
    }

    @Test fun tiltIsDegreesLeaningBack() {
        assertEquals(0.0, Tilt.tiltDeg(Vec3(0.0, 1.0, 0.0)), eps)
        val t = Math.toRadians(12.0)
        assertEquals(12.0, Tilt.tiltDeg(Vec3(0.0, Math.cos(t), -Math.sin(t))), eps)
        assertEquals(90.0, Tilt.tiltDeg(Vec3(0.0, 0.0, -1.0)), eps)
        assertEquals(-10.0, Tilt.tiltDeg(Vec3(0.0, Math.cos(Math.toRadians(10.0)), Math.sin(Math.toRadians(10.0)))), eps)
    }

    @Test fun timings() {
        assertEquals(1_000L, Tilt.INTERVAL_MS)
        assertEquals(3_000L, Tilt.FRESH_MS)
        assertEquals(8, Tilt.MAX_PER_SECOND)
    }
}
