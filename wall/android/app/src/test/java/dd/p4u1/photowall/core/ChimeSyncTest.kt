package dd.p4u1.photowall.core

import dd.p4u1.photowall.core.ChimeSync.Placement
import org.junit.Assert.assertEquals
import org.junit.Test

class ChimeSyncTest {
    private val sr = 44_100

    @Test fun wallToNanos() {
        assertEquals(5_000_000_000L + 1_500_000_000L, ChimeSync.wallToNanos(10_500.0, 9_000.0, 5_000_000_000L))
        assertEquals(5_000_000_000L - 200_000_000L, ChimeSync.wallToNanos(8_800.0, 9_000.0, 5_000_000_000L))
        assertEquals(1_250_000L, ChimeSync.wallToNanos(0.25, 0.0, 1_000_000L))
    }

    @Test fun frameAtFromATimestamp() {
        // frame 10 000 is presented at t = 2 s; one second later it is frame 54 100
        assertEquals(54_100L, ChimeSync.frameAt(3_000_000_000L, 10_000L, 2_000_000_000L, sr))
        assertEquals(10_000L, ChimeSync.frameAt(2_000_000_000L, 10_000L, 2_000_000_000L, sr))
        assertEquals(10_441L, ChimeSync.frameAt(2_010_000_000L, 10_000L, 2_000_000_000L, sr))
        // before the timestamp: rounds down, may go below it
        assertEquals(9_559L, ChimeSync.frameAt(1_990_000_000L, 10_000L, 2_000_000_000L, sr))
        assertEquals(9_999L, ChimeSync.frameAt(1_999_999_999L, 10_000L, 2_000_000_000L, sr))
    }

    @Test fun frameAtThroughTheWallOffset() {
        // a note at wall 12 000 ms; wall time is 10 000 ms (local clock + offset) at monotonic 7 s
        val at = ChimeSync.wallToNanos(12_000.0, 10_000.0, 7_000_000_000L)
        // the timestamp says frame 88 200 leaves the speaker at monotonic 6.9 s
        assertEquals(88_200L + (2.1 * sr).toLong(), ChimeSync.frameAt(at, 88_200L, 6_900_000_000L, sr))
    }

    @Test fun estimateSubtractsTheLatency() {
        // head 1000 at now = 1 s, 100 ms latency: the note at 2 s is 0.9 s of frames after the head
        assertEquals(1_000L + 39_690L, ChimeSync.estimatedFrameAt(2_000_000_000L, 1_000_000_000L, 1_000L, 100_000_000L, sr))
        assertEquals(1_000L + 44_100L, ChimeSync.estimatedFrameAt(2_000_000_000L, 1_000_000_000L, 1_000L, 0L, sr))
    }

    @Test fun fallbackLatency() {
        assertEquals(10_000_000L, ChimeSync.fallbackLatencyNanos("240", "48000"))
        assertEquals(2 * 1_000_000_000L * 256 / 44_100, ChimeSync.fallbackLatencyNanos(" 256 ", "44100"))
        assertEquals(ChimeSync.DEFAULT_LATENCY_NS, ChimeSync.fallbackLatencyNanos(null, "48000"))
        assertEquals(ChimeSync.DEFAULT_LATENCY_NS, ChimeSync.fallbackLatencyNanos("240", null))
        assertEquals(ChimeSync.DEFAULT_LATENCY_NS, ChimeSync.fallbackLatencyNanos("x", "48000"))
        assertEquals(ChimeSync.DEFAULT_LATENCY_NS, ChimeSync.fallbackLatencyNanos("0", "48000"))
        assertEquals(ChimeSync.DEFAULT_LATENCY_NS, ChimeSync.fallbackLatencyNanos("240", "-1"))
        assertEquals(100_000_000L, ChimeSync.DEFAULT_LATENCY_NS)
    }

    @Test fun placement() {
        val late = ChimeSync.msToFrames(Chimes.MAX_LATE_MS, sr)
        assertEquals(8_820L, late)
        assertEquals(Placement.Later, ChimeSync.place(10_441L, 10_000L, 441, late))
        assertEquals(Placement.Later, ChimeSync.place(50_000L, 10_000L, 441, late))
        assertEquals(Placement.StartAt(10_440L), ChimeSync.place(10_440L, 10_000L, 441, late))
        assertEquals(Placement.StartAt(10_000L), ChimeSync.place(10_000L, 10_000L, 441, late))
        // slightly late: starts at the block start
        assertEquals(Placement.StartAt(10_000L), ChimeSync.place(9_000L, 10_000L, 441, late))
        assertEquals(Placement.StartAt(10_000L), ChimeSync.place(10_000L - 8_820L, 10_000L, 441, late))
        // more than 200 ms late: skipped
        assertEquals(Placement.Skip, ChimeSync.place(10_000L - 8_821L, 10_000L, 441, late))
    }
}
