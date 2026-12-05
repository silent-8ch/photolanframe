package dd.p4u1.photowall.desktop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class BlitTest {
    private val rnd = Random(7)
    private fun frame(w: Int, h: Int) = Frame(IntArray(w * h) { rnd.nextInt() and 0xFFFFFF }, w, h)
    private fun sampler(f: Frame, theta: Double, scale: Double) = Sampler().apply {
        set(f, scale, scale * 1.1, theta, 180.0, 320.0, f.w * 0.5, f.h * 0.45)
    }

    private val w = 360
    private val h = 640
    private val oldPic = sampler(frame(800, 600), 0.03, 1.7)
    private val newPic = sampler(frame(1024, 768), -0.02, 2.1)

    /** The old way: the outgoing picture, then the incoming one blended over it. */
    private fun twoPass(alpha: Int, columns: IntArray?): IntArray {
        val dst = IntArray(w * h)
        Blit.draw(dst, w, h, oldPic, null, 256, null)
        Blit.draw(dst, w, h, newPic, null, alpha, columns)
        return dst
    }

    private fun onePass(alpha: Int, columns: IntArray?): IntArray {
        val dst = IntArray(w * h) { 0x123456 } // must be fully overwritten
        Blit.draw(dst, w, h, newPic, oldPic, alpha, columns)
        return dst
    }

    @Test fun fadeInOnePassMatchesTwoPassesExactly() {
        for (a in listOf(0, 1, 77, 128, 255, 256)) assertArrayEquals("alpha $a", twoPass(a, null), onePass(a, null))
    }

    @Test fun wipeInOnePassMatchesTwoPassesExactly() {
        val columns = IntArray(w) { x -> ((x - 120) * 4).coerceIn(0, 256) } // covered, feather, uncovered
        assertArrayEquals(twoPass(256, columns), onePass(256, columns))
    }

    @Test fun outsideThePictureIsBlack() {
        // a white 10 x 10 picture at 1:1, its centre on output pixel (20, 20)
        val white = Frame(IntArray(100) { 0xFFFFFF }, 10, 10)
        val sm = Sampler().apply { set(white, 1.0, 1.0, 0.0, 20.0, 20.0, 5.0, 5.0) }
        val dst = IntArray(40 * 40) { 0x123456 }
        Blit.draw(dst, 40, 40, sm, null, 256, null)
        assertEquals(0xFFFFFF, dst[20 * 40 + 20])
        for ((x, y) in listOf(0 to 0, 39 to 39, 5 to 20, 35 to 20, 20 to 5, 20 to 35)) assertEquals("($x, $y)", 0, dst[y * 40 + x])
        // and it blends as black: over another picture at half alpha the surround halves what is under it
        val under = Sampler().apply { set(Frame(IntArray(100 * 100) { 0x808080 }, 100, 100), 1.0, 1.0, 0.0, 20.0, 20.0, 50.0, 50.0) }
        Blit.draw(dst, 40, 40, sm, under, 128, null)
        assertEquals(0x404040, dst[0])
    }

    @Test fun withoutAnUnderPictureItBlendsOverWhatIsThere() {
        val dst = IntArray(w * h) { 0x404040 }
        Blit.draw(dst, w, h, newPic, null, 0, null)
        assertArrayEquals(IntArray(w * h) { 0x404040 }, dst)
    }

    @Test fun transitionTiming() {
        fun time(body: () -> Unit): Double {
            repeat(30) { body() }
            val t = System.nanoTime()
            repeat(200) { body() }
            return (System.nanoTime() - t) / 200 / 1e6
        }
        val columns = IntArray(w) { x -> ((x - 120) * 4).coerceIn(0, 256) }
        val fade2 = time { twoPass(128, null) }
        val fade1 = time { onePass(128, null) }
        val wipe2 = time { twoPass(256, columns) }
        val wipe1 = time { onePass(256, columns) }
        println("blit ms/frame ${w}x$h: fade two-pass %.2f one-pass %.2f | wipe two-pass %.2f one-pass %.2f".format(fade2, fade1, wipe2, wipe1))
    }
}
