package dd.p4u1.photowall

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.LineReader
import dd.p4u1.photowall.core.StreamFallback
import dd.p4u1.photowall.core.StreamPacket
import dd.p4u1.photowall.core.StreamPacketReader
import dd.p4u1.photowall.core.StreamProtocol
import dd.p4u1.photowall.core.StreamQuality
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue

/**
 * "Streaming (v4)" on the device: connects to the host's stream port, decodes its H.264 slice with
 * MediaCodec straight onto a Surface underneath the local layer, and presents every frame at its
 * wall time. Falls back to local rendering when no frame has been presented for 2 s and returns
 * to the stream at the next keyframe.
 */
class StreamPlayer(
    private val deviceId: String,
    private val wallTime: () -> Double,
    /** Called on the main thread whenever [showing] changed. */
    private val onModeChanged: () -> Unit
) : SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private val monitor = Object()
    private val fallback = StreamFallback()
    private var surface: Surface? = null
    private var host: InetAddress? = null
    private var port = 0
    private var active = false
    private var alive = true
    private var socket: Socket? = null
    private var generation = 0
    @Volatile private var turn = 0

    /** True while the video is what the user should see (photo mode): the local layer hides itself. */
    @Volatile var showing = false
        private set

    // ---- debug HUD
    @Volatile var connected = false
        private set
    @Volatile var fps = 0f
        private set
    @Volatile var dropped = 0L
        private set
    @Volatile var decoderName = "-"
        private set
    /** The host's quality level for this device (Q0…Q4), or -1 if the host did not say. */
    @Volatile var level = -1
        private set
    private var gotStream = false

    init {
        HostServer.daemon("pw-stream") { loop() }
    }

    /** Where to stream from (null host = no stream), and whether the activity is in the foreground. */
    fun update(host: InetAddress?, port: Int, active: Boolean) {
        synchronized(monitor) {
            if (host == this.host && port == this.port && active == this.active) return
            this.host = host
            this.port = port
            this.active = active
            generation++
            HostServer.closeQuietly(socket)
            monitor.notifyAll()
        }
    }

    /**
     * Degrees the content is turned inside the display (0 or 180). The video surface does not turn
     * with the views, so the decoder is asked to turn its output instead (Android 6+).
     */
    fun setTurn(degrees: Int) {
        synchronized(monitor) {
            if (degrees == turn) return
            turn = degrees
            generation++
            HostServer.closeQuietly(socket)
            monitor.notifyAll()
        }
    }

    fun shutdown() {
        synchronized(monitor) {
            alive = false
            generation++
            HostServer.closeQuietly(socket)
            monitor.notifyAll()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(monitor) {
            surface = holder.surface
            generation++
            monitor.notifyAll()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(monitor) {
            surface = null
            generation++
            HostServer.closeQuietly(socket)
            monitor.notifyAll()
        }
        // the codec must be off the surface before it goes away
        val deadline = SystemClock.uptimeMillis() + 1000
        while (connected && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(10)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun setShowing(value: Boolean) {
        if (showing == value) return
        showing = value
        main.post(onModeChanged)
    }

    private fun loop() {
        while (true) {
            val h: InetAddress
            val p: Int
            val s: Surface
            val gen: Int
            synchronized(monitor) {
                while (alive && (host == null || surface == null || !active)) {
                    try {
                        monitor.wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (!alive) return
                h = host!!; p = port; s = surface!!; gen = generation
            }
            gotStream = false
            try {
                session(h, p, s, gen)
            } catch (e: Throwable) {
                Log.i(TAG, "stream ended: $e")
            }
            // a host that closes a working stream (quality change, rotation) wants us straight back
            val retryMs = if (gotStream) QUICK_RETRY_MS else RETRY_MS
            connected = false
            fps = 0f
            fallback.onStreamLost()
            setShowing(false)
            synchronized(monitor) {
                if (!alive) return
                if (gen == generation) {
                    try {
                        monitor.wait(retryMs) // the host may not be streaming yet, or went away
                    } catch (e: InterruptedException) {
                        return
                    }
                }
            }
        }
    }

    private fun session(h: InetAddress, p: Int, surface: Surface, gen: Int) {
        val sock = Socket()
        synchronized(monitor) {
            if (gen != generation) return
            socket = sock
        }
        var codec: MediaCodec? = null
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(h, p), 3_000)
            sock.soTimeout = 5_000
            sock.getOutputStream().write((StreamProtocol.hello(deviceId) + "\n").toByteArray(Charsets.UTF_8))
            sock.getOutputStream().flush()
            val lines = LineReader(sock.getInputStream(), 1024)
            val infoLine = lines.readLine() ?: return
            val info = StreamProtocol.parseInfo(infoLine) ?: return
            level = StreamProtocol.parseInfoLevel(infoLine)
            gotStream = true
            sock.soTimeout = 0
            val streamFps = info[2]
            // the rest of the stream is binary; the line reader may already hold some of it
            val packets = StreamPacketReader(object : InputStream() {
                private val one = ByteArray(1)
                override fun read(): Int = if (lines.read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
                override fun read(b: ByteArray, off: Int, len: Int): Int = lines.read(b, off, len)
            })
            val queue = ArrayBlockingQueue<StreamPacket>(QUEUE_PACKETS)
            val reader = HostServer.daemon("pw-stream-read") {
                try {
                    while (true) queue.put(packets.next() ?: break)
                } catch (e: Exception) {
                    // socket closed
                } finally {
                    HostServer.closeQuietly(sock)
                }
            }

            codec = MediaCodec.createDecoderByType(MIME)
            val format = MediaFormat.createVideoFormat(MIME, info[0], info[1])
            // Ask for frames out as soon as they are decoded (API 30+ key; older and other decoders ignore
            // unknown keys). Qualcomm decoders otherwise hold several frames back.
            format.setInteger("low-latency", 1)
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            if (turn != 0) format.setInteger("rotation-degrees", turn) // MediaFormat.KEY_ROTATION, API 23+
            codec.configure(format, surface, null, 0)
            codec.start()
            decoderName = try { codec.name } catch (e: Exception) { "?" }
            connected = true
            decodeLoop(codec, queue, sock, streamFps, gen)
            reader.interrupt()
        } finally {
            HostServer.closeQuietly(sock)
            try {
                codec?.stop()
            } catch (e: Exception) {
            }
            try {
                codec?.release()
            } catch (e: Exception) {
            }
            connected = false
        }
    }

    /**
     * Decodes as far ahead as the codec allows and holds each decoded frame until shortly before its
     * wall time, so slow decoders (and big keyframes) have the whole host lead to work with.
     */
    private fun decodeLoop(codec: MediaCodec, queue: ArrayBlockingQueue<StreamPacket>, sock: Socket, streamFps: Int, gen: Int) {
        val info = MediaCodec.BufferInfo()
        val keyTimes = ArrayDeque<Long>()
        val frameMs = 1000.0 / streamFps
        var waitingForKey = true
        var firstPts = -1L
        var pending = -1
        var pendingPts = 0L
        var pendingKey = false
        // stats
        var statsAt = SystemClock.uptimeMillis()
        var fedCount = 0; var outCount = 0; var presented = 0; var late = 0L; var leadSum = 0.0
        var feedLeadSum = 0.0; var lateLeadSum = 0.0
        var undecoded = 0
        val statsOut = sock.getOutputStream()
        while (gen == generation) {
            var fed = false
            val pkt = queue.peek()
            if (pkt == null) {
                if (sock.isClosed && pending < 0) return
            } else {
                val w = wallTime()
                if ((waitingForKey && !pkt.key) || pkt.ptsMs < w - STALE_MS) {
                    // not decodable yet, or hopelessly old: skip to the next keyframe
                    queue.poll()
                    if (pkt.ptsMs < w - STALE_MS) waitingForKey = true
                    if (firstPts >= 0) undecoded++ // frames thrown away after playback had started
                    continue
                }
                val i = codec.dequeueInputBuffer(0)
                if (i >= 0) {
                    @Suppress("DEPRECATION") // Android 4.4 has only the buffer array
                    val buf = if (Build.VERSION.SDK_INT >= 21) codec.getInputBuffer(i) else codec.inputBuffers[i]
                    if (buf == null || buf.capacity() < pkt.data.size) {
                        codec.queueInputBuffer(i, 0, 0, 0, 0)
                        waitingForKey = true
                    } else {
                        if (firstPts < 0) firstPts = pkt.ptsMs
                        buf.clear()
                        buf.put(pkt.data)
                        if (pkt.key) keyTimes.add(pkt.ptsMs)
                        codec.queueInputBuffer(i, 0, pkt.data.size, (pkt.ptsMs - firstPts) * 1000, 0)
                        waitingForKey = false
                        fedCount++
                        feedLeadSum += pkt.ptsMs - w
                    }
                    queue.poll()
                    fed = true
                }
            }
            if (pending < 0) {
                val o = codec.dequeueOutputBuffer(info, if (fed) 0 else 3_000)
                if (o >= 0) {
                    if (info.size <= 0) {
                        codec.releaseOutputBuffer(o, false)
                    } else {
                        pending = o
                        pendingPts = firstPts + info.presentationTimeUs / 1000
                        while (keyTimes.isNotEmpty() && keyTimes.peek()!! < pendingPts) keyTimes.poll()
                        pendingKey = (keyTimes.isNotEmpty() && keyTimes.peek() == pendingPts) ||
                            (info.flags and MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0
                        outCount++
                    }
                }
            }
            val now = SystemClock.uptimeMillis()
            if (pending >= 0) {
                val w = wallTime()
                val lead = pendingPts - w
                if (lead < -frameMs) {
                    // more than one frame late: drop it
                    codec.releaseOutputBuffer(pending, false)
                    if (pendingKey) fallback.onKeyframeDecoded()
                    pending = -1
                    late++
                    lateLeadSum += lead
                } else if (lead <= RELEASE_AHEAD_MS) {
                    if (Build.VERSION.SDK_INT >= 21) {
                        codec.releaseOutputBuffer(pending, StreamProtocol.renderTimeNs(pendingPts, w, System.nanoTime()))
                    } else {
                        codec.releaseOutputBuffer(pending, true) // Android 4.4: no timed release, show it now
                    }
                    pending = -1
                    presented++
                    leadSum += lead
                    if (fallback.onFramePresented(now, pendingKey)) setShowing(true)
                } else if (!fed) {
                    Thread.sleep(minOf(4L, (lead - RELEASE_AHEAD_MS).toLong()).coerceAtLeast(1L))
                }
            }
            if (fallback.tick(now)) setShowing(false)
            if (now - statsAt >= 1000) {
                fps = presented * 1000f / (now - statsAt)
                dropped += late
                // adaptive quality: tell the host how the last second went
                try {
                    statsOut.write((StreamQuality.stats(presented, late.toInt(), undecoded, queue.size) + "\n").toByteArray(Charsets.UTF_8))
                    statsOut.flush()
                } catch (e: Exception) {
                    return
                }
                undecoded = 0
                if (++statRounds % 5 == 0 || !showing) {
                    Log.i(
                        TAG, "stream: fed=$fedCount out=$outCount shown=$presented late=$late queue=${queue.size} " +
                            "lead=${if (presented > 0) (leadSum / presented).toInt() else -1}ms " +
                            "feedLead=${if (fedCount > 0) (feedLeadSum / fedCount).toInt() else -1}ms " +
                            "lateLead=${if (late > 0) (lateLeadSum / late).toInt() else 0}ms showing=$showing $decoderName"
                    )
                }
                fedCount = 0; outCount = 0; presented = 0; late = 0; leadSum = 0.0; feedLeadSum = 0.0; lateLeadSum = 0.0
                statsAt = now
            }
        }
        if (pending >= 0) {
            try {
                codec.releaseOutputBuffer(pending, false)
            } catch (e: Exception) {
            }
        }
    }

    private var statRounds = 0

    companion object {
        private const val TAG = "PhotoWall"
        private const val MIME = "video/avc"
        private const val RETRY_MS = 2_000L
        private const val QUICK_RETRY_MS = 150L
        /** Roughly four seconds of compressed frames may wait on the device. */
        private const val QUEUE_PACKETS = 240
        /** A decoded frame is queued to the display this long before its wall time. */
        private const val RELEASE_AHEAD_MS = 35.0
        private const val STALE_MS = 1_000.0
    }
}
