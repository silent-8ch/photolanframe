package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

class EffectsTest {
    private val eps = 1e-9
    private fun frac(v: Double) = v - floor(v)
    private fun h(i: Int, k: Int) = Hash.hash(i, k)

    // ------------------------------------------------------------ placement

    @Test fun defaultsWithDriftOffReproduceTheOldCoverFormulasExactly() {
        val cases = listOf(
            Triple(RectD(0.0, 0.0, 100.0, 100.0), 200, 100),
            Triple(RectD(10.0, 20.0, 100.0, 50.0), 100, 200),
            Triple(RectD(-9.864366336699044, 4.504924675613495, 180.03, 163.78), 2048, 1365),
            Triple(RectD(-3.0, -8.0, 77.0, 70.0), 1600, 1200),
            Triple(RectD(0.0, 0.0, 33.3333333, 71.7), 1365, 2048),
            Triple(RectD(5.5, -2.25, 123.456, 7.89), 3, 7)
        )
        for ((b, iw, ih) in cases) {
            val old = Geometry.imageRectMm(b, iw, ih)
            for (t in listOf(0.0, 12345.678, 1.796e9)) {
                val new = Placement.imageRectMm(b, iw, ih, ViewState(), false, t)
                assertEquals(old.left, new.left, 0.0)
                assertEquals(old.top, new.top, 0.0)
                assertEquals(old.width, new.width, 0.0)
                assertEquals(old.height, new.height, 0.0)
            }
        }
    }

    @Test fun zoomAndCentreHandComputed() {
        val b = RectD(0.0, 0.0, 100.0, 50.0)
        // 200x100 picture, zoom 2: s = 0.5 * 2 = 1 mm/px, halfW = halfH = 0.25
        var r = Placement.imageRectMm(b, 200, 100, ViewState(2.0, 0.5, 0.5), false, 0.0)
        assertEquals(RectD(-50.0, -25.0, 200.0, 100.0), r)
        r = Placement.imageRectMm(b, 200, 100, ViewState(2.0, 0.0, 1.0), false, 0.0) // clamped to 0.25 / 0.75
        assertEquals(RectD(0.0, -50.0, 200.0, 100.0), r)
        r = Placement.imageRectMm(b, 200, 100, ViewState(2.0, 0.6, 0.3), false, 0.0)
        assertEquals(50.0 - 0.6 * 200, r.left, eps)
        assertEquals(25.0 - 0.3 * 100, r.top, eps)
        // zoom is clamped to 1..8
        assertEquals(8.0 * 0.5, Placement.imageRectMm(b, 200, 100, ViewState(50.0, 0.5, 0.5), false, 0.0).width / 200, eps)
        assertEquals(0.5, Placement.imageRectMm(b, 200, 100, ViewState(0.1, 0.5, 0.5), false, 0.0).width / 200, eps)
        // a wider picture can pan horizontally even at zoom 1: 400x100 -> s = 0.5, halfW = 0.25, halfH = 0.5
        r = Placement.imageRectMm(b, 400, 100, ViewState(1.0, 0.0, 0.2), false, 0.0)
        assertEquals(RectD(0.0, 0.0, 200.0, 50.0), r)
    }

    @Test fun driftFollowsTheSpecFormulas() {
        val b = RectD(-20.0, 5.0, 300.0, 140.0)
        val iw = 1600
        val ih = 1200
        for (t in listOf(0.0, 24.25, 97.0, 1000.5, 1_796_155_079.788)) {
            for (v in listOf(ViewState(), ViewState(2.5, 0.3, 0.8), ViewState(7.9, 0.0, 1.0))) {
                val driftZoom = 1.10 + 0.08 * sin(2 * PI * t / 97)
                val driftX = 0.06 * sin(2 * PI * t / 131)
                val driftY = 0.06 * sin(2 * PI * t / 173 + 1.3)
                val z = (v.zoom * driftZoom).coerceIn(1.0, 8.0)
                val s = max(b.width / iw, b.height / ih) * z
                val halfW = b.width / (2 * iw * s)
                val halfH = b.height / (2 * ih * s)
                val cx = (v.cx + driftX).coerceIn(halfW, 1 - halfW)
                val cy = (v.cy + driftY).coerceIn(halfH, 1 - halfH)
                val r = Placement.imageRectMm(b, iw, ih, v, true, t)
                assertEquals(b.centerX - cx * iw * s, r.left, 1e-9)
                assertEquals(b.centerY - cy * ih * s, r.top, 1e-9)
                assertEquals(iw * s, r.width, 1e-9)
                // the picture always covers B
                assertTrue(r.left <= b.left + 1e-9 && r.right >= b.right - 1e-9)
                assertTrue(r.top <= b.top + 1e-9 && r.bottom >= b.bottom - 1e-9)
            }
        }
        assertEquals(1.10, Placement.driftZoom(0.0), eps)
        assertEquals(1.18, Placement.driftZoom(97.0 / 4), eps)
        assertEquals(0.06, Placement.driftX(131.0 / 4), eps)
        assertEquals(0.06 * sin(1.3), Placement.driftY(0.0), eps)
    }

