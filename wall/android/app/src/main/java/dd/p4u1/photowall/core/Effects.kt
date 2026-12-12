package dd.p4u1.photowall.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** The wall view: zoom 1–8 and the picture point (0–1) shown at the centre of the wall. */
data class ViewState(val zoom: Double = 1.0, val cx: Double = 0.5, val cy: Double = 0.5) {
    fun clamped(): ViewState = ViewState(
        Limits.clamp(zoom, Fx.ZOOM_MIN, Fx.ZOOM_MAX), Limits.clamp(cx, 0.0, 1.0), Limits.clamp(cy, 0.0, 1.0)
    )
}

data class Effects(
    val drift: Boolean = true,
    val transition: String = Fx.FADE,
    val overlay: String = Fx.NONE,
    val ball: Boolean = false,
    /** The 3D window (desktop host only). */
    val window: Boolean = false,
    /** The bouncing clock (v6). */
    val clock: Boolean = false
)

/** A `setEffects` message: only the valid fields it carried. */
data class EffectsPatch(
    val drift: Boolean? = null,
    val transition: String? = null,
    val overlay: String? = null,
    val ball: Boolean? = null,
    val window: Boolean? = null,
    val clock: Boolean? = null
) {
    fun applyTo(e: Effects): Effects = Effects(
        drift ?: e.drift, transition ?: e.transition, overlay ?: e.overlay, ball ?: e.ball,
        window ?: e.window, clock ?: e.clock
    )
}

/** One ballistic segment of the ball: position/velocity at host time [at] (ms). */
data class Ball(val x: Double, val y: Double, val vx: Double, val vy: Double, val at: Double)

object Fx {
    const val FADE = "fade"
    const val WIPE = "wipe"
    const val NONE = "none"
    const val SNOW = "snow"
    const val RAIN = "rain"
    const val FIREFLIES = "fireflies"
    const val SWEEP = "sweep"
    const val WIPE_LEFT = "wipe-left"
    const val WIPE_DOWN = "wipe-down"
    const val WIPE_UP = "wipe-up"
    const val SLIDE = "slide"
    const val ZOOM = "zoom"
    const val CIRCLE = "circle"
    const val RANDOM = "random"
    val TRANSITIONS = listOf(FADE, WIPE, WIPE_LEFT, WIPE_DOWN, WIPE_UP, SLIDE, ZOOM, CIRCLE, RANDOM, NONE)
    /** What `random` picks from: every transition that shows a change. */
    val RANDOM_POOL = listOf(FADE, WIPE, WIPE_LEFT, WIPE_DOWN, WIPE_UP, SLIDE, ZOOM, CIRCLE)
    val OVERLAYS = listOf(NONE, SNOW, RAIN, FIREFLIES, SWEEP)
    const val ZOOM_MIN = 1.0
    const val ZOOM_MAX = 8.0
    const val IMAGE_LEAD_MS = 2000L
    const val TRANSITION_MS = 1500.0
    const val VIEW_EASE_S = 0.12

    fun frac(v: Double): Double = v - floor(v)
}

/** "View, drift and picture placement" of PROTOCOL.md. Allocation-free variants write into arrays. */
object Placement {
    const val LEFT = 0
    const val TOP = 1
    const val SCALE = 2

    fun driftZoom(t: Double): Double = 1.10 + 0.08 * sin(2.0 * PI * t / 97.0)
    fun driftX(t: Double): Double = 0.06 * sin(2.0 * PI * t / 131.0)
    fun driftY(t: Double): Double = 0.06 * sin(2.0 * PI * t / 173.0 + 1.3)

    /** Effective zoom z after drift, clamped 1–8. */
    fun effectiveZoom(zoom: Double, drift: Boolean, t: Double): Double =
        Limits.clamp(zoom * (if (drift) driftZoom(t) else 1.0), Fx.ZOOM_MIN, Fx.ZOOM_MAX)

    private fun clampCentre(v: Double, half: Double): Double {
        // half can exceed 0.5 by one ulp from rounding; the picture then exactly covers that axis.
        if (half >= 0.5) return 0.5
        return Limits.clamp(v, half, 1.0 - half)
    }

