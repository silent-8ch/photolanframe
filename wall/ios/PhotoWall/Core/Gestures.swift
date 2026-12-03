import Foundation

/// The photo-mode gesture table as a pure state machine. Positions are world millimetres,
/// times are seconds on any monotonic clock. Feed it touches; act on what it returns.
struct PhotoGestures {
    enum Action: Equatable {
        /// Long-press ≥ 800 ms, moved < 3 mm.
        case longPress
        /// Tap (< 300 ms, moved < 3 mm).
        case tap(x: Double, y: Double)
        case doubleTap
        /// Two fingers moved: centroid from -> to, finger spread changed by `scale`.
        case pinch(fromX: Double, fromY: Double, toX: Double, toY: Double, scale: Double)
        /// Two-finger gesture finished.
        case pinchEnd
        /// One-finger horizontal swipe: left -> 1, right -> -1.
        case swipe(dir: Int)
        case ballMove(x: Double, y: Double)
        case ballThrow(x: Double, y: Double, vx: Double, vy: Double)
    }

    static let longPressTime = 0.8
    static let tapTime = 0.3
    static let slop = 3.0
    static let swipeDistance = 15.0
    static let swipeTime = 0.6
    static let doubleTapTime = 0.4
    static let doubleTapDistance = 10.0
    static let ballInterval = 1.0 / 15.0
    static let velocityWindow = 0.1

    private struct Finger {
        var id: Int
        var x: Double
        var y: Double
    }

    private enum Mode {
        case idle
        case single(start: Finger, startTime: Double, last: Finger, maxMove: Double)
        case ball(id: Int, samples: [(t: Double, x: Double, y: Double)], lastSent: Double)
        case pinch(a: Finger, b: Finger)
        /// Gesture already decided; wait for every finger to lift.
        case spent
    }

    private var mode = Mode.idle
    private var down = Set<Int>()
    private var lastTap: (t: Double, x: Double, y: Double)?

    /// When `tick` should be called to detect a long-press, if one is pending.
    var longPressDeadline: Double? {
        if case .single(_, let startTime, _, let maxMove) = mode, maxMove < PhotoGestures.slop {
            return startTime + PhotoGestures.longPressTime
        }
        return nil
    }

    /// True while a two-finger gesture is in progress.
    var isPinching: Bool {
        if case .pinch = mode { return true }
        return false
    }

    var isDraggingBall: Bool {
        if case .ball = mode { return true }
        return false
    }

    /// `ball` is the ball's current centre if the ball is on.
    mutating func began(id: Int, x: Double, y: Double, t: Double, ball: (x: Double, y: Double)?) -> [Action] {
        guard x.isFinite, y.isFinite, t.isFinite else { return [] }
        down.insert(id)
        switch mode {
        case .idle:
            if let ball = ball, hypot(x - ball.x, y - ball.y) <= BallMath.grabDistance {
                mode = .ball(id: id, samples: [(t, x, y)], lastSent: t)
                return [.ballMove(x: x, y: y)]
            }
            let f = Finger(id: id, x: x, y: y)
            mode = .single(start: f, startTime: t, last: f, maxMove: 0)
            return []
        case .single(_, _, let last, _):
            mode = .pinch(a: last, b: Finger(id: id, x: x, y: y))
            return []
        case .ball, .pinch, .spent:
            return []
        }
    }

