package dd.p4u1.photowall.core

/**
 * Frame side of PROTOCOL.md, "Camera turn": when the front camera runs and how its preview is laid
 * out on the screen. Pure maths; the Android classes only feed it numbers.
 */
object CameraTurn {
    /** Previews larger than this are never asked for. */
    const val MAX_LONG = 1920
    const val MAX_SHORT = 1080
    /** Sizes whose aspect is this close (natural log of the ratio) to the best match count as equally good. */
    const val ASPECT_SLACK = 0.03

    /**
     * Whether the camera should be open: [cameras] is `cameras` of the latest `state` received on the
     * current connection (false before any arrives), [photoMode] whether that state is in photo mode,
     * [hasRole] whether this device shows the wall at all and [resumed] whether the activity is in
     * the foreground.
     */
    fun shouldRun(cameras: Boolean, photoMode: Boolean, hasRole: Boolean, resumed: Boolean): Boolean =
        cameras && photoMode && hasRole && resumed

    /** Camera permission is asked for only when the camera is to run, is not granted, and was never asked. */
    fun shouldAsk(wanted: Boolean, granted: Boolean, askedBefore: Boolean): Boolean = wanted && !granted && !askedBefore

    private fun quarter(turns: Int): Int = ((turns % 4) + 4) % 4
    private fun degrees(d: Int): Int = ((d % 360) + 360) % 360

    /**
     * The value for the old API's `Camera.setDisplayOrientation`: [sensorOrientation] is
     * `CameraInfo.orientation`, [displayRotation] is `Display.getRotation()` (0..3). A front camera's
     * preview is mirrored by the platform before it is turned, hence the inverse.
     */
    fun legacyOrientation(sensorOrientation: Int, displayRotation: Int, front: Boolean): Int {
        val display = quarter(displayRotation) * 90
        return if (front) degrees(360 - degrees(sensorOrientation + display)) else degrees(sensorOrientation - display)
    }

    /**
     * camera2 hands a `SurfaceTexture` the picture upright for the device's natural orientation; this
     * is how far (degrees clockwise on screen) it must still be turned for [displayRotation] (0..3).
     */
    fun camera2Turn(displayRotation: Int): Int = degrees(360 - quarter(displayRotation) * 90)

    /**
     * The preview size to ask for out of [sizes] (width × height as the camera lists them): at most
     * [MAX_LONG] × [MAX_SHORT], the aspect closest to the view's, and among those the smallest that
     * still covers the view's long side (else the largest). Null when there is none.
     */
    fun pickSize(sizes: List<Pair<Int, Int>>, viewW: Int, viewH: Int): Pair<Int, Int>? {
        val valid = sizes.filter { it.first > 0 && it.second > 0 }
        if (valid.isEmpty()) return null
        fun long(s: Pair<Int, Int>) = maxOf(s.first, s.second)
        fun short(s: Pair<Int, Int>) = minOf(s.first, s.second)
        fun area(s: Pair<Int, Int>) = s.first.toLong() * s.second
        val capped = valid.filter { long(it) <= MAX_LONG && short(it) <= MAX_SHORT }
            .ifEmpty { listOf(valid.minByOrNull { area(it) }!!) }
        val viewLong = maxOf(viewW, viewH, 1)
        val viewShort = maxOf(minOf(viewW, viewH), 1)
        val target = viewLong.toDouble() / viewShort
        fun miss(s: Pair<Int, Int>) = Math.abs(Math.log(long(s).toDouble() / short(s) / target))
        val best = capped.minOf { miss(it) }
        val close = capped.filter { miss(it) <= best + ASPECT_SLACK }.sortedBy { area(it) }
        return close.firstOrNull { long(it) >= viewLong } ?: close.last()
    }

    /**
     * The matrix for `TextureView.setTransform` (nine values in `android.graphics.Matrix` order). The
     * view stretches its texture over its whole [viewW] × [viewH]; the picture in it really is
     * [contentW] × [contentH] and still has to be turned [turn] degrees clockwise (a multiple of 90)
     * to be upright. The result shows it undistorted, upright, centred and filling the view
     * (aspect-fill, cropped), flipped left-right when [mirror].
     */
    fun transform(viewW: Int, viewH: Int, contentW: Int, contentH: Int, turn: Int, mirror: Boolean): FloatArray {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        if (viewW <= 0 || viewH <= 0 || contentW <= 0 || contentH <= 0) return identity
        val q = degrees(turn) / 90
        val cos = intArrayOf(1, 0, -1, 0)[q].toDouble()
        val sin = intArrayOf(0, 1, 0, -1)[q].toDouble()
        val w = viewW.toDouble()
        val h = viewH.toDouble()
        // undo the stretch, turn, then scale up until the view is covered
        val sx = contentW / w
        val sy = contentH / h
        val turnedW = if (q % 2 == 1) contentH else contentW
        val turnedH = if (q % 2 == 1) contentW else contentH
        val s = maxOf(w / turnedW, h / turnedH)
        val m = if (mirror) -1.0 else 1.0
        val a = s * m * cos * sx
        val c = -s * m * sin * sy
        val b = s * sin * sx
        val d = s * cos * sy
        val cx = w / 2
        val cy = h / 2
        return floatArrayOf(
            a.toFloat(), c.toFloat(), (cx - a * cx - c * cy).toFloat(),
            b.toFloat(), d.toFloat(), (cy - b * cx - d * cy).toFloat(),
            0f, 0f, 1f
        )
    }

    /**
     * [transform] for a front camera's preview of [previewW] × [previewH] (as the camera lists it, in
     * sensor orientation). With the old API ([legacy]) the camera has been given [legacyOrientation],
     * so the texture is already upright; with camera2 it is upright for the natural orientation.
     * Either way the platform has already mirrored a front camera, so nothing more is flipped.
     */
    fun previewMatrix(
        legacy: Boolean, sensorOrientation: Int, displayRotation: Int, previewW: Int, previewH: Int, viewW: Int, viewH: Int
    ): FloatArray {
        val sideways = if (legacy) legacyOrientation(sensorOrientation, displayRotation, true) % 180 == 90
        else degrees(sensorOrientation) % 180 == 90
        val cw = if (sideways) previewH else previewW
        val ch = if (sideways) previewW else previewH
        return transform(viewW, viewH, cw, ch, if (legacy) 0 else camera2Turn(displayRotation), mirror = false)
    }
}