    @Test fun pinchKeepsThePicturePointUnderTheCentroid() {
        val b = RectD(0.0, 0.0, 200.0, 100.0)
        val iw = 1000
        val ih = 800
        for (drift in listOf(false, true)) {
            val t = 55.5
            val start = ViewState(2.0, 0.5, 0.5)
            val anchor = DoubleArray(2)
            Placement.pictureFraction(b, iw, ih, start, drift, t, 70.0, 40.0, anchor)
            // fingers spread 1.5x and the centroid moved to (90, 55)
            val v = Placement.pinchView(b, iw, ih, start.zoom, 1.5, anchor[0], anchor[1], 90.0, 55.0, drift, t)
            assertEquals(3.0, v.zoom, eps)
            val after = DoubleArray(2)
            Placement.pictureFraction(b, iw, ih, v, drift, t, 90.0, 55.0, after)
            assertEquals(anchor[0], after[0], 1e-9)
            assertEquals(anchor[1], after[1], 1e-9)
        }
        // zoom is clamped, and so is the centre
        val v = Placement.pinchView(b, iw, ih, 4.0, 10.0, 0.5, 0.5, -5000.0, 5000.0, false, 0.0)
        assertEquals(8.0, v.zoom, eps)
        assertEquals(1.0, v.cx, eps)
        assertEquals(0.0, v.cy, eps)
        assertEquals(1.0, Placement.pinchView(b, iw, ih, 2.0, 0.01, 0.5, 0.5, 100.0, 50.0, false, 0.0).zoom, eps)
    }

    @Test fun viewEasing() {
        assertEquals(1.0 + 2.0 * (1 - exp(-1.0)), Placement.ease(1.0, 3.0, 0.12), eps)
        assertEquals(1.0, Placement.ease(1.0, 3.0, 0.0), eps)
        assertEquals(1.0, Placement.ease(1.0, 3.0, -1.0), eps)
        assertEquals(3.0, Placement.ease(1.0, 3.0, 100.0), 1e-9)
        var v = 0.0
        repeat(25) { v = Placement.ease(v, 1.0, 0.04) } // one second at 25 fps
        assertEquals(1 - exp(-1.0 / 0.12), v, 1e-9)
    }

    @Test fun viewStateClamps() {
        assertEquals(ViewState(8.0, 0.0, 1.0), ViewState(99.0, -3.0, 4.0).clamped())
        assertEquals(ViewState(1.0, 0.5, 0.5), ViewState(0.0, 0.5, 0.5).clamped())
    }

    // ------------------------------------------------------------ transitions

    @Test fun sweepsInEveryDirectionStartHiddenAndEndShown() {
        // the forward sweep is the wipe
        val b = RectD(10.0, 0.0, 200.0, 80.0)
        for (p in listOf(0.0, 0.3, 1.0)) assertEquals(Transition.wipeEdge(p, b), Transition.sweepEdge(p, b.left, b.width, false), eps)
        assertEquals(12.0, Transition.sweepFeather(80.0), eps)
        for (reverse in listOf(false, true)) {
            val f = Transition.sweepFeather(b.width)
            val at0 = Transition.sweepEdge(0.0, b.left, b.width, reverse)
            val at1 = Transition.sweepEdge(1.0, b.left, b.width, reverse)
            for (x in listOf(b.left, b.centerX, b.right)) {
                assertEquals(0.0, Transition.sweepAlpha(x, at0, f, reverse), eps)
                assertEquals(1.0, Transition.sweepAlpha(x, at1, f, reverse), eps)
            }
            // half way, the side the edge came from is shown and the other is not
            val mid = Transition.sweepEdge(0.5, b.left, b.width, reverse)
            assertEquals(1.0, Transition.sweepAlpha(if (reverse) b.right else b.left, mid, f, reverse), eps)
            assertEquals(0.0, Transition.sweepAlpha(if (reverse) b.left else b.right, mid, f, reverse), eps)
        }
    }

    @Test fun circleSlideAndZoom() {
        val b = RectD(0.0, 0.0, 300.0, 400.0) // half diagonal 250, F = 37.5
        assertEquals(250.0, Transition.circleMax(b), eps)
        assertEquals(37.5, Transition.circleFeather(b), eps)
        assertEquals(-37.5, Transition.circleRadius(0.0, b), eps) // nothing shows, not even the centre
        assertEquals(250.0, Transition.circleRadius(1.0, b), eps) // the corners are fully shown
        assertEquals(0.0, Transition.ease(0.0), eps)
        assertEquals(0.5, Transition.ease(0.5), eps)
        assertEquals(1.0, Transition.ease(1.0), eps)
        assertEquals(0.0, Transition.slideShift(0.0, b), eps)
        assertEquals(300.0, Transition.slideShift(1.0, b), eps)
        assertEquals(1.0, Transition.zoomOld(0.0), eps); assertEquals(1.35, Transition.zoomOld(1.0), eps)
        assertEquals(1.15, Transition.zoomNew(0.0), eps); assertEquals(1.0, Transition.zoomNew(1.0), eps)
    }

    @Test fun randomPicksOneRealTransitionPerPicture() {
        assertEquals(Fx.SLIDE, Transition.resolve(Fx.SLIDE, 5))
        assertEquals(Fx.NONE, Transition.resolve(Fx.NONE, 5))
        val picked = (1L..200L).map { Transition.resolve(Fx.RANDOM, it) }
        assertEquals(picked, (1L..200L).map { Transition.resolve(Fx.RANDOM, it) }) // the same on every screen
        assertEquals(Fx.RANDOM_POOL.toSet(), picked.toSet())
        assertFalse(Fx.RANDOM in Fx.RANDOM_POOL || Fx.NONE in Fx.RANDOM_POOL)
        assertTrue(Fx.TRANSITIONS.containsAll(Fx.RANDOM_POOL + Fx.RANDOM + Fx.NONE))
        // every name survives the wire
        for (t in Fx.TRANSITIONS) {
            val o = Protocol.parse(Protocol.setEffects(EffectsPatch(transition = t)))!!
            assertEquals(t, Protocol.decodeEffectsPatch(o).transition)
        }
    }

