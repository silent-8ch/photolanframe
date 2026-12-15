package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class StreamTest {
    // ------------------------------------------------------------ handshake + state

    @Test fun helloAndInfoLines() {
        val hello = StreamProtocol.hello("abc-123")
        assertFalse(hello.contains("\n"))
        assertEquals("streamHello", JSONObject(hello).getString("type"))
        assertEquals("abc-123", StreamProtocol.parseHello(hello))
        assertNull(StreamProtocol.parseHello("{\"type\":\"streamHello\"}"))
        assertNull(StreamProtocol.parseHello("{\"type\":\"streamHello\",\"id\":\"\"}"))
        assertNull(StreamProtocol.parseHello("{\"type\":\"hello\",\"id\":\"x\"}"))
        assertNull(StreamProtocol.parseHello("garbage"))
        assertNull(StreamProtocol.parseHello(StreamProtocol.hello("x".repeat(65))))

        val info = StreamProtocol.info(720, 1280, 60)
        assertArrayEquals(intArrayOf(720, 1280, 60), StreamProtocol.parseInfo(info))
        assertArrayEquals(intArrayOf(720, 1280, 60), StreamProtocol.parseInfo("{\"type\":\"streamInfo\",\"width\":720,\"height\":1280}"))
        assertNull(StreamProtocol.parseInfo("{\"type\":\"streamInfo\",\"width\":0,\"height\":1280,\"fps\":60}"))
        assertNull(StreamProtocol.parseInfo("{\"type\":\"streamInfo\",\"width\":720,\"height\":99999,\"fps\":60}"))
        assertNull(StreamProtocol.parseInfo("{\"type\":\"state\"}"))
    }

    @Test fun stateAdvertisesTheStreamOnlyWhenPresent() {
        val base = WallState(1, Mode.PHOTO, 1.0, null, emptyList())
        assertFalse(JSONObject(Protocol.encodeState(base)).has("stream"))
        assertNull(Protocol.decodeState(Protocol.parse(Protocol.encodeState(base))!!)!!.stream)
        val line = Protocol.encodeState(base.copy(stream = StreamInfo(47803, 60)))
        assertEquals(47803, JSONObject(line).getJSONObject("stream").getInt("port"))
        assertEquals(StreamInfo(47803, 60), Protocol.decodeState(Protocol.parse(line)!!)!!.stream)
        assertNull(StreamProtocol.decodeStream(JSONObject("{\"port\":0,\"fps\":60}")))
        assertNull(StreamProtocol.decodeStream(JSONObject("{\"fps\":60}")))
        assertEquals(StreamInfo(5000, 60), StreamProtocol.decodeStream(JSONObject("{\"port\":5000}")))
    }

    // ------------------------------------------------------------ size and bitrate

    @Test fun renderSizeCapsAt1280AndRoundsDownToEven() {
        assertEquals(Pair(240, 432), StreamProtocol.renderSize(240, 432))       // Jelly Pro: unchanged
        assertEquals(Pair(720, 1280), StreamProtocol.renderSize(720, 1280))     // Moto X
        assertEquals(Pair(1280, 720), StreamProtocol.renderSize(1280, 720))
        assertEquals(Pair(590, 1280), StreamProtocol.renderSize(1440, 3120))    // Pixel 6 Pro: 590.77 -> 590
        assertEquals(Pair(576, 1280), StreamProtocol.renderSize(1080, 2400))
        assertEquals(Pair(522, 1280), StreamProtocol.renderSize(1080, 2640))    // Flip3: 523.6 -> 523 -> 522
        assertEquals(Pair(640, 1136), StreamProtocol.renderSize(640, 1136))
        assertEquals(Pair(1280, 590), StreamProtocol.renderSize(3120, 1440))
        assertEquals(Pair(432, 240), StreamProtocol.renderSize(433, 241))       // odd sizes round down
        assertEquals(Pair(16, 16), StreamProtocol.renderSize(3, 9))             // minimum
        assertEquals(Pair(16, 1280), StreamProtocol.renderSize(10, 100000))
    }

    @Test fun bitrateScalesWithPixelsWithAFloor() {
        assertEquals(2_000_000, StreamProtocol.bitrate(1280, 720))
        assertEquals(2_000_000, StreamProtocol.bitrate(720, 1280))
        assertEquals(1_000_000, StreamProtocol.bitrate(640, 720))
        assertEquals(300_000, StreamProtocol.bitrate(240, 432))
        assertEquals(300_000, StreamProtocol.bitrate(16, 16))
    }

    // ------------------------------------------------------------ packets

    @Test fun packetFramingRoundTripsBetweenBothEnds() {
        val out = ByteArrayOutputStream()
        val header = ByteArray(StreamProtocol.HEADER_BYTES)
        val a = byteArrayOf(0, 0, 0, 1, 9, 0x10, 0, 0, 1, 0x65, 1, 2, 3)
        val b = ByteArray(70_000) { (it * 7).toByte() }
        StreamProtocol.writePacket(out, header, 1_796_155_079_788L, true, a)
        StreamProtocol.writePacket(out, header, 1_796_155_079_805L, false, b)
        val bytes = out.toByteArray()
        assertEquals(13 + a.size + 13 + b.size, bytes.size)
        // layout: uint32 BE length, int64 BE time, flags
        assertArrayEquals(byteArrayOf(0, 0, 0, 13), bytes.copyOfRange(0, 4))
        assertEquals(1, bytes[12].toInt())
        var pts = 0L
        for (i in 4 until 12) pts = (pts shl 8) or (bytes[i].toLong() and 0xFF)
        assertEquals(1_796_155_079_788L, pts)

        val r = StreamPacketReader(ByteArrayInputStream(bytes))
        val p1 = r.next()!!
        assertEquals(1_796_155_079_788L, p1.ptsMs); assertTrue(p1.key); assertArrayEquals(a, p1.data)
        val p2 = r.next()!!
        assertEquals(1_796_155_079_805L, p2.ptsMs); assertFalse(p2.key); assertArrayEquals(b, p2.data)
        assertNull(r.next()) // clean end
    }

    @Test fun packetReaderRejectsBadLengthsAndTruncation() {
        val header = ByteArray(StreamProtocol.HEADER_BYTES)
        for (len in listOf(0, -1, StreamProtocol.MAX_PAYLOAD + 1, Int.MAX_VALUE)) {
            StreamProtocol.header(header, len, 5, false)
            try {
                StreamPacketReader(ByteArrayInputStream(header + ByteArray(8))).next()
                fail("accepted length $len")
            } catch (e: IOException) {
                // expected, and nothing huge was allocated
            }
        }
        StreamProtocol.header(header, 100, 5, true)
        for (cut in listOf(header.copyOf(5), header + ByteArray(40))) {
            try {
                StreamPacketReader(ByteArrayInputStream(cut)).next()
                fail("accepted a truncated packet")
            } catch (e: IOException) {
                // expected
            }
        }
    }

    // ------------------------------------------------------------ access units

    private val sc4 = byteArrayOf(0, 0, 0, 1)
    private val sc3 = byteArrayOf(0, 0, 1)
    private fun aud() = sc4 + byteArrayOf(9, 0x10)
    private fun nal(type: Int, n: Int, short: Boolean = false) = (if (short) sc3 else sc4) + byteArrayOf(type.toByte()) + ByteArray(n) { (it + type).toByte().let { b -> if (b.toInt() == 0) 7 else b } }

    @Test fun splitsOnAccessUnitDelimitersAndFlagsKeyframes() {
        val au1 = aud() + nal(7, 10) + nal(8, 4) + nal(5, 200)       // SPS, PPS, IDR
        val au2 = aud() + nal(1, 150)
        val au3 = aud() + nal(1, 90, short = true) + nal(1, 30, short = true)
        val au4 = aud() + nal(7, 10) + nal(8, 4) + nal(5, 120)
        val stream = au1 + au2 + au3 + au4
        for (chunk in listOf(stream.size, 1, 2, 3, 5, 7, 64, 1000)) {
            val got = ArrayList<Pair<ByteArray, Boolean>>()
            val s = AccessUnitSplitter { d, k -> got.add(d to k) }
            var off = 0
            while (off < stream.size) {
                val n = minOf(chunk, stream.size - off)
                s.feed(stream, off, n)
                off += n
            }
            assertEquals("chunk $chunk", 3, got.size) // the last unit is only complete at the next delimiter
            s.flush()
            assertEquals(4, got.size)
            assertArrayEquals(au1, got[0].first); assertTrue(got[0].second)
            assertArrayEquals(au2, got[1].first); assertFalse(got[1].second)
            assertArrayEquals(au3, got[2].first); assertFalse(got[2].second)
            assertArrayEquals(au4, got[3].first); assertTrue(got[3].second)
        }
    }

    @Test fun splitterHandlesThreeByteDelimitersAndRunawayData() {
        val a = sc3 + byteArrayOf(9, 0x10) + nal(5, 20)
        val b = sc3 + byteArrayOf(9, 0x10) + nal(1, 20)
        val got = ArrayList<Pair<ByteArray, Boolean>>()
        val s = AccessUnitSplitter { d, k -> got.add(d to k) }
        s.feed(a + b + sc3 + byteArrayOf(9, 0x10), 0, a.size + b.size + 5)
        assertEquals(2, got.size)
        assertArrayEquals(a, got[0].first); assertTrue(got[0].second)
        assertArrayEquals(b, got[1].first); assertFalse(got[1].second)
        // megabytes without a delimiter are discarded rather than buffered forever
        val junk = ByteArray(1024 * 1024) { 0x55 }
        repeat(12) { s.feed(junk, 0, junk.size) }
        s.feed(a + b, 0, a.size + b.size)
        s.flush()
        assertTrue(got.size >= 3)
        assertArrayEquals(b, got.last().first)
    }

    // ------------------------------------------------------------ presentation time

    @Test fun wallTimeMapsToTheNanoTimeBase() {
        // the frame is due 250 ms after "now" on the wall clock
        assertEquals(5_000_000_000L + 250_000_000L, StreamProtocol.renderTimeNs(1_000_250L, 1_000_000.0, 5_000_000_000L))
        // the device's offset-corrected wall time is fractional
        assertEquals(5_000_000_000L + 16_500_000L, StreamProtocol.renderTimeNs(1_000_020L, 1_000_003.5, 5_000_000_000L))
        // a frame in the past maps before now
        assertEquals(5_000_000_000L - 40_000_000L, StreamProtocol.renderTimeNs(999_960L, 1_000_000.0, 5_000_000_000L))
        // large real-world values keep nanosecond-level precision of the difference
        assertEquals(7L + 100_000_000L, StreamProtocol.renderTimeNs(1_796_155_079_888L, 1_796_155_079_788.0, 7L))
    }

    @Test fun framesMoreThanOneFrameLateAreDropped() {
        assertFalse(StreamProtocol.isLate(1000, 900.0, 60))  // in the future
        assertFalse(StreamProtocol.isLate(1000, 1000.0, 60))
        assertFalse(StreamProtocol.isLate(1000, 1016.0, 60)) // less than one 16.67 ms frame late
        assertTrue(StreamProtocol.isLate(1000, 1017.0, 60))
        assertFalse(StreamProtocol.isLate(1000, 1030.0, 30))
        assertTrue(StreamProtocol.isLate(1000, 1034.0, 30))
    }

    // ------------------------------------------------------------ fallback

    @Test fun fallbackStateMachine() {
        val f = StreamFallback()
        assertFalse(f.streaming) // no stream: local
        // frames before the first keyframe do not switch to the stream
        assertFalse(f.onFramePresented(1000, false))
        assertFalse(f.streaming)
        assertFalse(f.tick(1500))
        // the next keyframe does
        assertTrue(f.onFramePresented(2000, true))
        assertTrue(f.streaming)
        assertFalse(f.onFramePresented(2016, false))
        assertFalse(f.onFramePresented(2033, true)) // already streaming: no change
        assertFalse(f.tick(4033)) // exactly 2 s without a frame: still streaming
        assertTrue(f.tick(4034))  // more than 2 s: local
        assertFalse(f.streaming)
        assertFalse(f.tick(9000))
        // delta frames resume but only a keyframe switches back
        assertFalse(f.onFramePresented(9100, false))
        assertFalse(f.streaming)
        assertTrue(f.onFramePresented(9200, true))
        // losing the connection is immediate
        assertTrue(f.onStreamLost())
        assertFalse(f.streaming)
        assertFalse(f.onStreamLost())
        // a keyframe that was decoded but too late to show still makes the next shown frame a valid switch
        val g = StreamFallback()
        assertFalse(g.onFramePresented(100, false))
        g.onKeyframeDecoded()
        assertTrue(g.onFramePresented(120, false))
        assertTrue(g.streaming)
        // ...but not across a fallback: after 2 s without frames a new keyframe is needed
        assertTrue(g.tick(2_200))
        assertFalse(g.onFramePresented(2_300, false))
        g.onKeyframeDecoded()
        assertTrue(g.onFramePresented(2_320, false))
        assertTrue(g.onStreamLost())
        assertFalse(g.onFramePresented(2_400, false))
        // a fresh frame after a long gap does not time out at once
        assertTrue(f.onFramePresented(50_000, true))
        assertFalse(f.tick(50_001))
    }

    // ------------------------------------------------------------ videos (pure parts)

    @Test fun imageKindParsing() {
        assertEquals("still", ImageInfo.kindOf(null))
        assertEquals("still", ImageInfo.kindOf("still"))
        assertEquals("still", ImageInfo.kindOf("hologram"))
        assertEquals("gif", ImageInfo.kindOf("gif"))
        assertEquals("video", ImageInfo.kindOf("video"))
        val img = ImageInfo(4, 1920, 1080, 47802, "http://x/a.mp4", 1_000_000L, ImageInfo.KIND_VIDEO, 63_500L)
        val line = Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, img, emptyList()))
        val o = JSONObject(line).getJSONObject("image")
        assertEquals("video", o.getString("kind"))
        assertEquals(63_500L, o.getLong("durationMs"))
        val back = Protocol.decodeState(Protocol.parse(line)!!)!!.image!!
        assertEquals(img, back)
        assertTrue(back.isVideo); assertFalse(back.isGif)
        // a still never carries a duration
        val still = JSONObject(Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, img.copy(kind = "still", durationMs = 0), emptyList())))
        assertFalse(still.getJSONObject("image").has("durationMs"))
        // a different kind is a different file for the frame cache
        assertFalse(img.sameFile(img.copy(kind = ImageInfo.KIND_STILL)))
        // host state keeps the duration across a restart
        val s = HostState { 10L }
        s.setImage(1920, 1080, "http://x/a.mp4", ImageInfo.KIND_VIDEO, 63_500L)
        assertEquals(63_500L, HostState.restore(s.toPersistJson()).snapshot(1).image!!.durationMs)
    }

    @Test fun videoTimeIsClampedToThePlayOnceTimeline() {
        assertEquals(0.0, VideoMath.videoTimeMs(900.0, 1000, 5000), 0.0)     // before image.at
        assertEquals(0.0, VideoMath.videoTimeMs(1000.0, 1000, 5000), 0.0)
        assertEquals(2500.5, VideoMath.videoTimeMs(3500.5, 1000, 5000), 0.0)
        assertEquals(5000.0, VideoMath.videoTimeMs(6000.0, 1000, 5000), 0.0)
        assertEquals(5000.0, VideoMath.videoTimeMs(9e12, 1000, 5000), 0.0)   // the last frame stays
        assertEquals(0.0, VideoMath.videoTimeMs(5000.0, 1000, -5), 0.0)
    }

    @Test fun posterAndFrameMaths() {
        assertEquals(6350L, VideoMath.posterTimeMs(63_500))
        assertEquals(0L, VideoMath.posterTimeMs(0))
        assertEquals(0L, VideoMath.posterTimeMs(-10))
        assertEquals(Pair(1080, 1920), VideoMath.displayedSize(1920, 1080, 90))
        assertEquals(Pair(1080, 1920), VideoMath.displayedSize(1920, 1080, -90))
        assertEquals(Pair(1080, 1920), VideoMath.displayedSize(1920, 1080, 270))
        assertEquals(Pair(1920, 1080), VideoMath.displayedSize(1920, 1080, 180))
        assertEquals(Pair(1920, 1080), VideoMath.displayedSize(1920, 1080, 0))
        assertEquals(Pair(2048, 1152), VideoMath.fitEven(3840, 2160, VideoMath.POSTER_MAX_SIDE))
        assertEquals(Pair(1280, 720), VideoMath.fitEven(1920, 1080, VideoMath.FRAME_MAX_SIDE))
        assertEquals(Pair(720, 1280), VideoMath.fitEven(1080, 1920, VideoMath.FRAME_MAX_SIDE))
        assertEquals(Pair(640, 360), VideoMath.fitEven(640, 360, VideoMath.FRAME_MAX_SIDE)) // never upscaled
        assertEquals(Pair(640, 358), VideoMath.fitEven(641, 359, VideoMath.FRAME_MAX_SIDE)) // odd -> even
        assertEquals(0L, VideoMath.frameIndex(0.0, 30.0, 0))
        assertEquals(0L, VideoMath.frameIndex(33.0, 30.0, 0))
        assertEquals(1L, VideoMath.frameIndex(34.0, 30.0, 0))
        assertEquals(30L, VideoMath.frameIndex(1000.0, 30.0, 0))
        assertEquals(59L, VideoMath.frameIndex(1e9, 30.0, 60)) // clamped to the last frame
        assertEquals(0L, VideoMath.frameIndex(-5.0, 30.0, 60))
        assertEquals(0L, VideoMath.frameIndex(Double.NaN, 30.0, 60))
    }

    @Test fun videoContainersAreRecognisedButStillImageBrandsAreNot() {
        fun head(vararg parts: Any): ByteArray {
            val o = ByteArrayOutputStream()
            for (p in parts) when (p) {
                is String -> o.write(p.toByteArray(Charsets.ISO_8859_1))
                is ByteArray -> o.write(p)
            }
            return o.toByteArray().copyOf(16)
        }
        val size = byteArrayOf(0, 0, 0, 0x20)
        assertTrue(VideoMath.looksLikeVideo(head(size, "ftypisom")))
        assertTrue(VideoMath.looksLikeVideo(head(size, "ftypmp42")))
        assertTrue(VideoMath.looksLikeVideo(head(size, "ftypqt  ")))
        assertTrue(VideoMath.looksLikeVideo(head(size, "ftypM4V ")))
        assertTrue(VideoMath.looksLikeVideo(head(size, "moov")))
        assertTrue(VideoMath.looksLikeVideo(head(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), "webm....")))
        assertTrue(VideoMath.looksLikeVideo(head("RIFF", size, "AVI LIST")))
        assertFalse(VideoMath.looksLikeVideo(head(size, "ftypheic")))
        assertFalse(VideoMath.looksLikeVideo(head(size, "ftypavif")))
        assertFalse(VideoMath.looksLikeVideo(head(size, "ftypmif1")))
        assertFalse(VideoMath.looksLikeVideo(head("RIFF", size, "WEBPVP8 ")))
        assertFalse(VideoMath.looksLikeVideo(head(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()), "..JFIF......")))
        assertFalse(VideoMath.looksLikeVideo(head("GIF89a", ByteArray(10))))
        assertFalse(VideoMath.looksLikeVideo(head(byteArrayOf(0x89.toByte()), "PNG\r\n", ByteArray(10))))
        assertFalse(VideoMath.looksLikeVideo(ByteArray(4)))
    }
}

