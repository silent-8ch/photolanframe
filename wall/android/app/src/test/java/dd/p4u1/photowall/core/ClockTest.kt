package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PROTOCOL.md, "Clock (v6)": the pure maths, the host's track, the wire format and the host state. */
class ClockTest {
    private val eps = 1e-9
    private val VX = ClockFace.SPEED_X
    private val VY = ClockFace.SPEED_Y

    private fun assertRect(want: RectD, got: RectD) {
        assertEquals(want.left, got.left, eps); assertEquals(want.top, got.top, eps)
        assertEquals(want.width, got.width, eps); assertEquals(want.height, got.height, eps)
    }

    private fun assertRects(want: List<RectD>, got: List<RectD>) {
        assertEquals(want.size, got.size)
        for (i in want.indices) assertRect(want[i], got[i])
    }

    /** Position within [eps], everything else exact. */
    private fun assertSeg(want: ClockSegment, got: ClockSegment) {
        assertEquals(want.x, got.x, eps); assertEquals(want.y, got.y, eps)
        assertEquals(want.copy(x = 0.0, y = 0.0), got.copy(x = 0.0, y = 0.0))
    }

    private fun assertPoint(x: Double, y: Double, got: Pair<Double, Double>?) {
        assertEquals(x, got!!.first, eps); assertEquals(y, got.second, eps)
    }

    // ------------------------------------------------------------ time text

    @Test fun timeTextTestVectors() {
        assertEquals("12:00", ClockFace.text(0.0, 0))
        assertEquals("12:57", ClockFace.text(1_796_155_079_788.0, -420))
        assertEquals("1:27", ClockFace.text(1_796_155_079_788.0, 330))
        assertEquals("8:00", ClockFace.text(1_796_198_400_000.0, 0))
        assertEquals("7:30", ClockFace.text(1_796_200_259_999.0, -60))
        assertEquals("11:59", ClockFace.text(-60_000.0, 0))
        // noon and midnight are 12, the minutes always have two digits
        assertEquals("12:05", ClockFace.text((12 * 60 + 5) * 60_000.0, 0))
        assertEquals("9:41", ClockFace.text((21 * 60 + 41) * 60_000.0 + 59_999.0, 0))
        assertEquals(941, ClockFace.hhmm((21 * 60 + 41) * 60_000.0, 0))
        assertEquals("1:00", ClockFace.text(100))
    }

    // ------------------------------------------------------------ sizes

    @Test fun sizeTestVectors() {
        // the same physical size on every wall
        val s = ClockFace.SIZE
        assertEquals(5.0, s.h, 0.0); assertEquals(5.0, ClockFace.DIGIT_H, 0.0)
        assertEquals(2.5, s.wd, eps); assertEquals(0.6, s.t, eps)
        assertEquals(1.0, s.g, eps); assertEquals(0.75, s.p, eps)
        assertEquals(16.1, s.pw, eps); assertEquals(6.5, s.ph, eps)
        assertEquals(8.05, s.hx, eps); assertEquals(3.25, s.hy, eps)
        assertEquals(4 * s.wd + s.t + 4 * s.g + 2 * s.p, s.pw, eps); assertEquals(s.h + 2 * s.p, s.ph, eps)
    }

    @Test fun speedIsFiveMmPerSecondAtThirtyDegrees() {
        assertEquals(5.0 * Math.cos(Math.toRadians(30.0)), ClockFace.SPEED_X, 1e-12)
        assertEquals(4.330127018922194, ClockFace.SPEED_X, 0.0)
        assertEquals(2.5, ClockFace.SPEED_Y, 0.0)
        assertEquals(5.0, Math.hypot(ClockFace.SPEED_X, ClockFace.SPEED_Y), 1e-12)
    }

    // ------------------------------------------------------------ seven segments

