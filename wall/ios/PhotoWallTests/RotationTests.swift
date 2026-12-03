import XCTest
@testable import PhotoWall

final class RotationTests: XCTestCase {
    private func devices(_ json: String, file: StaticString = #file, line: UInt = #line) -> [WallDevice] {
        guard case .state(let s)? = WallProtocol.decode(line: Data(json.utf8)) else {
            XCTFail("not a state", file: file, line: line)
            return []
        }
        return s.devices
    }

    private func encoded(_ m: FrameMessage) -> (object: [String: Any], text: String) {
        let data = WallProtocol.encode(m)
        let any = try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])
        return ((any as? [String: Any]) ?? [:], String(decoding: data, as: UTF8.self))
    }

    // MARK: Decode

    func testDecodeRotationPresent() {
        let d = devices("""
        {"type":"state","devices":[{"id":"a","rotation":0},{"id":"b","rotation":90},\
        {"id":"c","rotation":180},{"id":"d","rotation":270},{"id":"e","rotation":90.0}]}
        """)
        XCTAssertEqual(d.map { $0.rotation }, [0, 90, 180, 270, 90])
    }

    func testDecodeRotationMissingMeansZero() {
        XCTAssertEqual(devices("{\"type\":\"state\",\"devices\":[{\"id\":\"a\",\"scale\":1.5}]}").first?.rotation, 0)
        XCTAssertEqual(WallDevice(id: "x").rotation, 0)
    }

    func testDecodeInvalidRotationIsTreatedAsZero() {
        let d = devices("""
        {"type":"state","devices":[{"id":"a","rotation":45},{"id":"b","rotation":-90},{"id":"c","rotation":360},\
        {"id":"d","rotation":"90"},{"id":"e","rotation":90.5},{"id":"f","rotation":null},{"id":"g","rotation":true},\
        {"id":"h","rotation":[90]},{"id":"i","rotation":1e300},{"id":"j","rotation":450}]}
        """)
        XCTAssertEqual(d.count, 10)
        XCTAssertEqual(d.map { $0.rotation }, Array(repeating: 0, count: 10))
    }

    func testSpecExampleDeviceWithRotation() {
        let d = devices("""
        {"type":"state","devices":[{"id":"abc","name":"Jelly-Pro","platform":"android","order":1,"online":true,\
        "widthPx":432,"heightPx":240,"widthMm":54.9,"heightMm":30.5,"scale":1.0,"x":0.0,"y":0.0,"bezelX":8.0,"bezelY":3.0,"rotation":270}]}
        """)
        XCTAssertEqual(d.first, WallDevice(id: "abc", name: "Jelly-Pro", platform: "android", order: 1, online: true,
                                           widthPx: 432, heightPx: 240, widthMm: 54.9, heightMm: 30.5,
                                           scale: 1.0, x: 0, y: 0, bezelX: 8.0, bezelY: 3.0, rotation: 270))
    }

    // MARK: Encode

    func testEncodeSetDeviceWithRotationOnly() {
        for value in [0, 90, 180, 270] {
            let e = encoded(.setDevice(id: "dev", scale: nil, bezelX: nil, bezelY: nil, rotation: value))
            XCTAssertEqual(e.object["type"] as? String, "setDevice")
            XCTAssertEqual(e.object["id"] as? String, "dev")
            XCTAssertEqual(e.object["rotation"] as? Int, value)
            XCTAssertEqual(e.object.count, 3, "no other calibration fields")
            XCTAssertTrue(e.text.contains("\"rotation\":\(value)"), e.text)
        }
    }

    func testEncodeSetDeviceWithoutRotationOmitsIt() {
        XCTAssertNil(encoded(.setDevice(id: "dev", scale: 1.01, bezelX: nil, bezelY: nil)).object["rotation"])
        XCTAssertNil(encoded(.setDevice(id: "dev", scale: nil, bezelX: 3.5, bezelY: nil, rotation: nil)).object["rotation"])
    }

    func testEncodeSetDeviceNeverSendsInvalidRotation() {
        for value in [45, -90, 360, 91] {
            XCTAssertNil(encoded(.setDevice(id: "dev", scale: nil, bezelX: nil, bezelY: nil, rotation: value)).object["rotation"])
        }
    }

    func testEncodeSetDeviceWithEverything() {
        let o = encoded(.setDevice(id: "dev", scale: 1.5, bezelX: 4, bezelY: 9, rotation: 180)).object
        XCTAssertEqual(o["scale"] as? Double, 1.5)
        XCTAssertEqual(o["bezelX"] as? Double, 4)
        XCTAssertEqual(o["bezelY"] as? Double, 9)
        XCTAssertEqual(o["rotation"] as? Int, 180)
    }

    // MARK: Helpers

    func testNextRotation() {
        XCTAssertEqual(Rotation.next(0), 90)
        XCTAssertEqual(Rotation.next(90), 180)
        XCTAssertEqual(Rotation.next(180), 270)
        XCTAssertEqual(Rotation.next(270), 0)
        XCTAssertEqual(Rotation.next(45), 90, "invalid counts as 0")
        XCTAssertEqual(Rotation.next(-90), 90)
        XCTAssertEqual(Rotation.next(360), 90)
        var v = 0
        for _ in 0..<4 { v = Rotation.next(v) }
        XCTAssertEqual(v, 0)
    }

    func testNormalizeAndValid() {
        XCTAssertEqual([0, 90, 180, 270].map(Rotation.normalize), [0, 90, 180, 270])
        XCTAssertEqual([1, 45, -90, 360, 450, Int.max, Int.min].map(Rotation.normalize), [0, 0, 0, 0, 0, 0, 0])
        XCTAssertTrue(Rotation.isValid(270))
        XCTAssertFalse(Rotation.isValid(-270))
    }

    /// PROTOCOL.md "Rotation" table, iOS column.
    func testOrientationTable() {
        XCTAssertEqual(Rotation.orientation(for: 0), .portrait)
        XCTAssertEqual(Rotation.orientation(for: 90), .landscapeLeft)
        XCTAssertEqual(Rotation.orientation(for: 180), .portraitUpsideDown)
        XCTAssertEqual(Rotation.orientation(for: 270), .landscapeRight)
        XCTAssertEqual(Rotation.orientation(for: 45), .portrait)
        XCTAssertFalse(WallOrientation.portrait.isLandscape)
        XCTAssertTrue(WallOrientation.landscapeLeft.isLandscape)
        XCTAssertFalse(WallOrientation.portraitUpsideDown.isLandscape)
        XCTAssertTrue(WallOrientation.landscapeRight.isLandscape)
    }

    /// The UIKit values the pure enum is turned into.
    func testUIKitMapping() {
        XCTAssertEqual(WallOrientation.portrait.interfaceOrientation, .portrait)
        XCTAssertEqual(WallOrientation.landscapeLeft.interfaceOrientation, .landscapeLeft)
        XCTAssertEqual(WallOrientation.portraitUpsideDown.interfaceOrientation, .portraitUpsideDown)
        XCTAssertEqual(WallOrientation.landscapeRight.interfaceOrientation, .landscapeRight)
        XCTAssertEqual(WallOrientation.portrait.mask, .portrait)
        XCTAssertEqual(WallOrientation.landscapeLeft.mask, .landscapeLeft)
        XCTAssertEqual(WallOrientation.portraitUpsideDown.mask, .portraitUpsideDown)
        XCTAssertEqual(WallOrientation.landscapeRight.mask, .landscapeRight)
    }

    // MARK: Plan

    func testPlanWhenEverythingIsAllowed() {
        let all = Set(WallOrientation.allCases)
        XCTAssertEqual(Rotation.plan(rotation: 0, allowed: all), OrientationPlan(orientation: .portrait, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 90, allowed: all), OrientationPlan(orientation: .landscapeLeft, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 180, allowed: all), OrientationPlan(orientation: .portraitUpsideDown, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 270, allowed: all), OrientationPlan(orientation: .landscapeRight, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 33, allowed: all), OrientationPlan(orientation: .portrait, contentTurn: 0))
        XCTAssertFalse(Rotation.plan(rotation: 90, allowed: all).swapsContentSize)
    }

    /// Notched iPhone: no upside-down. 180 falls back to the nearest allowed orientation
    /// (a landscape, 90 degrees away; the tie goes to landscapeLeft) plus a 90 degree content turn.
    func testPlanWithoutUpsideDown() {
        let allowed: Set<WallOrientation> = [.portrait, .landscapeLeft, .landscapeRight]
        XCTAssertEqual(Rotation.plan(rotation: 0, allowed: allowed), OrientationPlan(orientation: .portrait, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 90, allowed: allowed), OrientationPlan(orientation: .landscapeLeft, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 270, allowed: allowed), OrientationPlan(orientation: .landscapeRight, contentTurn: 0))
        let p = Rotation.plan(rotation: 180, allowed: allowed)
        XCTAssertEqual(p, OrientationPlan(orientation: .landscapeLeft, contentTurn: 90))
        XCTAssertTrue(p.swapsContentSize, "content is portrait-shaped inside a landscape window")
    }

    func testPlanPortraitOnly() {
        let allowed: Set<WallOrientation> = [.portrait]
        XCTAssertEqual(Rotation.plan(rotation: 90, allowed: allowed), OrientationPlan(orientation: .portrait, contentTurn: 90))
        XCTAssertEqual(Rotation.plan(rotation: 180, allowed: allowed), OrientationPlan(orientation: .portrait, contentTurn: 180))
        XCTAssertEqual(Rotation.plan(rotation: 270, allowed: allowed), OrientationPlan(orientation: .portrait, contentTurn: 270))
        XCTAssertFalse(Rotation.plan(rotation: 180, allowed: allowed).swapsContentSize)
        XCTAssertTrue(Rotation.plan(rotation: 270, allowed: allowed).swapsContentSize)
    }

    func testPlanLandscapeOnlyAndEmpty() {
        let allowed: Set<WallOrientation> = [.landscapeLeft, .landscapeRight]
        XCTAssertEqual(Rotation.plan(rotation: 0, allowed: allowed), OrientationPlan(orientation: .landscapeLeft, contentTurn: 270))
        XCTAssertEqual(Rotation.plan(rotation: 180, allowed: allowed), OrientationPlan(orientation: .landscapeLeft, contentTurn: 90))
        XCTAssertEqual(Rotation.plan(rotation: 270, allowed: allowed), OrientationPlan(orientation: .landscapeRight, contentTurn: 0))
        XCTAssertEqual(Rotation.plan(rotation: 270, allowed: [.portraitUpsideDown, .portrait]),
                       OrientationPlan(orientation: .portrait, contentTurn: 270))
        XCTAssertEqual(Rotation.plan(rotation: 90, allowed: []), OrientationPlan(orientation: .portrait, contentTurn: 90))
        XCTAssertEqual(Rotation.plan(rotation: 0, allowed: []), OrientationPlan(orientation: .portrait, contentTurn: 0))
    }

    /// Forced orientation plus content turn always adds up to the wanted rotation.
    func testPlanAlwaysAddsUpToTheRotation() {
        let subsets: [Set<WallOrientation>] = [
            Set(WallOrientation.allCases), [.portrait], [.landscapeLeft], [.portraitUpsideDown], [.landscapeRight],
            [.portrait, .landscapeLeft, .landscapeRight], [.portrait, .portraitUpsideDown], []
        ]
        for allowed in subsets {
            for r in Rotation.values {
                let p = Rotation.plan(rotation: r, allowed: allowed)
                XCTAssertEqual((p.orientation.rotation + p.contentTurn) % 360, r)
                XCTAssertTrue(allowed.isEmpty || allowed.contains(p.orientation))
                XCTAssertTrue(Rotation.isValid(p.contentTurn))
            }
        }
    }

    // MARK: Hardware

    func testUpsideDownSupportByModel() {
        for model in ["iPod7,1", "iPod9,1", "iPhone6,1", "iPhone8,4", "iPhone9,3", "iPhone10,1", "iPhone10,2",
                      "iPhone10,4", "iPhone10,5", "iPhone12,8", "iPhone14,6", "iPad7,5", "iPad14,1"] {
            XCTAssertTrue(Rotation.allowsUpsideDown(model: model, isPad: false), model)
        }
        for model in ["iPhone10,3", "iPhone10,6", "iPhone11,8", "iPhone12,1", "iPhone14,5", "iPhone18,3", "", "arm64"] {
            XCTAssertFalse(Rotation.allowsUpsideDown(model: model, isPad: false), model)
        }
        XCTAssertTrue(Rotation.allowsUpsideDown(model: "", isPad: true))
        XCTAssertEqual(Rotation.allowedOrientations(model: "iPod7,1", isPad: false), Set(WallOrientation.allCases))
        XCTAssertEqual(Rotation.allowedOrientations(model: "iPhone18,3", isPad: false), [.portrait, .landscapeLeft, .landscapeRight])
    }

    // MARK: Editor

    func testRotationOverride() {
        let a = WallDevice(id: "a", widthMm: 50, heightMm: 100, rotation: 90)
        var o = ArrangeOverrides()
        o.setRotation(id: "a", 180, now: 0)
        let out = o.apply(to: [a])
        XCTAssertEqual(out[0].rotation, 180)
        XCTAssertEqual(out[0].widthMm, 50, "sizes are left to the host")
        o.expire(now: 5)
        XCTAssertEqual(o.apply(to: [a])[0].rotation, 90)
    }
}
