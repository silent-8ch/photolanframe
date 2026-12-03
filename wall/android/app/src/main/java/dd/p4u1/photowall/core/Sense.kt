package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject

/** One face a frame's camera sees (PROTOCOL.md, "Camera sensing"); interface axes as mounted. */
data class SenseFace(
    val x: Double, val y: Double, val w: Double, val h: Double,
    val ax: Double, val ay: Double, val aw: Double,
    val yaw: Double? = null, val roll: Double? = null
)

/** A frame's `sense` report. [hfov]/[vfov] are null unless [status] is `ok`. */
data class SenseReport(
    val status: String,
    val hfov: Double?,
    val vfov: Double?,
    val faces: List<SenseFace>,
    /** Gravity in m/s², interface axes (PROTOCOL.md, "Tilt and calibration"); null when unknown. */
    val gravity: Vec3? = null
)

object SenseCodec {
    const val OK = "ok"
    const val NO_PERMISSION = "noPermission"
    const val NO_CAMERA = "noCamera"
    const val ERROR = "error"
    /** `state.cameras` is false: the camera is released. */
    const val OFF = "off"
    val STATUSES = listOf(OK, NO_PERMISSION, NO_CAMERA, ERROR, OFF)
    const val MAX_FACES = 8
    /** Frames report about 5 times a second. */
    const val INTERVAL_MS = 200L
    /** A frame whose camera is not `ok` still reports this often. */
    const val IDLE_INTERVAL_MS = 5_000L
    /** Host limit per socket. */
    const val MAX_PER_SECOND = 8

    private fun deg(v: Double): Double = Math.toDegrees(v)
    private fun rad(v: Double): Double = Math.toRadians(v)

    /**
     * A face from its box (normalised, interface axes) and the camera's fields of view in degrees:
     * the angles of PROTOCOL.md, "Camera sensing".
     */
    fun face(x: Double, y: Double, w: Double, h: Double, hfov: Double, vfov: Double, yaw: Double? = null, roll: Double? = null): SenseFace {
        val th = Math.tan(rad(hfov) / 2)
        val tv = Math.tan(rad(vfov) / 2)
        return SenseFace(
            x, y, w, h,
            ax = deg(Math.atan((x + w / 2 - 0.5) * 2 * th)),
            ay = deg(Math.atan((y + h / 2 - 0.5) * 2 * tv)),
            aw = deg(2 * Math.atan(w * th)),
            yaw = yaw, roll = roll
        )
    }

    /** Frame → host. */
    fun encode(r: SenseReport): String {
        val o = JSONObject().put("type", "sense")
        body(o, r)
        return o.toString()
    }

    /** Host → watching sockets: the validated report with the sender's id and the host receive time. */
    fun forward(id: String, at: Long, r: SenseReport): String {
        val o = JSONObject().put("type", "sense").put("id", id).put("at", at)
        body(o, r)
        return o.toString()
    }

    private fun body(o: JSONObject, r: SenseReport) {
        o.put("status", r.status).put("hfov", r.hfov ?: JSONObject.NULL).put("vfov", r.vfov ?: JSONObject.NULL)
        val arr = JSONArray()
        for (f in r.faces) {
            arr.put(
                JSONObject().put("x", r4(f.x)).put("y", r4(f.y)).put("w", r4(f.w)).put("h", r4(f.h))
                    .put("ax", r2(f.ax)).put("ay", r2(f.ay)).put("aw", r2(f.aw))
                    .put("yaw", f.yaw?.let { r2(it) } ?: JSONObject.NULL)
                    .put("roll", f.roll?.let { r2(it) } ?: JSONObject.NULL)
            )
        }
        o.put("faces", arr)
        val g = r.gravity
        o.put("gravity", if (g == null) JSONObject.NULL else JSONArray().put(r2(g.x)).put(r2(g.y)).put(r2(g.z)))
    }

    /** Three finite numbers with a length of 2–20 m/s², else null. */
    fun decodeGravity(o: JSONObject): Vec3? {
        val a = o.optJSONArray("gravity") ?: return null
        if (a.length() != 3) return null
        val v = DoubleArray(3)
        for (i in 0 until 3) {
            val n = (a.opt(i) as? Number)?.toDouble() ?: return null
            if (n.isNaN() || n.isInfinite()) return null
            v[i] = n
        }
        val len = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        return if (len in 2.0..20.0) Vec3(v[0], v[1], v[2]) else null
    }

    private fun r4(v: Double) = Math.round(v * 10_000.0) / 10_000.0
    private fun r2(v: Double) = Math.round(v * 100.0) / 100.0

    /** Validates an incoming `sense` (PROTOCOL.md, "Camera sensing", Validation). */
    fun decode(o: JSONObject): SenseReport {
        val status = Protocol.str(o, "status")?.takeIf { it in STATUSES } ?: ERROR
        if (status != OK) return SenseReport(status, null, null, emptyList(), decodeGravity(o))
        val fov = { k: String -> Protocol.num(o, k)?.takeIf { it >= 1.0 && it <= 179.0 } }
        val faces = ArrayList<SenseFace>()
        val arr = o.optJSONArray("faces")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (faces.size >= MAX_FACES) break
                val f = arr.optJSONObject(i) ?: continue
                val x = Protocol.num(f, "x") ?: continue
                val y = Protocol.num(f, "y") ?: continue
                val w = Protocol.num(f, "w") ?: continue
                val h = Protocol.num(f, "h") ?: continue
                faces.add(
                    SenseFace(
                        Limits.clamp(x, 0.0, 1.0), Limits.clamp(y, 0.0, 1.0), Limits.clamp(w, 0.0, 1.0), Limits.clamp(h, 0.0, 1.0),
                        ax = Limits.clamp(Protocol.num(f, "ax") ?: 0.0, -90.0, 90.0),
                        ay = Limits.clamp(Protocol.num(f, "ay") ?: 0.0, -90.0, 90.0),
                        aw = Limits.clamp(Protocol.num(f, "aw") ?: 0.0, 0.0, 180.0),
                        yaw = Protocol.num(f, "yaw")?.let { Limits.clamp(it, -180.0, 180.0) },
                        roll = Protocol.num(f, "roll")?.let { Limits.clamp(it, -180.0, 180.0) }
                    )
                )
            }
        }
        return SenseReport(status, fov("hfov"), fov("vfov"), faces, decodeGravity(o))
    }

    fun watchSense(on: Boolean): String = JSONObject().put("type", "watchSense").put("on", on).toString()
}

/** Frame side of PROTOCOL.md, "Turning the cameras on and off". */
object CameraSwitch {
    enum class Action {
        /** Not sensing at all (no role, or in the background): nothing is reported. */
        STOP,
        /** Sensing, but `state.cameras` is false: the camera is released and `off` is reported. */
        OFF,
        /** Sensing with the camera running. */
        RUN
    }

    /**
     * [sensing]: this device is a frame in the foreground; [cameras]: `cameras` of the latest
     * `state` received from the host (false before any arrives).
     */
    fun action(sensing: Boolean, cameras: Boolean): Action = when {
        !sensing -> Action.STOP
        cameras -> Action.RUN
        else -> Action.OFF
    }

    /** Camera permission is asked for only when the camera is to run, is not granted, and was never asked. */
    fun shouldAsk(action: Action, granted: Boolean, askedBefore: Boolean): Boolean =
        action == Action.RUN && !granted && !askedBefore

    /** The `off` report: no faces, no fields of view. */
    fun offReport(gravity: Vec3? = null): SenseReport = SenseReport(SenseCodec.OFF, null, null, emptyList(), gravity)
}