    @Test fun transitionProgressAndWipe() {
        assertEquals(0.0, Transition.progress(1000.0, 2000.0), eps)
        assertEquals(0.0, Transition.progress(2000.0, 2000.0), eps)
        assertEquals(0.5, Transition.progress(2750.0, 2000.0), eps)
        assertEquals(1.0, Transition.progress(3500.0, 2000.0), eps)
        assertEquals(1.0, Transition.progress(9e9, 2000.0), eps)
        val b = RectD(10.0, 0.0, 200.0, 80.0) // F = 30
        assertEquals(30.0, Transition.wipeFeather(b), eps)
        assertEquals(-20.0, Transition.wipeEdge(0.0, b), eps)
        assertEquals(95.0, Transition.wipeEdge(0.5, b), eps)
        assertEquals(210.0, Transition.wipeEdge(1.0, b), eps)
        // at p = 0 nothing of the new picture shows; at p = 1 all of it does
        assertEquals(0.0, Transition.wipeAlpha(b.left, Transition.wipeEdge(0.0, b), 30.0), eps)
        assertEquals(1.0, Transition.wipeAlpha(b.right, Transition.wipeEdge(1.0, b), 30.0), eps)
        assertEquals(1.0, Transition.wipeAlpha(50.0, 95.0, 30.0), eps)
        assertEquals(1.0, Transition.wipeAlpha(95.0, 95.0, 30.0), eps)
        assertEquals(0.5, Transition.wipeAlpha(110.0, 95.0, 30.0), eps)
        assertEquals(0.0, Transition.wipeAlpha(125.0, 95.0, 30.0), eps)
        assertEquals(0.0, Transition.wipeAlpha(200.0, 95.0, 30.0), eps)
    }

    // ------------------------------------------------------------ ripples

    @Test fun rippleAgeRadiusAndFade() {
        assertEquals(1.25, RippleSet.age(10_000.0, 11_250.0), eps)
        assertEquals(150.0, RippleSet.radius(1.25), eps)
        assertEquals(0.25, RippleSet.fade(1.25), eps)
        assertEquals(1.0, RippleSet.fade(0.0), eps)
        assertEquals(0.0, RippleSet.fade(2.5), eps)
        assertEquals(0.0, RippleSet.fade(3.0), eps)
        assertEquals(0.0, RippleSet.fade(-0.1), eps)
        assertEquals(0.6 * 0.64, RippleSet.OUTER_ALPHA * RippleSet.fade(0.5), eps)
    }

    @Test fun rippleSetKeepsEightDropsOldestIgnoresStaleAndPrunes() {
        val r = RippleSet()
        assertFalse(r.add(1.0, 1.0, 0.0, 2501.0)) // already older than L
        assertTrue(r.add(1.0, 1.0, 0.0, 2500.0))
        assertFalse(r.add(Double.NaN, 1.0, 0.0, 0.0))
        for (i in 1..9) assertTrue(r.add(i.toDouble(), 0.0, 100.0 * i, 1000.0))
        assertEquals(8, r.count)
        assertEquals(2.0, r.x(0), eps) // the two oldest were dropped
        assertEquals(9.0, r.x(7), eps)
        assertEquals(0.8, r.ageOf(0, 1000.0), eps)
        r.prune(200.0 + 2500.0) // exactly at the end of its life: still kept
        assertEquals(8, r.count)
        r.prune(450.0 + 2500.0) // ripples at 200, 300, 400 are over
        assertEquals(5, r.count)
        assertEquals(5.0, r.x(0), eps)
        r.prune(1e9)
        assertEquals(0, r.count)
    }

    // ------------------------------------------------------------ ball

    @Test fun ballPositionAndVelocity() {
        val b = Ball(10.0, 20.0, 300.0, -120.0, 1000.0)
        assertEquals(10.0, BallPhysics.posX(b, 1000.0), eps)
        assertEquals(10.0, BallPhysics.posX(b, 500.0), eps) // τ = max(0, ...)
        val tau = 1.5
        val travel = (1 - exp(-0.6 * tau)) / 0.6
        assertEquals(10.0 + 300.0 * travel, BallPhysics.posX(b, 2500.0), eps)
        assertEquals(20.0 - 120.0 * travel, BallPhysics.posY(b, 2500.0), eps)
        assertEquals(300.0 * exp(-0.9), BallPhysics.velX(b, 2500.0), eps)
        assertEquals(-120.0 * exp(-0.9), BallPhysics.velY(b, 2500.0), eps)
        // hand-checked number: 300 mm/s for 1 s travels 300 * (1 - e^-0.6) / 0.6 = 225.594 mm
        assertEquals(225.5941819, BallPhysics.posX(Ball(0.0, 0.0, 300.0, 0.0, 0.0), 1000.0), 1e-6)
        // it never travels further than v / k
        assertEquals(10.0 + 500.0, BallPhysics.posX(b, 1e12), 1e-6)
    }

