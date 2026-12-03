import XCTest
@testable import PhotoWall

final class SenseTests: XCTestCase {
    private let acc = 1e-9

    private func geo(_ buffer: WallOrientation, _ interface: WallOrientation, mirrored: Bool = true) -> SenseGeometry {
        return SenseGeometry(bufferOrientation: buffer, mirrored: mirrored, interface: interface)
    }

    private func assertPoint(_ p: (x: Double, y: Double), _ x: Double, _ y: Double, file: StaticString = #file, line: UInt = #line) {
        XCTAssertEqual(p.x, x, accuracy: acc, file: file, line: line)
        XCTAssertEqual(p.y, y, accuracy: acc, file: file, line: line)
    }

    private func assertRect(_ r: SenseRect, _ x: Double, _ y: Double, _ w: Double, _ h: Double, file: StaticString = #file, line: UInt = #line) {
        XCTAssertEqual(r.x, x, accuracy: acc, file: file, line: line)
        XCTAssertEqual(r.y, y, accuracy: acc, file: file, line: line)
        XCTAssertEqual(r.w, w, accuracy: acc, file: file, line: line)
        XCTAssertEqual(r.h, h, accuracy: acc, file: file, line: line)
    }

    // MARK: Vision box

    func testVisionBoxIsFlippedToTopLeftOrigin() {
        let r = SenseMath.topLeftRect(visionX: 0.1, visionY: 0.2, width: 0.3, height: 0.4)
        XCTAssertNotNil(r)
        assertRect(r!, 0.1, 0.4, 0.3, 0.4)
    }

    func testVisionBoxIsClippedAndRejected() {
        let r = SenseMath.topLeftRect(visionX: -0.1, visionY: 0.9, width: 0.3, height: 0.2)
        XCTAssertNotNil(r)
        assertRect(r!, 0, 0, 0.2, 0.1)
        XCTAssertNil(SenseMath.topLeftRect(visionX: 1.2, visionY: 0.2, width: 0.1, height: 0.1))
        XCTAssertNil(SenseMath.topLeftRect(visionX: .nan, visionY: 0.2, width: 0.1, height: 0.1))
        XCTAssertNil(SenseMath.topLeftRect(visionX: 0.2, visionY: 0.2, width: 0, height: 0.1))
    }

    // MARK: Axes

    func testTurn() {
        XCTAssertEqual(geo(.portrait, .portrait).turn, 0)
        XCTAssertEqual(geo(.portrait, .landscapeLeft).turn, 90)
        XCTAssertEqual(geo(.landscapeRight, .portrait).turn, 90)
        XCTAssertEqual(geo(.landscapeLeft, .portrait).turn, 270)
        XCTAssertEqual(geo(.portrait, .portraitUpsideDown).turn, 180)
    }

    /// The app sets the connection to the interface orientation, mirrored: no change at all.
    func testMirroredBufferInEachInterfaceOrientationIsIdentity() {
        for o in WallOrientation.allCases {
            let g = geo(o, o)
            assertPoint(SenseMath.point(0.2, 0.7, g), 0.2, 0.7)
            assertRect(SenseMath.rect(SenseRect(x: 0.1, y: 0.2, w: 0.3, h: 0.4), g), 0.1, 0.2, 0.3, 0.4)
        }
    }

    func testUnmirroredBufferIsFlippedHorizontally() {
        for o in WallOrientation.allCases {
            let g = geo(o, o, mirrored: false)
            assertPoint(SenseMath.point(0.2, 0.7, g), 0.8, 0.7)
            assertRect(SenseMath.rect(SenseRect(x: 0.1, y: 0.2, w: 0.3, h: 0.4), g), 0.6, 0.2, 0.3, 0.4)
        }
    }

    /// Buffer upright for portrait, mounted in each orientation: buffer top-left lands where
    /// the device's natural top-left corner is in the mounted interface.
    func testPortraitBufferInEachInterfaceOrientation() {
        // Natural top-left corner of the device, as seen in the mounted interface:
        assertPoint(SenseMath.point(0, 0, geo(.portrait, .portrait)), 0, 0)
        assertPoint(SenseMath.point(0, 0, geo(.portrait, .landscapeLeft)), 1, 0)        // top edge → right
        assertPoint(SenseMath.point(0, 0, geo(.portrait, .portraitUpsideDown)), 1, 1)
        assertPoint(SenseMath.point(0, 0, geo(.portrait, .landscapeRight)), 0, 1)       // top edge → left
        // Buffer top-right corner.
        assertPoint(SenseMath.point(1, 0, geo(.portrait, .landscapeLeft)), 1, 1)
        assertPoint(SenseMath.point(1, 0, geo(.portrait, .landscapeRight)), 0, 0)
    }

