package dd.p4u1.photowall.core

import java.io.IOException

class GifFormatException(message: String) : IOException(message)

/**
 * Structure of a GIF file (no pixels decoded): logical screen, per-frame geometry, delays and
 * where each frame's LZW data starts. Pure Kotlin so the host can inspect a GIF without Android
 * classes and frames can address any frame by wall time.
 */
class Gif private constructor(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val frames: Array<Frame>,
    private val globalTableOffset: Int,
    private val globalTableSize: Int
) {
    class Frame(
        val x: Int, val y: Int, val w: Int, val h: Int,
        val interlaced: Boolean,
        val tableOffset: Int, val tableSize: Int,
        val transparent: Int,
        val disposal: Int,
        /** Delay in ms as the timeline uses it (under 20 ms counts as 100 ms). */
        val delayMs: Int,
        /** Offset of the LZW minimum-code-size byte. */
        val dataOffset: Int
    )

    val frameCount: Int get() = frames.size
    val delaysMs: IntArray get() = IntArray(frames.size) { frames[it].delayMs }

    /** Fills [out] (256 entries, opaque ARGB) with the colour table for [f]; false if the frame has none. */
    fun colorTable(f: Frame, out: IntArray): Boolean {
        val off = if (f.tableSize > 0) f.tableOffset else globalTableOffset
        val size = if (f.tableSize > 0) f.tableSize else globalTableSize
        if (size <= 0) return false
        for (i in 0 until 256) {
            if (i < size) {
                val p = off + i * 3
                out[i] = (0xFF shl 24) or ((bytes[p].toInt() and 0xFF) shl 16) or
                    ((bytes[p + 1].toInt() and 0xFF) shl 8) or (bytes[p + 2].toInt() and 0xFF)
            } else {
                out[i] = BLACK
            }
        }
        return true
    }

    companion object {
        const val BLACK = 0xFF000000.toInt()
        const val MAX_FRAMES = 20_000

        /** GIF delay field (hundredths of a second) → timeline ms. */
        fun delayMs(hundredths: Int): Int {
            val ms = hundredths * 10
            return if (ms < 20) 100 else ms
        }

        fun isGif(b: ByteArray, length: Int = b.size): Boolean =
            length >= 6 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() &&
                b[3] == '8'.code.toByte() && (b[4] == '7'.code.toByte() || b[4] == '9'.code.toByte()) &&
                b[5] == 'a'.code.toByte()

        /**
         * Parses the block structure. A file cut off after at least one complete frame yields the
         * complete frames; anything else that is malformed throws [GifFormatException].
         */
        @Throws(GifFormatException::class)
        fun parse(bytes: ByteArray): Gif {
            if (!isGif(bytes)) throw GifFormatException("not a GIF")
            val n = bytes.size
            if (n < 13) throw GifFormatException("truncated GIF header")
            fun u8(p: Int): Int = bytes[p].toInt() and 0xFF
            fun u16(p: Int): Int = u8(p) or (u8(p + 1) shl 8)
            val width = u16(6)
            val height = u16(8)
            if (width == 0 || height == 0) throw GifFormatException("empty GIF canvas")
            val packed = u8(10)
            var pos = 13
            var gctOffset = 0
            var gctSize = 0
            if (packed and 0x80 != 0) {
                gctSize = 1 shl ((packed and 7) + 1)
                gctOffset = pos
                pos += gctSize * 3
                if (pos > n) throw GifFormatException("truncated colour table")
            }
            /** Skips data sub-blocks from [p]; returns the offset after the terminator, or -1 if cut off. */
            fun skipBlocks(p: Int): Int {
                var q = p
                while (true) {
                    if (q >= n) return -1
                    val len = u8(q)
                    q += 1 + len
                    if (len == 0) return q
                }
            }
            val frames = ArrayList<Frame>()
            var transparent = -1
            var disposal = 0
            var delay = 0
            loop@ while (pos < n) {
                when (u8(pos)) {
                    0x3B -> break@loop
                    0x21 -> {
                        if (pos + 2 > n) break@loop
                        val label = u8(pos + 1)
                        if (label == 0xF9 && pos + 8 <= n && u8(pos + 2) == 4) {
                            val p = u8(pos + 3)
                            disposal = (p shr 2) and 7
                            if (disposal > 3) disposal = 0
                            delay = u16(pos + 4)
                            transparent = if (p and 1 != 0) u8(pos + 6) else -1
                        }
                        pos = skipBlocks(pos + 2)
                        if (pos < 0) break@loop
                    }
                    0x2C -> {
                        if (pos + 10 > n) break@loop
                        val fx = u16(pos + 1)
                        val fy = u16(pos + 3)
                        val fw = u16(pos + 5)
                        val fh = u16(pos + 7)
                        val fp = u8(pos + 9)
                        pos += 10
                        var lctOffset = 0
                        var lctSize = 0
                        if (fp and 0x80 != 0) {
                            lctSize = 1 shl ((fp and 7) + 1)
                            lctOffset = pos
                            pos += lctSize * 3
                        }
                        if (pos >= n) break@loop
                        val dataOffset = pos
                        val end = skipBlocks(pos + 1)
                        if (end < 0) break@loop // frame data cut off: keep only the complete frames
                        pos = end
                        if (frames.size >= MAX_FRAMES) throw GifFormatException("too many frames")
                        frames.add(
                            Frame(
                                fx, fy, fw, fh, fp and 0x40 != 0, lctOffset, lctSize, transparent, disposal,
                                delayMs(delay), dataOffset
                            )
                        )
                        transparent = -1
                        disposal = 0
                        delay = 0
                    }
                    else -> break@loop // garbage between blocks: stop at what we have
                }
            }
            if (frames.isEmpty()) throw GifFormatException("GIF has no complete frame")
            return Gif(bytes, width, height, frames.toTypedArray(), gctOffset, gctSize)
        }
    }
}

