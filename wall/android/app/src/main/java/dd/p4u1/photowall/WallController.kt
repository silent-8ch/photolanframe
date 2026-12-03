package dd.p4u1.photowall

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import dd.p4u1.photowall.core.DeviceStats
import dd.p4u1.photowall.core.DeviceStatsCodec
import dd.p4u1.photowall.core.FrameClient
import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Gif
import dd.p4u1.photowall.core.Limits
import dd.p4u1.photowall.core.RippleSet
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.Hello
import dd.p4u1.photowall.core.HostAddress
import dd.p4u1.photowall.core.HostLocator
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.ImageInfo
import dd.p4u1.photowall.core.ImageMath
import dd.p4u1.photowall.core.ImageSync
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.PhysicalSize
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.Rotation
import dd.p4u1.photowall.core.SenseCodec
import dd.p4u1.photowall.core.SenseReport
import dd.p4u1.photowall.core.Vec3
import dd.p4u1.photowall.core.WallState
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Process-wide glue between the pure core (host server, frame client, image sync) and the UI.
 * Everything public is main-thread only.
 */
class WallController(private val app: Context) {
    enum class Role { HOST, FRAME }

    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("photowall", Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor(HostServer.daemonFactory("pw-io"))
    private val decoder = Executors.newSingleThreadExecutor(HostServer.daemonFactory("pw-decode"))
    private val nsd = NsdHelper(app)

    val deviceId: String = prefs.getString(KEY_ID, null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString(KEY_ID, it).apply()
    }

    var role: Role? = when (prefs.getString(KEY_ROLE, null)) {
        "host" -> Role.HOST
        "frame" -> Role.FRAME
        else -> null
    }
        private set

    /** This device's `rotation` from the latest state, remembered so it is applied at launch before connecting. */
    var rotation: Int = prefs.getInt(KEY_ROTATION, 0).let { if (Rotation.isValid(it)) it else 0 }
        private set

    var manualHost: String = prefs.getString(KEY_MANUAL_HOST, "") ?: ""
        private set

    /** Last known wall state (kept while disconnected). */
    var state: WallState? = null
        private set
    var connected = false
        private set
    var hostAddress: InetAddress? = null
        private set
    var localIp: String? = null
        private set
    var hostError: String? = null
        private set

    /** A decoded picture: a still bitmap, or a GIF whose player owns the current frame. */
    class Picture(info: ImageInfo, private val still: Bitmap?, val sample: Int, val gif: GifPlayer?) {
        /** Updated in place when only `image.at` changes (a video seek): same picture, new timeline. */
        var info: ImageInfo = info
        val bitmap: Bitmap get() = gif?.front ?: still!!
    }

    /** The picture on show, and the file it came from. */
    var picture: Picture? = null
        private set
    val bitmap: Bitmap? get() = picture?.bitmap
    val bitmapInfo: ImageInfo? get() = picture?.info

    /**
     * While [transitionActive]: the outgoing picture (null = the idle animation was showing) and the
     * wall time the blend starts. Two pictures are held only for the duration of a transition.
     */
    var previous: Picture? = null
        private set
    var transitionActive = false
        private set
    var transitionStartMs = 0.0
        private set

    /** Live ripples (main thread only). */
    val ripples = RippleSet()
    private var active = true
    private var fileInfo: ImageInfo? = null
    private var pendingDecode: Pair<ImageInfo, Int>? = null
    private var decodeSeq = 0

    var errorText: String? = null
        private set
    private var errorUntil = 0L

    /** Called on the main thread whenever anything the UI shows may have changed. */
    var onChanged: (() -> Unit)? = null

    var surface: Hello? = null
        private set

    private var generation = 0
    private var started = false
    @Volatile private var server: HostServer? = null
    @Volatile private var client: FrameClient? = null
    private var imageSync: ImageSync? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var stateSavePending = false

    private val hostDir get() = File(app.filesDir, "host")
    private val frameDir get() = File(app.filesDir, "frame")
    private val frameStateFile get() = File(frameDir, "frame-state.json")

    fun currentError(): String? = if (SystemClock.uptimeMillis() < errorUntil) errorText else null

    private val launchedAt = SystemClock.elapsedRealtime()
    private var framesDrawn = 0
    private var framesSince = SystemClock.elapsedRealtime()
    private val statsTick = object : Runnable {
        override fun run() {
            sendDeviceStats()
            main.postDelayed(this, STATS_INTERVAL_MS)
        }
    }

    /** The camera's latest report ([FaceSensor]); null while it is not sensing. */
    private var sense: SenseReport? = null
    /** [sense] has not been sent yet. */
    private var senseFresh = false
    private var senseSentAt = 0L
    private var senseSentStatus: String? = null
    private val senseTick = Runnable { flushSense() }
    /** The latest averaged gravity (main thread), sent with every `sense`, even a repeated status. */
    var senseGravity: (() -> Vec3?)? = null
    /** `cameras` of the latest `state` received from the host; false until one arrives (never from the cache). */
    var camerasOn = false
        private set

    /** The view drew one local frame (feeds the `fps` of `deviceStats`). */
    fun noteFrame() {
        framesDrawn++
    }

    fun chooseRole(r: Role) {
        if (role == r) return
        stop()
        role = r
        prefs.edit().putString(KEY_ROLE, if (r == Role.HOST) "host" else "frame").apply()
    }

    fun resetRole() {
        stop()
        role = null
        prefs.edit().remove(KEY_ROLE).apply()
    }

    fun setManualHost(value: String) {
        manualHost = value.trim().take(253)
        prefs.edit().putString(KEY_MANUAL_HOST, manualHost).apply()
        client?.reconnectNow()
    }

    /** Idempotent: starts servers (host) and the frame connection for the persisted role. */
    fun start() {
        val r = role ?: return
        if (started) return
        started = true
        val gen = ++generation
        acquireWifiLock()
        frameDir.mkdirs()

        // Show the last known wall immediately, before (or without) a host connection.
        loadCachedState()
        val sync = ImageSync(frameDir) { _, info ->
            main.post { if (gen == generation) onImageFile(info) }
        }
        imageSync = sync
        fileInfo = sync.cached()
        sync.start()
        requestDecode()

        if (r == Role.HOST) startHost(gen)

        val locator = object : HostLocator {
            override fun candidates(): List<HostAddress> = locate(r)
        }
        val c = FrameClient(locator, object : FrameClient.Listener {
            override fun onConnected(host: HostAddress) {
                main.post {
                    if (gen == generation) {
                        connected = true
                        hostAddress = host.address
                        flushSense() // a pending status (such as `off`) goes out right away
                        notifyChanged()
                    }
                }
            }

            override fun onDisconnected() {
                main.post {
                    if (gen == generation) {
                        connected = false
                        notifyChanged()
                    }
                }
            }

            override fun onState(state: WallState) {
                main.post { if (gen == generation) applyState(state) }
            }

            override fun onError(message: String) {
                main.post { if (gen == generation) showError(message) }
            }

            override fun onRipple(x: Double, y: Double, at: Double) {
                main.post {
                    if (gen == generation && ripples.add(x, y, at, wallTimeMs())) notifyChanged()
                }
            }
        })
        client = c
        surface?.let { c.setHello(Protocol.hello(it)) }
        c.start()
        main.removeCallbacks(statsTick)
        main.postDelayed(statsTick, STATS_INTERVAL_MS)
        flushSense()
        notifyChanged()
    }

    fun stop() {
        if (!started) return
        started = false
        generation++
        camerasOn = false
        main.removeCallbacks(statsTick)
        main.removeCallbacks(senseTick)
        client?.stop()
        client = null
        imageSync?.stop()
        imageSync = null
        nsd.unregister()
        val s = server
        server = null
        if (s != null) io.execute { s.stop() }
        releaseWifiLock()
        connected = false
        hostAddress = null
        hostError = null
        state = null
        clearPictures()
        notifyChanged()
    }

    private fun clearPictures() {
        picture?.gif?.stop()
        previous?.gif?.stop()
        picture = null
        previous = null
        transitionActive = false
        fileInfo = null
        pendingDecode = null
        decodeSeq++
    }

    /** The view calls this once the transition has fully played: the outgoing picture is released. */
    fun finishTransition() {
        if (!transitionActive) return
        transitionActive = false
        previous?.gif?.stop()
        previous = null
    }

    /** Activity resumed/paused: GIF playback only runs while visible. */
    fun setActive(value: Boolean) {
        active = value
        picture?.gif?.setPaused(!value || streamingNow)
    }

    /** Wall time W (ms): local wall clock plus the estimated host offset (0 until synced). */
    fun wallTimeMs(): Double = client?.wallTimeMs() ?: System.currentTimeMillis().toDouble()

    /** The video stream player, when the activity has one (v4). */
    var streamPlayer: StreamPlayer? = null

    /** True while the host's video is on screen: local animation (GIF decoding) pauses. */
    fun setStreaming(value: Boolean) {
        if (streamingNow == value) return
        streamingNow = value
        picture?.gif?.setPaused(!active || value)
    }

    private var streamingNow = false

    /** Local debug HUD (not synced). */
    var debugHud: Boolean = prefs.getBoolean(KEY_DEBUG, false)
        set(value) {
            field = value
            prefs.edit().putBoolean(KEY_DEBUG, value).apply()
            notifyChanged()
        }

    /** Clock offset to the host (ms) and the rtt of the sample it came from (-1 = none yet). */
    fun clockOffsetMs(): Double = client?.clock?.offsetMs ?: 0.0
    fun clockRttMs(): Double = client?.clock?.bestRttMs ?: -1.0

    fun send(line: String) {
        client?.send(line)
    }

    fun showError(message: String) {
        errorText = message
        errorUntil = SystemClock.uptimeMillis() + ERROR_SHOW_MS
        notifyChanged()
        main.postDelayed({ notifyChanged() }, ERROR_SHOW_MS + 50)
    }

    /** The drawing surface's real pixel size; (re)sends `hello` when it changes. */
    fun updateSurface(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val dm = app.resources.displayMetrics
        val (xdpi, ydpi) = PhysicalSize.orientedDpi(dm.xdpi, dm.ydpi, isQuarterTurned())
        val h = Hello(
            id = deviceId,
            name = Protocol.cleanText(Build.MODEL ?: "", Protocol.MAX_NAME_LENGTH).ifEmpty { "Android" },
            platform = "android",
            widthPx = widthPx,
            heightPx = heightPx,
            widthMm = PhysicalSize.mm(widthPx, xdpi, dm.densityDpi),
            heightMm = PhysicalSize.mm(heightPx, ydpi, dm.densityDpi)
        )
        if (h == surface) return
        surface = h
        client?.setHello(Protocol.hello(h))
        requestDecode()
    }

    @Suppress("DEPRECATION") // defaultDisplay: the only way to read the rotation on API 21-29
    private fun isQuarterTurned(): Boolean = try {
        val r = (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        r == Surface.ROTATION_90 || r == Surface.ROTATION_270
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------------ host

    private fun startHost(gen: Int) {
        io.execute {
            val s = HostServer(hostDir, AndroidImageProcessor(), log = { Log.i(TAG, it) })
            var error: String? = null
            try {
                s.start()
            } catch (e: Exception) {
                error = "Host could not start: ${e.message}"
                Log.w(TAG, error)
            }
            val ip = findLocalIp()
            main.post {
                if (gen != generation) {
                    io.execute { s.stop() }
                } else if (error != null) {
                    hostError = error
                    notifyChanged()
                    main.postDelayed({ if (gen == generation) startHost(gen) }, 5_000)
                } else {
                    server = s
                    hostError = null
                    localIp = ip
                    nsd.register(s.controlPort)
                    client?.reconnectNow()
                    notifyChanged()
                }
            }
        }
    }

    /** Runs on the frame client's thread. */
    private fun locate(r: Role): List<HostAddress> {
        if (r == Role.HOST) {
            val s = server ?: return emptyList()
            return listOf(HostAddress(InetAddress.getLoopbackAddress(), s.controlPort))
        }
        val out = ArrayList<HostAddress>()
        nsd.discover(DISCOVERY_TIMEOUT_MS)?.let { out.add(it) }
        val manual = manualHost
        if (manual.isNotEmpty()) {
            try {
                out.add(HostAddress(InetAddress.getByName(manual), Protocol.CONTROL_PORT))
            } catch (e: Exception) {
                // unresolvable for now; discovery may still work
            }
        }
        return out
    }

    private fun findLocalIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ state & image

    private fun applyState(s: WallState) {
        state = s
        camerasOn = s.cameras
        connected = true
        val own = s.device(deviceId)
        if (own != null && Rotation.isValid(own.rotation) && own.rotation != rotation) {
            rotation = own.rotation
            prefs.edit().putInt(KEY_ROTATION, rotation).apply()
        }
        val img = s.image
        if (img == null) {
            clearPictures()
        } else {
            hostAddress?.let { imageSync?.want(it, img) }
            // the GIF timeline always starts at the host's image.at, even if the file was cached with another
            picture?.let {
                if (it.info.sameFile(img)) {
                    it.gif?.at = img.at.toDouble()
                    // same rev with a new image.at (video seek): not a new picture, no reload, no transition
                    if (it.info.at != img.at) it.info = img
                }
            }
            fileInfo?.let { if (it.sameFile(img) && it.at != img.at) fileInfo = img }
            requestDecode()
        }
        saveStateLater()
        notifyChanged()
    }

    private fun onImageFile(info: ImageInfo) {
        fileInfo = info
        requestDecode()
    }

    /** Subsample to decode with: full detail for this device's slice at the current zoom, no more. */
    private fun desiredSample(info: ImageInfo): Int {
        val st = state
        val own = st?.device(deviceId)
        val bounds = st?.let { Geometry.worldBounds(it.devices) }
        val drawn = if (st != null && own != null && bounds != null) {
            // with motion on, the Ken Burns pose zooms up to 2x and the sway adds a little more
            val z = Limits.clamp(st.view.zoom * (if (st.effects.drift) 2.0 else 1.0), Fx.ZOOM_MIN, Fx.ZOOM_MAX) *
                (if (st.effects.drift) 1.2 else 1.0)
            Geometry.deviceImageRect(own, bounds, info.width, info.height).width * z
        } else {
            (surface?.widthPx ?: info.width).toDouble()
        }
        return ImageMath.displaySample(info.width, drawn)
    }

    private fun requestDecode() {
        val info = fileInfo ?: return
        val cur = picture
        val want = desiredSample(info)
        if (cur != null && info.sameFile(cur.info)) {
            // a GIF is only re-created when this screen needs more detail than it was decoded at
            if (cur.gif != null && want >= cur.sample) return
            // Re-decode only for more detail, or when holding far more pixels than needed.
            if (want >= cur.sample && want < cur.sample * 4) return
        }
        val key = Pair(info, want)
        if (pendingDecode == key) return
        pendingDecode = key
        val seq = ++decodeSeq
        val gen = generation
        val file = File(frameDir, "frame-image.jpg")
        decoder.execute {
            val decoded = decode(file, info, want, gen)
            main.post {
                if (seq == decodeSeq && gen == generation && decoded != null) {
                    pendingDecode = null
                    install(decoded)
                } else {
                    if (seq == decodeSeq) pendingDecode = null
                    decoded?.gif?.stop()
                }
            }
        }
    }

    /** A newly decoded picture becomes current; a different file starts a transition from the old one. */
    private fun install(p: Picture) {
        val cur = picture
        if (cur != null && cur.info.sameFile(p.info)) {
            cur.gif?.stop()
        } else {
            previous?.gif?.stop()
            cur?.gif?.stop() // the outgoing GIF holds its last frame during the blend
            previous = cur
            val at = (state?.image?.takeIf { it.sameFile(p.info) } ?: p.info).at
            // start = image.at, or the moment the picture finished loading if that is later
            transitionStartMs = maxOf(at.toDouble(), wallTimeMs())
            transitionActive = true
        }
        picture = p
        p.gif?.let {
            it.setPaused(!active || streamingNow)
            it.start()
        }
        notifyChanged()
    }

    /** Runs on the decoder thread. */
    private fun decode(file: File, info: ImageInfo, sample: Int, gen: Int): Picture? {
        if (info.isGif) {
            try {
                if (file.length() <= MAX_GIF_FILE_BYTES) {
                    val gif = Gif.parse(file.readBytes())
                    if (gif.frameCount > 1) {
                        val player = GifPlayer(gif, info.at.toDouble(), sample.coerceIn(1, 8), { wallTimeMs() }) {
                            main.post { if (gen == generation) notifyChanged() }
                        }
                        return Picture(info, null, player.sample, player)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "GIF not playable, showing it as a still: $e")
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "GIF too large to play on this device, showing it as a still")
            }
        }
        var s = sample
        repeat(4) {
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = s }
                val b = BitmapFactory.decodeFile(file.path, opts) ?: return null
                return Picture(info, b, s, null)
            } catch (e: OutOfMemoryError) {
                s *= 2
            }
        }
        return null
    }

    private fun loadCachedState() {
        try {
            val f = frameStateFile
            if (!f.isFile || f.length() > 2L * 1024 * 1024) return
            val o = Protocol.parse(f.readText(Charsets.UTF_8)) ?: return
            // Arrange mode needs a live host, so a cached state always starts as photo.
            state = Protocol.decodeState(o)?.copy(mode = Mode.PHOTO)
        } catch (e: Exception) {
            // no usable cache
        }
    }

    private fun saveStateLater() {
        if (stateSavePending) return
        stateSavePending = true
        val gen = generation
        main.postDelayed({
            stateSavePending = false
            val s = state
            if (gen == generation && s != null) {
                val line = Protocol.encodeState(s)
                val target = frameStateFile
                io.execute {
                    try {
                        val tmp = File(target.parentFile, target.name + ".tmp")
                        tmp.writeText(line, Charsets.UTF_8)
                        if (!tmp.renameTo(target)) {
                            target.delete()
                            tmp.renameTo(target)
                        }
                    } catch (e: Exception) {
                    }
                }
            }
        }, 1_000)
    }

    private fun notifyChanged() {
        onChanged?.invoke()
    }

    // ------------------------------------------------------------------ wifi

    private fun acquireWifiLock() {
        try {
            val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "photowall:wifi")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "no wifi lock: $e")
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        wifiLock = null
    }