    func testRotatedRectSwapsSize() {
        let r = SenseMath.rect(SenseRect(x: 0.1, y: 0.2, w: 0.3, h: 0.4), geo(.portrait, .landscapeLeft))
        // (x, y) → (1 − y, x)
        assertRect(r, 0.4, 0.1, 0.4, 0.3)
        let r2 = SenseMath.rect(SenseRect(x: 0.1, y: 0.2, w: 0.3, h: 0.4), geo(.portrait, .landscapeRight))
        // (x, y) → (y, 1 − x)
        assertRect(r2, 0.2, 0.6, 0.4, 0.3)
        let r3 = SenseMath.rect(SenseRect(x: 0.1, y: 0.2, w: 0.3, h: 0.4), geo(.portrait, .portraitUpsideDown))
        assertRect(r3, 0.6, 0.4, 0.3, 0.4)
    }

    /// The sensor's native landscape buffer (landscapeRight: top edge on the left) with the
    /// device upright: the buffer's top is the device's right edge.
    func testLandscapeBufferInPortraitInterface() {
        assertPoint(SenseMath.point(0.5, 0, geo(.landscapeRight, .portrait)), 1, 0.5)
        assertPoint(SenseMath.point(0.5, 0, geo(.landscapeLeft, .portrait)), 0, 0.5)
    }

    func testRoundTripThroughEveryTurnPreservesArea() {
        let r = SenseRect(x: 0.15, y: 0.25, w: 0.2, h: 0.35)
        for b in WallOrientation.allCases {
            for i in WallOrientation.allCases {
                for m in [true, false] {
                    let out = SenseMath.rect(r, geo(b, i, mirrored: m))
                    XCTAssertEqual(out.w * out.h, r.w * r.h, accuracy: acc)
                    XCTAssertGreaterThanOrEqual(out.x, 0)
                    XCTAssertLessThanOrEqual(out.x + out.w, 1 + acc)
                    XCTAssertLessThanOrEqual(out.y + out.h, 1 + acc)
                }
            }
        }
    }

    /// A person stepping to the viewer's right moves toward +x.
    func testSteppingRightMovesTowardPlusX() {
        // Mirrored (selfie) buffer: moves right in the buffer.
        let g = geo(.portrait, .portrait)
        let left = SenseMath.face(visionX: 0.3, visionY: 0.4, width: 0.1, height: 0.1, yawDegrees: nil, rollDegrees: nil, hfov: 50, vfov: 60, geometry: g)!
        let right = SenseMath.face(visionX: 0.6, visionY: 0.4, width: 0.1, height: 0.1, yawDegrees: nil, rollDegrees: nil, hfov: 50, vfov: 60, geometry: g)!
        XCTAssertGreaterThan(right.ax, left.ax)
        XCTAssertGreaterThan(right.ax, 0)
        // Unmirrored (camera's view): moves left in the buffer.
        let u = geo(.portrait, .portrait, mirrored: false)
        let uRight = SenseMath.face(visionX: 0.3, visionY: 0.4, width: 0.1, height: 0.1, yawDegrees: nil, rollDegrees: nil, hfov: 50, vfov: 60, geometry: u)!
        XCTAssertGreaterThan(uRight.ax, 0)
    }

    // MARK: Angles

    func testCentredFaceHasZeroAngles() {
        for o in WallOrientation.allCases {
            let f = SenseMath.face(visionX: 0.4, visionY: 0.35, width: 0.2, height: 0.3,
                                   yawDegrees: nil, rollDegrees: nil, hfov: 60, vfov: 47, geometry: geo(o, o))!
            XCTAssertEqual(f.ax, 0, accuracy: acc)
            XCTAssertEqual(f.ay, 0, accuracy: acc)
            XCTAssertEqual(f.aw, 2 * atan(0.2 * tan(30 * .pi / 180)) * 180 / .pi, accuracy: acc)
        }
    }

