import Foundation

/// Reconnect delays: 1, 2, 4, 8, 10, 10, ... seconds.
struct ReconnectBackoff: Equatable {
    static let delays: [TimeInterval] = [1, 2, 4, 8]
    static let maxDelay: TimeInterval = 10

    private(set) var attempt = 0

    mutating func next() -> TimeInterval {
        let delay = attempt < ReconnectBackoff.delays.count ? ReconnectBackoff.delays[attempt] : ReconnectBackoff.maxDelay
        if attempt < Int.max { attempt += 1 }
        return delay
    }

    mutating func reset() {
        attempt = 0
    }
}

/// Allows at most one event per `minInterval` seconds.
struct Throttle {
    let minInterval: TimeInterval
    private var last: TimeInterval?

    init(minInterval: TimeInterval) {
        self.minInterval = minInterval
    }

    mutating func shouldFire(now: TimeInterval) -> Bool {
        if let last = last, now - last < minInterval, now >= last {
            return false
        }
        last = now
        return true
    }
}

/// Frame-side liveness rules: ping every 5 s, give up after 15 s of silence.
struct Liveness {
    static let pingInterval: TimeInterval = 5
    static let timeout: TimeInterval = 15

    private(set) var lastReceived: TimeInterval
    private(set) var lastPing: TimeInterval

    init(now: TimeInterval) {
        lastReceived = now
        lastPing = now
    }

    mutating func received(now: TimeInterval) {
        lastReceived = now
    }

    func isTimedOut(now: TimeInterval) -> Bool {
        return now - lastReceived >= Liveness.timeout
    }

    /// True when a ping is due; records it as sent.
    mutating func shouldPing(now: TimeInterval) -> Bool {
        guard now - lastPing >= Liveness.pingInterval else { return false }
        lastPing = now
        return true
    }
}

enum Stepping {
    /// Moves `value` by `steps` multiples of `step`, snapping to the step grid and clamping.
    static func step(_ value: Double, by steps: Int, step: Double, range: ClosedRange<Double>) -> Double {
        guard value.isFinite, step > 0 else { return range.lowerBound }
        let snapped = ((value / step).rounded() + Double(steps)) * step
        let tidy = (snapped * 1_000_000).rounded() / 1_000_000
        return Limits.clamp(tidy, to: range)
    }
}
