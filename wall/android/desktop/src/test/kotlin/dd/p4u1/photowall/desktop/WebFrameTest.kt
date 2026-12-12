package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.StreamInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

class WebFrameTest {
    @get:Rule val tmp = TemporaryFolder()

    private var host: HostServer? = null
    private var web: WebFrameServer? = null

    @After fun tearDown() {
        web?.stop()
        host?.stop()
    }

    // ---- pure parts

    @Test fun requestLineAndQueryParsing() {
        val r = WebFrameProtocol.parseRequestLine("GET /hello?id=web-1&name=iPad%20(web)&w=1024 HTTP/1.1")!!
        assertEquals("GET", r.method)
        assertEquals("/hello", r.path)
        assertEquals("iPad (web)", r.query["name"])
        assertEquals("1024", r.query["w"])
        assertEquals("/", WebFrameProtocol.parseRequestLine("GET / HTTP/1.0")!!.path)
        assertNull(WebFrameProtocol.parseRequestLine("GET /"))
        assertNull(WebFrameProtocol.parseRequestLine("GET http://evil/ HTTP/1.1"))
        assertNull(WebFrameProtocol.parseRequestLine("garbage"))
        // first value wins, bad escapes are skipped
        assertEquals(mapOf("a" to "1", "c" to ""), WebFrameProtocol.parseQuery("a=1&a=2&b=%zz&c"))
    }

    private fun q(vararg kv: Pair<String, String>) = mapOf(*kv)
    private val good = q("id" to "web-abc", "name" to "iPad", "w" to "1024", "h" to "748", "wmm" to "197.0", "hmm" to "143.9")

    @Test fun helloValidation() {
        val h = WebFrameProtocol.hello(good)!!
        assertEquals("web-abc", h.id)
        assertEquals("web", h.platform)
        assertEquals(1024, h.widthPx)
        assertEquals(143.9, h.heightMm, 0.0)
        assertEquals("Web frame", WebFrameProtocol.hello(good + ("name" to ""))!!.name)
        assertNull(WebFrameProtocol.hello(good + ("id" to "bad id")))
        assertNull(WebFrameProtocol.hello(good + ("id" to "x".repeat(65))))
        assertNull(WebFrameProtocol.hello(good - "w"))
        assertNull(WebFrameProtocol.hello(good + ("w" to "5")))
        assertNull(WebFrameProtocol.hello(good + ("h" to "99999")))
        assertNull(WebFrameProtocol.hello(good + ("wmm" to "NaN")))
        assertNull(WebFrameProtocol.hello(good + ("hmm" to "0.5")))
        assertNull(WebFrameProtocol.hello(good + ("hmm" to "abc")))
    }

    @Test fun navDirection() {
        assertEquals(1, WebFrameProtocol.navDir(q("dir" to "1")))
        assertEquals(-1, WebFrameProtocol.navDir(q("dir" to "-1")))
        assertNull(WebFrameProtocol.navDir(q("dir" to "2")))
        assertNull(WebFrameProtocol.navDir(q()))
    }

    @Test fun navFollowsHowTheDeviceIsMounted() {
        fun nav(rotation: Int, axis: String?, dir: Int) =
            WebFrameProtocol.navDir(if (axis == null) q("dir" to "$dir") else q("dir" to "$dir", "axis" to axis), rotation)
        // upright: a swipe toward the page's left is "next"; an older page sends no axis
        assertEquals(1, nav(0, "x", 1)); assertEquals(-1, nav(0, "x", -1)); assertEquals(1, nav(0, null, 1))
        assertNull(nav(0, "y", 1))
        // upside down: the viewer's left is the page's right
        assertEquals(-1, nav(180, "x", 1)); assertEquals(1, nav(180, "x", -1)); assertEquals(-1, nav(180, null, 1))
        assertNull(nav(180, "y", 1))
        // top edge to the viewer's right: the viewer's left is the page's bottom
        assertEquals(1, nav(90, "y", -1)); assertEquals(-1, nav(90, "y", 1)); assertNull(nav(90, "x", 1))
        // top edge to the viewer's left: the viewer's left is the page's top
        assertEquals(1, nav(270, "y", 1)); assertEquals(-1, nav(270, "y", -1)); assertNull(nav(270, "x", 1))
        assertNull(WebFrameProtocol.navDir(q("dir" to "2", "axis" to "x"), 0))
    }

