package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.StreamPacket
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Fragmented MP4 for the PC frame page: a browser's own video player (Media Source Extensions)
 * takes H.264 only in this wrapping, one `moof`+`mdat` per frame after an init segment.
 * Times are in milliseconds (timescale 1000).
 */
object Fmp4 {
    const val TIMESCALE = 1000

    /** The NAL units of an Annex-B access unit, without their start codes. */
    fun nals(au: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < au.size) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 1) {
                if (start >= 0) add(out, au, start, i)
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start >= 0) add(out, au, start, au.size)
        return out
    }

    /** A NAL never ends in a zero byte, so trailing zeros belong to the next start code. */
    private fun add(out: MutableList<ByteArray>, au: ByteArray, from: Int, to: Int) {
        var end = to
        while (end > from && au[end - 1].toInt() == 0) end--
        if (end > from) out.add(au.copyOfRange(from, end))
    }

    fun type(nal: ByteArray): Int = nal[0].toInt() and 0x1F

    /** The `codecs` value for this SPS, e.g. `avc1.42c01f`. */
    fun codec(sps: ByteArray): String =
        "avc1." + (1..3).joinToString("") { String.format("%02x", sps[it].toInt() and 0xFF) }

    /** The sample for one frame: each NAL behind its 4-byte length. Parameter sets and delimiters are left out. */
    fun sample(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (n in nals) {
            val t = type(n)
            if (t == 7 || t == 8 || t == 9) continue
            out.write(int(n.size))
            out.write(n)
        }
        return out.toByteArray()
    }

    fun init(width: Int, height: Int, sps: ByteArray, pps: ByteArray): ByteArray {
        val matrix = int(0x10000) + ByteArray(12) + int(0x10000) + ByteArray(12) + int(0x40000000)
        val avcC = box(
            "avcC", byteArrayOf(1, sps[1], sps[2], sps[3], 0xFF.toByte(), 0xE1.toByte()) +
                short(sps.size) + sps + byteArrayOf(1) + short(pps.size) + pps
        )
        val avc1 = box(
            "avc1", ByteArray(6) + short(1) + ByteArray(16) + short(width) + short(height) +
                int(0x480000) + int(0x480000) + ByteArray(4) + short(1) + ByteArray(32) + short(0x18) + short(0xFFFF) + avcC
        )
        val stbl = box(
            "stbl", full("stsd", 0, 0, int(1) + avc1) + full("stts", 0, 0, int(0)) + full("stsc", 0, 0, int(0)) +
                full("stsz", 0, 0, int(0) + int(0)) + full("stco", 0, 0, int(0))
        )
        val minf = box(
            "minf", full("vmhd", 0, 1, ByteArray(8)) +
                box("dinf", full("dref", 0, 0, int(1) + full("url ", 0, 1, ByteArray(0)))) + stbl
        )
        val mdia = box(
            "mdia", full("mdhd", 0, 0, int(0) + int(0) + int(TIMESCALE) + int(0) + short(0x55C4) + short(0)) +
                full("hdlr", 0, 0, int(0) + "vide".toByteArray() + ByteArray(12) + "VideoHandler".toByteArray() + ByteArray(1)) + minf
        )
        val tkhd = full(
            "tkhd", 0, 7, int(0) + int(0) + int(1) + int(0) + int(0) + ByteArray(8) + short(0) + short(0) + short(0) + short(0) +
                matrix + int(width shl 16) + int(height shl 16)
        )
        val mvhd = full(
            "mvhd", 0, 0, int(0) + int(0) + int(TIMESCALE) + int(0) + int(0x10000) + short(0x100) + ByteArray(10) +
                matrix + ByteArray(24) + int(2)
        )
        val mvex = box("mvex", full("trex", 0, 0, int(1) + int(1) + int(0) + int(0) + int(0)))
        return box("ftyp", "isom".toByteArray() + int(0x200) + "isomiso6avc1mp41".toByteArray()) +
            box("moov", mvhd + box("trak", tkhd + mdia) + mvex)
    }

    /** One frame: decoded at [timeMs] (from the start of the stream), shown for [durationMs]. */
    fun segment(sequence: Int, timeMs: Long, durationMs: Int, key: Boolean, sample: ByteArray): ByteArray {
        val flags = if (key) 0x02000000 else 0x01010000 // depends on no other frame / on others and not a sync sample
        fun moof(dataOffset: Int): ByteArray = box(
            "moof", full("mfhd", 0, 0, int(sequence)) + box(
                "traf", full("tfhd", 0, 0x020000, int(1)) + full("tfdt", 1, 0, long(timeMs)) +
                    full("trun", 0, 0x000701, int(1) + int(dataOffset) + int(durationMs) + int(sample.size) + int(flags))
            )
        )
        val size = moof(0).size
        return moof(size + 8) + box("mdat", sample)
    }

    private fun box(type: String, body: ByteArray): ByteArray = int(body.size + 8) + type.toByteArray(Charsets.ISO_8859_1) + body

    private fun full(type: String, version: Int, flags: Int, body: ByteArray): ByteArray =
        box(type, int((version shl 24) or flags) + body)

    private fun int(v: Int): ByteArray = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun short(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun long(v: Long): ByteArray = int((v ushr 32).toInt()) + int(v.toInt())
}

