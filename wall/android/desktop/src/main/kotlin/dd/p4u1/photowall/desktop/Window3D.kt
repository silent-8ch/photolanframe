package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Hash
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.Vec3
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The 3D window (`effects.window`, desktop host only): a room behind the wall seen through it from
 * the eye of the person the cameras locate (PROTOCOL.md, "3D window"). Pure geometry here;
 * [WindowPainter] draws it. Wall frame throughout: x right, y down the wall, z out into the room.
 */
object Window3D {
    /** Default eye distance from the wall with nobody in view, mm. */
    const val DEFAULT_EYE_Z = 1500.0
    /** The eye never comes closer than this, so the projection stays finite. */
    const val MIN_EYE_Z = 200.0
    /** Room depth as a multiple of the wall's width. */
    const val DEPTH = 1.5
    /** Objects in front of the wall come out at most this fraction of the eye distance. */
    const val FRONT_MAX = 0.4
    const val OBJECTS = 10
    /** Of [OBJECTS], this many float in front of the wall. */
    const val FRONT_OBJECTS = 3
    /** Grid cells across the room's width (the other directions use the same spacing). */
    const val GRID_CELLS = 8

    /** Orthonormal room axes from the wall's down: [right], [down] (gravity) and [back] (into the wall). */
    class Basis(val right: Vec3, val down: Vec3, val back: Vec3)

    fun basis(down: Vec3): Basis {
        val d = norm(down) ?: Vec3(0.0, 1.0, 0.0)
        // right: the wall's x with its component along down removed
        var r = norm(sub(Vec3(1.0, 0.0, 0.0), scale(d, d.x)))
        if (r == null) r = norm(sub(Vec3(0.0, 0.0, -1.0), scale(d, -d.z)))!!
        val back = cross(d, r)
        return Basis(r, d, back)
    }

    /**
     * The room: [centre] is the middle of its front opening, [w]/[h] its width and height, [depth]
     * how far it goes back. The opening is pushed back just enough that the whole room is behind the wall.
     */
    class Room(val basis: Basis, val centre: Vec3, val w: Double, val h: Double, val depth: Double) {
        /** A point in room coordinates: [u] right, [v] down, [s] back from the opening. */
        fun point(u: Double, v: Double, s: Double): Vec3 {
            val r = basis.right; val d = basis.down; val k = basis.back
            return Vec3(
                centre.x + r.x * u + d.x * v + k.x * s,
                centre.y + r.y * u + d.y * v + k.y * s,
                centre.z + r.z * u + d.z * v + k.z * s
            )
        }
    }

    fun room(b: RectD, down: Vec3): Room {
        val basis = basis(down)
        val w = b.width
        val h = b.height
        // the opening's corners must not stick out of the wall (z > 0)
        var maxZ = 0.0
        for (su in doubleArrayOf(-0.5, 0.5)) for (sv in doubleArrayOf(-0.5, 0.5)) {
            maxZ = max(maxZ, basis.right.z * su * w + basis.down.z * sv * h)
        }
        val push = if (maxZ > 0.0 && basis.back.z < 0.0) maxZ / -basis.back.z else 0.0
        val k = basis.back
        val c = Vec3(b.centerX + k.x * push, b.centerY + k.y * push, k.z * push)
        return Room(basis, c, w, h, DEPTH * w)
    }

    /**
     * The eye at wall time [ms]: the located person blended in by [presence] (0…1) over a default
     * eye [DEFAULT_EYE_Z] out from the wall's centre that drifts slowly.
     */
    fun eye(b: RectD, person: Vec3?, presence: Double, ms: Double): Vec3 {
        val t = ms / 1000.0
        val dx = b.centerX + 0.25 * b.width * sin(2.0 * PI * t / 40.0)
        val dy = b.centerY + 0.12 * b.height * sin(2.0 * PI * t / 29.0)
        val k = if (person == null) 0.0 else presence.coerceIn(0.0, 1.0)
        val x = dx + ((person?.x ?: dx) - dx) * k
        val y = dy + ((person?.y ?: dy) - dy) * k
        val z = DEFAULT_EYE_Z + ((person?.z ?: DEFAULT_EYE_Z) - DEFAULT_EYE_Z) * k
        return Vec3(x, y, max(MIN_EYE_Z, z))
    }

