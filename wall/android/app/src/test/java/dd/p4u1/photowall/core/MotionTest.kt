package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class MotionTest {
    private val eps = 1e-12
    private fun place(
        b: RectD, iw: Int, ih: Int, v: ViewState, drift: Boolean, rev: Long, at: Long, w: Double
    ): DoubleArray {
        val out = DoubleArray(4)
        Motion.place(b, iw, ih, v.zoom, v.cx, v.cy, drift, rev, at, w, out, DoubleArray(3))
        return out
    }

    @Test fun specTestVectorsWithDriftOff() {
        val b = RectD(0.0, 0.0, 300.0, 100.0)
        // picture, view, expected s, cx, cy (PROTOCOL.md, "Placement")
        val rows = listOf(
            listOf(1000.0, 1000.0, 1.0, 0.5, 0.5, 0.1, 0.5, 0.5),
            listOf(1000.0, 1000.0, 1.0, 0.0, 0.5, 0.1, -0.5, 0.5),
            listOf(1000.0, 1000.0, 1.0, 1.0, 0.5, 0.1, 1.5, 0.5),
            listOf(3000.0, 500.0, 1.0, 0.5, 0.0, 0.1, 0.5, 0.0),
            listOf(1000.0, 1000.0, 4.0, 0.0, 0.25, 0.4, 0.375, 0.3125)
        )
        for (r in rows) for (w in listOf(0.0, 1.796e12 + 12_345.0)) {
            val p = place(b, r[0].toInt(), r[1].toInt(), ViewState(r[2], r[3], r[4]), false, 17, 1_000_000, w)
            assertEquals(r[5], p[Motion.SCALE], eps)
            assertEquals(r[6], p[Motion.CX], eps)
            assertEquals(r[7], p[Motion.CY], eps)
            assertEquals(0.0, p[Motion.THETA], 0.0)
        }
        // zoom is clamped 1…8
        assertEquals(0.8, place(b, 1000, 1000, ViewState(50.0, 0.5, 0.5), false, 1, 0, 0.0)[Motion.SCALE], eps)
        assertEquals(0.1, place(b, 1000, 1000, ViewState(0.2, 0.5, 0.5), false, 1, 0, 0.0)[Motion.SCALE], eps)
        // with drift on the size leaves room for the largest sway
        assertEquals(0.09299069354730463, Motion.scale(b, 1000, 1000, 1.0, true), eps)
    }

    @Test fun withDriftOffTheWholePictureIsInsideTheWallAndCentred() {
        val xy = DoubleArray(2)
        for (b in listOf(RectD(-9.8, 4.5, 180.03, 163.78), RectD(5.5, -2.25, 123.456, 7.89), RectD(0.0, 0.0, 33.3, 71.7))) {
            for ((iw, ih) in listOf(2048 to 1365, 3 to 7, 1365 to 2048)) {
                val p = place(b, iw, ih, ViewState(), false, 3, 0, 5e11)
                assertEquals(0.5, p[Motion.CX], eps); assertEquals(0.5, p[Motion.CY], eps)
                // it touches the wall on one axis and is inside on the other
                assertEquals(1.0, max(iw * p[Motion.SCALE] / b.width, ih * p[Motion.SCALE] / b.height), 1e-12)
                for (pan in listOf(ViewState(1.0, 0.0, 0.0), ViewState(1.0, 1.0, 1.0), ViewState(1.0, 0.2, 0.9))) {
                    val q = place(b, iw, ih, pan, false, 3, 0, 5e11)
                    for (u in listOf(0.0, 1.0)) for (v in listOf(0.0, 1.0)) {
                        Motion.worldPoint(b, iw, ih, q, u, v, xy)
                        assertTrue(xy[0] >= b.left - 1e-9 && xy[0] <= b.right + 1e-9 && xy[1] >= b.top - 1e-9 && xy[1] <= b.bottom + 1e-9)
                    }
                }
            }
        }
        // panning reaches both ends of the spare room: a square picture on a 3:1 wall
        val b = RectD(0.0, 0.0, 300.0, 100.0)
        Motion.worldPoint(b, 1000, 1000, place(b, 1000, 1000, ViewState(1.0, 0.0, 0.5), false, 1, 0, 0.0), 1.0, 0.5, xy)
        assertEquals(300.0, xy[0], 1e-9) // view.cx 0: the picture is at the right end
        Motion.worldPoint(b, 1000, 1000, place(b, 1000, 1000, ViewState(1.0, 1.0, 0.5), false, 1, 0, 0.0), 0.0, 0.5, xy)
        assertEquals(0.0, xy[0], 1e-9)
    }

    @Test fun poseSequenceComesFromTheHash() {
        val pose = DoubleArray(3)
        for (rev in listOf(1L, 7L, 123L, 4_294_967_303L)) { // the last one wraps to 7 as uint32
            val r = rev.toInt()
            // at τ = 0 the pose is exactly pose 0
            Motion.pose(rev, 0.0, pose)
            assertEquals(1.0, pose[0], 0.0) // drift never zooms
            assertEquals(Hash.hash(r, 1), pose[1], eps)
            assertEquals(Hash.hash(r, 2), pose[2], eps)
            // at τ = 45 s it is exactly pose 3
            Motion.pose(rev, 45.0, pose)
            assertEquals(1.0, pose[0], 0.0)
            assertEquals(Hash.hash(r, 10), pose[1], eps)
            assertEquals(Hash.hash(r, 11), pose[2], eps)
            // halfway through a move the smoothstep is 0.5
            Motion.pose(rev, 22.5, pose)
            assertEquals(1.0, pose[0], 0.0)
            assertEquals((Hash.hash(r, 4) + Hash.hash(r, 7)) / 2, pose[1], eps)
            // a quarter of the way: e = 0.25² (3 - 0.5) = 0.15625
            Motion.pose(rev, 3.75, pose)
            assertEquals(Hash.hash(r, 2) + (Hash.hash(r, 5) - Hash.hash(r, 2)) * 0.15625, pose[2], eps)
            assertEquals(1.0, pose[0], 0.0)
        }
        // rev 7 pose 1 centres on hash(7, 4) and hash(7, 5); its zoom is 1 like every pose
        Motion.pose(7, 15.0, pose)
        assertEquals(1.0, pose[0], 0.0)
        assertEquals(Hash.hash(7, 4), pose[1], eps)
        // different pictures take different paths
        val a = DoubleArray(3); val b = DoubleArray(3)
        Motion.pose(1, 20.0, a); Motion.pose(2, 20.0, b)
        assertTrue(abs(a[1] - b[1]) > 1e-6)
        assertEquals(0.0, Motion.tau(5_000.0, 9_000), 0.0)
        assertEquals(2.5, Motion.tau(11_500.0, 9_000), 0.0)
    }

    @Test fun swayAngle() {
        assertEquals(Math.toRadians(1.5 * sin(0.7)), Motion.theta(0.0), eps)
        assertEquals(Math.toRadians(3.0 + 1.5 * sin(2 * PI * 7.25 / 47 + 0.7)), Motion.theta(7.25), eps)
        var maxAbs = 0.0
        var t = 0.0
        while (t < 29.0 * 47.0) { maxAbs = max(maxAbs, abs(Motion.theta(t))); t += 0.25 }
        assertTrue(maxAbs <= Motion.MAX_THETA + 1e-12 && maxAbs > Math.toRadians(4.0))
        assertEquals(Math.toRadians(4.5), Motion.MAX_THETA, 0.0)
    }

    @Test fun placementForAFixedRevTauAndTimeMatchesTheSpecFormulas() {
        val b = RectD(-20.0, 5.0, 300.0, 140.0)
        val iw = 1600
        val ih = 1200
        for (rev in listOf(3L, 42L)) for (view in listOf(ViewState(), ViewState(2.5, 0.3, 0.8), ViewState(8.0, 1.0, 0.0))) {
            for (w in listOf(1_796_155_081_788.0, 1_796_155_100_000.0, 1_796_155_999_123.0)) {
                val at = 1_796_155_081_788L
                // independent recomputation, written straight from the spec text
                val r = rev.toInt()
                val tau = max(0.0, (w - at) / 1000)
                val k = floor(tau / 15).toInt()
                val p = tau / 15 - k
                val e = p * p * (3 - 2 * p)
                fun lerp(a: Double, c: Double) = a + (c - a) * e
                val cxp = lerp(Hash.hash(r, 3 * k + 1), Hash.hash(r, 3 * k + 4))
                val cyp = lerp(Hash.hash(r, 3 * k + 2), Hash.hash(r, 3 * k + 5))
                val t = w / 1000
                val theta = Math.toRadians(3.0 * sin(2 * PI * t / 29) + 1.5 * sin(2 * PI * t / 47 + 0.7))
                val c = cos(abs(theta)); val n = sin(abs(theta))
                val cm = cos(Math.toRadians(4.5)); val nm = sin(Math.toRadians(4.5))
                val s0 = min(b.width / (iw * cm + ih * nm), b.height / (iw * nm + ih * cm))
                val s = s0 * view.zoom.coerceIn(1.0, 8.0)
                val pw = iw * s; val ph = ih * s
                val rx = abs(b.width / 2 - (pw * c + ph * n) / 2)
                val ry = abs(b.height / 2 - (pw * n + ph * c) / 2)
                val dx = (1 - 2 * (cxp + (view.cx - 0.5)).coerceIn(0.0, 1.0)) * rx
                val dy = (1 - 2 * (cyp + (view.cy - 0.5)).coerceIn(0.0, 1.0)) * ry
                val cx = 0.5 - (dx * cos(theta) + dy * sin(theta)) / pw
                val cy = 0.5 - (-dx * sin(theta) + dy * cos(theta)) / ph
                val got = place(b, iw, ih, view, true, rev, at, w)
                assertEquals(cx, got[Motion.CX], eps)
                assertEquals(cy, got[Motion.CY], eps)
                assertEquals(s, got[Motion.SCALE], eps)
                assertEquals(theta, got[Motion.THETA], eps)
                // the picture's centre is at B's centre + (dX, dY)
                val xy = DoubleArray(2)
                Motion.worldPoint(b, iw, ih, got, 0.5, 0.5, xy)
                assertEquals(b.centerX + dx, xy[0], 1e-9); assertEquals(b.centerY + dy, xy[1], 1e-9)
            }
        }
    }

    @Test fun theSwayingPictureStaysInsideTheWallAndTravels() {
        val xy = DoubleArray(2)
        for (b in listOf(RectD(0.0, 0.0, 300.0, 140.0), RectD(-50.0, 10.0, 60.0, 200.0), RectD(0.0, 0.0, 100.0, 100.0))) {
            for ((iw, ih) in listOf(1600 to 1200, 800 to 2000, 640 to 480)) {
                for (view in listOf(ViewState(), ViewState(1.0, 0.0, 0.0), ViewState(1.0, 1.0, 0.2))) {
                    var w = 1_000_000.0
                    var size = -1.0
                    while (w < 1_000_000.0 + 200_000.0) {
                        val p = place(b, iw, ih, view, true, 5, 1_000_000, w)
                        if (size < 0) size = p[Motion.SCALE]
                        assertEquals("the size never pulses", size, p[Motion.SCALE], 0.0)
                        for (u in listOf(0.0, 1.0)) for (v in listOf(0.0, 1.0)) {
                            Motion.worldPoint(b, iw, ih, p, u, v, xy)
                            assertTrue(
                                "corner outside the wall: ${xy[0]}, ${xy[1]}",
                                xy[0] >= b.left - 1e-9 && xy[0] <= b.right + 1e-9 && xy[1] >= b.top - 1e-9 && xy[1] <= b.bottom + 1e-9
                            )
                        }
                        w += 1_777.0
                    }
                }
            }
        }
        // a square picture on a 3:1 wall wanders along it
        val b = RectD(0.0, 0.0, 300.0, 100.0)
        val xs = (0 until 40).map { i ->
            Motion.worldPoint(b, 1000, 1000, place(b, 1000, 1000, ViewState(), true, 5, 0, i * 15_000.0), 0.5, 0.5, xy)
            xy[0]
        }
        assertTrue(xs.maxOrNull()!! - xs.minOrNull()!! > 120.0)
    }

    @Test fun worldAndPictureCoordinatesAreInverseAndRotationIsClockwise() {
        val b = RectD(0.0, 0.0, 200.0, 100.0)
        val p = doubleArrayOf(0.4, 0.6, 0.25, Math.toRadians(90.0))
        val xy = DoubleArray(2)
        val uv = DoubleArray(2)
        // the centre point stays at B's centre
        Motion.worldPoint(b, 1000, 800, p, 0.4, 0.6, xy)
        assertEquals(100.0, xy[0], 1e-9); assertEquals(50.0, xy[1], 1e-9)
        // a point to the picture's right ends up below the centre (y grows downward): clockwise
        Motion.worldPoint(b, 1000, 800, p, 0.5, 0.6, xy)
        assertEquals(100.0, xy[0], 1e-9); assertEquals(50.0 + 0.1 * 1000 * 0.25, xy[1], 1e-9)
        for ((u, v) in listOf(0.0 to 0.0, 1.0 to 1.0, 0.123 to 0.987)) {
            val q = doubleArrayOf(0.3, 0.7, 0.4, 0.07)
            Motion.worldPoint(b, 640, 480, q, u, v, xy)
            Motion.pictureFraction(b, 640, 480, q, xy[0], xy[1], uv)
            assertEquals(u, uv[0], 1e-12); assertEquals(v, uv[1], 1e-12)
        }
    }

    @Test fun pinchKeepsThePicturePointUnderTheCentroidWithMotionOn() {
        val b = RectD(0.0, 0.0, 200.0, 100.0)
        val iw = 3000
        val ih = 2000
        val at = 500_000L
        val w = 537_300.0
        for (drift in listOf(true, false)) {
            val start = ViewState(2.0, 0.5, 0.5)
            val shown = place(b, iw, ih, start, drift, 9, at, w)
            val anchor = DoubleArray(2)
            Motion.pictureFraction(b, iw, ih, shown, 70.0, 40.0, anchor)
            val v = Motion.pinchView(b, iw, ih, start.zoom, 1.4, anchor[0], anchor[1], 85.0, 52.0, drift, 9, at, w)
            assertEquals(2.8, v.zoom, 1e-12)
            val after = place(b, iw, ih, v, drift, 9, at, w)
            val now = DoubleArray(2)
            Motion.pictureFraction(b, iw, ih, after, 85.0, 52.0, now)
            assertEquals(anchor[0], now[0], 1e-9)
            assertEquals(anchor[1], now[1], 1e-9)
        }
        val far = Motion.pinchView(b, iw, ih, 4.0, 10.0, 0.5, 0.5, -9000.0, 9000.0, true, 9, at, w)
        assertEquals(8.0, far.zoom, 0.0)
        assertTrue(far.cx in 0.0..1.0 && far.cy in 0.0..1.0)
        // a picture with the wall's shape and no zoom has nowhere to go: the view stays centred
        val still = Motion.pinchView(b, 2000, 1000, 1.0, 1.0, 0.2, 0.2, 150.0, 80.0, false, 9, at, w)
        assertEquals(ViewState(1.0, 0.5, 0.5), still)
        // a small picture is dragged along the wall: 1000 x 1000 on 200 x 100 is 100 mm wide, 50 mm of travel each way
        val dragged = Motion.pinchView(b, 1000, 1000, 1.0, 1.0, 0.5, 0.5, 125.0, 50.0, false, 9, at, w)
        assertEquals(0.25, dragged.cx, 1e-12)
        assertEquals(0.5, dragged.cy, 1e-12)
    }
}