class AudioControlsTest {
    @Test fun audioStateClampsAndMapsToFfplayVolume() {
        assertEquals(AudioState(true, 0.8), AudioState())
        assertEquals(80, AudioState().percent)
        assertEquals(AudioState(true, 1.0), AudioState(true, 7.0).clamped())
        assertEquals(AudioState(false, 0.0), AudioState(false, -3.0).clamped())
        assertEquals(0.8, AudioState(true, Double.NaN).clamped().volume, 0.0)
        assertEquals(0, AudioState(true, 0.0).percent)
        assertEquals(100, AudioState(true, 1.0).percent)
        assertEquals(100, AudioState(true, 55.0).percent)
        assertEquals(33, AudioState(true, 0.333).percent)
    }

    @Test fun setAudioAppliesOnlyValidFields() {
        val base = AudioState(true, 0.8)
        fun apply(json: String) = Protocol.decodeAudio(JSONObject(json), base)
        assertEquals(AudioState(false, 0.8), apply("{\"enabled\":false}"))
        assertEquals(AudioState(true, 0.25), apply("{\"volume\":0.25}"))
        assertEquals(AudioState(false, 1.0), apply("{\"enabled\":false,\"volume\":9}"))
        assertEquals(AudioState(true, 0.0), apply("{\"volume\":-1}"))
        assertEquals(base, apply("{\"enabled\":\"no\",\"volume\":\"loud\"}"))
        assertEquals(base, apply("{}"))
        val m = JSONObject(Protocol.setAudio(volume = 0.5))
        assertEquals("setAudio", m.getString("type")); assertEquals(0.5, m.getDouble("volume"), 0.0); assertFalse(m.has("enabled"))
        assertEquals(false, JSONObject(Protocol.setAudio(enabled = false)).getBoolean("enabled"))
    }