    func testAnglesFollowSpecFormula() {
        // Box centre at the right edge → half the FOV.
        XCTAssertEqual(SenseMath.angle(start: 0.9, size: 0.2, fov: 60), 30, accuracy: acc)
        XCTAssertEqual(SenseMath.angle(start: -0.1, size: 0.2, fov: 60), -30, accuracy: acc)
        XCTAssertEqual(SenseMath.angle(start: 0.6, size: 0.2, fov: 60),
                       atan(0.4 * tan(30 * .pi / 180)) * 180 / .pi, accuracy: acc)
        XCTAssertEqual(SenseMath.angularSize(1, fov: 60), 60, accuracy: acc)
        XCTAssertEqual(SenseMath.angularSize(0, fov: 60), 0, accuracy: acc)
        // Face below centre (top-left origin y down) → +ay.
        let f = SenseMath.face(visionX: 0.45, visionY: 0.1, width: 0.1, height: 0.1,
                               yawDegrees: nil, rollDegrees: nil, hfov: 60, vfov: 47, geometry: geo(.portrait, .portrait))!
        XCTAssertGreaterThan(f.ay, 0)
    }

    // MARK: FOV

    func testFovLandscapeBufferAndSwap() {
        let vfov = 2 * atan(tan(30 * .pi / 180) * 480.0 / 640.0) * 180 / .pi
        let landscape = SenseMath.fov(sensorHFov: 60, bufferWidth: 640, bufferHeight: 480, geometry: geo(.landscapeRight, .landscapeRight))!
        XCTAssertEqual(landscape.h, 60, accuracy: acc)
        XCTAssertEqual(landscape.v, vfov, accuracy: acc)
        // Buffer delivered upright for portrait: the long axis is vertical.
        let portrait = SenseMath.fov(sensorHFov: 60, bufferWidth: 480, bufferHeight: 640, geometry: geo(.portrait, .portrait))!
        XCTAssertEqual(portrait.h, vfov, accuracy: acc)
        XCTAssertEqual(portrait.v, 60, accuracy: acc)
        // Landscape buffer, portrait interface: swapped.
        let turned = SenseMath.fov(sensorHFov: 60, bufferWidth: 640, bufferHeight: 480, geometry: geo(.landscapeRight, .portrait))!
        XCTAssertEqual(turned.h, vfov, accuracy: acc)
        XCTAssertEqual(turned.v, 60, accuracy: acc)
        // Upside down keeps the axes.
        let flipped = SenseMath.fov(sensorHFov: 60, bufferWidth: 480, bufferHeight: 640, geometry: geo(.portrait, .portraitUpsideDown))!
        XCTAssertEqual(flipped.h, vfov, accuracy: acc)
    }

    func testFovRejectsNonsense() {
        let g = geo(.portrait, .portrait)
        XCTAssertNil(SenseMath.fov(sensorHFov: 0, bufferWidth: 640, bufferHeight: 480, geometry: g))
        XCTAssertNil(SenseMath.fov(sensorHFov: .nan, bufferWidth: 640, bufferHeight: 480, geometry: g))
        XCTAssertNil(SenseMath.fov(sensorHFov: 60, bufferWidth: 0, bufferHeight: 480, geometry: g))
    }

    // MARK: Head angles

    func testHeadAngles() {
        let same = SenseMath.headAngles(yaw: 10, roll: -5, geo(.portrait, .portrait))
        XCTAssertEqual(same.yaw, 10)
        XCTAssertEqual(same.roll, -5)
        let unmirrored = SenseMath.headAngles(yaw: 10, roll: -5, geo(.portrait, .portrait, mirrored: false))
        XCTAssertEqual(unmirrored.yaw, -10)
        XCTAssertEqual(unmirrored.roll, 5)
        let turned = SenseMath.headAngles(yaw: nil, roll: 0, geo(.portrait, .landscapeLeft))
        XCTAssertNil(turned.yaw)
        XCTAssertEqual(turned.roll!, -90, accuracy: acc)
        XCTAssertEqual(SenseMath.headAngles(yaw: nil, roll: 100, geo(.portrait, .landscapeRight)).roll!, -170, accuracy: acc)
        XCTAssertNil(SenseMath.headAngles(yaw: .nan, roll: .infinity, geo(.portrait, .portrait)).roll)
    }

    // MARK: Ordering

