package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.DisplayInfo
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.ScreenMath
import dd.p4u1.photowall.core.ScreenState
import dd.p4u1.photowall.core.ScreenSupport
import dd.p4u1.photowall.core.VideoMath
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ffmpeg command lines for screen capture (avfoundation). Screens are addressed by name, "Capture screen N". */
object CaptureCommand {
    /** Captured regions larger than this on their longest side are scaled down before they reach the JVM. */
    const val MAX_SIDE = 1920
    const val PERMISSION_HINT =
        "Screen capture failed: allow Screen Recording for the app that runs the host (Terminal / java / ffmpeg) " +
            "in System Settings > Privacy & Security, then try again"

    fun device(display: Int): String = "Capture screen $display:none"

    /** Size of the frames the capture process emits for [s] (the region, scaled down if it is very large). */
    fun outputSize(s: ScreenState): Pair<Int, Int> =
        if (maxOf(s.w, s.h) > MAX_SIDE) VideoMath.fitEven(s.w, s.h, MAX_SIDE) else Pair(s.w, s.h)

    /** The crop (and, for big regions, scale) filter for [s]: crop=w:h:x:y in that screen's pixels. */
    fun filter(s: ScreenState): String {
        val (ow, oh) = outputSize(s)
        val crop = "crop=${s.w}:${s.h}:${s.x}:${s.y}"
        return if (ow != s.w || oh != s.h) "$crop,scale=$ow:$oh" else crop
    }

    /** Live capture of the region as raw bgr0 frames on stdout. */
    fun capture(ffmpeg: String, s: ScreenState): List<String> = listOf(
        ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "avfoundation", "-capture_cursor", "1",
        "-framerate", s.fps.toString(), "-pixel_format", "bgr0", "-i", device(s.display),
        "-vf", filter(s), "-pix_fmt", "bgr0", "-f", "rawvideo", "pipe:1"
    )

    /** One frame of the whole display as a JPEG at most 1600 px wide (for the region picker). */
    fun screenshot(ffmpeg: String, display: Int, out: String): List<String> = listOf(
        ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "avfoundation", "-capture_cursor", "1",
        "-framerate", "30", "-pixel_format", "bgr0", "-i", device(display), "-frames:v", "1",
        "-vf", "scale='min(${ScreenMath.SHOT_MAX_WIDTH},iw)':-2", "-q:v", "3", "-f", "mjpeg", out
    )

    /** Grabs one frame to nowhere; its log tells the real capture size of the display. */
    fun probe(ffmpeg: String, display: Int): List<String> = listOf(
        ffmpeg, "-hide_banner", "-f", "avfoundation", "-capture_cursor", "1", "-framerate", "30",
        "-pixel_format", "bgr0", "-i", device(display), "-frames:v", "1", "-f", "null", "-"
    )

    /** "Capture screen N" indexes found in `ffmpeg -f avfoundation -list_devices true -i ""` output. */
    fun parseScreens(listing: String): List<Int> =
        Regex("""\[\d+]\s+Capture screen (\d+)""").findAll(listing).map { it.groupValues[1].toInt() }.distinct().sorted().toList()

    /** The input frame size from an ffmpeg log ("Stream #0:0: Video: rawvideo ..., 3440x1440, ..."), or null. */
    fun parseInputSize(log: String): Pair<Int, Int>? {
        val line = log.lineSequence().firstOrNull { it.contains("Stream #0:0") && it.contains("Video") } ?: return null
        val m = Regex("""(\d{2,5})x(\d{2,5})""").findAll(line).lastOrNull { it.groupValues[1].toInt() >= 64 } ?: return null
        return Pair(m.groupValues[1].toInt(), m.groupValues[2].toInt())
    }