    @Test fun hostStateKeepsAndPersistsAudio() {
        val s = HostState()
        assertEquals(AudioState(true, 0.8), s.audio())
        val rev = s.rev()
        assertTrue(s.setAudio(AudioState(false, 2.0)))
        assertEquals(AudioState(false, 1.0), s.audio())
        assertFalse(s.setAudio(AudioState(false, 1.0)))
        assertEquals(rev + 1, s.rev())
        assertEquals(AudioState(false, 1.0), HostState.restore(s.toPersistJson()).audio())
        // state saved before audio controls existed loads with the defaults
        val o = JSONObject(s.toPersistJson()); o.remove("audio")
        assertEquals(AudioState(true, 0.8), HostState.restore(o.toString()).audio())
        // the wire state only carries audio when the host has controls
        val plain = Protocol.encodeState(s.snapshot(1))
        assertFalse(JSONObject(plain).has("audio"))
        assertNull(Protocol.decodeState(Protocol.parse(plain)!!)!!.audio)
        val line = Protocol.encodeState(s.snapshot(1).copy(audio = s.audio()))
        assertEquals(AudioState(false, 1.0), Protocol.decodeState(Protocol.parse(line)!!)!!.audio)
    }
}

class ScreenAndSeekTest {
    private val displays = listOf(DisplayInfo(0, 3440, 1440, "34GP950G"), DisplayInfo(1, 3024, 1964, "Color LCD"))