    @Test fun analyticWallHitTime() {
        // p0 = 10, v0 = 300, bound 100, k = 0.6: q = 0.18, τ = -ln(0.82) / 0.6
        val tau = BallPhysics.hitTime(10.0, 300.0, 0.0, 100.0)!!
        assertEquals(0.3307515645, tau, 1e-9)
        assertEquals(-ln(0.82) / 0.6, tau, 1e-12)
        // and the ball really is at the wall then
        assertEquals(100.0, BallPhysics.posX(Ball(10.0, 0.0, 300.0, 0.0, 0.0), tau * 1000), 1e-9)
        // moving the other way it aims for the low bound
        val back = BallPhysics.hitTime(10.0, -300.0, 0.0, 100.0)!!
        assertEquals(-ln(1 - 0.6 * 10 / 300) / 0.6, back, 1e-12)
        // too slow to reach the wall: drag stops it first (q >= 1)
        assertNull(BallPhysics.hitTime(10.0, 54.0, 0.0, 100.0)) // reaches 10 + 54/0.6 = 100 only at infinity
        assertNull(BallPhysics.hitTime(10.0, 20.0, 0.0, 100.0))
        assertNull(BallPhysics.hitTime(10.0, 0.0, 0.0, 100.0))
        assertEquals(0.0, BallPhysics.hitTime(100.0, 5.0, 0.0, 100.0)!!, 0.0)
    }

    @Test fun nextHitPicksTheEarliestAxisAndBounceReversesIt() {
        val bounds = RectD(0.0, 0.0, 100.0, 200.0)
        val ball = Ball(10.0, 150.0, 300.0, 400.0, 5000.0)
        val hit = BallPhysics.nextHit(ball, bounds)!!
        val tx = -ln(1 - 0.6 * 90 / 300) / 0.6
        val ty = -ln(1 - 0.6 * 50 / 400) / 0.6
        assertTrue(ty < tx)
        assertEquals(ty, hit.tau, 1e-12)
        assertTrue(hit.hitY)
        assertFalse(hit.hitX)
        val next = BallPhysics.afterHit(ball, hit, bounds)
        assertEquals(200.0, next.y, 1e-9)
        assertEquals(10.0 + 300.0 * (1 - exp(-0.6 * ty)) / 0.6, next.x, 1e-9)
        assertEquals(300.0 * exp(-0.6 * ty), next.vx, 1e-9)
        assertEquals(-0.85 * 400.0 * exp(-0.6 * ty), next.vy, 1e-9)
        assertEquals(Math.round(5000.0 + ty * 1000).toDouble(), next.at, 0.0)
        // a corner hit reverses both
        val corner = BallPhysics.nextHit(Ball(50.0, 50.0, 100.0, 100.0, 0.0), RectD(0.0, 0.0, 60.0, 60.0))!!
        assertTrue(corner.hitX && corner.hitY)
        assertNull(BallPhysics.nextHit(Ball(50.0, 50.0, 0.0, 0.0, 0.0), bounds))
        assertNull(BallPhysics.nextHit(Ball(50.0, 100.0, 1.0, -1.0, 0.0), bounds))
    }

    @Test fun ballBoundsAndSpeedClamp() {
        assertEquals(RectD(6.0, 16.0, 88.0, 28.0), BallPhysics.bounds(RectD(0.0, 10.0, 100.0, 40.0)))
        val tiny = BallPhysics.bounds(RectD(0.0, 0.0, 8.0, 100.0)) // narrower than the ball: centre line
        assertEquals(4.0, tiny.left, eps)
        assertEquals(0.0, tiny.width, eps)
        assertEquals(1.0, BallPhysics.speedFactor(900.0, 1200.0), eps) // exactly 1500
        assertEquals(0.5, BallPhysics.speedFactor(1800.0, 2400.0), eps)
        assertEquals(1.0, BallPhysics.speedFactor(0.0, 0.0), eps)
    }

    // ------------------------------------------------------------ rate limit

    @Test fun rateLimiterSlidingWindow() {
        val r = RateLimiter(5)
        for (i in 0 until 5) assertTrue(r.tryAcquire(1000L + i * 10))
        assertFalse(r.tryAcquire(1050))
        assertFalse(r.tryAcquire(1999))
        assertTrue(r.tryAcquire(2000)) // the first one (t = 1000) left the window
        assertFalse(r.tryAcquire(2005))
        assertTrue(r.tryAcquire(2010))
        assertTrue(r.tryAcquire(10_000))
        val nav = RateLimiter(2)
        assertTrue(nav.tryAcquire(0)); assertTrue(nav.tryAcquire(1)); assertFalse(nav.tryAcquire(999)); assertTrue(nav.tryAcquire(1000))
        var passed = 0
        val flood = RateLimiter(5)
        for (ms in 0L until 10_000L) if (flood.tryAcquire(ms)) passed++
        assertEquals(50, passed)
    }

    // ------------------------------------------------------------ overlays

    @Test fun particleCount() {
        assertEquals(20, Overlays.count(RectD(0.0, 0.0, 10.0, 10.0), 150.0))
        assertEquals(400, Overlays.count(RectD(0.0, 0.0, 1000.0, 1000.0), 150.0))
        assertEquals(100, Overlays.count(RectD(0.0, 0.0, 150.0, 100.0), 150.0))
        assertEquals(125, Overlays.count(RectD(0.0, 0.0, 150.0, 100.0), 120.0))
        assertEquals(25, Overlays.count(RectD(0.0, 0.0, 150.0, 100.0), 600.0))
        assertEquals(33, Overlays.count(RectD(0.0, 0.0, 100.0, 49.5), 150.0)) // exactly 33
        assertEquals(33, Overlays.count(RectD(0.0, 0.0, 100.0, 50.0), 150.0)) // 33.33 rounds down
        assertEquals(34, Overlays.count(RectD(0.0, 0.0, 100.0, 50.25), 150.0)) // exactly 33.5 rounds up
        assertEquals(34, Overlays.count(RectD(0.0, 0.0, 100.0, 51.0), 150.0)) // 34.0
    }