    /** Writes imgLeft, imgTop (world mm) and s (mm per image pixel) into [out]. */
    fun compute(
        b: RectD, iw: Int, ih: Int, zoom: Double, cx: Double, cy: Double, drift: Boolean, t: Double, out: DoubleArray
    ) {
        val z = effectiveZoom(zoom, drift, t)
        val s = max(b.width / iw, b.height / ih) * z
        val halfW = b.width / (2.0 * iw * s)
        val halfH = b.height / (2.0 * ih * s)
        val ecx = clampCentre(cx + (if (drift) driftX(t) else 0.0), halfW)
        val ecy = clampCentre(cy + (if (drift) driftY(t) else 0.0), halfH)
        out[LEFT] = b.centerX - ecx * iw * s
        out[TOP] = b.centerY - ecy * ih * s
        out[SCALE] = s
    }

    /** The picture's rect in world mm. */
    fun imageRectMm(b: RectD, iw: Int, ih: Int, view: ViewState, drift: Boolean, t: Double): RectD {
        val o = DoubleArray(3)
        compute(b, iw, ih, view.zoom, view.cx, view.cy, drift, t, o)
        return RectD(o[LEFT], o[TOP], iw * o[SCALE], ih * o[SCALE])
    }

    /** The picture point (fractions 0–1) currently under world point (wx, wy); written to [out] as [u, v]. */
    fun pictureFraction(
        b: RectD, iw: Int, ih: Int, view: ViewState, drift: Boolean, t: Double, wx: Double, wy: Double, out: DoubleArray
    ) {
        val o = DoubleArray(3)
        compute(b, iw, ih, view.zoom, view.cx, view.cy, drift, t, o)
        out[0] = (wx - o[LEFT]) / (iw * o[SCALE])
        out[1] = (wy - o[TOP]) / (ih * o[SCALE])
    }

    /**
     * The view for a pinch: zoom is [startZoom] × [scale], and the picture point ([u], [v]) that was
     * under the gesture centroid at the start is put under the centroid's current world position.
     */
    fun pinchView(
        b: RectD, iw: Int, ih: Int, startZoom: Double, scale: Double, u: Double, v: Double,
        wx: Double, wy: Double, drift: Boolean, t: Double
    ): ViewState {
        val zoom = Limits.clamp(startZoom * scale, Fx.ZOOM_MIN, Fx.ZOOM_MAX)
        val s = max(b.width / iw, b.height / ih) * effectiveZoom(zoom, drift, t)
        val cx = (b.centerX - wx) / (iw * s) + u - (if (drift) driftX(t) else 0.0)
        val cy = (b.centerY - wy) / (ih * s) + v - (if (drift) driftY(t) else 0.0)
        return ViewState(zoom, Limits.clamp(cx, 0.0, 1.0), Limits.clamp(cy, 0.0, 1.0))
    }

    /** One easing step of a displayed value toward its target: v += (target - v) * (1 - exp(-dt / 0.12 s)). */
    fun ease(current: Double, target: Double, dtSec: Double): Double {
        if (dtSec <= 0.0) return current
        return current + (target - current) * (1.0 - exp(-dtSec / Fx.VIEW_EASE_S))
    }
}

/** Transition timing and the wipe edge. */
object Transition {
    fun progress(wallMs: Double, startMs: Double): Double =
        Limits.clamp((wallMs - startMs) / Fx.TRANSITION_MS, 0.0, 1.0)

    /** Soft-edge width F in mm. */
    fun wipeFeather(b: RectD): Double = 0.15 * b.width

    /** World x of the wipe edge xe for progress p. */
    fun wipeEdge(p: Double, b: RectD): Double {
        val f = wipeFeather(b)
        return b.left - f + p * (b.width + f)
    }

    /** Alpha of the new picture at world x. */
    fun wipeAlpha(x: Double, xe: Double, f: Double): Double {
        if (f <= 0.0) return if (x <= xe) 1.0 else 0.0
        return Limits.clamp((xe - x) / f + 1.0, 0.0, 1.0)
    }

    /** The transition a picture change uses: `random` picks one from the picture's `rev`, so every screen agrees. */
    fun resolve(transition: String, rev: Long): String =
        if (transition != Fx.RANDOM) transition
        else Fx.RANDOM_POOL[(Hash.hash(rev.toInt(), 7919) * Fx.RANDOM_POOL.size).toInt().coerceIn(0, Fx.RANDOM_POOL.size - 1)]

    /** Smooth start and stop for the transitions that move a picture. */
    fun ease(p: Double): Double = p * p * (3.0 - 2.0 * p)

