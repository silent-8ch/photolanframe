package dd.p4u1.photowall.core

/**
 * Pure frame-placement maths for playing chime notes so they leave the speaker at their wall time
 * (PROTOCOL.md, "Chimes (v5)", "Playing in sync"). Times are monotonic nanoseconds (the clock of
 * `System.nanoTime` and `AudioTimestamp.nanoTime`); frames count from the start of the stream.
 */
object ChimeSync {
    /** Latency assumed when nothing better is known. */
    const val DEFAULT_LATENCY_NS = 100_000_000L
    /** HAL buffers assumed between the mixer and the speaker in the estimate. */
    const val ESTIMATE_BUFFERS = 2

    /** What to do with a note when the next block to write starts at a frame. */
    sealed class Placement {
        /** Starts after this block: decide again next time (the timing estimate may improve). */
        object Later : Placement()
        /** Start at [frame] (within this block; the block start when slightly late). */
        data class StartAt(val frame: Long) : Placement()
        /** More than the allowed lateness: skip it. */
        object Skip : Placement()
    }

    /** Monotonic time (ns) of wall time [wallMs], given that wall time is [wallNowMs] at [nowNanos]. */
    fun wallToNanos(wallMs: Double, wallNowMs: Double, nowNanos: Long): Long =
        nowNanos + Math.round((wallMs - wallNowMs) * 1_000_000.0)

    /** The frame presented at [targetNanos], given that frame [tsFrame] was presented at [tsNanos]. */
    fun frameAt(targetNanos: Long, tsFrame: Long, tsNanos: Long, sampleRate: Int): Long =
        tsFrame + ((targetNanos - tsNanos) * sampleRate).floorDiv(1_000_000_000L)

    /**
     * Without a timestamp: the frame presented at [targetNanos], assuming playback head [headFrame]
     * (the frame being handed to the mixer at [nowNanos]) leaves the speaker [latencyNanos] later.
     */
    fun estimatedFrameAt(targetNanos: Long, nowNanos: Long, headFrame: Long, latencyNanos: Long, sampleRate: Int): Long =
        frameAt(targetNanos, headFrame, nowNanos + latencyNanos, sampleRate)

    /**
     * Output latency estimate (ns) from `AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER` and
     * `PROPERTY_OUTPUT_SAMPLE_RATE` (strings, possibly null): [ESTIMATE_BUFFERS] buffers, or
     * [DEFAULT_LATENCY_NS] when either is missing or invalid.
     */
    fun fallbackLatencyNanos(framesPerBuffer: String?, outputSampleRate: String?): Long {
        val frames = framesPerBuffer?.trim()?.toIntOrNull() ?: return DEFAULT_LATENCY_NS
        val rate = outputSampleRate?.trim()?.toIntOrNull() ?: return DEFAULT_LATENCY_NS
        if (frames <= 0 || rate <= 0) return DEFAULT_LATENCY_NS
        return ESTIMATE_BUFFERS * frames * 1_000_000_000L / rate
    }

    /**
     * Where a note whose first sample belongs at [targetFrame] goes, when the next block to write is
     * [blockStart] until [blockStart] + [blockFrames]. Notes up to [maxLateFrames] late start at the
     * block start; later ones are skipped.
     */
    fun place(targetFrame: Long, blockStart: Long, blockFrames: Int, maxLateFrames: Long): Placement = when {
        targetFrame >= blockStart + blockFrames -> Placement.Later
        targetFrame >= blockStart -> Placement.StartAt(targetFrame)
        blockStart - targetFrame <= maxLateFrames -> Placement.StartAt(blockStart)
        else -> Placement.Skip
    }

    /** [ms] as frames at [sampleRate]. */
    fun msToFrames(ms: Double, sampleRate: Int): Long = Math.round(ms * sampleRate / 1000.0)
}