    @Test fun snowMatchesTheFormulas() {
        val b = RectD(-12.0, 7.0, 180.0, 164.0)
        val f = SnowField(200)
        for (t in listOf(0.0, 3.21, 1_796_155_079.788)) for (i in listOf(0, 1, 17, 199)) {
            val r = 0.6 + 1.2 * h(i, 0)
            val v = 12 + 18 * h(i, 1)
            val a = 4 + 8 * h(i, 2)
            val q = 3 + 4 * h(i, 3)
            val y = b.top - r + frac(h(i, 4) + t * v / (b.height + 2 * r)) * (b.height + 2 * r)
            val x = b.left + h(i, 5) * b.width + a * sin(2 * PI * (t / q + h(i, 6)))
            assertEquals(r, f.r[i], 0.0)
            assertEquals(y, f.y(i, t, b), 1e-9)
            assertEquals(x, f.x(i, t, b), 1e-9)
            assertTrue(f.y(i, t, b) >= b.top - r && f.y(i, t, b) <= b.bottom + r)
        }
        // particle 0 at T = 0: hash(0, k) for k = 0, 4, 5, 6
        assertEquals(0.6, f.r[0], 0.0) // hash(0,0) = 0
        assertEquals(b.top - 0.6 + h(0, 4) * (b.height + 1.2), f.y(0, 0.0, b), 1e-12)
        // one second later it has fallen v mm
        val v0 = 12 + 18 * h(0, 1)
        val dy = f.y(0, 1.0, b) - f.y(0, 0.0, b)
        assertTrue(Math.abs(dy - v0) < 1e-9 || Math.abs(dy - v0 + (b.height + 1.2)) < 1e-9)
    }

    @Test fun rainMatchesTheFormulas() {
        val b = RectD(3.0, -40.0, 220.0, 130.0)
        val f = RainField(300)
        for (t in listOf(0.0, 0.5, 86_400.25)) for (i in listOf(0, 5, 150, 299)) {
            val len = 6 + 6 * h(i, 0)
            val v = 250 + 150 * h(i, 1)
            val y = b.top + frac(h(i, 2) + t * v / (b.height + len)) * (b.height + len)
            val x = b.left + h(i, 3) * (b.width + 0.2 * len)
            assertEquals(len, f.len[i], 0.0)
            assertEquals(y, f.y(i, t, b), 1e-9)
            assertEquals(x, f.x(i, b), 1e-9)
        }
        assertEquals(6.0, f.len[0], 0.0)
        assertEquals(b.top + h(0, 2) * (b.height + 6.0), f.y(0, 0.0, b), 1e-12)
    }

    @Test fun firefliesMatchTheFormulas() {
        val b = RectD(0.0, 0.0, 300.0, 150.0)
        val f = FireflyField(75)
        for (t in listOf(0.0, 9.99, 5_000_000.125)) for (i in listOf(0, 3, 74)) {
            val x = b.centerX + 0.5 * b.width * sin(2 * PI * (t / (20 + 40 * h(i, 2)) + h(i, 0)))
            val y = b.centerY + 0.5 * b.height * sin(2 * PI * (t / (20 + 40 * h(i, 3)) + h(i, 1)))
            val alpha = 0.15 + 0.85 * (0.5 + 0.5 * sin(2 * PI * (t / (2 + 3 * h(i, 4)) + h(i, 5))))
            assertEquals(x, f.x(i, t, b), 1e-9)
            assertEquals(y, f.y(i, t, b), 1e-9)
            assertEquals(alpha, f.alpha(i, t), 1e-9)
            assertTrue(f.alpha(i, t) >= 0.15 - 1e-12 && f.alpha(i, t) <= 1.0 + 1e-12)
        }
        assertEquals(150.0, f.x(0, 0.0, b), 1e-12) // hash(0,0) = 0 -> on the centre line
    }

    @Test fun sweepBandHandComputed() {
        val b = RectD(0.0, 0.0, 100.0, 40.0) // S = 120, Wd = 30
        assertEquals(120.0, Overlays.sweepSpan(b), eps)
        assertEquals(30.0, Overlays.sweepWidth(b), eps)
        assertEquals(-30.0, Overlays.sweepCentre(0.0, b), eps)
        assertEquals(60.0, Overlays.sweepCentre(7.0, b), eps)
        assertEquals(60.0, Overlays.sweepCentre(7.0 + 14.0 * 1000, b), 1e-6)
        assertEquals(-30.0 + 0.25 * 180, Overlays.sweepCentre(3.5, b), eps)
        assertEquals(0.35, Overlays.sweepAlpha(60.0, 0.0, 7.0, b), eps)
        assertEquals(0.35, Overlays.sweepAlpha(50.0, 20.0, 7.0, b), eps) // a = 50 + 10
        assertEquals(0.175, Overlays.sweepAlpha(52.5, 0.0, 7.0, b), eps)
        assertEquals(0.175, Overlays.sweepAlpha(67.5, 0.0, 7.0, b), eps)
        assertEquals(0.0, Overlays.sweepAlpha(75.0, 0.0, 7.0, b), eps)
        assertEquals(0.0, Overlays.sweepAlpha(0.0, 0.0, 7.0, b), eps)
        // with an offset B the coordinate is relative to its top-left
        val o = RectD(500.0, -70.0, 100.0, 40.0)
        assertEquals(0.35, Overlays.sweepAlpha(550.0, -50.0, 7.0, o), eps)
        assertEquals(0.0, Overlays.sweepAlpha(0.0, 0.0, 7.0, RectD(0.0, 0.0, 0.0, 0.0)), eps)
    }

    // ------------------------------------------------------------ protocol

