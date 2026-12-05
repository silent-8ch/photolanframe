package dd.p4u1.photowall.core

import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class HostAddress(val address: InetAddress, val port: Int)

/** Finds candidate hosts (discovery and/or a manual address). Called on the client thread; may block briefly. */
interface HostLocator {
    fun candidates(): List<HostAddress>
}

/**
 * A frame's control connection: connect, hello, ping every 5 s, drop after 15 s of silence,
 * reconnect forever with backoff. Free of Android types.
 */
class FrameClient(
    private val locator: HostLocator,
    private val listener: Listener,
    private val pingIntervalMs: Long = Protocol.PING_INTERVAL_MS,
    private val silenceTimeoutMs: Int = Protocol.SILENCE_TIMEOUT_MS,
    private val connectTimeoutMs: Int = 4_000,
    private val backoffScale: Double = 1.0,
    private val quickPingGapMs: Long = Protocol.QUICK_PING_GAP_MS,
    /** Monotonic clock in ms (ping `t`). */
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    /** Host clock estimate from ping/pong round trips. */
    val clock = ClockSync()

    /** Wall time W in ms: the local wall clock corrected to the host's. */
    fun wallTimeMs(): Double = clock.wallTimeMs(wallClock().toDouble())

    /** Callbacks arrive on the client's own threads. */
    interface Listener {
        fun onConnected(host: HostAddress)
        fun onDisconnected()
        fun onState(state: WallState)
        fun onError(message: String)
        /** A `ripple` event (world mm, host clock ms). */
        fun onRipple(x: Double, y: Double, at: Double) {}
        /** A `chime` event (PROTOCOL.md, "Chimes (v5)"). */
        fun onChime(event: ChimeEvent) {}
    }

    private class Session(val socket: Socket, val out: OutputStream)

    private val monitor = Object()
    @Volatile private var running = false
    @Volatile private var session: Session? = null
    @Volatile private var helloLine: String? = null
    private var wake = false
    private var thread: Thread? = null
    private var executor: ScheduledThreadPoolExecutor? = null
    private val backoff = Backoff()

    val isConnected: Boolean get() = session != null

    fun start() {
        synchronized(monitor) {
            if (running) return
            running = true
            executor = ScheduledThreadPoolExecutor(1, HostServer.daemonFactory("pw-frame-send")).also {
                // missing on Android 4.4 (API 19); cancelled tasks then just stay queued until due
                try {
                    @Suppress("NewApi")
                    it.removeOnCancelPolicy = true
                } catch (_: NoSuchMethodError) {
                }
            }
            thread = HostServer.daemon("pw-frame") { loop() }
        }
    }

    fun stop() {
        synchronized(monitor) {
            if (!running) return
            running = false
            wake = true
            monitor.notifyAll()
        }
        session?.let { HostServer.closeQuietly(it.socket) }
        executor?.shutdownNow()
        thread?.interrupt()
    }

    /** Drops the current connection (if any) and retries immediately, e.g. after the manual host changed. */
    fun reconnectNow() {
        backoff.reset()
        synchronized(monitor) {
            wake = true
            monitor.notifyAll()
        }
        session?.let { HostServer.closeQuietly(it.socket) }
    }

    /** Sets the hello to send on every connect, and sends it now if connected (screen size changed). */
    fun setHello(line: String) {
        if (line == helloLine) return
        helloLine = line
        send(line)
    }

    /** Queues a line for the host; silently dropped while disconnected. Safe from any thread. */
    fun send(line: String) {
        val ex = executor ?: return
        try {
            ex.execute { write(line) }
        } catch (e: Exception) {
            // shutting down
        }
    }

    private fun write(line: String) {
        val s = session ?: return
        try {
            synchronized(s) {
                s.out.write((line + "\n").toByteArray(Charsets.UTF_8))
                s.out.flush()
            }
        } catch (e: Exception) {
            HostServer.closeQuietly(s.socket)
        }
    }

    private fun sendPing() {
        write(Protocol.ping(monoClock()))
    }

    private fun loop() {
        while (running) {
            val connected = connect()
            if (connected != null) {
                val gotData = runSession(connected.first, connected.second)
                if (gotData) backoff.reset()
            }
            if (!running) break
            sleep((backoff.nextDelayMs() * backoffScale).toLong())
        }
    }

    private fun connect(): Pair<Socket, HostAddress>? {
        val candidates = try {
            locator.candidates()
        } catch (e: Exception) {
            emptyList()
        }
        for (c in candidates) {
            if (!running) return null
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(c.address, c.port), connectTimeoutMs)
                socket.soTimeout = silenceTimeoutMs
                return Pair(socket, c)
            } catch (e: Exception) {
                HostServer.closeQuietly(socket)
            }
        }
        return null
    }

    /** Runs until the socket dies. Returns true if anything was received. */
    private fun runSession(socket: Socket, host: HostAddress): Boolean {
        var received = false
        var pinger: ScheduledFuture<*>? = null
        try {
            val s = Session(socket, socket.getOutputStream())
            session = s
            helloLine?.let { write(it) }
            listener.onConnected(host)
            clock.restart()
            // Three quick pings for a fast clock estimate, then the regular keep-alive.
            for (n in 0 until Protocol.QUICK_PINGS) {
                executor?.schedule({ if (session === s) sendPing() }, n * quickPingGapMs, TimeUnit.MILLISECONDS)
            }
            pinger = executor?.scheduleWithFixedDelay(
                { sendPing() }, pingIntervalMs, pingIntervalMs, TimeUnit.MILLISECONDS
            )
            val reader = LineReader(socket.getInputStream(), MAX_STATE_LINE_BYTES)
            while (running) {
                val line = reader.readLine() ?: break
                received = true
                val o = Protocol.parse(line) ?: continue
                when (Protocol.type(o)) {
                    "state" -> Protocol.decodeState(o)?.let { listener.onState(it) }
                    "pong" -> clock.onPong(
                        Protocol.num(o, "t"), Protocol.num(o, "host"),
                        monoClock().toDouble(), wallClock().toDouble()
                    )
                    "ripple" -> {
                        val x = Protocol.num(o, "x")
                        val y = Protocol.num(o, "y")
                        val at = Protocol.num(o, "at")
                        if (x != null && y != null && at != null) listener.onRipple(x, y, at)
                    }
                    "chime" -> Chimes.decodeEvent(o)?.let { listener.onChime(it) }
                    "error" -> listener.onError(Protocol.cleanText(Protocol.str(o, "message") ?: "Error", 200))
                }
            }
        } catch (e: Exception) {
            // silence timeout or socket error: reconnect
        } finally {
            pinger?.cancel(false)
            session = null
            HostServer.closeQuietly(socket)
            try {
                listener.onDisconnected()
            } catch (e: Exception) {
            }
        }
        return received
    }

    private fun sleep(ms: Long) {
        synchronized(monitor) {
            val deadline = System.nanoTime() + ms * 1_000_000L
            while (running && !wake) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                try {
                    monitor.wait(left)
                } catch (e: InterruptedException) {
                    break
                }
            }
            wake = false
        }
    }

    companion object {
        /** A state line with many devices can be larger than a frame→host message. */
        const val MAX_STATE_LINE_BYTES = 1024 * 1024
    }
}
