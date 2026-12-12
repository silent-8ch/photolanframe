package dd.p4u1.photowall.desktop

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Paints the info pages (PROTOCOL.md, "Info pages (v7, desktop host)", "Drawing"): black pages with
 * white text, every size relative to the page so they read the same on any screen.
 */
object InfoPainter {
    const val LONG_SIDE = 1280
    private const val MIN_SIDE = 16
    private val DIM = Color(0xC8C8C8)
    private val PLATE = Color(0, 0, 0, 170)
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US)

    /** A page for a screen of [bw] × [bh] mm: the same aspect, the longer side 1280 px. */
    fun size(bw: Double, bh: Double): Pair<Int, Int> {
        if (!(bw > 0.0) || !(bh > 0.0) || bw.isInfinite() || bh.isInfinite()) return LONG_SIDE to LONG_SIDE
        return if (bw >= bh) LONG_SIDE to max(MIN_SIDE, Math.round(LONG_SIDE * bh / bw).toInt())
        else max(MIN_SIDE, Math.round(LONG_SIDE * bw / bh).toInt()) to LONG_SIDE
    }

    /** `h:mm` on a 12-hour clock without a leading zero. */
    fun time(t: ZonedDateTime): String {
        val h = t.hour % 12
        return "${if (h == 0) 12 else h}:${t.minute.toString().padStart(2, '0')}"
    }

    fun amPm(t: ZonedDateTime): String = if (t.hour < 12) "AM" else "PM"

    /** `Thursday, December 10`. */
    fun date(t: ZonedDateTime): String = DATE.format(t)

    fun clock(w: Int, h: Int, t: ZonedDateTime): BufferedImage = page(w, h) { g ->
        // the time with a smaller AM/PM beside it, as large as fits the upper two thirds
        val time = time(t)
        val half = amPm(t)
        val ref = 100f
        val big = font(ref, Font.PLAIN)
        val small = font(ref * AMPM, Font.PLAIN)
        val bounds = big.createGlyphVector(g.fontRenderContext, time).visualBounds
        val total = bounds.width + ref * AMPM_GAP + g.getFontMetrics(small).stringWidth(half)
        val k = min(w * 0.84 / total, h * 0.42 / bounds.height).toFloat()
        val left = (w - total * k) / 2.0
        val middle = h * 0.40
        g.color = Color.WHITE
        g.font = font(ref * k, Font.PLAIN)
        val baseline = (middle - bounds.centerY * k).toFloat()
        g.drawString(time, (left - bounds.x * k).toFloat(), baseline)
        g.font = font(ref * AMPM * k, Font.PLAIN)
        g.color = DIM
        g.drawString(half, (left + (bounds.width + ref * AMPM_GAP) * k).toFloat(), baseline)
        text(g, date(t), box(w, h, 0.06, 0.70, 0.94, 0.84), Font.PLAIN, DIM, 1)
    }

    fun weather(w: Int, h: Int, data: Weather): BufferedImage = page(w, h) { g ->
        text(g, data.place.ifEmpty { "Weather" }, box(w, h, 0.05, 0.04, 0.95, 0.13), Font.PLAIN, DIM, 1)
        text(g, degrees(data.temp), box(w, h, 0.05, 0.15, 0.95, 0.46), Font.PLAIN, Color.WHITE, 1)
        text(g, data.conditions, box(w, h, 0.05, 0.47, 0.95, 0.56), Font.PLAIN, Color.WHITE, 1)
        val range = listOfNotNull(data.high?.let { "High ${degrees(it)}" }, data.low?.let { "Low ${degrees(it)}" })
        text(g, range.joinToString("   "), box(w, h, 0.05, 0.58, 0.95, 0.65), Font.PLAIN, DIM, 1)
        // the row of the next days: fewer columns on a narrow screen
        val aspect = w.toDouble() / h
        val columns = min(data.days.size, if (aspect < 0.8) 3 else if (aspect < 1.3) 4 else 5)
        if (columns > 0) {
            val rowLeft = 0.03
            val step = (1.0 - 2 * rowLeft) / columns
            for (i in 0 until columns) {
                val d = data.days[i]
                val x0 = rowLeft + i * step + step * 0.06
                val x1 = rowLeft + (i + 1) * step - step * 0.06
                text(g, d.name, box(w, h, x0, 0.71, x1, 0.77), Font.BOLD, Color.WHITE, 1)
                text(g, d.conditions, box(w, h, x0, 0.78, x1, 0.88), Font.PLAIN, DIM, 2)
                val temps = listOfNotNull(d.high?.let { degrees(it) }, d.low?.let { degrees(it) }).joinToString(" / ")
                text(g, temps, box(w, h, x0, 0.89, x1, 0.95), Font.PLAIN, Color.WHITE, 1)
            }
        }
    }

    /** Where the attribution goes: plates (text plus padding) in page pixels, and their fonts. */
    class Attribution(val logo: Rectangle, val copyright: Rectangle?, val logoFont: Font, val copyFont: Font, val pad: Int)

    const val LOGO = "Google Maps"

    /**
     * "Google Maps" in the bottom-left corner and the copyright line in the bottom-right one; on a
     * page too narrow for both side by side the copyright sits on top of the name instead.
     */
    fun attribution(g: Graphics2D, w: Int, h: Int, copyright: String): Attribution {
        val unit = min(w, h)
        val pad = max(2, Math.round(unit * 0.008f))
        val margin = max(2, Math.round(unit * 0.012f))
        val room = w - 2 * margin - 2 * pad
        fun fitted(text: String, size: Float, style: Int): Font {
            // glyph advances do not scale evenly at small sizes: shrink until it really fits
            var f = font(size, style)
            var s = size
            while (g.getFontMetrics(f).stringWidth(text) > room && s > 2f) {
                s *= 0.92f
                f = font(s, style)
            }
            return f
        }
        val logoFont = fitted(LOGO, max(9f, unit * 0.034f), Font.BOLD)
        val copyFont = fitted(copyright, max(8f, unit * 0.024f), Font.PLAIN)
        fun plate(text: String, f: Font): Pair<Int, Int> {
            val fm = g.getFontMetrics(f)
            return (fm.stringWidth(text) + 2 * pad) to (fm.ascent + fm.descent + 2 * pad)
        }
        val (lw, lh) = plate(LOGO, logoFont)
        val logo = Rectangle(margin, h - margin - lh, lw, lh)
        if (copyright.isEmpty()) return Attribution(logo, null, logoFont, copyFont, pad)
        val (cw, ch) = plate(copyright, copyFont)
        var copy = Rectangle(w - margin - cw, h - margin - ch, cw, ch)
        if (copy.x < logo.x + logo.width + margin) copy = Rectangle(margin, logo.y - margin - ch, cw, ch)
        return Attribution(logo, copy, logoFont, copyFont, pad)
    }

    fun traffic(w: Int, h: Int, map: TrafficMap): BufferedImage = page(w, h) { g ->
        // one map for every screen shape: centred, and cropped to fill this one
        val img = map.image
        val k = max(w.toDouble() / img.width, h.toDouble() / img.height)
        val dw = Math.round(img.width * k).toInt()
        val dh = Math.round(img.height * k).toInt()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, (w - dw) / 2, (h - dh) / 2, dw, dh, null)
        val a = attribution(g, w, h, map.copyright)
        plate(g, LOGO, a.logo, a.logoFont, a.pad)
        if (a.copyright != null) plate(g, map.copyright, a.copyright, a.copyFont, a.pad)
    }

    // ---------------------------------------------------------------- helpers

    private const val AMPM = 0.34f
    private const val AMPM_GAP = 0.12f

    private fun degrees(v: Int?): String = if (v == null) "–" else "$v°"

    private fun font(size: Float, style: Int): Font = Font(Font.SANS_SERIF, style, 1).deriveFont(size)

    private fun box(w: Int, h: Int, x0: Double, y0: Double, x1: Double, y1: Double): Rectangle =
        Rectangle((w * x0).toInt(), (h * y0).toInt(), max(1, (w * (x1 - x0)).toInt()), max(1, (h * (y1 - y0)).toInt()))

    private inline fun page(w: Int, h: Int, paint: (Graphics2D) -> Unit): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            g.color = Color.BLACK
            g.fillRect(0, 0, w, h)
            paint(g)
        } finally {
            g.dispose()
        }
        return img
    }

    private fun plate(g: Graphics2D, text: String, r: Rectangle, f: Font, pad: Int) {
        g.color = PLATE
        g.fillRect(r.x, r.y, r.width, r.height)
        g.color = Color.WHITE
        g.font = f
        g.drawString(text, r.x + pad, r.y + pad + g.getFontMetrics(f).ascent)
    }

    /** The font size at which [lines] are [r] high in all and none is wider than [r]. */
    private fun fit(g: Graphics2D, lines: List<String>, r: Rectangle, style: Int): Float {
        val ref = 100f
        val fm = g.getFontMetrics(font(ref, style))
        val widest = lines.maxOf { fm.stringWidth(it) }
        val high = (fm.ascent + fm.descent).toFloat() * lines.size
        return min(if (widest > 0) ref * r.width / widest else Float.MAX_VALUE, ref * r.height / high)
    }

    /** [text] broken at the space that makes the two lines most alike in length; null if it has none. */
    private fun halves(text: String): List<String>? {
        var best = -1
        for (i in text.indices) {
            if (text[i] != ' ') continue
            if (best < 0 || Math.abs(2 * i - text.length) < Math.abs(2 * best - text.length)) best = i
        }
        return if (best <= 0) null else listOf(text.substring(0, best).trim(), text.substring(best + 1).trim())
    }

    /** [text] centred in [r], as large as fits, on up to [maxLines] (1 or 2) lines. */
    private fun text(g: Graphics2D, text: String, r: Rectangle, style: Int, color: Color, maxLines: Int) {
        val t = text.trim()
        if (t.isEmpty()) return
        var lines = listOf(t)
        var size = fit(g, lines, r, style)
        if (maxLines > 1) {
            val two = halves(t)
            if (two != null) {
                val s2 = fit(g, two, r, style)
                if (s2 > size) {
                    lines = two
                    size = s2
                }
            }
        }
        if (size < 1f) return
        val f = font(size, style)
        val fm = g.getFontMetrics(f)
        val lineHeight = fm.ascent + fm.descent
        var y = r.y + (r.height - lineHeight * lines.size) / 2f + fm.ascent
        g.font = f
        g.color = color
        for (line in lines) {
            g.drawString(line, r.x + (r.width - fm.stringWidth(line)) / 2f, y)
            y += lineHeight
        }
    }
}
