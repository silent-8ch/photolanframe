package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject

/** Wire encode/decode for the control channel. Every encode returns one line without the trailing newline. */
object Protocol {
    const val CONTROL_PORT = 47801
    const val IMAGE_PORT = 47802
    const val SERVICE_TYPE = "_photowall._tcp."
    const val SERVICE_NAME = "Photo Wall"
    const val MAX_LINE_BYTES = 64 * 1024
    const val MAX_ID_LENGTH = 64
    const val MAX_NAME_LENGTH = 64
    const val MAX_URL_LENGTH = 2048
    const val PING_INTERVAL_MS = 5_000L
    const val QUICK_PINGS = 3
    const val QUICK_PING_GAP_MS = 200L
    const val SILENCE_TIMEOUT_MS = 15_000

    // ---- lenient field access (no type coercion, so behaviour is identical on Android and JVM org.json) ----

    fun str(o: JSONObject, key: String): String? = o.opt(key) as? String

    fun num(o: JSONObject, key: String): Double? {
        val v = (o.opt(key) as? Number)?.toDouble() ?: return null
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    fun int(o: JSONObject, key: String): Int? {
        val v = num(o, key) ?: return null
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) return null
        return v.toInt()
    }

    fun long(o: JSONObject, key: String): Long? {
        val v = num(o, key) ?: return null
        if (v < -9.0e15 || v > 9.0e15) return null
        return v.toLong()
    }

    /** A `rotation` field: exactly 0, 90, 180 or 270 as a JSON number; anything else is null (ignored). */
    fun rotation(o: JSONObject, key: String = "rotation"): Int? {
        val v = num(o, key) ?: return null
        return if (v == 0.0 || v == 90.0 || v == 180.0 || v == 270.0) v.toInt() else null
    }

    /** Parses one line; null when it is not a JSON object with a string `type`. */
    fun parse(line: String): JSONObject? {
        val t = line.trim()
        if (t.isEmpty() || t[0] != '{') return null
        return try {
            val o = JSONObject(t)
            if (str(o, "type") == null) null else o
        } catch (e: Exception) {
            null
        }
    }

    fun type(o: JSONObject): String = str(o, "type") ?: ""

    // ---- frame -> host ----

    fun hello(h: Hello): String = JSONObject()
        .put("type", "hello").put("id", h.id).put("name", h.name).put("platform", h.platform)
        .put("widthPx", h.widthPx).put("heightPx", h.heightPx)
        .put("widthMm", h.widthMm).put("heightMm", h.heightMm).toString()

    /** `via`: a bridge on the host's own machine names the address of the browser it speaks for. */
    fun via(addr: String): String = JSONObject().put("type", "via").put("addr", addr).toString()

    /** `ping`, optionally carrying the sender's monotonic clock in ms for clock sync. */
    fun ping(t: Long? = null): String =
        if (t == null) "{\"type\":\"ping\"}" else JSONObject().put("type", "ping").put("t", t).toString()

    fun setMode(mode: String): String = JSONObject().put("type", "setMode").put("mode", mode).toString()

    fun moveDevice(id: String, x: Double, y: Double): String =
        JSONObject().put("type", "moveDevice").put("id", id).put("x", x).put("y", y).toString()

    fun setDevice(
        id: String, scale: Double? = null, bezelX: Double? = null, bezelY: Double? = null, rotation: Int? = null,
        chimes: Boolean? = null
    ): String {
        val o = JSONObject().put("type", "setDevice").put("id", id)
        if (scale != null) o.put("scale", scale)
        if (bezelX != null) o.put("bezelX", bezelX)
        if (bezelY != null) o.put("bezelY", bezelY)
        if (rotation != null) o.put("rotation", rotation)
        if (chimes != null) o.put("chimes", chimes)
        return o.toString()
    }

    fun setImage(url: String): String = JSONObject().put("type", "setImage").put("url", url).toString()

    fun setBrightness(value: Double): String =
        JSONObject().put("type", "setBrightness").put("value", value).toString()

    fun setCameras(on: Boolean): String = JSONObject().put("type", "setCameras").put("on", on).toString()

    fun setChimes(on: Boolean? = null, volume: Double? = null): String = Chimes.setChimes(on, volume)

    fun chimeNow(): String = Chimes.chimeNow()

    fun forget(id: String): String = JSONObject().put("type", "forget").put("id", id).toString()

    // ---- host -> frame ----

    /** `pong`: echoes the ping's `t` (if it had a numeric one) and adds the host wall clock. */
    fun pong(t: Number? = null, hostMs: Long? = null): String {
        val o = JSONObject().put("type", "pong")
        if (t != null) o.put("t", t)
        if (hostMs != null) o.put("host", hostMs)
        return o.toString()
    }