/** "Timeline" of the Animated GIFs section: which frame is shown at wall time W. */
class GifTimeline(delaysMs: IntArray) {
    private val starts = LongArray(delaysMs.size)
    val totalMs: Long
    val frameCount: Int = delaysMs.size

    init {
        var sum = 0L
        for (i in delaysMs.indices) {
            starts[i] = sum
            sum += delaysMs[i]
        }
        totalMs = sum
    }

    /** t = (W - at) mod Dg, or 0 while W < at. */
    fun phase(wallMs: Double, at: Double): Double {
        if (totalMs <= 0L || wallMs.isNaN() || at.isNaN() || wallMs < at) return 0.0
        val t = (wallMs - at) % totalMs.toDouble()
        return if (t < 0.0 || t >= totalMs) 0.0 else t
    }

    /** Index j whose interval [start_j, start_j + delay_j) contains the phase. */
    fun frameAt(wallMs: Double, at: Double): Int {
        if (frameCount <= 1) return 0
        val t = phase(wallMs, at)
        var lo = 0
        var hi = frameCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= t) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Milliseconds until the shown frame changes (at least 1). */
    fun msUntilNextFrame(wallMs: Double, at: Double): Double {
        if (frameCount <= 1 || totalMs <= 0L) return 1000.0
        if (wallMs < at) return (at - wallMs) + starts[1] // frame 0 is held until the timeline starts
        val t = phase(wallMs, at)
        val j = frameAt(wallMs, at)
        val end = if (j + 1 < frameCount) starts[j + 1] else totalMs
        return (end - t).coerceAtLeast(1.0)
    }
}

/**
 * Composites GIF frames in order onto one opaque canvas (transparency shows black), applying
 * disposal methods. Memory is bounded: the canvas, one saved region for "restore to previous",
 * and fixed LZW tables — never a decoded copy of every frame. Not thread-safe.
 */
class GifCompositor(private val gif: Gif) {
    val width = gif.width
    val height = gif.height
    val canvas: IntArray

    /** The frame the canvas currently shows, or -1 before the first render. */
    var index = -1
        private set

    private val table = IntArray(256)
    private val prefix = ShortArray(4096)
    private val suffix = ByteArray(4096)
    private val stack = ByteArray(4097)
    private var saved: IntArray? = null
    private var savedValid = false

    init {
        if (width.toLong() * height.toLong() > MAX_PIXELS) throw GifFormatException("GIF canvas too large")
        canvas = IntArray(width * height)
        canvas.fill(Gif.BLACK)
    }

    /** Makes the canvas show frame [target], decoding forward (and restarting from 0 when looping back). */
    fun renderTo(target: Int) {
        val t = if (target < 0) 0 else if (target >= gif.frameCount) gif.frameCount - 1 else target
        if (t == index) return
        if (t < index) index = -1
        while (index < t) step(index + 1)
    }