    @Test fun sevenSegmentTable() {
        val want = listOf("abcdef", "bc", "abdeg", "abcdg", "bcfg", "acdfg", "acdefg", "abc", "abcdefg", "abcdfg")
        for (d in 0..9) assertEquals(want[d], ClockFace.segments(d))
        val s = ClockFace.SIZE // H 5, Wd 2.5, t 0.6
        assertRect(RectD(0.0, 0.0, 2.5, 0.6), ClockFace.segmentRect('a', s))
        assertRect(RectD(1.9, 0.0, 0.6, 2.5), ClockFace.segmentRect('b', s))
        assertRect(RectD(1.9, 2.5, 0.6, 2.5), ClockFace.segmentRect('c', s))
        assertRect(RectD(0.0, 4.4, 2.5, 0.6), ClockFace.segmentRect('d', s))
        assertRect(RectD(0.0, 2.5, 0.6, 2.5), ClockFace.segmentRect('e', s))
        assertRect(RectD(0.0, 0.0, 0.6, 2.5), ClockFace.segmentRect('f', s))
        assertRect(RectD(0.0, 2.2, 2.5, 0.6), ClockFace.segmentRect('g', s))
        for (d in 0..9) {
            val rects = ClockFace.digitRects(d, s)
            assertEquals(want[d].length, rects.size)
            assertEquals(want[d].map { ClockFace.segmentRect(it, s) }, rects)
            // every segment stays inside the Wd x H cell
            for (r in rects) assertTrue(r.left >= 0 && r.top >= 0 && r.right <= s.wd + eps && r.bottom <= s.h + eps)
        }
        assertRects(listOf(RectD(1.9, 0.0, 0.6, 2.5), RectD(1.9, 2.5, 0.6, 2.5)), ClockFace.digitRects(1, s))
    }

    @Test fun glyphLayoutForThreeAndFourDigits() {
        val s = ClockFace.SIZE // H 5, Wd 2.5, t 0.6, g 1, p 0.75, plate 16.1 x 6.5
        // "9:41": row 3 * 2.5 + 0.6 + 3 * 1 = 11.1 wide, centred on (100, 50)
        val three = ClockFace.glyphRects(941, 100.0, 50.0, s)
        assertEquals(6 + 2 + 4 + 2, three.size)
        val left3 = 100.0 - 11.1 / 2
        val top = 50.0 - 2.5
        assertRects(ClockFace.digitRects(9, s).map { RectD(left3 + it.left, top + it.top, it.width, it.height) }, three.subList(0, 6))
        // the colon: t x t squares, tops at 0.3 H − t/2 and 0.7 H − t/2
        assertRect(RectD(left3 + 3.5, top + 1.5 - 0.3, 0.6, 0.6), three[6])
        assertRect(RectD(left3 + 3.5, top + 3.5 - 0.3, 0.6, 0.6), three[7])
        assertRects(ClockFace.digitRects(4, s).map { RectD(left3 + 5.1 + it.left, top + it.top, it.width, it.height) }, three.subList(8, 12))
        assertRects(ClockFace.digitRects(1, s).map { RectD(left3 + 8.6 + it.left, top + it.top, it.width, it.height) }, three.subList(12, 14))
        assertEquals(left3, three.minOf { it.left }, eps)
        assertEquals(left3 + 11.1, three.maxOf { it.right }, eps)

        // "12:05": row 4 * 2.5 + 0.6 + 4 * 1 = 14.6 wide
        val four = ClockFace.glyphRects(1205, 100.0, 50.0, s)
        assertEquals(2 + 5 + 2 + 6 + 5, four.size)
        val left4 = 100.0 - 14.6 / 2
        // the leading 1 only lights the right-hand segments of its cell
        assertEquals(left4 + 1.9, four[0].left, eps)
        assertRects(ClockFace.digitRects(2, s).map { RectD(left4 + 3.5 + it.left, top + it.top, it.width, it.height) }, four.subList(2, 7))
        assertRect(RectD(left4 + 7.0, top + 1.2, 0.6, 0.6), four[7])
        assertRects(ClockFace.digitRects(0, s).map { RectD(left4 + 8.6 + it.left, top + it.top, it.width, it.height) }, four.subList(9, 15))
        assertEquals(left4 + 14.6, four.maxOf { it.right }, eps)
        // everything is inside the plate, padded by p all round when there are four digits
        val plate = ClockFace.plate(100.0, 50.0, s)
        assertRect(RectD(91.95, 46.75, 16.1, 6.5), plate)
        for (r in three + four) {
            assertTrue(r.left >= plate.left + s.p - eps && r.right <= plate.right - s.p + eps)
            assertTrue(r.top >= plate.top + s.p - eps && r.bottom <= plate.bottom - s.p + eps)
        }
        // the array form matches and never needs more than MAX_RECTS
        val buf = DoubleArray(ClockFace.MAX_RECTS * 4)
        assertEquals(23, ClockFace.rects(1008, 0.0, 0.0, s, buf)) // the most there can be: 1 0 : 0 8 = 2+6+2+6+7
        for (h in 1..12) for (m in 0..59) assertTrue(ClockFace.rects(h * 100 + m, 0.0, 0.0, s, buf) <= ClockFace.MAX_RECTS)
        assertEquals(20, ClockFace.rects(1205, 100.0, 50.0, s, buf))
        assertEquals(four, List(20) { RectD(buf[it * 4], buf[it * 4 + 1], buf[it * 4 + 2], buf[it * 4 + 3]) })
    }