    /** The numeric `t` of a ping, kept in its original integer/float form for the echo. */
    fun pingTime(o: JSONObject): Number? {
        val v = o.opt("t") as? Number ?: return null
        val d = v.toDouble()
        return if (d.isNaN() || d.isInfinite()) null else v
    }

    fun error(message: String): String = JSONObject().put("type", "error").put("message", message).toString()

    fun deviceToJson(d: Device, includeOnline: Boolean = true): JSONObject {
        val o = JSONObject()
            .put("id", d.id).put("name", d.name).put("platform", d.platform).put("order", d.order)
        if (includeOnline) o.put("online", d.online)
        return o.put("widthPx", d.widthPx).put("heightPx", d.heightPx)
            .put("widthMm", d.widthMm).put("heightMm", d.heightMm)
            .put("scale", d.scale).put("x", d.x).put("y", d.y)
            .put("bezelX", d.bezelX).put("bezelY", d.bezelY).put("rotation", d.rotation)
            .put("chimes", d.chimes)
    }

    fun encodeState(s: WallState): String {
        val o = JSONObject().put("type", "state").put("rev", s.rev).put("mode", s.mode)
            .put("brightness", s.brightness)
        val img = s.image
        if (img == null) {
            o.put("image", JSONObject.NULL)
        } else {
            o.put(
                "image", JSONObject().put("rev", img.rev).put("width", img.width)
                    .put("height", img.height).put("port", img.port).put("url", img.url)
                    .put("at", img.at).put("kind", img.kind)
                    .also { if (img.isVideo) it.put("durationMs", img.durationMs) }
            )
        }
        val arr = JSONArray()
        for (d in s.devices) {
            val dj = deviceToJson(d)
            s.stats[d.id]?.let { dj.put("stats", DeviceStatsCodec.toJson(it)) }
            s.net[d.id]?.let { n ->
                dj.put("ip", n.ip)
                if (n.mac != null) dj.put("mac", n.mac)
            }
            arr.put(dj)
        }
        o.put("devices", arr)
        o.put("view", viewToJson(s.view))
        o.put("effects", effectsToJson(s.effects))
        o.put("tzOffsetMin", s.tzOffsetMin)
        o.put("cameras", s.cameras)
        o.put("chimes", Chimes.settingsToJson(s.chimes))
        val ball = s.ball
        if (ball == null) {
            o.put("ball", JSONObject.NULL)
        } else {
            // `at` is always a whole number of ms, sent as an integer
            o.put(
                "ball", JSONObject().put("x", ball.x).put("y", ball.y).put("vx", ball.vx).put("vy", ball.vy)
                    .put("at", Math.round(ball.at))
            )
        }
        val clock = s.clock
        if (clock == null) {
            o.put("clock", JSONObject.NULL)
        } else {
            o.put(
                "clock", JSONObject().put("x", clock.x).put("y", clock.y).put("vx", clock.vx).put("vy", clock.vy)
                    .put("at", Math.round(clock.at)).put("n", clock.n)
            )
        }
        s.stream?.let { o.put("stream", JSONObject().put("port", it.port).put("fps", it.fps)) }
        s.audio?.let { o.put("audio", audioToJson(it)) }
        s.screen?.let { o.put("screen", ScreenMath.toJson(it)) }
        s.displays?.let { o.put("displays", ScreenMath.displaysToJson(it)) }
        s.info?.let { o.put("info", InfoMath.toJson(it)) }
        val tilt = s.tilt
        if (tilt != null) {
            o.put(
                "tilt", JSONObject().put("down", JSONArray().put(tilt.x).put(tilt.y).put(tilt.z))
                    .put("deg", Math.round(Tilt.tiltDeg(tilt) * 10.0) / 10.0)
            )
        } else {
            o.put("tilt", JSONObject.NULL)
        }
        return o.toString()
    }

    // ---- decoding ----

    /** Validates a `hello`; null when it is unusable. */
    fun decodeHello(o: JSONObject): Hello? {
        val id = str(o, "id") ?: return null
        if (id.isEmpty() || id.length > MAX_ID_LENGTH) return null
        val widthPx = int(o, "widthPx") ?: return null
        val heightPx = int(o, "heightPx") ?: return null
        val widthMm = num(o, "widthMm") ?: return null
        val heightMm = num(o, "heightMm") ?: return null
        if (widthPx !in 1..100_000 || heightPx !in 1..100_000) return null
        if (widthMm < 1.0 || widthMm > 100_000.0 || heightMm < 1.0 || heightMm > 100_000.0) return null
        val name = cleanText(str(o, "name") ?: "", MAX_NAME_LENGTH).ifEmpty { "Device" }
        val platform = cleanText(str(o, "platform") ?: "", 16).ifEmpty { "unknown" }
        return Hello(id, name, platform, widthPx, heightPx, widthMm, heightMm)
    }