    private func face(_ size: Double) -> SenseFace {
        return SenseFace(x: 0, y: 0, w: size, h: size, ax: 0, ay: 0, aw: 0, yaw: nil, roll: nil)
    }

    func testLargestFirstAndAtMostEight() {
        let faces = [0.1, 0.5, 0.2, 0.05, 0.3, 0.4, 0.15, 0.25, 0.35, 0.45].map(face)
        let out = SenseMath.largestFirst(faces)
        XCTAssertEqual(out.count, 8)
        XCTAssertEqual(out.map { $0.w }, [0.5, 0.45, 0.4, 0.35, 0.3, 0.25, 0.2, 0.15])
    }

    // MARK: Rate

    func testRateOkFivePerSecond() {
        var rate = SenseRate()
        XCTAssertTrue(rate.shouldSend(status: .ok, now: 100))
        rate.didSend(status: .ok, now: 100)
        XCTAssertFalse(rate.shouldSend(status: .ok, now: 100.19))
        XCTAssertTrue(rate.shouldSend(status: .ok, now: 100.25))
        XCTAssertFalse(rate.shouldSend(status: .ok, now: 99))
    }

    func testRateNotOkEveryFiveSecondsAndStatusChange() {
        var rate = SenseRate()
        rate.didSend(status: .noPermission, now: 10)
        XCTAssertFalse(rate.shouldSend(status: .noPermission, now: 14.9))
        XCTAssertTrue(rate.shouldSend(status: .noPermission, now: 15))
        // A change of status goes out after 200 ms.
        XCTAssertFalse(rate.shouldSend(status: .ok, now: 10.1))
        XCTAssertTrue(rate.shouldSend(status: .ok, now: 10.25))
        XCTAssertTrue(rate.shouldSend(status: .error, now: 10.25))
        rate.reset()
        XCTAssertTrue(rate.shouldSend(status: .error, now: 0))
    }

    func testRateOffGoesOutRightAwayThenEveryFiveSeconds() {
        var rate = SenseRate()
        rate.didSend(status: .ok, now: 10)
        // Switching off is not held back by the 200 ms limit.
        XCTAssertTrue(rate.shouldSend(status: .off, now: 10.05))
        rate.didSend(status: .off, now: 10.05)
        XCTAssertFalse(rate.shouldSend(status: .off, now: 11))
        XCTAssertFalse(rate.shouldSend(status: .off, now: 15))
        XCTAssertTrue(rate.shouldSend(status: .off, now: 15.05))
        // Back on: the usual 200 ms rule for a status change.
        XCTAssertFalse(rate.shouldSend(status: .ok, now: 10.1))
        XCTAssertTrue(rate.shouldSend(status: .ok, now: 10.25))
    }

    // MARK: Camera switch

    func testCameraRunsOnlyWhenActiveAndStateSaysOn() {
        XCTAssertTrue(CameraSwitch.shouldRun(active: true, cameras: true))
        XCTAssertFalse(CameraSwitch.shouldRun(active: true, cameras: false))
        XCTAssertFalse(CameraSwitch.shouldRun(active: true, cameras: nil), "no state heard yet")
        XCTAssertFalse(CameraSwitch.shouldRun(active: false, cameras: true))
        XCTAssertFalse(CameraSwitch.shouldRun(active: false, cameras: nil))
    }

    // MARK: Encoding

    private func encoded(_ r: SenseReport) -> [String: Any] {
        let data = WallProtocol.encode(.sense(r))
        XCTAssertEqual(data.last, 0x0A)
        return (try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any] ?? [:]
    }

