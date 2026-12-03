package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.ImageFetcher
import dd.p4u1.photowall.core.ImageInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URL
import javax.imageio.ImageIO

class DesktopImageProcessorTest {
    @get:Rule val tmp = TemporaryFolder()
    private val processor = DesktopImageProcessor()

    /** Left half red, right half blue, with a green stripe along the top. */
    private fun picture(w: Int, h: Int, type: Int = BufferedImage.TYPE_INT_RGB): BufferedImage {
        val img = BufferedImage(w, h, type)
        val g = img.createGraphics()
        g.color = Color.RED; g.fillRect(0, 0, w / 2, h)
        g.color = Color.BLUE; g.fillRect(w / 2, 0, w - w / 2, h)
        g.color = Color.GREEN; g.fillRect(0, 0, w, h / 10)
        g.dispose()
        return img
    }

    private fun near(rgb: Int, c: Color): Boolean {
        val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
        return Math.abs(r - c.red) < 60 && Math.abs(g - c.green) < 60 && Math.abs(b - c.blue) < 60
    }

    private fun isJpeg(f: File): Boolean = f.readBytes().let { it.size > 3 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() }

    @Test fun largeStillIsDownscaledTo2048AndReencodedAsJpeg() {
        val src = tmp.newFile("big.png")
        ImageIO.write(picture(3000, 1500), "png", src)
        val dst = File(tmp.root, "out.jpg")
        val size = processor.process(src, dst)
        assertEquals(2048, size.width)
        assertEquals(1024, size.height)
        assertTrue(isJpeg(dst))
        val out = ImageIO.read(dst)
        assertEquals(2048, out.width); assertEquals(1024, out.height)
        assertTrue(near(out.getRGB(500, 700), Color.RED))
        assertTrue(near(out.getRGB(1500, 700), Color.BLUE))
        assertTrue(near(out.getRGB(1000, 40), Color.GREEN))
    }

    @Test fun smallStillKeepsItsSizeAndPortraitIsLimitedByHeight() {
        val small = tmp.newFile("small.jpg")
        ImageIO.write(picture(640, 480), "jpg", small)
        val dst = File(tmp.root, "out.jpg")
        assertEquals(640 to 480, processor.process(small, dst).let { it.width to it.height })
        assertTrue(isJpeg(dst))
        val tall = tmp.newFile("tall.png")
        ImageIO.write(picture(1000, 4096), "png", tall)
        assertEquals(500 to 2048, processor.process(tall, dst).let { it.width to it.height })
    }

    @Test fun transparencyBecomesBlackAndGarbageIsRejected() {
        val src = tmp.newFile("alpha.png")
        ImageIO.write(BufferedImage(40, 40, BufferedImage.TYPE_INT_ARGB), "png", src) // fully transparent
        val dst = File(tmp.root, "out.jpg")
        processor.process(src, dst)
        assertTrue(near(ImageIO.read(dst).getRGB(20, 20), Color.BLACK))
        val junk = tmp.newFile("junk.jpg")
        junk.writeText("this is not an image at all")
        try {
            processor.process(junk, dst)
            fail("accepted garbage")
        } catch (e: IOException) {
            // expected
        }
    }

    @Test fun exifOrientationIsApplied() {
        // a 60x40 landscape file tagged "rotate 90° clockwise to display" must come out 40x60
        val plain = ByteArrayOutputStream().also { ImageIO.write(picture(60, 40), "jpg", it) }.toByteArray()
        val exif = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0, 34, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, 0, 1,
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0
        )
        val src = tmp.newFile("rotated.jpg")
        src.writeBytes(plain.copyOfRange(0, 2) + exif + plain.copyOfRange(2, plain.size))
        assertEquals(6, DesktopImageProcessor.exifOrientation(src))
        val dst = File(tmp.root, "out.jpg")
        val size = processor.process(src, dst)
        assertEquals(40 to 60, size.width to size.height)
        val out = ImageIO.read(dst)
        // the green top stripe is now along the right edge; red (was left) is at the top
        assertTrue(near(out.getRGB(38, 30), Color.GREEN))
        assertTrue(near(out.getRGB(15, 8), Color.RED))
        assertTrue(near(out.getRGB(15, 52), Color.BLUE))
        val untagged = tmp.newFile("plain.jpg")
        untagged.writeBytes(plain)
        assertEquals(1, DesktopImageProcessor.exifOrientation(untagged))
    }

    // ---- through the real host: animated GIFs pass untouched, stills are re-encoded

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val gifHead = hex("47494638396101000100800000000000ffffff")
    private val gifFrame = hex("21f90401050000002c00000000010001000002024401" + "00")

    @Test fun hostRelaysAnimatedGifUntouchedAndReencodesStills() {
        val animated = gifHead + gifFrame + gifFrame + byteArrayOf(0x3B)
        val oneFrame = gifHead + gifFrame + byteArrayOf(0x3B)
        val png = ByteArrayOutputStream().also { ImageIO.write(picture(2500, 500), "png", it) }.toByteArray()
        val files = mapOf("http://feed/anim.gif" to animated, "http://feed/one.gif" to oneFrame, "http://feed/pic.png" to png)
        val fetcher = object : ImageFetcher {
            override fun fetch(url: String, dst: File, maxBytes: Long, timeoutMs: Int) {
                dst.writeBytes(files[url] ?: throw IOException("HTTP 404"))
            }
        }
        val server = HostServer(tmp.newFolder("host"), processor, 0, 0, fetcher = fetcher)
        server.start()
        try {
            fun setImage(url: String, rev: Long): ImageInfo {
                Socket("127.0.0.1", server.controlPort).use {
                    it.getOutputStream().write("{\"type\":\"setImage\",\"url\":\"$url\"}\n".toByteArray())
                    it.getOutputStream().flush()
                    val deadline = System.currentTimeMillis() + 10_000
                    while (server.snapshot().image?.rev != rev) {
                        if (System.currentTimeMillis() > deadline) throw AssertionError("no image rev $rev for $url")
                        Thread.sleep(20)
                    }
                }
                return server.snapshot().image!!
            }
            fun served(rev: Long): Pair<String?, ByteArray> {
                val c = URL("http://127.0.0.1:${server.imagePort}/image/$rev").openConnection()
                return c.contentType to c.getInputStream().use { it.readBytes() }
            }
            val gif = setImage("http://feed/anim.gif", 1)
            assertEquals(ImageInfo.KIND_GIF, gif.kind)
            assertEquals(1 to 1, gif.width to gif.height)
            val (gifType, gifBytes) = served(1)
            assertEquals("image/gif", gifType)
            assertArrayEquals(animated, gifBytes)

            val still = setImage("http://feed/pic.png", 2)
            assertEquals(ImageInfo.KIND_STILL, still.kind)
            assertEquals(2048 to 410, still.width to still.height)
            val (jpgType, jpgBytes) = served(2)
            assertEquals("image/jpeg", jpgType)
            assertEquals(0xFF.toByte(), jpgBytes[0]); assertEquals(0xD8.toByte(), jpgBytes[1])

            val single = setImage("http://feed/one.gif", 3) // one frame: handled as a still
            assertEquals(ImageInfo.KIND_STILL, single.kind)
            assertEquals("image/jpeg", served(3).first)
        } finally {
            server.stop()
        }
    }
}