    // ------------------------------------------------------------ frames

    @Test fun framePositionAndColourFromASegment() {
        val c = ClockSegment(50.0, 40.0, 37.0, -31.0, 1_000.0, 13)
        assertEquals(50.0, ClockFace.centreX(c, 1_000.0), eps)
        assertEquals(50.0, ClockFace.centreX(c, 500.0), eps) // τ = max(0, ...)
        assertEquals(40.0, ClockFace.centreY(c, 0.0), eps)
        assertEquals(50.0 + 37.0 * 2.5, ClockFace.centreX(c, 3_500.0), eps) // no drag
        assertEquals(40.0 - 31.0 * 2.5, ClockFace.centreY(c, 3_500.0), eps)
        assertRect(RectD(142.5 - 8.05, -37.5 - 3.25, 16.1, 6.5), ClockFace.plate(142.5, -37.5, ClockFace.SIZE))
        // the ten device colours, 0-based
        assertEquals(3, ClockFace.colorIndex(13))
        assertEquals(0, ClockFace.colorIndex(0))
        assertEquals(9, ClockFace.colorIndex(9))
        assertEquals(0, ClockFace.colorIndex(10))
        assertEquals(7, ClockFace.colorIndex(Long.MAX_VALUE))
        assertEquals(Palette.colorFor(1), ClockFace.color(0))
        assertEquals(0xFFE6194B.toInt(), ClockFace.color(0))
        assertEquals(0xFFF58231.toInt(), ClockFace.color(13))
        assertEquals(0xFF469990.toInt(), ClockFace.color(9))
    }

    // ------------------------------------------------------------ host motion

    private val a = RectD(0.0, 0.0, 60.0, 100.0)
    private val c = RectD(70.0, 0.0, 60.0, 100.0)
    private val hx = 8.05
    private val hy = 3.25

    @Test fun workedExampleCrossing() {
        val size = ClockFace.SIZE
        assertEquals(hx, size.hx, eps); assertEquals(hy, size.hy, eps)
        val seg = ClockSegment(50.0, 50.0, VX, 2.5, 0.0, 0)
        val e = ClockTrack.next(seg, listOf(a, c), hx, hy)!!
        assertTrue(e.crossing); assertTrue(e.axisX)
        assertEquals(10.0 / VX, e.tau, eps)
        assertEquals(2.309401, e.tau, 1e-6)
        val out = ClockTrack.apply(seg, e, listOf(a, c), hx, hy)
        assertSeg(ClockSegment(70.0, 50.0 + 25.0 / VX, VX, 2.5, 2309.0, 0), out)
        assertEquals(70.0, out.x, 0.0)
        assertEquals(55.773502692, out.y, 1e-8)
    }

    @Test fun workedExampleBounce() {
        val seg = ClockSegment(100.0, 50.0, VX, 2.5, 0.0, 0)
        val e = ClockTrack.next(seg, listOf(a, c), hx, hy)!!
        assertFalse(e.crossing); assertTrue(e.axisX)
        assertEquals(21.95 / VX, e.tau, eps)
        assertEquals(5.069135, e.tau, 1e-6)
        val out = ClockTrack.apply(seg, e, listOf(a, c), hx, hy)
        assertEquals(121.95, out.x, eps)
        assertEquals(62.672838, out.y, 1e-6)
        assertEquals(-VX, out.vx, 0.0); assertEquals(2.5, out.vy, 0.0)
        assertEquals(5069.0, out.at, 0.0)
        assertEquals(1L, out.n)
        // the bottom bounce would come at y = 96.75, τ = 18.7
        val down = ClockTrack.next(ClockSegment(100.0, 50.0, 0.0, 2.5, 0.0, 0), listOf(a, c), hx, hy)!!
        assertFalse(down.crossing); assertFalse(down.axisX)
        assertEquals(18.7, down.tau, eps)
        // coming back it crosses the gap leftwards, onto A's right edge
        val back = ClockTrack.next(out, listOf(a, c), hx, hy)!!
        assertTrue(back.crossing)
        assertEquals(51.95 / VX, back.tau, eps)
        assertEquals(60.0, ClockTrack.apply(out, back, listOf(a, c), hx, hy).x, 0.0)
    }