    /**
     * Off-axis projection onto the wall plane: where [q] appears on the wall seen from [e], into
     * [out] as world mm x, y. False when [q] is not in front of the eye (q.z ≥ e.z).
     */
    fun project(e: Vec3, q: Vec3, out: DoubleArray): Boolean {
        val dz = e.z - q.z
        if (dz <= 1e-6) return false
        val s = e.z / dz
        out[0] = e.x + (q.x - e.x) * s
        out[1] = e.y + (q.y - e.y) * s
        return true
    }

    /** The five inner surfaces. [inward] is the surface normal pointing into the room. */
    class Surface(val name: String, val corners: List<Vec3>, val inward: Vec3, val lines: List<Pair<Vec3, Vec3>>)

    fun surfaces(room: Room): List<Surface> {
        val hw = room.w / 2; val hh = room.h / 2; val dp = room.depth
        val step = room.w / GRID_CELLS
        val b = room.basis
        val up = scale(b.down, -1.0)
        val left = b.right
        val right = scale(b.right, -1.0)
        val front = scale(b.back, -1.0)
        fun steps(len: Double): List<Double> {
            val n = max(1, Math.round(len / step).toInt())
            return (0..n).map { it * len / n }
        }
        fun quad(f: (Double, Double) -> Vec3, a: Double, c: Double): List<Vec3> =
            listOf(f(0.0, 0.0), f(a, 0.0), f(a, c), f(0.0, c))
        fun grid(f: (Double, Double) -> Vec3, a: Double, c: Double): List<Pair<Vec3, Vec3>> {
            val out = ArrayList<Pair<Vec3, Vec3>>()
            for (i in steps(a)) out.add(f(i, 0.0) to f(i, c))
            for (j in steps(c)) out.add(f(0.0, j) to f(a, j))
            return out
        }
        val floor = { a: Double, c: Double -> room.point(-hw + a, hh, c) }
        val ceiling = { a: Double, c: Double -> room.point(-hw + a, -hh, c) }
        val leftWall = { a: Double, c: Double -> room.point(-hw, -hh + a, c) }
        val rightWall = { a: Double, c: Double -> room.point(hw, -hh + a, c) }
        val backWall = { a: Double, c: Double -> room.point(-hw + a, -hh + c, dp) }
        return listOf(
            Surface("back", quad(backWall, room.w, room.h), front, grid(backWall, room.w, room.h)),
            Surface("floor", quad(floor, room.w, dp), up, grid(floor, room.w, dp)),
            Surface("ceiling", quad(ceiling, room.w, dp), b.down, grid(ceiling, room.w, dp)),
            Surface("left", quad(leftWall, room.h, dp), left, grid(leftWall, room.h, dp)),
            Surface("right", quad(rightWall, room.h, dp), right, grid(rightWall, room.h, dp))
        )
    }

    /** True when the inner side of [s] faces the eye (surfaces seen from behind are not drawn). */
    fun faces(s: Surface, e: Vec3): Boolean {
        val c = s.corners[0]
        return dot(s.inward, Vec3(e.x - c.x, e.y - c.y, e.z - c.z)) > 0.0
    }

    /** One floating object: a cube when [cube], else a target; [size] is the cube edge or target radius. */
    class Thing(val index: Int, val cube: Boolean, val centre: Vec3, val size: Double, val spin: Double, val color: Int)

    private val COLORS = intArrayOf(0xFF5A5F, 0xFFC145, 0x4ADE80, 0x60A5FA, 0xC084FC, 0xF472B6)

    /** The floating objects at wall time [ms] for eye [e]; the first [FRONT_OBJECTS] are in front of the wall. */
    fun things(room: Room, e: Vec3, ms: Double): List<Thing> {
        val t = ms / 1000.0
        val out = ArrayList<Thing>(OBJECTS)
        for (i in 0 until OBJECTS) {
            val u = (Hash.hash(i, 11) - 0.5) * 0.8 * room.w
            val bob = 0.03 * room.h * sin(2.0 * PI * (t / (6.0 + 4.0 * Hash.hash(i, 15)) + Hash.hash(i, 16)))
            val v = (Hash.hash(i, 12) - 0.5) * 0.7 * room.h + bob
            val size = (0.06 + 0.05 * Hash.hash(i, 13)) * room.w
            val centre = if (i < FRONT_OBJECTS) {
                val p = room.point(u, v, 0.0)
                Vec3(p.x, p.y, (0.35 + 0.65 * Hash.hash(i, 14)) * FRONT_MAX * e.z)
            } else {
                room.point(u, v, (0.15 + 0.75 * Hash.hash(i, 14)) * room.depth)
            }
            out.add(Thing(i, i % 2 == 0, centre, size, t * (0.3 + 0.4 * Hash.hash(i, 17)) + Hash.hash(i, 18) * 6.0, COLORS[i % COLORS.size]))
        }
        return out
    }

