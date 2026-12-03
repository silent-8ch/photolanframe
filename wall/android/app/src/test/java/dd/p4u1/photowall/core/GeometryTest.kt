package dd.p4u1.photowall.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

fun dev(
    id: String, x: Double = 0.0, y: Double = 0.0, order: Int = 1, online: Boolean = true,
    widthPx: Int = 240, heightPx: Int = 432, widthMm: Double = 30.0, heightMm: Double = 54.0,
    scale: Double = 1.0, bezelX: Double = 3.0, bezelY: Double = 8.0
) = Device(id, "n-$id", "android", order, online, widthPx, heightPx, widthMm, heightMm, scale, x, y, bezelX, bezelY)

class GeometryTest {
    private val eps = 1e-9

    @Test fun screenAndOuterRect() {
        val d = dev("a", x = 10.0, y = 20.0, scale = 2.0)
        assertEquals(RectD(10.0, 20.0, 60.0, 108.0), Geometry.screenRect(d))
        assertEquals(RectD(7.0, 12.0, 66.0, 124.0), Geometry.outerRect(d))
    }

    @Test fun worldBoundsIsUnionOfOuterRectsIncludingOffline() {
        assertNull(Geometry.worldBounds(emptyList()))
        val a = dev("a")
        val b = dev("b", x = 41.0, y = 5.0, online = false)
        val w = Geometry.worldBounds(listOf(a, b))!!
        assertEquals(-3.0, w.left, eps)
        assertEquals(-8.0, w.top, eps)
        assertEquals(74.0, w.right, eps)
        assertEquals(67.0, w.bottom, eps)
    }

    @Test fun imageCoversBoundsWhenImageIsWider() {
        val b = RectD(0.0, 0.0, 100.0, 100.0)
        // 200x100 image: s = max(100/200, 100/100) = 1 mm/px
        assertEquals(1.0, Geometry.imageScale(b, 200, 100), eps)
        val r = Geometry.imageRectMm(b, 200, 100)
        assertEquals(RectD(-50.0, 0.0, 200.0, 100.0), r)
    }

    @Test fun imageCoversBoundsWhenImageIsTaller() {
        val b = RectD(10.0, 20.0, 100.0, 50.0)
        // 100x200: s = max(1, 0.25) = 1
        val r = Geometry.imageRectMm(b, 100, 200)
        assertEquals(10.0, r.left, eps)
        assertEquals(45.0 - 100.0, r.top, eps)
        assertEquals(100.0, r.width, eps)
        assertEquals(200.0, r.height, eps)
    }

    @Test fun deviceImageRectMatchesSpecFormulas() {
        val a = dev("a", x = 0.0, y = 0.0)
        val b = dev("b", x = 41.0, y = 0.0, scale = 1.5, widthPx = 480, heightPx = 864)
        val bounds = Geometry.worldBounds(listOf(a, b))!!
        val iw = 2048
        val ih = 1365
        val s = maxOf(bounds.width / iw, bounds.height / ih)
        val imgLeft = bounds.centerX - iw * s / 2
        val imgTop = bounds.centerY - ih * s / 2
        for (d in listOf(a, b)) {
            val w = d.widthMm * d.scale
            val ppm = d.widthPx / w
            val r = Geometry.deviceImageRect(d, bounds, iw, ih)
            assertEquals((imgLeft - d.x) * ppm, r.left, eps)
            assertEquals((imgTop - d.y) * ppm, r.top, eps)
            assertEquals(iw * s * ppm, r.width, eps)
            assertEquals(ih * s * ppm, r.height, eps)
        }
    }

    @Test fun singleDeviceWithoutBezelShowsWholeFittedImage() {
        val d = dev("a", bezelX = 0.0, bezelY = 0.0, widthMm = 40.0, heightMm = 20.0, widthPx = 400, heightPx = 200)
        val bounds = Geometry.worldBounds(listOf(d))!!
        val r = Geometry.deviceImageRect(d, bounds, 800, 400)
        assertEquals(0.0, r.left, eps)
        assertEquals(0.0, r.top, eps)
        assertEquals(400.0, r.width, eps)
        assertEquals(200.0, r.height, eps)
    }

