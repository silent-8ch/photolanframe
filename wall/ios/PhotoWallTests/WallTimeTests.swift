import XCTest
@testable import PhotoWall

final class WallHashTests: XCTestCase {
    /// PROTOCOL.md test vectors, to full double precision.
    func testSpecVectors() {
        XCTAssertEqual(WallHash.hash(0, 0), 0.0)
        XCTAssertEqual(WallHash.hash(1, 0), 0.5081244609318674)
        XCTAssertEqual(WallHash.hash(0, 1), 0.7682745542842895)
        XCTAssertEqual(WallHash.hash(7, 3), 0.6220613436307758)
        XCTAssertEqual(WallHash.hash(123, 5), 0.08783966512419283)
        XCTAssertEqual(WallHash.hash(4095, 9), 0.18122751754708588)
    }

    func testWrapsWithoutTrapping() {
        XCTAssertEqual(WallHash.hash(5, 2), 0.1167515586130321)
        XCTAssertEqual(WallHash.hash(UInt32.max, UInt32.max), 0.17023825296200812)
    }

    func testRange() {
        for i in 0..<200 {
            for k in 0..<10 {
                let h = WallHash.hash(UInt32(i), UInt32(k))
                XCTAssertGreaterThanOrEqual(h, 0)
                XCTAssertLessThan(h, 1)
            }
        }
    }
}

final class ClockSyncTests: XCTestCase {
    func testNoSamplesMeansZeroOffset() {
        let c = ClockSync()
        XCTAssertEqual(c.offset, 0)
        XCTAssertEqual(c.wallTime(localWallMs: 1234.5), 1234.5)
    }

