package dd.p4u1.photowall.core

import kotlin.math.abs
import kotlin.math.max

/** The geometry formulas of PROTOCOL.md, verbatim. */
object Geometry {
    fun effectiveWidth(d: Device): Double = d.widthMm * d.scale
    fun effectiveHeight(d: Device): Double = d.heightMm * d.scale

    fun screenRect(d: Device): RectD = RectD(d.x, d.y, effectiveWidth(d), effectiveHeight(d))

    fun outerRect(d: Device): RectD = RectD(
        d.x - d.bezelX, d.y - d.bezelY,
        effectiveWidth(d) + 2 * d.bezelX, effectiveHeight(d) + 2 * d.bezelY
    )

    /** Union of the outer rects of all devices; null when there are none. */
    fun worldBounds(devices: Collection<Device>): RectD? {
        var b: RectD? = null
        for (d in devices) {
            val o = outerRect(d)
            b = b?.union(o) ?: o
        }
        return b
    }

    /** mm per image pixel for the aspect-fill placement. */
    fun imageScale(b: RectD, iw: Int, ih: Int): Double = max(b.width / iw, b.height / ih)

    /** The image's rect in world mm (covers b, centred). */
    fun imageRectMm(b: RectD, iw: Int, ih: Int): RectD {
        val s = imageScale(b, iw, ih)
        return RectD(b.centerX - iw * s / 2.0, b.centerY - ih * s / 2.0, iw * s, ih * s)
    }

    fun pixelsPerMm(d: Device): Double = d.widthPx / effectiveWidth(d)

    /** Where device d draws the image in its own surface pixels. */
    fun deviceImageRect(d: Device, b: RectD, iw: Int, ih: Int): RectD {
        val img = imageRectMm(b, iw, ih)
        val ppm = pixelsPerMm(d)
        return RectD((img.left - d.x) * ppm, (img.top - d.y) * ppm, img.width * ppm, img.height * ppm)
    }
}

object Snapping {
    /**
     * Offset (dx, dy) in mm to add to [outer] so its edges snap to the edges of [others]
     * when within [threshold]. Each axis picks the nearest candidate independently.
     */
    fun snap(outer: RectD, others: List<RectD>, threshold: Double = Limits.SNAP_MM): Pair<Double, Double> {
        var dx = 0.0
        var bestX = Double.MAX_VALUE
        var dy = 0.0
        var bestY = Double.MAX_VALUE
        for (o in others) {
            for (a in doubleArrayOf(outer.left, outer.right)) {
                for (b in doubleArrayOf(o.left, o.right)) {
                    val d = b - a
                    if (abs(d) <= threshold && abs(d) < bestX) {
                        bestX = abs(d); dx = d
                    }
                }
            }
            for (a in doubleArrayOf(outer.top, outer.bottom)) {
                for (b in doubleArrayOf(o.top, o.bottom)) {
                    val d = b - a
                    if (abs(d) <= threshold && abs(d) < bestY) {
                        bestY = abs(d); dy = d
                    }
                }
            }
        }
        return Pair(dx, dy)
    }
}

object PhysicalSize {
    /**
     * Physical length in mm of [px] pixels. Uses the per-axis dpi reported by the display,
     * falling back to the density bucket when the axis dpi is implausible.
     */
    fun mm(px: Int, axisDpi: Float, densityDpi: Int): Double {
        val dpi = effectiveDpi(axisDpi, densityDpi)
        return px / dpi * 25.4
    }

    /**
     * The (x, y) dpi that apply to the surface as currently oriented. Android reports xdpi/ydpi for the
     * panel's natural orientation and does not swap them when the display is rotated a quarter turn, so a
     * device whose two values differ would otherwise report slightly different millimetres after rotating.
     */
    fun orientedDpi(xdpi: Float, ydpi: Float, quarterTurned: Boolean): Pair<Float, Float> =
        if (quarterTurned) Pair(ydpi, xdpi) else Pair(xdpi, ydpi)

    fun effectiveDpi(axisDpi: Float, densityDpi: Int): Double {
        val fallback = if (densityDpi > 0) densityDpi.toDouble() else 160.0
        val a = axisDpi.toDouble()
        if (a.isNaN() || a.isInfinite() || a <= 0.0) return fallback
        if (a > fallback * 2.0 || a < fallback / 2.0) return fallback
        return a
    }
}

object ImageMath {
    const val RELAY_MAX_SIDE = 2048

    /** Largest power-of-two subsample that keeps the longest side >= [maxSide] (1 if already smaller). */
    fun relaySample(longest: Int, maxSide: Int = RELAY_MAX_SIDE): Int {
        var s = 1
        while (longest / (s * 2) >= maxSide) s *= 2
        return s
    }

    /** Final size after downsampling so the longest side is <= [maxSide]; never upscales. */
    fun relaySize(w: Int, h: Int, maxSide: Int = RELAY_MAX_SIDE): Pair<Int, Int> {
        val longest = max(w, h)
        if (longest <= maxSide) return Pair(w, h)
        val f = maxSide.toDouble() / longest
        return Pair(max(1, Math.round(w * f).toInt()), max(1, Math.round(h * f).toInt()))
    }

    /**
     * Largest power-of-two subsample for decoding an image [imageWidth] px wide that will be drawn
     * [drawnWidth] px wide, without dropping below the drawn resolution.
     */
    fun displaySample(imageWidth: Int, drawnWidth: Double): Int {
        if (imageWidth <= 0 || drawnWidth.isNaN() || drawnWidth <= 0.0) return 1
        var s = 1
        while (s < 64 && imageWidth / (s * 2) >= drawnWidth) s *= 2
        return s
    }
}

/** Reconnect delays: 1, 2, 4, 8, 10, 10... seconds. */
class Backoff {
    private var attempt = 0

    fun nextDelayMs(): Long {
        val d = delayForAttempt(attempt)
        if (attempt < 30) attempt++
        return d
    }

    fun reset() {
        attempt = 0
    }

    companion object {
        fun delayForAttempt(attempt: Int): Long {
            if (attempt < 0) return 1000L
            if (attempt >= 4) return 10_000L
            return minOf(10_000L, 1000L shl attempt)
        }
    }
}