    @Test fun screenRegionIsClampedToItsDisplay() {
        assertEquals(ScreenState(false, 0, 0, 0, 1280, 720, 30), ScreenMath.clamp(ScreenState(), displays))
        // too big: limited to the display; position then pulled inside
        assertEquals(ScreenState(true, 0, 0, 0, 3440, 1440, 30), ScreenMath.clamp(ScreenState(true, 0, 500, 500, 9000, 9000, 30), displays))
        assertEquals(ScreenState(true, 0, 2440, 440, 1000, 1000, 30), ScreenMath.clamp(ScreenState(true, 0, 3000, 1400, 1000, 1000, 30), displays))
        assertEquals(ScreenState(true, 1, 0, 0, 64, 64, 30), ScreenMath.clamp(ScreenState(true, 1, -50, -9, 3, 0, 30), displays))
        assertEquals(ScreenState(true, 1, 2960, 1900, 64, 64, 30), ScreenMath.clamp(ScreenState(true, 1, 99999, 99999, 10, 10, 30), displays))
        // fps 5..60
        assertEquals(5, ScreenMath.clamp(ScreenState(fps = 0), displays).fps)
        assertEquals(60, ScreenMath.clamp(ScreenState(fps = 240), displays).fps)
        // an unknown display falls back to the first one
        assertEquals(0, ScreenMath.clamp(ScreenState(display = 7), displays).display)
        // nothing known about the displays yet: only the minimums are enforced
        assertEquals(ScreenState(false, 3, 0, 5, 64, 5000, 60), ScreenMath.clamp(ScreenState(false, 3, -4, 5, 1, 5000, 99), emptyList()))
    }

