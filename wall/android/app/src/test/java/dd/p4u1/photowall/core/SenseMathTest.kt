package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseMathTest {
    private fun deg(v: Double) = Math.toDegrees(v)

    private fun assertBox(expected: SenseBox, actual: SenseBox?) {
        assertTrue("box expected", actual != null)
        assertEquals(expected.x, actual!!.x, 1e-9)
        assertEquals(expected.y, actual.y, 1e-9)
        assertEquals(expected.w, actual.w, 1e-9)
        assertEquals(expected.h, actual.h, 1e-9)
    }

    // A 640x480 buffer; the box is in the upright image, as the detector reports it.

    @Test fun rotation0MirrorsXOnly() {
        assertBox(SenseBox(1 - 200 / 640.0, 50 / 480.0, 100 / 640.0, 120 / 480.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 0, true))
        assertBox(SenseBox(100 / 640.0, 50 / 480.0, 100 / 640.0, 120 / 480.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 0, false))
    }

    @Test fun rotation90SwapsTheUprightSize() {
        assertBox(SenseBox(1 - 200 / 480.0, 50 / 640.0, 100 / 480.0, 120 / 640.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 90, true))
        assertBox(SenseBox(100 / 480.0, 50 / 640.0, 100 / 480.0, 120 / 640.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 90, false))
    }

    @Test fun rotation180KeepsTheSize() {
        assertBox(SenseBox(1 - 200 / 640.0, 50 / 480.0, 100 / 640.0, 120 / 480.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 180, true))
    }

    @Test fun rotation270SwapsTheUprightSize() {
        assertBox(SenseBox(1 - 200 / 480.0, 50 / 640.0, 100 / 480.0, 120 / 640.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, 270, true))
        assertBox(SenseBox(1 - 200 / 480.0, 50 / 640.0, 100 / 480.0, 120 / 640.0), SenseMath.box(100.0, 50.0, 200.0, 170.0, 640, 480, -90, true))
    }

    @Test fun aFaceOnTheImageLeftIsOnTheViewersRight() {
        // the front camera faces the viewer: their right is the image's left
        val b = SenseMath.box(0.0, 200.0, 100.0, 300.0, 640, 480, 0, true)!!
        assertTrue(b.x + b.w / 2 > 0.5)
    }

    @Test fun boxesAreClampedAndDegenerateOnesDropped() {
        assertBox(SenseBox(0.0, 0.0, 1.0, 1.0), SenseMath.box(-50.0, -10.0, 700.0, 500.0, 640, 480, 0, true))
        assertNull(SenseMath.box(100.0, 50.0, 100.0, 170.0, 640, 480, 0, true))
        assertNull(SenseMath.box(700.0, 50.0, 800.0, 170.0, 640, 480, 0, true))
        assertNull(SenseMath.box(1.0, 1.0, 2.0, 2.0, 0, 480, 0, true))
        assertNull(SenseMath.box(Double.NaN, 1.0, 2.0, 2.0, 640, 480, 0, true))
    }

    @Test fun fovFromSensorAndFocalLength() {
        val f = SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 0)
        assertEquals(deg(2 * Math.atan(2.4 / 3.5)), f.hfov, 1e-9)
        assertEquals(deg(2 * Math.atan(1.8 / 3.5)), f.vfov, 1e-9)
    }

    @Test fun fovSwapsOnAQuarterTurn() {
        val f = SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 90)
        assertEquals(deg(2 * Math.atan(1.8 / 3.5)), f.hfov, 1e-9)
        assertEquals(deg(2 * Math.atan(2.4 / 3.5)), f.vfov, 1e-9)
        assertEquals(SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 0), SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 180))
        assertEquals(f, SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 270))
    }

    @Test fun fovAccountsForTheAspectCrop() {
        // 16:9 sensor, 4:3 analysis: the sides are cropped
        val wide = SenseMath.fov(6.4, 3.6, 4.0, 640, 480, 0)
        assertEquals(deg(2 * Math.atan(4.8 / 2 / 4.0)), wide.hfov, 1e-9)
        assertEquals(deg(2 * Math.atan(3.6 / 2 / 4.0)), wide.vfov, 1e-9)
        // 4:3 sensor, 16:9 analysis: top and bottom are cropped
        val tall = SenseMath.fov(4.8, 3.6, 4.0, 640, 360, 0)
        assertEquals(deg(2 * Math.atan(4.8 / 2 / 4.0)), tall.hfov, 1e-9)
        assertEquals(deg(2 * Math.atan(2.7 / 2 / 4.0)), tall.vfov, 1e-9)
    }

    @Test fun fovFallsBackWithoutOptics() {
        assertEquals(SenseFov(60.0, 47.0), SenseMath.fov(null, null, null, 640, 480, 0))
        assertEquals(SenseFov(47.0, 60.0), SenseMath.fov(4.8, 3.6, null, 640, 480, 90))
        assertEquals(SenseFov(60.0, 47.0), SenseMath.fov(4.8, 3.6, Double.NaN, 640, 480, 180))
        assertEquals(SenseFov(60.0, 47.0), SenseMath.fov(4.8, 0.0, 3.5, 640, 480, 0))
    }

    @Test fun aCentredFaceIsOnTheCameraAxis() {
        val fov = SenseMath.fov(4.8, 3.6, 3.5, 640, 480, 90)
        for (rot in listOf(0, 90, 180, 270)) {
            val (iw, ih) = if (rot % 180 == 90) Pair(480.0, 640.0) else Pair(640.0, 480.0)
            val r = SenseMath.report(
                listOf(SenseDetection(iw / 2 - 40, ih / 2 - 50, iw / 2 + 40, ih / 2 + 50)), 640, 480, rot, true, fov
            )
            assertEquals(SenseCodec.OK, r.status)
            val f = r.faces.single()
            assertEquals(0.0, f.ax, 1e-9)
            assertEquals(0.0, f.ay, 1e-9)
            assertTrue(f.aw > 0)
        }
    }

    @Test fun reportListsLargestFirstAndAtMostEight() {
        val dets = (1..10).map { n -> SenseDetection(0.0, 0.0, n * 10.0, n * 10.0, yaw = n.toDouble(), roll = -n.toDouble()) } +
            SenseDetection(5.0, 5.0, 5.0, 9.0) // degenerate: dropped
        val r = SenseMath.report(dets, 640, 480, 0, true, SenseFov(62.0, 48.0))
        assertEquals(SenseCodec.MAX_FACES, r.faces.size)
        assertEquals(10.0, r.faces.first().yaw!!, 0.0)
        assertEquals(-10.0, r.faces.first().roll!!, 0.0)
        assertEquals(3.0, r.faces.last().yaw!!, 0.0)
        assertEquals(62.0, r.hfov!!, 0.0)
        assertEquals(48.0, r.vfov!!, 0.0)
    }

    @Test fun reportDropsNonFiniteHeadAngles() {
        val r = SenseMath.report(listOf(SenseDetection(0.0, 0.0, 64.0, 48.0, yaw = Double.NaN, roll = null)), 640, 480, 0, true, SenseFov(62.0, 48.0))
        assertNull(r.faces.single().yaw)
        assertNull(r.faces.single().roll)
    }

    @Test fun reportFacesMatchTheCodecAngles() {
        val r = SenseMath.report(listOf(SenseDetection(0.0, 0.0, 64.0, 48.0)), 640, 480, 0, true, SenseFov(62.0, 48.0))
        assertEquals(SenseCodec.face(0.9, 0.0, 0.1, 0.1, 62.0, 48.0), r.faces.single())
    }
}
