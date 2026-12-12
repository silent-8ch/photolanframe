package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The real host server and the real frame client talking over localhost sockets. */
class HostServerIntegrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private lateinit var hostDir: File
    private lateinit var server: HostServer
    private var web: MiniWeb? = null
    private val closeables = ArrayList<AutoCloseable>()

    /** Stand-in for the Android decoder: "re-encodes" by prefixing a marker, reports a fixed size. */
    private val processor = object : ImageProcessor {
        override fun process(src: File, dst: File): ImageSize {
            val bytes = src.readBytes()
            if (String(bytes).startsWith("NOT-AN-IMAGE")) throw IOException("could not decode image")
            dst.writeBytes("JPEG:".toByteArray() + bytes)
            return ImageSize(2048, 1365)
        }
    }

    private fun newServer(silenceMs: Int = 15_000) = HostServer(hostDir, processor, 0, 0, silenceMs)

    @Before fun setUp() {
        hostDir = tmp.newFolder("host")
        server = newServer()
        server.start()
    }

    @After fun tearDown() {
        closeables.forEach { runCatching { it.close() } }
        server.stop()
        web?.stop()
    }

    // ---------------------------------------------------------------- helpers

    private inner class TestFrame(val id: String) : FrameClient.Listener, AutoCloseable {
        val states = LinkedBlockingQueue<WallState>()
        val errors = LinkedBlockingQueue<String>()
        val events = LinkedBlockingQueue<String>()
        var port = server.controlPort
        val client = FrameClient(object : HostLocator {
            override fun candidates() = listOf(HostAddress(loopback, port))
        }, this, pingIntervalMs = 100, silenceTimeoutMs = 2_000, backoffScale = 0.05, quickPingGapMs = 20)

        fun start(): TestFrame {
            client.setHello(Protocol.hello(Hello(id, "frame-$id", "android", 240, 432, 30.0, 54.0)))
            client.start()
            closeables.add(this)
            return this
        }

        override fun onConnected(host: HostAddress) { events.put("connected") }
        override fun onDisconnected() { events.put("disconnected") }
        override fun onState(state: WallState) { states.put(state) }
        override fun onError(message: String) { errors.put(message) }

        fun awaitState(what: String = "state", pred: (WallState) -> Boolean): WallState {
            val deadline = System.currentTimeMillis() + 5_000
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val s = (if (left > 0) states.poll(left, TimeUnit.MILLISECONDS) else null)
                    ?: throw AssertionError("timed out waiting for $what")
                if (pred(s)) return s
            }
        }

        override fun close() = client.stop()
    }

    /** A bare socket speaking the wire protocol by hand (what an iOS frame would do). */
    private inner class RawClient : AutoCloseable {
        val socket = Socket(loopback, server.controlPort).also { it.soTimeout = 5_000 }
        private val reader = LineReader(socket.getInputStream(), 1 shl 20)

        fun send(line: String) {
            socket.getOutputStream().write((line + "\n").toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
        }

        fun sendRaw(bytes: ByteArray) {
            socket.getOutputStream().write(bytes)
            socket.getOutputStream().flush()
        }

        fun readJson(): JSONObject? = reader.readLine()?.let { JSONObject(it) }

        fun await(type: String, pred: (JSONObject) -> Boolean = { true }): JSONObject {
            while (true) {
                val o = readJson() ?: throw AssertionError("socket closed waiting for $type")
                if (o.getString("type") == type && pred(o)) return o
            }
        }

        fun hello(id: String) = send(Protocol.hello(Hello(id, "raw-$id", "ios", 1170, 2532, 64.0, 139.0)))

        override fun close() = socket.close()
    }

    private fun raw() = RawClient().also { closeables.add(it) }

    private class HttpResult(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun httpRaw(request: String, port: Int = server.imagePort): HttpResult {
        Socket(loopback, port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            s.getOutputStream().flush()
            val all = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = s.getInputStream().read(buf)
                if (n < 0) break
                all.write(buf, 0, n)
            }
            val bytes = all.toByteArray()
            val text = String(bytes, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            assertTrue("no header terminator in: $text", split >= 0)
            val lines = text.substring(0, split).split("\r\n")
            val headers = lines.drop(1).associate {
                it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
            }
            return HttpResult(lines[0].split(' ')[1].toInt(), headers, bytes.copyOfRange(split + 4, bytes.size))
        }
    }

    private fun httpGet(path: String) = httpRaw("GET $path HTTP/1.1\r\nHost: x\r\n\r\n")

    /** A minimal origin web server for the host to download from. */
    private class MiniWeb : AutoCloseable {
        class Route(val status: Int, val body: ByteArray, val location: String? = null, val declareLength: Boolean = true)

        private val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val routes = HashMap<String, Route>()
        val port: Int get() = socket.localPort

        fun start(): MiniWeb {
            HostServer.daemon("test-web") {
                while (true) {
                    val c = try { socket.accept() } catch (e: IOException) { break }
                    HostServer.daemon("test-web-conn") {
                        c.use {
                            c.soTimeout = 5_000
                            val reader = LineReader(c.getInputStream(), 8192)
                            val path = (reader.readLine() ?: return@use).split(' ')[1]
                            while (true) { val h = reader.readLine() ?: break; if (h.isEmpty()) break }
                            val r = routes[path] ?: Route(404, "nope".toByteArray())
                            val head = StringBuilder("HTTP/1.1 ${r.status} X\r\nConnection: close\r\n")
                            if (r.location != null) head.append("Location: ${r.location}\r\n")
                            if (r.declareLength) head.append("Content-Length: ${r.body.size}\r\n")
                            head.append("\r\n")
                            val out = c.getOutputStream()
                            out.write(head.toString().toByteArray(Charsets.US_ASCII))
                            out.write(r.body)
                            out.flush()
                        }
                    }
                }
            }
            return this
        }

        fun stop() = socket.close()
        override fun close() = stop()
    }

    private fun startWeb(): Int {
        val w = MiniWeb()
        w.routes["/pic.jpg"] = MiniWeb.Route(200, "PIXELS-1".toByteArray())
        w.routes["/pic2.jpg"] = MiniWeb.Route(200, "PIXELS-2".toByteArray())
        w.routes["/bad.jpg"] = MiniWeb.Route(200, "NOT-AN-IMAGE".toByteArray())
        w.routes["/redirect"] = MiniWeb.Route(302, ByteArray(0), "/pic2.jpg")
        w.routes["/evil-redirect"] = MiniWeb.Route(302, ByteArray(0), "file:///etc/passwd")
        web = w.start()
        return w.port
    }

    // ---------------------------------------------------------------- tests

    @Test fun helloGetsStateAndMoveDeviceIsBroadcast() {
        val a = TestFrame("frame-a").start()
        val first = a.awaitState("initial state") { it.device("frame-a") != null }
        val me = first.device("frame-a")!!
        assertEquals(Mode.PHOTO, first.mode)
        assertNull(first.image)
        assertEquals(1, me.order)
        assertTrue(me.online)
        assertEquals(0.0, me.x, 0.0)
        assertEquals(240, me.widthPx)
        assertEquals(54.0, me.heightMm, 0.0)

        val b = raw()
        b.hello("raw-b")
        val bState = b.await("state")
        assertEquals(2, bState.getJSONArray("devices").length())
        assertTrue(bState.has("image") && bState.isNull("image"))
        // the client frame hears about the newcomer, placed 5 mm right of the first one's outer rect
        val joined = a.awaitState("join broadcast") { it.device("raw-b") != null }
        val other = joined.device("raw-b")!!
        assertEquals(2, other.order)
        assertEquals("ios", other.platform)
        assertEquals(33.0 + 5.0 + 3.0, other.x, 1e-9)
        assertEquals(0.0, other.y, 1e-9)

        b.send(Protocol.moveDevice("frame-a", 12.5, -7.25))
        val moved = a.awaitState("move broadcast") { it.device("frame-a")?.x == 12.5 }
        assertEquals(-7.25, moved.device("frame-a")!!.y, 0.0)
        assertTrue(moved.rev > joined.rev)
        val echoed = b.await("state") { it.getJSONArray("devices").getJSONObject(0).getDouble("x") == 12.5 }
        assertEquals(moved.rev, echoed.getLong("rev"))
    }

    @Test fun allMutatingMessagesAreAppliedClampedAndBroadcast() {
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        a.client.send(Protocol.setMode(Mode.ARRANGE))
        a.awaitState("arrange") { it.mode == Mode.ARRANGE }
        a.client.send(Protocol.setDevice("a", scale = 9.0, bezelX = -1.0))
        val s = a.awaitState("setDevice") { it.device("a")!!.scale == 4.0 }
        assertEquals(0.0, s.device("a")!!.bezelX, 0.0)
        assertEquals(8.0, s.device("a")!!.bezelY, 0.0)
        a.client.send(Protocol.setBrightness(0.0))
        a.awaitState("brightness") { it.brightness == 0.05 }
        a.client.send(Protocol.setMode(Mode.PHOTO))
        a.awaitState("photo") { it.mode == Mode.PHOTO }
    }

    @Test fun pingPong() {
        val c = raw()
        c.send(Protocol.ping())
        c.await("pong")
    }

    @Test fun malformedAndUnknownLinesAreIgnored() {
        val c = raw()
        c.send("this is not json")
        c.send("{\"type\":")
        c.send("[1,2,3]")
        c.send("{\"type\":\"fromTheFuture\",\"x\":1}")
        c.send("{\"type\":\"moveDevice\",\"id\":\"ghost\",\"x\":1,\"y\":2}")
        c.send("{\"type\":\"moveDevice\",\"id\":5,\"x\":\"a\"}")
        c.send("{\"type\":\"setDevice\"}")
        c.send("{\"type\":\"setBrightness\",\"value\":\"bright\"}")
        c.send("{\"type\":\"setMode\",\"mode\":\"disco\"}")
        c.send("{\"type\":\"forget\"}")
        c.send("")
        c.sendRaw(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, '\n'.code.toByte()))
        c.send(Protocol.ping())
        c.await("pong") // still alive, nothing was broadcast in between
        assertEquals(0, server.snapshot().devices.size)
        // an invalid hello is answered with an error, not a registration
        c.send("{\"type\":\"hello\",\"id\":\"x\",\"widthPx\":0,\"heightPx\":1,\"widthMm\":1,\"heightMm\":1}")
        c.await("error")
        assertEquals(0, server.snapshot().devices.size)
    }

    @Test fun oversizedLineDropsTheSocket() {
        val c = raw()
        c.hello("big")
        c.await("state")
        val junk = ByteArray(Protocol.MAX_LINE_BYTES + 4096) { 'a'.code.toByte() }
        try {
            c.sendRaw(junk)
            c.sendRaw(junk)
        } catch (e: IOException) {
            // the host may already have closed on us
        }
        val closed = try {
            var o = c.readJson()
            while (o != null) o = c.readJson()
            true
        } catch (e: IOException) {
            true
        }
        assertTrue(closed)
        waitFor("device offline") { server.snapshot().device("big")?.online == false }
    }

    @Test fun silentSocketIsDroppedAndMarkedOfflineThenForgotten() {
        server.stop()
        server = newServer(silenceMs = 300)
        server.start()
        val watcher = TestFrame("watcher").start() // pings every 100 ms, so it stays online
        watcher.awaitState { it.device("watcher") != null }
        val quiet = raw()
        quiet.hello("quiet")
        watcher.awaitState("quiet online") { it.device("quiet")?.online == true }

        val off = watcher.awaitState("quiet offline") { it.device("quiet")?.online == false }
        assertEquals(2, off.devices.size) // kept in the layout
        assertTrue(off.device("watcher")!!.online)

        watcher.client.send(Protocol.forget("quiet"))
        val gone = watcher.awaitState("forgotten") { it.device("quiet") == null }
        assertEquals(listOf("watcher"), gone.devices.map { it.id })
    }

    @Test fun disconnectMarksOfflineAndReconnectKeepsLayout() {
        val watcher = TestFrame("w").start()
        watcher.awaitState { it.device("w") != null }
        val c = raw()
        c.hello("phone")
        c.await("state")
        c.send(Protocol.moveDevice("phone", 100.0, 50.0))
        c.send(Protocol.setDevice("phone", scale = 1.2))
        watcher.awaitState { it.device("phone")?.scale == 1.2 }
        // forgetting an online device is refused
        watcher.client.send(Protocol.forget("phone"))
        assertEquals("Device is online", watcher.errors.poll(5, TimeUnit.SECONDS))
        c.close()
        watcher.awaitState("offline") { it.device("phone")?.online == false }

        val again = raw()
        again.send(Protocol.hello(Hello("phone", "new name", "ios", 2532, 1170, 139.0, 64.0)))
        val s = watcher.awaitState("back online") { it.device("phone")?.online == true }
        val d = s.device("phone")!!
        assertEquals(2, d.order)
        assertEquals(100.0, d.x, 0.0)
        assertEquals(50.0, d.y, 0.0)
        assertEquals(1.2, d.scale, 0.0)
        assertEquals("new name", d.name)
        assertEquals(2532, d.widthPx)
    }

    @Test fun secondSocketForSameIdReplacesTheFirstWithoutGoingOffline() {
        val watcher = TestFrame("w").start()
        watcher.awaitState { it.device("w") != null }
        val one = raw()
        one.hello("dup")
        one.await("state")
        val two = raw()
        two.hello("dup")
        two.await("state")
        // the stale socket is closed by the host
        val closed = try {
            var o = one.readJson()
            while (o != null) o = one.readJson()
            true
        } catch (e: IOException) {
            true
        }
        assertTrue(closed)
        Thread.sleep(150)
        assertTrue(server.snapshot().device("dup")!!.online)
        assertEquals(2, server.snapshot().devices.size)
    }

    @Test fun imageRelayAndHttpServer() {
        val webPort = startWeb()
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }

        assertEquals(404, httpGet("/image/1").status) // nothing set yet
        assertEquals(404, httpGet("/image/0").status)

        val url = "http://127.0.0.1:$webPort/pic.jpg"
        a.client.send(Protocol.setImage(url))
        val s = a.awaitState("image state") { it.image != null }
        assertEquals(ImageInfo(1, 2048, 1365, server.imagePort, url), s.image!!.copy(at = 0))

        val ok = httpGet("/image/1")
        assertEquals(200, ok.status)
        assertEquals("image/jpeg", ok.headers["content-type"])
        assertEquals("close", ok.headers["connection"])
        assertEquals("JPEG:PIXELS-1".length.toString(), ok.headers["content-length"])
        assertArrayEquals("JPEG:PIXELS-1".toByteArray(), ok.body)

        for (path in listOf(
            "/image/2", "/image/99", "/", "/image", "/image/", "/image/1/", "/image/1?x=1", "/image/abc",
            "/image/../state.json", "/../state.json", "/state.json", "/image/1/../../state.json", "/image-1.jpg",
            "/image/%31"
        )) {
            assertEquals(path, 404, httpGet(path).status)
        }
        assertEquals(405, httpRaw("POST /image/1 HTTP/1.1\r\nContent-Length: 0\r\n\r\n").status)
        assertEquals(400, httpRaw("garbage\r\n\r\n").status)

        // a second image (through a redirect) bumps the rev; the old rev becomes stale
        a.client.send(Protocol.setImage("http://127.0.0.1:$webPort/redirect"))
        val s2 = a.awaitState("second image") { it.image?.rev == 2L }
        assertEquals("http://127.0.0.1:$webPort/redirect", s2.image!!.url)
        assertEquals(404, httpGet("/image/1").status)
        assertArrayEquals("JPEG:PIXELS-2".toByteArray(), httpGet("/image/2").body)
        waitFor("old file cleaned") { hostDir.list()!!.filter { it.startsWith("image-") } == listOf("image-2.jpg") }
    }

    @Test fun imageFailuresReportErrorAndKeepCurrentImage() {
        val webPort = startWeb()
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        fun expectError(url: String): String {
            a.client.send(Protocol.setImage(url))
            return a.errors.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("no error for $url")
        }
        assertTrue(expectError("file:///etc/passwd").contains("http"))
        assertTrue(expectError("ftp://127.0.0.1/x.jpg").contains("http"))
        assertTrue(expectError("not a url").contains("http"))
        assertTrue(expectError("http://127.0.0.1:$webPort/missing.jpg").contains("404"))
        assertTrue(expectError("http://127.0.0.1:$webPort/bad.jpg").contains("decode"))
        assertTrue(expectError("http://127.0.0.1:$webPort/evil-redirect").startsWith("Image failed"))
        assertTrue(expectError("http://127.0.0.1:1/unreachable.jpg").startsWith("Image failed"))
        a.client.send("{\"type\":\"setImage\"}")
        assertNotNull(a.errors.poll(5, TimeUnit.SECONDS))
        assertNull(server.snapshot().image)
        assertEquals(404, httpGet("/image/1").status)
        assertFalse(File(hostDir, "download.tmp").exists())
    }

    @Test fun oversizedDownloadIsRejected() {
        val out = tmp.newFile("dl")
        val big = MiniWeb()
        big.routes["/declared"] = MiniWeb.Route(200, ByteArray(5_000))
        big.routes["/chunked"] = MiniWeb.Route(200, ByteArray(5_000), declareLength = false)
        big.start()
        try {
            val base = "http://127.0.0.1:${big.port}"
            for (path in listOf("/declared", "/chunked")) {
                try {
                    HttpImageFetcher().fetch(base + path, out, 1_000, 5_000)
                    throw AssertionError("expected size limit failure for $path")
                } catch (e: IOException) {
                    assertTrue(e.message!!.contains("larger"))
                }
            }
            HttpImageFetcher().fetch("$base/declared", out, 5_000, 5_000)
            assertEquals(5_000L, out.length())
        } finally {
            big.stop()
        }
    }

    @Test fun stateAndImagePersistAcrossHostRestart() {
        val webPort = startWeb()
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        val url = "http://127.0.0.1:$webPort/pic.jpg"
        a.client.send(Protocol.moveDevice("a", 9.0, 4.0))
        a.client.send(Protocol.setBrightness(0.4))
        a.client.send(Protocol.setMode(Mode.ARRANGE))
        a.client.send(Protocol.setImage(url))
        a.awaitState("image") { it.image != null && it.mode == Mode.ARRANGE }
        a.close()
        server.stop()

        server = newServer()
        server.start()
        val snap = server.snapshot()
        assertEquals(Mode.PHOTO, snap.mode)
        assertEquals(0.4, snap.brightness, 0.0)
        assertEquals(ImageInfo(1, 2048, 1365, server.imagePort, url), snap.image!!.copy(at = 0))
        val d = snap.devices.single()
        assertEquals("a", d.id)
        assertFalse(d.online)
        assertEquals(9.0, d.x, 0.0)
        assertEquals(4.0, d.y, 0.0)
        assertArrayEquals("JPEG:PIXELS-1".toByteArray(), httpGet("/image/1").body)

        // losing the file drops the image but never reuses its rev
        server.stop()
        File(hostDir, "image-1.jpg").delete()
        server = newServer()
        server.start()
        assertNull(server.snapshot().image)
        val c = raw()
        c.send(Protocol.setImage(url))
        val st = c.await("state") { !it.isNull("image") }
        assertEquals(2L, st.getJSONObject("image").getLong("rev"))
    }

    @Test fun frameClientReconnectsAfterHostRestart() {
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        a.client.send(Protocol.moveDevice("a", 3.0, 3.0))
        a.awaitState { it.device("a")?.x == 3.0 }
        server.stop()
        waitFor("client notices") { !a.client.isConnected }
        a.states.clear()
        server = newServer()
        server.start()
        a.port = server.controlPort
        val s = a.awaitState("state after reconnect") { it.device("a")?.online == true }
        assertEquals(3.0, s.device("a")!!.x, 0.0)
    }

    @Test fun frameClientResendsHelloWhenSurfaceChanges() {
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        a.client.setHello(Protocol.hello(Hello("a", "frame-a", "android", 432, 240, 54.0, 30.0)))
        val s = a.awaitState("rotated") { it.device("a")?.widthPx == 432 }
        assertEquals(30.0, s.device("a")!!.heightMm, 0.0)
        assertEquals(1, s.devices.size)
    }

    @Test fun imageSyncFetchesCachesAndRetries() {
        val webPort = startWeb()
        val frameDir = tmp.newFolder("frame")
        val ready = LinkedBlockingQueue<ImageInfo>()
        val sync = ImageSync(frameDir, retryDelayMs = 50) { _, info -> ready.put(info) }
        assertNull(sync.cached())
        sync.start()
        try {
            // wanted before the host has it: 404 now, retried until it exists
            val url = "http://127.0.0.1:$webPort/pic.jpg"
            val info = ImageInfo(1, 2048, 1365, server.imagePort, url)
            sync.want(loopback, info)
            Thread.sleep(150)
            assertNull(ready.poll())
            val c = raw()
            c.send(Protocol.setImage(url))
            assertEquals(info, ready.poll(5, TimeUnit.SECONDS))
            assertArrayEquals("JPEG:PIXELS-1".toByteArray(), sync.imageFile.readBytes())
            assertEquals(info, sync.cached())
            // same image again: no refetch
            sync.want(loopback, info)
            assertNull(ready.poll(200, TimeUnit.MILLISECONDS))
        } finally {
            sync.stop()
        }
        // a new instance (app restart) sees the cache
        val again = ImageSync(frameDir) { _, _ -> }
        assertEquals(1L, again.cached()!!.rev)
    }

    @Test fun manyAbandonedSocketsDoNotBlockTheHost() {
        val idle = (1..10).map { Socket(loopback, server.imagePort) } // connect and say nothing
        val half = (1..5).map { Socket(loopback, server.controlPort).also { s -> s.getOutputStream().write("{\"type\":".toByteArray()) } }
        try {
            val c = raw()
            c.send(Protocol.ping())
            c.await("pong")
        } finally {
            (idle + half).forEach { it.close() }
        }
    }

    @Test fun connectionLimitIsEnforced() {
        val sockets = ArrayList<Socket>()
        try {
            repeat(HostServer.MAX_CONNECTIONS + 5) { sockets.add(Socket(loopback, server.controlPort)) }
            waitFor("limit") { server.connectionCount() == HostServer.MAX_CONNECTIONS }
            Thread.sleep(100)
            assertEquals(HostServer.MAX_CONNECTIONS, server.connectionCount())
        } finally {
            sockets.forEach { it.close() }
        }
        waitFor("all closed") { server.connectionCount() == 0 }
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    @Test fun rotationIsAppliedBroadcastPersistedAndConfirmedByHello() {
        val a = TestFrame("a").start()
        val first = a.awaitState { it.device("a") != null }.device("a")!!
        assertEquals(0, first.rotation)
        val c = raw()
        // the wire format carries the field
        c.send("{\"type\":\"setDevice\",\"id\":\"a\",\"rotation\":90}")
        val s = a.awaitState("rotated") { it.device("a")?.rotation == 90 }
        val d = s.device("a")!!
        assertEquals(432, d.widthPx)
        assertEquals(240, d.heightPx)
        assertEquals(54.0, d.widthMm, 0.0)
        assertEquals(30.0, d.heightMm, 0.0)
        assertEquals(8.0, d.bezelX, 0.0)
        assertEquals(3.0, d.bezelY, 0.0)
        assertEquals(first.x + 15.0 - 27.0, d.x, 1e-9)
        assertEquals(first.y + 27.0 - 15.0, d.y, 1e-9)
        val wire = c.await("state") { it.getJSONArray("devices").getJSONObject(0).optInt("rotation", -1) == 90 }
        assertEquals(432, wire.getJSONArray("devices").getJSONObject(0).getInt("widthPx"))

        // invalid values are ignored without a broadcast; the scale in the same message still applies
        c.send("{\"type\":\"setDevice\",\"id\":\"a\",\"rotation\":45}")
        c.send("{\"type\":\"setDevice\",\"id\":\"a\",\"rotation\":\"180\"}")
        c.send("{\"type\":\"setDevice\",\"id\":\"a\",\"rotation\":100,\"scale\":1.1}")
        val scaled = a.awaitState("scale") { it.device("a")?.scale == 1.1 }
        assertEquals(90, scaled.device("a")!!.rotation)
        assertEquals(s.rev + 1, scaled.rev)

        // the frame re-orients and confirms with hello: nothing moves
        a.client.setHello(Protocol.hello(Hello("a", "frame-a", "android", 432, 240, 54.0, 30.0)))
        a.client.send(Protocol.setDevice("a", rotation = 270))
        val turned = a.awaitState("270") { it.device("a")?.rotation == 270 }
        assertEquals(scaled.device("a")!!.copy(rotation = 270), turned.device("a")!!)

        a.close()
        server.stop()
        server = newServer()
        server.start()
        assertEquals(turned.device("a")!!.copy(online = false), server.snapshot().device("a"))
    }

    @Test fun pongEchoesTAndCarriesHostClock() {
        val c = raw()
        val before = System.currentTimeMillis()
        c.send("{\"type\":\"ping\",\"t\":987654321}")
        val pong = c.await("pong")
        assertEquals(987654321L, pong.getLong("t"))
        assertTrue(pong.getLong("host") in before..System.currentTimeMillis())
        // fractional t is echoed unchanged; a ping without t gets no t back but still the host clock
        c.send("{\"type\":\"ping\",\"t\":12.5}")
        assertEquals(12.5, c.await("pong").getDouble("t"), 0.0)
        c.send(Protocol.ping())
        val bare = c.await("pong")
        assertFalse(bare.has("t"))
        assertTrue(bare.has("host"))
        c.send("{\"type\":\"ping\",\"t\":\"junk\"}")
        assertFalse(c.await("pong").has("t"))
    }

    @Test fun frameEstimatesTheHostClockOffset() {
        server.stop()
        // a host whose clock runs 5 s ahead of ours
        server = HostServer(hostDir, processor, 0, 0, wallClock = { System.currentTimeMillis() + 5_000 })
        server.start()
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        assertEquals(0.0, ClockSync().offsetMs, 0.0)
        waitFor("three quick samples") { a.client.clock.sampleCount() >= 3 }
        assertEquals(5_000.0, a.client.clock.offsetMs, 250.0)
        assertEquals(System.currentTimeMillis() + 5_000.0, a.client.wallTimeMs(), 300.0)
        // the regular pings keep feeding the window, which never grows past eight
        waitFor("window fills") { a.client.clock.sampleCount() == ClockSync.MAX_SAMPLES }
        Thread.sleep(250)
        assertEquals(ClockSync.MAX_SAMPLES, a.client.clock.sampleCount())
        assertEquals(5_000.0, a.client.clock.offsetMs, 250.0)
    }

    @Test fun frameToleratesAnOldHostWithBarePong() {
        // A stand-in for the previous host build: answers every ping with {"type":"pong"} only.
        val old = ServerSocket(0, 4, loopback)
        closeables.add(old)
        val pings = LinkedBlockingQueue<JSONObject>()
        HostServer.daemon("old-host") {
            old.accept().use { s ->
                val r = LineReader(s.getInputStream(), 1 shl 16)
                while (true) {
                    val line = r.readLine() ?: break
                    val o = JSONObject(line)
                    if (o.getString("type") == "ping") {
                        pings.put(o)
                        s.getOutputStream().write("{\"type\":\"pong\"}\n".toByteArray())
                        s.getOutputStream().flush()
                    }
                }
            }
        }
        val a = TestFrame("a")
        a.port = old.localPort
        a.start()
        // three quick pings right after connecting, each carrying a numeric t
        val first = (1..3).map { pings.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("ping $it missing") }
        assertTrue(first.all { it.opt("t") is Number })
        assertTrue(first[0].getLong("t") <= first[2].getLong("t"))
        assertNotNull(pings.poll(5, TimeUnit.SECONDS)) // and the regular ones keep coming
        assertTrue(a.client.isConnected)
        assertEquals(0, a.client.clock.sampleCount())
        assertEquals(0.0, a.client.clock.offsetMs, 0.0)
        assertEquals(System.currentTimeMillis().toDouble(), a.client.wallTimeMs(), 200.0)
    }

    // ---------------------------------------------------------------- effects (v2)

    @Test fun getStateWorksWithoutHelloAndCarriesTheNewFields() {
        val c = raw()
        c.send(Protocol.getState())
        val st = c.await("state")
        assertEquals(0, st.getJSONArray("devices").length())
        assertEquals(1.0, st.getJSONObject("view").getDouble("zoom"), 0.0)
        assertEquals("fade", st.getJSONObject("effects").getString("transition"))
        assertTrue(st.getJSONObject("effects").getBoolean("drift"))
        assertTrue(st.has("tzOffsetMin"))
        assertTrue(st.isNull("ball"))
        assertEquals(0, server.snapshot().devices.size)
    }

    @Test fun setViewAndSetEffectsAreClampedValidatedAndBroadcast() {
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        val c = raw()
        c.send("{\"type\":\"setView\",\"zoom\":20,\"cx\":-1,\"cy\":0.25}")
        assertEquals(ViewState(8.0, 0.0, 0.25), a.awaitState("view") { it.view.zoom == 8.0 }.view)
        // incomplete, non-numeric or non-finite views are ignored
        c.send("{\"type\":\"setView\",\"zoom\":2}")
        c.send("{\"type\":\"setView\",\"zoom\":\"2\",\"cx\":0.5,\"cy\":0.5}")
        c.send("{\"type\":\"setView\",\"zoom\":1e999,\"cx\":0.5,\"cy\":0.5}")
        c.send("{\"type\":\"setEffects\",\"overlay\":\"hail\",\"transition\":\"wipe\",\"drift\":\"no\",\"mood\":true}")
        val fx = a.awaitState("effects") { it.effects.transition == Fx.WIPE }
        assertEquals(Effects(true, Fx.WIPE, Fx.NONE, false), fx.effects)
        assertEquals(ViewState(8.0, 0.0, 0.25), fx.view)
        a.client.send(Protocol.setEffects(EffectsPatch(ball = true)))
        val on = a.awaitState("ball on") { it.ball != null }
        val b = Geometry.worldBounds(on.devices)!!
        assertEquals(b.centerX, on.ball!!.x, 1e-9)
        assertEquals(0.0, on.ball!!.vx, 0.0)
        // persisted across a restart (the ball comes back at rest)
        a.close(); server.stop(); server = newServer(); server.start()
        val snap = server.snapshot()
        assertEquals(ViewState(8.0, 0.0, 0.25), snap.view)
        assertEquals(Effects(true, Fx.WIPE, Fx.NONE, true), snap.effects)
        assertNotNull(snap.ball)
    }

    @Test fun rippleAndNavEventsReachEverySocketAndAreRateLimited() {
        val listener = raw() // never says hello
        listener.send(Protocol.ping()); listener.await("pong")
        val sender = raw()
        val before = System.currentTimeMillis()
        repeat(12) { sender.send(Protocol.ripple(10.0 + it, -5.0)) }
        repeat(6) { sender.send(Protocol.nav(1)) }
        sender.send("{\"type\":\"nav\",\"dir\":3}")
        sender.send("{\"type\":\"ripple\",\"x\":\"a\",\"y\":1}")
        sender.send(Protocol.ping())
        val ripples = ArrayList<JSONObject>()
        var navs = 0
        while (true) {
            val o = sender.readJson()!!
            when (o.getString("type")) {
                "ripple" -> ripples.add(o)
                "nav" -> { navs++; assertEquals(1, o.getInt("dir")) }
                "pong" -> break
            }
        }
        assertEquals(HostServer.RIPPLES_PER_SECOND, ripples.size)
        assertEquals(HostServer.NAVS_PER_SECOND, navs)
        assertEquals(10.0, ripples[0].getDouble("x"), 0.0)
        assertEquals(-5.0, ripples[0].getDouble("y"), 0.0)
        assertTrue(ripples[0].getLong("at") in before..System.currentTimeMillis())
        // the socket that never said hello got them too
        assertEquals(10.0, listener.await("ripple").getDouble("x"), 0.0)
        listener.await("nav")
        // another socket has its own allowance
        val other = raw()
        other.send(Protocol.nav(-1))
        assertEquals(-1, other.await("nav").getInt("dir"))
    }

    @Test fun frameClientDeliversRippleEvents() {
        val got = LinkedBlockingQueue<DoubleArray>()
        val client = FrameClient(object : HostLocator {
            override fun candidates() = listOf(HostAddress(loopback, server.controlPort))
        }, object : FrameClient.Listener {
            override fun onConnected(host: HostAddress) {}
            override fun onDisconnected() {}
            override fun onState(state: WallState) {}
            override fun onError(message: String) {}
            override fun onRipple(x: Double, y: Double, at: Double) { got.put(doubleArrayOf(x, y, at)) }
        }, pingIntervalMs = 100, backoffScale = 0.05)
        client.start()
        closeables.add(AutoCloseable { client.stop() })
        waitFor("connected") { client.isConnected }
        client.send(Protocol.ripple(42.0, 7.5))
        val r = got.poll(5, TimeUnit.SECONDS)!!
        assertEquals(42.0, r[0], 0.0); assertEquals(7.5, r[1], 0.0)
        assertTrue(r[2] > 1e12)
    }

    @Test fun thrownBallBouncesOnTheHostsSchedule() {
        val c = raw()
        // a 300 x 54 mm screen: B = (-3,-8) 306 x 70, so the ball's centre stays in x 3..297, y -2..56
        c.send(Protocol.hello(Hello("wide", "wide", "ios", 3000, 540, 300.0, 54.0)))
        c.await("state")
        fun ball(o: JSONObject): JSONObject? = o.optJSONObject("ball")
        c.send(Protocol.ballThrow(10.0, 10.0, 100.0, 0.0)) // ignored: the ball is off
        c.send(Protocol.setEffects(EffectsPatch(ball = true)))
        val on = ball(c.await("state") { ball(it) != null })!!
        assertEquals(150.0, on.getDouble("x"), 1e-9)
        assertEquals(27.0, on.getDouble("y"), 1e-9)
        assertEquals(0.0, on.getDouble("vx"), 0.0)
        c.send(Protocol.ballMove(-999.0, 30.0))
        assertEquals(3.0, ball(c.await("state") { ball(it)?.getDouble("y") == 30.0 })!!.getDouble("x"), 1e-9)
        c.send(Protocol.ballThrow(15.0, 30.0, 5000.0, 0.0))
        val thrown = ball(c.await("state") { (ball(it)?.getDouble("vx") ?: 0.0) > 0.0 })!!
        assertEquals(1500.0, thrown.getDouble("vx"), 1e-9) // speed clamp
        val tau = -Math.log(1 - 0.6 * (297.0 - 15.0) / 1500.0) / 0.6
        val bounced = ball(c.await("state") { (ball(it)?.getDouble("vx") ?: 0.0) < 0.0 })!!
        assertEquals(297.0, bounced.getDouble("x"), 1e-6)
        assertEquals(-0.85 * 1500.0 * Math.exp(-0.6 * tau), bounced.getDouble("vx"), 1e-6)
        assertEquals(Math.round(thrown.getLong("at") + tau * 1000), bounced.getLong("at"))
        // the host broadcast it when it happened, not before
        assertTrue(System.currentTimeMillis() >= bounced.getLong("at"))
        // it comes back and bounces off the other wall too
        val second = ball(c.await("state") { (ball(it)?.getDouble("vx") ?: 0.0) > 0.0 })!!
        assertEquals(3.0, second.getDouble("x"), 1e-6)
        c.send(Protocol.setEffects(EffectsPatch(ball = false)))
        c.await("state") { it.isNull("ball") }
    }

    @Test fun clockTravelsOnTheHostsScheduleWithoutTouchingTheStateFile() {
        val c = raw()
        // a 300 x 8 mm screen: B = (-3,-8) 306 x 24, the plate is always 16.1 x 6.5, so the centre only has
        // y = 3.25..4.75 to move in and the bounces come quickly even at 2.5 mm/s
        c.send(Protocol.hello(Hello("wide", "wide", "ios", 3000, 80, 300.0, 8.0)))
        val first = c.await("state")
        assertTrue(first.isNull("clock"))
        assertFalse(first.getJSONObject("effects").getBoolean("clock"))
        fun clock(o: JSONObject): JSONObject? = o.optJSONObject("clock")
        fun stateFileText(): String = runCatching { File(hostDir, "state.json").readText() }.getOrDefault("")
        c.send("{\"type\":\"setEffects\",\"clock\":\"on\"}") // ignored: not a boolean
        c.send(Protocol.setEffects(EffectsPatch(clock = true)))
        val on = clock(c.await("state") { clock(it) != null })!!
        assertEquals(150.0, on.getDouble("x"), 1e-9); assertEquals(4.0, on.getDouble("y"), 1e-9)
        assertEquals(4.330127018922194, on.getDouble("vx"), 0.0); assertEquals(2.5, on.getDouble("vy"), 0.0)
        assertEquals(0L, on.getLong("n"))
        waitFor("persisted on") { stateFileText().contains("\"clock\":true") }
        val written = File(hostDir, "state.json").lastModified()
        // the bottom bounce at y = 8 − 3.25, τ = 0.75 / 2.5 = 0.3 s
        val bounced = clock(c.await("state") { (clock(it)?.getLong("n") ?: 0L) == 1L })!!
        assertEquals(150.0 + 4.330127018922194 * 0.3, bounced.getDouble("x"), 1e-9)
        assertEquals(4.75, bounced.getDouble("y"), 1e-9)
        assertEquals(4.330127018922194, bounced.getDouble("vx"), 0.0); assertEquals(-2.5, bounced.getDouble("vy"), 0.0)
        assertEquals(on.getLong("at") + 300L, bounced.getLong("at"))
        // the host broadcast it when it happened, not before
        assertTrue(System.currentTimeMillis() >= bounced.getLong("at"))
        // and keeps going: the top bounce is next, 1.5 mm and 0.6 s later
        val second = clock(c.await("state") { (clock(it)?.getLong("n") ?: 0L) == 2L })!!
        assertEquals(3.25, second.getDouble("y"), 1e-9)
        assertEquals(2.5, second.getDouble("vy"), 0.0)
        assertEquals(bounced.getLong("at") + 600L, second.getLong("at"))
        // clock events are not written to disk
        Thread.sleep(300)
        assertEquals(written, File(hostDir, "state.json").lastModified())
        assertFalse(JSONObject(stateFileText()).has("clock"))
        c.send(Protocol.setEffects(EffectsPatch(clock = false)))
        c.await("state") { it.isNull("clock") && !it.getJSONObject("effects").getBoolean("clock") }
    }

    @Test fun floodOfViewChangesIsCoalescedButTheLastValueArrives() {
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        a.states.clear()
        val c = raw()
        val n = 3000
        val sb = StringBuilder()
        for (i in 1..n) sb.append(Protocol.setView(ViewState(1.0 + (i % 700) / 100.0, 0.5, i / n.toDouble()))).append('\n')
        c.sendRaw(sb.toString().toByteArray())
        a.awaitState("final view") { it.view.cy == 1.0 }
        assertTrue("states were not coalesced: ${a.states.size}", a.states.size < n / 4)
        assertEquals(1.0, server.snapshot().view.cy, 0.0)
        c.send(Protocol.ping()); c.await("pong") // the host is still responsive
    }

    @Test fun newImageCarriesItsTransitionTime() {
        val webPort = startWeb()
        val c = raw()
        val before = System.currentTimeMillis()
        c.send(Protocol.setImage("http://127.0.0.1:$webPort/pic.jpg"))
        val img = c.await("state") { !it.isNull("image") }.getJSONObject("image")
        val at = img.getLong("at")
        assertTrue(at >= before + 2000 && at <= System.currentTimeMillis() + 2000)
        assertEquals("still", img.getString("kind"))
    }

    @Test fun animatedGifIsRelayedUntouchedAndStillsAreNot() {
        val frames = (0 until 3).map { TestGif.F(8, 6, IntArray(48) { p -> (p + it) % 8 }, delayCs = 5) }
        val animated = TestGif.build(8, 6, frames)
        val single = TestGif.build(8, 6, frames.take(1))
        val w = MiniWeb()
        w.routes["/anim.gif"] = MiniWeb.Route(200, animated)
        w.routes["/one.gif"] = MiniWeb.Route(200, single)
        web = w.start()
        val a = TestFrame("a").start()
        a.awaitState { it.device("a") != null }
        a.client.send(Protocol.setImage("http://127.0.0.1:${w.port}/anim.gif"))
        val img = a.awaitState("gif") { it.image != null }.image!!
        assertEquals(ImageInfo.KIND_GIF, img.kind)
        assertEquals(8, img.width); assertEquals(6, img.height)
        val got = httpGet("/image/1")
        assertEquals(200, got.status)
        assertEquals("image/gif", got.headers["content-type"])
        assertArrayEquals(animated, got.body)
        waitFor("gif stored") { hostDir.list()!!.filter { it.startsWith("image-") } == listOf("image-1.gif") }
        // a frame's cache fetches the same bytes and remembers the kind
        val frameDir = tmp.newFolder("gif-frame")
        val ready = LinkedBlockingQueue<ImageInfo>()
        val sync = ImageSync(frameDir, retryDelayMs = 50) { _, info -> ready.put(info) }
        sync.start()
        sync.want(loopback, img)
        assertEquals(ImageInfo.KIND_GIF, ready.poll(5, TimeUnit.SECONDS)!!.kind)
        assertArrayEquals(animated, sync.imageFile.readBytes())
        assertEquals(3, Gif.parse(sync.imageFile.readBytes()).frameCount)
        assertEquals(ImageInfo.KIND_GIF, sync.cached()!!.kind)
        sync.stop()
        // a one-frame GIF goes through the normal re-encode path
        a.client.send(Protocol.setImage("http://127.0.0.1:${w.port}/one.gif"))
        val still = a.awaitState("still") { it.image?.rev == 2L }.image!!
        assertEquals(ImageInfo.KIND_STILL, still.kind)
        assertEquals("image/jpeg", httpGet("/image/2").headers["content-type"])
        waitFor("old file cleaned") { hostDir.list()!!.filter { it.startsWith("image-") } == listOf("image-2.jpg") }
        // and survives a restart with its kind
        a.client.send(Protocol.setImage("http://127.0.0.1:${w.port}/anim.gif"))
        a.awaitState("gif again") { it.image?.rev == 3L }
        a.close(); server.stop(); server = newServer(); server.start()
        assertEquals(ImageInfo.KIND_GIF, server.snapshot().image!!.kind)
        assertEquals("image/gif", httpGet("/image/3").headers["content-type"])
    }

    @Test fun phoneHostRefusesVideosWithTheSpecError() {
        val w = MiniWeb()
        w.routes["/clip.mp4"] = MiniWeb.Route(200, byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray() + ByteArray(64))
        web = w.start()
        val c = raw()
        c.send(Protocol.setImage("http://127.0.0.1:${w.port}/clip.mp4"))
        assertEquals(VideoMath.NEEDS_MAC, c.await("error").getString("message"))
        assertNull(server.snapshot().image)
        assertNull(server.snapshot().stream) // and a phone host never advertises a stream
    }

    @Test fun hostWithAVideoHandlerStoresTheVideoAndServesThePoster() {
        server.stop()
        val handler = object : VideoHandler {
            override fun probe(file: File, poster: File): VideoInfo? {
                poster.writeBytes("POSTER-JPEG".toByteArray())
                return VideoInfo(1080, 1920, 12_345)
            }
        }
        server = HostServer(hostDir, processor, 0, 0, stream = StreamInfo(47803, 60), videoHandler = handler)
        server.start()
        val clip = byteArrayOf(0, 0, 0, 0x20) + "ftypmp42".toByteArray() + ByteArray(500) { it.toByte() }
        val w = MiniWeb()
        w.routes["/clip.mp4"] = MiniWeb.Route(200, clip)
        web = w.start()
        val c = raw()
        c.send(Protocol.setImage("http://127.0.0.1:${w.port}/clip.mp4"))
        val st = c.await("state") { !it.isNull("image") }
        val img = st.getJSONObject("image")
        assertEquals("video", img.getString("kind"))
        assertEquals(1080, img.getInt("width")); assertEquals(1920, img.getInt("height"))
        assertEquals(12_345L, img.getLong("durationMs"))
        assertEquals(47803, st.getJSONObject("stream").getInt("port"))
        assertEquals(60, st.getJSONObject("stream").getInt("fps"))
        val poster = httpGet("/image/1")
        assertEquals("image/jpeg", poster.headers["content-type"])
        assertArrayEquals("POSTER-JPEG".toByteArray(), poster.body)
        val info = server.snapshot().image!!
        assertArrayEquals(clip, server.videoFileFor(info).readBytes())
        // both files survive a restart of a video-capable host...
        server.stop()
        server = HostServer(hostDir, processor, 0, 0, videoHandler = handler)
        server.start()
        assertEquals(ImageInfo.KIND_VIDEO, server.snapshot().image!!.kind)
        // ...and the next picture removes them
        val pics = MiniWeb()
        pics.routes["/pic.jpg"] = MiniWeb.Route(200, "PIXELS".toByteArray())
        closeables.add(pics.start())
        val c2 = raw()
        c2.send(Protocol.setImage("http://127.0.0.1:${pics.port}/pic.jpg"))
        c2.await("state") { it.optJSONObject("image")?.optLong("rev") == 2L }
        waitFor("video files cleaned") { hostDir.list()!!.filter { it.startsWith("image-") } == listOf("image-2.jpg") }
    }

    @Test fun audioControlsExistOnlyOnAHostThatHasThem() {
        // a phone host: no audio in state, setAudio ignored
        val c = raw()
        c.send(Protocol.setAudio(enabled = false, volume = 0.1))
        c.send(Protocol.getState())
        assertFalse(c.await("state").has("audio"))

        server.stop()
        server = HostServer(hostDir, processor, 0, 0, audioControls = true)
        server.start()
        val d = raw()
        d.send(Protocol.getState())
        val first = d.await("state").getJSONObject("audio")
        assertTrue(first.getBoolean("enabled")); assertEquals(0.8, first.getDouble("volume"), 0.0)
        d.send("{\"type\":\"setAudio\",\"volume\":5}")
        assertEquals(1.0, d.await("state") { it.getJSONObject("audio").getDouble("volume") != 0.8 }.getJSONObject("audio").getDouble("volume"), 0.0)
        d.send(Protocol.setAudio(enabled = false))
        d.await("state") { !it.getJSONObject("audio").getBoolean("enabled") }
        // persisted
        server.stop()
        server = HostServer(hostDir, processor, 0, 0, audioControls = true)
        server.start()
        assertEquals(AudioState(false, 1.0), server.snapshot().audio)
        // --no-audio forces enabled false whatever is stored or asked for
        server.stop()
        server = HostServer(hostDir, processor, 0, 0, audioControls = true, audioForcedOff = true)
        server.start()
        val e = raw()
        e.send(Protocol.setAudio(enabled = true, volume = 0.4))
        val forced = e.await("state") { it.getJSONObject("audio").getDouble("volume") == 0.4 }.getJSONObject("audio")
        assertFalse(forced.getBoolean("enabled"))
    }

    @Test fun screenSharingAndSeekOnADesktopStyleHost() {
        // a phone host ignores both messages and has no screen in state
        val phone = raw()
        phone.send("{\"type\":\"setScreen\",\"active\":true}")
        phone.send("{\"type\":\"seekVideo\",\"positionMs\":5000}")
        phone.send(Protocol.getState())
        val ps = phone.await("state")
        assertFalse(ps.has("screen")); assertFalse(ps.has("displays"))

        server.stop()
        val shot = File(tmp.root, "shot.jpg").also { it.writeBytes("SCREENSHOT".toByteArray()) }
        val screens = object : ScreenSupport {
            override fun displays() = listOf(DisplayInfo(0, 3440, 1440, "Main"), DisplayInfo(1, 3024, 1964, "Built-in"))
            override fun screenshot(display: Int): File? = if (display == 1) shot else null
        }
        val video = object : VideoHandler {
            override fun probe(file: File, poster: File): VideoInfo? {
                poster.writeBytes("POSTER".toByteArray()); return VideoInfo(1280, 720, 60_000)
            }
        }
        server = HostServer(hostDir, processor, 0, 0, videoHandler = video, screenSupport = screens)
        server.start()
        val c = raw()
        c.send(Protocol.getState())
        val first = c.await("state")
        assertFalse(first.getJSONObject("screen").getBoolean("active"))
        assertEquals(2, first.getJSONArray("displays").length())
        assertEquals(3024, first.getJSONArray("displays").getJSONObject(1).getInt("w"))
        // setScreen is clamped to the display and broadcast
        c.send("{\"type\":\"setScreen\",\"active\":true,\"display\":1,\"x\":2900,\"y\":-5,\"w\":800,\"h\":20,\"fps\":500}")
        val sc = c.await("state") { it.getJSONObject("screen").getBoolean("active") }.getJSONObject("screen")
        assertEquals(1, sc.getInt("display")); assertEquals(3024 - 800, sc.getInt("x")); assertEquals(0, sc.getInt("y"))
        assertEquals(800, sc.getInt("w")); assertEquals(64, sc.getInt("h")); assertEquals(60, sc.getInt("fps"))
        // a capture failure switches sharing off and tells everyone why
        server.screenFailed("Screen capture failed: allow Screen Recording")
        assertTrue(c.await("error").getString("message").contains("Screen Recording"))
        assertFalse(c.await("state").getJSONObject("screen").getBoolean("active"))
        // screenshots for the region picker
        val ok = httpGet("/screen/1.jpg")
        assertEquals(200, ok.status); assertEquals("image/jpeg", ok.headers["content-type"])
        assertArrayEquals("SCREENSHOT".toByteArray(), ok.body)
        assertEquals(404, httpGet("/screen/0.jpg").status)
        assertEquals(404, httpGet("/screen/9.jpg").status)
        assertEquals(404, httpGet("/screen/../state.json").status)

        // seekVideo: same rev, shifted image.at, ignored for anything but a video
        c.send("{\"type\":\"seekVideo\",\"positionMs\":1000}") // no image yet: ignored
        val w = MiniWeb()
        w.routes["/clip.mp4"] = MiniWeb.Route(200, byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray() + ByteArray(64))
        web = w.start()
        c.send(Protocol.setImage("http://127.0.0.1:${w.port}/clip.mp4"))
        val img = c.await("state") { !it.isNull("image") }.getJSONObject("image")
        val before = System.currentTimeMillis()
        c.send("{\"type\":\"seekVideo\",\"positionMs\":45000}")
        val moved = c.await("state") { it.getJSONObject("image").getLong("at") != img.getLong("at") }.getJSONObject("image")
        assertEquals(img.getLong("rev"), moved.getLong("rev"))
        assertEquals("video", moved.getString("kind"))
        val at = moved.getLong("at")
        assertTrue(at >= before + 250 - 45_000 && at <= System.currentTimeMillis() + 250 - 45_000)
        c.send("{\"type\":\"seekVideo\",\"positionMs\":\"soon\"}") // ignored
        c.send(Protocol.ping()); c.await("pong")
        assertEquals(at, server.snapshot().image!!.at)
        assertEquals(200, httpGet("/image/${img.getLong("rev")}").status) // the poster is still served
    }

    // ---------------------------------------------------------------- device stats

    private fun statsOf(st: JSONObject, id: String): JSONObject? {
        val arr = st.getJSONArray("devices")
        for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i)
            if (d.getString("id") == id) return d.optJSONObject("stats")
        }
        return null
    }

    @Test fun deviceStatsRideAlongWithStateWithoutABroadcast() {
        val c = raw()
        c.hello("ipad")
        c.await("state")
        val watcher = raw()
        watcher.send(Protocol.getState())
        assertNull(statsOf(watcher.await("state"), "ipad"))

        c.send("{\"type\":\"deviceStats\",\"battery\":0.82,\"charging\":true,\"tempC\":null,\"thermal\":\"fair\"," +
            "\"fps\":28.74,\"mode\":\"STREAM\",\"uptimeS\":5400}")
        c.send(Protocol.ping()); c.await("pong") // the stats line has been handled
        watcher.send(Protocol.getState())
        val s = statsOf(watcher.await("state"), "ipad")!!
        assertEquals(0.82, s.getDouble("battery"), 1e-9)
        assertTrue(s.getBoolean("charging"))
        assertTrue(s.isNull("tempC"))
        assertEquals("fair", s.getString("thermal"))
        assertEquals(28.7, s.getDouble("fps"), 1e-9)
        assertEquals("STREAM", s.getString("mode"))
        assertEquals(5400.0, s.getDouble("uptimeS"), 1e-9)
        assertTrue(Math.abs(System.currentTimeMillis() - s.getLong("at")) < 5_000)
        assertTrue(s.isNull("stream")) // a phone host never streams

        // junk is tidied to null, never rejected
        c.send("{\"type\":\"deviceStats\",\"battery\":7,\"charging\":\"yes\",\"tempC\":9999,\"thermal\":\"melting\"," +
            "\"fps\":-1,\"mode\":\"OTHER\",\"uptimeS\":\"long\"}")
        c.send(Protocol.ping()); c.await("pong")
        watcher.send(Protocol.getState())
        val j = statsOf(watcher.await("state"), "ipad")!!
        assertEquals(1.0, j.getDouble("battery"), 0.0)
        for (k in listOf("charging", "tempC", "thermal", "fps", "mode", "uptimeS")) assertTrue(k, j.isNull(k))

        // the next real broadcast carries them too
        watcher.send(Protocol.setBrightness(0.5))
        assertNotNull(statsOf(c.await("state") { it.getDouble("brightness") == 0.5 }, "ipad"))
    }

    @Test fun addressesComeFromABridgeOnThisMachineAndRideAlongWithStats() {
        server.stop()
        server = HostServer(hostDir, processor, 0, 0, macLookup = { ip -> if (ip == "192.168.1.18") "B8:FF:61:55:72:21" else "junk" })
        server.start()
        // a socket from this machine says nothing about where the device is
        val plain = raw()
        plain.hello("local")
        plain.await("state")
        assertNull(server.snapshot(withStats = true).net["local"])

        val c = raw()
        c.send("{\"type\":\"via\",\"addr\":\"192.168.1.999\"}") // not an address
        c.send(Protocol.via("192.168.1.18"))
        c.hello("ipad")
        c.await("state")
        val other = raw()
        other.send(Protocol.via("192.168.1.8"))
        other.hello("phone")
        other.await("state")
        val net = server.snapshot(withStats = true).net
        assertEquals(NetAddr("192.168.1.18", "b8:ff:61:55:72:21"), net["ipad"])
        assertEquals(NetAddr("192.168.1.8", null), net["phone"]) // a lookup that is no address shows nothing
        assertTrue("plain snapshots skip addresses", server.snapshot().net.isEmpty())

        val w = raw()
        w.send(Protocol.getState())
        val arr = w.await("state").getJSONArray("devices")
        val byId = (0 until arr.length()).map { arr.getJSONObject(it) }.associateBy { it.getString("id") }
        assertEquals("192.168.1.18", byId["ipad"]!!.getString("ip"))
        assertEquals("b8:ff:61:55:72:21", byId["ipad"]!!.getString("mac"))
        assertEquals("192.168.1.8", byId["phone"]!!.getString("ip"))
        assertFalse(byId["phone"]!!.has("mac"))
        assertFalse(byId["local"]!!.has("ip"))

        c.close()
        waitFor("offline") { server.snapshot().device("ipad")?.online == false }
        assertNotNull("the address outlives the socket", server.snapshot(withStats = true).net["ipad"])
        w.send(Protocol.forget("ipad"))
        waitFor("forgotten") { server.snapshot().device("ipad") == null }
        assertNull(server.snapshot(withStats = true).net["ipad"])
    }

    @Test fun addressesMustBeIpv4OfAnotherMachineAndHardwareAddressesAreTidied() {
        assertEquals("192.168.1.18", NetAddr.lan("192.168.1.18"))
        for (bad in listOf(null, "", "127.0.0.1", "0.0.0.0", "1.2.3", "1.2.3.4.5", "256.1.1.1", "a.b.c.d", "1.2.3.", "fe80::1", "1.2.3.4444"))
            assertNull(bad, NetAddr.lan(bad))
        assertEquals("5c:0a:5b:49:93:19", NetAddr.mac("5C:A:5b:49:93:19"))
        assertEquals("b8:ff:61:55:72:21", NetAddr.mac("b8-ff-61-55-72-21"))
        for (bad in listOf(null, "", "(incomplete)", "1:2:3:4:5", "1:2:3:4:5:6:7", "gg:00:00:00:00:00", "123:0:0:0:0:0", "ff:ff:ff:ff:ff:ff", "0:0:0:0:0:0"))
            assertNull(bad, NetAddr.mac(bad))
    }

    @Test fun deviceStatsBeforeHelloAreIgnoredAndForgetDropsThem() {
        val anon = raw()
        anon.send("{\"type\":\"deviceStats\",\"battery\":0.5}")
        anon.send(Protocol.ping()); anon.await("pong")
        assertTrue(server.snapshot(withStats = true).stats.isEmpty())

        val c = raw()
        c.hello("gone")
        c.await("state")
        c.send("{\"type\":\"deviceStats\",\"battery\":0.5}")
        c.send(Protocol.ping()); c.await("pong")
        assertEquals(0.5, server.snapshot(withStats = true).stats["gone"]!!.battery!!, 0.0)
        assertTrue("plain snapshots skip stats", server.snapshot().stats.isEmpty())
        c.close()
        waitFor("offline") { server.snapshot().device("gone")?.online == false }
        assertNotNull("stats outlive the socket", server.snapshot(withStats = true).stats["gone"])
        val w = raw()
        w.send(Protocol.forget("gone"))
        waitFor("forgotten") { server.snapshot().device("gone") == null }
        assertTrue(server.snapshot(withStats = true).stats.isEmpty())
    }

    @Test fun streamNumbersAreMergedIntoStats() {
        server.streamNumbers = { id -> if (id == "tv") StreamNumbers(2, 29.96, 30, 1, 0) else null }
        val c = raw()
        c.hello("tv")
        val s = statsOf(c.await("state"), "tv")!!
        assertTrue("no report yet", s.isNull("battery") && s.isNull("at"))
        val st = s.getJSONObject("stream")
        assertEquals(2, st.getInt("level"))
        assertEquals(30.0, st.getDouble("fps"), 1e-9)
        assertEquals(30, st.getInt("shown"))
        assertEquals(1, st.getInt("late"))
        assertEquals(0, st.getInt("dropped"))

        server.streamNumbers = { throw IllegalStateException("stream server gone") }
        c.send(Protocol.getState())
        assertNull("a failing provider never breaks state", statsOf(c.await("state"), "tv"))
    }

    // ---------------------------------------------------------------- tilt and camera turn

    private fun tiltOf(c: RawClient): JSONObject? {
        c.send(Protocol.getState())
        return c.await("state").optJSONObject("tilt")
    }

    @Test fun senseGravityBecomesTiltAndIsNeverForwarded() {
        val other = raw()
        other.hello("other")
        other.await("state")
        val cam = raw()
        cam.send(Tilt.encode(Vec3(0.0, 9.8, 0.0))) // before hello: ignored
        cam.send(Protocol.getState())
        assertTrue(cam.await("state").isNull("tilt"))
        cam.hello("cam")
        cam.await("state")
        // leaning back 30°; fields an older client still sends are ignored
        cam.send(
            "{\"type\":\"sense\",\"status\":\"ok\",\"hfov\":60,\"vfov\":45," +
                "\"faces\":[{\"x\":0.4,\"y\":0.4,\"w\":0.1,\"h\":0.2}],\"gravity\":[0,8.487,-4.9]}"
        )
        val tilt = tiltOf(cam)!!
        assertEquals(30.0, tilt.getDouble("deg"), 0.1)
        val down = tilt.getJSONArray("down")
        assertEquals(0.0, down.getDouble(0), 1e-6)
        assertEquals(Math.cos(Math.toRadians(30.0)), down.getDouble(1), 1e-3)
        assertEquals(-0.5, down.getDouble(2), 1e-3)
        // nobody is sent a `sense`, and gravity alone broadcasts nothing
        val rev = server.snapshot().rev
        other.send(Protocol.ping())
        while (true) {
            val o = other.readJson() ?: throw AssertionError("socket closed")
            if (o.getString("type") == "pong") break
            assertEquals("state", o.getString("type"))
            assertTrue(o.getLong("rev") <= rev)
        }
        assertEquals(rev, server.snapshot().rev)
        // invalid or null gravity means this device no longer reports any
        cam.send("{\"type\":\"sense\",\"gravity\":[0,99,0]}")
        assertNull(tiltOf(cam))
        cam.send(Tilt.encode(Vec3(0.0, 9.8, 0.0)))
        assertEquals(0.0, tiltOf(cam)!!.getDouble("deg"), 1e-9)
        cam.send(Tilt.encode(null))
        assertNull(tiltOf(cam))
    }

    @Test fun senseIsRateLimitedPerSocket() {
        val cam = raw()
        cam.hello("cam")
        cam.await("state")
        repeat(Tilt.MAX_PER_SECOND) { cam.send(Tilt.encode(Vec3(0.0, 9.8, 0.0))) }
        repeat(12) { cam.send(Tilt.encode(Vec3(0.0, 0.0, -9.8))) } // dropped
        assertEquals(0.0, tiltOf(cam)!!.getDouble("deg"), 1e-9)
    }

    @Test fun removedSensingMessagesAndFieldsAreIgnored() {
        val c = raw()
        c.hello("old")
        val rev = c.await("state").getLong("rev")
        c.send("{\"type\":\"watchSense\",\"on\":true}")
        c.send("{\"type\":\"calibrate\",\"step\":\"centre\",\"distanceMm\":1500}")
        c.send("{\"type\":\"calibrate\",\"action\":\"finish\"}")
        c.send("{\"type\":\"calibrate\",\"action\":\"reset\"}")
        c.send("{\"type\":\"setEffects\",\"audience\":true}")
        c.send(Tilt.encode(Vec3(0.0, 9.8, 0.0)))
        // no reply, no error, no state change
        c.send(Protocol.ping())
        assertEquals("pong", c.readJson()!!.getString("type"))
        c.send(Protocol.getState())
        val st = c.await("state")
        assertEquals(rev, st.getLong("rev"))
        assertFalse(st.has("calibration"))
        assertFalse(st.getJSONObject("effects").has("audience"))
    }

    @Test fun setCamerasWorksWithoutHelloIsValidatedBroadcastOnChangeAndPersisted() {
        val a = TestFrame("a").start()
        assertFalse(a.awaitState { it.device("a") != null }.cameras) // off by default
        val c = raw() // never says hello
        c.send(Protocol.getState())
        assertFalse(c.await("state").getBoolean("cameras"))
        // non-boolean `on` is ignored
        c.send("{\"type\":\"setCameras\",\"on\":\"true\"}")
        c.send("{\"type\":\"setCameras\",\"on\":1}")
        c.send("{\"type\":\"setCameras\"}")
        c.send(Protocol.ping()); c.await("pong")
        assertFalse(server.snapshot().cameras)
        val rev = server.snapshot().rev
        c.send(Protocol.setCameras(true))
        assertTrue(c.await("state") { it.getBoolean("cameras") }.getLong("rev") > rev)
        assertTrue(a.awaitState("cameras on") { it.cameras }.cameras)
        // unchanged: no broadcast
        c.send(Protocol.setCameras(true))
        c.send(Protocol.ping())
        val next = c.readJson()!!
        assertEquals("pong", next.getString("type"))
        // persisted across a restart
        a.close(); server.stop(); server = newServer(); server.start()
        assertTrue(server.snapshot().cameras)
        val d = raw()
        d.send(Protocol.setCameras(false))
        assertFalse(d.await("state").getBoolean("cameras"))
        assertFalse(server.snapshot().cameras)
    }

    // ---------------------------------------------------------------- chimes (v5)

    @Test fun setChimesWorksWithoutHelloIsValidatedClampedBroadcastAndPersisted() {
        val c = raw() // never says hello
        c.send(Protocol.getState())
        val first = c.await("state").getJSONObject("chimes")
        assertFalse(first.getBoolean("on"))
        assertEquals(0.6, first.getDouble("volume"), 0.0)
        // invalid values are ignored: no change, no broadcast
        c.send("{\"type\":\"setChimes\",\"on\":\"true\",\"volume\":\"loud\"}")
        c.send("{\"type\":\"setChimes\"}")
        c.send(Protocol.ping())
        assertEquals("pong", c.readJson()!!.getString("type"))
        assertEquals(ChimeSettings(), server.snapshot().chimes)
        c.send(Protocol.setChimes(on = true, volume = 2.5))
        val st = c.await("state").getJSONObject("chimes")
        assertTrue(st.getBoolean("on"))
        assertEquals(1.0, st.getDouble("volume"), 0.0)
        c.send(Protocol.setChimes(volume = 0.3))
        assertEquals(0.3, c.await("state").getJSONObject("chimes").getDouble("volume"), 0.0)
        // unchanged: no broadcast
        c.send(Protocol.setChimes(on = true))
        c.send(Protocol.ping())
        assertEquals("pong", c.readJson()!!.getString("type"))
        server.stop(); server = newServer(); server.start()
        assertEquals(ChimeSettings(true, 0.3), server.snapshot().chimes)
    }

    @Test fun chimeNowReachesEverySocketAndIsRateLimitedPerSocket() {
        val listener = raw() // never says hello, still gets the event
        listener.send(Protocol.ping()); listener.await("pong")
        val sender = raw()
        // no players yet: no event
        sender.send(Protocol.chimeNow())
        sender.send(Protocol.ping())
        while (true) {
            val o = sender.readJson()!!
            assertFalse(o.getString("type") == "chime")
            if (o.getString("type") == "pong") break
        }
        val other = raw()
        other.hello("phone")
        other.await("state") { st -> st.getJSONArray("devices").length() == 1 }
        val before = System.currentTimeMillis()
        other.send(Protocol.chimeNow())
        other.send(Protocol.chimeNow()) // within 10 s: ignored
        other.send(Protocol.ping())
        val chimes = ArrayList<JSONObject>()
        while (true) {
            val o = other.readJson()!!
            if (o.getString("type") == "chime") chimes.add(o)
            if (o.getString("type") == "pong") break
        }
        assertEquals(1, chimes.size)
        val e = Chimes.decodeEvent(chimes[0])!!
        assertEquals(listOf("phone"), e.players)
        assertTrue(e.at - 1500 in before..System.currentTimeMillis())
        assertEquals(0.6, e.volume, 0.0)
        val hour = Chimes.hour12(Chimes.localHour(e.at - 1500, java.util.TimeZone.getDefault().getOffset(e.at) / 60_000))
        assertEquals(Chimes.hourNotes(hour), e.notes)
        assertEquals(64 + hour * 4, e.notes.size)
        assertEquals(hour * 4, e.notes.count { it.hour })
        // the wire form carries the v5 note fields
        val n0 = chimes[0].getJSONArray("notes").getJSONObject(0)
        assertEquals(setOf("voice", "hz", "t", "hour"), n0.keys().asSequence().toSet())
        // the listener got it too; the first sender's earlier (no-player) request did not use up its allowance
        assertEquals(e, Chimes.decodeEvent(listener.await("chime"))!!)
        sender.send(Protocol.chimeNow())
        sender.await("chime")
    }

    @Test fun frameClientDeliversChimeEvents() {
        val got = LinkedBlockingQueue<ChimeEvent>()
        val client = FrameClient(object : HostLocator {
            override fun candidates() = listOf(HostAddress(loopback, server.controlPort))
        }, object : FrameClient.Listener {
            override fun onConnected(host: HostAddress) {}
            override fun onDisconnected() {}
            override fun onState(state: WallState) {}
            override fun onError(message: String) {}
            override fun onChime(event: ChimeEvent) { got.put(event) }
        }, pingIntervalMs = 100, backoffScale = 0.05)
        client.setHello(Protocol.hello(Hello("droid", "droid", "android", 240, 432, 30.0, 54.0)))
        client.start()
        closeables.add(AutoCloseable { client.stop() })
        waitFor("online") { server.snapshot().device("droid")?.online == true }
        client.send(Protocol.chimeNow())
        val e = got.poll(5, TimeUnit.SECONDS)!!
        assertEquals(listOf("droid"), e.players)
        assertEquals(Chimes.notesOf(e, "droid"), e.notes) // the only player plays all four voices
        assertEquals(setOf(0, 1, 2, 3), e.notes.map { it.voice }.toSet())
    }

    @Test fun hostChimesAutomaticallyAtTheQuarterBoundary() {
        val tz = 60
        // local 12:15 on some day; the fake clock starts 3 s before the event is due
        val boundary = 20_000L * 24 * 3_600_000 + (11 * 60 + 15) * 60_000L
        val start = System.currentTimeMillis()
        val base = boundary - Chimes.LEAD_MS - 3_000
        server.stop()
        server = HostServer(
            tmp.newFolder("host2"), processor, 0, 0, 15_000,
            wallClock = { base + (System.currentTimeMillis() - start) }, tzOffsetMin = { tz }
        )
        server.start()
        val c = raw()
        c.hello("phone")
        c.send(Protocol.setChimes(on = true, volume = 0.5))
        c.await("state") { it.getJSONObject("chimes").getBoolean("on") }
        val o = c.await("chime")
        val received = base + (System.currentTimeMillis() - start)
        val e = Chimes.decodeEvent(o)!!
        assertEquals(boundary, e.at)
        assertEquals(Chimes.notes(1), e.notes)
        assertEquals(16, e.notes.size)
        assertEquals(listOf(415.30, 329.63, 246.94, 329.63), e.notes.take(4).map { it.hz })
        assertEquals(0.5, e.volume, 0.0)
        assertEquals(listOf("phone"), e.players)
        // broadcast about 1500 ms ahead of `at`
        assertTrue("sent ${boundary - received} ms ahead", boundary - received in 1_000..1_600)
    }

    @Test fun mutedDeviceIsLeftOutOfChimePlayers() {
        val a = raw()
        a.hello("a")
        val b = raw()
        b.hello("b")
        a.await("state") { st -> st.getJSONArray("devices").length() == 2 }
        // non-boolean is ignored
        a.send("{\"type\":\"setDevice\",\"id\":\"b\",\"chimes\":\"false\"}")
        a.send("{\"type\":\"setDevice\",\"id\":\"b\",\"chimes\":0}")
        a.send(Protocol.ping())
        a.await("pong")
        assertTrue(server.snapshot().device("b")!!.chimes)
        a.send(Protocol.setDevice("b", chimes = false))
        a.await("state") { s ->
            val arr = s.getJSONArray("devices")
            (0 until arr.length()).map { arr.getJSONObject(it) }.any { it.getString("id") == "b" && !it.getBoolean("chimes") }
        }
        assertTrue(server.snapshot().device("a")!!.chimes)
        assertFalse(server.snapshot().device("b")!!.chimes)
        a.send(Protocol.chimeNow())
        val e = Chimes.decodeEvent(b.await("chime"))!!
        assertEquals(listOf("a"), e.players)
        assertEquals(e.notes, Chimes.notesOf(e, "a")) // the one remaining player covers every voice
        assertTrue(Chimes.notesOf(e, "b").isEmpty())

        // persisted with the device
        server.stop()
        server = newServer()
        server.start()
        assertFalse(server.snapshot().device("b")!!.chimes)
        assertTrue(server.snapshot().device("a")!!.chimes)
    }
}
