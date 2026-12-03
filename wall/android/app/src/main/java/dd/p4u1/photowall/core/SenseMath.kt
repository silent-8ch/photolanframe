package dd.p4u1.photowall.core

/** A box normalised 0–1 in the device's interface axes as mounted (PROTOCOL.md, "Camera sensing"). */
data class SenseBox(val x: Double, val y: Double, val w: Double, val h: Double)

/** Fields of view in degrees along the interface `+x` and `+y`. */
data class SenseFov(val hfov: Double, val vfov: Double)

/** One detector face: its box in the upright image (pixels) and head angles in degrees, if any. */
data class SenseDetection(
    val left: Double, val top: Double, val right: Double, val bottom: Double,
    val yaw: Double? = null, val roll: Double? = null
)

/** The pure maths behind a frame's `sense` report: camera image → interface axes. */
object SenseMath {
    /** Used when the camera does not report its sensor size or focal length (sensor orientation, long side first). */
    const val FALLBACK_LONG_FOV = 60.0
    const val FALLBACK_SHORT_FOV = 47.0

    private fun quarterTurned(rotationDegrees: Int) = ((rotationDegrees % 360 + 360) % 360) % 180 == 90

    /**
     * A detector box into interface axes. The box is in the *upright* image (the camera buffer turned
     * clockwise by [rotationDegrees], which is how ML Kit reports it when given that rotation); [bufferW]/[bufferH]
     * are the buffer's own size, so a quarter turn swaps them. With [mirror] (front camera) x is flipped so that
     * a person who steps to the viewer's right moves toward `+x`. Result clamped to 0–1.
     */
    fun box(left: Double, top: Double, right: Double, bottom: Double, bufferW: Int, bufferH: Int, rotationDegrees: Int, mirror: Boolean): SenseBox? {
        if (bufferW <= 0 || bufferH <= 0) return null
        if (!(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())) return null
        val turned = quarterTurned(rotationDegrees)
        val iw = (if (turned) bufferH else bufferW).toDouble()
        val ih = (if (turned) bufferW else bufferH).toDouble()
        val l = clamp01(left / iw)
        val r = clamp01(right / iw)
        val t = clamp01(top / ih)
        val b = clamp01(bottom / ih)
        if (!(r > l && b > t)) return null
        val x = if (mirror) 1.0 - r else l
        return SenseBox(x, t, r - l, b - t)
    }

    /**
     * Field of view of the analysed image along the interface axes. [sensorWmm]/[sensorHmm] is the
     * sensor's active area and [focalMm] the lens focal length; [bufferW]/[bufferH] the analysis buffer
     * (sensor orientation), whose aspect is centre-cropped out of the sensor. A quarter [rotationDegrees]
     * swaps the axes. Missing or nonsense optics fall back to ~60°×47°.
     */
    fun fov(sensorWmm: Double?, sensorHmm: Double?, focalMm: Double?, bufferW: Int, bufferH: Int, rotationDegrees: Int): SenseFov {
        var long = FALLBACK_LONG_FOV
        var short = FALLBACK_SHORT_FOV
        var sw = 0.0
        var sh = 0.0
        val ok = sensorWmm != null && sensorHmm != null && focalMm != null &&
            sensorWmm.isFinite() && sensorHmm.isFinite() && focalMm.isFinite() &&
            sensorWmm > 0 && sensorHmm > 0 && focalMm > 0 && bufferW > 0 && bufferH > 0
        if (ok) {
            val sensorAspect = sensorWmm!! / sensorHmm!!
            val outAspect = bufferW.toDouble() / bufferH
            // the buffer is the largest centred region of the sensor with its aspect
            if (outAspect >= sensorAspect) {
                sw = sensorWmm
                sh = sensorWmm / outAspect
            } else {
                sh = sensorHmm
                sw = sensorHmm * outAspect
            }
        }
        val (bx, by) = if (ok) {
            Pair(angle(sw, focalMm!!), angle(sh, focalMm))
        } else {
            if (bufferW in 1 until bufferH) {
                val t = long; long = short; short = t
            }
            Pair(long, short)
        }
        return if (quarterTurned(rotationDegrees)) SenseFov(by, bx) else SenseFov(bx, by)
    }

    /** An `ok` report from one analysed image: faces in interface axes, largest first, at most [SenseCodec.MAX_FACES]. */
    fun report(faces: List<SenseDetection>, bufferW: Int, bufferH: Int, rotationDegrees: Int, mirror: Boolean, fov: SenseFov): SenseReport {
        val out = faces.mapNotNull { d ->
            box(d.left, d.top, d.right, d.bottom, bufferW, bufferH, rotationDegrees, mirror)?.let { b ->
                SenseCodec.face(b.x, b.y, b.w, b.h, fov.hfov, fov.vfov, d.yaw?.takeIf { it.isFinite() }, d.roll?.takeIf { it.isFinite() })
            }
        }.sortedByDescending { it.w * it.h }.take(SenseCodec.MAX_FACES)
        return SenseReport(SenseCodec.OK, fov.hfov, fov.vfov, out)
    }

    private fun angle(sizeMm: Double, focalMm: Double) = Math.toDegrees(2 * Math.atan(sizeMm / (2 * focalMm)))

    private fun clamp01(v: Double) = v.coerceIn(0.0, 1.0)
}