    @Test fun stateCarriesEffectsFieldsAndRoundTrips() {
        val s = WallState(
            7, Mode.PHOTO, 0.8, ImageInfo(3, 640, 480, 47802, "http://x/a.gif", 1_796_155_081_788L, ImageInfo.KIND_GIF),
            listOf(dev("a")), ViewState(2.5, 0.25, 0.75), Effects(false, Fx.WIPE, Fx.SNOW, true), -420,
            Ball(50.0, 40.0, -12.5, 300.0, 1_796_155_079_788.0)
        )
        val line = Protocol.encodeState(s)
        val o = JSONObject(line)
        assertEquals(2.5, o.getJSONObject("view").getDouble("zoom"), 0.0)
        assertEquals("wipe", o.getJSONObject("effects").getString("transition"))
        assertEquals(false, o.getJSONObject("effects").getBoolean("drift"))
        assertEquals(-420, o.getInt("tzOffsetMin"))
        assertEquals(1_796_155_079_788L, o.getJSONObject("ball").getLong("at"))
        assertEquals(1_796_155_081_788L, o.getJSONObject("image").getLong("at"))
        assertEquals("gif", o.getJSONObject("image").getString("kind"))
        assertEquals(s, Protocol.decodeState(Protocol.parse(line)!!))
        // ball off is an explicit null
        val off = JSONObject(Protocol.encodeState(s.copy(ball = null, effects = Effects())))
        assertTrue(off.has("ball") && off.isNull("ball"))
        assertEquals("still", JSONObject(Protocol.encodeState(s.copy(image = ImageInfo(1, 2, 2, 1, "u")))).getJSONObject("image").getString("kind"))
    }

    @Test fun missingFieldsFromAnOldHostMeanTheDefaults() {
        val line = "{\"type\":\"state\",\"rev\":1,\"mode\":\"photo\",\"brightness\":1," +
            "\"image\":{\"rev\":2,\"width\":10,\"height\":10,\"port\":47802,\"url\":\"u\"},\"devices\":[]}"
        val s = Protocol.decodeState(Protocol.parse(line)!!)!!
        assertEquals(ViewState(1.0, 0.5, 0.5), s.view)
        assertEquals(Effects(true, "fade", "none", false), s.effects)
        assertEquals(0, s.tzOffsetMin)
        assertNull(s.ball)
        assertEquals(0L, s.image!!.at)
        assertEquals("still", s.image!!.kind)
        assertFalse(s.image!!.isGif)
    }

    @Test fun invalidEffectValuesAreIgnoredAndViewsClamped() {
        val o = JSONObject(
            "{\"drift\":\"yes\",\"transition\":\"spin\",\"overlay\":\"rain\",\"mood\":true,\"ball\":true,\"extra\":5}"
        )
        assertEquals(EffectsPatch(null, null, "rain", true), Protocol.decodeEffectsPatch(o)) // mood is gone: ignored
        assertEquals(Effects(true, "fade", "rain", true), Protocol.decodeEffects(o))
        assertEquals(EffectsPatch(), Protocol.decodeEffectsPatch(JSONObject("{\"overlay\":\"hail\",\"transition\":7}")))
        assertEquals(ViewState(8.0, 0.0, 1.0), Protocol.decodeView(JSONObject("{\"zoom\":40,\"cx\":-1,\"cy\":9}")))
        assertEquals(ViewState(), Protocol.decodeView(JSONObject("{\"zoom\":\"2\"}")))
        assertEquals(ViewState(), Protocol.decodeView(null))
        assertNull(Protocol.decodeBall(JSONObject("{\"x\":1}")))
        assertEquals(Ball(1.0, 2.0, 0.0, 0.0, 0.0), Protocol.decodeBall(JSONObject("{\"x\":1,\"y\":2}")))
    }

    @Test fun newMessagesEncode() {
        assertEquals("getState", JSONObject(Protocol.getState()).getString("type"))
        val v = JSONObject(Protocol.setView(ViewState(2.0, 0.25, 0.75)))
        assertEquals("setView", v.getString("type"))
        assertEquals(2.0, v.getDouble("zoom"), 0.0); assertEquals(0.25, v.getDouble("cx"), 0.0); assertEquals(0.75, v.getDouble("cy"), 0.0)
        val e = JSONObject(Protocol.setEffects(EffectsPatch(overlay = Fx.SWEEP, ball = false)))
        assertEquals("sweep", e.getString("overlay")); assertEquals(false, e.getBoolean("ball"))
        assertFalse(e.has("drift")); assertFalse(e.has("transition")); assertFalse(e.has("mood"))
        val r = JSONObject(Protocol.ripple(12.5, -3.0))
        assertEquals(12.5, r.getDouble("x"), 0.0); assertFalse(r.has("at"))
        val ev = JSONObject(Protocol.rippleEvent(12.5, -3.0, 1_796_155_079_788L))
        assertEquals("ripple", ev.getString("type")); assertEquals(1_796_155_079_788L, ev.getLong("at"))
        assertEquals(-1, JSONObject(Protocol.nav(-1)).getInt("dir"))
        assertEquals(1, Protocol.navDir(JSONObject("{\"dir\":1}")))
        assertEquals(-1, Protocol.navDir(JSONObject("{\"dir\":-1.0}")))
        for (bad in listOf("{}", "{\"dir\":0}", "{\"dir\":2}", "{\"dir\":\"1\"}", "{\"dir\":0.5}", "{\"dir\":true}")) {
            assertNull(bad, Protocol.navDir(JSONObject(bad)))
        }
        val t = JSONObject(Protocol.ballThrow(1.0, 2.0, 3.0, -4.0))
        assertEquals("ballThrow", t.getString("type")); assertEquals(-4.0, t.getDouble("vy"), 0.0)
        assertEquals("ballMove", JSONObject(Protocol.ballMove(1.0, 2.0)).getString("type"))
    }

