package dd.p4u1.photowall.core

import kotlin.math.floor
import kotlin.math.max

/**
 * One straight segment of the bouncing clock (PROTOCOL.md, "Clock (v6)"): the centre of the plate was
 * at ([x], [y]) world mm moving at ([vx], [vy]) mm/s at host time [at] (ms); [n] counts the bounces.
 */
data class ClockSegment(val x: Double, val y: Double, val vx: Double, val vy: Double, val at: Double, val n: Long = 0L)

/** Clock maths shared by the host (motion) and the frames (drawing): pure, no platform types. */
object ClockFace {
    /** Constant speed along each axis, mm/s: 5 mm/s at 30° from horizontal (5 * cos 30°, 5 * sin 30°). */
    const val SPEED_X = 4.330127018922194
    const val SPEED_Y = 2.5
    /** Digit height H, world mm: the clock is the same physical size on every wall. */
    const val DIGIT_H = 5.0
    const val PLATE_ALPHA = 0.45
    /** A time has at most four digits (seven rects each) and a colon (two). */
    const val MAX_RECTS = 4 * 7 + 2

    /** The sizes of "Size and layout", all in world mm. */
    data class Size(val h: Double, val wd: Double, val t: Double, val g: Double, val p: Double, val pw: Double, val ph: Double) {
        /** Half the plate: how far the centre stays from an edge it bounces off. */
        val hx: Double get() = pw / 2.0
        val hy: Double get() = ph / 2.0
    }

    /** The clock's fixed sizes: H 5, Wd 2.5, t 0.6, g 1, p 0.75, plate 16.1 x 6.5. */
    val SIZE: Size = run {
        val h = DIGIT_H
        val wd = 0.5 * h
        val t = 0.12 * h
        val g = 0.2 * h
        val p = 0.15 * h
        Size(h, wd, t, g, p, 4 * wd + t + 4 * g + 2 * p, h + 2 * p)
    }

    /** The time shown at wall time [w] (ms) as `h12 * 100 + minute`, e.g. 941 or 1205. */
    fun hhmm(w: Double, tzOffsetMin: Int): Int {
        val m = floor((w + tzOffsetMin * 60000.0) / 60000.0).toLong()
        val minute = Math.floorMod(m, 60L).toInt()
        val h24 = Math.floorMod(Math.floorDiv(m, 60L), 24L).toInt()
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        return h12 * 100 + minute
    }

    /** `9:41`, `12:05`: no leading zero on the hour, two digits of minutes. */
    fun text(hhmm: Int): String {
        val minute = hhmm % 100
        return "${hhmm / 100}:${if (minute < 10) "0" else ""}$minute"
    }

    fun text(w: Double, tzOffsetMin: Int): String = text(hhmm(w, tzOffsetMin))

    /** The lit segments of each digit, in the table's order a–g. */
    private val SEGMENTS = arrayOf("abcdef", "bc", "abdeg", "abcdg", "bcfg", "acdfg", "acdefg", "abc", "abcdefg", "abcdfg")

    /** The segment letters of [digit] (0–9). */
    fun segments(digit: Int): String = SEGMENTS[digit]

    /** Segment [seg] (`a`–`g`) of a digit cell whose top-left is the origin. */
    fun segmentRect(seg: Char, s: Size): RectD = when (seg) {
        'a' -> RectD(0.0, 0.0, s.wd, s.t)
        'b' -> RectD(s.wd - s.t, 0.0, s.t, s.h / 2)
        'c' -> RectD(s.wd - s.t, s.h / 2, s.t, s.h / 2)
        'd' -> RectD(0.0, s.h - s.t, s.wd, s.t)
        'e' -> RectD(0.0, s.h / 2, s.t, s.h / 2)
        'f' -> RectD(0.0, 0.0, s.t, s.h / 2)
        else -> RectD(0.0, s.h / 2 - s.t / 2, s.wd, s.t)
    }

    /** The rects of [digit] relative to its cell's top-left. */
    fun digitRects(digit: Int, s: Size): List<RectD> = segments(digit).map { segmentRect(it, s) }

    /**
     * Writes the glyph rects of the time [hhmm] for a plate centred on ([cx], [cy]) into [out] as
     * left, top, width, height (world mm) and returns how many there are (at most [MAX_RECTS]).
     */
    fun rects(hhmm: Int, cx: Double, cy: Double, s: Size, out: DoubleArray): Int {
        val hour = hhmm / 100
        val minute = hhmm % 100
        val digits = if (hour >= 10) 4 else 3
        var x = cx - (digits * s.wd + s.t + digits * s.g) / 2.0
        val y = cy - s.h / 2.0
        var n = 0
        fun put(l: Double, t: Double, w: Double, h: Double) {
            out[n * 4] = l; out[n * 4 + 1] = t; out[n * 4 + 2] = w; out[n * 4 + 3] = h
            n++
        }
        fun digit(d: Int) {
            for (seg in SEGMENTS[d]) {
                val r = segmentRect(seg, s)
                put(x + r.left, y + r.top, r.width, r.height)
            }
            x += s.wd + s.g
        }
        if (hour >= 10) digit(hour / 10)
        digit(hour % 10)
        put(x, y + 0.3 * s.h - s.t / 2, s.t, s.t)
        put(x, y + 0.7 * s.h - s.t / 2, s.t, s.t)
        x += s.t + s.g
        digit(minute / 10)
        digit(minute % 10)
        return n
    }

    /** The glyph rects of [hhmm] as a list (see [rects]). */
    fun glyphRects(hhmm: Int, cx: Double, cy: Double, s: Size): List<RectD> {
        val buf = DoubleArray(MAX_RECTS * 4)
        val n = rects(hhmm, cx, cy, s, buf)
        return List(n) { RectD(buf[it * 4], buf[it * 4 + 1], buf[it * 4 + 2], buf[it * 4 + 3]) }
    }

    /** τ = max(0, (W − at) / 1000). */
    fun tau(c: ClockSegment, wallMs: Double): Double = max(0.0, (wallMs - c.at) / 1000.0)

    /** The plate's centre at wall time [wallMs]: linear, no drag. */
    fun centreX(c: ClockSegment, wallMs: Double): Double = c.x + c.vx * tau(c, wallMs)
    fun centreY(c: ClockSegment, wallMs: Double): Double = c.y + c.vy * tau(c, wallMs)

    /** The plate rect for a centre. */
    fun plate(cx: Double, cy: Double, s: Size): RectD = RectD(cx - s.pw / 2, cy - s.ph / 2, s.pw, s.ph)

    /** 0-based index into the ten device colours: `n mod 10`. */
    fun colorIndex(n: Long): Int = Math.floorMod(n, 10L).toInt()

    /** Opaque ARGB clock colour after [n] bounces. */
    fun color(n: Long): Int = Palette.colorFor(colorIndex(n) + 1)
}
