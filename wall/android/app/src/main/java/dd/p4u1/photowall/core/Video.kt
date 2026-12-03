package dd.p4u1.photowall.core

import java.io.File
import java.io.IOException

/** What a host needs to know about a video it relays. */
class VideoInfo(val width: Int, val height: Int, val durationMs: Long)

/**
 * Video support, provided only by the desktop host ("Videos (stream host only)"). A host without
 * one answers video URLs with the error "Videos need the Mac host".
 */
interface VideoHandler {
    /**
     * Probes [file]; if it is a playable video, writes its poster JPEG (the frame at 10% of the
     * duration, ≤ 2048 px) to [poster] and returns its displayed size and duration. Returns null
     * when the file is not a video after all.
     */
    @Throws(IOException::class)
    fun probe(file: File, poster: File): VideoInfo?
}

object VideoMath {
    const val NEEDS_MAC = "Videos need the Mac host"
    const val POSTER_MAX_SIDE = 2048
    const val FRAME_MAX_SIDE = 1280

    /** Video time v = clamp(W - image.at, 0, durationMs). */
    fun videoTimeMs(wallMs: Double, at: Long, durationMs: Long): Double =
        Limits.clamp(wallMs - at, 0.0, maxOf(0L, durationMs).toDouble())

    /** The poster is the frame at 10% of the duration. */
    fun posterTimeMs(durationMs: Long): Long = maxOf(0L, durationMs) / 10

    /** Displayed size after rotation metadata (90°/270° swap the sides). */
    fun displayedSize(width: Int, height: Int, rotationDeg: Int): Pair<Int, Int> {
        val r = ((rotationDeg % 360) + 360) % 360
        return if (r == 90 || r == 270) Pair(height, width) else Pair(width, height)
    }

    /** [width] × [height] scaled down so the longest side is ≤ [maxSide], both sides even (≥ 2); never upscaled. */
    fun fitEven(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
        val longer = maxOf(width, height, 1).toLong()
        var w = width.toLong()
        var h = height.toLong()
        if (longer > maxSide) {
            w = w * maxSide / longer
            h = h * maxSide / longer
        }
        fun even(v: Long) = maxOf(2, (v - (v and 1)).toInt())
        return Pair(even(w), even(h))
    }

    /** Index of the decoded frame shown at video time [vMs] for a constant [fps], within [frameCount] frames. */
    fun frameIndex(vMs: Double, fps: Double, frameCount: Long): Long {
        if (fps <= 0.0 || vMs.isNaN() || vMs <= 0.0) return 0
        val i = Math.floor(vMs * fps / 1000.0 + 1e-9).toLong()
        return if (frameCount > 0 && i >= frameCount) frameCount - 1 else i
    }

    /**
     * True when the first bytes of a file look like a video container (MP4/MOV/M4V, WebM/Matroska,
     * AVI) rather than a picture. ISO-BMFF still-image brands (HEIC/AVIF) are not videos.
     */
    fun looksLikeVideo(head: ByteArray, length: Int = head.size): Boolean {
        if (length < 12) return false
        fun ascii(off: Int, s: String): Boolean {
            if (off + s.length > length) return false
            for (i in s.indices) if (head[off + i] != s[i].code.toByte()) return false
            return true
        }
        if (ascii(4, "ftyp")) {
            for (brand in STILL_BRANDS) if (ascii(8, brand)) return false
            return true
        }
        if (ascii(4, "moov") || ascii(4, "mdat") || ascii(4, "wide") || ascii(4, "free") || ascii(4, "skip")) return true
        if (head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()) return true
        if (ascii(0, "RIFF") && ascii(8, "AVI ")) return true
        return false
    }

    private val STILL_BRANDS = listOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "avif", "avis")
}