    // ------------------------------------------------------------ host state

    private fun twoPhones(clock: () -> Long = { 1_000_000L }): HostState {
        val s = HostState(clock)
        s.hello(Hello("a", "n", "android", 240, 432, 100.0, 60.0)) // outer rect (-3, -8) .. (103, 68)
        return s
    }

    @Test fun hostDefaultsAndSetView() {
        val s = twoPhones()
        val snap = s.snapshot(1, -420)
        assertEquals(ViewState(), snap.view)
        assertEquals(Effects(), snap.effects)
        assertEquals(-420, snap.tzOffsetMin)
        assertNull(snap.ball)
        val rev = s.rev()
        assertTrue(s.setView(3.0, 0.2, 0.9))
        assertEquals(ViewState(3.0, 0.2, 0.9), s.view())
        assertTrue(s.setView(100.0, -5.0, 5.0))
        assertEquals(ViewState(8.0, 0.0, 1.0), s.view())
        assertFalse(s.setView(8.0, 0.0, 1.0))
        assertFalse(s.setView(Double.NaN, 0.5, 0.5))
        assertTrue(s.setView(0.0, 0.5, 0.5))
        assertEquals(ViewState(), s.view())
        assertEquals(rev + 3, s.rev())
    }

    @Test fun hostSetEffectsAndBallLifecycle() {
        val s = twoPhones()
        assertTrue(s.setEffects(EffectsPatch(overlay = Fx.SNOW)))
        assertEquals(Effects(true, "fade", "snow", false), s.effects())
        assertFalse(s.setEffects(EffectsPatch(overlay = Fx.SNOW)))
        assertFalse(s.setEffects(EffectsPatch()))
        assertNull(s.ball())
        assertFalse(s.ballMove(1.0, 1.0)) // ignored while the ball is off
        assertFalse(s.ballThrow(1.0, 1.0, 5.0, 5.0))
        assertTrue(s.setEffects(EffectsPatch(ball = true)))
        // at the centre of B, at rest: B = (-3,-8) 106 x 76
        assertEquals(Ball(50.0, 30.0, 0.0, 0.0, 1_000_000.0), s.ball())
        assertEquals(s.ball(), s.snapshot(1).ball)
        assertNull(s.nextBounce())
        assertTrue(s.setEffects(EffectsPatch(ball = false)))
        assertNull(s.ball())
        assertNull(s.snapshot(1).ball)
    }

    @Test fun hostBallMoveThrowClampAndBounceScheduling() {
        var now = 1_000_000L
        val s = twoPhones { now }
        s.setEffects(EffectsPatch(ball = true))
        // centre confined to B inset by 6: x 3..97, y -2..62
        assertTrue(s.ballMove(-500.0, 500.0))
        assertEquals(Ball(3.0, 62.0, 0.0, 0.0, 1_000_000.0), s.ball())
        now = 1_000_500L
        assertTrue(s.ballThrow(10.0, 30.0, 300.0, 0.0))
        assertEquals(Ball(10.0, 30.0, 300.0, 0.0, 1_000_500.0), s.ball())
        val next = s.nextBounce()!!
        val tau = -ln(1 - 0.6 * (97.0 - 10.0) / 300.0) / 0.6
        assertEquals(1_000_500.0 + tau * 1000, next.atMs, 1e-6)
        // the speed is clamped to 1500 mm/s, keeping the direction
        s.ballThrow(50.0, 30.0, 3000.0, -4000.0)
        assertEquals(900.0, s.ball()!!.vx, 1e-9)
        assertEquals(-1200.0, s.ball()!!.vy, 1e-9)
        // a stale schedule is not applied
        assertFalse(s.applyBounce(next.seq))
        // garbage is ignored
        val before = s.ball()
        assertFalse(s.ballThrow(Double.NaN, 0.0, 0.0, 0.0))
        assertFalse(s.ballThrow(0.0, 0.0, Double.POSITIVE_INFINITY, 0.0))
        assertEquals(before, s.ball())

        // apply the bounce when its time comes
        s.ballThrow(10.0, 30.0, 300.0, 0.0)
        val b1 = s.nextBounce()!!
        val rev = s.rev()
        assertTrue(s.applyBounce(b1.seq))
        val after = s.ball()!!
        assertEquals(97.0, after.x, 1e-9)
        assertEquals(-0.85 * 300.0 * Math.exp(-0.6 * tau), after.vx, 1e-9)
        assertEquals(Math.round(b1.atMs).toDouble(), after.at, 0.0)
        assertEquals(rev + 1, s.rev())
        assertFalse(s.applyBounce(b1.seq))
    }

    @Test fun bouncesAlwaysDieOut() {
        var now = 0L
        val s = twoPhones { now }
        s.setEffects(EffectsPatch(ball = true))
        s.ballThrow(50.0, 30.0, 1500.0, 1100.0)
        var bounces = 0
        while (true) {
            val n = s.nextBounce() ?: break
            now = Math.ceil(n.atMs).toLong()
            assertTrue(s.applyBounce(n.seq))
            val b = s.ball()!!
            assertTrue(b.x >= 3.0 - 1e-9 && b.x <= 97.0 + 1e-9 && b.y >= -2.0 - 1e-9 && b.y <= 62.0 + 1e-9)
            if (++bounces > 500) throw AssertionError("ball never stops")
        }
        assertTrue(bounces in 3..200)
        val last = s.ball()!!
        // no further bounce: either slower than 5 mm/s or drag stops it before the next wall
        assertTrue(Math.hypot(last.vx, last.vy) < 5.0 || BallPhysics.nextHit(last, RectD(3.0, -2.0, 94.0, 64.0)) == null)
    }

