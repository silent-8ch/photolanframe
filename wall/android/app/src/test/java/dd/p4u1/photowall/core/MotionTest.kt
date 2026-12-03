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

    @Test fun driftOffReproducesV2Exactly() {
        val cases = listOf(
            Triple(RectD(0.0, 0.0, 100.0, 100.0), 200, 100),
            Triple(RectD(-9.864366336699044, 4.504924675613495, 180.03, 163.78), 2048, 1365),
            Triple(RectD(5.5, -2.25, 123.456, 7.89), 3, 7),
            Triple(RectD(0.0, 0.0, 33.3333333, 71.7), 1365, 2048)
        )
        val views = listOf(ViewState(), ViewState(2.0, 0.0, 1.0), ViewState(7.3, 0.31, 0.77), ViewState(50.0, 0.5, 0.5))
        val v2 = DoubleArray(3)
        for ((b, iw, ih) in cases) for (v in views) for (w in listOf(0.0, 1.796e12, 1.796e12 + 12_345.0)) {
            val p = place(b, iw, ih, v, false, 17, 1_000_000, w)
            Placement.compute(b, iw, ih, v.zoom, v.cx, v.cy, false, w / 1000.0, v2)
            assertEquals(0.0, p[Motion.THETA], 0.0)
            assertEquals(v2[Placement.SCALE], p[Motion.SCALE], 0.0)
            // v2's top-left is B.centre - c * size * s
            assertEquals(v2[Placement.LEFT], b.centerX - p[Motion.CX] * iw * p[Motion.SCALE], 0.0)
            assertEquals(v2[Placement.TOP], b.centerY - p[Motion.CY] * ih * p[Motion.SCALE], 0.0)
        }
        // and with the default view that is the original cover formula
        val b = RectD(-3.0, -8.0, 77.0, 70.0)
        val p = place(b, 1600, 1200, ViewState(), false, 1, 0, 5e11)
        val old = Geometry.imageRectMm(b, 1600, 1200)
        assertEquals(old.left, b.centerX - p[Motion.CX] * 1600 * p[Motion.SCALE], 0.0)
        assertEquals(old.top, b.centerY - p[Motion.CY] * 1200 * p[Motion.SCALE], 0.0)
    }

    @Test fun poseSequenceComesFromTheHash() {
        val pose = DoubleArray(3)
        for (rev in listOf(1L, 7L, 123L, 4_294_967_303L)) { // the last one wraps to 7 as uint32
            val r = rev.toInt()
            // at τ = 0 the pose is exactly pose 0
            Motion.pose(rev, 0.0, pose)
            assertEquals(1.15 + 0.85 * Hash.hash(r, 0), pose[0], eps)
            assertEquals(Hash.hash(r, 1), pose[1], eps)
            assertEquals(Hash.hash(r, 2), pose[2], eps)
            // at τ = 45 s it is exactly pose 3
            Motion.pose(rev, 45.0, pose)
            assertEquals(1.15 + 0.85 * Hash.hash(r, 9), pose[0], eps)
            assertEquals(Hash.hash(r, 10), pose[1], eps)
            assertEquals(Hash.hash(r, 11), pose[2], eps)
            // halfway through a move the smoothstep is 0.5
            Motion.pose(rev, 22.5, pose)
            assertEquals(1.15 + 0.85 * (Hash.hash(r, 3) + Hash.hash(r, 6)) / 2, pose[0], eps)
            assertEquals((Hash.hash(r, 4) + Hash.hash(r, 7)) / 2, pose[1], eps)
            // a quarter of the way: e = 0.25² (3 - 0.5) = 0.15625
            Motion.pose(rev, 3.75, pose)
            assertEquals(Hash.hash(r, 2) + (Hash.hash(r, 5) - Hash.hash(r, 2)) * 0.15625, pose[2], eps)
            assertTrue(pose[0] >= 1.15 && pose[0] <= 2.0)
        }
        // rev 7 pose 1 uses hash(7, 3), a spec test vector
        Motion.pose(7, 15.0, pose)
        assertEquals(1.15 + 0.85 * 0.6220613436307758, pose[0], eps)
        // different pictures take different paths
        val a = DoubleArray(3); val b = DoubleArray(3)
        Motion.pose(1, 20.0, a); Motion.pose(2, 20.0, b)
        assertTrue(abs(a[1] - b[1]) > 1e-6)
        assertEquals(0.0, Motion.tau(5_000.0, 9_000), 0.0)
        assertEquals(2.5, Motion.tau(11_500.0, 9_000), 0.0)
    }

    @Test fun swayAngleAndCoverFactor() {
        assertEquals(Math.toRadians(1.5 * sin(0.7)), Motion.theta(0.0), eps)
        assertEquals(Math.toRadians(3.0 + 1.5 * sin(2 * PI * 7.25 / 47 + 0.7)), Motion.theta(7.25), eps)
        var maxAbs = 0.0
        var t = 0.0
        while (t < 29.0 * 47.0) { maxAbs = max(maxAbs, abs(Motion.theta(t))); t += 0.25 }
        assertTrue(maxAbs <= Math.toRadians(4.5) + 1e-12 && maxAbs > Math.toRadians(4.0))
        val b = RectD(0.0, 0.0, 300.0, 100.0)
        val th = Math.toRadians(3.0)
        assertEquals(cos(th) + sin(th) * 3.0, Motion.coverFactor(th, b), eps)
        assertEquals(Motion.coverFactor(th, b), Motion.coverFactor(-th, b), eps)
        assertEquals(Motion.coverFactor(th, b), Motion.coverFactor(th, RectD(0.0, 0.0, 100.0, 300.0)), eps)
        assertEquals(1.0, Motion.coverFactor(0.0, b), eps)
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
                val zp = lerp(1.15 + 0.85 * Hash.hash(r, 3 * k), 1.15 + 0.85 * Hash.hash(r, 3 * k + 3))
                val cxp = lerp(Hash.hash(r, 3 * k + 1), Hash.hash(r, 3 * k + 4))
                val cyp = lerp(Hash.hash(r, 3 * k + 2), Hash.hash(r, 3 * k + 5))
                val t = w / 1000
                val theta = Math.toRadians(3.0 * sin(2 * PI * t / 29) + 1.5 * sin(2 * PI * t / 47 + 0.7))
                val c = cos(abs(theta)); val n = sin(abs(theta))
                val f = c + n * max(b.width, b.height) / min(b.width, b.height)
                val s0 = max(b.width / iw, b.height / ih)
                val z = (view.zoom * zp).coerceIn(1.0, 8.0) * f
                val s = s0 * z
                val halfW = (b.width * c + b.height * n) / (2 * iw * s)
                val halfH = (b.width * n + b.height * c) / (2 * ih * s)
                val cx = if (halfW >= 0.5) 0.5 else (cxp + (view.cx - 0.5)).coerceIn(halfW, 1 - halfW)
                val cy = if (halfH >= 0.5) 0.5 else (cyp + (view.cy - 0.5)).coerceIn(halfH, 1 - halfH)
                val got = place(b, iw, ih, view, true, rev, at, w)
                assertEquals(cx, got[Motion.CX], eps)
                assertEquals(cy, got[Motion.CY], eps)
                assertEquals(s, got[Motion.SCALE], eps)
                assertEquals(theta, got[Motion.THETA], eps)
            }
        }
    }

    @Test fun theRotatedPictureAlwaysCoversTheWall() {
        val uv = DoubleArray(2)
        for (b in listOf(RectD(0.0, 0.0, 300.0, 140.0), RectD(-50.0, 10.0, 60.0, 200.0), RectD(0.0, 0.0, 100.0, 100.0))) {
            for ((iw, ih) in listOf(1600 to 1200, 800 to 2000, 640 to 480)) {
                for (view in listOf(ViewState(), ViewState(1.0, 0.0, 0.0), ViewState(3.0, 1.0, 0.2))) {
                    var w = 1_000_000.0
                    while (w < 1_000_000.0 + 200_000.0) {
                        val p = place(b, iw, ih, view, true, 5, 1_000_000, w)
                        for (x in listOf(b.left, b.right)) for (y in listOf(b.top, b.bottom)) {
                            Motion.pictureFraction(b, iw, ih, p, x, y, uv)
                            assertTrue("corner outside picture: $uv", uv[0] >= -1e-9 && uv[0] <= 1 + 1e-9 && uv[1] >= -1e-9 && uv[1] <= 1 + 1e-9)
                        }
                        w += 1_777.0
                    }
                }
            }
        }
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
    }
}
