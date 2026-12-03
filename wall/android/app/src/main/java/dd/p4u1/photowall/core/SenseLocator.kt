package dd.p4u1.photowall.core

/** A point in world mm: x right, y down the wall, z out of the wall into the room. */
data class Vec3(val x: Double, val y: Double, val z: Double)

/** Where a person is, and how many cameras saw them. */
data class PersonFix(val point: Vec3, val cameras: Int)

/**
 * Where the person in front of the wall is, from each camera's latest `sense` (PROTOCOL.md, "Camera
 * sensing", "Where each camera is"). The same rules as the Mac page's `lib/sense.js`.
 */
object SenseLocator {
    const val STALE_MS = 2_000L
    const val FACE_HALF_WIDTH_MM = 75.0

    /** The camera of a device: mid-bezel along its natural top edge, world mm (z = 0). */
    fun cameraPoint(d: Device): Vec3 {
        val w = Geometry.effectiveWidth(d)
        val h = Geometry.effectiveHeight(d)
        return when (d.rotation) {
            90 -> Vec3(d.x + w + d.bezelX / 2, d.y + h / 2, 0.0)
            180 -> Vec3(d.x + w / 2, d.y + h + d.bezelY / 2, 0.0)
            270 -> Vec3(d.x - d.bezelX / 2, d.y + h / 2, 0.0)
            else -> Vec3(d.x + w / 2, d.y - d.bezelY / 2, 0.0)
        }
    }

    /** Unit direction toward a face, or null for angles at (or past) ±89°. */
    fun direction(f: SenseFace): Vec3? {
        if (Math.abs(f.ax) >= 89.0 || Math.abs(f.ay) >= 89.0) return null
        val x = Math.tan(Math.toRadians(f.ax))
        val y = Math.tan(Math.toRadians(f.ay))
        val n = Math.sqrt(x * x + y * y + 1.0)
        return Vec3(x / n, y / n, 1.0 / n)
    }

    /** How far along its ray a face of angular width [aw] degrees is (a 150 mm face); null if unusable. */
    fun singleRayDistance(aw: Double): Double? =
        if (aw <= 0.0 || aw >= 180.0 || aw.isNaN()) null else FACE_HALF_WIDTH_MM / Math.tan(Math.toRadians(aw / 2))

    fun largestFace(r: SenseReport): SenseFace? = r.faces.maxByOrNull { it.w * it.h }

    /** The point closest to all rays (least squares); null when fewer than two or (nearly) parallel. */
    fun closestPoint(origins: List<Vec3>, dirs: List<Vec3>): Vec3? {
        if (origins.size < 2 || origins.size != dirs.size) return null
        val m = Array(3) { DoubleArray(3) }
        val b = DoubleArray(3)
        for (k in origins.indices) {
            val d = doubleArrayOf(dirs[k].x, dirs[k].y, dirs[k].z)
            val o = doubleArrayOf(origins[k].x, origins[k].y, origins[k].z)
            for (i in 0 until 3) for (j in 0 until 3) {
                val p = (if (i == j) 1.0 else 0.0) - d[i] * d[j]
                m[i][j] += p
                b[i] += p * o[j]
            }
        }
        return solve3(m, b)
    }

    private fun det(a: Array<DoubleArray>): Double =
        a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
            a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
            a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])

    private fun solve3(m: Array<DoubleArray>, b: DoubleArray): Vec3? {
        val d = det(m)
        var mx = 1e-12
        for (row in m) for (v in row) mx = maxOf(mx, Math.abs(v))
        if (d.isNaN() || Math.abs(d) < 1e-9 * mx * mx * mx) return null
        val out = DoubleArray(3)
        for (c in 0 until 3) {
            val mc = Array(3) { r -> DoubleArray(3) { k -> if (k == c) b[r] else m[r][k] } }
            out[c] = det(mc) / d
        }
        return Vec3(out[0], out[1], out[2])
    }

    /**
     * The person, from the latest report per device id ([reports]: id → report and host ms received),
     * using the largest face of every fresh `ok` camera; null when none sees a face.
     */
    fun locate(
        devices: List<Device>, reports: Map<String, Pair<SenseReport, Long>>, nowMs: Long, cal: Calibration? = null
    ): PersonFix? {
        val origins = ArrayList<Vec3>()
        val dirs = ArrayList<Vec3>()
        val faces = ArrayList<SenseFace>()
        for (d in devices) {
            val (r, at) = reports[d.id] ?: continue
            if (r.status != SenseCodec.OK || nowMs - at > STALE_MS) continue
            val raw = largestFace(r) ?: continue
            val f = cal?.apply(d.id, raw) ?: raw
            val dir = direction(f) ?: continue
            origins.add(cameraPoint(d)); dirs.add(dir); faces.add(f)
        }
        if (origins.isEmpty()) return null
        var p = closestPoint(origins, dirs)
        if (p != null && !(p.z > 0.0)) p = null // rays that meet behind the wall say nothing useful
        if (p == null) {
            var sx = 0.0; var sy = 0.0; var sz = 0.0; var n = 0
            for (k in origins.indices) {
                val t = (singleRayDistance(faces[k].aw) ?: continue) * (cal?.faceScale ?: 1.0)
                sx += origins[k].x + dirs[k].x * t; sy += origins[k].y + dirs[k].y * t; sz += origins[k].z + dirs[k].z * t
                n++
            }
            if (n == 0) return null
            p = Vec3(sx / n, sy / n, sz / n)
        }
        return PersonFix(p, origins.size)
    }
}
