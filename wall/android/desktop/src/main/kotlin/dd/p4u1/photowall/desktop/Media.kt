package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.AudioState
import dd.p4u1.photowall.core.Gif
import dd.p4u1.photowall.core.GifCompositor
import dd.p4u1.photowall.core.GifTimeline
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.ImageInfo
import dd.p4u1.photowall.core.VideoHandler
import dd.p4u1.photowall.core.VideoInfo
import dd.p4u1.photowall.core.VideoMath
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/** What differs between the computers the host runs on (a Mac or a Windows PC). */
object Platform {
    val windows: Boolean = System.getProperty("os.name", "").startsWith("Windows")

    /**
     * Windows wakes sleeping threads only every 15.6 ms unless a program asks for better, and the JVM
     * asks only while some thread is in a sleep that is not a multiple of 10 ms: measured here,
     * `sleep(20)` took 30 ms. A thread that sleeps for ever keeps the 1 ms timer on, so the render
     * loops wake when they mean to. Does nothing elsewhere.
     */
    fun preciseSleeps() {
        if (!windows) return
        Thread {
            try { Thread.sleep(Long.MAX_VALUE) } catch (e: InterruptedException) { }
        }.apply { isDaemon = true; name = "pw-timer-resolution"; start() }
    }

    /**
     * Full path of an external tool: in `PHOTOWALL_FFMPEG_DIR` if that is set, else Homebrew's place
     * on a Mac, else the first match on the PATH. When it is nowhere, the Homebrew path (which then
     * simply does not exist).
     */
    fun find(
        name: String,
        windows: Boolean = Platform.windows,
        dir: String? = System.getenv("PHOTOWALL_FFMPEG_DIR"),
        path: String? = System.getenv("PATH")
    ): String {
        val file = if (windows) "$name.exe" else name
        val dirs = ArrayList<String>()
        if (!dir.isNullOrBlank()) dirs.add(dir)
        if (!windows) dirs.add("/opt/homebrew/bin")
        if (path != null) dirs.addAll(path.split(File.pathSeparatorChar).map { it.trim().trim('"') }.filter { it.isNotEmpty() })
        for (d in dirs) {
            val f = File(d, file)
            if (f.isFile && f.canExecute()) return f.path
        }
        return "/opt/homebrew/bin/$name"
    }
}

