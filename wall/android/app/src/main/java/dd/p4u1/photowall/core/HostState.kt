package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The host's authoritative wall state and the "Host rules" of PROTOCOL.md.
 * All methods are synchronized; mutators return true (and bump [rev]) only when something changed.
 */
class HostState(private val clock: () -> Long = { System.currentTimeMillis() }) {
    enum class ForgetResult { REMOVED, NOT_FOUND, ONLINE }

    private val devices = LinkedHashMap<String, Device>()
    private var rev = 0L
    private var mode = Mode.PHOTO
    private var brightness = 1.0
    private var imageRev = 0L
    private var image: StoredImage? = null
    private var view = ViewState()
    private var effects = Effects()
    private var ball: Ball? = null
    private var ballSeq = 0L
    private var clockSeg: ClockSegment? = null
    private var clockSeq = 0L
    private var audio = AudioState()
    private var screen = ScreenState()
    private var cameras = false
    private var chimes = ChimeSettings()
    private var info = InfoState()

    data class StoredImage(
        val rev: Long, val width: Int, val height: Int, val url: String,
        val at: Long = 0L, val kind: String = ImageInfo.KIND_STILL, val durationMs: Long = 0L
    )

    /** A wall hit the host should apply at [atMs] (host clock), valid while the ball segment is still [seq]. */
    class PendingBounce(val seq: Long, val atMs: Double)

    @Synchronized fun view(): ViewState = view
    @Synchronized fun effects(): Effects = effects
    @Synchronized fun ball(): Ball? = ball
    @Synchronized fun ballSeq(): Long = ballSeq
    @Synchronized fun clockSegment(): ClockSegment? = clockSeg
    @Synchronized fun clockSeq(): Long = clockSeq
    @Synchronized fun audio(): AudioState = audio
    @Synchronized fun screen(): ScreenState = screen
    @Synchronized fun cameras(): Boolean = cameras
    @Synchronized fun chimes(): ChimeSettings = chimes

    /** The info pages' settings and statuses, including the stored key. */
    @Synchronized fun info(): InfoState = info

    /**
     * `setInfo`: [next] must already be patched and clamped. What was fetched for another place, map or
     * key no longer counts, so its status goes back to `waiting`.
     */
    @Synchronized
    fun setInfo(next: InfoState): Boolean {
        var n = next
        if (InfoMath.weatherSource(info, n)) n = n.copy(weather = InfoMath.OFF)
        if (InfoMath.trafficSource(info, n)) n = n.copy(traffic = InfoMath.OFF)
        n = InfoMath.settle(n)
        if (n == info) return false
        info = n
        rev++
        return true
    }

    /** The desktop host's report of what it has to show; ignored for a page that is `off`. */
    @Synchronized
    fun setInfoStatus(weather: String, traffic: String): Boolean {
        if (!InfoMath.isStatus(weather) || !InfoMath.isStatus(traffic)) return false
        val n = InfoMath.settle(
            info.copy(
                weather = if (info.weather == InfoMath.OFF) InfoMath.OFF else weather,
                traffic = if (info.traffic == InfoMath.OFF) InfoMath.OFF else traffic
            )
        )
        if (n == info) return false
        info = n
        rev++
        return true
    }

    /** `setChimes`: the valid fields of [p] (volume already clamped). */
    @Synchronized
    fun setChimes(p: ChimesPatch): Boolean {
        val c = p.applyTo(chimes)
        if (c == chimes) return false
        chimes = c
        rev++
        return true
    }

    /** `setCameras`. */
    @Synchronized
    fun setCameras(on: Boolean): Boolean {
        if (on == cameras) return false
        cameras = on
        rev++
        return true
    }

    /** `setScreen`: [next] must already be patched and clamped. */
    @Synchronized
    fun setScreen(next: ScreenState): Boolean {
        if (next == screen) return false
        screen = next
        rev++
        return true
    }

    /**
     * `seekVideo`: shifts image.at so the video is at [positionMs] one stream lead from now. Not a new
     * picture: the rev is unchanged. Ignored unless the current image is a video.
     */
    @Synchronized
    fun seekVideo(positionMs: Double): Boolean {
        val img = image ?: return false
        if (img.kind != ImageInfo.KIND_VIDEO) return false
        val at = ScreenMath.seekAt(clock(), positionMs, img.durationMs)
        if (at == img.at) return false
        image = img.copy(at = at)
        rev++
        return true
    }