    @Test fun setScreenPatchAndWireFormat() {
        val base = ScreenState(false, 0, 10, 20, 800, 600, 30)
        fun apply(json: String) = ScreenMath.patch(base, JSONObject(json))
        assertEquals(base.copy(active = true), apply("{\"active\":true}"))
        assertEquals(base.copy(x = 100, w = 640), apply("{\"x\":100,\"w\":640}"))
        assertEquals(base.copy(display = 1, fps = 15), apply("{\"display\":1,\"fps\":15}"))
        assertEquals(base, apply("{\"active\":\"yes\",\"x\":\"3\",\"h\":null}"))
        val state = WallState(1, Mode.PHOTO, 1.0, null, emptyList(), screen = base.copy(active = true), displays = displays)
        val line = Protocol.encodeState(state)
        val o = JSONObject(line)
        assertEquals(800, o.getJSONObject("screen").getInt("w"))
        assertTrue(o.getJSONObject("screen").getBoolean("active"))
        assertEquals(3440, o.getJSONArray("displays").getJSONObject(0).getInt("w"))
        assertEquals("Color LCD", o.getJSONArray("displays").getJSONObject(1).getString("name"))
        assertEquals(state, Protocol.decodeState(Protocol.parse(line)!!)!!)
        // hosts without screen sharing say nothing about it
        val plain = JSONObject(Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList())))
        assertFalse(plain.has("screen")); assertFalse(plain.has("displays"))
    }

    @Test fun screenshotPathParsing() {
        assertEquals(0, ScreenMath.parseShotPath("/screen/0.jpg"))
        assertEquals(12, ScreenMath.parseShotPath("/screen/12.jpg"))
        for (bad in listOf("/screen/.jpg", "/screen/0", "/screen/0.png", "/screen/-1.jpg", "/screen/123.jpg", "/screen/a.jpg",
            "/screen/../0.jpg", "/screen/0.jpg?x", "/image/0.jpg", "screen/0.jpg")) {
            assertNull(bad, ScreenMath.parseShotPath(bad))
        }
    }

    @Test fun seekShiftsImageAtByTheStreamLead() {
        // image.at = hostNow + 250 - position
        assertEquals(1_000_000L + 250 - 30_000, ScreenMath.seekAt(1_000_000L, 30_000.0, 60_000))
        assertEquals(1_000_250L, ScreenMath.seekAt(1_000_000L, 0.0, 60_000))
        assertEquals(1_000_250L, ScreenMath.seekAt(1_000_000L, -500.0, 60_000))            // clamped to 0
        assertEquals(1_000_250L - 60_000, ScreenMath.seekAt(1_000_000L, 9e9, 60_000))      // clamped to the duration
        assertEquals(1_000_250L, ScreenMath.seekAt(1_000_000L, Double.NaN, 60_000))
        // so the video is at `position` exactly one lead from now
        val at = ScreenMath.seekAt(1_000_000L, 12_345.0, 60_000)
        assertEquals(12_345.0, VideoMath.videoTimeMs(1_000_250.0, at, 60_000), 0.0)
    }

    @Test fun hostSeekKeepsTheRevAndIgnoresNonVideos() {
        var now = 500_000L
        val s = HostState { now }
        assertFalse(s.seekVideo(1000.0)) // no image
        s.setImage(100, 100, "http://x/a.jpg")
        assertFalse(s.seekVideo(1000.0)) // a still
        s.setImage(1920, 1080, "http://x/a.mp4", ImageInfo.KIND_VIDEO, 60_000)
        val before = s.snapshot(1).image!!
        assertEquals(502_000L, before.at)
        now = 510_000L
        val rev = s.rev()
        assertTrue(s.seekVideo(45_000.0))
        val after = s.snapshot(1).image!!
        assertEquals(before.rev, after.rev)
        assertEquals(510_000L + 250 - 45_000, after.at)
        assertEquals(before.copy(at = after.at), after)
        assertTrue(after.sameFile(before)) // frames keep their cached file: not a new picture
        assertEquals(rev + 1, s.rev())
        assertTrue(s.seekVideo(1e12))
        assertEquals(510_250L - 60_000, s.snapshot(1).image!!.at)
        assertFalse(s.seekVideo(60_000.0)) // already there
        // the shifted time survives a restart
        assertEquals(s.snapshot(1).image, HostState.restore(s.toPersistJson()).snapshot(1).image)
    }

    @Test fun hostPersistsTheRegionButNeverResumesSharing() {
        val s = HostState()
        assertEquals(ScreenState(), s.screen())
        assertTrue(s.setScreen(ScreenState(true, 1, 10, 20, 640, 480, 15)))
        assertFalse(s.setScreen(ScreenState(true, 1, 10, 20, 640, 480, 15)))
        val r = HostState.restore(s.toPersistJson())
        assertEquals(ScreenState(false, 1, 10, 20, 640, 480, 15), r.screen())
        val o = JSONObject(s.toPersistJson()); o.remove("screen")
        assertEquals(ScreenState(), HostState.restore(o.toString()).screen())
    }
}

