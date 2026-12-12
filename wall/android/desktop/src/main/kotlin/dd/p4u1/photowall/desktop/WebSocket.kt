package dd.p4u1.photowall.desktop

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** The server side of RFC 6455, as much as the PC frame page needs: text and binary messages, ping, close. */
object WebSocket {
    const val TEXT = 1
    const val BINARY = 2
    const val CLOSE = 8
    const val PING = 9
    const val PONG = 10
    /** The page only ever sends small JSON lines; anything longer ends the connection. */
    const val MAX_INCOMING = 64 * 1024

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** The request headers of [head] (the request line is skipped), names in lower case. */
    fun headers(head: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (line in head.split('\n').drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            out[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return out
    }

    /** The client's key if these headers ask for a WebSocket, or null. */
    fun key(headers: Map<String, String>): String? {
        if (headers["upgrade"]?.lowercase() != "websocket") return null
        return headers["sec-websocket-key"]?.takeIf { it.length in 1..64 }
    }

    fun accept(key: String): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.ISO_8859_1)))

    fun handshake(key: String): ByteArray =
        ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${accept(key)}\r\n\r\n").toByteArray(Charsets.ISO_8859_1)

    /** One unmasked, unfragmented frame, as a server sends it. */
    fun frame(opcode: Int, payload: ByteArray): ByteArray {
        val n = payload.size
        val head = when {
            n < 126 -> byteArrayOf((0x80 or opcode).toByte(), n.toByte())
            n < 65536 -> byteArrayOf((0x80 or opcode).toByte(), 126, (n ushr 8).toByte(), n.toByte())
            else -> byteArrayOf(
                (0x80 or opcode).toByte(), 127, 0, 0, 0, 0,
                (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()
            )
        }
        return head + payload
    }

    class Message(val opcode: Int, val data: ByteArray) {
        val text: String get() = String(data, Charsets.UTF_8)
    }

    /** Reads a client's (masked) frames and joins fragments into messages. Not thread-safe. */
    class Reader(private val input: InputStream) {
        private var partial: ByteArrayOutputStream? = null
        private var partialOp = 0

        /** The next text, binary, ping, pong or close message; null at the end of the stream. */
        @Throws(IOException::class)
        fun next(): Message? {
            while (true) {
                val b0 = input.read()
                if (b0 < 0) return null
                val b1 = byte()
                val fin = b0 and 0x80 != 0
                val opcode = b0 and 0x0F
                if (b1 and 0x80 == 0) throw IOException("client frames must be masked")
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    len = ((byte() shl 8) or byte()).toLong()
                } else if (len == 127L) {
                    len = 0
                    for (i in 0 until 8) len = (len shl 8) or byte().toLong()
                }
                if (len < 0 || len > MAX_INCOMING) throw IOException("message too long")
                val mask = ByteArray(4)
                full(mask)
                val data = ByteArray(len.toInt())
                full(data)
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                if (opcode >= 8) return Message(opcode, data) // control frames are never fragmented
                if (opcode != 0) {
                    if (fin) return Message(opcode, data)
                    partial = ByteArrayOutputStream().also { it.write(data) }
                    partialOp = opcode
                } else {
                    val p = partial ?: throw IOException("continuation without a start")
                    if (p.size() + data.size > MAX_INCOMING) throw IOException("message too long")
                    p.write(data)
                    if (fin) {
                        partial = null
                        return Message(partialOp, p.toByteArray())
                    }
                }
            }
        }

        private fun byte(): Int {
            val b = input.read()
            if (b < 0) throw EOFException("stream ended inside a frame")
            return b
        }

        private fun full(dst: ByteArray) {
            var off = 0
            while (off < dst.size) {
                val n = input.read(dst, off, dst.size - off)
                if (n < 0) throw EOFException("stream ended inside a frame")
                off += n
            }
        }
    }

    /** Writes whole frames; safe to call from several threads. */
    class Writer(private val out: OutputStream) {
        @Throws(IOException::class)
        fun send(opcode: Int, payload: ByteArray) {
            val f = frame(opcode, payload)
            synchronized(this) {
                out.write(f)
                out.flush()
            }
        }

        fun text(s: String) = send(TEXT, s.toByteArray(Charsets.UTF_8))
        fun binary(b: ByteArray) = send(BINARY, b)
    }
}