    /**
     * A soft edge sweeping along one axis of length [size] that starts at [start] (world mm):
     * the feather F and the edge position for progress [p], going toward larger coordinates or,
     * with [reverse], toward smaller ones.
     */
    fun sweepFeather(size: Double): Double = 0.15 * size

    fun sweepEdge(p: Double, start: Double, size: Double, reverse: Boolean): Double {
        val f = sweepFeather(size)
        return if (reverse) start + size + f - p * (size + f) else start - f + p * (size + f)
    }

    /** Alpha of the new picture at coordinate [v] for an edge at [edge]. */
    fun sweepAlpha(v: Double, edge: Double, f: Double, reverse: Boolean): Double =
        if (reverse) wipeAlpha(edge, v, f) else wipeAlpha(v, edge, f)

    /** `circle`: the new picture opens from the centre of B. The radius that reaches B's corners. */
    fun circleMax(b: RectD): Double = kotlin.math.hypot(b.width, b.height) / 2.0

    fun circleFeather(b: RectD): Double = 0.15 * circleMax(b)

    /** The radius inside which the new picture is fully shown; its alpha falls to 0 over the feather beyond. */
    fun circleRadius(p: Double, b: RectD): Double {
        val f = circleFeather(b)
        return -f + p * (circleMax(b) + f)
    }

    /** `slide`: how far (mm) both pictures have moved to the left; the new one starts one wall width to the right. */
    fun slideShift(p: Double, b: RectD): Double = ease(p) * b.width

    /** `zoom`: the old picture grows as it is faded out, the new one settles from slightly large. */
    fun zoomOld(p: Double): Double = 1.0 + 0.35 * ease(p)

    fun zoomNew(p: Double): Double = 1.0 + 0.15 * (1.0 - ease(p))
}

/** Up to eight live ripples, allocation-free after construction. Not thread-safe. */
class RippleSet {
    private val xs = DoubleArray(MAX)
    private val ys = DoubleArray(MAX)
    private val ats = DoubleArray(MAX)
    var count = 0
        private set

    /** Adds a `ripple` event; ignored if it is already older than its life. Returns true if kept. */
    fun add(x: Double, y: Double, at: Double, wallMs: Double): Boolean {
        if (x.isNaN() || y.isNaN() || at.isNaN()) return false
        if (age(at, wallMs) > LIFE_S) return false
        if (count == MAX) removeAt(0) // drop the oldest
        xs[count] = x; ys[count] = y; ats[count] = at
        count++
        return true
    }

    /** Drops ripples whose life is over. */
    fun prune(wallMs: Double) {
        var i = 0
        while (i < count) {
            if (age(ats[i], wallMs) > LIFE_S) removeAt(i) else i++
        }
    }

    private fun removeAt(i: Int) {
        for (j in i until count - 1) {
            xs[j] = xs[j + 1]; ys[j] = ys[j + 1]; ats[j] = ats[j + 1]
        }
        count--
    }

    fun x(i: Int): Double = xs[i]
    fun y(i: Int): Double = ys[i]
    fun at(i: Int): Double = ats[i]
    fun ageOf(i: Int, wallMs: Double): Double = age(ats[i], wallMs)

    companion object {
        const val MAX = 8
        const val LIFE_S = 2.5
        const val SPEED_MM_S = 120.0
        const val STROKE_MM = 2.0
        const val INNER_GAP_MM = 8.0
        const val OUTER_ALPHA = 0.6
        const val INNER_ALPHA = 0.3

        fun age(at: Double, wallMs: Double): Double = (wallMs - at) / 1000.0
        fun radius(age: Double): Double = SPEED_MM_S * age

        /** (1 - age / L)², and 0 outside the ripple's life (including before it starts). */
        fun fade(age: Double): Double {
            if (age < 0.0 || age > LIFE_S) return 0.0
            val f = 1.0 - age / LIFE_S
            return f * f
        }
    }
}

/** Ball maths shared by host (physics) and frames (position only). */
object BallPhysics {
    const val RADIUS_MM = 6.0
    const val K = 0.6
    const val MAX_SPEED = 1500.0
    const val RESTITUTION = -0.85
    const val MIN_BOUNCE_SPEED = 5.0
    const val COLOR = 0xFFD23F

    class Hit(val tau: Double, val hitX: Boolean, val hitY: Boolean)

    fun tau(ball: Ball, wallMs: Double): Double = max(0.0, (wallMs - ball.at) / 1000.0)

