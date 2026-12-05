package dd.p4u1.photowall.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * "Motion (v3)" of PROTOCOL.md: the picture is shrunk to fit the wall, and with effects.drift on it
 * travels over the wall on a fresh path per picture, with a rotation sway. With drift off it stands still.
 *
 * A placement is four numbers: the picture point (cx, cy as fractions) that sits at B's centre,
 * the scale s in mm per image pixel, and the rotation θ in radians (clockwise) about B's centre.
 */
object Motion {
    const val CX = 0
    const val CY = 1
    const val SCALE = 2
    const val THETA = 3
    const val MOVE_SECONDS = 15.0

    /** Seconds since the picture's start: τ = max(0, (W - image.at) / 1000). */
    fun tau(wallMs: Double, at: Long): Double = max(0.0, (wallMs - at) / 1000.0)

    /** Drift never zooms (PROTOCOL.md, "Ken Burns path"): every pose is at 1×, so it only pans and sways. */
    @Suppress("UNUSED_PARAMETER")
    private fun zk(r: Int, k: Long): Double = 1.0
    private fun cxk(r: Int, k: Long): Double = Hash.hash(r, (3 * k + 1).toInt())
    private fun cyk(r: Int, k: Long): Double = Hash.hash(r, (3 * k + 2).toInt())

    /** Current pose of picture [rev] at [tauSec]: writes zp, cxp, cyp into [out]. */
    fun pose(rev: Long, tauSec: Double, out: DoubleArray) {
        val r = rev.toInt() // the hash works in uint32; the pose index wraps the same way
        val u = tauSec / MOVE_SECONDS
        val kf = floor(u)
        val k = kf.toLong()
        val p = u - kf
        val e = p * p * (3 - 2 * p)
        out[0] = lerp(zk(r, k), zk(r, k + 1), e)
        out[1] = lerp(cxk(r, k), cxk(r, k + 1), e)
        out[2] = lerp(cyk(r, k), cyk(r, k + 1), e)
    }

    private fun lerp(a: Double, b: Double, e: Double): Double = a + (b - a) * e

    /** Sway angle in radians at wall time T seconds. */
    fun theta(t: Double): Double =
        Math.toRadians(3.0 * sin(2.0 * PI * t / 29.0) + 1.5 * sin(2.0 * PI * t / 47.0 + 0.7))

    /** The largest sway angle, radians: the picture is sized so that it fits B even at this tilt. */
    val MAX_THETA: Double = Math.toRadians(4.5)

    /**
     * mm per image pixel: the whole picture fits inside B (at any sway angle when [drift] is on), times
     * the view's zoom.
     */
    fun scale(b: RectD, iw: Int, ih: Int, zoom: Double, drift: Boolean): Double {
        val s0 = if (drift) {
            val cm = cos(MAX_THETA)
            val nm = sin(MAX_THETA)
            min(b.width / (iw * cm + ih * nm), b.height / (iw * nm + ih * cm))
        } else {
            min(b.width / iw, b.height / ih)
        }
        return s0 * Limits.clamp(zoom, Fx.ZOOM_MIN, Fx.ZOOM_MAX)
    }

    /** How far the centre of a [pw] × [ph] mm picture tilted by [theta] may travel from B's centre: written to [out] as Rx, Ry. */
    private fun travel(b: RectD, pw: Double, ph: Double, theta: Double, out: DoubleArray) {
        val c = cos(abs(theta))
        val n = sin(abs(theta))
        out[0] = abs(b.width / 2.0 - (pw * c + ph * n) / 2.0)
        out[1] = abs(b.height / 2.0 - (pw * n + ph * c) / 2.0)
    }