    /** A cube's six faces (each four corners, outward normal) in room axes, turned by its spin. */
    fun cubeFaces(th: Thing, b: Basis): List<Pair<List<Vec3>, Vec3>> {
        val c = cos(th.spin); val s = sin(th.spin)
        val c2 = cos(th.spin * 0.7); val s2 = sin(th.spin * 0.7)
        // local axes: spin about up, then tip about right
        val a1 = add(scale(b.right, c), scale(b.back, s))
        val a3 = add(scale(b.right, -s), scale(b.back, c))
        val ax = a1
        val ay = add(scale(b.down, c2), scale(a3, s2))
        val az = add(scale(b.down, -s2), scale(a3, c2))
        val h = th.size / 2
        fun corner(i: Double, j: Double, k: Double) =
            add(th.centre, add(scale(ax, i * h), add(scale(ay, j * h), scale(az, k * h))))
        val faces = ArrayList<Pair<List<Vec3>, Vec3>>(6)
        for (sign in doubleArrayOf(-1.0, 1.0)) {
            faces.add(listOf(corner(sign, -1.0, -1.0), corner(sign, 1.0, -1.0), corner(sign, 1.0, 1.0), corner(sign, -1.0, 1.0)) to scale(ax, sign))
            faces.add(listOf(corner(-1.0, sign, -1.0), corner(1.0, sign, -1.0), corner(1.0, sign, 1.0), corner(-1.0, sign, 1.0)) to scale(ay, sign))
            faces.add(listOf(corner(-1.0, -1.0, sign), corner(1.0, -1.0, sign), corner(1.0, 1.0, sign), corner(-1.0, 1.0, sign)) to scale(az, sign))
        }
        return faces
    }

    fun dist2(a: Vec3, b: Vec3): Double {
        val x = a.x - b.x; val y = a.y - b.y; val z = a.z - b.z
        return x * x + y * y + z * z
    }

    fun dot(a: Vec3, b: Vec3) = a.x * b.x + a.y * b.y + a.z * b.z
    fun cross(a: Vec3, b: Vec3) = Vec3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)
    fun add(a: Vec3, b: Vec3) = Vec3(a.x + b.x, a.y + b.y, a.z + b.z)
    fun sub(a: Vec3, b: Vec3) = Vec3(a.x - b.x, a.y - b.y, a.z - b.z)
    fun scale(a: Vec3, k: Double) = Vec3(a.x * k, a.y * k, a.z * k)
    fun norm(a: Vec3): Vec3? {
        val n = sqrt(dot(a, a))
        return if (n < 1e-9 || n.isNaN()) null else scale(a, 1.0 / n)
    }
}

/** Draws [Window3D] with Java2D: room surfaces with glowing grids, then the objects back to front. */
class WindowPainter {
    private val path = Path2D.Float()
    private val line = Line2D.Float()
    private val p = DoubleArray(2)
    private val q = DoubleArray(2)
    private var roomFor: Pair<RectD, Vec3>? = null
    private var room: Window3D.Room? = null
    private var surfaces: List<Window3D.Surface> = emptyList()
    private val colors = HashMap<Int, Color>()

    private fun c(argb: Int): Color = colors.getOrPut(argb) { Color(argb, true) }

