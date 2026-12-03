package dd.p4u1.photowall.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

class GifTest {
    private val pal = TestGif.PALETTE
    private fun argb(i: Int) = 0xFF000000.toInt() or pal[i]
    private val black = Gif.BLACK

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "").replace("\n", "")
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun canvasAt(bytes: ByteArray, frame: Int): IntArray {
        val c = GifCompositor(Gif.parse(bytes))
        c.renderTo(frame)
        return c.canvas.copyOf()
    }

    @Test fun decodesAWellKnownHandWrittenGif() {
        // The 10x10 sample from "What's in a GIF": white/red/blue quadrants with a white centre.
        val bytes = hex(
            "47 49 46 38 39 61 0A 00 0A 00 91 00 00 FF FF FF FF 00 00 00 00 FF 00 00 00 21 F9 04 00 00 00 00 00" +
                "2C 00 00 00 00 0A 00 0A 00 00 02 16 8C 2D 99 87 2A 1C DC 33 A0 02 75 EC 95 FA A8 DE 60 8C 04 91 4C 01 00 3B"
        )
        val gif = Gif.parse(bytes)
        assertEquals(10, gif.width)
        assertEquals(10, gif.height)
        assertEquals(1, gif.frameCount)
        assertEquals(100, gif.frames[0].delayMs) // delay 0 counts as 100 ms
        val c = canvasAt(bytes, 0)
        val w = 0xFFFFFFFF.toInt(); val r = 0xFFFF0000.toInt(); val b = 0xFF0000FF.toInt()
        val rows = listOf(
            "RRRRRBBBBB", "RRRRRBBBBB", "RRRRRBBBBB", "RRRWWWWBBB", "RRRWWWWBBB",
            "BBBWWWWRRR", "BBBWWWWRRR", "BBBBBRRRRR", "BBBBBRRRRR", "BBBBBRRRRR"
        )
        for (y in 0 until 10) for (x in 0 until 10) {
            val want = when (rows[y][x]) { 'R' -> r; 'B' -> b; else -> w }
            assertEquals("pixel $x,$y", want, c[y * 10 + x])
        }
    }

    @Test fun decodesTheClassicOneByOneGif() {
        val bytes = hex("47494638396101000100800000000000ffffff21f90401000000002c00000000010001000002024401003b")
        val gif = Gif.parse(bytes)
        assertEquals(1, gif.width)
        assertEquals(1, gif.frameCount)
        assertEquals(0, gif.frames[0].transparent)
        // its only pixel is transparent: it shows black
        assertArrayEquals(intArrayOf(black), canvasAt(bytes, 0))
    }

    @Test fun roundTripsRandomFramesIncludingLzwTableGrowthAndReset() {
        val rnd = Random(42)
        for ((w, h) in listOf(1 to 1, 3 to 5, 64 to 64, 200 to 150)) {
            val px = IntArray(w * h) { rnd.nextInt(8) }
            val bytes = TestGif.build(w, h, listOf(TestGif.F(w, h, px)))
            val c = canvasAt(bytes, 0)
            for (i in px.indices) assertEquals("$w x $h pixel $i", argb(px[i]), c[i])
        }
        // long runs exercise the code == available case
        val runs = IntArray(5000) { if (it < 2500) 1 else 2 }
        val c = canvasAt(TestGif.build(100, 50, listOf(TestGif.F(100, 50, runs))), 0)
        assertEquals(argb(1), c[0]); assertEquals(argb(1), c[2499]); assertEquals(argb(2), c[2500]); assertEquals(argb(2), c[4999])
    }

    @Test fun frameCountDelaysAndTheShortDelayRule() {
        val f = { cs: Int -> TestGif.F(2, 2, IntArray(4) { 1 }, delayCs = cs) }
        val gif = Gif.parse(TestGif.build(2, 2, listOf(f(10), f(0), f(1), f(2), f(7), f(65535))))
        assertEquals(6, gif.frameCount)
        assertArrayEquals(intArrayOf(100, 100, 100, 20, 70, 655350), gif.delaysMs)
        assertEquals(100, Gif.delayMs(0)); assertEquals(100, Gif.delayMs(1)); assertEquals(20, Gif.delayMs(2))
        // a frame without a graphic control extension has delay 0 -> 100 ms
        val bare = Gif.parse(TestGif.build(2, 2, listOf(TestGif.F(2, 2, IntArray(4), withGce = false))))
        assertEquals(100, bare.frames[0].delayMs)
        assertEquals(-1, bare.frames[0].transparent)
    }

    @Test fun timelinePicksTheFrameFromWallTime() {
        val t = GifTimeline(intArrayOf(100, 50, 200)) // Dg = 350
        assertEquals(350L, t.totalMs)
        val at = 1_000_000.0
        assertEquals(0, t.frameAt(at, at))
        assertEquals(0, t.frameAt(at + 99.999, at))
        assertEquals(1, t.frameAt(at + 100, at))
        assertEquals(1, t.frameAt(at + 149.9, at))
        assertEquals(2, t.frameAt(at + 150, at))
        assertEquals(2, t.frameAt(at + 349.9, at))
        assertEquals(0, t.frameAt(at + 350, at)) // loops forever
        assertEquals(1, t.frameAt(at + 350 * 1000 + 120, at))
        assertEquals(0, t.frameAt(at - 5_000, at)) // t = 0 while W < at
        assertEquals(0, t.frameAt(Double.NaN, at))
        assertEquals(30.0, t.msUntilNextFrame(at + 120, at), 1e-9)
        assertEquals(50.0, t.msUntilNextFrame(at + 300, at), 1e-9)
        assertEquals(1100.0, t.msUntilNextFrame(at - 1000, at), 1e-9)
        // large wall-clock values keep millisecond accuracy
        val now = 1_796_155_079_788.0
        assertEquals(2, t.frameAt(now + 350 * 3 + 151, now))
        assertEquals(0, GifTimeline(intArrayOf(40)).frameAt(now, 0.0))
        assertEquals(0, GifTimeline(IntArray(0)).frameAt(now, 0.0))
    }

    @Test fun disposalRestoreToBackground() {
        val a = TestGif.F(4, 4, IntArray(16) { 1 })                                    // red everywhere, keep
        val b = TestGif.F(2, 2, IntArray(4) { 2 }, x = 1, y = 1, disposal = 2)         // green square, then cleared
        val c = TestGif.F(1, 1, intArrayOf(3), x = 0, y = 0)                           // blue dot
        val bytes = TestGif.build(4, 4, listOf(a, b, c))
        val f1 = canvasAt(bytes, 1)
        assertEquals(argb(2), f1[1 * 4 + 1]); assertEquals(argb(1), f1[0])
        val f2 = canvasAt(bytes, 2)
        assertEquals(argb(3), f2[0])
        for (y in 1..2) for (x in 1..2) assertEquals("cleared $x,$y", black, f2[y * 4 + x])
        assertEquals(argb(1), f2[3 * 4 + 3])
    }

    @Test fun disposalRestoreToPrevious() {
        val a = TestGif.F(4, 4, IntArray(16) { 1 })
        val b = TestGif.F(2, 2, IntArray(4) { 2 }, x = 1, y = 1, disposal = 3)
        val c = TestGif.F(1, 1, intArrayOf(3), x = 3, y = 3)
        val bytes = TestGif.build(4, 4, listOf(a, b, c))
        assertEquals(argb(2), canvasAt(bytes, 1)[5])
        val f2 = canvasAt(bytes, 2)
        for (i in 0 until 15) assertEquals("restored $i", argb(1), f2[i])
        assertEquals(argb(3), f2[15])
    }

    @Test fun transparencyKeepsWhatIsUnderneathAndShowsBlackOnTheFirstFrame() {
        val a = TestGif.F(2, 2, intArrayOf(1, 0, 0, 1), transparent = 0)
        val b = TestGif.F(2, 2, intArrayOf(0, 2, 0, 0), transparent = 0)
        val bytes = TestGif.build(2, 2, listOf(a, b))
        assertArrayEquals(intArrayOf(argb(1), black, black, argb(1)), canvasAt(bytes, 0))
        assertArrayEquals(intArrayOf(argb(1), argb(2), black, argb(1)), canvasAt(bytes, 1))
    }

    @Test fun interlacedFramesAndLocalColourTables() {
        val rnd = Random(7)
        for (h in listOf(1, 2, 3, 5, 8, 9, 17)) {
            val w = 6
            val px = IntArray(w * h) { rnd.nextInt(8) }
            val c = canvasAt(TestGif.build(w, h, listOf(TestGif.F(w, h, px, interlaced = true))), 0)
            for (i in px.indices) assertEquals("h=$h pixel $i", argb(px[i]), c[i])
        }
        val local = intArrayOf(0x123456, 0xABCDEF)
        val bytes = TestGif.build(2, 1, listOf(TestGif.F(2, 1, intArrayOf(1, 0), localTable = local)), palette = null)
        assertArrayEquals(intArrayOf(0xFFABCDEF.toInt(), 0xFF123456.toInt()), canvasAt(bytes, 0))
    }

    @Test fun framesOutsideTheCanvasAreClipped() {
        val a = TestGif.F(4, 4, IntArray(16) { 1 }, x = 2, y = 2, disposal = 2)
        val b = TestGif.F(1, 1, intArrayOf(2), x = 50, y = 50)
        val bytes = TestGif.build(4, 4, listOf(a, b))
        val f0 = canvasAt(bytes, 0)
        assertEquals(black, f0[0]); assertEquals(argb(1), f0[2 * 4 + 2]); assertEquals(argb(1), f0[15])
        val f1 = canvasAt(bytes, 1)
        assertTrue(f1.all { it == black })
    }

    @Test fun seekingBackwardsRestartsFromTheFirstFrameAndLoops() {
        val frames = (0 until 5).map { TestGif.F(1, 1, intArrayOf(it + 1), x = it, y = 0) }
        val gif = Gif.parse(TestGif.build(5, 1, frames))
        val c = GifCompositor(gif)
        c.renderTo(4)
        assertArrayEquals(IntArray(5) { argb(it + 1) }, c.canvas)
        c.renderTo(1)
        assertEquals(1, c.index)
        assertArrayEquals(intArrayOf(argb(1), argb(2), black, black, black), c.canvas)
        c.renderTo(99) // clamped to the last frame
        assertEquals(4, c.index)
        c.renderTo(0)
        assertArrayEquals(intArrayOf(argb(1), black, black, black, black), c.canvas)
    }

    @Test fun rejectsNonGifsAndEmptyOnes() {
        for (bad in listOf(
            ByteArray(0), "GIF".toByteArray(), "GIF89a".toByteArray(), "GIF90a123456789012".toByteArray(),
            "JFIF and more bytes here".toByteArray(), TestGif.build(2, 2, emptyList()),
            TestGif.build(0, 5, listOf(TestGif.F(1, 1, intArrayOf(0))))
        )) {
            try {
                Gif.parse(bad)
                fail("accepted ${bad.size} bytes")
            } catch (e: GifFormatException) {
                // expected
            }
        }
        assertFalse(Gif.isGif("GIF88a".toByteArray()))
        assertTrue(Gif.isGif("GIF87a".toByteArray()))
    }

    @Test fun truncationAtEveryByteFailsCleanlyOrKeepsOnlyCompleteFrames() {
        val rnd = Random(3)
        val frames = (0 until 3).map { TestGif.F(20, 20, IntArray(400) { rnd.nextInt(8) }, delayCs = 5 + it) }
        val full = TestGif.build(20, 20, frames)
        assertEquals(3, Gif.parse(full).frameCount)
        var kept = 0
        for (len in 0 until full.size) {
            val cut = full.copyOf(len)
            try {
                val g = Gif.parse(cut)
                assertTrue(g.frameCount in 1..3)
                val c = GifCompositor(g)
                c.renderTo(g.frameCount - 1) // must terminate and stay in bounds
                kept++
            } catch (e: GifFormatException) {
                // fine
            }
        }
        assertTrue(kept > 0)
        // the file without its trailer is still complete
        assertEquals(3, Gif.parse(TestGif.build(20, 20, frames, trailer = false)).frameCount)
    }

    @Test(timeout = 20_000)
    fun corruptDataNeverHangsOrEscapesTheCanvas() {
        val rnd = Random(99)
        val frames = (0 until 4).map {
            TestGif.F(32, 32, IntArray(1024) { rnd.nextInt(8) }, disposal = it % 4, transparent = if (it % 2 == 0) 0 else -1, interlaced = it == 1)
        }
        val full = TestGif.build(32, 32, frames)
        repeat(3000) {
            val b = full.copyOf()
            repeat(1 + rnd.nextInt(4)) { b[6 + rnd.nextInt(b.size - 6)] = rnd.nextInt(256).toByte() }
            try {
                val g = Gif.parse(b)
                if (g.width.toLong() * g.height <= GifCompositor.MAX_PIXELS) {
                    val c = GifCompositor(g)
                    c.renderTo(g.frameCount - 1)
                    c.renderTo(0)
                    assertEquals(g.width * g.height, c.canvas.size)
                }
            } catch (e: GifFormatException) {
                // rejected cleanly
            }
        }
    }

    @Test fun hugeDeclaredCanvasIsRefusedBeforeAllocating() {
        val b = TestGif.build(2, 2, listOf(TestGif.F(2, 2, IntArray(4))))
        b[6] = 0xFF.toByte(); b[7] = 0xFF.toByte(); b[8] = 0xFF.toByte(); b[9] = 0xFF.toByte() // 65535 x 65535
        val g = Gif.parse(b)
        assertEquals(65535, g.width)
        try {
            GifCompositor(g)
            fail("allocated a 4-gigapixel canvas")
        } catch (e: GifFormatException) {
            // expected
        }
    }

    @Test fun invalidLzwCodeSizeDrawsNothing() {
        val b = TestGif.build(2, 2, listOf(TestGif.F(2, 2, IntArray(4) { 1 })))
        val g0 = Gif.parse(b)
        for (bad in listOf(0, 9, 12, 255)) {
            val c = b.copyOf()
            c[g0.frames[0].dataOffset] = bad.toByte()
            assertTrue(canvasAt(c, 0).all { it == black })
        }
    }
}
