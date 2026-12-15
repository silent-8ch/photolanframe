package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.AccessUnitSplitter
import dd.p4u1.photowall.core.DeviceStatsCodec
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.LineReader
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.QualityController
import dd.p4u1.photowall.core.StreamQuality
import dd.p4u1.photowall.core.StreamPacket
import dd.p4u1.photowall.core.StreamNumbers
import dd.p4u1.photowall.core.StreamProtocol
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Builds the ffmpeg command line for one device's encoder. */
object EncoderCommand {
    /**
     * [nobuffer] passes `-fflags nobuffer`. With the ffmpeg 7 on the Windows PC that flag does the
     * opposite of what it says for a raw video pipe: every frame waits inside ffmpeg until the next one
     * arrives (measured: libx264 5 ms without it, a whole frame interval more with it), so it is left
     * out there. It stays on the Mac, where the timings were measured with it.
     */
    fun build(
        ffmpeg: String, width: Int, height: Int, fps: Int, videotoolbox: Boolean, amf: Boolean = false,
        nobuffer: Boolean = !Platform.windows
    ): List<String> {
        val bitrate = StreamProtocol.bitrate(width, height)
        val gop = fps * StreamProtocol.KEYFRAME_SECONDS
        val cmd = ArrayList<String>(listOf(ffmpeg, "-hide_banner", "-loglevel", "error"))
        if (nobuffer) cmd.addAll(listOf("-fflags", "nobuffer"))
        cmd.addAll(
            listOf(
                "-probesize", "32",
                "-analyzeduration", "0", "-f", "rawvideo", "-pix_fmt", "bgr0", "-video_size", "${width}x$height",
                "-framerate", fps.toString(), "-i", "pipe:0", "-an"
            )
        )
        if (amf) {
            // AMD's hardware encoder (Windows). It ignores -g for keyframes, so they are asked for one by one,
            // and each then comes as an IDR with its parameter sets. It writes access unit delimiters itself.
            cmd.addAll(
                listOf(
                    "-c:v", "h264_amf", "-usage", "ultralowlatency", "-quality", "speed", "-profile:v", "constrained_baseline",
                    "-rc", "cbr", "-forced_idr", "1", "-force_key_frames", "expr:eq(mod(n,$gop),0)"
                )
            )
        } else if (videotoolbox) {
            // +low_delay switches VideoToolbox to its low-latency rate control: measured ~85 ms through the pipe
            // instead of ~185 ms (11 frames) without it, which used up the whole 250 ms lead.
            cmd.addAll(
                listOf(
                    "-c:v", "h264_videotoolbox", "-profile:v", "constrained_baseline", "-realtime", "1", "-allow_sw", "1",
                    "-flags", "+low_delay"
                )
            )
        } else {
            cmd.addAll(
                listOf(
                    "-c:v", "libx264", "-profile:v", "baseline", "-tune", "zerolatency", "-preset", "veryfast",
                    "-x264-params", "keyint=$gop:min-keyint=$gop:scenecut=0:repeat-headers=1"
                )
            )
        }
        // level 4.0 allows 245760 macroblocks per second; only claim it when the stream fits
        val macroblocks = ((width + 15) / 16).toLong() * ((height + 15) / 16) * fps
        if (macroblocks <= 245_760) cmd.addAll(listOf("-level:v", "4.0"))
        cmd.addAll(
            listOf(
                "-pix_fmt", "yuv420p", "-bf", "0", "-g", gop.toString(), "-b:v", bitrate.toString(),
                "-maxrate", (bitrate * 3 / 2).toString(), "-bufsize", bitrate.toString()
            )
        )
        if (!amf) cmd.addAll(listOf("-bsf:v", "h264_metadata=aud=insert"))
        cmd.addAll(listOf("-flush_packets", "1", "-f", "h264", "pipe:1"))
        return cmd
    }