    @Test fun fittingPointAndTurningOn() {
        val screens = listOf(a, c)
        // inside the inset rect: unchanged; outside: the closest point of the closest inset rect
        assertEquals(30.0 to 50.0, ClockTrack.fit(screens, 30.0, 50.0, hx, hy))
        assertPoint(51.95, 50.0, ClockTrack.fit(screens, 64.0, 50.0, hx, hy))
        assertPoint(78.05, 96.75, ClockTrack.fit(screens, 67.0, 500.0, hx, hy))
        // an inset never goes past the screen's middle
        assertEquals(5.0 to 2.0, ClockTrack.fit(listOf(RectD(0.0, 0.0, 10.0, 4.0)), 100.0, -100.0, hx, hy))
        assertNull(ClockTrack.fit(emptyList(), 1.0, 1.0, hx, hy))
        // turning on: B = (0, 0) 128 x 100, centre (64, 50) is in the gap, nearer A
        val on = ClockTrack.start(RectD(0.0, 0.0, 128.0, 100.0), screens, hx, hy, 5_000.0)
        assertSeg(ClockSegment(51.95, 50.0, VX, VY, 5_000.0, 0), on)
        // no screens: at B's centre (or 0,0), at rest, and nothing to schedule
        val parked = ClockTrack.start(RectD(10.0, 10.0, 20.0, 20.0), emptyList(), hx, hy, 7.0)
        assertEquals(ClockSegment(20.0, 20.0, 0.0, 0.0, 7.0, 0), parked)
        assertEquals(ClockSegment(0.0, 0.0, 0.0, 0.0, 7.0, 0), ClockTrack.start(null, emptyList(), hx, hy, 7.0))
        assertNull(ClockTrack.next(parked, emptyList(), hx, hy))
        assertNull(ClockTrack.next(ClockSegment(500.0, 500.0, VX, VY, 0.0, 0), screens, hx, hy)) // not on a screen
    }

    @Test fun refitKeepsVelocityAndCount() {
        val screens = listOf(a, c)
        val seg = ClockSegment(50.0, 50.0, -37.0, 31.0, 1_000.0, 7)
        // still on a screen at `now`: a new segment from where it is
        assertEquals(ClockSegment(50.0 - 18.5, 50.0 + 15.5, -37.0, 31.0, 1_500.0, 7), ClockTrack.refit(seg, null, screens, hx, hy, 1_500.0))
        // no longer on a screen: the nearest fitting point
        val far = listOf(RectD(200.0, 0.0, 60.0, 100.0))
        assertSeg(ClockSegment(208.05, 65.5, -37.0, 31.0, 1_500.0, 7), ClockTrack.refit(seg, null, far, hx, hy, 1_500.0))
        // an event that is due but not applied leaves it a hair past the edge: still that screen
        val late = ClockTrack.refit(ClockSegment(59.9, 50.0, 37.0, 0.0, 0.0, 2), null, listOf(a), hx, hy, 5.0)
        assertEquals(60.0, late.x, eps); assertEquals(50.0, late.y, eps)
        assertNotNull(ClockTrack.next(late.copy(vy = 31.0), listOf(a), hx, hy))
        // the screens go away: parked at rest; when one comes back it sets off again
        val parked = ClockTrack.refit(seg, RectD(0.0, 0.0, 10.0, 10.0), emptyList(), hx, hy, 2_000.0)
        assertEquals(ClockSegment(5.0, 5.0, 0.0, 0.0, 2_000.0, 7), parked)
        assertEquals(ClockSegment(5.0, 5.0, VX, VY, 3_000.0, 7), ClockTrack.refit(parked, null, screens, hx, hy, 3_000.0))
        assertSeg(
            ClockSegment(208.05, 5.0, VX, VY, 3_000.0, 7), ClockTrack.refit(parked, null, listOf(RectD(200.0, 0.0, 60.0, 100.0)), hx, hy, 3_000.0)
        )
        assertSeg(
            ClockSegment(208.05, 3.25, VX, VY, 3_000.0, 7),
            ClockTrack.refit(parked.copy(y = 1.0), null, listOf(RectD(200.0, 0.0, 60.0, 100.0)), hx, hy, 3_000.0)
        )
    }