    private fun travel(tau: Double): Double = (1.0 - exp(-K * tau)) / K

    fun posX(ball: Ball, wallMs: Double): Double = ball.x + ball.vx * travel(tau(ball, wallMs))
    fun posY(ball: Ball, wallMs: Double): Double = ball.y + ball.vy * travel(tau(ball, wallMs))
    fun velX(ball: Ball, wallMs: Double): Double = ball.vx * exp(-K * tau(ball, wallMs))
    fun velY(ball: Ball, wallMs: Double): Double = ball.vy * exp(-K * tau(ball, wallMs))
    fun speed(ball: Ball, wallMs: Double): Double = sqrt(ball.vx * ball.vx + ball.vy * ball.vy) * exp(-K * tau(ball, wallMs))

    /** Where the ball's centre may be: B inset by the radius (collapsed to the centre line if B is too small). */
    fun bounds(b: RectD): RectD {
        val w = max(0.0, b.width - 2 * RADIUS_MM)
        val h = max(0.0, b.height - 2 * RADIUS_MM)
        return RectD(b.centerX - w / 2, b.centerY - h / 2, w, h)
    }

    fun clampX(x: Double, bounds: RectD): Double = Limits.clamp(x, bounds.left, bounds.right)
    fun clampY(y: Double, bounds: RectD): Double = Limits.clamp(y, bounds.top, bounds.bottom)

    /** Scales (vx, vy) down so the speed is at most [MAX_SPEED]; returns the factor applied. */
    fun speedFactor(vx: Double, vy: Double): Double {
        val sp = sqrt(vx * vx + vy * vy)
        return if (sp > MAX_SPEED) MAX_SPEED / sp else 1.0
    }

    /** Time (s) until the wall hit on one axis, or null if drag stops the ball first. */
    fun hitTime(p0: Double, v0: Double, lo: Double, hi: Double): Double? {
        if (v0 == 0.0 || v0.isNaN()) return null
        val b = if (v0 > 0) hi else lo
        val q = K * (b - p0) / v0
        if (q >= 1.0) return null
        if (q <= 0.0) return 0.0 // already at (or beyond) the wall it is moving toward
        return -ln(1.0 - q) / K
    }

    /** The earliest wall hit of this segment, or null if there is none. */
    fun nextHit(ball: Ball, bounds: RectD): Hit? {
        val tx = hitTime(ball.x, ball.vx, bounds.left, bounds.right)
        val ty = hitTime(ball.y, ball.vy, bounds.top, bounds.bottom)
        if (tx == null && ty == null) return null
        if (ty == null) return Hit(tx!!, true, false)
        if (tx == null) return Hit(ty, false, true)
        val first = min(tx, ty)
        return Hit(first, tx - first < 1e-9, ty - first < 1e-9)
    }

    /** The segment that starts at the hit: pos(τ), vel(τ) with the hit axis × -0.85, at = hit time (whole ms). */
    fun afterHit(ball: Ball, hit: Hit, bounds: RectD): Ball {
        val d = travel(hit.tau)
        val e = exp(-K * hit.tau)
        var vx = ball.vx * e
        var vy = ball.vy * e
        if (hit.hitX) vx *= RESTITUTION
        if (hit.hitY) vy *= RESTITUTION
        return Ball(
            clampX(ball.x + ball.vx * d, bounds), clampY(ball.y + ball.vy * d, bounds), vx, vy,
            Math.round(ball.at + hit.tau * 1000.0).toDouble()
        )
    }
}

/** Sliding-window limiter: at most [max] events in any [windowMs]. Not thread-safe. */
class RateLimiter(private val max: Int, private val windowMs: Long = 1000L) {
    private val times = LongArray(max)
    private var count = 0
    private var head = 0

    fun tryAcquire(nowMs: Long): Boolean {
        while (count > 0 && nowMs - times[head] >= windowMs) {
            head = (head + 1) % max
            count--
        }
        if (count >= max) return false
        times[(head + count) % max] = nowMs
        count++
        return true
    }
}

/** Particle overlays. Per-particle hash constants are computed once per particle count. */
object Overlays {
    const val SNOW_AREA = 150.0
    const val RAIN_AREA = 120.0
    const val FIREFLY_AREA = 600.0
    const val SNOW_ALPHA = 0.8
    const val RAIN_ALPHA = 0.45
    const val RAIN_WIDTH_MM = 0.4
    const val RAIN_SLANT = 0.2
    const val FIREFLY_COLOR = 0xFFE680
    const val FIREFLY_CORE_MM = 1.2
    const val FIREFLY_GLOW_MM = 5.0
    const val SWEEP_PERIOD_S = 14.0
    const val SWEEP_ALPHA = 0.35