/**
 * Turns one device's stream packets into what the PC frame page is sent. Each start is a text
 * `init` (the codec, and the wall time of media time 0) and the binary init segment; then one
 * binary segment per frame. A frame goes out when the next one arrives, so that it lasts exactly
 * until then: the browser's player stalls at any gap. Whenever the frames stop following on
 * (the encoder restarted, or its picture format changed), it starts again at the next keyframe.
 * Not thread-safe.
 */
class Fmp4Stream(private val width: Int, private val height: Int, fps: Int) {
    sealed class Out {
        class Text(val json: String) : Out()
        class Binary(val bytes: ByteArray) : Out()
    }

    private class Held(val pts: Long, val key: Boolean, val sample: ByteArray)

    private val frameMs = maxOf(1, 1000 / maxOf(1, fps))
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var started = false
    private var base = 0L
    private var held: Held? = null
    private var sequence = 0

    fun push(pkt: StreamPacket): List<Out> {
        val out = ArrayList<Out>()
        val nals = Fmp4.nals(pkt.data)
        val newSps = nals.firstOrNull { Fmp4.type(it) == 7 && it.size >= 4 }
        val newPps = nals.firstOrNull { Fmp4.type(it) == 8 }
        val sample = Fmp4.sample(nals)
        if (sample.isEmpty()) return out
        val h = held
        if (started && h != null) {
            val changed = (newSps != null && !newSps.contentEquals(sps)) || (newPps != null && !newPps.contentEquals(pps))
            if (changed || pkt.ptsMs <= h.pts || pkt.ptsMs - h.pts > GAP_MS) {
                out.add(Out.Binary(Fmp4.segment(++sequence, h.pts - base, frameMs, h.key, h.sample)))
                started = false
                held = null
            }
        }
        if (newSps != null) sps = newSps
        if (newPps != null) pps = newPps
        if (!started) {
            val s = sps
            val p = pps
            if (!pkt.key || s == null || p == null) return out // nothing can be shown before a keyframe
            base = pkt.ptsMs
            started = true
            out.add(Out.Text(JSONObject().put("type", "init").put("codec", Fmp4.codec(s)).put("base", base).toString()))
            out.add(Out.Binary(Fmp4.init(width, height, s, p)))
        } else if (h != null) {
            out.add(Out.Binary(Fmp4.segment(++sequence, h.pts - base, (pkt.ptsMs - h.pts).toInt(), h.key, h.sample)))
        }
        held = Held(pkt.ptsMs, pkt.key, sample)
        return out
    }

    companion object {
        /** Frames further apart than this are not one run of video. */
        const val GAP_MS = 1000L
    }
}
