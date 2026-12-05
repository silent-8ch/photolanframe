package dd.p4u1.photowall.core

import kotlin.math.abs

/**
 * The host's side of the bouncing clock (PROTOCOL.md, "Clock (v6)", "Motion (host)"). Like the ball
 * (see [BallTrack]) the plate's centre only ever travels over screens: at a screen edge with another
 * screen beyond it, it carries on from that screen's facing edge; any other edge it bounces off, the
 * plate's half size short of it. Motion is linear (no drag) and a bounce exactly reverses one axis.
 */
object ClockTrack {
    private const val EPS = 1e-6
    /** A late event may leave the centre this far past a screen edge and still count as on that screen. */
    private const val SLACK_MM = 0.5
    /** With less room than this between two bounces on an axis the clock does not move along it. */
    const val MIN_TRAVEL_MM = 1.0

    /**
     * What happens next on a segment, [tau] seconds after its start, on screen [on]: a crossing to
     * [to]'s facing edge, or (with [to] null) a bounce.
     */
    class Event(val tau: Double, val axisX: Boolean, val to: RectD?, val on: RectD) {
        val crossing: Boolean get() = to != null
    }

    /** The screens the clock may use: the same set as the ball. */
    fun screens(devices: Collection<Device>): List<RectD> = BallTrack.screens(devices)

    /** [lo]..[hi] inset by [h] at the end the centre moves toward ([dir] −1/+1), never past the middle. */
    private fun inset(lo: Double, hi: Double, h: Double, dir: Int): Double {
        val mid = (lo + hi) / 2
        return if (dir > 0) maxOf(mid, hi - h) else minOf(mid, lo + h)
    }

