package dd.p4u1.photowall.core

import org.json.JSONObject

/** One camera's correction (PROTOCOL.md, "Camera calibration"). */
data class CameraFix(val a: Double = 1.0, val b: Double = 0.0, val dy: Double = 0.0)

/** Learnt corrections for the cameras; [at] is when they were fitted (host ms). */
data class Calibration(val faceScale: Double = 1.0, val cameras: Map<String, CameraFix> = emptyMap(), val at: Long = 0L) {
    /** [f] as camera [id] should have reported it. */
    fun apply(id: String, f: SenseFace): SenseFace {
        val c = cameras[id] ?: return f
        val ax = Math.toDegrees(Math.atan(c.a * Math.tan(Math.toRadians(f.ax)) + c.b))
        return f.copy(ax = Limits.clamp(ax, -89.9, 89.9), ay = Limits.clamp(f.ay + c.dy, -89.9, 89.9))
    }
}

object CalibrationMath {
    const val STEP_CENTRE = "centre"
    const val STEP_LEFT = "left"
    const val STEP_RIGHT = "right"
    val STEPS = listOf(STEP_CENTRE, STEP_LEFT, STEP_RIGHT)
    const val CAPTURE_MS = 2_000L
    const val MIN_DISTANCE_MM = 500.0
    const val MAX_DISTANCE_MM = 6_000.0

    /** One step's capture: the true x and z of the person and each camera's averaged face. */
    data class Capture(val step: String, val x: Double, val z: Double, val faces: Map<String, SenseFace>)

    /** The true x of a step on a wall with bounds [b]. */
    fun stepX(step: String, b: RectD): Double = when (step) {
        STEP_LEFT -> b.left
        STEP_RIGHT -> b.right
        else -> b.centerX
    }

    /** The average of several faces from one camera (angles averaged in tan space). */
    fun average(faces: List<SenseFace>): SenseFace? {
        if (faces.isEmpty()) return null
        var tx = 0.0; var ty = 0.0; var aw = 0.0
        for (f in faces) {
            tx += Math.tan(Math.toRadians(f.ax)); ty += Math.tan(Math.toRadians(f.ay)); aw += f.aw
        }
        val n = faces.size.toDouble()
        val first = faces[0]
        return first.copy(
            ax = Math.toDegrees(Math.atan(tx / n)), ay = Math.toDegrees(Math.atan(ty / n)), aw = aw / n,
            yaw = null, roll = null
        )
    }

    /** Fits the corrections; null when there is no `centre` capture or no camera saw anything in it. */
    fun fit(devices: List<Device>, captures: List<Capture>, now: Long): Calibration? {
        val centre = captures.firstOrNull { it.step == STEP_CENTRE } ?: return null
        val byId = devices.associateBy { it.id }
        val cams = centre.faces.keys.filter { byId.containsKey(it) }
        if (cams.isEmpty()) return null
        // the person's height in the centre step: where the cameras agree
        var ySum = 0.0
        for (id in cams) {
            val cam = SenseLocator.cameraPoint(byId.getValue(id))
            ySum += cam.y + centre.z * Math.tan(Math.toRadians(centre.faces.getValue(id).ay))
        }
        val y = ySum / cams.size
        val fixes = HashMap<String, CameraFix>()
        var scaleSum = 0.0
        var scaleN = 0
        for (d in devices) {
            val cam = SenseLocator.cameraPoint(d)
            val xs = ArrayList<Double>()   // tan(reported ax)
            val ts = ArrayList<Double>()   // tan(true ax)
            for (c in captures) {
                val f = c.faces[d.id] ?: continue
                xs.add(Math.tan(Math.toRadians(f.ax)))
                ts.add((c.x - cam.x) / c.z)
                val trueDist = Math.sqrt((c.x - cam.x).let { it * it } + (y - cam.y).let { it * it } + c.z * c.z)
                val est = SenseLocator.singleRayDistance(f.aw)
                if (est != null && est > 0.0) { scaleSum += trueDist / est; scaleN++ }
            }
            if (xs.isEmpty()) continue
            var a = 1.0
            var b: Double
            if (xs.size >= 2) {
                val n = xs.size
                val mx = xs.average(); val mt = ts.average()
                var sxx = 0.0; var sxt = 0.0
                for (i in 0 until n) { sxx += (xs[i] - mx) * (xs[i] - mx); sxt += (xs[i] - mx) * (ts[i] - mt) }
                if (sxx > 1e-9) a = sxt / sxx
                a = Limits.clamp(a, 0.5, 2.0)
                b = mt - a * mx
            } else {
                b = ts[0] - xs[0]
            }
            b = Limits.clamp(b, -0.5, 0.5)
            val cf = centre.faces[d.id]
            val dy = if (cf == null) 0.0 else
                Limits.clamp(Math.toDegrees(Math.atan((y - cam.y) / centre.z)) - cf.ay, -20.0, 20.0)
            fixes[d.id] = CameraFix(a, b, dy)
        }
        val faceScale = if (scaleN == 0) 1.0 else Limits.clamp(scaleSum / scaleN, 0.5, 2.0)
        return Calibration(faceScale, fixes, now)
    }

    fun toJson(c: Calibration): JSONObject {
        val cams = JSONObject()
        for ((id, f) in c.cameras) cams.put(id, JSONObject().put("a", f.a).put("b", f.b).put("dy", f.dy))
        return JSONObject().put("faceScale", c.faceScale).put("cameras", cams).put("at", c.at)
    }

    /** Lenient: out-of-range values are clamped, broken entries dropped; null when unusable. */
    fun fromJson(o: JSONObject?): Calibration? {
        if (o == null) return null
        val cams = HashMap<String, CameraFix>()
        val co = o.optJSONObject("cameras")
        if (co != null) {
            for (id in co.keys()) {
                if (cams.size >= 64 || id.isEmpty() || id.length > Protocol.MAX_ID_LENGTH) continue
                val f = co.optJSONObject(id) ?: continue
                cams[id] = CameraFix(
                    Limits.clamp(Protocol.num(f, "a") ?: 1.0, 0.5, 2.0),
                    Limits.clamp(Protocol.num(f, "b") ?: 0.0, -0.5, 0.5),
                    Limits.clamp(Protocol.num(f, "dy") ?: 0.0, -20.0, 20.0)
                )
            }
        }
        return Calibration(Limits.clamp(Protocol.num(o, "faceScale") ?: 1.0, 0.5, 2.0), cams, Protocol.long(o, "at") ?: 0L)
    }

    /**
     * The wall's down direction from devices' gravity vectors (interface axes = wall axes, but `+z` of
     * a device points toward the viewer, which is the wall's `+z` too): the unit average, or null.
     */
    fun down(gravity: List<Vec3>): Vec3? {
        if (gravity.isEmpty()) return null
        var x = 0.0; var y = 0.0; var z = 0.0
        for (g in gravity) {
            val n = Math.sqrt(g.x * g.x + g.y * g.y + g.z * g.z)
            if (n <= 0.0) continue
            x += g.x / n; y += g.y / n; z += g.z / n
        }
        val n = Math.sqrt(x * x + y * y + z * z)
        if (n < 1e-6) return null
        return Vec3(x / n, y / n, z / n)
    }

    /** Degrees the wall leans back for a [down] direction. */
    fun tiltDeg(down: Vec3): Double = Math.toDegrees(Math.atan2(-down.z, down.y))
}
