package dd.p4u1.photowall.core

/**
 * What the app must do to draw upright for a `rotation` (PROTOCOL.md, "Rotation").
 * [orientation] is the rotation value (0/90/180/270) whose screen orientation is forced;
 * [contentTurn] is how many degrees the content must additionally be turned inside it, non-zero
 * only when the OS refuses the wanted orientation.
 */
data class OrientationPlan(val orientation: Int, val contentTurn: Int)

object Orientation {
    /**
     * Some phones ignore a request for reverse portrait. There the nearest allowed orientation
     * (upright portrait) is forced and the content is turned 180° to make up the difference.
     */
    fun plan(rotation: Int, upsideDownRefused: Boolean): OrientationPlan {
        val r = if (Rotation.isValid(rotation)) rotation else 0
        return if (r == 180 && upsideDownRefused) OrientationPlan(0, 180) else OrientationPlan(r, 0)
    }

    private fun quarter(displayRotation: Int): Int = ((displayRotation % 4) + 4) % 4

    /**
     * True when the display is taller than wide at `Display.getRotation()` 0, from its current
     * [displayRotation] (0..3) and current size.
     */
    fun naturalPortrait(displayRotation: Int, widthPx: Int, heightPx: Int): Boolean =
        if (quarter(displayRotation) % 2 == 1) widthPx > heightPx else widthPx < heightPx

    /**
     * True when reverse portrait was asked for ([rotation] 180) and, after the display has had time
     * to turn, it is still not upside down. Only decided for displays whose natural orientation is
     * portrait: on the others the upside-down `Display.getRotation()` value is not known.
     */
    fun refusesUpsideDown(rotation: Int, displayRotation: Int, widthPx: Int, heightPx: Int): Boolean =
        rotation == 180 && naturalPortrait(displayRotation, widthPx, heightPx) && quarter(displayRotation) != 2

    /** The `Display.getRotation()` value (0..3) the content is effectively drawn at, content turn included. */
    fun effectiveRotation(displayRotation: Int, contentTurn: Int): Int =
        quarter(displayRotation + (((contentTurn % 360) + 360) % 360) / 90)
}
