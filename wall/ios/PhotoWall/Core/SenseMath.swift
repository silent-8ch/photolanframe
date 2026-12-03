import Foundation

/// PROTOCOL.md "Camera sensing": what the camera sees, in the interface axes as mounted.
struct SenseReport: Equatable {
    enum Status: String {
        case ok
        case noPermission
        case noCamera
        case error
        /// `state.cameras` is false: the camera is released.
        case off
    }

    static let maxFaces = 8

    var status: Status
    /// Degrees along +x / +y. Nil unless `status` is ok.
    var hfov: Double?
    var vfov: Double?
    /// Largest first.
    var faces: [SenseFace]
    /// PROTOCOL.md "Gravity (tilt)": m/s² in the interface axes, averaged; nil when unavailable.
    /// Sent with every report, whatever the status.
    var gravity: SenseVector?

    init(status: Status, hfov: Double? = nil, vfov: Double? = nil, faces: [SenseFace] = [], gravity: SenseVector? = nil) {
        self.status = status
        self.hfov = hfov
        self.vfov = vfov
        self.faces = faces
        self.gravity = gravity
    }
}

/// A 3-vector in the interface axes (+x right, +y down the screen, +z out of the screen).
struct SenseVector: Equatable {
    var x: Double
    var y: Double
    var z: Double

    var isFinite: Bool { return x.isFinite && y.isFinite && z.isFinite }
}

struct SenseFace: Equatable {
    /// Box, normalised 0–1 in the interface axes (origin top-left).
    var x: Double
    var y: Double
    var w: Double
    var h: Double
    /// Degrees from the camera axis to the box centre, positive toward +x / +y.
    var ax: Double
    var ay: Double
    /// Angular width in degrees.
    var aw: Double
    var yaw: Double?
    var roll: Double?
}

/// A normalised rectangle, origin top-left, y down.
struct SenseRect: Equatable {
    var x: Double
    var y: Double
    var w: Double
    var h: Double
}

/// How an analysed buffer relates to the interface: the buffer is the picture as it would look
/// upright with the interface in `bufferOrientation` (the capture connection's video
/// orientation), mirrored like a selfie preview when `mirrored`, unmirrored (the camera's own
/// view) otherwise. Vision is assumed to be told `.up` for that buffer.
struct SenseGeometry: Equatable {
    var bufferOrientation: WallOrientation
    var mirrored: Bool
    /// The interface as mounted: the orientation the protocol's `rotation` asks for (not
    /// necessarily the one the OS granted; the content view makes up the difference).
    var interface: WallOrientation

    /// Clockwise degrees (as the viewer sees it) the device is turned beyond `bufferOrientation`.
    var turn: Int {
        return ((interface.rotation - bufferOrientation.rotation) % 360 + 360) % 360
    }

    /// True when the buffer's x axis becomes the interface's y axis.
    var swapsAxes: Bool { return turn % 180 != 0 }
}

enum SenseMath {
    /// Vision bounding box (normalised, origin bottom-left) → top-left-origin rect, clipped to 0–1.
    static func topLeftRect(visionX: Double, visionY: Double, width: Double, height: Double) -> SenseRect? {
        guard visionX.isFinite, visionY.isFinite, width.isFinite, height.isFinite else { return nil }
        let x0 = clamp01(visionX), x1 = clamp01(visionX + width)
        let y0 = clamp01(1 - visionY - height), y1 = clamp01(1 - visionY)
        guard x1 > x0, y1 > y0 else { return nil }
        return SenseRect(x: x0, y: y0, w: x1 - x0, h: y1 - y0)
    }

    /// A point (top-left origin) in the buffer → the interface axes. The selfie mirror view
    /// matches the viewer's view of the screen, so a person stepping to the viewer's right
    /// moves toward +x.
    static func point(_ px: Double, _ py: Double, _ g: SenseGeometry) -> (x: Double, y: Double) {
        let x = g.mirrored ? px : 1 - px
        let y = py
        // The interface's up is the buffer's up turned counter-clockwise by `turn`.
        switch g.turn {
        case 90: return (1 - y, x)
        case 180: return (1 - x, 1 - y)
        case 270: return (y, 1 - x)
        default: return (x, y)
        }
    }

    /// A buffer rect (top-left origin) → the interface axes.
    static func rect(_ r: SenseRect, _ g: SenseGeometry) -> SenseRect {
        let a = point(r.x, r.y, g)
        let b = point(r.x + r.w, r.y + r.h, g)
        let x0 = min(a.x, b.x), y0 = min(a.y, b.y)
        return SenseRect(x: x0, y: y0, w: abs(a.x - b.x), h: abs(a.y - b.y))
    }