    func testEncodeOk() {
        let f = SenseFace(x: 0.41, y: 0.3, w: 0.12, h: 0.16, ax: -3.6, ay: -7.9, aw: 7.6, yaw: 12, roll: nil)
        let o = encoded(SenseReport(status: .ok, hfov: 62, vfov: 48, faces: [f]))
        XCTAssertEqual(Set(o.keys), ["type", "status", "hfov", "vfov", "faces", "gravity"])
        XCTAssertEqual(o["type"] as? String, "sense")
        XCTAssertEqual(o["status"] as? String, "ok")
        XCTAssertEqual(o["hfov"] as? Double, 62)
        XCTAssertEqual(o["vfov"] as? Double, 48)
        let faces = o["faces"] as? [[String: Any]]
        XCTAssertEqual(faces?.count, 1)
        let e = faces?.first ?? [:]
        XCTAssertEqual(Set(e.keys), ["x", "y", "w", "h", "ax", "ay", "aw", "yaw", "roll"])
        XCTAssertEqual(e["x"] as? Double, 0.41)
        XCTAssertEqual(e["y"] as? Double, 0.3)
        XCTAssertEqual(e["w"] as? Double, 0.12)
        XCTAssertEqual(e["h"] as? Double, 0.16)
        XCTAssertEqual(e["ax"] as? Double, -3.6)
        XCTAssertEqual(e["ay"] as? Double, -7.9)
        XCTAssertEqual(e["aw"] as? Double, 7.6)
        XCTAssertEqual(e["yaw"] as? Double, 12)
        XCTAssertTrue(e["roll"] is NSNull)
    }

    func testEncodeNotOkHasNoFacesAndNullFov() {
        let f = SenseFace(x: 0.4, y: 0.3, w: 0.1, h: 0.1, ax: 0, ay: 0, aw: 5, yaw: nil, roll: nil)
        for status in [SenseReport.Status.noPermission, .noCamera, .error, .off] {
            let o = encoded(SenseReport(status: status, hfov: 60, vfov: 45, faces: [f]))
            XCTAssertEqual(o["status"] as? String, status.rawValue)
            XCTAssertTrue(o["hfov"] is NSNull)
            XCTAssertTrue(o["vfov"] is NSNull)
            XCTAssertEqual((o["faces"] as? [Any])?.count, 0)
        }
    }

    func testEncodeOff() {
        let o = encoded(SenseReport(status: .off))
        XCTAssertEqual(o["type"] as? String, "sense")
        XCTAssertEqual(o["status"] as? String, "off")
        XCTAssertTrue(o["hfov"] is NSNull)
        XCTAssertTrue(o["vfov"] is NSNull)
        XCTAssertEqual((o["faces"] as? [Any])?.count, 0)
    }

    func testEncodeClampsAndLimits() {
        var faces = (0..<10).map { _ in SenseFace(x: 0.5, y: 0.5, w: 0.1, h: 0.1, ax: 0, ay: 0, aw: 5, yaw: nil, roll: nil) }
        faces[0] = SenseFace(x: .nan, y: 0, w: 0.1, h: 0.1, ax: 0, ay: 0, aw: 5, yaw: nil, roll: nil)
        faces[1] = SenseFace(x: 1.5, y: -1, w: 2, h: 0.2, ax: 120, ay: -.infinity, aw: 400, yaw: 300, roll: .nan)
        let o = encoded(SenseReport(status: .ok, hfov: .nan, vfov: 200, faces: faces))
        XCTAssertTrue(o["hfov"] is NSNull)
        XCTAssertTrue(o["vfov"] is NSNull)
        let out = o["faces"] as? [[String: Any]] ?? []
        XCTAssertEqual(out.count, 8)
        let e = out[0]
        XCTAssertEqual(e["x"] as? Double, 1)
        XCTAssertEqual(e["y"] as? Double, 0)
        XCTAssertEqual(e["w"] as? Double, 1)
        XCTAssertEqual(e["ax"] as? Double, 90)
        XCTAssertEqual(e["ay"] as? Double, 0)
        XCTAssertEqual(e["aw"] as? Double, 180)
        XCTAssertEqual(e["yaw"] as? Double, 180)
        XCTAssertTrue(e["roll"] is NSNull)
    }

    func testEncodeOkWithNoFaces() {
        let text = String(decoding: WallProtocol.encode(.sense(SenseReport(status: .ok, hfov: 60, vfov: 47))), as: UTF8.self)
        XCTAssertTrue(text.contains("\"faces\":[]"))
    }

    // MARK: Gravity

    private func assertVector(_ v: SenseVector?, _ x: Double, _ y: Double, _ z: Double, accuracy: Double = 1e-9,
                              file: StaticString = #file, line: UInt = #line) {
        guard let v = v else { return XCTFail("nil vector", file: file, line: line) }
        XCTAssertEqual(v.x, x, accuracy: accuracy, file: file, line: line)
        XCTAssertEqual(v.y, y, accuracy: accuracy, file: file, line: line)
        XCTAssertEqual(v.z, z, accuracy: accuracy, file: file, line: line)
    }