    private fun step(j: Int) {
        if (j == 0) {
            canvas.fill(Gif.BLACK)
            savedValid = false
        } else {
            val prev = gif.frames[j - 1]
            when (prev.disposal) {
                2 -> fillRect(prev, Gif.BLACK)
                3 -> restoreRect(prev)
            }
        }
        val f = gif.frames[j]
        if (f.disposal == 3) saveRect(f)
        if (gif.colorTable(f, table)) decodeFrame(f)
        index = j
    }

    private inline fun forRows(f: Gif.Frame, body: (canvasOffset: Int, count: Int, row: Int, x0: Int) -> Unit) {
        val x0 = maxOf(0, f.x)
        val x1 = minOf(width, f.x + f.w)
        val y0 = maxOf(0, f.y)
        val y1 = minOf(height, f.y + f.h)
        if (x1 <= x0) return
        for (y in y0 until y1) body(y * width + x0, x1 - x0, y - y0, x0)
    }

    private fun fillRect(f: Gif.Frame, color: Int) {
        forRows(f) { off, count, _, _ -> java.util.Arrays.fill(canvas, off, off + count, color) }
    }

    private fun saveRect(f: Gif.Frame) {
        val w = minOf(width, f.x + f.w) - maxOf(0, f.x)
        val h = minOf(height, f.y + f.h) - maxOf(0, f.y)
        if (w <= 0 || h <= 0) {
            savedValid = false
            return
        }
        var s = saved
        if (s == null || s.size < w * h) {
            s = IntArray(w * h)
            saved = s
        }
        forRows(f) { off, count, row, _ -> System.arraycopy(canvas, off, s, row * w, count) }
        savedValid = true
    }

    private fun restoreRect(f: Gif.Frame) {
        val s = saved
        if (!savedValid || s == null) return
        val w = minOf(width, f.x + f.w) - maxOf(0, f.x)
        forRows(f) { off, count, row, _ -> System.arraycopy(s, row * w, canvas, off, count) }
    }

    /** LZW-decodes one frame straight into the canvas. Corrupt or truncated data just ends the frame. */
    private fun decodeFrame(f: Gif.Frame) {
        val data = gif.bytes
        val n = data.size
        val fw = f.w
        val fh = f.h
        if (fw <= 0 || fh <= 0) return
        var pos = f.dataOffset
        if (pos >= n) return
        val minCode = data[pos++].toInt() and 0xFF
        if (minCode < 1 || minCode > 8) return
        val clear = 1 shl minCode
        val eoi = clear + 1
        var available = clear + 2
        var codeSize = minCode + 1
        var codeMask = (1 shl codeSize) - 1
        var oldCode = -1
        var first = 0
        for (c in 0 until clear) {
            prefix[c] = 0
            suffix[c] = c.toByte()
        }
        val transparent = f.transparent
        // output cursor (frame coordinates); rows follow the interlace order when the frame is interlaced
        var px = 0
        var row = 0
        var pass = 0
        var rowsDone = 0
        var top = 0
        var datum = 0
        var bits = 0
        var blockLeft = 0
        val total = fw.toLong() * fh.toLong()
        var written = 0L

        while (written < total) {
            if (top == 0) {
                // read the next code
                var ended = false
                while (bits < codeSize) {
                    if (blockLeft == 0) {
                        if (pos >= n) { ended = true; break }
                        blockLeft = data[pos++].toInt() and 0xFF
                        if (blockLeft == 0) { ended = true; break }
                    }
                    if (pos >= n) { ended = true; break }
                    datum = datum or ((data[pos++].toInt() and 0xFF) shl bits)
                    bits += 8
                    blockLeft--
                }
                if (ended) return
                var code = datum and codeMask
                datum = datum ushr codeSize
                bits -= codeSize
                if (code == clear) {
                    codeSize = minCode + 1
                    codeMask = (1 shl codeSize) - 1
                    available = clear + 2
                    oldCode = -1
                    continue
                }
                if (code == eoi) return
                if (oldCode == -1) {
                    if (code >= clear) return // corrupt: first code after a clear must be a literal
                    stack[top++] = suffix[code]
                    oldCode = code
                    first = code
                } else {
                    if (code > available) return // corrupt: code not in the table
                    val inCode = code
                    if (code == available) {
                        stack[top++] = first.toByte()
                        code = oldCode
                    }
                    while (code >= clear) {
                        if (top >= 4096) return
                        stack[top++] = suffix[code]
                        code = prefix[code].toInt()
                    }
                    first = suffix[code].toInt() and 0xFF
                    stack[top++] = first.toByte()
                    if (available < 4096) {
                        prefix[available] = oldCode.toShort()
                        suffix[available] = first.toByte()
                        available++
                        if ((available and codeMask) == 0 && available < 4096) {
                            codeSize++
                            codeMask = (1 shl codeSize) - 1
                        }
                    }
                    oldCode = inCode
                }
            }
            // emit one pixel
            top--
            val idx = stack[top].toInt() and 0xFF
            if (idx != transparent) {
                val cx = f.x + px
                val cy = f.y + row
                if (cx >= 0 && cx < width && cy >= 0 && cy < height) canvas[cy * width + cx] = table[idx]
            }
            written++
            px++
            if (px == fw) {
                px = 0
                rowsDone++
                if (!f.interlaced) {
                    row = rowsDone
                } else {
                    row += INTERLACE_STEP[pass]
                    while (row >= fh && pass < 3) {
                        pass++
                        row = INTERLACE_START[pass]
                    }
                    if (row >= fh) return
                }
            }
        }
    }