    /** Runs [events] events and checks the centre is always on a screen and time always advances. */
    private fun simulate(screens: List<RectD>, hx: Double, hy: Double, events: Int, start: ClockSegment? = null): ClockSegment {
        var seg = start ?: ClockTrack.start(screens.reduce { x, y -> x.union(y) }, screens, hx, hy, 1_000_000.0)
        val t0 = seg.at
        var sameMs = 0
        var crossings = 0
        var bounces = 0
        for (i in 0 until events) {
            assertTrue("start of segment $i on a screen: $seg", ClockTrack.onScreen(screens, seg.x, seg.y))
            val e = ClockTrack.next(seg, screens, hx, hy) ?: break
            assertTrue("tau $i", e.tau >= 0.0 && e.tau.isFinite())
            // the whole segment stays on screens: check along it
            for (f in doubleArrayOf(0.25, 0.5, 0.75, 1.0)) {
                assertTrue(
                    "segment $i at $f off screen: $seg", ClockTrack.onScreen(screens, seg.x + seg.vx * e.tau * f, seg.y + seg.vy * e.tau * f)
                )
            }
            val out = ClockTrack.apply(seg, e, screens, hx, hy)
            assertTrue("time goes forward", out.at >= seg.at)
            sameMs = if (out.at == seg.at) sameMs + 1 else 0
            assertTrue("no run of zero-length events at $i: $seg", sameMs <= 3)
            if (e.crossing) {
                crossings++
                assertEquals(seg.n, out.n); assertEquals(seg.vx, out.vx, 0.0); assertEquals(seg.vy, out.vy, 0.0)
            } else {
                bounces++
                assertEquals(seg.n + 1, out.n)
                if (e.axisX) assertEquals(seg.vy, out.vy, 0.0) else assertEquals(seg.vx, out.vx, 0.0)
            }
            assertTrue(Math.abs(out.vx) == VX || out.vx == 0.0)
            assertTrue(Math.abs(out.vy) == VY || out.vy == 0.0)
            seg = out
        }
        assertEquals(bounces.toLong(), seg.n - (start?.n ?: 0L))
        if (seg.vx != 0.0 || seg.vy != 0.0) {
            // on average an event every 50 ms at the very least: no busy loop
            assertTrue("time advanced ${seg.at - t0} ms over $events events", seg.at - t0 > events * 50.0)
            assertTrue(crossings + bounces == events)
        }
        return seg
    }

    @Test fun longRunStaysOnScreensAndKeepsMoving() {
        // gaps, a touching pair (C|E share x = 130 over part of the edge), a screen below, a tiny one, an overlap
        val screens = listOf(
            a, c, RectD(130.0, 20.0, 40.0, 40.0), RectD(70.0, 110.0, 100.0, 60.0),
            RectD(-30.0, 40.0, 15.0, 20.0), RectD(150.0, 50.0, 50.0, 30.0)
        )
        val end = simulate(screens, hx, hy, 20_000)
        assertTrue(end.n > 1_000)
        assertEquals(VX, Math.abs(end.vx), 0.0); assertEquals(VY, Math.abs(end.vy), 0.0)
        // a plate wider than every screen still travels: insets collapse to the middle lines
        val wide = simulate(screens, 45.0, 14.0, 20_000)
        assertTrue(wide.n > 100)
        // two screens exactly side by side and stacked: the shared edges are crossed without zero-length events
        val grid = listOf(
            RectD(0.0, 0.0, 60.0, 100.0), RectD(60.0, 0.0, 60.0, 100.0), RectD(0.0, 100.0, 60.0, 100.0), RectD(60.0, 100.0, 60.0, 100.0)
        )
        simulate(grid, hx, hy, 20_000)
        // starting exactly on the corner the four share
        simulate(grid, hx, hy, 5_000, ClockSegment(60.0, 100.0, VX, VY, 0.0, 0))
        simulate(grid, hx, hy, 5_000, ClockSegment(60.0, 100.0, -VX, -VY, 0.0, 3))
        simulate(listOf(a), hx, hy, 5_000)
    }

