import Foundation

/// A 3-vector in the interface axes (+x right, +y down the screen, +z out of the screen).
struct SenseVector: Equatable {
    var x: Double
    var y: Double
    var z: Double

    var isFinite: Bool { return x.isFinite && y.isFinite && z.isFinite }
}

/// PROTOCOL.md "Tilt": Core Motion's gravity → the interface axes as mounted.
enum GravityMath {
    static let standardGravity = 9.81

    /// `CMDeviceMotion.gravity` (in g; +x right, +y toward the top, +z out of the screen, in the
    /// device's natural portrait axes; pointing down) → m/s² in the interface axes for
    /// `interface` (the device turned clockwise by `interface.rotation` from upright portrait).
    static func interfaceGravity(gx: Double, gy: Double, gz: Double, interface: WallOrientation) -> SenseVector? {
        guard gx.isFinite, gy.isFinite, gz.isFinite else { return nil }
        // Portrait axes with +y down the screen.
        let x = gx * standardGravity, y = -gy * standardGravity, z = gz * standardGravity
        // The device's axes are the interface's turned clockwise by `rotation`.
        switch interface {
        case .portrait: return SenseVector(x: x, y: y, z: z)
        case .landscapeLeft: return SenseVector(x: -y, y: x, z: z)
        case .portraitUpsideDown: return SenseVector(x: -x, y: -y, z: z)
        case .landscapeRight: return SenseVector(x: y, y: -x, z: z)
        }
    }
}

/// Mean of the samples from the last `window` seconds; nil when there are none.
struct GravityAverage {
    static let defaultWindow = 0.5

    let window: Double
    private var samples: [(time: Double, v: SenseVector)] = []

    init(window: Double = GravityAverage.defaultWindow) {
        self.window = window
    }

    mutating func add(_ v: SenseVector, at time: Double) {
        guard v.isFinite, time.isFinite else { return }
        samples.append((time, v))
        prune(now: time)
    }

    mutating func reset() {
        samples.removeAll()
    }

    mutating func average(now: Double) -> SenseVector? {
        prune(now: now)
        guard !samples.isEmpty else { return nil }
        var sx = 0.0, sy = 0.0, sz = 0.0
        for s in samples { sx += s.v.x; sy += s.v.y; sz += s.v.z }
        let n = Double(samples.count)
        return SenseVector(x: sx / n, y: sy / n, z: sz / n)
    }

    private mutating func prune(now: Double) {
        samples.removeAll { now - $0.time > window || $0.time > now }
    }
}