    mutating func moved(id: Int, x: Double, y: Double, t: Double) -> [Action] {
        guard x.isFinite, y.isFinite, t.isFinite else { return [] }
        switch mode {
        case .single(let start, let startTime, _, let maxMove) where start.id == id:
            let dx = x - start.x, dy = y - start.y
            let moved = max(maxMove, hypot(dx, dy))
            if abs(dx) >= PhotoGestures.swipeDistance, t - startTime <= PhotoGestures.swipeTime, abs(dx) > 2 * abs(dy) {
                mode = .spent
                return [.swipe(dir: dx < 0 ? 1 : -1)]
            }
            mode = .single(start: start, startTime: startTime, last: Finger(id: id, x: x, y: y), maxMove: moved)
            return []
        case .ball(let ballId, var samples, var lastSent) where ballId == id:
            samples.append((t, x, y))
            samples.removeAll { $0.t < t - 0.5 }
            var actions: [Action] = []
            if t - lastSent >= PhotoGestures.ballInterval || t < lastSent {
                lastSent = t
                actions.append(.ballMove(x: x, y: y))
            }
            mode = .ball(id: ballId, samples: samples, lastSent: lastSent)
            return actions
        case .pinch(var a, var b) where a.id == id || b.id == id:
            let oldCX = (a.x + b.x) / 2, oldCY = (a.y + b.y) / 2
            let oldSpread = hypot(a.x - b.x, a.y - b.y)
            if a.id == id { a.x = x; a.y = y } else { b.x = x; b.y = y }
            let spread = hypot(a.x - b.x, a.y - b.y)
            mode = .pinch(a: a, b: b)
            // Fingers almost on top of each other give a meaningless ratio.
            let scale = oldSpread > 1 && spread > 1 ? spread / oldSpread : 1
            return [.pinch(fromX: oldCX, fromY: oldCY, toX: (a.x + b.x) / 2, toY: (a.y + b.y) / 2, scale: scale)]
        default:
            return []
        }
    }

    mutating func ended(id: Int, x: Double, y: Double, t: Double) -> [Action] {
        down.remove(id)
        var actions: [Action] = []
        switch mode {
        case .single(let start, let startTime, _, let maxMove) where start.id == id:
            let total = x.isFinite && y.isFinite ? max(maxMove, hypot(x - start.x, y - start.y)) : maxMove
            if t - startTime < PhotoGestures.tapTime, total < PhotoGestures.slop {
                if let prev = lastTap, t - prev.t <= PhotoGestures.doubleTapTime, t >= prev.t,
                   hypot(start.x - prev.x, start.y - prev.y) <= PhotoGestures.doubleTapDistance {
                    lastTap = nil
                    actions.append(.doubleTap)
                } else {
                    lastTap = (t, start.x, start.y)
                    actions.append(.tap(x: start.x, y: start.y))
                }
            } else if x.isFinite, y.isFinite {
                let dx = x - start.x, dy = y - start.y
                if abs(dx) >= PhotoGestures.swipeDistance, t - startTime <= PhotoGestures.swipeTime, abs(dx) > 2 * abs(dy) {
                    actions.append(.swipe(dir: dx < 0 ? 1 : -1))
                }
            }
            mode = .idle
        case .ball(let ballId, var samples, _) where ballId == id:
            if x.isFinite, y.isFinite, t.isFinite { samples.append((t, x, y)) }
            let last = samples[samples.count - 1]
            // Velocity over the last 100 ms: from the oldest sample inside that window.
            let first = samples.first { $0.t >= last.t - PhotoGestures.velocityWindow } ?? last
            let dt = last.t - first.t
            let vx = dt > 0.001 ? (last.x - first.x) / dt : 0
            let vy = dt > 0.001 ? (last.y - first.y) / dt : 0
            actions.append(.ballThrow(x: last.x, y: last.y, vx: vx, vy: vy))
            mode = .idle
        case .pinch(let a, let b) where a.id == id || b.id == id:
            actions.append(.pinchEnd)
            mode = .spent
        default:
            break
        }
        if down.isEmpty { settle() }
        return actions
    }

    /// The system cancelled the touches: drop everything without acting (a held ball is released at rest).
    mutating func cancelled(t: Double) -> [Action] {
        var actions: [Action] = []
        switch mode {
        case .pinch:
            actions.append(.pinchEnd)
        case .ball(_, let samples, _):
            if let last = samples.last { actions.append(.ballThrow(x: last.x, y: last.y, vx: 0, vy: 0)) }
        default:
            break
        }
        down.removeAll()
        mode = .idle
        return actions
    }

    /// Call at (or after) `longPressDeadline`.
    mutating func tick(t: Double) -> [Action] {
        if case .single(_, let startTime, _, let maxMove) = mode,
           maxMove < PhotoGestures.slop, t - startTime >= PhotoGestures.longPressTime {
            mode = .spent
            return [.longPress]
        }
        return []
    }

    private mutating func settle() {
        switch mode {
        case .spent, .pinch:
            mode = .idle
        default:
            break
        }
    }
}