    @Test fun aScreenSmallerThanThePlateComesToRestInsteadOfBouncingOnTheSpot() {
        val tiny = listOf(RectD(0.0, 0.0, 10.0, 5.0)) // the plate is 16.1 x 6.5
        var seg = ClockTrack.start(tiny[0], tiny, hx, hy, 0.0)
        assertEquals(ClockSegment(5.0, 2.5, VX, VY, 0.0, 0), seg)
        var events = 0
        while (events < 100) {
            val e = ClockTrack.next(seg, tiny, hx, hy) ?: break
            seg = ClockTrack.apply(seg, e, tiny, hx, hy)
            events++
        }
        assertTrue("a handful of events, then rest: $events", events <= 4)
        assertEquals(0.0, seg.vx, 0.0); assertEquals(0.0, seg.vy, 0.0)
        assertEquals(5.0, seg.x, eps); assertEquals(2.5, seg.y, eps)
        // narrow but tall: it still runs up and down the middle line
        val slot = listOf(RectD(0.0, 0.0, 10.0, 300.0))
        val end = simulate(slot, hx, hy, 200)
        assertEquals(0.0, end.vx, 0.0); assertEquals(VY, Math.abs(end.vy), 0.0)
        assertEquals(5.0, end.x, eps)
    }

    // ------------------------------------------------------------ protocol

    @Test fun effectsClockAndSegmentRoundTrip() {
        val dev = Device("a", "n", "android", 1, true, 240, 432, 30.0, 54.0, 1.0, 0.0, 0.0, 3.0, 8.0)
        val s = WallState(
            7, Mode.PHOTO, 0.8, null, listOf(dev), effects = Effects(clock = true), tzOffsetMin = -420,
            clock = ClockSegment(50.0, 40.5, VX, -VY, 1_796_155_079_788.0, 5_000_000_000L)
        )
        val line = Protocol.encodeState(s)
        val o = JSONObject(line)
        assertTrue(o.getJSONObject("effects").getBoolean("clock"))
        val k = o.getJSONObject("clock")
        assertEquals(50.0, k.getDouble("x"), 0.0); assertEquals(40.5, k.getDouble("y"), 0.0)
        assertEquals(4.330127018922194, k.getDouble("vx"), 0.0); assertEquals(-2.5, k.getDouble("vy"), 0.0)
        assertEquals(1_796_155_079_788L, k.getLong("at"))
        assertEquals(5_000_000_000L, k.getLong("n")) // a 64-bit count
        assertEquals(s, Protocol.decodeState(Protocol.parse(line)!!))
        // clock off is an explicit null and effects.clock false
        val off = JSONObject(Protocol.encodeState(s.copy(clock = null, effects = Effects())))
        assertTrue(off.has("clock") && off.isNull("clock"))
        assertFalse(off.getJSONObject("effects").getBoolean("clock"))
        assertNull(Protocol.decodeState(off)!!.clock)
    }

    @Test fun missingClockFieldsMeanTheDefaults() {
        // a host that knows nothing about the clock
        val old = "{\"type\":\"state\",\"rev\":1,\"mode\":\"photo\",\"brightness\":1,\"image\":null,\"devices\":[]," +
            "\"effects\":{\"drift\":true,\"transition\":\"fade\",\"overlay\":\"none\",\"ball\":false}}"
        val s = Protocol.decodeState(Protocol.parse(old)!!)!!
        assertFalse(s.effects.clock)
        assertNull(s.clock)
        assertNull(Protocol.decodeClock(null))
        assertNull(Protocol.decodeClock(JSONObject("{\"x\":1}")))
        assertNull(Protocol.decodeClock(JSONObject("{\"x\":\"a\",\"y\":2}")))
        assertEquals(ClockSegment(1.0, 2.0, 0.0, 0.0, 0.0, 0), Protocol.decodeClock(JSONObject("{\"x\":1,\"y\":2}")))
        assertEquals(
            ClockSegment(1.0, 2.0, 37.0, 31.0, 9.0, 4), Protocol.decodeClock(JSONObject("{\"x\":1,\"y\":2,\"vx\":37,\"vy\":31,\"at\":9,\"n\":4}"))
        )
        // setEffects: true/false only, anything else is ignored
        assertEquals(true, Protocol.decodeEffectsPatch(JSONObject("{\"clock\":true}")).clock)
        assertEquals(false, Protocol.decodeEffectsPatch(JSONObject("{\"clock\":false}")).clock)
        assertNull(Protocol.decodeEffectsPatch(JSONObject("{\"clock\":\"yes\"}")).clock)
        assertNull(Protocol.decodeEffectsPatch(JSONObject("{\"clock\":1}")).clock)
        assertNull(Protocol.decodeEffectsPatch(JSONObject("{\"ball\":true}")).clock)
        val msg = JSONObject(Protocol.setEffects(EffectsPatch(clock = true)))
        assertEquals("setEffects", msg.getString("type")); assertTrue(msg.getBoolean("clock"))
        assertFalse(JSONObject(Protocol.setEffects(EffectsPatch(ball = true))).has("clock"))
        assertEquals(Effects(clock = true), EffectsPatch(clock = true).applyTo(Effects()))
        assertEquals(Effects(clock = true, ball = true), EffectsPatch(ball = true).applyTo(Effects(clock = true)))
    }