    @Test fun slowBallsAndCrampedWallsDoNotBounce() {
        val s = twoPhones()
        s.setEffects(EffectsPatch(ball = true))
        s.ballThrow(96.0, 30.0, 4.0, 0.0) // under 5 mm/s
        assertNull(s.nextBounce())
        s.ballThrow(50.0, 30.0, 20.0, 0.0) // stops by drag after 33 mm
        assertNull(s.nextBounce())
        // a wall too small for the ball to move in: no velocity, no bounce storm
        val tiny = HostState { 5L }
        tiny.hello(Hello("t", "n", "android", 10, 10, 2.0, 2.0)) // B = 8 x 18
        tiny.setEffects(EffectsPatch(ball = true))
        assertTrue(tiny.ballThrow(0.0, 0.0, 1500.0, 1500.0))
        assertEquals(0.0, tiny.ball()!!.vx, 0.0)
        assertTrue(tiny.ball()!!.vy != 0.0)
        // no devices at all
        val empty = HostState { 5L }
        empty.setEffects(EffectsPatch(ball = true))
        assertEquals(Ball(0.0, 0.0, 0.0, 0.0, 5.0), empty.ball())
        assertTrue(empty.ballThrow(3.0, 3.0, 100.0, 100.0))
        assertNull(empty.nextBounce())
    }

    @Test fun ballIsReclampedAtRestWhenBoundsChange() {
        var now = 1000L
        val s = twoPhones { now }
        s.setEffects(EffectsPatch(ball = true))
        s.ballThrow(90.0, 30.0, 100.0, 50.0)
        val seq = s.ballSeq()
        now = 1200L
        // a change that leaves B alone leaves the ball alone
        s.setBrightness(0.5)
        s.setOnline("a", false)
        assertEquals(seq, s.ballSeq())
        assertEquals(100.0, s.ball()!!.vx, 0.0)
        // shrinking B (scale 0.5: screen 50 x 30, outer (-3,-8)..(53,38)) re-clamps the ball, at rest, now
        val flying = s.ball()!!
        assertTrue(s.setDevice("a", 0.5, null, null))
        val b = s.ball()!!
        assertEquals(47.0, b.x, 1e-9) // was beyond the new right bound 53 - 6
        assertTrue(BallPhysics.posY(flying, 1200.0) > 32.0)
        assertEquals(32.0, b.y, 1e-9) // and below the new bottom bound 38 - 6
        assertEquals(0.0, b.vx, 0.0); assertEquals(0.0, b.vy, 0.0)
        assertEquals(1200.0, b.at, 0.0)
        assertTrue(s.ballSeq() != seq)
        // a second device joining changes B too
        s.ballThrow(20.0, 10.0, 50.0, 0.0)
        s.hello(Hello("b", "n", "ios", 100, 100, 50.0, 50.0))
        assertEquals(0.0, s.ball()!!.vx, 0.0)
    }

    @Test fun imageAtIsTwoSecondsAheadAndKindIsKept() {
        val s = HostState { 5_000_000L }
        s.setImage(640, 480, "http://x/a.gif", ImageInfo.KIND_GIF)
        val img = s.snapshot(9).image!!
        assertEquals(5_002_000L, img.at)
        assertEquals("gif", img.kind)
        val r = HostState.restore(s.toPersistJson())
        assertEquals(img, r.snapshot(9).image)
        s.setImage(1, 1, "http://x/b.jpg")
        assertEquals("still", s.snapshot(9).image!!.kind)
    }

    @Test fun viewAndEffectsPersistButTheBallDoesNot() {
        var now = 77L
        val s = twoPhones { now }
        s.setView(4.0, 0.1, 0.9)
        s.setEffects(EffectsPatch(false, Fx.WIPE, Fx.FIREFLIES, true))
        s.ballThrow(20.0, 20.0, 500.0, 500.0)
        val json = s.toPersistJson()
        assertFalse(JSONObject(json).has("ball"))
        now = 999L
        val r = HostState.restore(json) { now }
        assertEquals(ViewState(4.0, 0.1, 0.9), r.view())
        assertEquals(Effects(false, "wipe", "fireflies", true), r.effects())
        // the ball is on again, but back at the centre, at rest
        assertEquals(Ball(50.0, 30.0, 0.0, 0.0, 999.0), r.ball())
    }

    @Test fun oldPersistedStateLoadsWithDefaults() {
        val s = twoPhones()
        s.setImage(10, 10, "http://x")
        val o = JSONObject(s.toPersistJson())
        o.remove("view"); o.remove("effects")
        o.getJSONObject("image").remove("at"); o.getJSONObject("image").remove("kind")
        val r = HostState.restore(o.toString())
        assertEquals(ViewState(), r.view())
        assertEquals(Effects(), r.effects())
        assertNull(r.ball())
        assertEquals(0L, r.snapshot(1).image!!.at)
        assertEquals("still", r.snapshot(1).image!!.kind)
        assertEquals(1, r.deviceCount())
        // junk in those fields falls back to defaults field by field
        o.put("view", JSONObject("{\"zoom\":\"big\",\"cx\":0.2}"))
        o.put("effects", JSONObject("{\"transition\":\"spin\",\"overlay\":\"rain\"}"))
        val j = HostState.restore(o.toString())
        assertEquals(ViewState(1.0, 0.2, 0.5), j.view())
        assertEquals(Effects(true, "fade", "rain", false), j.effects())
        assertNotNull(j.device("a"))
    }
}