    /** `setAudio`: the result of applying the message's valid fields (see Protocol.decodeAudio). */
    @Synchronized
    fun setAudio(next: AudioState): Boolean {
        val a = next.clamped()
        if (a == audio) return false
        audio = a
        rev++
        return true
    }

    private fun bounds(): RectD? = Geometry.worldBounds(devices.values)

    /** The screens the ball travels over (BallTrack.screens). */
    private fun ballScreens(): List<RectD> = BallTrack.screens(devices.values)

    /** What the ball and the clock travel over: the screens and B. */
    private data class Layout(val screens: List<RectD>, val bounds: RectD?)

    private fun layout(): Layout = Layout(ballScreens(), bounds())

    /**
     * Call after any device change: if the ball's screens changed, it is put back on the nearest screen, at rest;
     * if the screens or B changed, the clock is re-fitted (velocity and bounce count kept).
     */
    private fun boundsMayHaveChanged(before: Layout) {
        val after = layout()
        if (after == before) return
        val now = clock().toDouble()
        val b = ball
        if (b != null && after.screens != before.screens) {
            ball = restingBall(BallPhysics.posX(b, now), BallPhysics.posY(b, now), after.screens, now)
            ballSeq++
        }
        val c = clockSeg
        if (c != null) {
            val size = ClockFace.SIZE
            clockSeg = ClockTrack.refit(c, after.bounds, after.screens, size.hx, size.hy, now)
            clockSeq++
        }
    }

    /** The clock's first segment (PROTOCOL.md, "Motion (host)", turning on). */
    private fun startClock(): ClockSegment {
        val size = ClockFace.SIZE
        return ClockTrack.start(bounds(), ballScreens(), size.hx, size.hy, clock().toDouble())
    }

    /** The clock's next crossing or bounce to schedule, or null (clock off, no screen, or at rest). */
    @Synchronized
    fun nextClockEvent(): PendingBounce? {
        val c = clockSeg ?: return null
        val size = ClockFace.SIZE
        val e = ClockTrack.next(c, ballScreens(), size.hx, size.hy) ?: return null
        return PendingBounce(clockSeq, c.at + e.tau * 1000.0)
    }

    /** Starts the segment after the event if the clock is still on segment [seq]. Not a change to persisted state. */
    @Synchronized
    fun applyClockEvent(seq: Long): Boolean {
        val c = clockSeg ?: return false
        if (seq != clockSeq) return false
        val size = ClockFace.SIZE
        val screens = ballScreens()
        val e = ClockTrack.next(c, screens, size.hx, size.hy) ?: return false
        clockSeg = ClockTrack.apply(c, e, screens, size.hx, size.hy)
        clockSeq++
        rev++
        return true
    }

    /** At rest at the closest point to (x, y) that is on a screen; the centre of B without screens. */
    private fun restingBall(x: Double, y: Double, screens: List<RectD>, now: Double): Ball {
        val p = BallTrack.nearest(screens, x, y)
        if (p == null) {
            val b = bounds()
            return Ball(b?.centerX ?: 0.0, b?.centerY ?: 0.0, 0.0, 0.0, now)
        }
        return Ball(p.first, p.second, 0.0, 0.0, now)
    }

    @Synchronized
    fun setView(zoom: Double, cx: Double, cy: Double): Boolean {
        if (zoom.isNaN() || cx.isNaN() || cy.isNaN()) return false
        val v = ViewState(zoom, cx, cy).clamped()
        if (v == view) return false
        view = v
        rev++
        return true
    }

    /** Applies the valid fields of a `setEffects`. Turning the ball on places it on the screen nearest B's centre, at rest. */
    @Synchronized
    fun setEffects(p: EffectsPatch): Boolean {
        val e = p.applyTo(effects)
        if (e == effects) return false
        if (e.ball != effects.ball) {
            ballSeq++
            ball = if (e.ball) {
                val b = bounds()
                restingBall(b?.centerX ?: 0.0, b?.centerY ?: 0.0, ballScreens(), clock().toDouble())
            } else {
                null
            }
        }
        if (e.clock != effects.clock) {
            clockSeq++
            clockSeg = if (e.clock) startClock() else null
        }
        effects = e
        rev++
        return true
    }

