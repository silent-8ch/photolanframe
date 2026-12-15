package dd.p4u1.photowall.core

import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** `state.stream`: the host renders every device's slice and streams it on this port. */
data class StreamInfo(val port: Int, val fps: Int)

/** "Streaming (v4)" wire format and the small pure rules around it. */
object StreamProtocol {
    const val PORT = 47803
    const val FPS = 60
    const val HEADER_BYTES = 13
    const val FLAG_KEY = 1
    const val MAX_PAYLOAD = 8 * 1024 * 1024
    const val MAX_SIDE = 1280
    const val MIN_SIDE = 16
    /** The default for [leadMs]. */
    const val LEAD_MS = 250L
    const val MIN_LEAD_MS = 100L
    const val MAX_LEAD_MS = 2000L
    /**
     * The host renders this far ahead of its wall time. Devices show each frame at its own wall time,
     * so a host may raise this (set once, before streaming starts) to ride out a slow network.
     */
    @Volatile var leadMs = LEAD_MS
    const val KEYFRAME_SECONDS = 2
    const val FALLBACK_MS = 2000L

    fun hello(id: String): String = JSONObject().put("type", "streamHello").put("id", id).toString()

    /** [level] (the host's quality level for this device) is an extra field for the HUD; older readers ignore it. */
    fun info(width: Int, height: Int, fps: Int, level: Int? = null): String {
        val o = JSONObject().put("type", "streamInfo").put("width", width).put("height", height).put("fps", fps)
        if (level != null) o.put("level", level)
        return o.toString()
    }

    /** The quality level in a `streamInfo` line, or -1 when the host did not say. */
    fun parseInfoLevel(line: String): Int {
        val o = Protocol.parse(line) ?: return -1
        return (Protocol.int(o, "level") ?: -1).let { if (it in 0..StreamQuality.MAX_LEVEL) it else -1 }
    }

    /** The device id of a `streamHello` line, or null. */
    fun parseHello(line: String): String? {
        val o = Protocol.parse(line) ?: return null
        if (Protocol.type(o) != "streamHello") return null
        val id = Protocol.str(o, "id") ?: return null
        return if (id.isEmpty() || id.length > Protocol.MAX_ID_LENGTH) null else id
    }

    /** [width, height, fps] of a `streamInfo` line, or null if it is not a usable one. */
    fun parseInfo(line: String): IntArray? {
        val o = Protocol.parse(line) ?: return null
        if (Protocol.type(o) != "streamInfo") return null
        val w = Protocol.int(o, "width") ?: return null
        val h = Protocol.int(o, "height") ?: return null
        val fps = Protocol.int(o, "fps") ?: FPS
        if (w !in MIN_SIDE..4096 || h !in MIN_SIDE..4096 || fps !in 1..240) return null
        return intArrayOf(w, h, fps)
    }

    fun decodeStream(o: JSONObject?): StreamInfo? {
        if (o == null) return null
        val port = Protocol.int(o, "port") ?: return null
        val fps = Protocol.int(o, "fps") ?: FPS
        if (port !in 1..65535 || fps !in 1..240) return null
        return StreamInfo(port, fps)
    }

    /**
     * Render size for a device surface: scaled down uniformly so the longer side is at most 1280 px,
     * then each side rounded down to an even number (minimum 16).
     */
    fun renderSize(widthPx: Int, heightPx: Int, maxSide: Int = MAX_SIDE): Pair<Int, Int> {
        val longer = maxOf(widthPx, heightPx, 1).toLong()
        var w = widthPx.toLong()
        var h = heightPx.toLong()
        if (longer > maxSide) {
            w = w * maxSide / longer
            h = h * maxSide / longer
        }
        return Pair(even(w.toInt()), even(h.toInt()))
    }

    private fun even(v: Int): Int = maxOf(MIN_SIDE, v - (v and 1))

    /** Target bitrate: 2 Mbps for a 1280 × 720 frame, scaled with pixel count, at least 300 kbps. */
    fun bitrate(width: Int, height: Int): Int =
        maxOf(300_000L, 2_000_000L * width * height / (1280L * 720L)).toInt()

    /** Fills [dst] (13 bytes) with a packet header. */
    fun header(dst: ByteArray, length: Int, ptsMs: Long, key: Boolean) {
        dst[0] = (length ushr 24).toByte(); dst[1] = (length ushr 16).toByte()
        dst[2] = (length ushr 8).toByte(); dst[3] = length.toByte()
        for (i in 0 until 8) dst[4 + i] = (ptsMs ushr (56 - 8 * i)).toByte()
        dst[12] = (if (key) FLAG_KEY else 0).toByte()
    }

