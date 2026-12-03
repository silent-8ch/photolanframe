package dd.p4u1.photowall.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Photo-mode gesture classifier ("Gestures in photo mode" of PROTOCOL.md) as a pure state machine.
 * All positions are world millimetres, all times a monotonic clock in ms.
 *
 * [ballProbe] returns the ball's current world position as [x, y], or null when the ball is off.
 */
class GestureMachine(private val ballProbe: (nowMs: Long) -> DoubleArray?) {

    sealed class Action {
        /** Long-press: `setMode arrange`. */
        object Arrange : Action()
        /** Tap: `ripple` at this point. */
        data class Ripple(val x: Double, val y: Double) : Action()
        /** Double tap: `setView` 1 / 0.5 / 0.5. */
        object ResetView : Action()
        /** Horizontal swipe: `nav`. */
        data class Nav(val dir: Int) : Action()
        /** Two fingers went down; the centroid is the pinch anchor. */
        data class PinchBegin(val cx: Double, val cy: Double) : Action()
        /** Pinch update. [send] is the ≤ 15/s throttle for `setView`; [final] is the release (always sent). */
        data class Pinch(val cx: Double, val cy: Double, val scale: Double, val send: Boolean, val final: Boolean) : Action()
        /** The ball follows the finger. [send] is the ≤ 15/s throttle for `ballMove`. */
        data class BallMove(val x: Double, val y: Double, val send: Boolean) : Action()
        /** Ball released: `ballThrow` with the finger's velocity over the last 100 ms (mm/s). */
        data class BallThrow(val x: Double, val y: Double, val vx: Double, val vy: Double) : Action()
    }

    private enum class Mode { IDLE, ONE, BALL, PINCH, DEAD }

    private var mode = Mode.IDLE
    private var pointers = 0
    private var id1 = -1
    private var id2 = -1
    private var x1 = 0.0
    private var y1 = 0.0
    private var x2 = 0.0
    private var y2 = 0.0
    private var downX = 0.0
    private var downY = 0.0
    private var downT = 0L
    private var moved = 0.0
    private var ballDragging = false
    private var lastSent = Long.MIN_VALUE / 2
    private var startDist = 1.0
    private var lastScale = 1.0
    private var hasTap = false
    private var tapX = 0.0
    private var tapY = 0.0
    private var tapT = 0L

    // recent finger samples for the throw velocity
    private val sx = DoubleArray(SAMPLES)
    private val sy = DoubleArray(SAMPLES)
    private val st = LongArray(SAMPLES)
    private var sCount = 0
    private var sHead = 0

    /** When [timer] should be called (monotonic ms), or null if no long-press is pending. */
    var longPressAt: Long? = null
        private set

    val isPinching: Boolean get() = mode == Mode.PINCH
    val isDraggingBall: Boolean get() = mode == Mode.BALL && ballDragging

    fun down(id: Int, x: Double, y: Double, t: Long): List<Action> {
        pointers++
        when (mode) {
            Mode.IDLE -> {
                if (pointers != 1) return NONE
                id1 = id; x1 = x; y1 = y
                downX = x; downY = y; downT = t
                moved = 0.0
                ballDragging = false
                sCount = 0; sHead = 0
                addSample(x, y, t)
                val ball = ballProbe(t)
                mode = if (ball != null && dist(x, y, ball[0], ball[1]) <= BALL_GRAB_MM) Mode.BALL else Mode.ONE
                longPressAt = t + LONG_PRESS_MS
            }
            Mode.ONE, Mode.BALL -> {
                val out = ArrayList<Action>(2)
                if (mode == Mode.BALL && ballDragging) out.add(Action.BallThrow(x1, y1, 0.0, 0.0))
                id2 = id; x2 = x; y2 = y
                mode = Mode.PINCH
                longPressAt = null
                startDist = max(1.0, dist(x1, y1, x2, y2))
                lastScale = 1.0
                lastSent = Long.MIN_VALUE / 2
                out.add(Action.PinchBegin((x1 + x2) / 2, (y1 + y2) / 2))
                return out
            }
            else -> {}
        }
        return NONE
    }

