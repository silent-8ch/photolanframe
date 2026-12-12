package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.NetAddr
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware addresses of the machines on the network, from the system's `arp -an`. [mac] never
 * blocks: it answers from the last reading and asks for a new one in the background when that is old.
 */
class ArpTable(
    private val read: () -> String = ::run,
    private val clock: () -> Long = System::currentTimeMillis,
    private val background: (() -> Unit) -> Unit = { work -> HostServer.daemon("pw-arp") { work() } }
) {
    @Volatile private var table: Map<String, String> = emptyMap()
    @Volatile private var readAt = Long.MIN_VALUE
    private val reading = AtomicBoolean(false)

    fun mac(ip: String): String? {
        val now = clock()
        if ((readAt == Long.MIN_VALUE || now - readAt >= FRESH_MS) && reading.compareAndSet(false, true)) {
            background {
                try {
                    table = parse(read())
                } catch (e: Exception) {
                    // no arp command here: nothing to show
                } finally {
                    readAt = clock()
                    reading.set(false)
                }
            }
        }
        return table[ip]
    }

    companion object {
        const val FRESH_MS = 15_000L
        private val LINE = Regex("""\(([0-9.]+)\) at ([0-9A-Fa-f:\-]+)""")

        /** IP -> hardware address from `arp -an` output (macOS, Linux); unfinished entries are left out. */
        fun parse(text: String): Map<String, String> {
            val out = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val m = LINE.find(line) ?: continue
                val ip = NetAddr.lan(m.groupValues[1]) ?: continue
                val mac = NetAddr.mac(m.groupValues[2]) ?: continue
                out[ip] = mac
            }
            return out
        }

        private fun run(): String {
            val p = ProcessBuilder("arp", "-an").redirectErrorStream(true).start()
            p.outputStream.close()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
            return text
        }
    }
}