    fun cleanText(s: String, max: Int): String {
        val sb = StringBuilder()
        for (ch in s) {
            if (sb.length >= max) break
            if (ch >= ' ' && ch != '\u007f') sb.append(ch)
        }
        return sb.toString().trim()
    }

    /** Decodes a device object; null when a field needed for geometry is missing or degenerate. */
    fun decodeDevice(o: JSONObject): Device? {
        val id = str(o, "id") ?: return null
        if (id.isEmpty()) return null
        val widthPx = int(o, "widthPx") ?: return null
        val heightPx = int(o, "heightPx") ?: return null
        val widthMm = num(o, "widthMm") ?: return null
        val heightMm = num(o, "heightMm") ?: return null
        val scale = num(o, "scale") ?: Limits.DEFAULT_SCALE
        if (widthPx <= 0 || heightPx <= 0 || widthMm <= 0.0 || heightMm <= 0.0 || scale <= 0.0) return null
        return Device(
            id = id,
            name = str(o, "name") ?: "",
            platform = str(o, "platform") ?: "",
            order = int(o, "order") ?: 0,
            online = (o.opt("online") as? Boolean) ?: false,
            widthPx = widthPx, heightPx = heightPx, widthMm = widthMm, heightMm = heightMm,
            scale = scale,
            x = num(o, "x") ?: 0.0,
            y = num(o, "y") ?: 0.0,
            bezelX = num(o, "bezelX") ?: 0.0,
            bezelY = num(o, "bezelY") ?: 0.0,
            rotation = rotation(o) ?: 0, // missing (old host / old persisted state) or invalid means 0
            chimes = (o.opt("chimes") as? Boolean) ?: true // missing or invalid means true
        )
    }

    fun decodeImage(o: JSONObject?, defaultPort: Int = IMAGE_PORT): ImageInfo? {
        if (o == null) return null
        val rev = long(o, "rev") ?: return null
        val w = int(o, "width") ?: return null
        val h = int(o, "height") ?: return null
        if (w <= 0 || h <= 0) return null
        val port = int(o, "port") ?: defaultPort
        if (port !in 1..65535) return null
        val kind = ImageInfo.kindOf(str(o, "kind"))
        val duration = if (kind == ImageInfo.KIND_VIDEO) (long(o, "durationMs") ?: 0L).coerceAtLeast(0L) else 0L
        return ImageInfo(rev, w, h, port, str(o, "url") ?: "", long(o, "at") ?: 0L, kind, duration)
    }