    /**
     * Writes the placement of a picture into [out] (CX, CY, SCALE, THETA). [scratch] needs 3 slots.
     * [rev]/[at] are that picture's own `image.rev`/`image.at`. The picture is shrunk to fit B and it is
     * the picture that moves over the wall (PROTOCOL.md, "Placement").
     */
    fun place(
        b: RectD, iw: Int, ih: Int, zoom: Double, vcx: Double, vcy: Double,
        drift: Boolean, rev: Long, at: Long, wallMs: Double, out: DoubleArray, scratch: DoubleArray
    ) {
        var th = 0.0
        var cxp = 0.5
        var cyp = 0.5
        if (drift) {
            pose(rev, tau(wallMs, at), scratch)
            cxp = scratch[1]
            cyp = scratch[2]
            th = theta(wallMs / 1000.0)
        }
        val s = scale(b, iw, ih, zoom, drift)
        val pw = iw * s
        val ph = ih * s
        travel(b, pw, ph, th, scratch)
        // the picture's centre, relative to B's centre, in world mm
        val dx = (1.0 - 2.0 * Limits.clamp(cxp + (vcx - 0.5), 0.0, 1.0)) * scratch[0]
        val dy = (1.0 - 2.0 * Limits.clamp(cyp + (vcy - 0.5), 0.0, 1.0)) * scratch[1]
        // the same offset along the picture's own axes
        val lx = dx * cos(th) + dy * sin(th)
        val ly = -dx * sin(th) + dy * cos(th)
        out[CX] = 0.5 - lx / pw
        out[CY] = 0.5 - ly / ph
        out[SCALE] = s
        out[THETA] = th
    }

    /** The picture point (fractions) shown at world point (wx, wy) under [placement]; written to [out] as [u, v]. */
    fun pictureFraction(b: RectD, iw: Int, ih: Int, placement: DoubleArray, wx: Double, wy: Double, out: DoubleArray) {
        val th = placement[THETA]
        val dx = wx - b.centerX
        val dy = wy - b.centerY
        // undo the clockwise rotation about B's centre
        val lx = dx * cos(th) + dy * sin(th)
        val ly = -dx * sin(th) + dy * cos(th)
        out[0] = placement[CX] + lx / (iw * placement[SCALE])
        out[1] = placement[CY] + ly / (ih * placement[SCALE])
    }

    /** World position of picture point (u, v) under [placement]; written to [out] as [x, y]. */
    fun worldPoint(b: RectD, iw: Int, ih: Int, placement: DoubleArray, u: Double, v: Double, out: DoubleArray) {
        val th = placement[THETA]
        val lx = (u - placement[CX]) * iw * placement[SCALE]
        val ly = (v - placement[CY]) * ih * placement[SCALE]
        out[0] = b.centerX + lx * cos(th) - ly * sin(th)
        out[1] = b.centerY + lx * sin(th) + ly * cos(th)
    }

    /**
     * The view for a pinch: zoom = [startZoom] × [scale], and the picture point ([u], [v]) that was under
     * the gesture centroid at the start is put under its current world position ([wx], [wy]), using the
     * displayed placement (pose and θ included). An axis the picture cannot travel along keeps 0.5.
     */
    fun pinchView(
        b: RectD, iw: Int, ih: Int, startZoom: Double, scale: Double, u: Double, v: Double, wx: Double, wy: Double,
        drift: Boolean, rev: Long, at: Long, wallMs: Double
    ): ViewState {
        val zoom = Limits.clamp(startZoom * scale, Fx.ZOOM_MIN, Fx.ZOOM_MAX)
        val t = DoubleArray(3)
        var th = 0.0
        var cxp = 0.5
        var cyp = 0.5
        if (drift) {
            pose(rev, tau(wallMs, at), t)
            cxp = t[1]
            cyp = t[2]
            th = theta(wallMs / 1000.0)
        }
        val s = scale(b, iw, ih, zoom, drift)
        val pw = iw * s
        val ph = ih * s
        travel(b, pw, ph, th, t)
        // where the picture's centre must be for (u, v) to sit at (wx, wy)
        val lx = (u - 0.5) * pw
        val ly = (v - 0.5) * ph
        val dx = wx - b.centerX - (lx * cos(th) - ly * sin(th))
        val dy = wy - b.centerY - (lx * sin(th) + ly * cos(th))
        val cx = if (t[0] > TRAVEL_EPS) (1.0 - dx / t[0]) / 2.0 - cxp + 0.5 else 0.5
        val cy = if (t[1] > TRAVEL_EPS) (1.0 - dy / t[1]) / 2.0 - cyp + 0.5 else 0.5
        return ViewState(zoom, Limits.clamp(cx, 0.0, 1.0), Limits.clamp(cy, 0.0, 1.0))
    }

    private const val TRAVEL_EPS = 1e-9
}