    fun move(id: Int, x: Double, y: Double, t: Long): List<Action> {
        when (mode) {
            Mode.ONE -> {
                if (id != id1) return NONE
                x1 = x; y1 = y
                moved = max(moved, dist(x, y, downX, downY))
                if (moved >= MOVE_MM) longPressAt = null
                val dx = x - downX
                val dy = y - downY
                if (t - downT <= SWIPE_MS && abs(dx) >= SWIPE_MM && abs(dx) > 2 * abs(dy)) {
                    mode = Mode.DEAD
                    longPressAt = null
                    return listOf(Action.Nav(if (dx < 0) 1 else -1))
                }
            }
            Mode.BALL -> {
                if (id != id1) return NONE
                x1 = x; y1 = y
                addSample(x, y, t)
                moved = max(moved, dist(x, y, downX, downY))
                if (!ballDragging && moved >= MOVE_MM) {
                    ballDragging = true
                    longPressAt = null
                    lastSent = Long.MIN_VALUE / 2
                }
                if (ballDragging) {
                    val send = t - lastSent >= SEND_GAP_MS
                    if (send) lastSent = t
                    return listOf(Action.BallMove(x, y, send))
                }
            }
            Mode.PINCH -> {
                if (id == id1) {
                    x1 = x; y1 = y
                } else if (id == id2) {
                    x2 = x; y2 = y
                } else {
                    return NONE
                }
                lastScale = dist(x1, y1, x2, y2) / startDist
                val send = t - lastSent >= SEND_GAP_MS
                if (send) lastSent = t
                return listOf(Action.Pinch((x1 + x2) / 2, (y1 + y2) / 2, lastScale, send, false))
            }
            else -> {}
        }
        return NONE
    }

    fun up(id: Int, x: Double, y: Double, t: Long): List<Action> {
        if (pointers > 0) pointers--
        var out: List<Action> = NONE
        when (mode) {
            Mode.ONE -> if (id == id1) {
                moved = max(moved, dist(x, y, downX, downY))
                if (moved < MOVE_MM && t - downT < TAP_MS) {
                    if (hasTap && downT - tapT <= DOUBLE_TAP_MS && dist(downX, downY, tapX, tapY) <= DOUBLE_TAP_MM) {
                        hasTap = false
                        out = listOf(Action.ResetView)
                    } else {
                        hasTap = true; tapX = downX; tapY = downY; tapT = t
                        out = listOf(Action.Ripple(downX, downY))
                    }
                }
                mode = Mode.DEAD
            }
            Mode.BALL -> if (id == id1) {
                if (ballDragging) {
                    addSample(x, y, t)
                    out = listOf(throwAction(x, y, t))
                }
                mode = Mode.DEAD
            }
            Mode.PINCH -> if (id == id1 || id == id2) {
                out = listOf(Action.Pinch((x1 + x2) / 2, (y1 + y2) / 2, lastScale, true, true))
                mode = Mode.DEAD
            }
            else -> {}
        }
        longPressAt = if (mode == Mode.DEAD) null else longPressAt
        if (pointers == 0) {
            mode = Mode.IDLE
            ballDragging = false
        }
        return out
    }

    /** The gesture was taken away (ACTION_CANCEL): release whatever is held. */
    fun cancel(): List<Action> {
        val out: List<Action> = when {
            mode == Mode.BALL && ballDragging -> listOf(Action.BallThrow(x1, y1, 0.0, 0.0))
            mode == Mode.PINCH -> listOf(Action.Pinch((x1 + x2) / 2, (y1 + y2) / 2, lastScale, true, true))
            else -> NONE
        }
        mode = Mode.IDLE
        pointers = 0
        ballDragging = false
        longPressAt = null
        return out
    }

    /** Call at (or after) [longPressAt]. */
    fun timer(t: Long): List<Action> {
        val at = longPressAt ?: return NONE
        if (t < at) return NONE
        longPressAt = null
        if ((mode == Mode.ONE || mode == Mode.BALL) && moved < MOVE_MM && !ballDragging) {
            mode = Mode.DEAD
            return listOf(Action.Arrange)
        }
        return NONE
    }

    private fun addSample(x: Double, y: Double, t: Long) {
        val i = (sHead + sCount) % SAMPLES
        sx[i] = x; sy[i] = y; st[i] = t
        if (sCount < SAMPLES) sCount++ else sHead = (sHead + 1) % SAMPLES
    }

    /** Velocity from the oldest sample inside the last 100 ms to the release point. */
    private fun throwAction(x: Double, y: Double, t: Long): Action {
        var vx = 0.0
        var vy = 0.0
        for (n in 0 until sCount) {
            val i = (sHead + n) % SAMPLES
            val dt = t - st[i]
            if (dt <= VELOCITY_MS) {
                if (dt >= MIN_VELOCITY_DT_MS) {
                    vx = (x - sx[i]) * 1000.0 / dt
                    vy = (y - sy[i]) * 1000.0 / dt
                }
                break
            }
        }
        return Action.BallThrow(x, y, vx, vy)
    }

    private fun dist(ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = ax - bx
        val dy = ay - by
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        const val LONG_PRESS_MS = 800L
        const val TAP_MS = 300L
        const val MOVE_MM = 3.0
        const val DOUBLE_TAP_MS = 350L
        const val DOUBLE_TAP_MM = 10.0
        const val SWIPE_MM = 15.0
        const val SWIPE_MS = 600L
        /** 15 per second. */
        const val SEND_GAP_MS = 67L
        const val VELOCITY_MS = 100L
        const val MIN_VELOCITY_DT_MS = 8L
        val BALL_GRAB_MM = max(12.0, 2 * BallPhysics.RADIUS_MM)
        private const val SAMPLES = 32
        private val NONE: List<Action> = emptyList()
    }
}