    /** `ballMove`: the ball is held at (x, y), moved onto the nearest screen. Ignored while the ball is off. */
    @Synchronized
    fun ballMove(x: Double, y: Double): Boolean = ballThrow(x, y, 0.0, 0.0)

    /** `ballThrow`: released at (x, y) with (vx, vy) mm/s, speed clamped to 1500. Ignored while the ball is off. */
    @Synchronized
    fun ballThrow(x: Double, y: Double, vx: Double, vy: Double): Boolean {
        if (ball == null) return false
        if (x.isNaN() || y.isNaN() || vx.isNaN() || vy.isNaN()) return false
        if (x.isInfinite() || y.isInfinite() || vx.isInfinite() || vy.isInfinite()) return false
        val now = clock().toDouble()
        val screens = ballScreens()
        val rest = restingBall(x, y, screens, now)
        val f = BallPhysics.speedFactor(vx, vy)
        val bb = bounds()?.let { BallPhysics.bounds(it) }
        // no room to move along an axis means no velocity along it (and no endless bounce storm)
        val ax = if (bb == null || screens.isEmpty() || bb.width < MIN_TRAVEL_MM) 0.0 else vx * f
        val ay = if (bb == null || screens.isEmpty() || bb.height < MIN_TRAVEL_MM) 0.0 else vy * f
        ball = Ball(rest.x, rest.y, ax, ay, now)
        ballSeq++
        rev++
        return true
    }

    /**
     * The next event to schedule (a bounce off a screen edge with nothing beyond it, or the hop across
     * a bezel/gap to the next screen), or null (ball off, at rest, slower than 5 mm/s, or stopped by drag first).
     */
    @Synchronized
    fun nextBounce(): PendingBounce? {
        val b = ball ?: return null
        if (Math.hypot(b.vx, b.vy) < BallPhysics.MIN_BOUNCE_SPEED) return null
        val e = BallTrack.next(b, ballScreens()) ?: return null
        return PendingBounce(ballSeq, b.at + e.tau * 1000.0)
    }

    /** Starts the segment after the event if the ball is still on segment [seq]. */
    @Synchronized
    fun applyBounce(seq: Long): Boolean {
        val b = ball ?: return false
        if (seq != ballSeq) return false
        val e = BallTrack.next(b, ballScreens()) ?: return false
        ball = BallTrack.apply(b, e)
        ballSeq++
        rev++
        return true
    }

    @Synchronized fun deviceCount(): Int = devices.size
    @Synchronized fun hasDevice(id: String): Boolean = devices.containsKey(id)
    @Synchronized fun device(id: String): Device? = devices[id]
    @Synchronized fun image(): StoredImage? = image
    @Synchronized fun rev(): Long = rev

    /** Registers or refreshes a device and marks it online. Always counts as a change. */
    @Synchronized
    fun hello(h: Hello): Device {
        val before = layout()
        val old = devices[h.id]
        val d = if (old != null) {
            old.copy(
                name = h.name, platform = h.platform, online = true,
                widthPx = h.widthPx, heightPx = h.heightPx, widthMm = h.widthMm, heightMm = h.heightMm
            )
        } else {
            val bounds = Geometry.worldBounds(devices.values)
            val bx = Limits.DEFAULT_BEZEL_X
            val by = Limits.DEFAULT_BEZEL_Y
            val x = if (bounds == null) 0.0 else bounds.right + Limits.NEW_DEVICE_GAP_MM + bx
            val y = if (bounds == null) 0.0 else bounds.top + by
            Device(
                id = h.id, name = h.name, platform = h.platform, order = lowestUnusedOrder(), online = true,
                widthPx = h.widthPx, heightPx = h.heightPx, widthMm = h.widthMm, heightMm = h.heightMm,
                scale = Limits.DEFAULT_SCALE, x = Limits.coord(x), y = Limits.coord(y), bezelX = bx, bezelY = by
            )
        }
        devices[h.id] = d
        rev++
        boundsMayHaveChanged(before)
        return d
    }

    private fun lowestUnusedOrder(): Int {
        val used = devices.values.map { it.order }.toHashSet()
        var n = 1
        while (used.contains(n)) n++
        return n
    }

