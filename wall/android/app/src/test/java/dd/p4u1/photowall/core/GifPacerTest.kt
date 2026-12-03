package dd.p4u1.photowall.core

import dd.p4u1.photowall.core.GifPacer.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GifPacerTest {
    private val at = 1_000_000.0
    private fun pacer(vararg delays: Int) = GifPacer(GifTimeline(delays))

    @Test fun firstFrameJoinsTheSharedTimelineWhereverItIs() {
        // a picture that loaded 12.345 s after image.at shows the frame every other device shows
        val p = pacer(100, 100, 100, 100) // Dg = 400
        assertEquals(Step.RenderAndShow(3), p.next(at + 12_345.0, at, 0.0)) // 12345 mod 400 = 345
        assertEquals(3, p.shown)
        assertEquals(0L, p.skipped)
        // before image.at it holds frame 0
        val q = pacer(100, 100)
        assertEquals(Step.RenderAndShow(0), q.next(at - 5_000.0, at, 0.0))
    }

    @Test fun nextFrameIsPreparedAheadAndShownExactlyOnItsBoundary() {
        val p = pacer(100, 50, 200) // starts 0, 100, 150; Dg = 350
        assertEquals(Step.RenderAndShow(0), p.next(at + 1.0, at, 5.0))
        assertEquals(Step.Prepare(1), p.next(at + 2.0, at, 5.0))
        assertEquals(1, p.prepared)
        val w = p.next(at + 10.0, at, 5.0)
        assertEquals(Step.Wait(90.0), w)
        // still frame 0 just before the boundary
        assertEquals(Step.Wait(1.0), p.next(at + 99.0, at, 5.0))
        // on the boundary the prepared frame goes up at once, with no decode in between
        assertEquals(Step.ShowPrepared(1), p.next(at + 100.0, at, 5.0))
        assertEquals(1, p.shown)
        assertEquals(-1, p.prepared)
        assertEquals(Step.Prepare(2), p.next(at + 101.0, at, 5.0))
        assertEquals(Step.ShowPrepared(2), p.next(at + 150.0, at, 5.0))
        // the loop back to frame 0 is prepared ahead too
        assertEquals(Step.Prepare(0), p.next(at + 151.0, at, 5.0))
        assertEquals(Step.Wait(199.0), p.next(at + 151.0, at, 5.0))
        assertEquals(Step.ShowPrepared(0), p.next(at + 350.0, at, 5.0))
        assertEquals(0L, p.skipped)
    }

    @Test fun whenBehindItJumpsToTheFrameThatWillBeCurrentAndCountsSkips() {
        val p = pacer(40, 40, 40, 40, 40, 40, 40, 40, 40, 40) // Dg = 400
        p.next(at, at, 0.0) // shows 0
        p.next(at + 1, at, 0.0) // prepares 1
        // the thread was stalled: at +130 ms frame 3 is due and frame 1 (prepared) is stale
        assertEquals(Step.RenderAndShow(3), p.next(at + 130.0, at, 0.0))
        assertEquals(2L, p.skipped) // frames 1 and 2 were never shown
        assertEquals(-1, p.prepared)
        // with a slow decoder (55 ms per frame) it aims ahead, for the frame current when the decode ends
        p.next(at + 131.0, at, 55.0) // prepares 4
        assertEquals(Step.RenderAndShow(7), p.next(at + 250.0, at, 55.0)) // due is 6; in 55 ms it is 7
        assertEquals(2L + 3L, p.skipped)
        // frame 7 went up early; until the timeline reaches it the pacer does not go back to 6
        assertEquals(Step.Prepare(8), p.next(at + 251.0, at, 55.0))
        assertTrue(p.next(at + 252.0, at, 55.0) is Step.Wait)
        assertEquals(7, p.shown)
        // wrapping around the loop counts forward distance
        assertEquals(Step.RenderAndShow(1), p.next(at + 400.0 + 45.0, at, 0.0))
        assertEquals(5L + 3L, p.skipped) // 8, 9, 0
    }

    @Test fun aPlayerThatKeepsUpNeverSkipsAndIsNeverLate() {
        val delays = intArrayOf(30, 70, 20, 100, 40)
        val t = GifTimeline(delays)
        val p = GifPacer(t)
        var now = at + 7.0
        var shows = 0
        val end = at + 10 * t.totalMs
        while (now < end) {
            when (val s = p.next(now, at, 3.0)) {
                is Step.ShowPrepared, is Step.RenderAndShow -> {
                    shows++
                    assertEquals("frame on screen is the timeline's frame", t.frameAt(now, at), p.shown)
                }
                is Step.Prepare -> now += 3.0 // decoding takes 3 ms
                is Step.Wait -> now += s.ms
            }
        }
        assertEquals(0L, p.skipped)
        assertTrue(shows >= 10 * delays.size - 1)
    }

    @Test fun aChangedStartTimeMovesTheTimeline() {
        // image.at corrected after the player was created: the very next step follows the new timeline
        val p = pacer(100, 100, 100)
        assertEquals(Step.RenderAndShow(0), p.next(at + 10.0, at, 0.0))
        assertEquals(Step.Prepare(1), p.next(at + 11.0, at, 0.0))
        assertEquals(Step.RenderAndShow(2), p.next(at + 12.0, at - 200.0, 0.0))
    }

    @Test fun singleFrameAndEmptyTimelinesJustWait() {
        val one = pacer(80)
        assertEquals(Step.RenderAndShow(0), one.next(at, at, 0.0))
        assertTrue(one.next(at + 1, at, 0.0) is Step.Wait)
        assertTrue(GifPacer(GifTimeline(IntArray(0))).next(at, at, 0.0) is Step.Wait)
        // absurd decode costs do not send the look-ahead off into the distance
        val p = pacer(100, 100, 100, 100)
        assertEquals(Step.RenderAndShow(0), p.next(at, at, Double.NaN))
        val q = pacer(100, 100, 100, 100)
        assertEquals(Step.RenderAndShow(0), q.next(at, at, 1e12)) // capped at 2 s = 5 loops later: frame 0
    }
}