class StreamQualityTest {
    private var now = 1_000_000L
    private fun controller() = QualityController { now }
    /** Feeds [n] one-second reports; returns the level changes that happened. */
    private fun feed(c: QualityController, n: Int, late: Int, dropped: Int = 0): List<Int> {
        val changes = ArrayList<Int>()
        repeat(n) {
            now += 1000
            c.onStats(late, dropped)?.let { changes.add(it) }
        }
        return changes
    }

    @Test fun levelTableAndSizes() {
        assertEquals(listOf(60, 30, 30, 30, 20), StreamQuality.LEVELS.map { it.fps })
        assertEquals(listOf(1280, 1280, 960, 720, 540), StreamQuality.LEVELS.map { it.maxSide })
        // Moto X surface 1280 x 720
        assertEquals(Pair(1280, 720), StreamQuality.renderSize(1280, 720, 0))
        assertEquals(Pair(1280, 720), StreamQuality.renderSize(1280, 720, 1))
        assertEquals(Pair(960, 540), StreamQuality.renderSize(1280, 720, 2))
        assertEquals(Pair(720, 404), StreamQuality.renderSize(1280, 720, 3)) // 405 -> even 404
        assertEquals(Pair(540, 302), StreamQuality.renderSize(1280, 720, 4)) // 303.75 -> 303 -> 302
        // a Pixel 6 Pro in landscape
        assertEquals(Pair(960, 442), StreamQuality.renderSize(3120, 1440, 2)) // 443.07 -> 443 -> 442
        // small screens are never scaled up
        assertEquals(Pair(240, 432), StreamQuality.renderSize(240, 432, 4))
        assertEquals(Pair(240, 432), StreamQuality.renderSize(240, 432, 0))
        // out-of-range levels are clamped
        assertEquals(20, StreamQuality.level(99).fps)
        assertEquals(60, StreamQuality.level(-1).fps)
    }