    func testGravityUprightInEveryInterfaceOrientation() {
        let g = GravityMath.standardGravity
        // How Core Motion reports a device standing upright in each mounting (bottom edge down).
        let held: [(WallOrientation, Double, Double)] = [
            (.portrait, 0, -1),             // bottom edge down
            (.landscapeLeft, 1, 0),         // turned clockwise: right edge down
            (.portraitUpsideDown, 0, 1),    // top edge down
            (.landscapeRight, -1, 0),       // turned counter-clockwise: left edge down
        ]
        for (o, gx, gy) in held {
            assertVector(GravityMath.interfaceGravity(gx: gx, gy: gy, gz: 0, interface: o), 0, g, 0)
        }
    }

    func testGravitySidewaysInPortraitInterface() {
        let g = GravityMath.standardGravity
        // Device turned clockwise but the interface still portrait: down is toward its right edge.
        assertVector(GravityMath.interfaceGravity(gx: 1, gy: 0, gz: 0, interface: .portrait), g, 0, 0)
        assertVector(GravityMath.interfaceGravity(gx: -1, gy: 0, gz: 0, interface: .portrait), -g, 0, 0)
    }

    func testGravityLeaningBack() {
        let g = GravityMath.standardGravity
        let theta = SenseMath.radians(20)
        // Portrait, screen tilted up by θ: down splits between the bottom edge and into the screen.
        assertVector(GravityMath.interfaceGravity(gx: 0, gy: -cos(theta), gz: -sin(theta), interface: .portrait),
                     0, g * cos(theta), -g * sin(theta))
        // Same lean in landscapeLeft (right edge down).
        assertVector(GravityMath.interfaceGravity(gx: cos(theta), gy: 0, gz: -sin(theta), interface: .landscapeLeft),
                     0, g * cos(theta), -g * sin(theta))
    }

    func testGravityFlatFaceUp() {
        let g = GravityMath.standardGravity
        for o in WallOrientation.allCases {
            assertVector(GravityMath.interfaceGravity(gx: 0, gy: 0, gz: -1, interface: o), 0, 0, -g)
        }
        XCTAssertEqual(-g, -9.8, accuracy: 0.05)
    }

    func testGravityRejectsNonFinite() {
        XCTAssertNil(GravityMath.interfaceGravity(gx: .nan, gy: 0, gz: 0, interface: .portrait))
        XCTAssertNil(GravityMath.interfaceGravity(gx: 0, gy: .infinity, gz: 0, interface: .portrait))
    }

    func testGravityAverageOverWindow() {
        var avg = GravityAverage(window: 0.5)
        XCTAssertNil(avg.average(now: 10))
        avg.add(SenseVector(x: 0, y: 10, z: 0), at: 10.0)
        avg.add(SenseVector(x: 2, y: 8, z: -2), at: 10.2)
        avg.add(SenseVector(x: .nan, y: 0, z: 0), at: 10.3)
        assertVector(avg.average(now: 10.4), 1, 9, -1)
        // The first sample has aged out.
        assertVector(avg.average(now: 10.6), 2, 8, -2)
        // Everything stale: unavailable.
        XCTAssertNil(avg.average(now: 11))
        avg.add(SenseVector(x: 1, y: 1, z: 1), at: 12)
        avg.reset()
        XCTAssertNil(avg.average(now: 12))
    }

    func testEncodeGravity() {
        let v = SenseVector(x: 0.5, y: 9.75, z: -1.25)
        let ok = encoded(SenseReport(status: .ok, hfov: 60, vfov: 45, gravity: v))
        XCTAssertEqual(ok["gravity"] as? [Double], [0.5, 9.75, -1.25])
        for status in [SenseReport.Status.noPermission, .noCamera, .error] {
            let o = encoded(SenseReport(status: status, gravity: v))
            XCTAssertEqual(o["gravity"] as? [Double], [0.5, 9.75, -1.25])
        }
        XCTAssertTrue(encoded(SenseReport(status: .ok, hfov: 60, vfov: 45))["gravity"] is NSNull)
        XCTAssertTrue(encoded(SenseReport(status: .error))["gravity"] is NSNull)
        XCTAssertTrue(encoded(SenseReport(status: .ok, gravity: SenseVector(x: .nan, y: 9.8, z: 0)))["gravity"] is NSNull)
    }
}