    fun writePacket(out: OutputStream, header: ByteArray, ptsMs: Long, key: Boolean, payload: ByteArray) {
        header(header, payload.size, ptsMs, key)
        out.write(header, 0, HEADER_BYTES)
        out.write(payload)
    }

    /**
     * When to present a frame, on the `System.nanoTime()` base: now + (pts - W).
     * [wallNowMs] is the device's wall time W (its clock plus the host offset).
     */
    fun renderTimeNs(ptsMs: Long, wallNowMs: Double, nanoNow: Long): Long =
        nanoNow + Math.round((ptsMs - wallNowMs) * 1_000_000.0)

    /** A frame already more than one frame interval late is dropped. */
    fun isLate(ptsMs: Long, wallNowMs: Double, fps: Int): Boolean = wallNowMs - ptsMs > 1000.0 / fps
}

class StreamPacket(val ptsMs: Long, val key: Boolean, val data: ByteArray)

/** Reads stream packets; rejects absurd lengths instead of allocating them. */
class StreamPacketReader(private val input: InputStream) {
    private val head = ByteArray(StreamProtocol.HEADER_BYTES)

    /** The next packet, or null at a clean end of stream. */
    @Throws(IOException::class)
    fun next(): StreamPacket? {
        if (!readFully(head, head.size, true)) return null
        val len = ((head[0].toInt() and 0xFF) shl 24) or ((head[1].toInt() and 0xFF) shl 16) or
            ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
        if (len <= 0 || len > StreamProtocol.MAX_PAYLOAD) throw IOException("bad stream packet length $len")
        var pts = 0L
        for (i in 0 until 8) pts = (pts shl 8) or (head[4 + i].toLong() and 0xFF)
        val key = head[12].toInt() and StreamProtocol.FLAG_KEY != 0
        val data = ByteArray(len)
        readFully(data, len, false)
        return StreamPacket(pts, key, data)
    }

    private fun readFully(dst: ByteArray, len: Int, eofOk: Boolean): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(dst, off, len - off)
            if (n < 0) {
                if (off == 0 && eofOk) return false
                throw EOFException("stream ended inside a packet")
            }
            off += n
        }
        return true
    }
}

/**
 * Splits an H.264 Annex-B byte stream into access units at access-unit delimiters (NAL type 9),
 * which the encoder is asked to insert. Each emitted unit starts with its AUD's start code;
 * `key` is true when the unit contains an IDR slice (NAL type 5). Not thread-safe.
 */
class AccessUnitSplitter(private val sink: (data: ByteArray, key: Boolean) -> Unit) {
    private var buf = ByteArray(64 * 1024)
    private var len = 0
    private var scan = 0
    private var hasIdr = false

    fun feed(src: ByteArray, off: Int, count: Int) {
        if (len + count > buf.size) {
            if (len + count > MAX_UNIT) { // runaway data without delimiters: start over
                len = 0; scan = 0; hasIdr = false
                if (count > MAX_UNIT) return
            }
            if (len + count > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + count))
        }
        System.arraycopy(src, off, buf, len, count)
        len += count
        var i = scan
        while (i + 3 < len) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 1) {
                val type = buf[i + 3].toInt() and 0x1F
                val start = if (i > 0 && buf[i - 1].toInt() == 0) i - 1 else i
                if (type == 9 && start > 0) {
                    sink(buf.copyOfRange(0, start), hasIdr)
                    System.arraycopy(buf, start, buf, 0, len - start)
                    len -= start
                    i -= start
                    hasIdr = false
                } else if (type == 5) {
                    hasIdr = true
                }
                i += 3
            } else {
                i++
            }
        }
        scan = i
    }

    /** Emits whatever is buffered (the last unit of a finished stream). */
    fun flush() {
        if (len > 0) sink(buf.copyOfRange(0, len), hasIdr)
        len = 0; scan = 0; hasIdr = false
    }

    companion object {
        const val MAX_UNIT = StreamProtocol.MAX_PAYLOAD
    }
}

/**
 * Stream vs local rendering: local whenever there is no stream or no frame has been presented for
 * 2 s; back to the stream at the next keyframe. Not thread-safe.
 */
class StreamFallback(private val timeoutMs: Long = StreamProtocol.FALLBACK_MS) {
    var streaming = false
        private set
    private var lastFrameMs = 0L
    private var armed = false

    /**
     * A keyframe came out of the decoder but was too late to show. The picture after it is still
     * complete, so the next frame that is presented may switch to the stream.
     */
    fun onKeyframeDecoded() {
        armed = true
    }

    /** A frame was presented. Returns true if the mode changed (to streaming). */
    fun onFramePresented(nowMs: Long, key: Boolean): Boolean {
        lastFrameMs = nowMs
        if (key) armed = true
        if (!streaming && armed) {
            streaming = true
            return true
        }
        return false
    }

