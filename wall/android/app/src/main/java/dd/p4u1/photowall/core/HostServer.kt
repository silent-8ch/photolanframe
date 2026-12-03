package dd.p4u1.photowall.core

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ImageSize(val width: Int, val height: Int)

/** Decodes [src], downsamples to the relay limit and writes a JPEG to [dst]. */
interface ImageProcessor {
    @Throws(IOException::class)
    fun process(src: File, dst: File): ImageSize
}

/** Downloads [url] into [dst]. */
interface ImageFetcher {
    @Throws(IOException::class)
    fun fetch(url: String, dst: File, maxBytes: Long, timeoutMs: Int)
}

/** http/https download with manual, re-validated redirects and a hard size cap. */
class HttpImageFetcher : ImageFetcher {
    override fun fetch(url: String, dst: File, maxBytes: Long, timeoutMs: Int) {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            if (!Protocol.isHttpUrl(current)) throw IOException("only http/https URLs are allowed")
            val conn = URL(current).openConnection() as? HttpURLConnection
                ?: throw IOException("only http/https URLs are allowed")
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "PhotoWall/1")
                conn.setRequestProperty("Accept", "image/*,*/*;q=0.5")
                val code = conn.responseCode
                if (code in 300..399 && code != 304) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("redirect without location")
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code != 200) throw IOException("HTTP $code")
                val declared = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
                if (declared != null && declared > maxBytes) throw IOException("image larger than limit")
                conn.inputStream.use { input -> copyLimited(input, dst, maxBytes) }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("too many redirects")
    }

    companion object {
        const val MAX_REDIRECTS = 5
        /** Hard ceiling for one whole download (the 30 s spec timeout applies per connect/read). */
        const val MAX_TOTAL_NANOS = 5L * 60 * 1_000_000_000L

        fun copyLimited(input: InputStream, dst: File, maxBytes: Long) {
            FileOutputStream(dst).use { out ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                val started = System.nanoTime()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("image larger than limit")
                    // The per-read timeout alone would let a drip-feeding server hold the relay worker forever.
                    if (System.nanoTime() - started > MAX_TOTAL_NANOS) throw IOException("download too slow")
                    out.write(buf, 0, n)
                }
                if (total == 0L) throw IOException("empty response")
            }
        }
    }
}

/**
 * The Photo Wall host: control server (newline-delimited JSON), image HTTP server, state
 * persistence and image relay. Free of Android types so it runs in JVM tests.
 */
