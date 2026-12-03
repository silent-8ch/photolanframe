package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseLocatorTest {
    private fun dev(id: String, x: Double, y: Double = 0.0, rotation: Int = 0) =
        Device(id, id, "android", 1, true, 720, 1280, 60.0, 100.0, 1.0, x, y, 4.0, 10.0, rotation)

    /** The face a camera at [cam] would report for a person at [p]. */
    private fun faceToward(cam: Vec3, p: Vec3): SenseFace {
        val ax = Math.toDegrees(Math.atan((p.x - cam.x) / p.z))
        val ay = Math.toDegrees(Math.atan((p.y - cam.y) / p.z))
        val dist = Math.sqrt((p.x - cam.x).let { it * it } + (p.y - cam.y).let { it * it } + p.z * p.z)
        val aw = Math.toDegrees(2 * Math.atan(75.0 / dist))
        return SenseFace(0.4, 0.4, 0.1, 0.1, ax, ay, aw)
    }

    private fun ok(f: SenseFace?) = SenseReport(SenseCodec.OK, 60.0, 45.0, listOfNotNull(f))

    @Test fun cameraPointPerRotation() {
        val d = dev("a", 100.0, 200.0)
        assertEquals(Vec3(130.0, 195.0, 0.0), SenseLocator.cameraPoint(d))
        assertEquals(Vec3(162.0, 250.0, 0.0), SenseLocator.cameraPoint(d.copy(rotation = 90)))
        assertEquals(Vec3(130.0, 305.0, 0.0), SenseLocator.cameraPoint(d.copy(rotation = 180)))
        assertEquals(Vec3(98.0, 250.0, 0.0), SenseLocator.cameraPoint(d.copy(rotation = 270)))
    }

    @Test fun twoCamerasTriangulateThePerson() {
        val a = dev("a", 0.0); val b = dev("b", 400.0)
        val person = Vec3(250.0, -100.0, 1800.0)
        val now = 10_000L
        val reports = mapOf(
            "a" to (ok(faceToward(SenseLocator.cameraPoint(a), person)) to now),
            "b" to (ok(faceToward(SenseLocator.cameraPoint(b), person)) to now)
        )
        val fix = SenseLocator.locate(listOf(a, b), reports, now)!!
        assertEquals(2, fix.cameras)
        assertEquals(person.x, fix.point.x, 1.0)
        assertEquals(person.y, fix.point.y, 1.0)
        assertEquals(person.z, fix.point.z, 1.0)
    }

    @Test fun oneCameraUsesTheFaceSize() {
        val a = dev("a", 0.0)
        val person = Vec3(30.0, -5.0, 1200.0)
        val fix = SenseLocator.locate(listOf(a), mapOf("a" to (ok(faceToward(SenseLocator.cameraPoint(a), person)) to 0L)), 0L)!!
        assertEquals(1, fix.cameras)
        assertEquals(person.z, fix.point.z, 2.0)
        assertEquals(person.x, fix.point.x, 2.0)
    }

    @Test fun staleNotOkAndFacelessReportsAreIgnored() {
        val a = dev("a", 0.0)
        val f = faceToward(SenseLocator.cameraPoint(a), Vec3(0.0, 0.0, 1000.0))
        assertNull(SenseLocator.locate(listOf(a), mapOf("a" to (ok(f) to 0L)), SenseLocator.STALE_MS + 1))
        assertNull(SenseLocator.locate(listOf(a), mapOf("a" to (SenseReport(SenseCodec.ERROR, null, null, emptyList()) to 0L)), 0L))
        assertNull(SenseLocator.locate(listOf(a), mapOf("a" to (ok(null) to 0L)), 0L))
        assertNull(SenseLocator.locate(emptyList(), mapOf("a" to (ok(f) to 0L)), 0L))
        assertNotNull(SenseLocator.locate(listOf(a), mapOf("a" to (ok(f) to 0L)), SenseLocator.STALE_MS))
    }

    @Test fun parallelRaysFallBackToFaceSize() {
        val a = dev("a", 0.0); val b = dev("b", 400.0)
        val f = SenseFace(0.4, 0.4, 0.1, 0.1, 0.0, 0.0, 2 * Math.toDegrees(Math.atan(75.0 / 1500.0)))
        val fix = SenseLocator.locate(listOf(a, b), mapOf("a" to (ok(f) to 0L), "b" to (ok(f) to 0L)), 0L)!!
        assertEquals(1500.0, fix.point.z, 1.0)
        assertEquals(230.0, fix.point.x, 1.0) // midway between the two cameras (30 and 430)
    }

    @Test fun largestFaceWinsAndExtremeAnglesHaveNoRay() {
        val small = SenseFace(0.1, 0.1, 0.05, 0.05, -20.0, 0.0, 3.0)
        val big = SenseFace(0.5, 0.5, 0.2, 0.2, 10.0, 0.0, 8.0)
        assertEquals(big, SenseLocator.largestFace(ok(small).copy(faces = listOf(small, big))))
        assertNull(SenseLocator.direction(big.copy(ax = 89.0)))
        val d = SenseLocator.direction(big)!!
        assertEquals(1.0, Math.sqrt(d.x * d.x + d.y * d.y + d.z * d.z), 1e-9)
        assertTrue(d.x > 0)
    }
}
