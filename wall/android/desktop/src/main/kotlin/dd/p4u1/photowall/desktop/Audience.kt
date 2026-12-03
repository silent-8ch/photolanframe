package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.Hash
import dd.p4u1.photowall.core.Vec3
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The simulated audience (`effects.audience`, desktop host only): cartoon faces fill every screen
 * and their eyes follow the person the cameras locate. Pure layout and gaze maths; [AudiencePainter]
 * draws it.
 */
object Audience {
    /** One face: centre and head radius in world mm, and its look. */
    data class Seat(val cx: Double, val cy: Double, val r: Double, val look: Look)

    data class Look(
        val skin: Int, val hair: Int, val hairStyle: Int, val eyes: Int, val glasses: Boolean,
        val backdrop: Int, val shirt: Int, val blinkPhase: Double, val idlePhase: Double
    )

    private val SKINS = intArrayOf(0xF5D0B5, 0xE8B48F, 0xD49A6A, 0xB57A4C, 0x8D5A35, 0x5E3A22, 0xF1C7A0, 0xC68A5E)
    private val HAIRS = intArrayOf(0x1C1410, 0x3B2417, 0x6A4228, 0xA0692E, 0xD9B26A, 0x8E8E8E, 0xB33A1E, 0x0E0E14)
    private val IRISES = intArrayOf(0x3F6FB0, 0x4E7A3A, 0x6B4423, 0x2B1B10, 0x5A7D8C, 0x7A5A2A)
    private val SHIRTS = intArrayOf(0x2E4A7A, 0x7A2E3A, 0x2E6A4A, 0x5A4A7A, 0x7A6A2E, 0x3A3A44, 0x9A4A2A, 0x2A5A6A)
    private val BACKDROPS = intArrayOf(0x12141C, 0x161220, 0x10181A, 0x1A1414)
    const val HAIR_STYLES = 4

    /** Eyes sit this far either side of the head centre and this far above it (× head radius). */
    const val EYE_DX = 0.36
    const val EYE_DY = -0.08
    const val EYE_R = 0.2
    /** The pupil moves at most this far from the eye centre (× eye radius). */
    const val PUPIL_TRAVEL = 0.5
    /** The whole face turns toward the person by up to this much (× head radius). */
    const val HEAD_TRAVEL = 0.1
    const val BLINK_MS = 160.0

    /** The faces on one device: a grid of roughly square cells over its screen rect. */
    fun seats(d: Device): List<Seat> {
        val w = Geometry.effectiveWidth(d)
        val h = Geometry.effectiveHeight(d)
        if (!(w > 0.0 && h > 0.0)) return emptyList()
        val side = min(w, h)
        val cols = max(1, (w / side).roundToInt())
        val rows = max(1, (h / side).roundToInt())
        val cw = w / cols
        val ch = h / rows
        val out = ArrayList<Seat>(cols * rows)
        for (row in 0 until rows) for (col in 0 until cols) {
            val seed = d.order * 64 + row * cols + col
            out.add(Seat(d.x + cw * (col + 0.5), d.y + ch * (row + 0.62), 0.3 * min(cw, ch), look(seed)))
        }
        return out
    }

    fun look(seed: Int): Look {
        fun pick(arr: IntArray, k: Int) = arr[min(arr.size - 1, floor(Hash.hash(seed, k) * arr.size).toInt())]
        return Look(
            skin = pick(SKINS, 1), hair = pick(HAIRS, 2),
            hairStyle = min(HAIR_STYLES - 1, floor(Hash.hash(seed, 3) * HAIR_STYLES).toInt()),
            eyes = pick(IRISES, 4), glasses = Hash.hash(seed, 5) < 0.25,
            backdrop = pick(BACKDROPS, 6), shirt = pick(SHIRTS, 7),
            blinkPhase = Hash.hash(seed, 8), idlePhase = Hash.hash(seed, 9)
        )
    }

    /**
     * Where an eye at world ([ex], [ey], 0) looks at [target]: the pupil's offset as a fraction of
     * [PUPIL_TRAVEL] in x and y (y down), each in −1..1. Proportional to the sine of the angle off
     * straight ahead, so someone far to the side pulls the pupil to the edge.
     */
    fun gaze(ex: Double, ey: Double, target: Vec3, out: DoubleArray) {
        val dx = target.x - ex
        val dy = target.y - ey
        val dz = max(1.0, target.z)
        val n = sqrt(dx * dx + dy * dy + dz * dz)
        out[0] = dx / n
        out[1] = dy / n
    }

    /** A seat's idle gaze (nobody in view) at wall time [ms]: a slow look around, −1..1 per axis. */
    fun idleGaze(look: Look, ms: Double, out: DoubleArray) {
        val t = ms / 1000.0 + look.idlePhase * 100.0
        out[0] = 0.7 * sin(t * 0.37 + look.idlePhase * 6.0) * cos(t * 0.11)
        out[1] = 0.35 * sin(t * 0.23 + look.blinkPhase * 6.0)
    }

