package dd.p4u1.photowall.core

import dd.p4u1.photowall.core.GestureMachine.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The photo-mode gesture table, driven with synthetic touch sequences (positions in world mm, times in ms). */
class GestureTest {
    private var ball: DoubleArray? = null
    private fun machine() = GestureMachine { ball }
    private val none = emptyList<Action>()

    @Test fun tapSendsARippleAtThatPoint() {
        val m = machine()
        assertEquals(none, m.down(0, 50.0, 60.0, 1000))
        assertEquals(1800L, m.longPressAt)
        assertEquals(none, m.move(0, 51.0, 60.5, 1050))
        assertEquals(listOf(Action.Ripple(50.0, 60.0)), m.up(0, 51.0, 60.5, 1200))
        assertNull(m.longPressAt)
        assertEquals(none, m.timer(5000))
    }

    @Test fun slowOrMovedTouchesAreNotTaps() {
        var m = machine()
        m.down(0, 50.0, 60.0, 1000)
        assertEquals(none, m.up(0, 50.0, 60.0, 1300)) // exactly 300 ms is too long
        m = machine()
        m.down(0, 50.0, 60.0, 1000)
        m.move(0, 53.5, 60.0, 1100) // moved 3.5 mm
        assertNull(m.longPressAt)
        assertEquals(none, m.up(0, 50.0, 60.0, 1150))
        assertEquals(none, m.timer(1900))
    }

    @Test fun doubleTapResetsTheView() {
        val m = machine()
        m.down(0, 50.0, 60.0, 1000)
        assertEquals(listOf(Action.Ripple(50.0, 60.0)), m.up(0, 50.0, 60.0, 1100))
        m.down(0, 52.0, 61.0, 1300)
        assertEquals(listOf(Action.ResetView), m.up(0, 52.0, 61.0, 1380))
        // a third tap starts over as a single tap
        m.down(0, 52.0, 61.0, 1500)
        assertEquals(listOf(Action.Ripple(52.0, 61.0)), m.up(0, 52.0, 61.0, 1560))
        // taps too far apart in time or space are two single taps
        m.down(0, 52.0, 61.0, 3000)
        assertEquals(listOf(Action.Ripple(52.0, 61.0)), m.up(0, 52.0, 61.0, 3050))
        m.down(0, 90.0, 61.0, 3200)
        assertEquals(listOf(Action.Ripple(90.0, 61.0)), m.up(0, 90.0, 61.0, 3250))
    }

    @Test fun longPressEntersArrangeOnlyIfHeldStill() {
        val m = machine()
        m.down(0, 10.0, 10.0, 0)
        m.move(0, 11.0, 11.0, 400)
        assertEquals(none, m.timer(799))
        assertEquals(800L, m.longPressAt)
        assertEquals(listOf(Action.Arrange), m.timer(800))
        // the rest of that touch does nothing
        assertEquals(none, m.move(0, 60.0, 10.0, 900))
        assertEquals(none, m.up(0, 60.0, 10.0, 950))
        // and the machine is ready again
        m.down(0, 10.0, 10.0, 2000)
        assertEquals(listOf(Action.Ripple(10.0, 10.0)), m.up(0, 10.0, 10.0, 2100))
    }

    @Test fun horizontalSwipeNavigates() {
        var m = machine()
        m.down(0, 100.0, 50.0, 0)
        assertEquals(none, m.move(0, 90.0, 51.0, 100))
        assertEquals(listOf(Action.Nav(1)), m.move(0, 84.0, 52.0, 200)) // 16 mm to the left
        assertEquals(none, m.move(0, 60.0, 52.0, 300)) // only once per swipe
        assertEquals(none, m.up(0, 60.0, 52.0, 350))
        m = machine()
        m.down(0, 100.0, 50.0, 0)
        assertEquals(listOf(Action.Nav(-1)), m.move(0, 115.0, 50.0, 599)) // right, just in time
    }

    @Test fun slowSteepOrShortSwipesDoNothing() {
        var m = machine()
        m.down(0, 100.0, 50.0, 0)
        assertEquals(none, m.move(0, 80.0, 50.0, 601)) // too slow
        assertEquals(none, m.up(0, 80.0, 50.0, 700))
        m = machine()
        m.down(0, 100.0, 50.0, 0)
        assertEquals(none, m.move(0, 80.0, 60.0, 100)) // |dx| = 2|dy| is not enough
        assertEquals(none, m.move(0, 100.0, 90.0, 200)) // vertical
        m = machine()
        m.down(0, 100.0, 50.0, 0)
        assertEquals(none, m.move(0, 86.0, 50.0, 100)) // 14 mm
        assertEquals(none, m.up(0, 86.0, 50.0, 150))
    }