    /** The fitting point nearest (x, y): the closest point of any screen inset by ([hx], [hy]); null without screens. */
    fun fit(screens: List<RectD>, x: Double, y: Double, hx: Double, hy: Double): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null
        var bestD = Double.MAX_VALUE
        for (s in screens) {
            val cx = Limits.clamp(x, inset(s.left, s.right, hx, -1), inset(s.left, s.right, hx, 1))
            val cy = Limits.clamp(y, inset(s.top, s.bottom, hy, -1), inset(s.top, s.bottom, hy, 1))
            val d = (cx - x) * (cx - x) + (cy - y) * (cy - y)
            if (d < bestD) { bestD = d; best = cx to cy }
        }
        return best
    }

    /** At rest at the centre of [bounds] (or 0,0): where the clock sits while there is no screen. */
    private fun parked(bounds: RectD?, now: Double, n: Long) =
        ClockSegment(bounds?.centerX ?: 0.0, bounds?.centerY ?: 0.0, 0.0, 0.0, now, n)

    /** Turning on: at the fitting point nearest B's centre, moving (+SPEED_X, +SPEED_Y), no bounces yet. */
    fun start(bounds: RectD?, screens: List<RectD>, hx: Double, hy: Double, now: Double): ClockSegment {
        val p = fit(screens, bounds?.centerX ?: 0.0, bounds?.centerY ?: 0.0, hx, hy) ?: return parked(bounds, now, 0L)
        return ClockSegment(p.first, p.second, ClockFace.SPEED_X, ClockFace.SPEED_Y, now, 0L)
    }

    /**
     * After a layout change: a new segment from where the centre is at [now], moved to the nearest
     * fitting point if that is no longer on a screen. Velocity and bounce count are kept; an axis
     * that was at rest (no screen, or no room) starts moving again in the positive direction.
     */
    fun refit(c: ClockSegment, bounds: RectD?, screens: List<RectD>, hx: Double, hy: Double, now: Double): ClockSegment {
        if (screens.isEmpty()) return parked(bounds, now, c.n)
        var x = ClockFace.centreX(c, now)
        var y = ClockFace.centreY(c, now)
        if (x.isNaN() || y.isNaN()) { x = 0.0; y = 0.0 }
        if (!screens.any { it.contains(x, y) }) {
            // just past an edge (an event that is due but not applied yet) is still on that screen
            val near = fit(screens, x, y, 0.0, 0.0)!!
            val p = if (abs(near.first - x) <= SLACK_MM && abs(near.second - y) <= SLACK_MM) near else fit(screens, x, y, hx, hy)!!
            x = p.first
            y = p.second
        }
        return ClockSegment(
            x, y, if (c.vx == 0.0) ClockFace.SPEED_X else c.vx, if (c.vy == 0.0) ClockFace.SPEED_Y else c.vy, now, c.n
        )
    }

    private fun timeTo(p0: Double, v0: Double, target: Double): Double = maxOf(0.0, (target - p0) / v0)

    /** The event on one axis of [c] while it is on screen [s]; null when it does not move along that axis. */
    private fun axisEvent(c: ClockSegment, s: RectD, screens: List<RectD>, axisX: Boolean, hx: Double, hy: Double): Event? {
        val p0 = if (axisX) c.x else c.y
        val v0 = if (axisX) c.vx else c.vy
        if (v0 == 0.0 || v0.isNaN()) return null
        val dir = if (v0 > 0) 1 else -1
        val lo = if (axisX) s.left else s.top
        val hi = if (axisX) s.right else s.bottom
        val tEdge = timeTo(p0, v0, if (dir > 0) hi else lo)
        val other = if (axisX) c.y + c.vy * tEdge else c.x + c.vx * tEdge
        val beyond = BallTrack.neighbour(screens, s, axisX, dir, other)
        if (beyond != null) return Event(tEdge, axisX, beyond, s)
        return Event(timeTo(p0, v0, inset(lo, hi, if (axisX) hx else hy, dir)), axisX, null, s)
    }

    /** Where a crossing [e] of [c] puts the crossed coordinate: the facing edge of the screen beyond. */
    private fun landing(c: ClockSegment, e: Event, to: RectD): Double =
        if (e.axisX) (if (c.vx > 0) to.left else to.right) else (if (c.vy > 0) to.top else to.bottom)

    /** The next event of [c]'s segment over [screens], or null (not on a screen, or at rest). */
    fun next(c: ClockSegment, screens: List<RectD>, hx: Double, hy: Double): Event? {
        var s = BallTrack.current(screens, c.x, c.y, c.vx, c.vy) ?: return null
        var hops = 0
        while (true) {
            val ex = axisEvent(c, s, screens, true, hx, hy)
            val ey = axisEvent(c, s, screens, false, hx, hy)
            val e = (if (ex != null && (ey == null || ex.tau <= ey.tau + 1e-12)) ex else ey) ?: return null
            // Standing on the edge two touching screens share is not an event: it is already on the far one.
            val to = e.to
            if (to != null && e.tau <= 1e-9 && hops < screens.size &&
                abs(landing(c, e, to) - (if (e.axisX) c.x else c.y)) <= EPS
            ) {
                s = to
                hops++
                continue
            }
            return e
        }
    }

    /**
     * The segment that starts at [e]: across to the next screen with the same velocity, or bounced
     * (that axis negated, one more bounce). A bounce that would be followed by another on the same
     * axis less than [MIN_TRAVEL_MM] away (a screen no wider than the plate, nothing either side)
     * leaves the clock at rest on that axis instead of bouncing on the spot for ever.
     */
    fun apply(c: ClockSegment, e: Event, screens: List<RectD>, hx: Double, hy: Double): ClockSegment {
        var x = c.x + c.vx * e.tau
        var y = c.y + c.vy * e.tau
        val at = Math.round(c.at + e.tau * 1000.0).toDouble()
        val to = e.to
        if (to != null) {
            if (e.axisX) x = landing(c, e, to) else y = landing(c, e, to)
            return ClockSegment(x, y, c.vx, c.vy, at, c.n)
        }
        val out = ClockSegment(x, y, if (e.axisX) -c.vx else c.vx, if (e.axisX) c.vy else -c.vy, at, c.n + 1)
        val again = axisEvent(out, e.on, screens, e.axisX, hx, hy) ?: return out
        val v = if (e.axisX) out.vx else out.vy
        if (again.crossing || again.tau * abs(v) >= MIN_TRAVEL_MM) return out
        return if (e.axisX) out.copy(vx = 0.0) else out.copy(vy = 0.0)
    }

    /** True when (x, y) is on a screen (within [tol] mm). */
    fun onScreen(screens: List<RectD>, x: Double, y: Double, tol: Double = 0.01): Boolean = BallTrack.onScreen(screens, x, y, tol)
}