    /** How closed the eyelids are at wall time [ms], 0 (open) … 1 (shut): a short blink every ~4–7 s. */
    fun blink(look: Look, ms: Double): Double {
        val period = 4_000.0 + 3_000.0 * look.blinkPhase
        val p = ((ms + look.blinkPhase * period) % period + period) % period
        if (p >= BLINK_MS) return 0.0
        return sin(p / BLINK_MS * PI)
    }
}

/**
 * Draws [Audience] seats with Java2D. [presence] (0…1) blends from the idle look-around to looking at
 * [person]; it is eased by the scene, so faces turn smoothly when someone walks in or out.
 */
class AudiencePainter {
    private val ellipse = Ellipse2D.Float()
    private val arc = Arc2D.Float()
    private val round = RoundRectangle2D.Float()
    private val gazeL = DoubleArray(2)
    private val gazeR = DoubleArray(2)
    private val idle = DoubleArray(2)
    private val colors = HashMap<Int, Color>()

    private fun c(rgb: Int): Color = colors.getOrPut(rgb) { Color(rgb) }

    /** [px]/[py] map world mm to device pixels, [ppm] is pixels per mm. */
    fun paint(
        g: Graphics2D, width: Int, height: Int, seats: List<Audience.Seat>, person: Vec3?, presence: Double, ms: Double,
        px: (Double) -> Float, py: (Double) -> Float, ppm: Double
    ) {
        g.color = c(seats.firstOrNull()?.look?.backdrop ?: 0x12141C)
        g.fillRect(0, 0, width, height)
        for (s in seats) seat(g, s, person, presence, ms, px, py, ppm)
    }