    /** Decodes a `state` message (also used for the frame's on-disk copy of the last state). */
    fun decodeState(o: JSONObject): WallState? {
        if (type(o) != "state") return null
        val devices = ArrayList<Device>()
        val arr = o.optJSONArray("devices")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                decodeDevice(d)?.let { devices.add(it) }
            }
        }
        val mode = str(o, "mode").let { if (Mode.isValid(it)) it!! else Mode.PHOTO }
        return WallState(
            rev = long(o, "rev") ?: 0L,
            mode = mode,
            brightness = Limits.brightness(num(o, "brightness") ?: 1.0),
            image = decodeImage(o.optJSONObject("image")),
            devices = devices,
            view = decodeView(o.optJSONObject("view")),
            effects = decodeEffects(o.optJSONObject("effects")),
            tzOffsetMin = (int(o, "tzOffsetMin") ?: 0).coerceIn(-24 * 60, 24 * 60),
            ball = decodeBall(o.optJSONObject("ball")),
            stream = StreamProtocol.decodeStream(o.optJSONObject("stream")),
            audio = o.optJSONObject("audio")?.let { decodeAudio(it, AudioState()) },
            screen = o.optJSONObject("screen")?.let { ScreenMath.patch(ScreenState(), it) },
            displays = ScreenMath.decodeDisplays(o.optJSONArray("displays")),
            cameras = o.opt("cameras") == true,
            chimes = Chimes.decodeSettings(o.optJSONObject("chimes")),
            clock = decodeClock(o.optJSONObject("clock")),
            info = InfoMath.decode(o.optJSONObject("info"))
        )
    }

    // ---- effects (v2) ----

    fun viewToJson(v: ViewState): JSONObject = JSONObject().put("zoom", v.zoom).put("cx", v.cx).put("cy", v.cy)

    fun effectsToJson(e: Effects): JSONObject = JSONObject().put("drift", e.drift)
        .put("transition", e.transition).put("overlay", e.overlay).put("ball", e.ball)
        .put("window", e.window).put("clock", e.clock)

    /** Missing object or fields mean the defaults (1 / 0.5 / 0.5); values are clamped. */
    fun decodeView(o: JSONObject?): ViewState {
        if (o == null) return ViewState()
        return ViewState(num(o, "zoom") ?: 1.0, num(o, "cx") ?: 0.5, num(o, "cy") ?: 0.5).clamped()
    }

    /** The valid `effects` fields present in [o]; anything invalid is left out (ignored). */
    fun decodeEffectsPatch(o: JSONObject?): EffectsPatch {
        if (o == null) return EffectsPatch()
        return EffectsPatch(
            drift = o.opt("drift") as? Boolean,
            transition = str(o, "transition")?.takeIf { it in Fx.TRANSITIONS },
            overlay = str(o, "overlay")?.takeIf { it in Fx.OVERLAYS },
            ball = o.opt("ball") as? Boolean,
            window = o.opt("window") as? Boolean,
            clock = o.opt("clock") as? Boolean
        )
    }

    fun decodeEffects(o: JSONObject?): Effects = decodeEffectsPatch(o).applyTo(Effects())

    fun decodeBall(o: JSONObject?): Ball? {
        if (o == null) return null
        val x = num(o, "x") ?: return null
        val y = num(o, "y") ?: return null
        return Ball(x, y, num(o, "vx") ?: 0.0, num(o, "vy") ?: 0.0, num(o, "at") ?: 0.0)
    }

    /** A missing or malformed `clock` means null (nothing is drawn); missing velocity, time or count mean 0. */
    fun decodeClock(o: JSONObject?): ClockSegment? {
        if (o == null) return null
        val x = num(o, "x") ?: return null
        val y = num(o, "y") ?: return null
        return ClockSegment(x, y, num(o, "vx") ?: 0.0, num(o, "vy") ?: 0.0, num(o, "at") ?: 0.0, long(o, "n") ?: 0L)
    }

    fun audioToJson(a: AudioState): JSONObject = JSONObject().put("enabled", a.enabled).put("volume", a.volume)

    /** [base] with the valid `enabled` / `volume` fields of [o] applied (volume clamped to 0–1). */
    fun decodeAudio(o: JSONObject, base: AudioState): AudioState = AudioState(
        (o.opt("enabled") as? Boolean) ?: base.enabled,
        num(o, "volume") ?: base.volume
    ).clamped()

    fun setAudio(enabled: Boolean? = null, volume: Double? = null): String {
        val o = JSONObject().put("type", "setAudio")
        if (enabled != null) o.put("enabled", enabled)
        if (volume != null) o.put("volume", volume)
        return o.toString()
    }

    fun getState(): String = "{\"type\":\"getState\"}"

    fun setView(v: ViewState): String =
        JSONObject().put("type", "setView").put("zoom", v.zoom).put("cx", v.cx).put("cy", v.cy).toString()

    fun setEffects(p: EffectsPatch): String {
        val o = JSONObject().put("type", "setEffects")
        if (p.drift != null) o.put("drift", p.drift)
        if (p.transition != null) o.put("transition", p.transition)
        if (p.overlay != null) o.put("overlay", p.overlay)
        if (p.window != null) o.put("window", p.window)
        if (p.ball != null) o.put("ball", p.ball)
        if (p.clock != null) o.put("clock", p.clock)
        return o.toString()
    }

    fun ripple(x: Double, y: Double): String = JSONObject().put("type", "ripple").put("x", x).put("y", y).toString()

    fun rippleEvent(x: Double, y: Double, at: Long): String =
        JSONObject().put("type", "ripple").put("x", x).put("y", y).put("at", at).toString()

    fun nav(dir: Int): String = JSONObject().put("type", "nav").put("dir", dir).toString()

    /** `dir` of a nav message: exactly 1 or -1, else null. */
    fun navDir(o: JSONObject): Int? {
        val v = num(o, "dir") ?: return null
        return if (v == 1.0) 1 else if (v == -1.0) -1 else null
    }

    fun ballMove(x: Double, y: Double): String =
        JSONObject().put("type", "ballMove").put("x", x).put("y", y).toString()

    fun ballThrow(x: Double, y: Double, vx: Double, vy: Double): String =
        JSONObject().put("type", "ballThrow").put("x", x).put("y", y).put("vx", vx).put("vy", vy).toString()

    /** http/https only, with a host, bounded length. */
    fun isHttpUrl(url: String?): Boolean {
        if (url == null || url.isEmpty() || url.length > MAX_URL_LENGTH) return false
        return try {
            val u = java.net.URI(url)
            val scheme = u.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !u.host.isNullOrEmpty()
        } catch (e: Exception) {
            false
        }
    }
}