    /** Call regularly. Returns true if the mode changed (to local). */
    fun tick(nowMs: Long): Boolean {
        if (streaming && nowMs - lastFrameMs > timeoutMs) {
            streaming = false
            armed = false
            return true
        }
        return false
    }

    /** The connection is gone. Returns true if the mode changed (to local). */
    fun onStreamLost(): Boolean {
        val was = streaming
        streaming = false
        armed = false
        return was
    }
}

/** "Adaptive stream quality": the level table and the per-device controller the host runs. */
object StreamQuality {
    class Level(val fps: Int, val maxSide: Int)

    val LEVELS = arrayOf(Level(60, 1280), Level(30, 1280), Level(30, 960), Level(30, 720), Level(20, 540))
    val MAX_LEVEL = LEVELS.size - 1

    fun level(n: Int): Level = LEVELS[n.coerceIn(0, MAX_LEVEL)]

    /** Render size at [level]: the device surface scaled so its longer side fits the level's cap, even, ≥ 16. */
    fun renderSize(widthPx: Int, heightPx: Int, level: Int): Pair<Int, Int> =
        StreamProtocol.renderSize(widthPx, heightPx, level(level).maxSide)

    /** `{"type":"streamStats",...}`: counts for the last second. */
    fun stats(shown: Int, late: Int, dropped: Int, queue: Int): String =
        JSONObject().put("type", "streamStats").put("shown", shown).put("late", late).put("dropped", dropped)
            .put("queue", queue).toString()

    /** [shown, late, dropped, queue] of a `streamStats` line (missing or negative counts are 0), or null. */
    fun parseStats(line: String): IntArray? {
        val o = Protocol.parse(line) ?: return null
        if (Protocol.type(o) != "streamStats") return null
        fun n(key: String) = (Protocol.int(o, key) ?: 0).coerceIn(0, 100_000)
        return intArrayOf(n("shown"), n("late"), n("dropped"), n("queue"))
    }

    /**
     * The optional `diag` text of a `streamStats` line (what the device's decoder is doing), for the
     * host's log only: printable ASCII, at most 160 characters; null when there is none.
     */
    fun parseDiag(line: String): String? {
        val o = Protocol.parse(line) ?: return null
        if (Protocol.type(o) != "streamStats") return null
        val text = (o.opt("diag") as? String ?: return null).filter { it in ' '..'~' }.take(160)
        return text.ifEmpty { null }
    }
}

/**
 * The host's quality level for one device. Steps down after 3 consecutive reports with
 * late + dropped above 10% of the level's frame rate; steps up after 60 s in which late + dropped
 * stayed within 3% of the frames sent (a few late frames are the network, not the level); a step
 * up that has to be undone within 60 s blocks further step-ups for 10 minutes.
 * A device that never reports stays where it is (level 0). Not thread-safe.
 */
class QualityController(private val clock: () -> Long) {
    var level = 0
        private set
    private var badReports = 0
    private var windowStart = -1L
    private var windowBad = 0L
    private var lastStepUpAt = Long.MIN_VALUE / 2
    private var noStepUpUntil = Long.MIN_VALUE / 2

    /** Feeds one per-second report. Returns the new level if it changed, else null. */
    fun onStats(late: Int, dropped: Int): Int? {
        val now = clock()
        val bad = late + dropped
        val fps = StreamQuality.level(level).fps
        if (windowStart < 0) {
            windowStart = now // the first report starts the window; its own counts are not part of it
            windowBad = 0
        } else {
            windowBad += bad
            val elapsed = now - windowStart
            if (elapsed >= STEP_UP_AFTER_MS) {
                if (windowBad * 1_000_000 > TOLERATED_PER_MILLE * fps * elapsed) {
                    windowStart = now // too many late frames for a step up: start a new window
                    windowBad = 0
                } else if (level > 0 && now >= noStepUpUntil && bad * 10 <= fps) {
                    level--
                    lastStepUpAt = now
                    reset()
                    return level
                }
            }
        }
        if (bad * 10 > fps) {
            if (++badReports >= BAD_REPORTS && level < StreamQuality.MAX_LEVEL) {
                if (now - lastStepUpAt < RETRY_WINDOW_MS) noStepUpUntil = now + BACKOFF_MS
                level++
                reset()
                return level
            }
        } else {
            badReports = 0
        }
        return null
    }

    private fun reset() {
        badReports = 0
        windowStart = -1
        windowBad = 0
    }

    companion object {
        const val BAD_REPORTS = 3
        const val STEP_UP_AFTER_MS = 60_000L
        /** Late + dropped frames a step-up window may contain, per thousand frames sent. */
        const val TOLERATED_PER_MILLE = 30L
        const val RETRY_WINDOW_MS = 60_000L
        const val BACKOFF_MS = 600_000L
    }
}
