package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Hash
import dd.p4u1.photowall.core.Motion
import dd.p4u1.photowall.core.RectD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartSpotTest {
    private val wall = RectD(0.0, 0.0, 400.0, 200.0) // wide wall

    private fun place(iw: Int, ih: Int, rev: Long, vcx: Double = 0.5, vcy: Double = 0.5, zoom: Double = 1.0): DoubleArray {
        val v = DoubleArray(2)
        StartSpot.view(vcx, vcy, rev, v)
        val out = DoubleArray(4)
        Motion.place(wall, iw, ih, zoom, v[0], v[1], false, rev, 0, 0.0, out, DoubleArray(3))
        return out
    }

    /** World x of the picture's centre. */
    private fun centreX(iw: Int, ih: Int, p: DoubleArray): Double {
        val xy = DoubleArray(2)
        Motion.worldPoint(wall, iw, ih, p, 0.5, 0.5, xy)
        return xy[0]
    }

    @Test fun viewIsTheHashPlusThePan() {
        val v = DoubleArray(2)
        StartSpot.view(0.5, 0.5, 17, v)
        assertEquals(Hash.hash(17, StartSpot.SALT_X), v[0], 0.0)
        assertEquals(Hash.hash(17, StartSpot.SALT_Y), v[1], 0.0)
        StartSpot.view(0.6, 0.25, 17, v)
        assertEquals(Hash.hash(17, StartSpot.SALT_X) + 0.1, v[0], 1e-12)
        assertEquals(Hash.hash(17, StartSpot.SALT_Y) - 0.25, v[1], 1e-12)
    }

    @Test fun tallPictureOnAWideWallStandsAtADifferentSpotPerPicture() {
        // 1000 x 2000 on a 400 x 200 wall: 100 mm wide and full height, so its centre can be anywhere from 50 to 350
        val xs = (1L..40L).map { centreX(1000, 2000, place(1000, 2000, it)) }
        for ((i, x) in xs.withIndex()) {
            assertTrue("rev ${i + 1}: $x", x in 50.0..350.0)
            assertEquals(0.5, place(1000, 2000, i + 1L)[Motion.CY], 1e-12) // no room up or down
        }
        assertTrue("spread out", xs.maxOrNull()!! - xs.minOrNull()!! > 120.0)
        assertTrue("not all centred", xs.count { kotlin.math.abs(it - 200.0) > 15.0 } > 20)
        // same picture, same spot every time
        assertEquals(centreX(1000, 2000, place(1000, 2000, 17)), centreX(1000, 2000, place(1000, 2000, 17)), 0.0)
    }

    @Test fun pictureWithTheWallsShapeStaysCentred() {
        val p = place(800, 400, 5)
        assertEquals(0.5, p[Motion.CX], 1e-12)
        assertEquals(0.5, p[Motion.CY], 1e-12)
    }

    @Test fun panningStillMovesFromTheStartSpotAndStaysOnTheWall() {
        val h = Hash.hash(9, StartSpot.SALT_X)
        // centre = 200 + (1 - 2 v) * 150 with v = hash + pan, clamped to 0…1
        assertEquals(200.0 + (1 - 2 * h) * 150.0, centreX(1000, 2000, place(1000, 2000, 9)), 1e-9)
        assertEquals(200.0 + (1 - 2 * (h + 0.05).coerceIn(0.0, 1.0)) * 150.0, centreX(1000, 2000, place(1000, 2000, 9, vcx = 0.55)), 1e-9)
        assertTrue(centreX(1000, 2000, place(1000, 2000, 9, vcx = 1.0)) >= 50.0 - 1e-9)
        assertTrue(centreX(1000, 2000, place(1000, 2000, 9, vcx = 0.0)) <= 350.0 + 1e-9)
    }
}