    // ------------------------------------------------------------ host state

    /** One 100 x 60 mm screen at (0, 0): B = (-3, -8) 106 x 76, the plate is 16.1 x 6.5 whatever B is. */
    private fun oneScreen(clock: () -> Long): HostState {
        val s = HostState(clock)
        s.hello(Hello("a", "n", "android", 240, 432, 100.0, 60.0))
        return s
    }

    @Test fun hostTurnsTheClockOnAndOff() {
        var now = 1_000_000L
        val s = oneScreen { now }
        assertNull(s.clockSegment())
        assertNull(s.snapshot(1).clock)
        assertNull(s.nextClockEvent())
        assertFalse(s.applyClockEvent(s.clockSeq()))
        assertFalse(s.setEffects(EffectsPatch(clock = false))) // already off
        val rev = s.rev()
        assertTrue(s.setEffects(EffectsPatch(clock = true)))
        assertEquals(rev + 1, s.rev())
        assertTrue(s.effects().clock)
        assertEquals(ClockSegment(50.0, 30.0, VX, VY, 1_000_000.0, 0), s.clockSegment())
        assertEquals(s.clockSegment(), s.snapshot(1).clock)
        assertFalse(s.setEffects(EffectsPatch(clock = true))) // already on: the segment is untouched
        // the first event: the right bounce at x = 100 − 8.05 (τ 9.6879…), before the bottom one at y = 60 − 3.25 (τ 10.7)
        val next = s.nextClockEvent()!!
        val tau = 41.95 / VX
        assertEquals(1_000_000.0 + tau * 1000, next.atMs, 1e-6)
        assertEquals(s.clockSeq(), next.seq)
        assertFalse(s.applyClockEvent(next.seq - 1)) // a stale timer does nothing
        assertTrue(s.applyClockEvent(next.seq))
        val seg = s.clockSegment()!!
        assertEquals(91.95, seg.x, eps); assertEquals(30.0 + 2.5 * tau, seg.y, eps)
        assertEquals(-VX, seg.vx, 0.0); assertEquals(2.5, seg.vy, 0.0)
        assertEquals(1_009_688.0, seg.at, 0.0); assertEquals(1L, seg.n)
        assertEquals(rev + 2, s.rev())
        assertFalse(s.applyClockEvent(next.seq)) // only once
        // off: gone, and its pending event is void
        val pending = s.nextClockEvent()!!
        assertTrue(s.setEffects(EffectsPatch(clock = false)))
        assertNull(s.clockSegment()); assertNull(s.snapshot(1).clock); assertNull(s.nextClockEvent())
        assertFalse(s.applyClockEvent(pending.seq))
        // on again: a fresh start, even with a stale sequence number around
        now = 2_000_000L
        assertTrue(s.setEffects(EffectsPatch(clock = true)))
        assertEquals(ClockSegment(50.0, 30.0, VX, VY, 2_000_000.0, 0), s.clockSegment())
        assertFalse(s.applyClockEvent(pending.seq))
        // toggled with other effects in one message
        assertTrue(s.setEffects(EffectsPatch(clock = false, ball = true)))
        assertNull(s.clockSegment()); assertNotNull(s.ball())
    }