    /** Encodes a few black frames with h264_amf to nowhere: exit 0 only where an AMD card can really do it. */
    fun amfTest(ffmpeg: String): List<String> = listOf(
        ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "color=c=black:s=640x360:r=30", "-frames:v", "5",
        "-c:v", "h264_amf", "-usage", "ultralowlatency", "-profile:v", "constrained_baseline", "-pix_fmt", "yuv420p", "-f", "null", "-"
    )

    /**
     * VideoToolbox holds about 5 frames whatever the frame rate (measured ~100 ms at 60 fps, ~200 ms at 30,
     * ~300 ms at 20), so below [VIDEOTOOLBOX_MIN_FPS] it would use up the 250 ms lead and every frame
     * would arrive late; libx264 (zerolatency) stays near 100 ms there.
     */
    fun useVideotoolbox(available: Boolean, fps: Int): Boolean = available && fps >= VIDEOTOOLBOX_MIN_FPS

    /**
     * h264_amf holds one frame whatever the frame rate (measured through the pipe: 22 ms at 60 fps,
     * 39 ms at 30) where libx264 holds none, so like VideoToolbox it is only for the full frame rate.
     * The slower levels are smaller pictures that libx264 does cheaply.
     */
    fun useAmf(available: Boolean, fps: Int): Boolean = available && fps >= VIDEOTOOLBOX_MIN_FPS

    const val VIDEOTOOLBOX_MIN_FPS = 60
}

/**
 * The stream channel (port 47803): each device connects, says `streamHello`, and gets its own
 * render thread and encoder for as long as the socket lives.
 */
