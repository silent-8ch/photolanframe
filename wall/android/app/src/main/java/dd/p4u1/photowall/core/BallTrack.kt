package dd.p4u1.photowall.core

import kotlin.math.exp
import kotlin.math.ln

/**
 * The ball only ever travels over screens (PROTOCOL.md, "Ball"): reaching a screen edge that has
 * another screen beyond it (across a bezel or gap), it carries on from that screen's facing edge at
 * once; an edge with no screen beyond it is a wall it bounces off.
 */
object BallTrack {
    private const val EPS = 1e-6

    /** What happens next on a segment, [tau] seconds after its start. */
    class Event(val tau: Double, val axisX: Boolean, val teleport: Boolean, val to: RectD?)

    /** The screens the ball may use: those of online devices, or all of them when none is online. */
    fun screens(devices: Collection<Device>): List<RectD> {
        val online = devices.filter { it.online }
        return (online.ifEmpty { devices }).map { Geometry.screenRect(it) }.filter { it.width > 0.0 && it.height > 0.0 }
    }

    private fun inside(r: RectD, x: Double, y: Double, eps: Double = EPS) =
        x >= r.left - eps && x <= r.right + eps && y >= r.top - eps && y <= r.bottom + eps

    /** The screen the ball at (x, y) moving (vx, vy) is on: on a shared edge, the one it moves into. */
    fun current(screens: List<RectD>, x: Double, y: Double, vx: Double, vy: Double): RectD? {
        val on = screens.filter { inside(it, x, y) }
        if (on.size <= 1) return on.firstOrNull()
        val n = Math.hypot(vx, vy)
        if (n > 0.0) {
            val nx = x + vx / n * 1e-3
            val ny = y + vy / n * 1e-3
            on.firstOrNull { inside(it, nx, ny, 0.0) }?.let { return it }
        }
        return on.first()
    }

    /** The screen beyond [s]'s edge in direction [dir] (−1/+1) along x ([axisX]) or y, at the other coordinate [c]. */
    fun neighbour(screens: List<RectD>, s: RectD, axisX: Boolean, dir: Int, c: Double): RectD? {
        var best: RectD? = null
        var bestGap = Double.MAX_VALUE
        for (t in screens) {
            if (t === s || t == s) continue
            val across = if (axisX) c >= t.top - EPS && c <= t.bottom + EPS else c >= t.left - EPS && c <= t.right + EPS
            if (!across) continue
            val gap = when {
                axisX && dir > 0 -> t.left - s.right
                axisX -> s.left - t.right
                dir > 0 -> t.top - s.bottom
                else -> s.top - t.bottom
            }
            if (gap < -EPS) continue // overlapping or behind
            if (gap < bestGap) { bestGap = gap; best = t }
        }
        return best
    }

    /** Seconds until the coordinate starting at [p0] with speed [v0] reaches [target]; 0 if already there or past, null if drag stops it first. */
    fun timeTo(p0: Double, v0: Double, target: Double): Double? {
        if (v0 == 0.0 || v0.isNaN()) return null
        val q = BallPhysics.K * (target - p0) / v0
        if (q <= 0.0) return 0.0
        if (q >= 1.0) return null
        return -ln(1.0 - q) / BallPhysics.K
    }

    private fun travel(tau: Double) = (1.0 - exp(-BallPhysics.K * tau)) / BallPhysics.K

    /** The next event of [ball]'s segment over [screens], or null (no screen, at rest, or drag stops it first). */
    fun next(ball: Ball, screens: List<RectD>): Event? {
        val s = current(screens, ball.x, ball.y, ball.vx, ball.vy) ?: return null
        val r = BallPhysics.RADIUS_MM
        var best: Event? = null
        for (axisX in booleanArrayOf(true, false)) {
            val p0 = if (axisX) ball.x else ball.y
            val v0 = if (axisX) ball.vx else ball.vy
            if (v0 == 0.0) continue
            val dir = if (v0 > 0) 1 else -1
            val lo = if (axisX) s.left else s.top
            val hi = if (axisX) s.right else s.bottom
            val edge = if (dir > 0) hi else lo
            // inset by the radius, but never past the screen's middle
            val mid = (lo + hi) / 2
            val inset = if (dir > 0) maxOf(mid, hi - r) else minOf(mid, lo + r)
            val other = { tau: Double -> (if (axisX) ball.y + ball.vy * travel(tau) else ball.x + ball.vx * travel(tau)) }
            val tEdge = timeTo(p0, v0, edge)
            val t = if (tEdge != null) {
                val beyond = neighbour(screens, s, axisX, dir, other(tEdge))
                if (beyond != null) Event(tEdge, axisX, true, beyond) else timeTo(p0, v0, inset)?.let { Event(it, axisX, false, null) }
            } else {
                val tIn = timeTo(p0, v0, inset)
                if (tIn != null && neighbour(screens, s, axisX, dir, other(tIn)) == null) Event(tIn, axisX, false, null) else null
            }
            if (t != null && (best == null || t.tau < best.tau - 1e-12)) best = t
        }
        return best
    }

    /** The segment that starts at [e]: across to the next screen with the same velocity, or bounced. */
    fun apply(ball: Ball, e: Event): Ball {
        val d = travel(e.tau)
        val k = exp(-BallPhysics.K * e.tau)
        var x = ball.x + ball.vx * d
        var y = ball.y + ball.vy * d
        var vx = ball.vx * k
        var vy = ball.vy * k
        val to = e.to
        if (e.teleport && to != null) {
            if (e.axisX) x = if (vx > 0) to.left else to.right
            else y = if (vy > 0) to.top else to.bottom
        } else if (e.axisX) {
            vx *= BallPhysics.RESTITUTION
        } else {
            vy *= BallPhysics.RESTITUTION
        }
        return Ball(x, y, vx, vy, Math.round(ball.at + e.tau * 1000.0).toDouble())
    }

    /** The closest point to (x, y) where a resting ball fits on a screen (screen inset by the radius). */
    fun nearest(screens: List<RectD>, x: Double, y: Double): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null
        var bestD = Double.MAX_VALUE
        for (s in screens) {
            val b = BallPhysics.bounds(s)
            val cx = BallPhysics.clampX(x, b)
            val cy = BallPhysics.clampY(y, b)
            val d = (cx - x) * (cx - x) + (cy - y) * (cy - y)
            if (d < bestD) { bestD = d; best = cx to cy }
        }
        return best
    }

    /** True when the ball at (x, y) is on a screen (within [tol] mm). */
    fun onScreen(screens: List<RectD>, x: Double, y: Double, tol: Double = 0.01): Boolean = screens.any { inside(it, x, y, tol) }
}