    @Test fun pinchReportsCentroidAndScaleThrottledWithAFinalUpdate() {
        val m = machine()
        m.down(0, 40.0, 50.0, 0)
        assertEquals(listOf(Action.PinchBegin(50.0, 50.0)), m.down(1, 60.0, 50.0, 50))
        assertNull(m.longPressAt)
        assertTrue(m.isPinching)
        // fingers spread to 30 then 40 mm apart (from 20): scale 1.5 then 2; the first update is sent
        assertEquals(listOf(Action.Pinch(45.0, 50.0, 1.5, true, false)), m.move(0, 30.0, 50.0, 60))
        assertEquals(listOf(Action.Pinch(50.0, 50.0, 2.0, false, false)), m.move(1, 70.0, 50.0, 70))
        // the centroid follows the fingers; still throttled 66 ms after the last sent update
        assertEquals(listOf(Action.Pinch(55.0, 55.0, Math.hypot(30.0, 10.0) / 20.0, false, false)), m.move(0, 40.0, 60.0, 126))
        // 67 ms after the last sent one the next goes out (15 per second)
        val sent = m.move(1, 70.0, 50.0, 127)
        assertEquals(1, sent.size)
        assertTrue((sent[0] as Action.Pinch).send)
        // lifting one finger sends the final view; the other finger then does nothing
        val fin = m.up(1, 70.0, 50.0, 300)
        assertEquals(1, fin.size)
        val f = fin[0] as Action.Pinch
        assertTrue(f.final && f.send)
        assertEquals(none, m.move(0, 0.0, 0.0, 400))
        assertEquals(none, m.up(0, 0.0, 0.0, 450))
        // no tap, swipe or long-press came out of it, and the next touch is a fresh gesture
        m.down(0, 5.0, 5.0, 1000)
        assertEquals(listOf(Action.Ripple(5.0, 5.0)), m.up(0, 5.0, 5.0, 1050))
    }

    @Test fun pinchSendsAtMostFifteenUpdatesPerSecond() {
        val m = machine()
        m.down(0, 40.0, 50.0, 0)
        m.down(1, 60.0, 50.0, 0)
        var sent = 0
        for (t in 1L..1000L) {
            for (a in m.move(1, 60.0 + t / 50.0, 50.0, t)) if ((a as Action.Pinch).send) sent++
        }
        assertTrue("sent $sent", sent in 14..15)
    }

    @Test fun dragNearTheBallMovesItAndReleaseThrowsWithTheFingersVelocity() {
        ball = doubleArrayOf(100.0, 100.0)
        val m = machine()
        m.down(0, 108.0, 100.0, 0) // 8 mm from the ball: inside max(12, 2 x 6)
        assertEquals(none, m.move(0, 109.0, 100.0, 10)) // not yet a drag
        assertEquals(listOf(Action.BallMove(112.0, 100.0, true)), m.move(0, 112.0, 100.0, 20))
        assertTrue(m.isDraggingBall)
        assertNull(m.longPressAt)
        assertEquals(listOf(Action.BallMove(113.0, 100.0, false)), m.move(0, 113.0, 100.0, 40)) // throttled
        assertEquals(listOf(Action.BallMove(120.0, 100.0, true)), m.move(0, 120.0, 100.0, 87))
        // a fast flick: 1 mm per ms to the right, slightly down
        var x = 120.0
        var t = 87L
        repeat(20) {
            t += 10; x += 10.0
            m.move(0, x, 100.0 + (t - 87) * 0.1, t)
        }
        val up = m.up(0, x, 100.0 + (t - 87) * 0.1, t)
        assertEquals(1, up.size)
        val th = up[0] as Action.BallThrow
        assertEquals(x, th.x, 1e-9)
        assertEquals(1000.0, th.vx, 1e-6) // mm/s over the last 100 ms
        assertEquals(100.0, th.vy, 1e-6)
        // it took priority over the swipe: 200+ mm to the right produced no nav
    }

    @Test fun ballPriorityOverTapAndSwipeButNotFarFromTheBall() {
        ball = doubleArrayOf(100.0, 100.0)
        var m = machine()
        m.down(0, 100.0, 100.0, 0)
        assertEquals(none, m.up(0, 100.0, 100.0, 80)) // a tap on the ball is not a ripple
        m = machine()
        m.down(0, 105.0, 100.0, 0)
        val acts = m.move(0, 85.0, 100.0, 100) // a "swipe" that starts on the ball drags it
        assertEquals(listOf(Action.BallMove(85.0, 100.0, true)), acts)
        // a finger held still on the ball is still a long-press
        m = machine()
        m.down(0, 100.0, 100.0, 0)
        assertEquals(listOf(Action.Arrange), m.timer(800))
        // 12.5 mm away is an ordinary touch
        m = machine()
        m.down(0, 112.5, 100.0, 0)
        assertEquals(listOf(Action.Ripple(112.5, 100.0)), m.up(0, 112.5, 100.0, 50))
        // and with the ball off, everything is ordinary
        ball = null
        m = machine()
        m.down(0, 100.0, 100.0, 0)
        assertEquals(listOf(Action.Nav(1)), m.move(0, 80.0, 100.0, 100))
    }

    @Test fun releaseWithoutRecentMovementThrowsAtRestAndCancelReleasesTheBall() {
        ball = doubleArrayOf(0.0, 0.0)
        var m = machine()
        m.down(0, 0.0, 0.0, 0)
        m.move(0, 20.0, 0.0, 50)
        // the finger then rests for half a second before lifting
        val up = m.up(0, 20.0, 0.0, 600)
        assertEquals(listOf(Action.BallThrow(20.0, 0.0, 0.0, 0.0)), up)
        m = machine()
        m.down(0, 0.0, 0.0, 0)
        m.move(0, 20.0, 5.0, 50)
        assertEquals(listOf(Action.BallThrow(20.0, 5.0, 0.0, 0.0)), m.cancel())
        // a second finger while dragging drops the ball and starts a pinch
        m = machine()
        m.down(0, 0.0, 0.0, 0)
        m.move(0, 20.0, 0.0, 50)
        val two = m.down(1, 40.0, 0.0, 60)
        assertEquals(listOf(Action.BallThrow(20.0, 0.0, 0.0, 0.0), Action.PinchBegin(30.0, 0.0)), two)
    }
}