    @Test fun statsAndInfoLines() {
        val line = StreamQuality.stats(57, 2, 1, 4)
        assertFalse(line.contains("\n"))
        assertArrayEquals(intArrayOf(57, 2, 1, 4), StreamQuality.parseStats(line))
        assertArrayEquals(intArrayOf(0, 5, 0, 0), StreamQuality.parseStats("{\"type\":\"streamStats\",\"late\":5,\"shown\":-3,\"queue\":\"x\"}"))
        assertNull(StreamQuality.parseStats("{\"type\":\"streamHello\",\"id\":\"x\"}"))
        assertNull(StreamQuality.parseStats("junk"))
        assertNull(StreamQuality.parseDiag(line))
        assertEquals("dec 5 fly 6", StreamQuality.parseDiag("{\"type\":\"streamStats\",\"shown\":0,\"diag\":\"dec 5\\n fly 6\"}"))
        assertNull(StreamQuality.parseDiag("{\"type\":\"streamStats\",\"diag\":7}"))
        assertNull(StreamQuality.parseDiag("{\"type\":\"streamHello\",\"diag\":\"x\"}"))
        assertEquals(160, StreamQuality.parseDiag("{\"type\":\"streamStats\",\"diag\":\"" + "a".repeat(500) + "\"}")!!.length)
        val info = StreamProtocol.info(960, 540, 30, 2)
        assertArrayEquals(intArrayOf(960, 540, 30), StreamProtocol.parseInfo(info))
        assertEquals(2, StreamProtocol.parseInfoLevel(info))
        assertEquals(-1, StreamProtocol.parseInfoLevel(StreamProtocol.info(960, 540, 30))) // older host
        assertEquals(-1, StreamProtocol.parseInfoLevel("{\"type\":\"streamInfo\",\"width\":2,\"height\":2,\"level\":9}"))
    }

