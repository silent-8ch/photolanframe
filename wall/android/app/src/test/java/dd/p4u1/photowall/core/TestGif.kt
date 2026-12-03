package dd.p4u1.photowall.core

import java.io.ByteArrayOutputStream

/** A minimal GIF89a writer for tests (real variable-width LZW, optional interlacing). */
object TestGif {
    class F(
        val w: Int, val h: Int, val pixels: IntArray,
        val x: Int = 0, val y: Int = 0,
        val delayCs: Int = 10, val disposal: Int = 0, val transparent: Int = -1,
        val interlaced: Boolean = false, val localTable: IntArray? = null, val withGce: Boolean = true
    )

    val PALETTE = intArrayOf(0x000000, 0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF, 0xFFFF00, 0x00FFFF, 0xFF00FF)

    fun build(width: Int, height: Int, frames: List<F>, palette: IntArray? = PALETTE, trailer: Boolean = true): ByteArray {
        val o = ByteArrayOutputStream()
        o.write("GIF89a".toByteArray())
        le16(o, width); le16(o, height)
        if (palette != null) {
            o.write(0x80 or (tableBits(palette.size) - 1)); o.write(0); o.write(0)
            writeTable(o, palette)
        } else {
            o.write(0); o.write(0); o.write(0)
        }
        // a Netscape loop extension, to prove application extensions are skipped
        o.write(byteArrayOf(0x21, 0xFF.toByte(), 11)); o.write("NETSCAPE2.0".toByteArray()); o.write(byteArrayOf(3, 1, 0, 0, 0))
        for (f in frames) {
            if (f.withGce) {
                o.write(0x21); o.write(0xF9); o.write(4)
                o.write((f.disposal shl 2) or (if (f.transparent >= 0) 1 else 0))
                le16(o, f.delayCs)
                o.write(if (f.transparent >= 0) f.transparent else 0)
                o.write(0)
            }
            o.write(0x2C)
            le16(o, f.x); le16(o, f.y); le16(o, f.w); le16(o, f.h)
            var packed = if (f.interlaced) 0x40 else 0
            val lt = f.localTable
            if (lt != null) packed = packed or 0x80 or (tableBits(lt.size) - 1)
            o.write(packed)
            if (lt != null) writeTable(o, lt)
            val colours = (lt ?: palette)!!.size
            val minCode = maxOf(2, tableBits(colours))
            val ordered = if (f.interlaced) interlace(f.pixels, f.w, f.h) else f.pixels
            o.write(minCode)
            val data = lzw(minCode, ordered)
            var p = 0
            while (p < data.size) {
                val n = minOf(255, data.size - p)
                o.write(n); o.write(data, p, n); p += n
            }
            o.write(0)
        }
        if (trailer) o.write(0x3B)
        return o.toByteArray()
    }

    private fun le16(o: ByteArrayOutputStream, v: Int) { o.write(v and 0xFF); o.write((v shr 8) and 0xFF) }

    private fun tableBits(colours: Int): Int {
        var bits = 1
        while ((1 shl bits) < colours) bits++
        return bits
    }

    private fun writeTable(o: ByteArrayOutputStream, colours: IntArray) {
        val size = 1 shl tableBits(colours.size)
        for (i in 0 until size) {
            val c = if (i < colours.size) colours[i] else 0
            o.write((c shr 16) and 0xFF); o.write((c shr 8) and 0xFF); o.write(c and 0xFF)
        }
    }

    /** Rows in file order for an interlaced frame. */
    fun interlace(pixels: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(pixels.size)
        var n = 0
        val starts = intArrayOf(0, 4, 2, 1)
        val steps = intArrayOf(8, 8, 4, 2)
        for (pass in 0..3) {
            var row = starts[pass]
            while (row < h) {
                System.arraycopy(pixels, row * w, out, n * w, w)
                n++
                row += steps[pass]
            }
        }
        return out
    }

    fun lzw(minCode: Int, indices: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        var acc = 0
        var bits = 0
        fun emit(code: Int, size: Int) {
            acc = acc or (code shl bits)
            bits += size
            while (bits >= 8) { out.write(acc and 0xFF); acc = acc ushr 8; bits -= 8 }
        }
        val clear = 1 shl minCode
        val eoi = clear + 1
        var codeSize = minCode + 1
        var next = clear + 2
        val dict = HashMap<Int, Int>()
        emit(clear, codeSize)
        if (indices.isEmpty()) {
            emit(eoi, codeSize)
        } else {
            var prefix = indices[0]
            for (i in 1 until indices.size) {
                val k = indices[i]
                val key = (prefix shl 8) or k
                val found = dict[key]
                if (found != null) {
                    prefix = found
                } else {
                    emit(prefix, codeSize)
                    dict[key] = next++
                    if (next == 4096) {
                        emit(clear, codeSize)
                        dict.clear()
                        codeSize = minCode + 1
                        next = clear + 2
                    } else if (next > (1 shl codeSize)) {
                        codeSize++
                    }
                    prefix = k
                }
            }
            emit(prefix, codeSize)
            if (next + 1 > (1 shl codeSize) && codeSize < 12) codeSize++
            emit(eoi, codeSize)
        }
        if (bits > 0) out.write(acc and 0xFF)
        return out.toByteArray()
    }
}