    private fun seat(
        g: Graphics2D, s: Audience.Seat, person: Vec3?, presence: Double, ms: Double,
        px: (Double) -> Float, py: (Double) -> Float, ppm: Double
    ) {
        val look = s.look
        // where each eye looks: blend idle → person
        Audience.idleGaze(look, ms, idle)
        val exL = s.cx - Audience.EYE_DX * s.r
        val exR = s.cx + Audience.EYE_DX * s.r
        val ey = s.cy + Audience.EYE_DY * s.r
        if (person != null && presence > 0.0) {
            Audience.gaze(exL, ey, person, gazeL)
            Audience.gaze(exR, ey, person, gazeR)
        } else {
            gazeL[0] = idle[0]; gazeL[1] = idle[1]; gazeR[0] = idle[0]; gazeR[1] = idle[1]
        }
        val k = if (person != null) presence.coerceIn(0.0, 1.0) else 0.0
        for (i in 0..1) {
            gazeL[i] = idle[i] + (gazeL[i] - idle[i]) * k
            gazeR[i] = idle[i] + (gazeR[i] - idle[i]) * k
        }
        // the head turns a little with the gaze
        val turnX = (gazeL[0] + gazeR[0]) / 2 * Audience.HEAD_TRAVEL * s.r
        val turnY = (gazeL[1] + gazeR[1]) / 2 * Audience.HEAD_TRAVEL * s.r
        val r = (s.r * ppm).toFloat()
        val cx = px(s.cx)
        val cy = py(s.cy)
        val hx = cx + (turnX * ppm).toFloat()
        val hy = cy + (turnY * ppm).toFloat()

        // shoulders
        g.color = c(look.shirt)
        ellipse.setFrame(cx - r * 1.55f, cy + r * 0.85f, r * 3.1f, r * 2.2f)
        g.fill(ellipse)
        // neck
        g.color = c(shade(look.skin, 0.82))
        round.setRoundRect(cx - r * 0.3f, cy + r * 0.55f, r * 0.6f, r * 0.55f, r * 0.2f, r * 0.2f)
        g.fill(round)
        // hair behind the head
        g.color = c(look.hair)
        when (look.hairStyle) {
            1 -> { ellipse.setFrame(hx - r * 1.12f, hy - r * 1.1f, r * 2.24f, r * 2.5f); g.fill(ellipse) } // long
            3 -> { ellipse.setFrame(hx - r * 0.75f, hy - r * 1.55f, r * 1.5f, r * 0.9f); g.fill(ellipse) } // bun
        }
        // head
        g.color = c(look.skin)
        ellipse.setFrame(hx - r, hy - r * 1.08f, r * 2f, r * 2.16f)
        g.fill(ellipse)
        // ears
        ellipse.setFrame(hx - r * 1.1f, hy - r * 0.2f, r * 0.3f, r * 0.42f); g.fill(ellipse)
        ellipse.setFrame(hx + r * 0.8f, hy - r * 0.2f, r * 0.3f, r * 0.42f); g.fill(ellipse)
        // hair on top
        g.color = c(look.hair)
        when (look.hairStyle) {
            2 -> { // short crop
                arc.setArc(hx - r * 1.02, hy - r * 1.12, r * 2.04, r * 1.5, 0.0, 180.0, Arc2D.CHORD); g.fill(arc)
            }
            else -> {
                arc.setArc(hx - r * 1.04, hy - r * 1.16, r * 2.08, r * 1.3, 0.0, 180.0, Arc2D.PIE); g.fill(arc)
                arc.setArc(hx - r * 1.04, hy - r * 0.9, r * 1.1, r * 0.7, 90.0, 120.0, Arc2D.PIE); g.fill(arc)
            }
        }

        // eyes (they move with the head, the pupils move within them)
        val er = (Audience.EYE_R * s.r * ppm).toFloat()
        val lid = Audience.blink(look, ms).toFloat()
        eye(g, hx - (Audience.EYE_DX * s.r * ppm).toFloat(), hy + (Audience.EYE_DY * s.r * ppm).toFloat(), er, gazeL, look, lid)
        eye(g, hx + (Audience.EYE_DX * s.r * ppm).toFloat(), hy + (Audience.EYE_DY * s.r * ppm).toFloat(), er, gazeR, look, lid)

        // brows
        g.color = c(shade(look.hair, 0.9))
        g.stroke = BasicStroke(max(1f, r * 0.07f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val browY = hy + (Audience.EYE_DY * s.r * ppm).toFloat() - er * 1.5f
        val lift = (-(gazeL[1] + gazeR[1]) * 0.5 * er * 0.4).toFloat()
        arc.setArc((hx - r * 0.36f - er * 1.1f).toDouble(), (browY + lift).toDouble(), (er * 2.2f).toDouble(), (er * 1.2f).toDouble(), 30.0, 120.0, Arc2D.OPEN)
        g.draw(arc)
        arc.setArc((hx + r * 0.36f - er * 1.1f).toDouble(), (browY + lift).toDouble(), (er * 2.2f).toDouble(), (er * 1.2f).toDouble(), 30.0, 120.0, Arc2D.OPEN)
        g.draw(arc)

        // glasses
        if (look.glasses) {
            g.color = c(0x222228)
            g.stroke = BasicStroke(max(1f, r * 0.05f))
            for (sx in floatArrayOf(-1f, 1f)) {
                ellipse.setFrame(hx + sx * r * 0.36f - er * 1.45f, hy + (Audience.EYE_DY * s.r * ppm).toFloat() - er * 1.3f, er * 2.9f, er * 2.6f)
                g.draw(ellipse)
            }
        }

        // nose and mouth
        g.color = c(shade(look.skin, 0.8))
        g.stroke = BasicStroke(max(1f, r * 0.05f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        arc.setArc((hx - r * 0.1f).toDouble(), (hy + r * 0.05f).toDouble(), (r * 0.2f).toDouble(), (r * 0.3f).toDouble(), 200.0, 140.0, Arc2D.OPEN)
        g.draw(arc)
        g.color = c(0x8A3A36)
        // smile a little more while someone is there
        val smile = (0.12 + 0.12 * (if (person != null) presence else 0.0)).toFloat()
        arc.setArc((hx - r * 0.3f).toDouble(), (hy + r * 0.38f - r * smile).toDouble(), (r * 0.6f).toDouble(), (r * smile * 2.4f).toDouble(), 200.0, 140.0, Arc2D.OPEN)
        g.draw(arc)
    }

    private fun eye(g: Graphics2D, ex: Float, ey: Float, er: Float, gaze: DoubleArray, look: Audience.Look, lid: Float) {
        g.color = c(0xF7F5F0)
        ellipse.setFrame(ex - er, ey - er * 0.8f, er * 2, er * 1.6f)
        g.fill(ellipse)
        val travel = (Audience.PUPIL_TRAVEL * er).toFloat()
        val ix = ex + (gaze[0] * travel).toFloat()
        val iy = ey + (gaze[1] * travel * 0.8).toFloat()
        val ir = er * 0.55f
        val oldClip = g.clip
        g.clip(ellipse)
        g.color = c(look.eyes)
        ellipse.setFrame(ix - ir, iy - ir, ir * 2, ir * 2); g.fill(ellipse)
        g.color = c(0x0A0A0C)
        ellipse.setFrame(ix - ir * 0.5f, iy - ir * 0.5f, ir, ir); g.fill(ellipse)
        g.color = c(0xFFFFFF)
        ellipse.setFrame(ix - ir * 0.05f, iy - ir * 0.55f, ir * 0.35f, ir * 0.35f); g.fill(ellipse)
        if (lid > 0.01f) {
            g.color = c(shade(look.skin, 0.92))
            g.fillRect((ex - er * 1.1f).toInt(), (ey - er).toInt(), (er * 2.2f).toInt() + 1, (er * 2f * lid).toInt() + 1)
        }
        g.clip = oldClip
        g.color = c(0x3A2A22)
        g.stroke = BasicStroke(max(1f, er * 0.12f))
        ellipse.setFrame(ex - er, ey - er * 0.8f, er * 2, er * 1.6f)
        g.draw(ellipse)
    }

    private fun shade(rgb: Int, f: Double): Int {
        val r = (((rgb shr 16) and 0xFF) * f).toInt().coerceIn(0, 255)
        val gr = (((rgb shr 8) and 0xFF) * f).toInt().coerceIn(0, 255)
        val b = ((rgb and 0xFF) * f).toInt().coerceIn(0, 255)
        return (r shl 16) or (gr shl 8) or b
    }
}
