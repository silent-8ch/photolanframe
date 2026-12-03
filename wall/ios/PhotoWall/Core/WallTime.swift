import Foundation

/// PROTOCOL.md "Deterministic hash": unsigned 32-bit, wrapping.
enum WallHash {
    static func hash(_ i: UInt32, _ k: UInt32) -> Double {
        var u = i &* 374761393 &+ k &* 668265263
        u = (u ^ (u >> 13)) &* 1274126177
        u = u ^ (u >> 16)
        return Double(u) / 4294967296.0
    }
}

/// PROTOCOL.md "Wall time (clock sync)": estimates `hostClock - localWallClock` from pongs.
struct ClockSync {
    struct Sample: Equatable {
        var rtt: Double
        var offset: Double
    }

    static let capacity = 8

    private(set) var samples: [Sample] = []
    private var staleSession = false

    /// The offset of the sample with the smallest round trip; 0 before any sample exists.
    var offset: Double {
        var best: Sample?
        // Equal rtt: the most recent sample wins.
        for s in samples where best == nil || s.rtt <= best!.rtt {
            best = s
        }
        return best?.offset ?? 0
    }

    /// Round trip of the sample the offset comes from, ms; nil before any sample.
    var rtt: Double? {
        var best: Sample?
        for s in samples where best == nil || s.rtt <= best!.rtt {
            best = s
        }
        return best?.rtt
    }

    /// Wall time W in ms.
    func wallTime(localWallMs: Double) -> Double {
        return localWallMs + offset
    }

    mutating func reset() {
        samples.removeAll()
        staleSession = false
    }

    /// A new connection: keep using the last offset until the first new sample arrives, then
    /// forget everything measured on the old connection.
    mutating func beginSession() {
        staleSession = !samples.isEmpty
    }

    /// Feed one pong. `t` is the echoed ping time (our monotonic clock, ms), `host` the host's
    /// wall clock (ms since the Unix epoch), `nowMonotonicMs` / `localWallMs` our clocks at receipt.
    /// A pong without `host` (old host) means offset 0. A pong without a usable `t` is skipped.
    mutating func addPong(t: Double?, host: Double?, nowMonotonicMs: Double, localWallMs: Double) {
        guard let host = host, host.isFinite else {
            reset()
            return
        }
        guard let t = t, t.isFinite, nowMonotonicMs.isFinite, localWallMs.isFinite else { return }
        let rtt = nowMonotonicMs - t
        guard rtt >= 0, rtt < 60_000 else { return }
        let offset = host + rtt / 2 - localWallMs
        guard offset.isFinite else { return }
        if staleSession {
            samples.removeAll()
            staleSession = false
        }
        samples.append(Sample(rtt: rtt, offset: offset))
        if samples.count > ClockSync.capacity {
            samples.removeFirst(samples.count - ClockSync.capacity)
        }
    }
}

/// PROTOCOL.md "Idle animation": six soft blobs drifting over the world bounds.
enum IdleAnimation {
    static let blobCount = 6
    static let centreAlpha = 0.55

    struct Blob: Equatable {
        /// World millimetres.
        var cx: Double
        var cy: Double
        var radius: Double
        /// 0xRRGGBB
        var colour: UInt32
    }

    /// A circle in device surface pixels.
    struct Circle: Equatable {
        var cx: Double
        var cy: Double
        var radius: Double
    }

    static func colour(_ i: Int) -> UInt32 {
        return Palette.colours[i]
    }

    /// Blob `i` (0...5) at wall time `wallTimeMs` over world bounds `b`.
    static func blob(_ i: Int, bounds b: MMRect, wallTimeMs: Double) -> Blob {
        let n = UInt32(i)
        let t = wallTimeMs / 1000
        let p1 = 40 + 50 * WallHash.hash(n, 2)
        let p2 = 40 + 50 * WallHash.hash(n, 3)
        let cx = b.centerX + 0.5 * b.w * sin(2 * Double.pi * (t / p1 + WallHash.hash(n, 0)))
        let cy = b.centerY + 0.5 * b.h * sin(2 * Double.pi * (t / p2 + WallHash.hash(n, 1)))
        return Blob(cx: cx, cy: cy, radius: 0.45 * max(b.w, b.h), colour: colour(i))
    }

    static func blobs(bounds: MMRect, wallTimeMs: Double) -> [Blob] {
        return (0..<blobCount).map { blob($0, bounds: bounds, wallTimeMs: wallTimeMs) }
    }

    /// World -> device pixels, with the same origin and `ppm` as the picture.
    static func circle(for blob: Blob, deviceX: Double, deviceY: Double, ppm: Double) -> Circle {
        return Circle(cx: (blob.cx - deviceX) * ppm, cy: (blob.cy - deviceY) * ppm, radius: blob.radius * ppm)
    }

    /// Where this device sits in the world for the animation.
    struct Placement: Equatable {
        var bounds: MMRect
        var deviceX: Double
        var deviceY: Double
        /// device pixels per mm
        var ppm: Double
    }

    /// From the state when this device is in it; otherwise the device's own screen rect at 0,0.
    static func placement(deviceId: String, devices: [WallDevice],
                          ownWidthPx: Double, ownWidthMm: Double, ownHeightMm: Double) -> Placement? {
        if let d = devices.first(where: { $0.id == deviceId }), let b = Geometry.worldBounds(devices) {
            let w = d.widthMm * d.scale
            if w.isFinite, w > 0, d.widthPx.isFinite, d.widthPx > 0, b.w > 0, b.h > 0, d.x.isFinite, d.y.isFinite {
                return Placement(bounds: b, deviceX: d.x, deviceY: d.y, ppm: d.widthPx / w)
            }
        }
        guard ownWidthPx.isFinite, ownWidthMm.isFinite, ownHeightMm.isFinite,
              ownWidthPx > 0, ownWidthMm > 0, ownHeightMm > 0 else { return nil }
        return Placement(bounds: MMRect(x: 0, y: 0, w: ownWidthMm, h: ownHeightMm),
                         deviceX: 0, deviceY: 0, ppm: ownWidthPx / ownWidthMm)
    }
}
