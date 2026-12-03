package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Effects
import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.StreamInfo
import dd.p4u1.photowall.core.StreamQuality
import dd.p4u1.photowall.core.WallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamHostTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun encoderCommandFollowsTheSpec() {
        val vt = EncoderCommand.build("/x/ffmpeg", 720, 1280, 60, true)
        assertEquals("/x/ffmpeg", vt[0])
        fun arg(cmd: List<String>, flag: String) = cmd[cmd.indexOf(flag) + 1]
        assertEquals("h264_videotoolbox", arg(vt, "-c:v"))
        assertEquals("constrained_baseline", arg(vt, "-profile:v"))
        assertEquals("+low_delay", arg(vt, "-flags")) // without it VideoToolbox sits on ~11 frames
        assertEquals("720x1280", arg(vt, "-video_size"))
        assertEquals("60", arg(vt, "-framerate"))
        assertEquals("120", arg(vt, "-g"))            // an IDR every 2 s
        assertEquals("0", arg(vt, "-bf"))             // no B-frames
        assertEquals("2000000", arg(vt, "-b:v"))
        assertEquals("4.0", arg(vt, "-level:v"))      // 216000 macroblocks/s fits level 4.0
        assertEquals("h264_metadata=aud=insert", arg(vt, "-bsf:v"))
        assertEquals("h264", arg(vt, "-f".let { "-flush_packets" }).let { vt[vt.lastIndexOf("-f") + 1] })
        assertEquals("pipe:1", vt.last())
        val x = EncoderCommand.build("/x/ffmpeg", 240, 432, 60, false)
        assertEquals("libx264", arg(x, "-c:v"))
        assertEquals("baseline", arg(x, "-profile:v"))
        assertEquals("zerolatency", arg(x, "-tune"))
        assertEquals("300000", arg(x, "-b:v"))
        assertTrue(arg(x, "-x264-params").contains("repeat-headers=1"))
        // too many macroblocks per second for level 4.0: the level is left to the encoder
        assertFalse(EncoderCommand.build("/x/ffmpeg", 1280, 1280, 60, true).contains("-level:v"))
    }

    @Test fun videotoolboxOnlyAtFullFrameRate() {
        // its ~5-frame delay fits the 250 ms lead only at 60 fps; lower levels use libx264
        assertTrue(EncoderCommand.useVideotoolbox(true, 60))
        for (level in 1..StreamQuality.MAX_LEVEL) {
            assertFalse(EncoderCommand.useVideotoolbox(true, StreamQuality.level(level).fps))
        }
        assertFalse(EncoderCommand.useVideotoolbox(false, 60))
    }

    @Test fun ffprobeOutputParsing() {
        val json = """{"streams":[
            {"codec_type":"audio","codec_name":"aac"},
            {"codec_type":"video","width":1920,"height":1080,"avg_frame_rate":"30000/1001","r_frame_rate":"30/1",
             "side_data_list":[{"side_data_type":"Display Matrix","rotation":-90}],"disposition":{"attached_pic":0}}],
            "format":{"duration":"63.500000"}}"""
        val p = VideoProbe.parse(json)!!
        assertEquals(1920, p.width); assertEquals(1080, p.height)
        assertEquals(90, p.rotation)
        assertEquals(Pair(1080, 1920), p.displayed)
        assertEquals(63_500L, p.durationMs)
        assertEquals(29.97, p.fps, 0.001)
        assertTrue(p.hasAudio)
        val silent = VideoProbe.parse("""{"streams":[{"codec_type":"video","width":640,"height":360,"duration":"2.0",
            "avg_frame_rate":"0/0","r_frame_rate":"25/1","tags":{"rotate":"180"}}],"format":{}}""")!!
        assertFalse(silent.hasAudio)
        assertEquals(25.0, silent.fps, 0.0)
        assertEquals(2000L, silent.durationMs)
        assertEquals(Pair(640, 360), silent.displayed)
        // pictures and junk are not videos
        assertNull(VideoProbe.parse("""{"streams":[{"codec_type":"video","width":640,"height":360}],"format":{}}"""))
        assertNull(VideoProbe.parse("""{"streams":[{"codec_type":"video","width":640,"height":360}],"format":{"duration":"0.04"}}"""))
        assertNull(VideoProbe.parse("""{"streams":[{"codec_type":"audio"}],"format":{"duration":"10"}}"""))
        assertNull(VideoProbe.parse("""{"streams":[{"codec_type":"video","width":9,"height":9,"disposition":{"attached_pic":1}}],"format":{"duration":"10"}}"""))
        assertNull(VideoProbe.parse("not json"))
    }

    private fun device(id: String, x: Double) = Device(id, id, "android", 1, true, 720, 1280, 60.0, 106.7, 1.0, x, 0.0, 3.0, 8.0)

    private fun sceneWith(state: WallState): Pair<Scene, HostServer> {
        val scene = Scene(Tools(audio = false))
        val server = HostServer(tmp.newFolder(), DesktopImageProcessor(), 0, 0, stream = StreamInfo(47803, 60))
        scene.server = server
        return scene to server
    }

    @Test fun rendererDrawsTheIdleAnimationAndOverlaysWithoutAHostPicture() {
        val state = WallState(
            1, Mode.PHOTO, 1.0, null, listOf(device("a", 0.0), device("b", 70.0)),
            effects = Effects(true, Fx.FADE, Fx.SNOW, true, false), tzOffsetMin = 0
        )
        val (scene, _) = sceneWith(state)
        val shot = Scene.Shot(state, Geometry.worldBounds(state.devices))
        val r = DeviceRenderer(360, 640)
        val w = 1_796_155_079_788.0
        r.render(scene, shot, state.devices[0], w)
        val first = r.pixels.copyOf()
        assertTrue("idle animation should not be black", first.count { it and 0xFFFFFF != 0 } > first.size / 20)
        // two devices render different slices of the same world, and time moves the picture
        r.render(scene, shot, state.devices[1], w)
        assertFalse(first.contentEquals(r.pixels))
        r.render(scene, shot, state.devices[0], w + 5_000)
        assertFalse(first.contentEquals(r.pixels))
        // same input, same output
        r.render(scene, shot, state.devices[0], w)
        // (snow is deterministic too, so the frame is reproduced exactly)
        assertTrue(first.contentEquals(r.pixels))
        // every overlay and the ball draw without error
        for (overlay in Fx.OVERLAYS) {
            val s2 = state.copy(
                effects = Effects(true, Fx.WIPE, overlay, true, true),
                ball = dd.p4u1.photowall.core.Ball(30.0, 50.0, 10.0, 0.0, w)
            )
            r.render(scene, Scene.Shot(s2, Geometry.worldBounds(s2.devices)), s2.devices[0], w + 100)
        }
        // no devices / empty world: black, no crash
        r.render(scene, Scene.Shot(state.copy(devices = emptyList()), null), state.devices[0], w)
        assertTrue(r.pixels.all { it == 0 })
        r.dispose()
    }

    @Test fun rendererIsFastEnoughToBeWorthTrying() {
        // not a pass/fail benchmark (machines differ): it just reports the cost of the idle path
        val state = WallState(1, Mode.PHOTO, 1.0, null, listOf(device("a", 0.0)))
        val (scene, _) = sceneWith(state)
        val shot = Scene.Shot(state, Geometry.worldBounds(state.devices))
        val r = DeviceRenderer(720, 1280)
        repeat(20) { r.render(scene, shot, state.devices[0], 1e12 + it * 16.0) }
        val t = System.nanoTime()
        repeat(30) { r.render(scene, shot, state.devices[0], 1e12 + 1000 + it * 16.0) }
        val ms = (System.nanoTime() - t) / 30 / 1e6
        println("idle render 720x1280: %.2f ms/frame".format(ms))
        assertNotNull(r.image)
        r.dispose()
    }

    @Test fun ffplayCommandCarriesVolumeAndSeeksWhenStartedMidVideo() {
        val audio = dd.p4u1.photowall.core.AudioState(true, 0.8)
        val start = AudioCommand.build("/x/ffplay", "/data/image-7.video", audio, 0)
        assertEquals(listOf("/x/ffplay", "-nodisp", "-autoexit", "-vn", "-loglevel", "quiet", "-volume", "80", "/data/image-7.video"), start)
        assertFalse(start.contains("-ss"))
        // restarted 12.345 s into the video (unmute or volume change): seek there
        val mid = AudioCommand.build("/x/ffplay", "/data/image-7.video", audio.copy(volume = 0.25), 12_345)
        assertEquals("25", mid[mid.indexOf("-volume") + 1])
        assertEquals("12.345", mid[mid.indexOf("-ss") + 1])
        assertEquals("/data/image-7.video", mid.last())
        // tiny offsets are not worth a seek; out-of-range volumes are clamped
        assertFalse(AudioCommand.build("/x/ffplay", "f", audio, 20).contains("-ss"))
        assertFalse(AudioCommand.build("/x/ffplay", "f", audio, -500).contains("-ss"))
        assertEquals("100", AudioCommand.build("/x/ffplay", "f", audio.copy(volume = 3.0), 0).let { it[it.indexOf("-volume") + 1] })
        assertEquals("0", AudioCommand.build("/x/ffplay", "f", audio.copy(volume = -1.0), 0).let { it[it.indexOf("-volume") + 1] })
    }

    @Test fun screenCaptureCommandCropsTheRegion() {
        val s = dd.p4u1.photowall.core.ScreenState(true, 1, 200, 100, 1280, 720, 30)
        val cmd = EncoderArgs(CaptureCommand.capture("/x/ffmpeg", s))
        assertEquals("avfoundation", cmd["-f"])
        assertEquals("1", cmd["-capture_cursor"])
        assertEquals("30", cmd["-framerate"])
        assertEquals("Capture screen 1:none", cmd["-i"])
        assertEquals("crop=1280:720:200:100", cmd["-vf"])   // crop=w:h:x:y in that screen's pixels
        assertEquals("pipe:1", cmd.list.last())
        assertEquals(Pair(1280, 720), CaptureCommand.outputSize(s))
        // a very large region is scaled down (longest side 1920, even) before it reaches the JVM
        val big = s.copy(display = 0, x = 0, y = 0, w = 3440, h = 1440, fps = 60)
        assertEquals(Pair(1920, 802), CaptureCommand.outputSize(big))
        assertEquals("crop=3440:1440:0:0,scale=1920:802", CaptureCommand.filter(big))
        assertEquals("60", EncoderArgs(CaptureCommand.capture("/x/ffmpeg", big))["-framerate"])
        // odd region sizes pass through untouched when small enough
        assertEquals("crop=641:479:3:5", CaptureCommand.filter(s.copy(x = 3, y = 5, w = 641, h = 479)))
        val shot = EncoderArgs(CaptureCommand.screenshot("/x/ffmpeg", 0, "/tmp/s.jpg"))
        assertEquals("Capture screen 0:none", shot["-i"])
        assertEquals("1", shot["-frames:v"])
        assertTrue(shot["-vf"]!!.contains("1600"))
        assertEquals("/tmp/s.jpg", shot.list.last())
    }

    private class EncoderArgs(val list: List<String>) {
        operator fun get(flag: String): String? = list.indexOf(flag).let { if (it < 0) null else list[it + 1] }
    }

    @Test fun avfoundationListingAndDisplaySizes() {
        val listing = """[AVFoundation indev @ 0x1] AVFoundation video devices:
[AVFoundation indev @ 0x1] [0] C922 Pro Stream Webcam
[AVFoundation indev @ 0x1] [1] FaceTime HD Camera
[AVFoundation indev @ 0x1] [2] Capture screen 0
[AVFoundation indev @ 0x1] [3] Capture screen 1
[AVFoundation indev @ 0x1] AVFoundation audio devices:
[AVFoundation indev @ 0x1] [0] USB Audio CODEC"""
        assertEquals(listOf(0, 1), CaptureCommand.parseScreens(listing))
        assertEquals(emptyList<Int>(), CaptureCommand.parseScreens("no screens here"))
        // the main display is capture screen 0 even when system_profiler lists it second
        val profile = """{"SPDisplaysDataType":[{"spdisplays_ndrvs":[
            {"_name":"Color LCD","_spdisplays_pixels":"3024 x 1964","_spdisplays_resolution":"1512 x 982 @ 120.00Hz"},
            {"_name":"34GP950G","_spdisplays_pixels":"3440 x 1440","spdisplays_main":"spdisplays_yes"}]}]}"""
        val d = CaptureCommand.parseDisplays(profile, listOf(0, 1))
        assertEquals(dd.p4u1.photowall.core.DisplayInfo(0, 3440, 1440, "34GP950G"), d[0])
        assertEquals(dd.p4u1.photowall.core.DisplayInfo(1, 3024, 1964, "Color LCD"), d[1])
        // unknown sizes stay 0 until a capture reveals them
        val unknown = CaptureCommand.parseDisplays("garbage", listOf(0))
        assertEquals(dd.p4u1.photowall.core.DisplayInfo(0, 0, 0, "Screen 0"), unknown.single())
        assertEquals(
            Pair(3440, 1440),
            CaptureCommand.parseInputSize("Input #0, avfoundation, from 'Capture screen 0:none':\n  Stream #0:0: Video: rawvideo (BGR[0] / 0x524742), bgr0, 3440x1440, 30 tbr, 1000k tbn")
        )
        assertNull(CaptureCommand.parseInputSize("Error opening input: Input/output error"))
        assertTrue(CaptureCommand.PERMISSION_HINT.contains("Screen Recording"))
    }

    @Test fun videoDecoderRestartsAtTheSeekPosition() {
        val cmd = VideoCommand.decode("/x/ffmpeg", "/data/image-7.video", 45_250.0, 1280, 720, 29.97)
        assertEquals("45.250", cmd[cmd.indexOf("-ss") + 1])
        assertTrue(cmd.indexOf("-ss") < cmd.indexOf("-i")) // input seeking: fast
        assertEquals("scale=1280:720", cmd[cmd.indexOf("-vf") + 1])
        assertEquals("29.9700", cmd[cmd.indexOf("-r") + 1])
        assertEquals("0.000", VideoCommand.decode("/x/ffmpeg", "f", -10.0, 2, 2, 30.0).let { it[it.indexOf("-ss") + 1] })
    }
}
