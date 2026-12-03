package dd.p4u1.photowall.core

/**
 * PROTOCOL.md, "Tilt and calibration" → "Gravity (tilt)": the pure maths behind `sense.gravity`.
 */
object Gravity {
    /** How far back the reported average reaches. */
    const val WINDOW_NS = 500_000_000L
    /** Low-pass time constant for a raw accelerometer (no `TYPE_GRAVITY` sensor). */
    const val LOW_PASS_NS = 200_000_000L

    /**
     * An Android sensor reading ([ax], [ay], [az] in the device's natural axes: `+x` right, `+y` toward
     * the top, `+z` out of the screen; the reaction, pointing up at rest) into interface axes (`+x` right,
     * `+y` down the screen, `+z` toward the viewer; pointing toward the ground). [displayRotation] is
     * `Display.getRotation()` (`Surface.ROTATION_0..270` = 0..3): how far the interface is turned
     * counter-clockwise from the natural orientation. Null for non-finite input.
     */
    fun toInterface(ax: Double, ay: Double, az: Double, displayRotation: Int): Vec3? {
        if (!(ax.isFinite() && ay.isFinite() && az.isFinite())) return null
        // gravity itself, natural axes, y up
        val x = -ax
        val y = -ay
        val z = -az
        // into the interface's axes, still y up
        val (sx, sy) = when (((displayRotation % 4) + 4) % 4) {
            1 -> Pair(-y, x)
            2 -> Pair(-x, -y)
            3 -> Pair(y, -x)
            else -> Pair(x, y)
        }
        return Vec3(sx + 0.0, -sy + 0.0, z + 0.0) // + 0.0 turns −0.0 into 0.0
    }
}

/**
 * The average of the readings in the last [Gravity.WINDOW_NS] before the newest one, in the sensor's own
 * axes. With [lowPass] (a raw accelerometer) each reading is first low-passed to strip shakes. Not thread-safe.
 */
class GravityAverager(private val lowPass: Boolean) {
    private class Sample(val t: Long, val x: Double, val y: Double, val z: Double)
    private val samples = ArrayDeque<Sample>()
    private var fx = 0.0
    private var fy = 0.0
    private var fz = 0.0
    private var lastT = 0L
    private var primed = false

    /** One reading; [tNs] is the sensor event's timestamp. Non-finite readings and time going back are ignored. */
    fun add(tNs: Long, x: Double, y: Double, z: Double) {
        if (!(x.isFinite() && y.isFinite() && z.isFinite())) return
        if (primed && tNs < lastT) return
        if (!lowPass || !primed) {
            fx = x; fy = y; fz = z
        } else {
            val dt = (tNs - lastT).toDouble()
            val a = dt / (Gravity.LOW_PASS_NS + dt)
            fx += a * (x - fx)
            fy += a * (y - fy)
            fz += a * (z - fz)
        }
        primed = true
        lastT = tNs
        samples.addLast(Sample(tNs, fx, fy, fz))
        while (samples.isNotEmpty() && samples.first().t < tNs - Gravity.WINDOW_NS) samples.removeFirst()
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
    }

    /** The current average, or null before any reading. */
    fun average(): Vec3? {
        if (samples.isEmpty()) return null
        var x = 0.0
        var y = 0.0
        var z = 0.0
        for (s in samples) {
            x += s.x; y += s.y; z += s.z
        }
        val n = samples.size.toDouble()
        return Vec3(x / n, y / n, z / n)
    }

    fun clear() {
        samples.clear()
        primed = false
        lastT = 0L
    }

    private companion object {
        /** Bounds memory should a sensor report far faster than asked. */
        const val MAX_SAMPLES = 512
    }
}