    @Test fun hostRefitsTheClockAfterLayoutChanges() {
        var now = 1_000_000L
        val s = oneScreen { now }
        s.setEffects(EffectsPatch(clock = true))
        s.applyClockEvent(s.clockSeq()) // (91.95, 54.219…) going (−VX, 2.5), n 1, at 1_009_688
        val seq = s.clockSeq()
        // a small move: the centre is still on the screen, so it carries on from where it is
        now = 1_009_788L
        assertTrue(s.moveDevice("a", 1.0, 0.0))
        var seg = s.clockSegment()!!
        assertEquals(91.95 - VX * 0.1, seg.x, eps); assertEquals(30.0 + 2.5 * (41.95 / VX) + 0.25, seg.y, eps)
        assertEquals(-VX, seg.vx, 0.0); assertEquals(2.5, seg.vy, 0.0)
        assertEquals(1_009_788.0, seg.at, 0.0); assertEquals(1L, seg.n)
        assertTrue(s.clockSeq() != seq)
        assertFalse(s.applyClockEvent(seq)) // the event scheduled before the move is void
        // moved far away: the nearest fitting point of the screen's new place, velocity and count kept
        assertTrue(s.moveDevice("a", 500.0, 500.0))
        seg = s.clockSegment()!!
        assertSeg(ClockSegment(508.05, 503.25, -VX, 2.5, 1_009_788.0, 1), seg)
        assertNotNull(s.nextClockEvent())
        // scaling the device changes its screen and B: re-fitted again (the plate keeps its size)
        val before = s.clockSeq()
        assertTrue(s.setDevice("a", 2.0, null, null))
        assertTrue(s.clockSeq() != before)
        assertTrue(Geometry.screenRect(s.device("a")!!).contains(s.clockSegment()!!.x, s.clockSegment()!!.y))
        // a change that moves no screen (brightness, view) leaves the segment alone
        val kept = s.clockSegment()
        val keptSeq = s.clockSeq()
        s.setBrightness(0.5); s.setView(2.0, 0.5, 0.5)
        assertEquals(kept, s.clockSegment()); assertEquals(keptSeq, s.clockSeq())
        // a second device coming and going keeps it on a screen, moving
        s.hello(Hello("b", "n", "android", 240, 432, 80.0, 50.0))
        s.setOnline("a", false)
        seg = s.clockSegment()!!
        assertTrue(Geometry.screenRect(s.device("b")!!).contains(seg.x, seg.y))
        assertEquals(1L, seg.n); assertEquals(VX, Math.abs(seg.vx), 0.0); assertEquals(VY, Math.abs(seg.vy), 0.0)
        // run it for a while through the host state: always on b's screen, time always advancing
        var last = seg.at
        for (i in 0 until 500) {
            val p = s.nextClockEvent()!!
            assertTrue(p.atMs >= last)
            assertTrue(s.applyClockEvent(p.seq))
            val g = s.clockSegment()!!
            assertTrue(ClockTrack.onScreen(listOf(Geometry.screenRect(s.device("b")!!)), g.x, g.y))
            last = g.at
        }
        assertTrue(last - seg.at > 500 * 50)
    }

    @Test fun hostClockWithoutScreensWaitsForOne() {
        var now = 5_000L
        val s = HostState { now }
        assertTrue(s.setEffects(EffectsPatch(clock = true)))
        assertEquals(ClockSegment(0.0, 0.0, 0.0, 0.0, 5_000.0, 0), s.clockSegment())
        assertNull(s.nextClockEvent())
        assertFalse(s.applyClockEvent(s.clockSeq()))
        now = 9_000L
        s.hello(Hello("a", "n", "android", 240, 432, 100.0, 60.0))
        assertEquals(ClockSegment(0.0, 0.0, VX, VY, 9_000.0, 0), s.clockSegment())
        assertNotNull(s.nextClockEvent())
        // the last device is forgotten: parked again
        s.setOnline("a", false)
        assertEquals(HostState.ForgetResult.REMOVED, s.forget("a"))
        val parked = s.clockSegment()!!
        assertEquals(0.0, parked.vx, 0.0); assertEquals(0.0, parked.vy, 0.0)
        assertNull(s.nextClockEvent())
    }

    @Test fun onlyWhetherTheClockIsOnIsPersisted() {
        val s = oneScreen { 1_000_000L }
        s.setEffects(EffectsPatch(clock = true))
        val before = s.toPersistJson()
        val o = JSONObject(before)
        assertTrue(o.getJSONObject("effects").getBoolean("clock"))
        assertFalse(o.has("clock"))
        // restored switched on, it starts afresh on the (offline) devices' screens
        val r = HostState.restore(before) { 3_000_000L }
        assertTrue(r.effects().clock)
        assertEquals(ClockSegment(50.0, 30.0, VX, VY, 3_000_000.0, 0), r.clockSegment())
        assertNotNull(r.nextClockEvent())
        // state written before the clock existed: off
        o.getJSONObject("effects").remove("clock")
        val old = HostState.restore(o.toString())
        assertFalse(old.effects().clock); assertNull(old.clockSegment())
    }
}