/** Where the external tools live and which optional features are on. */
class Tools(
    val ffmpeg: String = Platform.find("ffmpeg"),
    val ffprobe: String = Platform.find("ffprobe"),
    val ffplay: String = Platform.find("ffplay"),
    val audio: Boolean = true
) {
    val haveFfmpeg: Boolean get() = File(ffmpeg).canExecute()
    val haveFfprobe: Boolean get() = File(ffprobe).canExecute()

    /** Runs a short command (argument array, no shell) and returns its stdout; null on failure or timeout. */
    fun run(cmd: List<String>, timeoutSec: Long = 60): String? {
        val r = execute(cmd, timeoutSec, mergeStderr = false) ?: return null
        return if (r.exit != 0) null else String(r.out, Charsets.UTF_8)
    }

    class Result(val exit: Int, val out: ByteArray)

    companion object {
        /**
         * Runs [cmd] and collects its stdout (and stderr too if [mergeStderr]). Stdout is read on its own
         * thread so the timeout holds even when the process hangs without closing it; a process still
         * running after [timeoutSec] is killed and null is returned. Null also if it cannot start.
         */
        fun execute(cmd: List<String>, timeoutSec: Long, mergeStderr: Boolean): Result? {
            val p = try {
                val b = ProcessBuilder(cmd)
                if (mergeStderr) b.redirectErrorStream(true) else b.redirectError(ProcessBuilder.Redirect.DISCARD)
                b.start()
            } catch (e: Exception) {
                return null
            }
            try {
                p.outputStream.close()
            } catch (e: IOException) {
                // nothing to send anyway
            }
            var out = ByteArray(0)
            val reader = Thread {
                out = try { p.inputStream.readBytes() } catch (e: IOException) { ByteArray(0) }
            }.apply { isDaemon = true; name = "pw-run-out"; start() }
            val finished = try {
                p.waitFor(timeoutSec, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!finished) {
                p.destroyForcibly()
                reader.join(2000)
                return null
            }
            reader.join(2000)
            return Result(p.exitValue(), out)
        }
    }
}

/** Opaque pixels (0x00RRGGBB or 0xFFRRGGBB), row-major. */
class Frame(val px: IntArray, val w: Int, val h: Int)

/** What ffprobe says about a video file. */
class VideoProbe(
    val width: Int, val height: Int, val rotation: Int, val durationMs: Long, val fps: Double, val hasAudio: Boolean
) {
    /** Size as displayed (rotation applied). */
    val displayed: Pair<Int, Int> get() = VideoMath.displayedSize(width, height, rotation)

    companion object {
        /** Parses `ffprobe -print_format json -show_format -show_streams` output; null if it is not a video. */
        fun parse(json: String): VideoProbe? {
            try {
                val o = JSONObject(json)
                val streams = o.optJSONArray("streams") ?: return null
                var video: JSONObject? = null
                var audio = false
                for (i in 0 until streams.length()) {
                    val s = streams.optJSONObject(i) ?: continue
                    when (s.optString("codec_type")) {
                        "audio" -> audio = true
                        "video" -> {
                            val attached = s.optJSONObject("disposition")?.optInt("attached_pic", 0) == 1
                            if (video == null && !attached) video = s
                        }
                    }
                }
                val v = video ?: return null
                val w = v.optInt("width", 0)
                val h = v.optInt("height", 0)
                if (w <= 0 || h <= 0) return null
                var seconds = o.optJSONObject("format")?.optString("duration", "")?.toDoubleOrNull()
                if (seconds == null || seconds <= 0.0) seconds = v.optString("duration", "").toDoubleOrNull()
                if (seconds == null || seconds.isNaN() || seconds < 0.1) return null // a still picture
                var rotation = v.optJSONObject("tags")?.optString("rotate", "")?.toDoubleOrNull() ?: 0.0
                val side = v.optJSONArray("side_data_list")
                if (side != null) {
                    for (i in 0 until side.length()) {
                        val r = side.optJSONObject(i)?.opt("rotation") as? Number ?: continue
                        rotation = -r.toDouble() // display matrix rotation is counter-clockwise
                    }
                }
                return VideoProbe(w, h, Math.round(rotation).toInt(), Math.round(seconds * 1000), rate(v), audio)
            } catch (e: Exception) {
                return null
            }
        }

        private fun rate(v: JSONObject): Double {
            for (key in listOf("avg_frame_rate", "r_frame_rate")) {
                val parts = v.optString(key, "").split('/')
                val n = parts.getOrNull(0)?.toDoubleOrNull() ?: continue
                val d = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                if (n > 0 && d > 0) return (n / d).coerceIn(1.0, 120.0)
            }
            return 30.0
        }

        fun of(tools: Tools, file: File): VideoProbe? {
            val json = tools.run(
                listOf(tools.ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", file.path), 30
            ) ?: return null
            return parse(json)
        }
    }
}

/** The desktop host's video support: ffprobe for the facts, ffmpeg for the poster. */
class DesktopVideoHandler(private val tools: Tools) : VideoHandler {
    override fun probe(file: File, poster: File): VideoInfo? {
        if (!tools.haveFfmpeg || !tools.haveFfprobe) throw IOException("ffmpeg/ffprobe not found on this host")
        val p = VideoProbe.of(tools, file) ?: return null
        val (dw, dh) = p.displayed
        val seconds = VideoMath.posterTimeMs(p.durationMs) / 1000.0
        val (pw, ph) = VideoMath.fitEven(dw, dh, VideoMath.POSTER_MAX_SIDE)
        poster.delete()
        // ffmpeg applies the rotation metadata itself, so the poster comes out as displayed
        tools.run(
            listOf(
                tools.ffmpeg, "-v", "error", "-y", "-ss", String.format(java.util.Locale.US, "%.3f", seconds), "-i", file.path,
                "-frames:v", "1", "-vf", "scale=$pw:$ph", "-q:v", "2", "-f", "mjpeg", poster.path
            ), 60
        )
        if (!poster.isFile || poster.length() == 0L) throw IOException("could not make a poster for the video")
        return VideoInfo(dw, dh, p.durationMs)
    }
}

/** Builds the ffmpeg command line that decodes a video's frames for the renderers. */
object VideoCommand {
    /** Raw bgr0 frames of [w] × [h] at a constant [fps], starting [seekMs] into the file. */
    fun decode(ffmpeg: String, file: String, seekMs: Double, w: Int, h: Int, fps: Double): List<String> = listOf(
        ffmpeg, "-v", "error", "-ss", String.format(java.util.Locale.US, "%.3f", maxOf(0.0, seekMs) / 1000.0), "-i", file,
        "-an", "-vf", "scale=$w:$h", "-r", String.format(java.util.Locale.US, "%.4f", fps),
        "-pix_fmt", "bgr0", "-f", "rawvideo", "pipe:1"
    )
}

/** Builds the ffplay command line that plays a video's sound track. */
object AudioCommand {
    /** Rough time ffplay needs from launch to first sound. */
    const val STARTUP_MS = 200L

    /**
     * [seekMs] is the video position the first sound should correspond to (0 or less = from the start);
     * the volume is ffplay's 0–100 scale.
     */
    fun build(ffplay: String, file: String, audio: AudioState, seekMs: Long): List<String> {
        val cmd = ArrayList<String>(
            listOf(ffplay, "-nodisp", "-autoexit", "-vn", "-loglevel", "quiet", "-volume", audio.percent.toString())
        )
        if (seekMs > 20) cmd.addAll(listOf("-ss", String.format(java.util.Locale.US, "%.3f", seekMs / 1000.0)))
        cmd.add(file)
        return cmd
    }
}

/** A picture the renderers can sample at any wall time. */
abstract class Pic(info: ImageInfo) {
    /** Replaced in place when only `image.at` changes (a video seek): same picture, new timeline. */
    @Volatile var info: ImageInfo = info

    /** Pixels to show at [wallMs]; null while nothing is decodable yet. */
    abstract fun frame(wallMs: Double): Frame?
    open fun close() {}

    companion object {
        fun toFrame(img: BufferedImage): Frame {
            val rgb = if (img.type == BufferedImage.TYPE_INT_RGB) img else {
                val c = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
                val g = c.createGraphics()
                g.drawImage(img, 0, 0, null)
                g.dispose()
                c
            }
            return Frame((rgb.raster.dataBuffer as DataBufferInt).data, rgb.width, rgb.height)
        }
    }
}

class StillPic(info: ImageInfo, file: File) : Pic(info) {
    private val frame: Frame = toFrame(ImageIO.read(file) ?: throw IOException("could not decode ${file.name}"))
    override fun frame(wallMs: Double): Frame = frame
}

/** GIF frames picked from wall time with the shared timeline, composited by the shared pure decoder. */
class GifPic(info: ImageInfo, file: File) : Pic(info) {
    private val gif = Gif.parse(file.readBytes())
    private val compositor = GifCompositor(gif)
    private val timeline = GifTimeline(gif.delaysMs)
    private var shown = -1
    private var current: Frame? = null

    @Synchronized
    override fun frame(wallMs: Double): Frame? {
        val want = timeline.frameAt(wallMs, info.at.toDouble())
        if (want != shown || current == null) {
            compositor.renderTo(want)
            // a fresh array per GIF frame: renderers may still be reading the previous one
            current = Frame(compositor.canvas.copyOf(), compositor.width, compositor.height)
            shown = want
        }
        return current
    }
}

/**
 * A video decoded once, forward, by one ffmpeg process into a small ring of frames (never the whole
 * video in memory). Renderers sample the frame at video time v; after the end the last frame stays.
 */
class VideoPic(info: ImageInfo, private val file: File, private val tools: Tools, nowWallMs: Double) : Pic(info) {
    private val probe = VideoProbe.of(tools, file) ?: throw IOException("not a video")
    private val size = VideoMath.fitEven(probe.displayed.first, probe.displayed.second, VideoMath.FRAME_MAX_SIDE)
    private val w = size.first
    private val h = size.second
    private val fps = probe.fps
    private val lock = Object()
    private val slots = Array(RING) { IntArray(w * h) }
    private val slotIndex = LongArray(RING) { -1 }
    private var nextIndex = 0L
    private var wanted = 0L
    private var closed = false
    private var process: Process? = null
    private var audio: Process? = null
    private var decodeGen = 0
    private val frames = Array(RING) { Frame(slots[it], w, h) }
    private val hold = Frame(IntArray(w * h), w, h)
    private var holdValid = false

    init {
        startDecoder(nowWallMs)
    }

    /** (Re)starts the frame decoder where the timeline is at [nowWallMs] (joining late, or after a seek). */
    private fun startDecoder(nowWallMs: Double) {
        synchronized(lock) {
            if (closed) return
            val gen = ++decodeGen
            process?.destroy()
            // keep the newest decoded frame on screen until frames from the new position arrive
            var best = -1
            for (i in 0 until RING) if (slotIndex[i] >= 0 && (best < 0 || slotIndex[i] > slotIndex[best])) best = i
            if (best >= 0) {
                System.arraycopy(slots[best], 0, hold.px, 0, hold.px.size)
                holdValid = true
            }
            java.util.Arrays.fill(slotIndex, -1L)
            val v0 = VideoMath.videoTimeMs(nowWallMs, info.at, info.durationMs)
            val startMs = if (v0 >= info.durationMs) maxOf(0L, info.durationMs - 500) else v0.toLong()
            nextIndex = VideoMath.frameIndex(startMs.toDouble(), fps, 0)
            wanted = nextIndex
            val p = ProcessBuilder(VideoCommand.decode(tools.ffmpeg, file.path, nextIndex * 1000.0 / fps, w, h, fps))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start().also { it.outputStream.close() }
            process = p
            HostServer.daemon("pw-video-decode") { decodeLoop(gen, p) }
            lock.notifyAll()
        }
    }

    /**
     * `seekVideo`: [newInfo] is the same picture with a shifted `image.at`. The decoder restarts at the
     * new position and so does the sound.
     */
    fun reseek(newInfo: ImageInfo, nowWallMs: Double) {
        info = newInfo
        startDecoder(nowWallMs)
        synchronized(lock) {
            val want = audioWanted
            audioWanted = null // force a restart at the new position
            audioGen++
            audio?.destroy()
            audio = null
            if (want != null) restartAudioLocked(want)
        }
    }

    override fun frame(wallMs: Double): Frame? {
        val v = VideoMath.videoTimeMs(wallMs, info.at, info.durationMs)
        val index = VideoMath.frameIndex(v, fps, 0)
        synchronized(lock) {
            if (index > wanted) {
                wanted = index
                lock.notifyAll()
            }
            // the newest decoded frame that is not in the future; else the oldest we have
            var best = -1
            var oldest = -1
            for (i in 0 until RING) {
                val si = slotIndex[i]
                if (si < 0) continue
                if (si <= index && (best < 0 || si > slotIndex[best])) best = i
                if (oldest < 0 || si < slotIndex[oldest]) oldest = i
            }
            val pick = if (best >= 0) best else oldest
            return if (pick >= 0) frames[pick] else if (holdValid) hold else null
        }
    }

    private fun decodeLoop(gen: Int, p: Process) {
        val input = p.inputStream
        val bytes = ByteArray(w * h * 4)
        val ints = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        try {
            while (true) {
                synchronized(lock) {
                    while (!closed && gen == decodeGen && nextIndex > wanted + AHEAD) lock.wait(200)
                    if (closed || gen != decodeGen) return
                }
                var off = 0
                while (off < bytes.size) {
                    val n = input.read(bytes, off, bytes.size - off)
                    if (n < 0) return // end of the video: the last frame stays in the ring
                    off += n
                }
                synchronized(lock) {
                    if (closed || gen != decodeGen) return
                    // overwrite the oldest slot
                    var slot = 0
                    for (i in 1 until RING) if (slotIndex[i] < slotIndex[slot]) slot = i
                    ints.rewind()
                    ints.get(slots[slot])
                    slotIndex[slot] = nextIndex
                    nextIndex++
                }
            }
        } catch (e: Exception) {
            // closed
        } finally {
            p.destroy()
        }
    }

    private var audioWanted: AudioState? = null
    private var audioGen = 0

    /**
     * Applies the host's audio controls. Muting stops playback; unmuting or a new volume (re)starts it
     * at the video's current position, so the sound stays in sync with the wall.
     */
    fun setAudio(state: AudioState?) {
        val want = state?.takeIf { it.enabled }?.clamped()
        synchronized(lock) {
            if (closed || want == audioWanted) return
            audioGen++
            audio?.destroy()
            audio = null
            if (want != null) restartAudioLocked(want) else audioWanted = null
        }
    }

    /** Must hold [lock]. */
    private fun restartAudioLocked(want: AudioState) {
        audioWanted = want
        val gen = ++audioGen
        if (!tools.audio || !probe.hasAudio || !File(tools.ffplay).canExecute()) return
        HostServer.daemon("pw-video-audio") { audioLoop(gen, want) }
    }

    /** Plays the sound track on this computer so that audio time 0 is heard at image.at. */
    private fun audioLoop(gen: Int, state: AudioState) {
        try {
            val wait = info.at - AudioCommand.STARTUP_MS - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            synchronized(lock) {
                if (closed || gen != audioGen) return
                // where the video will be by the time the first sound comes out
                val seek = System.currentTimeMillis() + AudioCommand.STARTUP_MS - info.at
                if (seek >= info.durationMs) return
                audio = ProcessBuilder(AudioCommand.build(tools.ffplay, file.path, state, seek))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            }
        } catch (e: Exception) {
            // no audio then
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            audioGen++
            lock.notifyAll()
            audio?.destroy()
        }
        process?.destroy()
    }

    companion object {
        private const val RING = 6
        private const val AHEAD = 3
    }
}