    /**
     * Pixel sizes and names from `system_profiler SPDisplaysDataType -json`, in capture-screen order:
     * the main display is screen 0, the others follow in the order listed.
     */
    fun parseDisplays(json: String, screens: List<Int>): List<DisplayInfo> {
        class D(val name: String, val w: Int, val h: Int, val main: Boolean)
        val found = ArrayList<D>()
        try {
            val cards = JSONObject(json).optJSONArray("SPDisplaysDataType")
            if (cards != null) {
                for (i in 0 until cards.length()) {
                    val list = cards.optJSONObject(i)?.optJSONArray("spdisplays_ndrvs") ?: continue
                    for (j in 0 until list.length()) {
                        val d = list.optJSONObject(j) ?: continue
                        val m = Regex("""(\d+)\s*x\s*(\d+)""").find(d.optString("_spdisplays_pixels", "")) ?: continue
                        found.add(
                            D(d.optString("_name", "Display"), m.groupValues[1].toInt(), m.groupValues[2].toInt(),
                                d.optString("spdisplays_main", "") == "spdisplays_yes")
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // no sizes then
        }
        val ordered = found.filter { it.main } + found.filter { !it.main }
        return screens.mapIndexed { i, index ->
            val d = ordered.getOrNull(i)
            DisplayInfo(index, d?.w ?: 0, d?.h ?: 0, d?.name ?: "Screen $index")
        }
    }
}

/**
 * The same commands on Windows, where ffmpeg captures with `ddagrab` (Desktop Duplication). Screens
 * are ddagrab's `output_idx`: 0 is the first monitor of the graphics card, and so on.
 */
object WindowsCaptureCommand {
    /** No more monitors than this are looked for. */
    const val MAX_SCREENS = 8
    const val FAILURE_HINT =
        "Screen capture failed: ffmpeg could not capture that monitor with ddagrab (it needs ffmpeg 6 or newer, " +
            "and cannot capture while the PC is locked or showing an administrator prompt)"

    /** The whole monitor, or just [region] of it, as bgra frames in system memory. */
    fun source(display: Int, fps: Int, region: ScreenState? = null): String {
        val part = if (region == null) "" else ":video_size=${region.w}x${region.h}:offset_x=${region.x}:offset_y=${region.y}"
        return "ddagrab=output_idx=$display:framerate=$fps:draw_mouse=1$part,hwdownload,format=bgra"
    }

    /** Live capture of the region as raw bgr0 frames on stdout. */
    fun capture(ffmpeg: String, s: ScreenState): List<String> {
        val (ow, oh) = CaptureCommand.outputSize(s)
        val cmd = ArrayList<String>(listOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", source(s.display, s.fps, s)))
        if (ow != s.w || oh != s.h) cmd.addAll(listOf("-vf", "scale=$ow:$oh"))
        cmd.addAll(listOf("-pix_fmt", "bgr0", "-f", "rawvideo", "pipe:1"))
        return cmd
    }

    /** One frame of the whole display as a JPEG at most 1600 px wide (for the region picker). */
    fun screenshot(ffmpeg: String, display: Int, out: String): List<String> = listOf(
        ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", source(display, 30), "-frames:v", "1",
        "-vf", "scale='min(${ScreenMath.SHOT_MAX_WIDTH},iw)':-2", "-q:v", "3", "-f", "mjpeg", out
    )

    /** Grabs one frame to nowhere; its log tells the size of the monitor, and fails when there is no such monitor. */
    fun probe(ffmpeg: String, display: Int): List<String> = listOf(
        ffmpeg, "-hide_banner", "-f", "lavfi", "-i", source(display, 30), "-frames:v", "1", "-f", "null", "-"
    )
}

/**
 * Screen sharing on the desktop host: knows the screens, takes screenshots for the region picker,
 * and runs one ffmpeg capture whose newest frame is what every device renderer shows.
 */
class DesktopScreens(
    private val tools: Tools,
    private val dir: File,
    private val windows: Boolean = Platform.windows
) : ScreenSupport {
    /** Set once the host exists; capture failures and learned display sizes are reported through it. */
    var host: HostServer? = null

    private val lock = Object()
    @Volatile private var displays: List<DisplayInfo> = emptyList()
    private var applied: ScreenState? = null
    private var gen = 0
    private var process: Process? = null
    @Volatile private var latest: Frame? = null

    init {
        HostServer.daemon("pw-screens") { refreshDisplays() }
    }

    override fun displays(): List<DisplayInfo> = displays

    private val failureHint: String get() = if (windows) WindowsCaptureCommand.FAILURE_HINT else CaptureCommand.PERMISSION_HINT

    private fun probeCommand(display: Int): List<String> =
        if (windows) WindowsCaptureCommand.probe(tools.ffmpeg, display) else CaptureCommand.probe(tools.ffmpeg, display)

    private fun refreshDisplays() {
        if (windows) {
            // there is no list to ask for: try each monitor in turn until one is not there
            val found = ArrayList<DisplayInfo>()
            for (index in 0 until WindowsCaptureCommand.MAX_SCREENS) {
                val size = CaptureCommand.parseInputSize(runMerged(probeCommand(index), 15)) ?: break
                found.add(DisplayInfo(index, size.first, size.second, "Screen ${index + 1}"))
            }
            displays = found
            host?.reclampScreen()
            return
        }
        val listing = runMerged(listOf(tools.ffmpeg, "-hide_banner", "-f", "avfoundation", "-list_devices", "true", "-i", ""), 15)
        val screens = CaptureCommand.parseScreens(listing)
        val profile = tools.run(listOf("/usr/sbin/system_profiler", "SPDisplaysDataType", "-json"), 20) ?: ""
        displays = CaptureCommand.parseDisplays(profile, screens)
        host?.reclampScreen()
    }

    /** stdout and stderr together (ffmpeg logs to stderr), whatever the exit code; "" on failure. */
    private fun runMerged(cmd: List<String>, timeoutSec: Long): String =
        Tools.execute(cmd, timeoutSec, mergeStderr = true)?.let { String(it.out, Charsets.UTF_8) } ?: ""

    override fun screenshot(display: Int): File? {
        if (displays.none { it.index == display }) return null
        val out = File(dir, "screen-$display.jpg")
        synchronized(out.path.intern()) {
            out.delete()
            tools.run(
                if (windows) WindowsCaptureCommand.screenshot(tools.ffmpeg, display, out.path)
                else CaptureCommand.screenshot(tools.ffmpeg, display, out.path),
                15
            )
            return if (out.isFile && out.length() > 0) out else null
        }
    }

    /** The newest captured frame while sharing, else null. */
    fun frame(): Frame? = latest

    /** Follows `state.screen`: starts, restarts or stops the capture. */
    fun apply(state: ScreenState?) {
        synchronized(lock) {
            if (state == applied) return
            applied = state
            val g = ++gen
            process?.destroyForcibly()
            process = null
            latest = null
            if (state == null || !state.active) return
            HostServer.daemon("pw-screen-capture") { capture(state, g) }
        }
    }

    private fun fail(g: Int, message: String) {
        synchronized(lock) {
            if (g != gen) return
            process?.destroyForcibly()
            process = null
            latest = null
        }
        println(message)
        host?.screenFailed(message)
    }

    private fun capture(requested: ScreenState, g: Int) {
        // Learn the display's real capture size first; this is also where a missing permission shows.
        val size = CaptureCommand.parseInputSize(runMerged(probeCommand(requested.display), 15))
        if (size == null) {
            fail(g, failureHint)
            return
        }
        val known = displays.firstOrNull { it.index == requested.display }
        if (known == null || known.w != size.first || known.h != size.second) {
            displays = displays.filter { it.index != requested.display } +
                DisplayInfo(requested.display, size.first, size.second, known?.name ?: "Screen ${requested.display}")
            displays = displays.sortedBy { it.index }
            host?.reclampScreen() // may change the state; apply() is then called again with the clamped region
        }
        val s = ScreenMath.clamp(requested, displays)
        if (s != requested) return
        val (w, h) = CaptureCommand.outputSize(s)
        val p: Process
        synchronized(lock) {
            if (g != gen) return
            p = ProcessBuilder(if (windows) WindowsCaptureCommand.capture(tools.ffmpeg, s) else CaptureCommand.capture(tools.ffmpeg, s)).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            p.outputStream.close()
            process = p
        }
        // two buffers: the renderers read one while the next frame lands in the other
        val buffers = arrayOf(IntArray(w * h), IntArray(w * h))
        val frames = arrayOf(Frame(buffers[0], w, h), Frame(buffers[1], w, h))
        val bytes = ByteArray(w * h * 4)
        val ints = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        var n = 0
        try {
            val input = p.inputStream
            while (true) {
                var off = 0
                while (off < bytes.size) {
                    val r = input.read(bytes, off, bytes.size - off)
                    if (r < 0) throw java.io.EOFException()
                    off += r
                }
                ints.rewind()
                ints.get(buffers[n and 1])
                synchronized(lock) {
                    if (g != gen) return
                    latest = frames[n and 1]
                }
                n++
            }
        } catch (e: Exception) {
            // ended: on purpose (gen changed) or because capture failed
        } finally {
            p.destroyForcibly()
        }
        val current = synchronized(lock) { g == gen }
        if (current) fail(g, if (n == 0) failureHint else "Screen capture stopped unexpectedly")
    }

    fun close() {
        apply(null)
    }
}
