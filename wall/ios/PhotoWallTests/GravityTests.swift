import XCTest
@testable import PhotoWall

/// PROTOCOL.md "Tilt".
final class GravityTests: XCTestCase {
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
        let theta = 20 * Double.pi / 180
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

    // MARK: Encoding

    private func encoded(_ gravity: SenseVector?) -> [String: Any] {
        let data = WallProtocol.encode(.sense(gravity: gravity))
        XCTAssertEqual(data.last, 0x0A)
        return (try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any] ?? [:]
    }

    func testEncodeGravity() {
        let o = encoded(SenseVector(x: 0.5, y: 9.75, z: -1.25))
        XCTAssertEqual(o["type"] as? String, "sense")
        XCTAssertEqual(o["gravity"] as? [Double], [0.5, 9.75, -1.25])
        XCTAssertEqual(o.count, 2, "sense carries nothing else")
    }

    func testEncodeUnavailableGravityIsNull() {
        let none = encoded(nil)
        XCTAssertTrue(none["gravity"] is NSNull)
        XCTAssertEqual(none.count, 2)
        XCTAssertTrue(encoded(SenseVector(x: .nan, y: 9.8, z: 0))["gravity"] is NSNull)
        XCTAssertTrue(encoded(SenseVector(x: 0, y: .infinity, z: 0))["gravity"] is NSNull)
    }
}
