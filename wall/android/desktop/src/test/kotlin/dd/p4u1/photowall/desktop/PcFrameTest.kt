package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.AccessUnitSplitter
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.StreamInfo
import dd.p4u1.photowall.core.StreamPacket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.nio.ByteBuffer

class PcFrameTest {
    @get:Rule val tmp = TemporaryFolder()

    private var host: HostServer? = null
    private var web: WebFrameServer? = null

    @After fun tearDown() {
        web?.stop()
        host?.stop()
    }

    // ---- WebSocket

    @Test fun acceptKeyIsTheRfcsExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocket.accept("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test fun headersAndUpgradeKey() {
        val h = WebSocket.headers("GET /ws/control HTTP/1.1\r\nHost: mac:47804\r\nUpgrade: WebSocket\r\nSec-WebSocket-Key: abc==\r\n\r\n")
        assertEquals("mac:47804", h["host"])
        assertEquals("abc==", WebSocket.key(h))
        assertNull(WebSocket.key(h - "upgrade"))
        assertNull(WebSocket.key(h - "sec-websocket-key"))
    }

    @Test fun framesCarryTheirLengthInThreeSizes() {
        assertArrayEquals(byteArrayOf(0x81.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()), WebSocket.frame(WebSocket.TEXT, "hi".toByteArray()))
        val mid = WebSocket.frame(WebSocket.BINARY, ByteArray(300))
        assertEquals(304, mid.size)
        assertEquals(126, mid[1].toInt())
        assertEquals(300, ((mid[2].toInt() and 0xFF) shl 8) or (mid[3].toInt() and 0xFF))
        val big = WebSocket.frame(WebSocket.BINARY, ByteArray(70_000))
        assertEquals(70_010, big.size)
        assertEquals(127, big[1].toInt())
        assertEquals(70_000, ByteBuffer.wrap(big, 2, 8).long.toInt())
    }