    @Test fun stepsDownAfterThreeConsecutiveBadReports() {
        val c = controller()
        assertEquals(0, c.level)
        // level 0 sends 60 fps: more than 6 late+dropped is bad; exactly 6 is not
        assertEquals(emptyList<Int>(), feed(c, 10, late = 6))
        assertEquals(emptyList<Int>(), feed(c, 2, late = 7))
        assertEquals(emptyList<Int>(), feed(c, 1, late = 3)) // a tolerable second breaks the run
        assertEquals(emptyList<Int>(), feed(c, 2, late = 4, dropped = 3))
        assertEquals(listOf(1), feed(c, 1, late = 0, dropped = 7))
        assertEquals(1, c.level)
        // level 1 sends 30 fps: more than 3 is bad
        assertEquals(emptyList<Int>(), feed(c, 5, late = 3))
        assertEquals(listOf(2), feed(c, 3, late = 4))
        assertEquals(listOf(3), feed(c, 3, late = 30))
        assertEquals(listOf(4), feed(c, 3, late = 30))
        // level 4 sends 20 fps (bad above 2) and is the floor
        assertEquals(emptyList<Int>(), feed(c, 30, late = 20))
        assertEquals(4, c.level)
    }

    @Test fun stepsUpAfterSixtyCleanSeconds() {
        val c = controller()
        feed(c, 3, late = 60)
        assertEquals(1, c.level)
        // 60 s in a row with nothing late or dropped (the first clean report starts the minute)
        assertEquals(emptyList<Int>(), feed(c, 60, late = 0))
        assertEquals(listOf(0), feed(c, 1, late = 0))
        // level 0 has nowhere further up to go
        assertEquals(emptyList<Int>(), feed(c, 300, late = 0))
        assertEquals(0, c.level)
    }

    @Test fun aFewLateFramesDoNotStopAStepUp() {
        val c = controller()
        feed(c, 3, late = 60)
        assertEquals(1, c.level)
        // level 1 sends 30 fps: a minute is 1800 frames, of which 3% (54) may be late or dropped
        feed(c, 30, late = 0)
        assertEquals(emptyList<Int>(), feed(c, 2, late = 27)) // a burst: two bad seconds, not three in a row
        assertEquals(emptyList<Int>(), feed(c, 28, late = 0))
        assertEquals(listOf(0), feed(c, 1, late = 0))
    }

    @Test fun tooManyLateFramesStartANewMinute() {
        val c = controller()
        feed(c, 3, late = 60)
        feed(c, 30, late = 0)
        assertEquals(emptyList<Int>(), feed(c, 2, late = 28)) // 56 late: over the 3%
        assertEquals(emptyList<Int>(), feed(c, 29, late = 0)) // the minute ends over budget and a new one starts
        assertEquals(emptyList<Int>(), feed(c, 59, late = 0))
        assertEquals(listOf(0), feed(c, 1, late = 0))
        assertEquals(0, c.level)
    }

    @Test fun aFailedStepUpBlocksFurtherStepUpsForTenMinutes() {
        val c = controller()
        feed(c, 3, late = 60)                     // 0 -> 1
        feed(c, 61, late = 0)                     // 1 -> 0
        assertEquals(0, c.level)
        assertEquals(listOf(1), feed(c, 3, late = 60)) // had to step down again within 60 s
        // clean for nine minutes: still no step up
        assertEquals(emptyList<Int>(), feed(c, 9 * 60, late = 0))
        assertEquals(1, c.level)
        // once the ten minutes are over it tries again
        assertEquals(listOf(0), feed(c, 61, late = 0))
        // a step down long after a step up is not a failed attempt: the next step up needs only 60 s
        feed(c, 120, late = 0)
        assertEquals(listOf(1), feed(c, 3, late = 60))
        assertEquals(listOf(0), feed(c, 61, late = 0))
    }

    @Test fun aDeviceThatNeverReportsStaysAtLevelZero() {
        val c = controller()
        now += 3_600_000
        assertEquals(0, c.level)
    }
}