    private fun replace(id: String, f: (Device) -> Device): Boolean {
        val old = devices[id] ?: return false
        val new = f(old)
        if (new == old) return false
        val before = layout()
        devices[id] = new
        rev++
        boundsMayHaveChanged(before)
        return true
    }

    @Synchronized
    fun setOnline(id: String, online: Boolean): Boolean = replace(id) { it.copy(online = online) }

    @Synchronized
    fun setMode(m: String?): Boolean {
        if (!Mode.isValid(m) || m == mode) return false
        mode = m!!
        rev++
        return true
    }

    @Synchronized
    fun moveDevice(id: String, x: Double, y: Double): Boolean {
        if (x.isNaN() || y.isNaN()) return false
        return replace(id) { it.copy(x = Limits.coord(x), y = Limits.coord(y)) }
    }

    @Synchronized
    fun setDevice(
        id: String, scale: Double?, bezelX: Double?, bezelY: Double?, rotation: Int? = null, chimes: Boolean? = null
    ): Boolean =
        replace(id) {
            // Calibration fields apply to the device as it is now; a rotation in the same message is applied after.
            val calibrated = it.copy(
                scale = if (scale == null || scale.isNaN()) it.scale else Limits.scale(scale),
                bezelX = if (bezelX == null || bezelX.isNaN()) it.bezelX else Limits.bezel(bezelX),
                bezelY = if (bezelY == null || bezelY.isNaN()) it.bezelY else Limits.bezel(bezelY),
                chimes = chimes ?: it.chimes
            )
            if (rotation == null || !Rotation.isValid(rotation)) calibrated else rotate(calibrated, rotation)
        }

    /**
     * Sets the rotation. Crossing portrait↔landscape swaps px, mm and bezels at once and keeps the
     * screen rect's centre fixed; 0↔180 and 90↔270 change nothing but the rotation.
     */
    private fun rotate(d: Device, rotation: Int): Device {
        if (rotation == d.rotation) return d
        if (Rotation.isLandscape(rotation) == Rotation.isLandscape(d.rotation)) return d.copy(rotation = rotation)
        val cx = d.x + d.widthMm * d.scale / 2.0
        val cy = d.y + d.heightMm * d.scale / 2.0
        return d.copy(
            rotation = rotation,
            widthPx = d.heightPx, heightPx = d.widthPx,
            widthMm = d.heightMm, heightMm = d.widthMm,
            bezelX = d.bezelY, bezelY = d.bezelX,
            x = Limits.coord(cx - d.heightMm * d.scale / 2.0),
            y = Limits.coord(cy - d.widthMm * d.scale / 2.0)
        )
    }

    @Synchronized
    fun setBrightness(v: Double): Boolean {
        if (v.isNaN()) return false
        val c = Limits.brightness(v)
        if (c == brightness) return false
        brightness = c
        rev++
        return true
    }

    /** Removes a device only when it is offline. */
    @Synchronized
    fun forget(id: String): ForgetResult {
        val d = devices[id] ?: return ForgetResult.NOT_FOUND
        if (d.online) return ForgetResult.ONLINE
        val before = layout()
        devices.remove(id)
        rev++
        boundsMayHaveChanged(before)
        return ForgetResult.REMOVED
    }

    @Synchronized fun peekNextImageRev(): Long = imageRev + 1

    /** Records a newly relayed image and returns its rev. */
    @Synchronized
    fun setImage(
        width: Int, height: Int, url: String, kind: String = ImageInfo.KIND_STILL, durationMs: Long = 0L
    ): Long {
        imageRev++
        // frames start the transition two seconds from now, giving them time to download the file
        image = StoredImage(imageRev, width, height, url, clock() + Fx.IMAGE_LEAD_MS, kind, durationMs)
        rev++
        return imageRev
    }

    /** Drops the image (its file is gone) but keeps the rev counter so revs are never reused. */
    @Synchronized
    fun clearImage() {
        if (image != null) {
            image = null
            rev++
        }
    }

    @Synchronized
    fun markAllOffline() {
        for ((k, v) in devices) if (v.online) devices[k] = v.copy(online = false)
    }

