package dd.p4u1.photowall.desktop

import kotlin.math.cos
import kotlin.math.sin

/**
 * How one picture maps onto the output: output pixel (x, y), taken relative to ([bx], [by]) and
 * rotated back by θ, is scaled by ([sx], [sy]) into the source frame around ([u0], [v0]).
 */
class Sampler {
    var src: IntArray = IntArray(0); private set
    var sw = 0; private set
    var c = 1.0; private set
    var s = 0.0; private set
    var sx = 1.0; private set
    var sy = 1.0; private set
    var bx = 0.0; private set
    var by = 0.0; private set
    var u0 = 0.0; private set
    var v0 = 0.0; private set
    var maxU = 0L; private set
    var maxV = 0L; private set
    var dudx = 0L; private set
    var dvdx = 0L; private set

    fun set(f: Frame, sx: Double, sy: Double, theta: Double, bx: Double, by: Double, u0: Double, v0: Double) {
        src = f.px
        sw = f.w
        c = cos(theta)
        s = sin(theta)
        this.sx = sx; this.sy = sy
        this.bx = bx; this.by = by
        this.u0 = u0; this.v0 = v0
        maxU = ((f.w - 1).toLong() shl 16) - 1
        maxV = ((f.h - 1).toLong() shl 16) - 1
        dudx = (c * sx * 65536).toLong()
        dvdx = (-s * sy * 65536).toLong()
    }

    /** 16.16 fixed-point source position of the first pixel of row [y]. */
    fun rowU(y: Int): Long {
        val dy = y + 0.5 - by
        val dx0 = 0.5 - bx
        return ((u0 + (dx0 * c + dy * s) * sx - 0.5) * 65536).toLong()
    }

    fun rowV(y: Int): Long {
        val dy = y + 0.5 - by
        val dx0 = 0.5 - bx
        return ((v0 + (-dx0 * s + dy * c) * sy - 0.5) * 65536).toLong()
    }
}

/** The renderer's inner loop: bilinear sampling in 16.16 fixed point, with an optional second picture under it. */
object Blit {
    /**
     * Draws [top] into [dst] with [alpha] (0..256), or per-column alpha from [columns]. With [under]
     * set, each pixel is the blend of [under] and [top] in a single pass, sampling each picture only
     * where it shows; without it [top] is blended over what [dst] already holds.
     */
    fun draw(dst: IntArray, width: Int, height: Int, top: Sampler, under: Sampler?, alpha: Int, columns: IntArray?) {
        val tSrc = top.src; val tSw = top.sw; val tMaxU = top.maxU; val tMaxV = top.maxV
        val tDu = top.dudx; val tDv = top.dvdx
        val uSrc = under?.src; val uSw = under?.sw ?: 0; val uMaxU = under?.maxU ?: 0L; val uMaxV = under?.maxV ?: 0L
        val uDu = under?.dudx ?: 0L; val uDv = under?.dvdx ?: 0L
        for (y in 0 until height) {
            var tu = top.rowU(y)
            var tv = top.rowV(y)
            var uu = under?.rowU(y) ?: 0L
            var uv = under?.rowV(y) ?: 0L
            var o = y * width
            for (x in 0 until width) {
                val a = if (columns != null) columns[x] else alpha
                if (uSrc == null) {
                    if (a > 0) {
                        val c = sample(tSrc, tSw, tu, tv, tMaxU, tMaxV)
                        dst[o] = if (a < 256) mix(dst[o], c, a) else c
                    }
                } else {
                    dst[o] = when {
                        a >= 256 -> sample(tSrc, tSw, tu, tv, tMaxU, tMaxV)
                        a <= 0 -> sample(uSrc, uSw, uu, uv, uMaxU, uMaxV)
                        else -> mix(sample(uSrc, uSw, uu, uv, uMaxU, uMaxV), sample(tSrc, tSw, tu, tv, tMaxU, tMaxV), a)
                    }
                    uu += uDu
                    uv += uDv
                }
                o++
                tu += tDu
                tv += tDv
            }
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun sample(src: IntArray, sw: Int, u: Long, v: Long, maxU: Long, maxV: Long): Int {
        if (u < 0 || u > maxU || v < 0 || v > maxV) return 0 // black around the picture
        val ix = (u shr 16).toInt()
        val iy = (v shr 16).toInt()
        val fx = ((u and 0xFFFF) shr 8).toInt()
        val fy = ((v and 0xFFFF) shr 8).toInt()
        val p = iy * sw + ix
        return mix(mix(src[p], src[p + 1], fx), mix(src[p + sw], src[p + sw + 1], fx), fy)
    }

    @Suppress("NOTHING_TO_INLINE")
    inline fun mix(a: Int, b: Int, f: Int): Int {
        val g = 256 - f
        return ((((a and 0xFF00FF) * g + (b and 0xFF00FF) * f) ushr 8) and 0xFF00FF) or
            ((((a and 0x00FF00) * g + (b and 0x00FF00) * f) ushr 8) and 0x00FF00)
    }
}