    /// Field of view (degrees) along the interface's +x and +y. `sensorHFov` is
    /// `AVCaptureDevice.activeFormat.videoFieldOfView`, the FOV across the sensor's long
    /// (landscape) axis; the buffer's longer side is that axis.
    static func fov(sensorHFov: Double, bufferWidth: Int, bufferHeight: Int, geometry g: SenseGeometry) -> (h: Double, v: Double)? {
        guard sensorHFov.isFinite, sensorHFov > 0, sensorHFov < 180, bufferWidth > 0, bufferHeight > 0 else { return nil }
        let long = Double(max(bufferWidth, bufferHeight)), short = Double(min(bufferWidth, bufferHeight))
        let shortFov = degrees(2 * atan(tan(radians(sensorHFov) / 2) * short / long))
        let widthIsLong = bufferWidth >= bufferHeight
        let bufferX = widthIsLong ? sensorHFov : shortFov
        let bufferY = widthIsLong ? shortFov : sensorHFov
        return g.swapsAxes ? (bufferY, bufferX) : (bufferX, bufferY)
    }

    /// Degrees from the camera axis to the centre of [start, start + size] on a 0–1 axis.
    static func angle(start: Double, size: Double, fov: Double) -> Double {
        return degrees(atan((start + size / 2 - 0.5) * 2 * tan(radians(fov) / 2)))
    }

    /// Angular size in degrees of `size` (0–1) on an axis with the given FOV.
    static func angularSize(_ size: Double, fov: Double) -> Double {
        return degrees(2 * atan(size * tan(radians(fov) / 2)))
    }

    /// Head roll/yaw (degrees, as the detector measured them in the buffer) → interface.
    /// Mirroring flips both; turning the frame shifts roll. Roll is counter-clockwise-positive
    /// as displayed (Vision's convention), normalised to (−180, 180].
    static func headAngles(yaw: Double?, roll: Double?, _ g: SenseGeometry) -> (yaw: Double?, roll: Double?) {
        let sign = g.mirrored ? 1.0 : -1.0
        let y = yaw.flatMap { $0.isFinite ? sign * $0 : nil }
        let r = roll.flatMap { value -> Double? in
            guard value.isFinite else { return nil }
            return normalizeDegrees(sign * value - Double(g.turn))
        }
        return (y, r)
    }

    /// Builds one face in the interface axes from a Vision box in the buffer.
    static func face(visionX: Double, visionY: Double, width: Double, height: Double,
                     yawDegrees: Double?, rollDegrees: Double?,
                     hfov: Double, vfov: Double, geometry g: SenseGeometry) -> SenseFace? {
        guard let buffer = topLeftRect(visionX: visionX, visionY: visionY, width: width, height: height) else { return nil }
        let r = rect(buffer, g)
        let head = headAngles(yaw: yawDegrees, roll: rollDegrees, g)
        return SenseFace(x: r.x, y: r.y, w: r.w, h: r.h,
                         ax: angle(start: r.x, size: r.w, fov: hfov),
                         ay: angle(start: r.y, size: r.h, fov: vfov),
                         aw: angularSize(r.w, fov: hfov),
                         yaw: head.yaw, roll: head.roll)
    }

    /// Largest (by area) first, at most `SenseReport.maxFaces`.
    static func largestFirst(_ faces: [SenseFace]) -> [SenseFace] {
        return Array(faces.enumerated()
            .sorted { a, b in
                let aa = a.element.w * a.element.h, ba = b.element.w * b.element.h
                return aa != ba ? aa > ba : a.offset < b.offset
            }
            .map { $0.element }
            .prefix(SenseReport.maxFaces))
    }

    static func radians(_ d: Double) -> Double { return d * .pi / 180 }
    static func degrees(_ r: Double) -> Double { return r * 180 / .pi }

    static func normalizeDegrees(_ d: Double) -> Double {
        var v = d.truncatingRemainder(dividingBy: 360)
        if v <= -180 { v += 360 }
        if v > 180 { v -= 360 }
        return v
    }

    private static func clamp01(_ v: Double) -> Double {
        return min(1, max(0, v))
    }
}

/// PROTOCOL.md "Gravity (tilt)": Core Motion's gravity → the interface axes as mounted.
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

/// PROTOCOL.md "Camera sensing" rate: at most one `sense` per 200 ms while ok, one every 5 s
/// otherwise. A status change goes out as soon as 200 ms have passed.
struct SenseRate {
    static let okInterval = 0.2
    static let idleInterval = 5.0

    private(set) var lastSentAt: Double?
    private(set) var lastStatus: SenseReport.Status?

    func shouldSend(status: SenseReport.Status, now: Double) -> Bool {
        guard let last = lastSentAt else { return true }
        let elapsed = now - last
        // Turning the cameras off is reported right away.
        if status == .off && status != lastStatus { return true }
        if status != lastStatus || status == .ok { return elapsed >= SenseRate.okInterval }
        return elapsed >= SenseRate.idleInterval
    }

    mutating func didSend(status: SenseReport.Status, now: Double) {
        lastSentAt = now
        lastStatus = status
    }

    mutating func reset() {
        lastSentAt = nil
        lastStatus = nil
    }
}

/// PROTOCOL.md "Turning the cameras on and off".
enum CameraSwitch {
    /// The camera runs only while the app is active and the latest `state` received from the host
    /// has `cameras` true; nil (no state heard yet) keeps it off.
    static func shouldRun(active: Bool, cameras: Bool?) -> Bool {
        return active && cameras == true
    }
}
