package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.ClockFace
import dd.p4u1.photowall.core.ClockSegment
import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Effects
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.WallState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PROTOCOL.md, "Clock (v6)", "Drawing": the stream host draws the clock into every device's stream. */
class ClockRenderTest {
    // a 60 x 130 mm screen at 10 px/mm (the clock is small: H 5, plate 16.1 x 6.5 mm, segments 0.6 mm thick)
    private val ppm = 10
    private val pw = 60 * ppm
    private val ph = 130 * ppm
    private val d = Device("a", "A", "android", 1, true, pw, ph, 60.0, 130.0, 1.0, 0.0, 0.0, 3.0, 8.0)
    private val base = WallState(1, Mode.PHOTO, 1.0, null, listOf(d), effects = Effects(clock = true))

    private fun render(st: WallState, w: Double): IntArray {
        val r = DeviceRenderer(pw, ph)
        r.render(Scene(Tools(audio = false)), Scene.Shot(st, Geometry.worldBounds(st.devices)), d, w)
        val out = r.pixels.copyOf()
        r.dispose()
        return out
    }

    @Test fun drawsThePlateAndTheGlyphsInTheBounceColour() {
        val w = 0.0 // 12:00 at tz 0
        val plain = render(base, w)
        val seg = ClockSegment(30.0, 65.0, ClockFace.SPEED_X, ClockFace.SPEED_Y, 0.0, 2)
        val with = render(base.copy(clock = seg), w)
        val size = ClockFace.SIZE
        val colour = ClockFace.color(2) and 0xFFFFFF
        var lit = 0
        for (r in ClockFace.glyphRects(ClockFace.hhmm(w, 0), 30.0, 65.0, size)) {
            // the middle of every glyph rect is fully the clock colour
            val x = ((r.left + r.width / 2) * ppm).toInt()
            val y = ((r.top + r.height / 2) * ppm).toInt()
            assertEquals(colour, with[y * pw + x] and 0xFFFFFF)
            lit++
        }
        assertEquals(2 + 5 + 2 + 6 + 6, lit) // 1 2 : 0 0
        // a plate pixel in the padding (the plate is x 219.5–380.5, y 617.5–682.5 px) is the background darkened to 55 %
        val px = 223
        val py = 650
        fun ch(v: Int, shift: Int) = (v shr shift) and 0xFF
        for (shift in intArrayOf(16, 8, 0)) {
            assertEquals(ch(plain[py * pw + px], shift) * 0.55, ch(with[py * pw + px], shift).toDouble(), 2.0)
        }
        // outside the plate nothing changed
        for (y in 0 until ph) for (x in 0 until pw) {
            if (x in 219..381 && y in 617..683) continue
            assertEquals(plain[y * pw + x], with[y * pw + x])
        }
    }

    @Test fun followsTheSegmentAndTheMinuteAndDrawsNothingWhenOff() {
        val seg = ClockSegment(30.0, 40.0, 0.0, 15.0, 0.0, 0)
        val early = render(base.copy(clock = seg), 0.0)
        val later = render(base.copy(clock = seg), 1_000.0) // 15 mm further down
        assertTrue(!early.contentEquals(later))
        val colour = ClockFace.color(0) and 0xFFFFFF
        fun rows(p: IntArray) = (0 until ph).filter { y -> (0 until pw).any { x -> p[y * pw + x] and 0xFFFFFF == colour } }
        assertEquals(15 * ppm, rows(later).first() - rows(early).first())
        assertEquals(5 * ppm, rows(early).size) // the digits are H = 5 mm high
        // another time zone shows other digits at the same place
        assertTrue(!early.contentEquals(render(base.copy(clock = seg, tzOffsetMin = 61), 0.0)))
        // far off this screen (over a bezel or another device): nothing of it here
        val plain = render(base, 0.0)
        assertArrayEquals(plain, render(base.copy(clock = seg.copy(x = 500.0)), 0.0))
        assertArrayEquals(plain, render(base.copy(effects = Effects(), clock = null), 0.0))
    }
}