    /** [px]/[py] map world mm to device pixels, [ppm] is pixels per mm. */
    fun paint(
        g: Graphics2D, width: Int, height: Int, b: RectD, down: Vec3, person: Vec3?, presence: Double, ms: Double,
        px: (Double) -> Float, py: (Double) -> Float, ppm: Double
    ) {
        val key = b to down
        if (roomFor != key) {
            roomFor = key
            room = Window3D.room(b, down)
            surfaces = Window3D.surfaces(room!!)
        }
        val rm = room!!
        val e = Window3D.eye(b, person, presence, ms)
        g.color = c(0xFF05070C.toInt())
        g.fillRect(0, 0, width, height)

        // room: inner surfaces that face the eye, each with its grid
        val glow = BasicStroke(max(2f, (6.0 * ppm).toFloat()), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val core = BasicStroke(max(1f, (1.5 * ppm).toFloat()), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        for (s in surfaces) {
            if (!Window3D.faces(s, e)) continue
            if (polygon(e, s.corners, px, py)) {
                g.color = c(if (s.name == "floor") 0xFF0B1220.toInt() else if (s.name == "back") 0xFF0A0F1E.toInt() else 0xFF0D1426.toInt())
                g.fill(path)
            }
            for ((a, z) in s.lines) {
                if (!Window3D.project(e, a, p) || !Window3D.project(e, z, q)) continue
                // farther lines are dimmer
                val depth = ((-(a.z + z.z) / 2) / rm.depth).coerceIn(0.0, 1.0)
                val fade = (1.0 - 0.6 * depth)
                line.setLine(px(p[0]), py(p[1]), px(q[0]), py(q[1]))
                g.stroke = glow
                g.color = c(argb(0.22 * fade, GRID))
                g.draw(line)
                g.stroke = core
                g.color = c(argb(0.9 * fade, GRID))
                g.draw(line)
            }
        }

        // objects, farthest from the eye first
        val things = Window3D.things(rm, e, ms).sortedByDescending { Window3D.dist2(it.centre, e) }
        for (th in things) {
            if (th.centre.z + th.size >= e.z) continue // at or behind the viewer
            if (th.cube) cube(g, th, rm.basis, e, px, py) else target(g, th, rm.basis, e, px, py)
        }
    }

    private fun cube(g: Graphics2D, th: Window3D.Thing, b: Window3D.Basis, e: Vec3, px: (Double) -> Float, py: (Double) -> Float) {
        val light = Window3D.norm(Window3D.add(Window3D.scale(b.down, -1.0), Window3D.scale(b.back, -0.6)))!!
        for ((corners, n) in Window3D.cubeFaces(th, b)) {
            val f = corners[0]
            if (Window3D.dot(n, Vec3(e.x - f.x, e.y - f.y, e.z - f.z)) <= 0.0) continue // back face
            if (!polygon(e, corners, px, py)) continue
            val lit = 0.35 + 0.65 * max(0.0, Window3D.dot(n, light))
            g.color = c(0xFF000000.toInt() or shade(th.color, lit))
            g.fill(path)
            g.stroke = BasicStroke(1f)
            g.color = c(0x66FFFFFF)
            g.draw(path)
        }
    }

    private fun target(
        g: Graphics2D, th: Window3D.Thing, b: Window3D.Basis, e: Vec3, px: (Double) -> Float, py: (Double) -> Float
    ) {
        // a disc in the room's right/down plane, rings from the outside in
        val rings = 4
        for (k in 0 until rings) {
            val r = th.size * (rings - k) / rings
            val pts = ArrayList<Vec3>(SEGMENTS)
            for (i in 0 until SEGMENTS) {
                val a = 2.0 * PI * i / SEGMENTS
                pts.add(Window3D.add(th.centre, Window3D.add(Window3D.scale(b.right, r * cos(a)), Window3D.scale(b.down, r * sin(a)))))
            }
            if (!polygon(e, pts, px, py)) return
            g.color = c(if (k % 2 == 0) 0xFF000000.toInt() or th.color else 0xFFF4F4F4.toInt())
            g.fill(path)
        }
    }

    /** Projects [pts] into [path]; false if any point is not in front of the eye. */
    private fun polygon(e: Vec3, pts: List<Vec3>, px: (Double) -> Float, py: (Double) -> Float): Boolean {
        path.reset()
        for ((i, v) in pts.withIndex()) {
            if (!Window3D.project(e, v, p)) return false
            if (i == 0) path.moveTo(px(p[0]), py(p[1])) else path.lineTo(px(p[0]), py(p[1]))
        }
        path.closePath()
        return true
    }

    private fun argb(alpha: Double, rgb: Int): Int = ((alpha.coerceIn(0.0, 1.0) * 255).toInt() shl 24) or rgb

    private fun shade(rgb: Int, f: Double): Int {
        val r = (((rgb shr 16) and 0xFF) * f).toInt().coerceIn(0, 255)
        val gr = (((rgb shr 8) and 0xFF) * f).toInt().coerceIn(0, 255)
        val bl = ((rgb and 0xFF) * f).toInt().coerceIn(0, 255)
        return (r shl 16) or (gr shl 8) or bl
    }

    companion object {
        private const val GRID = 0x38E0FF
        private const val SEGMENTS = 32
    }
}