    /** N = clamp(round(B.w * B.h / A), 20, 400). */
    fun count(b: RectD, area: Double): Int {
        val n = Math.round(b.width * b.height / area)
        return if (n < 20) 20 else if (n > 400) 400 else n.toInt()
    }

    // sweep
    fun sweepSpan(b: RectD): Double = b.width + 0.5 * b.height
    fun sweepWidth(b: RectD): Double = 0.25 * sweepSpan(b)
    fun sweepCentre(t: Double, b: RectD): Double {
        val s = sweepSpan(b)
        val wd = 0.25 * s
        return -wd + Fx.frac(t / SWEEP_PERIOD_S) * (s + 2 * wd)
    }

    fun sweepCoord(x: Double, y: Double, b: RectD): Double = (x - b.left) + 0.5 * (y - b.top)
    fun sweepAlpha(x: Double, y: Double, t: Double, b: RectD): Double {
        val wd = sweepWidth(b)
        if (wd <= 0.0) return 0.0
        return SWEEP_ALPHA * max(0.0, 1.0 - abs(sweepCoord(x, y, b) - sweepCentre(t, b)) / (wd / 2))
    }
}

class SnowField(val n: Int) {
    val r = DoubleArray(n) { 0.6 + 1.2 * Hash.hash(it, 0) }
    private val v = DoubleArray(n) { 12 + 18 * Hash.hash(it, 1) }
    private val a = DoubleArray(n) { 4 + 8 * Hash.hash(it, 2) }
    private val q = DoubleArray(n) { 3 + 4 * Hash.hash(it, 3) }
    private val h4 = DoubleArray(n) { Hash.hash(it, 4) }
    private val h5 = DoubleArray(n) { Hash.hash(it, 5) }
    private val h6 = DoubleArray(n) { Hash.hash(it, 6) }

    fun y(i: Int, t: Double, b: RectD): Double {
        val span = b.height + 2 * r[i]
        return b.top - r[i] + Fx.frac(h4[i] + t * v[i] / span) * span
    }

    fun x(i: Int, t: Double, b: RectD): Double =
        b.left + h5[i] * b.width + a[i] * sin(2.0 * PI * (t / q[i] + h6[i]))

    /** Largest horizontal reach beyond its base column (for culling). */
    fun sway(i: Int): Double = a[i]
}

class RainField(val n: Int) {
    val len = DoubleArray(n) { 6 + 6 * Hash.hash(it, 0) }
    private val v = DoubleArray(n) { 250 + 150 * Hash.hash(it, 1) }
    private val h2 = DoubleArray(n) { Hash.hash(it, 2) }
    private val h3 = DoubleArray(n) { Hash.hash(it, 3) }

    fun y(i: Int, t: Double, b: RectD): Double {
        val span = b.height + len[i]
        return b.top + Fx.frac(h2[i] + t * v[i] / span) * span
    }

    fun x(i: Int, b: RectD): Double = b.left + h3[i] * (b.width + Overlays.RAIN_SLANT * len[i])
}

class FireflyField(val n: Int) {
    private val h0 = DoubleArray(n) { Hash.hash(it, 0) }
    private val h1 = DoubleArray(n) { Hash.hash(it, 1) }
    private val px = DoubleArray(n) { 20 + 40 * Hash.hash(it, 2) }
    private val py = DoubleArray(n) { 20 + 40 * Hash.hash(it, 3) }
    private val pa = DoubleArray(n) { 2 + 3 * Hash.hash(it, 4) }
    private val h5 = DoubleArray(n) { Hash.hash(it, 5) }

    fun x(i: Int, t: Double, b: RectD): Double = b.centerX + 0.5 * b.width * sin(2.0 * PI * (t / px[i] + h0[i]))
    fun y(i: Int, t: Double, b: RectD): Double = b.centerY + 0.5 * b.height * sin(2.0 * PI * (t / py[i] + h1[i]))
    fun alpha(i: Int, t: Double): Double = 0.15 + 0.85 * (0.5 + 0.5 * sin(2.0 * PI * (t / pa[i] + h5[i])))
}