    /// t = 1000, pong at 1040 -> rtt 40. host = 5 000 000, local wall = 4 999 000
    /// -> offset = 5 000 000 + 20 - 4 999 000 = 1020.
    func testSingleSample() {
        var c = ClockSync()
        c.addPong(t: 1000, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        XCTAssertEqual(c.samples, [ClockSync.Sample(rtt: 40, offset: 1020)])
        XCTAssertEqual(c.offset, 1020)
        XCTAssertEqual(c.wallTime(localWallMs: 4_999_500), 5_000_520)
    }

    func testUsesOffsetOfSmallestRoundTrip() {
        var c = ClockSync()
        c.addPong(t: 0, host: 10_100, nowMonotonicMs: 100, localWallMs: 10_000)   // rtt 100, offset 150
        c.addPong(t: 200, host: 10_310, nowMonotonicMs: 210, localWallMs: 10_210) // rtt 10, offset 105
        c.addPong(t: 400, host: 10_560, nowMonotonicMs: 460, localWallMs: 10_460) // rtt 60, offset 130
        XCTAssertEqual(c.samples.map { $0.rtt }, [100, 10, 60])
        XCTAssertEqual(c.offset, 105)
    }

    func testKeepsOnlyTheLastEight() {
        var c = ClockSync()
        // First sample has the best rtt (1) and offset 1000.5; it must eventually fall out.
        c.addPong(t: 0, host: 2000, nowMonotonicMs: 1, localWallMs: 1000)
        XCTAssertEqual(c.offset, 1000.5)
        for i in 1...7 {
            c.addPong(t: 0, host: 2000, nowMonotonicMs: Double(10 * i), localWallMs: 1000)
        }
        XCTAssertEqual(c.samples.count, 8)
        XCTAssertEqual(c.offset, 1000.5, "still within the last 8")
        c.addPong(t: 0, host: 2000, nowMonotonicMs: 90, localWallMs: 1000)
        XCTAssertEqual(c.samples.count, 8)
        XCTAssertEqual(c.samples.first?.rtt, 10)
        XCTAssertEqual(c.offset, 1005, "best of the remaining: rtt 10 -> 2000 + 5 - 1000")
    }

    func testOldHostWithoutHostFieldMeansZero() {
        var c = ClockSync()
        c.addPong(t: 1000, host: nil, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        XCTAssertEqual(c.offset, 0)
        c.addPong(t: 1000, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        XCTAssertEqual(c.offset, 1020)
        c.addPong(t: 2000, host: nil, nowMonotonicMs: 2040, localWallMs: 5_000_000)
        XCTAssertEqual(c.offset, 0, "a bare pong drops earlier samples")
        XCTAssertTrue(c.samples.isEmpty)
    }

    func testUnusableSamplesAreSkipped() {
        var c = ClockSync()
        c.addPong(t: nil, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        c.addPong(t: 2000, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)      // negative rtt
        c.addPong(t: 0, host: 5_000_000, nowMonotonicMs: 1e9, localWallMs: 4_999_000)          // absurd rtt
        c.addPong(t: .nan, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        c.addPong(t: 1000, host: .infinity, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        XCTAssertTrue(c.samples.isEmpty)
        XCTAssertEqual(c.offset, 0)
    }

    func testReset() {
        var c = ClockSync()
        c.addPong(t: 1000, host: 5_000_000, nowMonotonicMs: 1040, localWallMs: 4_999_000)
        c.reset()
        XCTAssertEqual(c.offset, 0)
    }

    // MARK: ping / pong on the wire

    func testPingCarriesT() {
        let data = WallProtocol.encode(.ping(t: 123456))
        let o = (try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any]
        XCTAssertEqual(o?["type"] as? String, "ping")
        XCTAssertEqual(o?["t"] as? Double, 123456)
        XCTAssertEqual(o?.count, 2)
        XCTAssertEqual(String(decoding: WallProtocol.encode(.ping()), as: UTF8.self), "{\"type\":\"ping\"}\n")
        XCTAssertEqual(String(decoding: WallProtocol.encode(.ping(t: .nan)), as: UTF8.self), "{\"type\":\"ping\"}\n")
    }

    func testPongDecoding() {
        func decode(_ s: String) -> HostMessage? { return WallProtocol.decode(line: Data(s.utf8)) }
        XCTAssertEqual(decode("{\"type\":\"pong\",\"t\":123456,\"host\":1796150000123}"), .pong(t: 123456, host: 1796150000123))
        XCTAssertEqual(decode("{\"type\":\"pong\",\"t\":123456.5,\"host\":1796150000123.25}"), .pong(t: 123456.5, host: 1796150000123.25))
        XCTAssertEqual(decode("{\"type\":\"pong\"}"), .pong(t: nil, host: nil), "old host")
        XCTAssertEqual(decode("{\"type\":\"pong\",\"t\":5}"), .pong(t: 5, host: nil))
        XCTAssertEqual(decode("{\"type\":\"pong\",\"host\":7}"), .pong(t: nil, host: 7))
        XCTAssertEqual(decode("{\"type\":\"pong\",\"t\":\"5\",\"host\":null}"), .pong(t: nil, host: nil))
    }
}

final class IdleAnimationTests: XCTestCase {
    private let bounds = MMRect(x: -3, y: -8, w: 99, h: 116)

    /// Reference values from an independent implementation of the spec formulas.
    func testBlobsAtTimeZero() {
        let expected: [(Double, Double)] = [
            (46.5, -7.618078491311863), (43.97424635699065, 0.29137683754576216),
            (51.54964807857662, 42.268874563269904), (88.90778503130079, 4.137171576641528),
            (56.54660876787683, 12.138861103575998), (95.52613095453003, 70.76600102122664)
        ]
        let blobs = IdleAnimation.blobs(bounds: bounds, wallTimeMs: 0)
        XCTAssertEqual(blobs.count, 6)
        for (i, b) in blobs.enumerated() {
            XCTAssertEqual(b.cx, expected[i].0, accuracy: 1e-9, "cx \(i)")
            XCTAssertEqual(b.cy, expected[i].1, accuracy: 1e-9, "cy \(i)")
            XCTAssertEqual(b.radius, 52.2, accuracy: 1e-12)   // 0.45 * max(99, 116)
        }
    }

    func testBlobsAtARealWallTime() {
        let expected: [(Double, Double)] = [
            (56.35257029180932, 106.74119584801596), (47.21339014783194, 4.793478899115989),
            (24.242202405730097, 27.35494912270511), (70.98775854983981, -7.793486823188445),
            (91.03324629555767, 68.5605180529815), (8.52717101008244, 98.5628379070096)
        ]
        for (i, b) in IdleAnimation.blobs(bounds: bounds, wallTimeMs: 1796150000123).enumerated() {
            XCTAssertEqual(b.cx, expected[i].0, accuracy: 1e-4, "cx \(i)")
            XCTAssertEqual(b.cy, expected[i].1, accuracy: 1e-4, "cy \(i)")
        }
    }

    func testColoursAreTheFirstSixPaletteColours() {
        XCTAssertEqual(IdleAnimation.blobs(bounds: bounds, wallTimeMs: 0).map { $0.colour },
                       [0xE6194B, 0x3CB44B, 0x4363D8, 0xF58231, 0x911EB4, 0x42D4F4])
        XCTAssertEqual(IdleAnimation.centreAlpha, 0.55)
    }

    func testCentresStayWithinBounds() {
        var t = 0.0
        while t < 400_000 {
            for b in IdleAnimation.blobs(bounds: bounds, wallTimeMs: t) {
                XCTAssertTrue(bounds.contains(x: b.cx, y: b.cy))
            }
            t += 1777
        }
    }

    /// Blob at world (50, 20) r 52.2 on a device at (41.5, 0) with 10 px/mm -> (85, 200) r 522.
    func testWorldToDevicePixels() {
        let c = IdleAnimation.circle(for: IdleAnimation.Blob(cx: 50, cy: 20, radius: 52.2, colour: 0),
                                     deviceX: 41.5, deviceY: 0, ppm: 10)
        XCTAssertEqual(c.cx, 85, accuracy: 1e-9)
        XCTAssertEqual(c.cy, 200, accuracy: 1e-9)
        XCTAssertEqual(c.radius, 522, accuracy: 1e-9)
    }

    func testPlacementFromState() {
        let a = WallDevice(id: "a", widthPx: 500, heightPx: 1000, widthMm: 50, heightMm: 100)
        let b = WallDevice(id: "b", widthPx: 240, heightPx: 480, widthMm: 60, heightMm: 120, scale: 0.5, x: 64, y: 10, bezelX: 2, bezelY: 4)
        let p = IdleAnimation.placement(deviceId: "b", devices: [a, b], ownWidthPx: 999, ownWidthMm: 9, ownHeightMm: 9)
        XCTAssertEqual(p, IdleAnimation.Placement(bounds: MMRect(x: -3, y: -8, w: 99, h: 116), deviceX: 64, deviceY: 10, ppm: 8))
    }

    /// No state (or not in it yet): B is the device's own screen rect at 0,0.
    func testPlacementWithoutState() {
        let expected = IdleAnimation.Placement(bounds: MMRect(x: 0, y: 0, w: 50, h: 100), deviceX: 0, deviceY: 0, ppm: 10)
        XCTAssertEqual(IdleAnimation.placement(deviceId: "me", devices: [], ownWidthPx: 500, ownWidthMm: 50, ownHeightMm: 100), expected)
        let other = WallDevice(id: "other", widthPx: 500, heightPx: 1000, widthMm: 50, heightMm: 100)
        XCTAssertEqual(IdleAnimation.placement(deviceId: "me", devices: [other], ownWidthPx: 500, ownWidthMm: 50, ownHeightMm: 100), expected)
        let broken = WallDevice(id: "me", widthPx: 0, heightPx: 0, widthMm: 0, heightMm: 0)
        XCTAssertEqual(IdleAnimation.placement(deviceId: "me", devices: [broken], ownWidthPx: 500, ownWidthMm: 50, ownHeightMm: 100), expected)
        XCTAssertNil(IdleAnimation.placement(deviceId: "me", devices: [], ownWidthPx: 0, ownWidthMm: 0, ownHeightMm: 0))
    }

    func testGradientImageIsAdditivePremultiplied() {
        let image = IdleView.gradientImage(rgb: 0xE6194B, size: 64)
        XCTAssertEqual(image?.width, 64)
        XCTAssertEqual(image?.alphaInfo, .premultipliedLast)
        guard let data = image?.dataProvider?.data as Data? else { return XCTFail("no pixels") }
        // Centre pixel: colour * ~0.55, alpha 0. Corner: fully transparent black.
        let centre = (32 * 64 + 32) * 4
        XCTAssertEqual(Double(data[centre]), 230 * 0.55, accuracy: 4)
        XCTAssertEqual(Double(data[centre + 1]), 25 * 0.55, accuracy: 2)
        XCTAssertEqual(Double(data[centre + 2]), 75 * 0.55, accuracy: 3)
        XCTAssertEqual(data[centre + 3], 0)
        XCTAssertEqual(Array(data[0..<4]), [0, 0, 0, 0])
    }
}