    @Synchronized
    fun snapshot(imagePort: Int, tzOffsetMin: Int = 0): WallState {
        val img = image?.let { ImageInfo(it.rev, it.width, it.height, imagePort, it.url, it.at, it.kind, it.durationMs) }
        return WallState(
            rev, mode, brightness, img, devices.values.sortedBy { it.order }, view, effects, tzOffsetMin, ball,
            cameras = cameras, chimes = chimes, clock = clockSeg
        )
    }

    @Synchronized
    fun toPersistJson(): String {
        val o = JSONObject().put("version", 1).put("rev", rev).put("brightness", brightness)
            .put("imageRev", imageRev)
        val img = image
        if (img != null) {
            o.put(
                "image", JSONObject().put("rev", img.rev).put("width", img.width)
                    .put("height", img.height).put("url", img.url).put("at", img.at).put("kind", img.kind)
                    .put("durationMs", img.durationMs)
            )
        }
        val arr = JSONArray()
        for (d in devices.values) arr.put(Protocol.deviceToJson(d, includeOnline = false))
        o.put("devices", arr)
        // the ball and the clock themselves are not persisted, only whether they are on
        o.put("view", Protocol.viewToJson(view))
        o.put("effects", Protocol.effectsToJson(effects))
        o.put("audio", Protocol.audioToJson(audio))
        o.put("screen", ScreenMath.toJson(screen.copy(active = false))) // sharing never resumes by itself
        o.put("cameras", cameras)
        o.put("chimes", Chimes.settingsToJson(chimes))
        o.put("info", InfoMath.toPersistJson(info)) // with the key, without the statuses
        return o.toString()
    }

    companion object {
        /** Restores persisted state; mode is always photo and every device starts offline. */
        /** Below this much room on an axis the ball does not move along it. */
        const val MIN_TRAVEL_MM = 1.0

        fun restore(json: String?, clock: () -> Long = { System.currentTimeMillis() }): HostState {
            val s = HostState(clock)
            if (json.isNullOrEmpty()) return s
            try {
                val o = JSONObject(json)
                s.rev = Protocol.long(o, "rev")?.coerceAtLeast(0) ?: 0L
                s.brightness = Limits.brightness(Protocol.num(o, "brightness") ?: 1.0)
                s.imageRev = Protocol.long(o, "imageRev")?.coerceAtLeast(0) ?: 0L
                val img = Protocol.decodeImage(o.optJSONObject("image"))
                if (img != null) {
                    s.image = StoredImage(img.rev, img.width, img.height, img.url, img.at, img.kind, img.durationMs)
                    if (img.rev > s.imageRev) s.imageRev = img.rev
                }
                val arr = o.optJSONArray("devices")
                if (arr != null) {
                    val usedOrders = HashSet<Int>()
                    for (i in 0 until arr.length()) {
                        val d = Protocol.decodeDevice(arr.optJSONObject(i) ?: continue) ?: continue
                        if (d.order < 1 || !usedOrders.add(d.order) || s.devices.containsKey(d.id)) continue
                        s.devices[d.id] = d.copy(
                            online = false,
                            scale = Limits.scale(d.scale),
                            bezelX = Limits.bezel(d.bezelX), bezelY = Limits.bezel(d.bezelY),
                            x = Limits.coord(d.x), y = Limits.coord(d.y)
                        )
                    }
                }
                // missing in state written by older versions: the defaults
                s.view = Protocol.decodeView(o.optJSONObject("view"))
                s.effects = Protocol.decodeEffects(o.optJSONObject("effects"))
                s.audio = o.optJSONObject("audio")?.let { Protocol.decodeAudio(it, AudioState()) } ?: AudioState()
                s.screen = (o.optJSONObject("screen")?.let { ScreenMath.patch(ScreenState(), it) } ?: ScreenState())
                    .let { ScreenMath.clamp(it, emptyList()).copy(active = false) }
                s.cameras = o.opt("cameras") == true
                s.chimes = Chimes.decodeSettings(o.optJSONObject("chimes"))
                s.info = InfoMath.restore(o.optJSONObject("info"))
                if (s.effects.ball) {
                    val b = s.bounds()
                    s.ball = s.restingBall(b?.centerX ?: 0.0, b?.centerY ?: 0.0, s.ballScreens(), clock().toDouble())
                }
                if (s.effects.clock) s.clockSeg = s.startClock()
            } catch (e: Exception) {
                return HostState(clock)
            }
            return s
        }
    }
}
