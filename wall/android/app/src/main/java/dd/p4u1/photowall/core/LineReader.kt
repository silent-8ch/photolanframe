package dd.p4u1.photowall.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class LineTooLongException(max: Int) : IOException("line longer than $max bytes")

/** Buffered reader of '\n'-terminated UTF-8 lines with a hard per-line size limit. */
class LineReader(private val input: InputStream, private val maxLineBytes: Int) {
    private val buf = ByteArray(8192)
    private var pos = 0
    private var end = 0

    private fun fill(): Boolean {
        val n = input.read(buf, 0, buf.size)
        if (n <= 0) return false
        pos = 0
        end = n
        return true
    }

    /** Next line without its terminator ('\r' stripped too), or null at end of stream. */
    @Throws(IOException::class)
    fun readLine(): String? {
        val out = ByteArrayOutputStream(256)
        while (true) {
            if (pos >= end && !fill()) {
                return if (out.size() == 0) null else finish(out)
            }
            val start = pos
            while (pos < end && buf[pos] != '\n'.code.toByte()) pos++
            if (out.size() + (pos - start) > maxLineBytes) throw LineTooLongException(maxLineBytes)
            out.write(buf, start, pos - start)
            if (pos < end) {
                pos++ // consume '\n'
                return finish(out)
            }
        }
    }

    private fun finish(out: ByteArrayOutputStream): String {
        val bytes = out.toByteArray()
        var len = bytes.size
        if (len > 0 && bytes[len - 1] == '\r'.code.toByte()) len--
        return String(bytes, 0, len, Charsets.UTF_8)
    }

    /** Reads raw bytes (buffered data first); -1 at end of stream. */
    @Throws(IOException::class)
    fun read(dst: ByteArray, off: Int, len: Int): Int {
        if (pos < end) {
            val n = minOf(len, end - pos)
            System.arraycopy(buf, pos, dst, off, n)
            pos += n
            return n
        }
        return input.read(dst, off, len)
    }
}