    /** A frame as a browser sends it: masked. */
    private fun masked(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val mask = byteArrayOf(1, 2, 3, 4)
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0) or opcode)
        if (payload.size < 126) {
            out.write(0x80 or payload.size)
        } else {
            out.write(0x80 or 126); out.write(payload.size ushr 8); out.write(payload.size and 0xFF)
        }
        out.write(mask)
        for (i in payload.indices) out.write(payload[i].toInt() xor mask[i and 3].toInt())
        return out.toByteArray()
    }

    @Test fun readerUnmasksAndJoinsFragments() {
        val bytes = masked(WebSocket.TEXT, "hello".toByteArray()) +
            masked(WebSocket.TEXT, "a".repeat(200).toByteArray()) +
            masked(WebSocket.TEXT, "one ".toByteArray(), fin = false) + masked(WebSocket.PING, "p".toByteArray()) +
            masked(0, "two".toByteArray()) + masked(WebSocket.CLOSE, ByteArray(0))
        val r = WebSocket.Reader(ByteArrayInputStream(bytes))
        assertEquals("hello", r.next()!!.text)
        assertEquals(200, r.next()!!.text.length)
        assertEquals(WebSocket.PING, r.next()!!.opcode)
        assertEquals("one two", r.next()!!.text)
        assertEquals(WebSocket.CLOSE, r.next()!!.opcode)
        assertNull(r.next())
    }

    @Test fun readerRefusesUnmaskedAndOversizedFrames() {
        fun fails(bytes: ByteArray) = try {
            WebSocket.Reader(ByteArrayInputStream(bytes)).next(); false
        } catch (e: java.io.IOException) {
            true
        }
        assertTrue(fails(WebSocket.frame(WebSocket.TEXT, "hi".toByteArray())))
        // a 64-bit length far past the limit
        assertTrue(fails(byteArrayOf(0x82.toByte(), 0xFF.toByte(), 0, 0, 0, 0, 0x10, 0, 0, 0, 1, 2, 3, 4)))
        assertTrue(fails(masked(0, "orphan".toByteArray())))
    }

    // ---- bridge rules

    @Test fun onlyThisServersOwnPagesMayOpenABridge() {
        assertTrue(PcBridge.sameOrigin("http://192.168.1.5:47804", "192.168.1.5:47804"))
        assertFalse(PcBridge.sameOrigin("http://evil.example", "192.168.1.5:47804"))
        assertFalse(PcBridge.sameOrigin("https://192.168.1.5:47804", "192.168.1.5:47804"))
        assertFalse(PcBridge.sameOrigin(null, "192.168.1.5:47804"))
        assertFalse(PcBridge.sameOrigin("http://", ""))
    }

    @Test fun pagesMessagesBecomeLinesAndAStreamBridgeTakesOnlyStats() {
        val stats = """{"type":"streamStats","shown":60,"late":0,"dropped":0,"queue":0}"""
        val bytes = masked(WebSocket.TEXT, stats.toByteArray()) + masked(WebSocket.TEXT, """{"type":"setMode","mode":"arrange"}""".toByteArray()) +
            masked(WebSocket.TEXT, "two\nlines".toByteArray()) + masked(WebSocket.PING, "x".toByteArray()) + masked(WebSocket.CLOSE, ByteArray(0)) +
            masked(WebSocket.TEXT, "after close".toByteArray())
        val toPage = ByteArrayOutputStream()
        val toHost = ByteArrayOutputStream()
        PcBridge.fromPage(WebSocket.Reader(ByteArrayInputStream(bytes)), WebSocket.Writer(toPage), toHost, statsOnly = true)
        assertEquals(stats + "\n", toHost.toString("UTF-8"))
        assertArrayEquals(WebSocket.frame(WebSocket.PONG, "x".toByteArray()), toPage.toByteArray())

        val all = ByteArrayOutputStream()
        PcBridge.fromPage(WebSocket.Reader(ByteArrayInputStream(bytes)), WebSocket.Writer(ByteArrayOutputStream()), all, statsOnly = false)
        assertEquals(stats + "\n" + """{"type":"setMode","mode":"arrange"}""" + "\n", all.toString("UTF-8"))
    }

    // ---- fragmented MP4

    private fun au(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (n in nals) { out.write(byteArrayOf(0, 0, 0, 1)); out.write(n) }
        return out.toByteArray()
    }

    private val aud = byteArrayOf(0x09, 0x10)
    private val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0x55)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    private val idr = byteArrayOf(0x65, 1, 2, 3)
    private val slice = byteArrayOf(0x41, 9, 8)

    private fun key(pts: Long, s: ByteArray = sps) = StreamPacket(pts, true, au(aud, s, pps, idr))
    private fun delta(pts: Long) = StreamPacket(pts, false, au(aud, slice))

    @Test fun nalsAreSplitAtBothStartCodesAndSamplesLeaveParameterSetsOut() {
        val bytes = byteArrayOf(0, 0, 0, 1) + aud + byteArrayOf(0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + idr
        val nals = Fmp4.nals(bytes)
        assertEquals(listOf(9, 7, 5), nals.map { Fmp4.type(it) })
        assertArrayEquals(sps, nals[1])
        assertArrayEquals(byteArrayOf(0, 0, 0, 4) + idr, Fmp4.sample(nals))
        assertEquals("avc1.42c01f", Fmp4.codec(sps))
        assertTrue(Fmp4.nals(byteArrayOf(1, 2, 3)).isEmpty())
    }

    /** The boxes at the top level of [b]: type to body. */
    private fun boxes(b: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        var i = 0
        while (i + 8 <= b.size) {
            val size = ByteBuffer.wrap(b, i, 4).int
            assertTrue("box size $size", size >= 8 && i + size <= b.size)
            out.add(String(b, i + 4, 4, Charsets.ISO_8859_1) to b.copyOfRange(i + 8, i + size))
            i += size
        }
        assertEquals(b.size, i)
        return out
    }

    @Test fun segmentPointsAtItsSampleAndCarriesItsTime() {
        val sample = Fmp4.sample(listOf(idr))
        val seg = Fmp4.segment(7, 5_000_000_000L, 17, true, sample)
        val top = boxes(seg)
        assertEquals(listOf("moof", "mdat"), top.map { it.first })
        assertArrayEquals(sample, top[1].second)
        val moof = boxes(top[0].second)
        assertEquals(listOf("mfhd", "traf"), moof.map { it.first })
        assertEquals(7, ByteBuffer.wrap(moof[0].second, 4, 4).int)
        val traf = boxes(moof[1].second).toMap()
        assertEquals(5_000_000_000L, ByteBuffer.wrap(traf["tfdt"]!!, 4, 8).long)
        val trun = ByteBuffer.wrap(traf["trun"]!!)
        assertEquals(0x000701, trun.getInt(0))
        assertEquals(1, trun.getInt(4))
        // the data offset counts from the start of the moof to the sample inside the mdat
        assertEquals(seg.size - sample.size, trun.getInt(8))
        assertEquals(17, trun.getInt(12))
        assertEquals(sample.size, trun.getInt(16))
        assertEquals(0x02000000, trun.getInt(20))
        val other = boxes(boxes(boxes(Fmp4.segment(8, 0, 17, false, sample))[0].second)[1].second).toMap()
        assertEquals(0x01010000, ByteBuffer.wrap(other["trun"]!!).getInt(20))
    }

    @Test fun initSegmentHoldsTheParameterSets() {
        val init = Fmp4.init(1280, 720, sps, pps)
        assertEquals(listOf("ftyp", "moov"), boxes(init).map { it.first })
        assertEquals(listOf("mvhd", "trak", "mvex"), boxes(boxes(init)[1].second).map { it.first })
        val text = String(init, Charsets.ISO_8859_1)
        val at = text.indexOf("avcC")
        assertTrue(at > 0)
        assertArrayEquals(byteArrayOf(1, 0x42, 0xC0.toByte(), 0x1F, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte()) + sps +
            byteArrayOf(1, 0, pps.size.toByte()) + pps, init.copyOfRange(at + 4, at + 4 + 8 + sps.size + 3 + pps.size))
    }

    private fun kinds(out: List<Fmp4Stream.Out>) = out.joinToString("") { if (it is Fmp4Stream.Out.Text) "T" else "B" }
    private fun time(o: Fmp4Stream.Out): Long {
        val traf = boxes(boxes(boxes((o as Fmp4Stream.Out.Binary).bytes)[0].second)[1].second).toMap()
        return ByteBuffer.wrap(traf["tfdt"]!!, 4, 8).long
    }
    private fun duration(o: Fmp4Stream.Out): Int {
        val traf = boxes(boxes(boxes((o as Fmp4Stream.Out.Binary).bytes)[0].second)[1].second).toMap()
        return ByteBuffer.wrap(traf["trun"]!!).getInt(12)
    }

    @Test fun streamStartsAtAKeyframeAndEachFrameLastsUntilTheNext() {
        val m = Fmp4Stream(1280, 720, 60)
        assertTrue(m.push(delta(900)).isEmpty()) // nothing before a keyframe
        val start = m.push(key(1000))
        assertEquals("TB", kinds(start))
        val init = JSONObject((start[0] as Fmp4Stream.Out.Text).json)
        assertEquals("init", init.getString("type"))
        assertEquals("avc1.42c01f", init.getString("codec"))
        assertEquals(1000L, init.getLong("base"))
        assertEquals("ftyp", String((start[1] as Fmp4Stream.Out.Binary).bytes, 4, 4, Charsets.ISO_8859_1))
        // the keyframe goes out when the next frame says how long it lasts
        val a = m.push(delta(1017))
        assertEquals("B", kinds(a))
        assertEquals(0L, time(a[0])); assertEquals(17, duration(a[0]))
        // a skipped frame leaves no hole: the one before it simply lasts longer
        val b = m.push(delta(1050))
        assertEquals(17L, time(b[0])); assertEquals(33, duration(b[0]))
        assertEquals("B", kinds(m.push(key(1067))))
    }

    @Test fun streamStartsOverAfterAGapOrANewPictureFormat() {
        val m = Fmp4Stream(1280, 720, 60)
        m.push(key(1000)); m.push(delta(1017))
        // the encoder was restarted (arrange mode): the last frame goes out, then nothing until a keyframe
        val gap = m.push(delta(9000))
        assertEquals("B", kinds(gap))
        assertEquals(17L, time(gap[0])); assertEquals(16, duration(gap[0]))
        assertTrue(m.push(delta(9017)).isEmpty())
        val again = m.push(key(9034))
        assertEquals("TB", kinds(again))
        assertEquals(9034L, JSONObject((again[0] as Fmp4Stream.Out.Text).json).getLong("base"))
        // a different SPS needs a new init segment even though the times follow on
        val other = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0x11)
        val changed = m.push(key(9051, other))
        assertEquals("BTB", kinds(changed))
        assertEquals("avc1.640028", JSONObject((changed[1] as Fmp4Stream.Out.Text).json).getString("codec"))
        // time running backwards also starts over
        assertEquals("BTB", kinds(m.push(key(5000, other))))
    }

    @Test fun realEncoderOutputBecomesAFileFfprobeCanRead() {
        val tools = Tools(audio = false)
        assumeTrue(tools.haveFfmpeg && tools.haveFfprobe)
        val h264 = File(tmp.root, "in.h264")
        val encode = ProcessBuilder(
            tools.ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=30", "-frames:v", "45",
            "-c:v", "libx264", "-profile:v", "baseline", "-tune", "zerolatency", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "15",
            "-x264-params", "repeat-headers=1", "-bsf:v", "h264_metadata=aud=insert", "-f", "h264", h264.path
        ).inheritIO().start()
        assertEquals(0, encode.waitFor())
        val mux = Fmp4Stream(320, 240, 30)
        val mp4 = ByteArrayOutputStream()
        var n = 0
        var inits = 0
        val splitter = AccessUnitSplitter { data, key ->
            for (o in mux.push(StreamPacket(1_797_000_000_000L + n * 1000L / 30, key, data))) {
                if (o is Fmp4Stream.Out.Binary) mp4.write(o.bytes) else inits++
            }
            n++
        }
        val bytes = h264.readBytes()
        splitter.feed(bytes, 0, bytes.size)
        splitter.flush()
        assertEquals(45, n)
        assertEquals(1, inits)
        val file = File(tmp.root, "out.mp4")
        file.writeBytes(mp4.toByteArray())
        val probe = tools.run(
            listOf(tools.ffprobe, "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries",
                "stream=codec_name,width,height,nb_read_frames", "-of", "default=nw=1", file.path), 30
        ) ?: ""
        assertTrue(probe, probe.contains("codec_name=h264"))
        assertTrue(probe, probe.contains("width=320") && probe.contains("height=240"))
        // every frame but the last, which waits for a successor that never comes
        assertTrue(probe, probe.contains("nb_read_frames=44"))
    }

    // ---- the page and the bridge against a real host

    @Test fun pageIsOneKotlinSafeDocument() {
        val p = PcFrame.page
        assertTrue(p.startsWith("<!DOCTYPE html>"))
        assertFalse(p.contains('$'))
        for (needed in listOf("/ws/control", "/ws/stream?id=", "MediaSource", "moveDevice", "setDevice", "setBrightness", "setEffects",
            "setView", "setImage", "forget", "streamStats", "setMode")) {
            assertTrue("page lacks $needed", p.contains(needed))
        }
    }

    private fun start(): Int {
        val h = HostServer(tmp.newFolder(), DesktopImageProcessor(), 0, 0, stream = StreamInfo(47803, 60))
        val scene = Scene(Tools(audio = false))
        scene.server = h
        h.start()
        host = h
        // no stream server in this test: port 1 refuses the connection
        val w = WebFrameServer(scene, h.controlPort, 0, 1)
        w.start()
        web = w
        return w.boundPort
    }

    private fun readHead(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (!out.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
        }
        return out.toString("ISO-8859-1")
    }

    private fun upgrade(port: Int, path: String, origin: String?): Pair<Socket, String> {
        val s = Socket("127.0.0.1", port)
        s.soTimeout = 5000
        val req = "GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n" +
            (if (origin != null) "Origin: $origin\r\n" else "") + "\r\n"
        s.getOutputStream().write(req.toByteArray())
        s.getOutputStream().flush()
        return s to readHead(s.getInputStream())
    }

    /** The next unmasked text frame from the server. */
    private fun text(input: InputStream): String {
        assertEquals(0x81, input.read())
        var len = input.read()
        if (len == 126) len = (input.read() shl 8) or input.read()
        else if (len == 127) { var l = 0L; for (i in 0 until 8) l = (l shl 8) or input.read().toLong(); len = l.toInt() }
        val data = ByteArray(len)
        var off = 0
        while (off < len) off += input.read(data, off, len - off)
        return String(data, Charsets.UTF_8)
    }

    @Test fun aPageBecomesAFrameThroughTheControlBridge() {
        val port = start()
        val page = java.net.URL("http://127.0.0.1:$port/pc").readText()
        assertEquals(PcFrame.page, page)

        val (s, head) = upgrade(port, "/ws/control", "http://127.0.0.1:$port")
        assertTrue(head, head.startsWith("HTTP/1.1 101"))
        assertTrue(head.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
        val hello = """{"type":"hello","id":"pc-1","name":"PC (web)","platform":"web","widthPx":1920,"heightPx":1080,"widthMm":508.0,"heightMm":285.75}"""
        s.getOutputStream().write(masked(WebSocket.TEXT, hello.toByteArray()))
        s.getOutputStream().flush()
        val state = JSONObject(text(s.getInputStream()))
        assertEquals("state", state.getString("type"))
        val dev = host!!.snapshot().device("pc-1")!!
        assertTrue(dev.online)
        assertEquals("web", dev.platform)
        assertEquals(1920, dev.widthPx)
        assertEquals(1, web!!.bridgeCount())

        // closing the page takes the device offline and frees the bridge
        s.close()
        val until = System.currentTimeMillis() + 5000
        while (web!!.bridgeCount() != 0 || host!!.snapshot().device("pc-1")?.online == true) {
            assertTrue("bridge still open", System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }

    @Test fun bridgesRefuseOtherSitesPlainRequestsAndBadIds() {
        val port = start()
        val (a, other) = upgrade(port, "/ws/control", "http://evil.example")
        assertTrue(other, other.startsWith("HTTP/1.1 403"))
        a.close()
        val (b, none) = upgrade(port, "/ws/control", null)
        assertTrue(none, none.startsWith("HTTP/1.1 403"))
        b.close()
        val (c, bad) = upgrade(port, "/ws/stream?id=bad%20id", "http://127.0.0.1:$port")
        assertTrue(bad, bad.startsWith("HTTP/1.1 400"))
        c.close()
        val plain = java.net.URL("http://127.0.0.1:$port/ws/control").openConnection() as java.net.HttpURLConnection
        assertEquals(400, plain.responseCode)
        assertEquals(0, web!!.bridgeCount())
    }
}
