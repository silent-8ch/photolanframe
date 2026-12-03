package dd.p4u1.photowall.core

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/** The shared pseudo-random function of PROTOCOL.md ("Deterministic hash"), in unsigned 32-bit arithmetic. */
object Hash {
    fun hash(i: Int, k: Int): Double {
        // Kotlin Int multiplication wraps mod 2^32 exactly like unsigned arithmetic; ushr is the logical shift.
        var u = i * 374761393 + k * 668265263
        u = (u xor (u ushr 13)) * 1274126177
        u = u xor (u ushr 16)
        return (u.toLong() and 0xFFFFFFFFL) / 4294967296.0
    }
}

/**
 * Estimates the host clock offset from ping/pong round trips: keeps the last 8 samples and uses
 * the offset of the one with the smallest rtt. Thread-safe.
 */
class ClockSync {
    private class Sample(val rtt: Double, val offset: Double)

    private val samples = ArrayDeque<Sample>()
    @Volatile private var current = 0.0

    /** Round-trip time of the sample the offset comes from, ms; -1 before any sample (debug HUD). */
    @Volatile var bestRttMs: Double = -1.0
        private set

    /** Milliseconds to add to the local wall clock to get the host's; 0 before any sample. */
    val offsetMs: Double get() = current

    @Synchronized fun sampleCount(): Int = samples.size

    /**
     * A `pong` arrived. [t] is the echoed ping time (frame monotonic ms), [hostMs] the host's wall
     * clock, [nowMonoMs]/[nowWallMs] the local clocks at arrival. Returns false if unusable.
     */
    @Synchronized
    fun onPong(t: Double?, hostMs: Double?, nowMonoMs: Double, nowWallMs: Double): Boolean {
        if (hostMs == null) {
            // An old host that does not report its clock: no sync, offset 0.
            samples.clear()
            current = 0.0
            bestRttMs = -1.0
            return false
        }
        if (t == null) return false
        val rtt = nowMonoMs - t
        if (rtt.isNaN() || rtt < 0.0 || rtt > MAX_RTT_MS) return false
        samples.addLast(Sample(rtt, hostMs + rtt / 2.0 - nowWallMs))
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
        var best = samples.first()
        for (s in samples) if (s.rtt <= best.rtt) best = s // ties: the most recent
        current = best.offset
        bestRttMs = best.rtt
        return true
    }

    /** New connection: old round trips no longer count, but the last estimate stays until a new sample. */
    @Synchronized
    fun restart() {
        samples.clear()
    }

    fun wallTimeMs(localWallMs: Double): Double = localWallMs + current

    companion object {
        const val MAX_SAMPLES = 8
        const val MAX_RTT_MS = 60_000.0
    }
}

/** Blob geometry of the idle animation, in world millimetres. */
object IdleAnimation {
    const val BLOBS = 6
    const val CENTRE_ALPHA = 0.55

    class Blob(val cx: Double, val cy: Double, val radius: Double)

    /** Blob [i] (0..5) at wall time [wallMs] over world bounds [b]. */
    fun blob(i: Int, wallMs: Double, b: RectD): Blob {
        val t = wallMs / 1000.0
        val p1 = 40.0 + 50.0 * Hash.hash(i, 2)
        val p2 = 40.0 + 50.0 * Hash.hash(i, 3)
        val cx = b.centerX + 0.5 * b.width * sin(2.0 * PI * (t / p1 + Hash.hash(i, 0)))
        val cy = b.centerY + 0.5 * b.height * sin(2.0 * PI * (t / p2 + Hash.hash(i, 1)))
        return Blob(cx, cy, 0.45 * max(b.width, b.height))
    }

    /** Opaque ARGB of blob [i]: the first six palette colours, in order. */
    fun color(i: Int): Int = Palette.colorFor(i + 1)
}