    companion object {
        /** 2048 × 2048: the largest canvas a relayed GIF can have. */
        const val MAX_PIXELS = 2048L * 2048L
        private val INTERLACE_START = intArrayOf(0, 4, 2, 1)
        private val INTERLACE_STEP = intArrayOf(8, 8, 4, 2)
    }
}

/**
 * Decides, from wall time alone, what a GIF player should do next so the frame on screen is the
 * one the shared timeline asks for *at the moment it asks*: the next frame is prepared ahead of
 * time and swapped in on its boundary; a player that has fallen behind jumps straight to the frame
 * that will be current once its decode finishes instead of showing stale ones. Not thread-safe.
 */
class GifPacer(private val timeline: GifTimeline) {
    sealed class Step {
        /** Swap in the frame prepared earlier; it is due now. */
        data class ShowPrepared(val index: Int) : Step()
        /** Behind (or first frame): composite straight to [index] and show it as soon as it is ready. */
        data class RenderAndShow(val index: Int) : Step()
        /** The frame on screen is current: composite [index] off screen so it is ready on time. */
        data class Prepare(val index: Int) : Step()
        /** Nothing to do for [ms] milliseconds (until the next frame boundary). */
        data class Wait(val ms: Double) : Step()
    }

    /** Frame on screen, or -1. */
    var shown = -1
        private set
    /** Frame held ready off screen, or -1. */
    var prepared = -1
        private set
    private var aheadSinceMs = 0.0
    private var aheadUntilMs = 0.0

    /** Timeline frames that were never shown because the device was behind. */
    var skipped = 0L
        private set

    /**
     * The next step at wall time [wallMs]. [decodeCostMs] is the expected time to composite one frame;
     * the caller must carry out a Show/Render/Prepare step before asking again.
     */
    fun next(wallMs: Double, at: Double, decodeCostMs: Double): Step {
        val n = timeline.frameCount
        if (n <= 0) return Step.Wait(1000.0)
        val due = timeline.frameAt(wallMs, at)
        // A frame shown slightly early by the look-ahead stays up until the timeline reaches it.
        val early = due != shown && wallMs < aheadUntilMs && wallMs >= aheadSinceMs
        if (due != shown && !early) {
            if (prepared == due) {
                countSkips(due)
                shown = due
                prepared = -1
                return Step.ShowPrepared(due)
            }
            // not ready: aim for the frame that will be current when the decode completes
            val cost = if (decodeCostMs.isNaN() || decodeCostMs < 0.0) 0.0 else minOf(decodeCostMs, MAX_LOOKAHEAD_MS)
            val target = timeline.frameAt(wallMs + cost, at)
            countSkips(target)
            shown = target
            prepared = -1
            aheadSinceMs = wallMs
            aheadUntilMs = if (target != due) wallMs + cost else wallMs
            return Step.RenderAndShow(target)
        }
        if (n > 1) {
            val nextIndex = (shown + 1) % n
            if (prepared != nextIndex) {
                prepared = nextIndex
                return Step.Prepare(nextIndex)
            }
        }
        if (early) return Step.Wait((aheadUntilMs - wallMs).coerceAtLeast(1.0))
        return Step.Wait(timeline.msUntilNextFrame(wallMs, at))
    }

    private fun countSkips(target: Int) {
        if (shown < 0) return
        val n = timeline.frameCount
        val forward = ((target - shown) % n + n) % n
        if (forward > 1) skipped += forward - 1
    }

    companion object {
        const val MAX_LOOKAHEAD_MS = 2000.0
    }
}
