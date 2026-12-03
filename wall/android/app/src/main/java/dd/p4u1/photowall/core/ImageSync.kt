package dd.p4u1.photowall.core

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Keeps the frame's on-disk copy of the relayed image in step with `state.image`.
 * Fetches `GET /image/<rev>` from the host over a plain socket and retries until it succeeds.
 */
class ImageSync(
    private val dir: File,
    private val retryDelayMs: Long = 3_000,
    private val onReady: (File, ImageInfo) -> Unit
) {
    private class Want(val host: InetAddress, val info: ImageInfo)

    private val monitor = Object()
    private var want: Want? = null
    private var have: ImageInfo? = null
    private var running = false
    private var thread: Thread? = null

    val imageFile: File get() = File(dir, "frame-image.jpg")
    private val metaFile: File get() = File(dir, "frame-image.json")

    /** The image cached by a previous run, if any. */
    fun cached(): ImageInfo? {
        return try {
            if (!imageFile.isFile || !metaFile.isFile) return null
            Protocol.decodeImage(JSONObject(metaFile.readText(Charsets.UTF_8)))
        } catch (e: Exception) {
            null
        }
    }

    fun start() {
        synchronized(monitor) {
            if (running) return
            running = true
            dir.mkdirs()
            have = cached()
            thread = HostServer.daemon("pw-image-sync") { loop() }
        }
    }

    fun stop() {
        synchronized(monitor) {
            running = false
            want = null
            monitor.notifyAll()
        }
    }

    /** Declares which image the wall currently shows; fetched if it is not the cached one. */
    fun want(host: InetAddress, info: ImageInfo) {
        synchronized(monitor) {
            val w = want
            if (w != null && w.host == host && w.info.sameFile(info) && w.info.port == info.port) return
            want = Want(host, info)
            monitor.notifyAll()
        }
    }

    private fun loop() {
        while (true) {
            val w: Want
            synchronized(monitor) {
                while (running && (want == null || want!!.info.sameFile(have))) {
                    try {
                        monitor.wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (!running) return
                w = want!!
            }
            val ok = try {
                fetch(w.host, w.info)
                true
            } catch (e: Exception) {
                false
            }
            if (ok) {
                synchronized(monitor) { have = w.info }
                try {
                    onReady(imageFile, w.info)
                } catch (e: Exception) {
                }
            } else {
                synchronized(monitor) {
                    if (running && want === w) {
                        try {
                            monitor.wait(retryDelayMs)
                        } catch (e: InterruptedException) {
                            return
                        }
                    }
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun fetch(host: InetAddress, info: ImageInfo) {
        val tmp = File(dir, "frame-image.tmp")
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, info.port), 5_000)
            socket.soTimeout = 15_000
            socket.getOutputStream().apply {
                write("GET /image/${info.rev} HTTP/1.1\r\nHost: photowall\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reader = LineReader(socket.getInputStream(), 4096)
            val status = reader.readLine() ?: throw IOException("no response")
            val parts = status.split(' ')
            if (parts.size < 2 || parts[1] != "200") throw IOException("HTTP status: $status")
            var length = -1L
            var headers = 0
            while (true) {
                val h = reader.readLine() ?: throw IOException("truncated headers")
                if (h.isEmpty()) break
                if (++headers > 100) throw IOException("too many headers")
                val colon = h.indexOf(':')
                if (colon > 0 && h.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                    length = h.substring(colon + 1).trim().toLongOrNull() ?: -1L
                }
            }
            if (length > MAX_BYTES) throw IOException("image too large")
            var total = 0L
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(16 * 1024)
                while (length < 0 || total < length) {
                    val max = if (length < 0) buf.size else minOf(buf.size.toLong(), length - total).toInt()
                    val n = reader.read(buf, 0, max)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw IOException("image too large")
                    out.write(buf, 0, n)
                }
            }
            if (total == 0L || (length >= 0 && total != length)) throw IOException("truncated image")
            metaFile.delete() // never leave old metadata describing a new file
            if (!tmp.renameTo(imageFile)) {
                imageFile.delete()
                if (!tmp.renameTo(imageFile)) throw IOException("could not store image")
            }
            val meta = JSONObject().put("rev", info.rev).put("width", info.width).put("height", info.height)
                .put("port", info.port).put("url", info.url).put("at", info.at).put("kind", info.kind).put("durationMs", info.durationMs)
            metaFile.writeText(meta.toString(), Charsets.UTF_8)
        } finally {
            HostServer.closeQuietly(socket)
            tmp.delete()
        }
    }

    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}