class HostServer(
    private val dir: File,
    private val processor: ImageProcessor,
    private val requestedControlPort: Int = Protocol.CONTROL_PORT,
    private val requestedImagePort: Int = Protocol.IMAGE_PORT,
    private val silenceTimeoutMs: Int = Protocol.SILENCE_TIMEOUT_MS,
    private val fetcher: ImageFetcher = HttpImageFetcher(),
    private val log: (String) -> Unit = {},
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** The host's current local-time offset from UTC, in minutes. */
    private val tzOffsetMin: () -> Int = { java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000 },
    /** Advertised in state when this host streams video (desktop host only). */
    private val stream: StreamInfo? = null,
    /** Sees every event line (`ripple`, `nav`) the host broadcasts. */
    private val eventListener: ((String) -> Unit)? = null,
    /** Video support; only the desktop host has one. */
    private val videoHandler: VideoHandler? = null,
    /** The desktop host has audio controls (`audio` in state, `setAudio`); phone hosts ignore them. */
    private val audioControls: Boolean = false,
    /** `--no-audio`: `audio.enabled` is always reported false. */
    private val audioForcedOff: Boolean = false,
    /** Screen sharing; only the desktop host has it. */
    private val screenSupport: ScreenSupport? = null
) {
    private val lock = Any()
    private val persistLock = Any()
    private var state = HostState()
    private val conns = HashSet<Conn>()
    private var controlSocket: ServerSocket? = null
    private var imageSocket: ServerSocket? = null
    @Volatile private var running = false
    private val persistPending = AtomicBoolean(false)
    // all guarded by lock
    private var lastBroadcastNs = 0L
    private var flushScheduled = false
    private var bounceFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private var bounceSeq = -1L
    /** Latest `deviceStats` per device id, host receive time in `at`. Not persisted. */
    private val deviceStats = HashMap<String, DeviceStats>()

    /** The desktop host's per-device stream numbers (null when that device is not streaming). */
    @Volatile var streamNumbers: ((String) -> StreamNumbers?)? = null

    /** Latest gravity per device id with the host ms it arrived (guarded by lock). */
    private val gravity = HashMap<String, Pair<Vec3, Long>>()

    /** A calibration step being captured (guarded by lock). */
    private class Capturing(val step: String, val distanceMm: Double, val until: Long, val conn: Conn) {
        val faces = HashMap<String, ArrayList<SenseFace>>()
    }
    private var capturing: Capturing? = null
    /** Finished captures per step, until `finish` or `reset` (guarded by lock). */
    private val captures = LinkedHashMap<String, CalibrationMath.Capture>()

    /** Sees every validated `sense` (device id, host ms received, report); the desktop host's audience uses it. */
    @Volatile var senseListener: ((String, Long, SenseReport) -> Unit)? = null

    private var scheduler: ScheduledThreadPoolExecutor? = null
    private var imageWorker: ThreadPoolExecutor? = null
    private var httpPool: ThreadPoolExecutor? = null

    val controlPort: Int get() = controlSocket?.localPort ?: -1
    val imagePort: Int get() = imageSocket?.localPort ?: -1

    private val stateFile get() = File(dir, "state.json")
    private fun imageFile(rev: Long, kind: String = ImageInfo.KIND_STILL) =
        File(dir, if (kind == ImageInfo.KIND_GIF) "image-$rev.gif" else "image-$rev.jpg")

    /** Loads persisted state and binds both ports. Throws when a port is unavailable. */
    @Throws(IOException::class)
    fun start() {
        if (running) return
        dir.mkdirs()
        val restored = HostState.restore(readStateFile(), wallClock)
        restored.markAllOffline()
        val img = restored.image()
        if (img != null && (!imageFile(img.rev, img.kind).isFile ||
                (img.kind == ImageInfo.KIND_VIDEO && (videoHandler == null || !videoFile(img.rev).isFile)))
        ) restored.clearImage()
        synchronized(lock) { state = restored }
        cleanFiles(restored.image())

        var cs: ServerSocket? = null
        var hs: ServerSocket? = null
        try {
            cs = ServerSocket()
            cs.reuseAddress = true
            cs.bind(InetSocketAddress(requestedControlPort), 16)
            hs = ServerSocket()
            hs.reuseAddress = true
            hs.bind(InetSocketAddress(requestedImagePort), 16)
        } catch (e: IOException) {
            closeQuietly(cs)
            closeQuietly(hs)
            throw e
        }
        controlSocket = cs
        imageSocket = hs
        scheduler = ScheduledThreadPoolExecutor(1, daemonFactory("pw-host-sched")).also {
            it.removeOnCancelPolicy = true
        }
        imageWorker = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(MAX_QUEUED_IMAGES), daemonFactory("pw-host-image")
        )
        httpPool = ThreadPoolExecutor(
            0, MAX_HTTP_THREADS, 30, TimeUnit.SECONDS, SynchronousQueue(), daemonFactory("pw-host-http")
        )
        running = true
        daemon("pw-host-accept") { acceptControl(cs) }
        daemon("pw-host-http-accept") { acceptHttp(hs) }
    }

    fun stop() {
        if (!running) return
        running = false
        closeQuietly(controlSocket)
        closeQuietly(imageSocket)
        val all = synchronized(lock) { ArrayList(conns) }
        for (c in all) c.close()
        scheduler?.shutdownNow()
        imageWorker?.shutdownNow()
        httpPool?.shutdownNow()
        persistNow()
    }

    /** The current state; [withStats] adds device stats (as sent on the wire), which callers on a render path skip. */
    fun snapshot(withStats: Boolean = false): WallState = synchronized(lock) { snapshotLocked(withStats) }

    /** Must hold [lock]. */
    private fun snapshotLocked(withStats: Boolean = false): WallState {
        val snap = state.snapshot(imagePort, safeTz()).let { if (withStats) it.copy(stats = statsLocked(it.devices)) else it }
            .let { it.copy(tilt = tiltLocked()) }
        if (stream == null && !audioControls && screenSupport == null) return snap
        val audio = if (!audioControls) null else state.audio().let { if (audioForcedOff) it.copy(enabled = false) else it }
        val displays = screenSupport?.let {
            try {
                it.displays()
            } catch (e: Exception) {
                emptyList()
            }
        }
        return snap.copy(
            stream = stream, audio = audio,
            screen = if (screenSupport != null) state.screen() else null, displays = displays
        )
    }

    /** Must hold [lock]. The wall's down from the fresh gravity reports, or null. */
    private fun tiltLocked(): Vec3? {
        if (gravity.isEmpty()) return null
        val now = wallClock()
        return CalibrationMath.down(gravity.values.filter { now - it.second <= SenseLocator.STALE_MS }.map { it.first })
    }

    /** Must hold [lock]. Reported stats merged with the host's stream numbers, for every device that has either. */
    private fun statsLocked(devices: List<Device>): Map<String, DeviceStats> {
        val numbers = streamNumbers
        if (deviceStats.isEmpty() && numbers == null) return emptyMap()
        val out = HashMap<String, DeviceStats>()
        for (d in devices) {
            val st = numbers?.let {
                try {
                    it(d.id)
                } catch (e: Exception) {
                    null
                }
            }
            val reported = deviceStats[d.id]
            if (reported != null || st != null) out[d.id] = (reported ?: DeviceStats()).copy(stream = st)
        }
        return out
    }

    /**
     * Screen capture could not start or died: sharing is switched off and every socket gets an
     * `error` with [message] (which should name the permission that is missing).
     */
    fun screenFailed(message: String) {
        synchronized(lock) {
            if (!running) return
            broadcastEventLocked(Protocol.error(Protocol.cleanText(message, 200)))
            if (state.setScreen(state.screen().copy(active = false))) changedLocked()
        }
    }

    /** Re-clamps the stored region after the real size of a display became known. */
    fun reclampScreen() {
        val support = screenSupport ?: return
        synchronized(lock) {
            if (running && state.setScreen(ScreenMath.clamp(state.screen(), support.displays()))) changedLocked()
        }
    }

    /** Where the relayed file of [info] is stored (for a host that renders the wall itself). */
    fun imageFileFor(info: ImageInfo): File = imageFile(info.rev, info.kind)

    private fun safeTz(): Int = try {
        tzOffsetMin().coerceIn(-24 * 60, 24 * 60)
    } catch (e: Exception) {
        0
    }

    fun connectionCount(): Int = synchronized(lock) { conns.size }

    // ---------------------------------------------------------------- control channel

    private fun acceptControl(server: ServerSocket) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (running) log("control accept failed: $e")
                break
            }
            try {
                socket.soTimeout = silenceTimeoutMs
                socket.tcpNoDelay = true
                socket.keepAlive = true
                val conn = Conn(socket)
                val accepted = synchronized(lock) {
                    if (conns.size >= MAX_CONNECTIONS) false else conns.add(conn)
                }
                if (accepted) conn.start() else closeQuietly(socket)
            } catch (e: Exception) {
                closeQuietly(socket)
            }
        }
    }

    private inner class Conn(val socket: Socket) {
        private val queue = LinkedBlockingQueue<String>(SEND_QUEUE)
        private val closed = AtomicBoolean(false)
        /** Only the newest undelivered state is kept, so a slow peer never accumulates a backlog of states. */
        private val pendingState = java.util.concurrent.atomic.AtomicReference<String?>(null)
        @Volatile var deviceId: String? = null
        // touched only by this connection's reader thread
        val rippleLimit = RateLimiter(RIPPLES_PER_SECOND)
        val navLimit = RateLimiter(NAVS_PER_SECOND)
        val senseLimit = RateLimiter(SenseCodec.MAX_PER_SECOND)
        /** `watchSense` on: every device's `sense` is forwarded here. */
        @Volatile var watchingSense = false

        fun sendState(line: String) {
            if (closed.get()) return
            if (pendingState.getAndSet(line) == null && !queue.offer(STATE_MARK)) close()
        }

        fun start() {
            daemon("pw-host-conn-w") { writeLoop() }
            daemon("pw-host-conn-r") { readLoop() }
        }

        /** Never blocks: a peer that cannot keep up is dropped. */
        fun send(line: String) {
            if (closed.get()) return
            if (!queue.offer(line)) close()
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                closeQuietly(socket)
                queue.clear()
                queue.offer(POISON)
            }
        }

        private fun writeLoop() {
            try {
                val out = socket.getOutputStream()
                while (!closed.get()) {
                    var line = queue.take()
                    if (line === POISON) break
                    if (line === STATE_MARK) line = pendingState.getAndSet(null) ?: continue
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (e: Exception) {
                // fall through to close
            } finally {
                close()
            }
        }

        private fun readLoop() {
            try {
                val reader = LineReader(socket.getInputStream(), Protocol.MAX_LINE_BYTES)
                while (!closed.get()) {
                    val line = reader.readLine() ?: break
                    try {
                        handle(this, line)
                    } catch (e: Exception) {
                        log("bad message ignored: $e")
                    }
                }
            } catch (e: Exception) {
                // timeout (silent for too long), oversized line, or socket error: drop the socket
            } finally {
                close()
                onClosed(this)
            }
        }
    }

    private fun onClosed(conn: Conn) {
        synchronized(lock) {
            conns.remove(conn)
            val id = conn.deviceId ?: return
            if (conns.none { it.deviceId == id } && state.setOnline(id, false)) changedLocked()
        }
    }

    /** Must hold [lock]. Schedules persistence and broadcasts the new state to every socket. */
    private fun changedLocked(persist: Boolean = true) {
        if (persist) persistLater()
        scheduleBounceLocked()
        // Coalesce: under a flood of changes (pinch, ball drag) states go out at most every
        // MIN_BROADCAST_GAP_MS, and the last one is always delivered.
        val now = System.nanoTime()
        if (!flushScheduled && now - lastBroadcastNs >= MIN_BROADCAST_GAP_MS * 1_000_000L) {
            broadcastStateLocked()
        } else if (!flushScheduled) {
            val waitNs = MIN_BROADCAST_GAP_MS * 1_000_000L - (now - lastBroadcastNs)
            try {
                scheduler?.schedule({
                    synchronized(lock) {
                        flushScheduled = false
                        if (running) broadcastStateLocked()
                    }
                }, maxOf(1L, waitNs), TimeUnit.NANOSECONDS)
                flushScheduled = true
            } catch (e: RejectedExecutionException) {
                broadcastStateLocked()
            }
        }
    }

    private fun broadcastStateLocked() {
        lastBroadcastNs = System.nanoTime()
        val line = Protocol.encodeState(snapshotLocked(withStats = true))
        for (c in conns) c.sendState(line)
    }

    /** Must hold [lock]. Events are not part of state: they go to every control socket as they happen. */
    private fun broadcastEventLocked(line: String) {
        for (c in conns) c.send(line)
        try {
            eventListener?.invoke(line)
        } catch (e: Exception) {
        }
    }

    /** Must hold [lock]. (Re)schedules the ball's next wall hit whenever its segment changed. */
    private fun scheduleBounceLocked() {
        val seq = state.ballSeq()
        if (seq == bounceSeq) return
        bounceSeq = seq
        bounceFuture?.cancel(false)
        bounceFuture = null
        val next = state.nextBounce() ?: return
        val delayMs = Math.ceil(next.atMs - wallClock()).toLong().coerceIn(MIN_BOUNCE_DELAY_MS, 3_600_000L)
        try {
            bounceFuture = scheduler?.schedule({
                synchronized(lock) {
                    if (running && state.applyBounce(next.seq)) changedLocked(persist = false)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // shutting down
        }
    }

    private fun handle(conn: Conn, line: String) {
        val o = Protocol.parse(line) ?: return
        when (Protocol.type(o)) {
            "ping" -> conn.send(Protocol.pong(Protocol.pingTime(o), wallClock()))

            "getState" -> synchronized(lock) {
                conn.sendState(Protocol.encodeState(snapshotLocked(withStats = true)))
            }

            "setView" -> {
                val zoom = Protocol.num(o, "zoom") ?: return
                val cx = Protocol.num(o, "cx") ?: return
                val cy = Protocol.num(o, "cy") ?: return
                mutate { state.setView(zoom, cx, cy) }
            }

            "setScreen" -> {
                val support = screenSupport ?: return // phone hosts cannot share a screen
                val displays = try {
                    support.displays()
                } catch (e: Exception) {
                    emptyList()
                }
                mutate { state.setScreen(ScreenMath.clamp(ScreenMath.patch(state.screen(), o), displays)) }
            }

            "seekVideo" -> {
                val position = Protocol.num(o, "positionMs") ?: return
                mutate { state.seekVideo(position) }
            }

            "setAudio" -> {
                if (!audioControls) return // phone hosts have no sound output to control
                mutate { state.setAudio(Protocol.decodeAudio(o, state.audio())) }
            }

            "setEffects" -> {
                val patch = Protocol.decodeEffectsPatch(o)
                mutate { state.setEffects(patch) }
            }

            "ripple" -> {
                val x = Protocol.num(o, "x") ?: return
                val y = Protocol.num(o, "y") ?: return
                if (!conn.rippleLimit.tryAcquire(System.nanoTime() / 1_000_000L)) return
                val event = Protocol.rippleEvent(Limits.coord(x), Limits.coord(y), wallClock())
                synchronized(lock) { broadcastEventLocked(event) }
            }

            "nav" -> {
                val dir = Protocol.navDir(o) ?: return
                if (!conn.navLimit.tryAcquire(System.nanoTime() / 1_000_000L)) return
                synchronized(lock) { broadcastEventLocked(Protocol.nav(dir)) }
            }

            "ballMove" -> {
                val x = Protocol.num(o, "x") ?: return
                val y = Protocol.num(o, "y") ?: return
                synchronized(lock) { if (state.ballMove(x, y)) changedLocked(persist = false) }
            }

            "ballThrow" -> {
                val x = Protocol.num(o, "x") ?: return
                val y = Protocol.num(o, "y") ?: return
                val vx = Protocol.num(o, "vx") ?: return
                val vy = Protocol.num(o, "vy") ?: return
                synchronized(lock) { if (state.ballThrow(x, y, vx, vy)) changedLocked(persist = false) }
            }

            "hello" -> {
                val h = Protocol.decodeHello(o)
                if (h == null) {
                    conn.send(Protocol.error("Invalid hello"))
                    return
                }
                var stale: Conn? = null
                synchronized(lock) {
                    if (!state.hasDevice(h.id) && state.deviceCount() >= MAX_DEVICES) {
                        conn.send(Protocol.error("Too many devices"))
                        return
                    }
                    val previousId = conn.deviceId
                    stale = conns.firstOrNull { it !== conn && it.deviceId == h.id }
                    conn.deviceId = h.id
                    if (previousId != null && previousId != h.id && conns.none { it.deviceId == previousId }) {
                        state.setOnline(previousId, false)
                    }
                    state.hello(h)
                    changedLocked()
                }
                // A device has exactly one live socket; the newest wins.
                stale?.let {
                    it.deviceId = null
                    it.close()
                }
            }

            "setCameras" -> {
                val on = o.opt("on") as? Boolean ?: return
                mutate { state.setCameras(on) }
            }

            "watchSense" -> conn.watchingSense = (o.opt("on") as? Boolean) ?: return

            "sense" -> {
                val id = conn.deviceId ?: return
                if (!conn.senseLimit.tryAcquire(System.nanoTime() / 1_000_000)) return
                val at = wallClock()
                val report = SenseCodec.decode(o)
                senseListener?.let {
                    try {
                        it(id, at, report)
                    } catch (e: Exception) {
                        log("sense listener failed: $e")
                    }
                }
                val line = SenseCodec.forward(id, at, report)
                val watchers = synchronized(lock) {
                    report.gravity?.let { gravity[id] = it to at }
                    capturing?.let { c ->
                        if (at <= c.until && report.status == SenseCodec.OK) {
                            SenseLocator.largestFace(report)?.let { c.faces.getOrPut(id) { ArrayList() }.add(it) }
                        }
                    }
                    conns.filter { it.watchingSense }
                }
                for (w in watchers) w.send(line)
            }

            "calibrate" -> calibrate(conn, o)

            "deviceStats" -> {
                // No broadcast: stats ride along with the next state (and every getState).
                val id = conn.deviceId ?: return
                val s = DeviceStatsCodec.decode(o).copy(at = wallClock())
                synchronized(lock) { if (state.hasDevice(id)) deviceStats[id] = s }
            }

            "setMode" -> mutate { state.setMode(Protocol.str(o, "mode")) }

            "moveDevice" -> {
                val id = Protocol.str(o, "id") ?: return
                val x = Protocol.num(o, "x") ?: return
                val y = Protocol.num(o, "y") ?: return
                mutate { state.moveDevice(id, x, y) }
            }

            "setDevice" -> {
                val id = Protocol.str(o, "id") ?: return
                mutate {
                    state.setDevice(
                        id, Protocol.num(o, "scale"), Protocol.num(o, "bezelX"), Protocol.num(o, "bezelY"),
                        Protocol.rotation(o)
                    )
                }
            }

            "setBrightness" -> {
                val v = Protocol.num(o, "value") ?: return
                mutate { state.setBrightness(v) }
            }

            "forget" -> {
                val id = Protocol.str(o, "id") ?: return
                synchronized(lock) {
                    when (state.forget(id)) {
                        HostState.ForgetResult.REMOVED -> {
                            deviceStats.remove(id)
                            changedLocked()
                        }
                        HostState.ForgetResult.ONLINE -> conn.send(Protocol.error("Device is online"))
                        HostState.ForgetResult.NOT_FOUND -> {}
                    }
                }
            }

            "setImage" -> {
                val url = Protocol.str(o, "url")
                if (!Protocol.isHttpUrl(url)) {
                    conn.send(Protocol.error("Image URL must be http or https"))
                    return
                }
                try {
                    imageWorker?.execute { relayImage(conn, url!!) }
                } catch (e: RejectedExecutionException) {
                    conn.send(Protocol.error("Busy with another image"))
                }
            }
        }
    }

    /** `calibrate` (PROTOCOL.md, "Camera calibration"): capture a step, finish, or reset. */
    private fun calibrate(conn: Conn, o: JSONObject) {
        val reply = { obj: JSONObject -> conn.send(obj.put("type", "calibration").toString()) }
        when (Protocol.str(o, "action")) {
            "reset" -> {
                synchronized(lock) {
                    captures.clear()
                    capturing = null
                    if (state.setCalibration(null)) changedLocked()
                }
                reply(JSONObject().put("reset", true))
                return
            }
            "finish" -> {
                val err = synchronized(lock) {
                    val fit = CalibrationMath.fit(state.snapshot(imagePort).devices, captures.values.toList(), wallClock())
                    if (fit == null) "capture the centre step first" else {
                        if (state.setCalibration(fit)) changedLocked()
                        null
                    }
                }
                reply(if (err == null) JSONObject().put("done", true) else JSONObject().put("error", err))
                return
            }
        }
        val step = Protocol.str(o, "step")?.takeIf { it in CalibrationMath.STEPS }
        val dist = Protocol.num(o, "distanceMm")?.takeIf { it >= CalibrationMath.MIN_DISTANCE_MM && it <= CalibrationMath.MAX_DISTANCE_MM }
        if (step == null || dist == null) {
            reply(JSONObject().put("error", "step must be centre, left or right and distanceMm 500–6000"))
            return
        }
        val sched = scheduler
        val busy = synchronized(lock) {
            if (capturing != null) true else {
                capturing = Capturing(step, dist, wallClock() + CalibrationMath.CAPTURE_MS, conn)
                false
            }
        }
        if (busy || sched == null) {
            reply(JSONObject().put("step", step).put("error", "a capture is already running"))
            return
        }
        try {
            sched.schedule({ finishCapture() }, CalibrationMath.CAPTURE_MS + 50, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            synchronized(lock) { capturing = null }
        }
    }

    private fun finishCapture() {
        val c: Capturing
        val reply = JSONObject().put("type", "calibration")
        synchronized(lock) {
            c = capturing ?: return
            capturing = null
            reply.put("step", c.step)
            val faces = HashMap<String, SenseFace>()
            var samples = 0
            for ((id, list) in c.faces) {
                CalibrationMath.average(list)?.let { faces[id] = it; samples += list.size }
            }
            if (faces.isEmpty()) {
                reply.put("error", "no camera saw a face")
            } else {
                val b = Geometry.worldBounds(state.snapshot(imagePort).devices)
                if (b == null) {
                    reply.put("error", "no devices")
                } else {
                    captures[c.step] = CalibrationMath.Capture(c.step, CalibrationMath.stepX(c.step, b), c.distanceMm, faces)
                    reply.put("cameras", faces.size).put("samples", samples)
                }
            }
        }
        c.conn.send(reply.toString())
    }

    private inline fun mutate(f: () -> Boolean) {
        synchronized(lock) { if (f()) changedLocked() }
    }

    // ---------------------------------------------------------------- image relay

    private fun relayImage(conn: Conn, url: String) {
        val download = File(dir, "download.tmp")
        val processed = File(dir, "processed.tmp")
        try {
            fetcher.fetch(url, download, if (videoHandler != null) MAX_VIDEO_BYTES else MAX_IMAGE_BYTES, IMAGE_TIMEOUT_MS)
            // An animated GIF within the limits is relayed untouched; a video (desktop host only) keeps its
            // file and gets a poster; everything else is re-encoded.
            val gif = animatedGifSize(download)
            var video: VideoInfo? = null
            if (gif == null && looksLikeVideo(download)) {
                val handler = videoHandler ?: throw IOException(VideoMath.NEEDS_MAC)
                video = handler.probe(download, processed)
            }
            if (video == null && download.length() > MAX_IMAGE_BYTES) throw IOException("image larger than limit")
            val kind = when {
                gif != null -> ImageInfo.KIND_GIF
                video != null -> ImageInfo.KIND_VIDEO
                else -> ImageInfo.KIND_STILL
            }
            val size = gif ?: video?.let { ImageSize(it.width, it.height) } ?: processor.process(download, processed)
            val source = if (gif != null) download else processed
            if (size.width <= 0 || size.height <= 0 || !source.isFile) throw IOException("could not decode image")
            synchronized(lock) {
                if (!running) return
                val next = state.peekNextImageRev()
                val target = imageFile(next, kind)
                target.delete()
                if (!source.renameTo(target)) throw IOException("could not store image")
                if (video != null) {
                    val keep = videoFile(next)
                    keep.delete()
                    if (!download.renameTo(keep)) throw IOException("could not store video")
                }
                state.setImage(size.width, size.height, url, kind, video?.durationMs ?: 0L)
                changedLocked()
            }
            persistNow()
            cleanFiles(synchronized(lock) { state.image() })
        } catch (t: Throwable) {
            // Throwable on purpose: an OutOfMemoryError while decoding must not kill the host.
            log("image relay failed: $t")
            val reason = when (t) {
                is OutOfMemoryError -> "image too large to decode"
                else -> t.message ?: t.javaClass.simpleName
            }
            if (reason == VideoMath.NEEDS_MAC) conn.send(Protocol.error(reason))
            else conn.send(Protocol.error("Image failed: " + Protocol.cleanText(reason, 120)))
        } finally {
            download.delete()
            processed.delete()
        }
    }

    /**
     * The logical-screen size of [file] if it is an animated GIF the host relays as-is: more than
     * one frame, ≤ 20 MB, ≤ 2048 px on its longest side and width × height × frames ≤ 60,000,000.
     */
    private fun animatedGifSize(file: File): ImageSize? {
        try {
            if (file.length() > MAX_GIF_BYTES || file.length() < 14) return null
            val head = ByteArray(6)
            FileInputStream(file).use { if (it.read(head) != 6) return null }
            if (!Gif.isGif(head)) return null
            val gif = Gif.parse(file.readBytes())
            if (gif.frameCount < 2) return null
            if (maxOf(gif.width, gif.height) > ImageMath.RELAY_MAX_SIDE) return null
            if (gif.width.toLong() * gif.height.toLong() * gif.frameCount.toLong() > MAX_GIF_PIXEL_FRAMES) return null
            return ImageSize(gif.width, gif.height)
        } catch (e: Exception) {
            return null // not a usable GIF: let the normal decoder decide
        } catch (e: OutOfMemoryError) {
            return null
        }
    }

    private fun looksLikeVideo(file: File): Boolean = try {
        val head = ByteArray(16)
        val n = FileInputStream(file).use { it.read(head) }
        n >= 12 && VideoMath.looksLikeVideo(head, n)
    } catch (e: IOException) {
        false
    }

    private fun videoFile(rev: Long) = File(dir, "image-$rev.video")

    /** The stored video of [info] (kind `video`), for a host that plays it. */
    fun videoFileFor(info: ImageInfo): File = videoFile(info.rev)

    /** Deletes stale image files, keeping only the current image's. */
    private fun cleanFiles(keep: HostState.StoredImage?) {
        val keepName = keep?.let { imageFile(it.rev, it.kind).name }
        dir.listFiles()?.forEach { f ->
            val n = f.name
            val keepVideo = keep?.takeIf { it.kind == ImageInfo.KIND_VIDEO }?.let { videoFile(it.rev).name }
            val ours = n.endsWith(".jpg") || n.endsWith(".gif") || n.endsWith(".video")
            if (n.startsWith("image-") && ours && n != keepName && n != keepVideo) f.delete()
        }
    }

    // ---------------------------------------------------------------- image HTTP server

    private fun acceptHttp(server: ServerSocket) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (running) log("http accept failed: $e")
                break
            }
            try {
                socket.soTimeout = HTTP_READ_TIMEOUT_MS
                // Hard cap on the whole exchange so a stalled reader cannot hold a worker forever.
                val watchdog = scheduler?.schedule({ closeQuietly(socket) }, HTTP_TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                httpPool!!.execute {
                    try {
                        serveHttp(socket)
                    } catch (e: Exception) {
                        // client went away
                    } finally {
                        watchdog?.cancel(false)
                        closeQuietly(socket)
                    }
                }
            } catch (e: Exception) {
                closeQuietly(socket) // pool saturated or shutting down
            }
        }
    }

    private fun serveHttp(socket: Socket) {
        val reader = LineReader(socket.getInputStream(), HTTP_MAX_LINE)
        val out = socket.getOutputStream()
        val requestLine = reader.readLine() ?: return
        var headers = 0
        while (true) {
            val h = reader.readLine() ?: break
            if (h.isEmpty()) break
            if (++headers > HTTP_MAX_HEADERS) {
                respond(out, 431, "Request Header Fields Too Large")
                return
            }
        }
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) {
            respond(out, 400, "Bad Request")
            return
        }
        if (parts[0] != "GET") {
            respond(out, 405, "Method Not Allowed")
            return
        }
        val shot = ScreenMath.parseShotPath(parts[1])
        if (shot != null) {
            // region picker: a current screenshot of that display (desktop host only)
            val file = try {
                screenSupport?.screenshot(shot)
            } catch (e: Exception) {
                null
            }
            if (file == null || !file.isFile) {
                respond(out, 404, "Not Found")
                return
            }
            val bytes = file.readBytes()
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
            )
            out.write(bytes)
            out.flush()
            return
        }
        val rev = parseImagePath(parts[1])
        // The path is never used to build a file name; only the current rev's own file is served.
        var contentType = "image/jpeg"
        val input: FileInputStream? = if (rev == null) null else synchronized(lock) {
            val img = state.image()
            if (img == null || img.rev != rev) null else try {
                if (img.kind == ImageInfo.KIND_GIF) contentType = "image/gif"
                FileInputStream(imageFile(img.rev, img.kind))
            } catch (e: IOException) {
                null
            }
        }
        if (input == null) {
            respond(out, 404, "Not Found")
            return
        }
        input.use {
            val length = it.channel.size()
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: $length\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
            )
            val buf = ByteArray(16 * 1024)
            var remaining = length
            while (remaining > 0) {
                val n = it.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        }
    }

    private fun respond(out: java.io.OutputStream, code: Int, reason: String) {
        val body = "$code $reason\n".toByteArray(Charsets.US_ASCII)
        out.write(
            ("HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        )
        out.write(body)
        out.flush()
    }

    // ---------------------------------------------------------------- persistence

    private fun persistLater() {
        if (persistPending.compareAndSet(false, true)) {
            try {
                scheduler?.schedule({
                    persistPending.set(false)
                    persistNow()
                }, PERSIST_DELAY_MS, TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                persistPending.set(false)
            }
        }
    }

    private fun persistNow() {
        // persistLock is always taken before lock, so the newest snapshot is what ends up on disk.
        synchronized(persistLock) {
            val json = synchronized(lock) { state.toPersistJson() }
            try {
                val tmp = File(dir, "state.json.tmp")
                FileOutputStream(tmp).use {
                    it.write(json.toByteArray(Charsets.UTF_8))
                    it.fd.sync()
                }
                if (!tmp.renameTo(stateFile)) {
                    stateFile.delete()
                    tmp.renameTo(stateFile)
                }
            } catch (e: IOException) {
                log("persist failed: $e")
            }
        }
    }

    private fun readStateFile(): String? = try {
        if (stateFile.isFile && stateFile.length() < 4L * 1024 * 1024) stateFile.readText(Charsets.UTF_8) else null
    } catch (e: IOException) {
        null
    }

    companion object {
        const val MAX_CONNECTIONS = 32
        const val MAX_DEVICES = 64
        const val SEND_QUEUE = 256
        const val MAX_IMAGE_BYTES = 50L * 1024 * 1024
        const val IMAGE_TIMEOUT_MS = 30_000
        const val MAX_QUEUED_IMAGES = 2
        const val MAX_HTTP_THREADS = 8
        const val HTTP_MAX_LINE = 4096
        const val HTTP_MAX_HEADERS = 64
        const val HTTP_READ_TIMEOUT_MS = 10_000
        const val HTTP_TOTAL_TIMEOUT_MS = 120_000L
        const val PERSIST_DELAY_MS = 300L
        private val POISON = String(charArrayOf('\u0000'))
        private val STATE_MARK = String(charArrayOf('\u0001'))
        const val MIN_BROADCAST_GAP_MS = 15L
        const val MIN_BOUNCE_DELAY_MS = 1L
        const val RIPPLES_PER_SECOND = 5
        const val NAVS_PER_SECOND = 2
        const val MAX_GIF_BYTES = 20L * 1024 * 1024
        const val MAX_VIDEO_BYTES = 1024L * 1024 * 1024
        const val MAX_GIF_PIXEL_FRAMES = 60_000_000L

        /** `/image/<rev>` → rev; anything else (query strings, traversal, signs, overflow) → null. */
        fun parseImagePath(path: String): Long? {
            val prefix = "/image/"
            if (!path.startsWith(prefix)) return null
            val digits = path.substring(prefix.length)
            if (digits.isEmpty() || digits.length > 18) return null
            for (ch in digits) if (ch < '0' || ch > '9') return null
            return digits.toLong()
        }

        fun closeQuietly(c: java.io.Closeable?) {
            try {
                c?.close()
            } catch (e: Exception) {
            }
        }

        fun daemon(name: String, body: () -> Unit): Thread {
            val t = Thread({
                try {
                    body()
                } catch (e: Throwable) {
                    // worker threads must never take the process down
                }
            }, name)
            t.isDaemon = true
            t.start()
            return t
        }

        fun daemonFactory(name: String) = java.util.concurrent.ThreadFactory { r ->
            Thread(r, name).also { it.isDaemon = true }
        }
    }
}
