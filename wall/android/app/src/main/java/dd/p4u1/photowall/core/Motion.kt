package dd.p4u1.photowall.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * "Motion (v3)" of PROTOCOL.md: a fresh Ken Burns path per picture plus a rotation sway, used
 * whenever effects.drift is on. With drift off the result is exactly the v2 placement, unrotated.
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

    private fun zk(r: Int, k: Long): Double = 1.15 + 0.85 * Hash.hash(r, (3 * k).toInt())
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

    /** Extra zoom that keeps B covered while rotated by θ. */
    fun coverFactor(theta: Double, b: RectD): Double {
        val a = abs(theta)
        return cos(a) + sin(a) * max(b.width, b.height) / min(b.width, b.height)
    }

    /**
     * Writes the placement of a picture into [out] (CX, CY, SCALE, THETA). [scratch] needs 3 slots.
     * [rev]/[at] are that picture's own `image.rev`/`image.at`.
     */
    fun place(
        b: RectD, iw: Int, ih: Int, zoom: Double, vcx: Double, vcy: Double,
        drift: Boolean, rev: Long, at: Long, wallMs: Double, out: DoubleArray, scratch: DoubleArray
    ) {
        val s0 = max(b.width / iw, b.height / ih)
        if (!drift) {
            // v2 with drift off, no rotation
            val s = s0 * Limits.clamp(zoom, Fx.ZOOM_MIN, Fx.ZOOM_MAX)
            out[CX] = clampCentre(vcx, b.width / (2.0 * iw * s))
            out[CY] = clampCentre(vcy, b.height / (2.0 * ih * s))
            out[SCALE] = s
            out[THETA] = 0.0
            return
        }
        pose(rev, tau(wallMs, at), scratch)
        val th = theta(wallMs / 1000.0)
        val c = cos(abs(th))
        val n = sin(abs(th))
        val f = c + n * max(b.width, b.height) / min(b.width, b.height)
        val s = s0 * Limits.clamp(zoom * scratch[0], Fx.ZOOM_MIN, Fx.ZOOM_MAX) * f
        val halfW = (b.width * c + b.height * n) / (2.0 * iw * s)
        val halfH = (b.width * n + b.height * c) / (2.0 * ih * s)
        out[CX] = clampCentre(scratch[1] + (vcx - 0.5), halfW)
        out[CY] = clampCentre(scratch[2] + (vcy - 0.5), halfH)
        out[SCALE] = s
        out[THETA] = th
    }

    private fun clampCentre(v: Double, half: Double): Double =
        if (half >= 0.5) 0.5 else Limits.clamp(v, half, 1.0 - half)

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
     * displayed placement (pose, θ and cover factor included).
     */
    fun pinchView(
        b: RectD, iw: Int, ih: Int, startZoom: Double, scale: Double, u: Double, v: Double, wx: Double, wy: Double,
        drift: Boolean, rev: Long, at: Long, wallMs: Double
    ): ViewState {
        val zoom = Limits.clamp(startZoom * scale, Fx.ZOOM_MIN, Fx.ZOOM_MAX)
        val s0 = max(b.width / iw, b.height / ih)
        var th = 0.0
        var s = s0 * zoom
        var cxp = 0.5
        var cyp = 0.5
        if (drift) {
            val pose = DoubleArray(3)
            pose(rev, tau(wallMs, at), pose)
            th = theta(wallMs / 1000.0)
            s = s0 * Limits.clamp(zoom * pose[0], Fx.ZOOM_MIN, Fx.ZOOM_MAX) * coverFactor(th, b)
            cxp = pose[1]
            cyp = pose[2]
        }
        val dx = wx - b.centerX
        val dy = wy - b.centerY
        val lx = dx * cos(th) + dy * sin(th)
        val ly = -dx * sin(th) + dy * cos(th)
        val cx = u - lx / (iw * s) - cxp + 0.5
        val cy = v - ly / (ih * s) - cyp + 0.5
        return ViewState(zoom, Limits.clamp(cx, 0.0, 1.0), Limits.clamp(cy, 0.0, 1.0))
    }
}
