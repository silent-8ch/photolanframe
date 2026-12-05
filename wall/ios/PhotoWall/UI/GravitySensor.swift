import CoreMotion
import Foundation

/// PROTOCOL.md "Tilt": averages Core Motion's gravity in the interface axes as mounted.
/// Main queue only.
final class GravitySensor {
    private static let interval = 1.0 / 15

    /// The interface as mounted (the orientation `rotation` asks for).
    var interface: WallOrientation = .portrait {
        didSet { if interface != oldValue { average.reset() } }
    }

    private let motion = CMMotionManager()
    private var average = GravityAverage()

    deinit {
        motion.stopDeviceMotionUpdates()
    }

    /// The last ~0.5 s of gravity in m/s²; nil when unavailable.
    var gravity: SenseVector? {
        return average.average(now: ProcessInfo.processInfo.systemUptime)
    }

    func start() {
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        average.reset()
        motion.deviceMotionUpdateInterval = GravitySensor.interval
        motion.startDeviceMotionUpdates(to: .main) { [weak self] data, _ in
            guard let self = self, let data = data else { return }
            let g = data.gravity
            guard let v = GravityMath.interfaceGravity(gx: g.x, gy: g.y, gz: g.z, interface: self.interface) else { return }
            self.average.add(v, at: data.timestamp)
        }
    }

    func stop() {
        if motion.isDeviceMotionActive { motion.stopDeviceMotionUpdates() }
        average.reset()
    }
}