    @Test fun helloIsForTheScreenAsMounted() {
        val h = WebFrameProtocol.hello(good)!!
        assertEquals(h, WebFrameProtocol.mounted(h, 0))
        assertEquals(h, WebFrameProtocol.mounted(h, 180))
        for (r in listOf(90, 270)) {
            val m = WebFrameProtocol.mounted(h, r)
            assertEquals(748, m.widthPx); assertEquals(1024, m.heightPx)
            assertEquals(143.9, m.widthMm, 0.0); assertEquals(197.0, m.heightMm, 0.0)
            assertEquals(h.id, m.id)
        }
    }

    @Test fun framesAreTurnedBackIntoTheBrowsersAxes() {
        // 3 x 2, upright for the viewer: top row 1 2 3, bottom row 4 5 6
        val img = java.awt.image.BufferedImage(3, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (i in 0 until 6) img.setRGB(i % 3, i / 3, i + 1)
        fun rows(b: java.awt.image.BufferedImage) =
            (0 until b.height).map { y -> (0 until b.width).map { x -> b.getRGB(x, y) and 0xffffff } }
        assertTrue(WebFrameImages.turned(img, 0) === img)
        assertTrue(WebFrameImages.turned(img, 45) === img)
        assertEquals(listOf(listOf(6, 5, 4), listOf(3, 2, 1)), rows(WebFrameImages.turned(img, 180)))
        // device turned clockwise: its browser shows the picture turned counter-clockwise
        assertEquals(listOf(listOf(3, 6), listOf(2, 5), listOf(1, 4)), rows(WebFrameImages.turned(img, 90)))
        assertEquals(listOf(listOf(4, 1), listOf(5, 2), listOf(6, 3)), rows(WebFrameImages.turned(img, 270)))
        // turning by 90 then 270 gives the picture back
        assertEquals(rows(img), rows(WebFrameImages.turned(WebFrameImages.turned(img, 90), 270)))
    }

    @Test fun pageLetsGoOfOldFramesAndStartsOverWhenFramesStop() {
        val p = WebFrameProtocol.page
        // the hidden image is given a blank so the browser frees the frame it held
        assertTrue(p.contains("front.src = BLANK"))
        assertTrue(p.contains("BLANK = '${WebFrameProtocol.BLANK}'"))
        assertTrue(WebFrameProtocol.BLANK.startsWith("data:image/gif;base64,"))
        val gif = java.util.Base64.getDecoder().decode(WebFrameProtocol.BLANK.substringAfter(","))
        val img = javax.imageio.ImageIO.read(gif.inputStream())
        assertEquals(1, img.width)
        assertEquals(1, img.height)
        // the blank's own load must not be taken for a frame
        assertTrue(p.contains("back.naturalWidth > 1"))
        // no frame for STALL_MS: the request is abandoned and the page reloads once the host answers
        assertTrue(p.contains("STALL_MS = ${WebFrameProtocol.STALL_MS}"))
        assertTrue(p.contains("REQUEST_MS = ${WebFrameProtocol.REQUEST_MS}"))
        assertTrue(p.contains("if (stalled) { window.location.reload(); return; }"))
        assertTrue(WebFrameProtocol.REQUEST_MS < WebFrameProtocol.STALL_MS)
        assertTrue(WebFrameProtocol.STALL_MS > WebFrameProtocol.IDLE_MS)
    }

    @Test fun pageIsPlainEs3ForIos5() {
        val p = WebFrameProtocol.page
        assertTrue(p.startsWith("<!DOCTYPE html>"))
        val script = p.substring(p.indexOf("<script>"), p.indexOf("</script>"))
        for (modern in listOf("=>", "let ", "const ", "fetch(", "`", "class ", "Promise", "requestAnimationFrame")) {
            assertFalse("page uses $modern", script.contains(modern))
        }
        assertTrue(script.contains("var MIN_MS = 100,"))
        assertTrue(script.contains("PX_PER_MM = (MINI ? 163.0 : 132.0) / 25.4"))
        assertTrue(script.contains("{1,64}$/"))
    }

    @Test fun labelsEncodeAsJpeg() {
        val bytes = WebFrameImages.jpeg(WebFrameImages.label(320, 240, "Name", "note"))
        val img = ImageIO.read(ByteArrayInputStream(bytes))!!
        assertEquals(320, img.width)
        assertEquals(240, img.height)
    }

    // ---- against a real host

    private val now = AtomicLong(1_000_000L)

    private fun start(): Int {
        val h = HostServer(tmp.newFolder(), DesktopImageProcessor(), 0, 0, stream = StreamInfo(47803, 60))
        val scene = Scene(Tools(audio = false))
        scene.server = h
        h.start()
        host = h
        val w = WebFrameServer(scene, h.controlPort, 0, clock = { now.get() })
        w.start()
        web = w
        return w.boundPort
    }

    private class Reply(val code: Int, val type: String?, val body: ByteArray)

    private fun get(port: Int, path: String): Reply {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 10000
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        return Reply(code, c.contentType, body)
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private val helloPath = "/hello?id=web-abc&name=iPad%20(web)&w=1024&h=748&wmm=197&hmm=143.9"

    @Test fun browserRegistersGetsFramesAndGoesOfflineWhenIdle() {
        val port = start()
        val page = get(port, "/")
        assertEquals(200, page.code)
        assertEquals(200, get(port, "/?mini").code)
        assertTrue(page.type!!.startsWith("text/html"))

        assertEquals(404, get(port, "/frame.jpg?id=web-abc").code) // no hello yet
        assertEquals(400, get(port, "/hello?id=web-abc").code)
        assertEquals(200, get(port, helloPath).code)
        waitFor("device online") { host!!.snapshot().device("web-abc")?.online == true }
        val dev = host!!.snapshot().device("web-abc")!!
        assertEquals("web", dev.platform)
        assertEquals(1024, dev.widthPx)

        val frame = get(port, "/frame.jpg?id=web-abc&t=1")
        assertEquals(200, frame.code)
        assertEquals("image/jpeg", frame.type)
        val img = ImageIO.read(ByteArrayInputStream(frame.body))!!
        assertEquals(1024, img.width)
        assertEquals(748, img.height)

        assertEquals(204, get(port, "/nav?id=web-abc&dir=1").code)
        assertEquals(400, get(port, "/nav?id=web-abc&dir=7").code)
        assertEquals(400, get(port, "/nav?id=nobody&dir=1").code)

        // rotation: a new hello with the new size updates the same device
        assertEquals(200, get(port, "/hello?id=web-abc&name=iPad&w=768&h=1004&wmm=147.8&hmm=193.2").code)
        waitFor("rotated") { host!!.snapshot().device("web-abc")?.widthPx == 768 }
        assertEquals(1, web!!.sessionCount())

        // still asking: kept; silent past the idle limit: dropped and offline
        now.addAndGet(WebFrameProtocol.IDLE_MS - 1000)
        web!!.housekeeping()
        assertEquals(1, web!!.sessionCount())
        now.addAndGet(2000)
        web!!.housekeeping()
        assertEquals(0, web!!.sessionCount())
        waitFor("device offline") { host!!.snapshot().device("web-abc")?.online == false }

        // and it can come back
        assertEquals(200, get(port, helloPath).code)
        waitFor("device back online") { host!!.snapshot().device("web-abc")?.online == true }
    }

    @Test fun refusesOtherMethodsUnknownPathsAndTooManyBrowsers() {
        val port = start()
        val c = URL("http://127.0.0.1:$port/hello").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.outputStream.use { it.write("x".toByteArray()) }
        assertEquals(405, c.responseCode)
        assertEquals(404, get(port, "/etc/passwd").code)
        for (i in 0 until WebFrameProtocol.MAX_SESSIONS) {
            assertEquals(200, get(port, "/hello?id=web-$i&w=640&h=480&wmm=100&hmm=80").code)
        }
        assertEquals(503, get(port, "/hello?id=web-extra&w=640&h=480&wmm=100&hmm=80").code)
        assertNotNull(host!!.snapshot().device("web-0"))
    }
}