class StreamServer(
    private val host: HostServer,
    private val scene: Scene,
    private val tools: Tools,
    private val port: Int,
    private val fps: Int,
    /**
     * `videotoolbox` (default) means hardware where there is some: VideoToolbox on a Mac, an AMD card's
     * h264_amf on Windows. `x264` is software: ~20 ms latency, about a third of a core per 720p stream.
     */
    private val encoderChoice: String = "videotoolbox"
) {
    private var socket: ServerSocket? = null
    private val streams = HashMap<String, DeviceStream>()
    /** Quality level per device id, remembered while the host runs. Guarded by itself. */
    private val quality = HashMap<String, QualityController>()
    @Volatile private var running = false
    @Volatile private var videotoolbox = true
    @Volatile private var amf = false

    fun start() {
        val encoders = if (encoderChoice == "x264") "" else tools.run(listOf(tools.ffmpeg, "-hide_banner", "-encoders"), 20) ?: ""
        videotoolbox = encoders.contains("h264_videotoolbox")
        // ffmpeg lists h264_amf on every Windows PC; only a test tells whether this one has the card for it
        amf = !videotoolbox && Platform.windows && encoders.contains("h264_amf") &&
            tools.run(EncoderCommand.amfTest(tools.ffmpeg), 20) != null
        println("stream encoder: " + if (videotoolbox) "h264_videotoolbox" else if (amf) "h264_amf (hardware)" else "libx264 (software)")
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port), 16)
        socket = s
        running = true
        HostServer.daemon("pw-stream-accept") {
            while (running) {
                val c = try { s.accept() } catch (e: Exception) { break }
                HostServer.daemon("pw-stream-hello") { handshake(c) }
            }
        }
        HostServer.daemon("pw-stream-stats") {
            while (running) {
                try { Thread.sleep(10_000) } catch (e: InterruptedException) { break }
                val all = synchronized(streams) { ArrayList(streams.values) }
                for (d in all) d.logStats()
            }
        }
    }

    /** The host's numbers for [id]'s stream, or null when it is not streaming (PROTOCOL.md, "Device stats"). */
    fun numbers(id: String): StreamNumbers? = synchronized(streams) { streams[id] }?.numbers

    fun stop() {
        running = false
        HostServer.closeQuietly(socket)
        val all = synchronized(streams) { ArrayList(streams.values).also { streams.clear() } }
        for (d in all) d.close()
    }

    private fun handshake(c: Socket) {
        try {
            c.soTimeout = 5_000
            c.tcpNoDelay = true
            val lines = LineReader(c.getInputStream(), 1024)
            val line = lines.readLine()
            val id = line?.let { StreamProtocol.parseHello(it) }
            scene.refresh()
            val dev = id?.let { host.snapshot().device(it) }
            if (id == null || dev == null) { // unknown id: close
                HostServer.closeQuietly(c)
                return
            }
            c.soTimeout = 0
            c.sendBufferSize = 256 * 1024
            // a device that never sends streamStats simply stays at level 0
            val controller = synchronized(quality) { quality.getOrPut(id) { QualityController { System.currentTimeMillis() } } }
            val level = synchronized(quality) { controller.level }
            val q = StreamQuality.level(level)
            val streamFps = minOf(fps, q.fps)
            val (w, h) = StreamQuality.renderSize(dev.widthPx, dev.heightPx, level)
            c.getOutputStream().write((StreamProtocol.info(w, h, streamFps, level) + "\n").toByteArray(Charsets.UTF_8))
            c.getOutputStream().flush()
            val stream = DeviceStream(id, dev.name, dev.widthPx, dev.heightPx, w, h, c, streamFps, level, lines, controller)
            val old = synchronized(streams) { streams.put(id, stream) } // one stream per device: the new one wins
            old?.close()
            stream.start()
        } catch (e: Exception) {
            HostServer.closeQuietly(c)
        }
    }

    private inner class DeviceStream(
        val id: String, val name: String, val devW: Int, val devH: Int, val w: Int, val h: Int, val socket: Socket,
        private val fps: Int, private val level: Int, private val lines: LineReader, private val controller: QualityController
    ) {
        private val closed = AtomicBoolean(false)
        private val queue = ArrayBlockingQueue<StreamPacket>(SEND_QUEUE)
        private val ptsQueue = ConcurrentLinkedQueue<Long>()
        private val renderer = DeviceRenderer(w, h)
        private val bytes = ByteArray(w * h * 4)
        private val ints = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        @Volatile private var encoder: Process? = null
        private var encoderIn: OutputStream? = null
        private var dropping = false // encoder-reader thread only
        private var useVideotoolbox = EncoderCommand.useVideotoolbox(videotoolbox, fps)
        private var useAmf = EncoderCommand.useAmf(amf, fps)
        private var encoderStartedAt = 0L
        /** The encoder now running has produced output: it has finished starting up. */
        @Volatile private var encoderSpoke = false
        // stats
        private val rendered = AtomicLong(); private val encoded = AtomicLong(); private val skipped = AtomicLong()
        private val dropped = AtomicLong(); private val renderNs = AtomicLong()
        private var statsAt = System.nanoTime()
        /** Never reset, unlike [encoded]: the per-report encode fps is taken from it. */
        private val encodedTotal = AtomicLong()
        @Volatile var numbers: StreamNumbers = StreamNumbers(level, 0.0, 0, 0, 0)
        /** What the device last said about its decoder, if it says anything. */
        @Volatile private var diag: String? = null
        /** Reports in a row that showed no frame. */
        @Volatile private var silentReports = 0

        fun start() {
            HostServer.daemon("pw-stream-send") { sendLoop() }
            HostServer.daemon("pw-stream-render") { renderLoop() }
            HostServer.daemon("pw-stream-stats-in") { statsLoop() }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            HostServer.closeQuietly(socket)
            stopEncoder()
            queue.clear()
            queue.offer(POISON)
            synchronized(streams) { if (streams[id] === this) streams.remove(id) }
        }

        /** The only thing a device sends after its hello: per-second streamStats, which drive its quality level. */
        private fun statsLoop() {
            var reportNs = System.nanoTime()
            var reportEncoded = encodedTotal.get()
            try {
                while (!closed.get()) {
                    val line = lines.readLine() ?: break
                    val st = StreamQuality.parseStats(line) ?: continue
                    diag = StreamQuality.parseDiag(line)
                    if (st[0] == 0 && diag != null) silentReports++ else silentReports = 0
                    val now = System.nanoTime()
                    val total = encodedTotal.get()
                    numbers = DeviceStatsCodec.streamNumbers(level, total - reportEncoded, (now - reportNs) / 1e6, st)
                    reportNs = now
                    reportEncoded = total
                    val changed = synchronized(quality) { controller.onStats(st[1], st[2]) }
                    if (changed != null) {
                        val q = StreamQuality.level(changed)
                        println("stream $name: quality Q$level -> Q$changed (${q.fps} fps, <= ${q.maxSide} px); restarting its stream")
                        break // closing makes the device reconnect and get the new streamInfo
                    }
                }
            } catch (e: Exception) {
                // socket closed
            } finally {
                close()
            }
        }

        private fun startEncoder() {
            ptsQueue.clear()
            encoderSpoke = false
            val p = ProcessBuilder(EncoderCommand.build(tools.ffmpeg, w, h, fps, useVideotoolbox, useAmf))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            encoder = p
            encoderIn = p.outputStream
            encoderStartedAt = System.currentTimeMillis()
            HostServer.daemon("pw-stream-encode") { readEncoder(p) }
        }

        private fun stopEncoder() {
            val p = encoder ?: return
            encoder = null
            HostServer.closeQuietly(encoderIn)
            encoderIn = null
            p.destroy()
        }

        /** One render thread per device: frame n is for wall time T0 + n * 1000 / fps, rendered leadMs early. */
        private fun renderLoop() {
            val frameMs = 1000.0 / fps
            var t0 = System.currentTimeMillis() + StreamProtocol.leadMs.toDouble()
            var n = 0L
            try {
                while (!closed.get()) {
                    scene.refresh()
                    val shot = scene.shot
                    val dev = shot?.state?.device(id)
                    // rotation changed the surface: close, the device reconnects for a new streamInfo
                    if (shot == null || dev == null || dev.widthPx != devW || dev.heightPx != devH) break
                    if (shot.state.mode != Mode.PHOTO) {
                        // nothing is rendered for arrange mode; a fresh encoder afterwards starts with a keyframe
                        stopEncoder()
                        Thread.sleep(50)
                        continue
                    }
                    if (encoder == null || encoder?.isAlive != true) {
                        if (encoder != null && System.currentTimeMillis() - encoderStartedAt < 3_000 && (useVideotoolbox || useAmf)) {
                            println("stream $name: the hardware encoder failed, falling back to libx264")
                            useVideotoolbox = false
                            useAmf = false
                        }
                        stopEncoder()
                        startEncoder()
                        primeEncoder(shot, dev, frameMs)
                        t0 = System.currentTimeMillis() + StreamProtocol.leadMs.toDouble()
                        n = 0
                    }
                    // the next frame on the grid that is still leadMs in the future; frames we are too late for are skipped
                    val now = System.currentTimeMillis()
                    val due = Math.ceil((now + StreamProtocol.leadMs - t0) / frameMs).toLong()
                    if (due > n) {
                        skipped.addAndGet(due - n)
                        n = due
                    }
                    val wall = t0 + n * frameMs
                    val sleep = (wall - StreamProtocol.leadMs - System.currentTimeMillis()).toLong()
                    if (sleep > 0) Thread.sleep(sleep)
                    val t = System.nanoTime()
                    renderer.render(scene, shot, dev, wall)
                    ints.rewind()
                    ints.put(renderer.pixels)
                    renderNs.addAndGet(System.nanoTime() - t)
                    ptsQueue.add(Math.round(wall))
                    try {
                        encoderIn?.write(bytes) // blocks if the encoder is behind; the grid above then skips frames
                        encoderIn?.flush()
                    } catch (e: Exception) {
                        continue // encoder died: restarted on the next pass
                    }
                    rendered.incrementAndGet()
                    n++
                }
            } catch (e: InterruptedException) {
                // closing
            } catch (e: Throwable) {
                println("stream $name: render stopped: $e")
            } finally {
                renderer.dispose()
                close()
            }
        }

        /**
         * An encoder takes a while to start (ffmpeg itself, then the hardware encoder: about half a second
         * here). Frames written meanwhile queue up inside ffmpeg and all come out late, which the device
         * reports and the quality controller answers by stepping down, which starts another encoder.
         * So the encoder first gets just two frames (the second pushes the first out of an encoder that
         * holds one), and the regular frames begin once something has come out. Those two are the
         * stream's keyframe and the frame after it; they are late, and the device decodes them unseen.
         */
        private fun primeEncoder(shot: Scene.Shot, dev: dd.p4u1.photowall.core.Device, frameMs: Double) {
            val wall = System.currentTimeMillis() + StreamProtocol.leadMs.toDouble()
            try {
                for (i in 0 until 2) {
                    val at = wall + i * frameMs
                    renderer.render(scene, shot, dev, at)
                    ints.rewind()
                    ints.put(renderer.pixels)
                    ptsQueue.add(Math.round(at))
                    encoderIn?.write(bytes)
                    encoderIn?.flush()
                    rendered.incrementAndGet()
                }
            } catch (e: java.io.IOException) {
                return // the encoder died: the render loop sees that on its next pass
            }
            val deadline = System.currentTimeMillis() + PRIME_TIMEOUT_MS
            while (!encoderSpoke && !closed.get() && encoder?.isAlive == true && System.currentTimeMillis() < deadline) Thread.sleep(3)
        }

        /** Splits the encoder's Annex-B output into access units and stamps them with wall times in frame order. */
        private fun readEncoder(p: Process) {
            val splitter = AccessUnitSplitter { data, key ->
                val pts = ptsQueue.poll() ?: return@AccessUnitSplitter
                encoded.incrementAndGet()
                encodedTotal.incrementAndGet()
                // a socket that cannot keep up loses non-key frames until the next keyframe
                if (dropping && !key) {
                    dropped.incrementAndGet()
                } else if (queue.offer(StreamPacket(pts, key, data))) {
                    dropping = false
                } else {
                    dropping = true
                    dropped.incrementAndGet()
                }
            }
            val buf = ByteArray(64 * 1024)
            try {
                val input = p.inputStream
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (p === encoder) encoderSpoke = true
                    splitter.feed(buf, 0, n)
                }
            } catch (e: Exception) {
                // encoder stopped
            }
        }

        private fun sendLoop() {
            val header = ByteArray(StreamProtocol.HEADER_BYTES)
            try {
                val out = socket.getOutputStream()
                while (!closed.get()) {
                    val pkt = queue.take()
                    if (pkt === POISON) break
                    StreamProtocol.writePacket(out, header, pkt.ptsMs, pkt.key, pkt.data)
                    out.flush()
                }
            } catch (e: Exception) {
                // device went away
            } finally {
                close()
            }
        }

        fun logStats() {
            val now = System.nanoTime()
            val sec = (now - statsAt) / 1e9
            statsAt = now
            val r = rendered.getAndSet(0)
            val e = encoded.getAndSet(0)
            val ns = renderNs.getAndSet(0)
            println(
                String.format(
                    java.util.Locale.US, "stream %-16s Q%d %dx%d@%d  render %.1f fps (%.1f ms/frame)  encode %.1f fps  skipped %d  dropped %d  %s",
                    name.take(16), level, w, h, fps, r / sec, if (r > 0) ns / 1e6 / r else 0.0, e / sec,
                    skipped.getAndSet(0), dropped.getAndSet(0), if (useAmf) "amf" else if (useVideotoolbox) "videotoolbox" else "libx264"
                )
            )
            // A device that shows nothing of its stream says why, as far as it knows.
            val d = diag
            if (d != null && silentReports >= 3) println("stream $name shows no frames: $d")
        }
    }

    companion object {
        /** About half a second of frames may wait for a slow socket before non-key frames are dropped. */
        private const val SEND_QUEUE = 30
        /** A starting encoder that has said nothing after this long is no longer waited for. */
        private const val PRIME_TIMEOUT_MS = 3_000L
        private val POISON = StreamPacket(0, false, ByteArray(0))
    }
}