    @Test fun adjacentDevicesShowContinuousImage() {
        // Two identical devices: the right edge of the left slice + gap must line up in image space.
        val a = dev("a", x = 0.0)
        val b = dev("b", x = 50.0)
        val bounds = Geometry.worldBounds(listOf(a, b))!!
        val ra = Geometry.deviceImageRect(a, bounds, 1000, 500)
        val rb = Geometry.deviceImageRect(b, bounds, 1000, 500)
        val ppm = Geometry.pixelsPerMm(a)
        assertEquals(ra.left - 50.0 * ppm, rb.left, 1e-6)
        assertEquals(ra.top, rb.top, eps)
        assertEquals(ra.width, rb.width, eps)
    }

    @Test fun snapWithinThresholdPicksNearestEdge() {
        val other = RectD(0.0, 0.0, 36.0, 70.0)
        // dragged left edge at 37.5 -> 1.5 from other's right (36)
        val (dx, dy) = Snapping.snap(RectD(37.5, 1.0, 36.0, 70.0), listOf(other))
        assertEquals(-1.5, dx, eps)
        assertEquals(-1.0, dy, eps)
    }

    @Test fun snapIgnoresEdgesBeyondThreshold() {
        val other = RectD(0.0, 0.0, 36.0, 70.0)
        val (dx, dy) = Snapping.snap(RectD(38.5, 30.0, 20.0, 20.0), listOf(other))
        assertEquals(0.0, dx, eps)
        assertEquals(0.0, dy, eps)
    }

    @Test fun snapAtExactlyThresholdAndAllEdgePairs() {
        val other = RectD(100.0, 100.0, 50.0, 50.0)
        // right edge to other's left
        assertEquals(2.0, Snapping.snap(RectD(68.0, 0.0, 30.0, 10.0), listOf(other)).first, eps)
        // left to left
        assertEquals(-1.0, Snapping.snap(RectD(101.0, 0.0, 30.0, 10.0), listOf(other)).first, eps)
        // right to right
        assertEquals(0.5, Snapping.snap(RectD(119.5, 0.0, 30.0, 10.0), listOf(other)).first, eps)
        // bottom to top
        assertEquals(1.0, Snapping.snap(RectD(0.0, 89.0, 30.0, 10.0), listOf(other)).second, eps)
        // top to bottom
        assertEquals(-2.0, Snapping.snap(RectD(0.0, 152.0, 30.0, 10.0), listOf(other)).second, eps)
    }

    @Test fun snapChoosesClosestAmongSeveralRects() {
        val others = listOf(RectD(0.0, 0.0, 10.0, 10.0), RectD(11.0, 0.0, 10.0, 10.0))
        // dragged left at 21.5: candidates 21 (d=-0.5), 11, 10...
        val (dx, _) = Snapping.snap(RectD(21.5, 50.0, 5.0, 5.0), others)
        assertEquals(-0.5, dx, eps)
        assertEquals(Pair(0.0, 0.0), Snapping.snap(RectD(0.0, 0.0, 1.0, 1.0), emptyList()))
    }

    @Test fun physicalSizeUsesAxisDpiWhenPlausible() {
        assertEquals(240 / 200.0 * 25.4, PhysicalSize.mm(240, 200f, 120), eps)
        assertEquals(25.4, PhysicalSize.mm(160, 160f, 160), eps)
    }

    @Test fun physicalSizeFallsBackToDensityDpi() {
        assertEquals(240 / 120.0 * 25.4, PhysicalSize.mm(240, 500f, 120), eps) // > 2x
        assertEquals(240 / 320.0 * 25.4, PhysicalSize.mm(240, 100f, 320), eps) // < 1/2
        assertEquals(240 / 120.0 * 25.4, PhysicalSize.mm(240, 0f, 120), eps)
        assertEquals(240 / 120.0 * 25.4, PhysicalSize.mm(240, Float.NaN, 120), eps)
        assertEquals(240 / 160.0 * 25.4, PhysicalSize.mm(240, -1f, 0), eps)
        // exactly a factor of two is still accepted
        assertEquals(240.0, PhysicalSize.effectiveDpi(240f, 120), eps)
    }

