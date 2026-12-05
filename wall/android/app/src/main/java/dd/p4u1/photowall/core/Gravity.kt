package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject

/** A vector in the wall's frame: x right, y down the wall, z out of the wall into the room. */
data class Vec3(val x: Double, val y: Double, val z: Double)

/** PROTOCOL.md, "Tilt": the pure maths behind `sense.gravity`. */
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

/** PROTOCOL.md, "Tilt": the `sense` message (gravity only) and the wall's down direction. */
object Tilt {
    /** Frames report once a second. */
    const val INTERVAL_MS = 1_000L
    /** Host limit per socket. */
    const val MAX_PER_SECOND = 8
    /** A gravity report older than this no longer counts. */
    const val FRESH_MS = 3_000L

    /** Frame → host. */
    fun encode(gravity: Vec3?): String = JSONObject().put("type", "sense")
        .put("gravity", if (gravity == null) JSONObject.NULL else JSONArray().put(r2(gravity.x)).put(r2(gravity.y)).put(r2(gravity.z)))
        .toString()

    /** The gravity of an incoming `sense`: three finite numbers with a length of 2–20 m/s², else null. */
    fun decodeGravity(o: JSONObject): Vec3? {
        val a = o.optJSONArray("gravity") ?: return null
        if (a.length() != 3) return null
        val v = DoubleArray(3)
        for (i in 0 until 3) {
            val n = (a.opt(i) as? Number)?.toDouble() ?: return null
            if (n.isNaN() || n.isInfinite()) return null
            v[i] = n
        }
        val len = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        return if (len in 2.0..20.0) Vec3(v[0], v[1], v[2]) else null
    }

    /**
     * The wall's down direction from devices' gravity vectors (interface axes = wall axes, and `+z` of
     * a device points toward the viewer, which is the wall's `+z` too): the unit average, or null.
     */
    fun down(gravity: List<Vec3>): Vec3? {
        if (gravity.isEmpty()) return null
        var x = 0.0; var y = 0.0; var z = 0.0
        for (g in gravity) {
            val n = Math.sqrt(g.x * g.x + g.y * g.y + g.z * g.z)
            if (n <= 0.0) continue
            x += g.x / n; y += g.y / n; z += g.z / n
        }
        val n = Math.sqrt(x * x + y * y + z * z)
        if (n < 1e-6) return null
        return Vec3(x / n, y / n, z / n)
    }

    /** Degrees the wall leans back for a [down] direction. */
    fun tiltDeg(down: Vec3): Double = Math.toDegrees(Math.atan2(-down.z, down.y))

    private fun r2(v: Double) = Math.round(v * 100.0) / 100.0
}