    /**
     * PROTOCOL.md, "Camera sensing": the camera's latest report (main thread), or null when sensing
     * stopped. Sent while connected, at most one per 200 ms; a status other than `ok` is repeated every 5 s.
     */
    fun reportSense(r: SenseReport?) {
        sense = r
        senseFresh = r != null
        flushSense()
    }

    private fun flushSense() {
        main.removeCallbacks(senseTick)
        val r = sense ?: return
        val ok = r.status == SenseCodec.OK
        if (ok && !senseFresh) return
        val now = SystemClock.elapsedRealtime()
        val gap = if (ok || r.status != senseSentStatus) SenseCodec.INTERVAL_MS else SenseCodec.IDLE_INTERVAL_MS
        val due = if (senseSentAt == 0L) now else senseSentAt + gap
        if (now < due) {
            main.postDelayed(senseTick, due - now)
            return
        }
        senseFresh = false
        val c = client
        if (c != null && connected) {
            val g = senseGravity?.invoke()
            c.send(SenseCodec.encode(if (g != null) r.copy(gravity = g) else r))
            senseSentAt = now
            senseSentStatus = r.status
        }
        if (!ok) main.postDelayed(senseTick, SenseCodec.IDLE_INTERVAL_MS)
    }

    /** PROTOCOL.md, "Device stats": battery, temperature, thermal state, render fps, mode, uptime. */
    private fun sendDeviceStats() {
        val now = SystemClock.elapsedRealtime()
        val localFps = if (now > framesSince) framesDrawn * 1000.0 / (now - framesSince) else 0.0
        framesDrawn = 0
        framesSince = now
        val c = client ?: return
        if (!connected) return
        val stream = streamPlayer
        val streaming = stream?.showing == true
        val battery = try {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) {
            null
        }
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        val thermal = if (Build.VERSION.SDK_INT >= 29) {
            (app.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.let { DeviceStatsCodec.thermalFromAndroid(it.currentThermalStatus) }
        } else null
        val stats = DeviceStats(
            battery = battery?.let {
                DeviceStatsCodec.batteryFromAndroid(
                    it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                )
            },
            charging = if (plugged < 0) null else plugged != 0,
            tempC = battery?.let { DeviceStatsCodec.tempFromAndroid(it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)) },
            thermal = thermal,
            fps = if (streaming) stream?.fps?.toDouble() else localFps,
            mode = if (streaming) DeviceStatsCodec.MODE_STREAM else DeviceStatsCodec.MODE_LOCAL,
            uptimeS = (now - launchedAt) / 1000.0
        )
        c.send(DeviceStatsCodec.encode(stats))
    }

    companion object {
        private const val TAG = "PhotoWall"
        private const val STATS_INTERVAL_MS = 10_000L
        private const val KEY_ID = "deviceId"
        private const val KEY_ROLE = "role"
        private const val KEY_MANUAL_HOST = "manualHost"
        private const val KEY_ROTATION = "rotation"
        private const val KEY_DEBUG = "debugHud"
        private const val MAX_GIF_FILE_BYTES = 24L * 1024 * 1024
        private const val ERROR_SHOW_MS = 4_000L
        private const val DISCOVERY_TIMEOUT_MS = 4_000L
    }
}