    @Test fun orientedDpiSwapsOnQuarterTurnsSoRotatedSizesAreExactSwaps() {
        assertEquals(Pair(315.3f, 315.65f), PhysicalSize.orientedDpi(315.3f, 315.65f, false))
        assertEquals(Pair(315.65f, 315.3f), PhysicalSize.orientedDpi(315.3f, 315.65f, true))
        val (px, py) = PhysicalSize.orientedDpi(315.3f, 315.65f, false)
        val (lx, ly) = PhysicalSize.orientedDpi(315.3f, 315.65f, true)
        assertEquals(PhysicalSize.mm(720, px, 320), PhysicalSize.mm(720, ly, 320), 0.0)
        assertEquals(PhysicalSize.mm(1280, py, 320), PhysicalSize.mm(1280, lx, 320), 0.0)
    }

    @Test fun relaySampling() {
        assertEquals(1, ImageMath.relaySample(1000))
        assertEquals(1, ImageMath.relaySample(2048))
        assertEquals(1, ImageMath.relaySample(4095))
        assertEquals(2, ImageMath.relaySample(4096))
        assertEquals(4, ImageMath.relaySample(12000))
        assertEquals(Pair(800, 600), ImageMath.relaySize(800, 600))
        assertEquals(Pair(2048, 1536), ImageMath.relaySize(4000, 3000))
        assertEquals(Pair(1365, 2048), ImageMath.relaySize(2000, 3000))
        assertEquals(Pair(2048, 1), ImageMath.relaySize(100000, 10))
    }

    @Test fun displaySampling() {
        assertEquals(1, ImageMath.displaySample(2048, 2048.0))
        assertEquals(1, ImageMath.displaySample(2048, 1500.0))
        assertEquals(2, ImageMath.displaySample(2048, 1024.0))
        assertEquals(8, ImageMath.displaySample(2048, 240.0))
        assertEquals(1, ImageMath.displaySample(2048, 5000.0))
        assertEquals(1, ImageMath.displaySample(2048, 0.0))
        assertEquals(1, ImageMath.displaySample(2048, Double.NaN))
        assertEquals(64, ImageMath.displaySample(2048, 0.001))
    }

    @Test fun backoffSequence() {
        val b = Backoff()
        val seq = (1..8).map { b.nextDelayMs() }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 10000L, 10000L, 10000L, 10000L), seq)
        b.reset()
        assertEquals(1000L, b.nextDelayMs())
        assertEquals(2000L, b.nextDelayMs())
        repeat(1000) { b.nextDelayMs() }
        assertEquals(10000L, b.nextDelayMs())
    }

    @Test fun paletteCycles() {
        assertEquals(0xFFE6194B.toInt(), Palette.colorFor(1))
        assertEquals(0xFF469990.toInt(), Palette.colorFor(10))
        assertEquals(0xFFE6194B.toInt(), Palette.colorFor(11))
        assertEquals(0xFF3CB44B.toInt(), Palette.colorFor(2))
        assertEquals(0xFF469990.toInt(), Palette.colorFor(0)) // defensive: never throws
    }

    @Test fun limitsStepAndClamp() {
        assertEquals(1.01, Limits.step(1.0, 0.01, 0.25, 4.0), eps)
        assertEquals(0.3, Limits.step(0.1 + 0.2 - 0.01, 0.01, 0.25, 4.0), eps)
        assertEquals(4.0, Limits.step(4.0, 0.01, 0.25, 4.0), eps)
        assertEquals(0.25, Limits.step(0.25, -0.01, 0.25, 4.0), eps)
        assertEquals(0.05, Limits.step(0.05, -0.05, 0.05, 1.0), eps)
        assertEquals(3.5, Limits.step(3.0, 0.5, 0.0, 50.0), eps)
        assertEquals(0.25, Limits.scale(0.0), eps)
        assertEquals(50.0, Limits.bezel(99.0), eps)
        assertEquals(1.0, Limits.brightness(7.0), eps)
    }
}
