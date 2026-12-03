import XCTest
@testable import PhotoWall

private func device(_ id: String, order: Int = 1, px: (Double, Double), mm: (Double, Double), scale: Double = 1,
                    at: (Double, Double) = (0, 0), bezel: (Double, Double) = (3, 8), online: Bool = true) -> WallDevice {
    return WallDevice(id: id, name: id, platform: "ios", order: order, online: online,
                      widthPx: px.0, heightPx: px.1, widthMm: mm.0, heightMm: mm.1,
                      scale: scale, x: at.0, y: at.1, bezelX: bezel.0, bezelY: bezel.1)
}

private func assertRect(_ r: MMRect?, _ x: Double, _ y: Double, _ w: Double, _ h: Double,
                        accuracy: Double = 1e-9, file: StaticString = #file, line: UInt = #line) {
    guard let r = r else { return XCTFail("rect is nil", file: file, line: line) }
    XCTAssertEqual(r.x, x, accuracy: accuracy, "x", file: file, line: line)
    XCTAssertEqual(r.y, y, accuracy: accuracy, "y", file: file, line: line)
    XCTAssertEqual(r.w, w, accuracy: accuracy, "w", file: file, line: line)
    XCTAssertEqual(r.h, h, accuracy: accuracy, "h", file: file, line: line)
}

final class GeometryTests: XCTestCase {
    // MARK: Rects

    func testScreenAndOuterRect() {
        let d = device("a", px: (500, 1000), mm: (50, 100), at: (10, 20), bezel: (3, 8))
        assertRect(Geometry.screenRect(d), 10, 20, 50, 100)
        assertRect(Geometry.outerRect(d), 7, 12, 56, 116)
    }

    func testScaleAppliesToScreenButNotBezel() {
        let d = device("a", px: (240, 480), mm: (60, 120), scale: 0.5, at: (64, 10), bezel: (2, 4))
        assertRect(Geometry.screenRect(d), 64, 10, 30, 60)
        assertRect(Geometry.outerRect(d), 62, 6, 34, 68)
    }

    func testRectHelpers() {
        let r = MMRect(x: -3, y: -8, w: 99, h: 116)
        XCTAssertEqual(r.maxX, 96)
        XCTAssertEqual(r.maxY, 108)
        XCTAssertEqual(r.centerX, 46.5)
        XCTAssertEqual(r.centerY, 50)
        XCTAssertTrue(r.contains(x: -3, y: 108))
        XCTAssertFalse(r.contains(x: 96.1, y: 0))
        XCTAssertEqual(r.expanded(by: 1), MMRect(x: -4, y: -9, w: 101, h: 118))
        XCTAssertEqual(r.offset(dx: 3, dy: 8), MMRect(x: 0, y: 0, w: 99, h: 116))
        XCTAssertEqual(MMRect(x: 0, y: 0, w: 1, h: 1).union(MMRect(x: 5, y: -2, w: 1, h: 1)), MMRect(x: 0, y: -2, w: 6, h: 3))
    }

    // MARK: World bounds

    func testWorldBoundsEmpty() {
        XCTAssertNil(Geometry.worldBounds([]))
    }

    func testWorldBoundsIncludesOfflineDevices() {
        let a = device("a", px: (500, 1000), mm: (50, 100))
        let b = device("b", order: 2, px: (240, 480), mm: (60, 120), scale: 0.5, at: (64, 10), bezel: (2, 4), online: false)
        assertRect(Geometry.worldBounds([a, b]), -3, -8, 99, 116)
    }

    func testWorldBoundsNonFiniteIsNil() {
        let a = device("a", px: (500, 1000), mm: (1e308, 100), scale: 100)
        XCTAssertNil(Geometry.worldBounds([a]))
    }

    // MARK: Image placement (hand-computed from the spec formulas)

    /// One device, 50x100 mm at the origin, bezel 3/8 -> B = (-3,-8,56,116), centre (25,50).
    /// Image 2000x1000: s = max(56/2000, 116/1000) = 0.116; image is 232x116 mm;
    /// imgLeft = 25 - 116 = -91, imgTop = 50 - 58 = -8. ppm = 500/50 = 10.
    func testSingleDeviceWideImage() {
        let a = device("a", px: (500, 1000), mm: (50, 100))
        let b = Geometry.worldBounds([a])!
        let p = Geometry.imagePlacement(bounds: b, imageWidth: 2000, imageHeight: 1000)!
        XCTAssertEqual(p.s, 0.116, accuracy: 1e-12)
        XCTAssertEqual(p.left, -91, accuracy: 1e-9)
        XCTAssertEqual(p.top, -8, accuracy: 1e-9)
        XCTAssertEqual(p.width, 232, accuracy: 1e-9)
        XCTAssertEqual(p.height, 116, accuracy: 1e-9)
        assertRect(Geometry.imageFrame(for: a, bounds: b, imageWidth: 2000, imageHeight: 1000), -910, -80, 2320, 1160)
    }

    /// Two devices. A as above; B is 60x120 mm at scale 0.5 (30x60) at (64,10), bezel 2/4.
    /// B = (-3,-8,99,116), centre (46.5, 50). Image 1000x2000:
    /// s = max(99/1000, 116/2000) = 0.099; image is 99x198 mm; imgLeft = -3, imgTop = -49.
    /// A: ppm 10 -> (-30, -490, 990, 1980). B: ppm = 240/30 = 8 -> (-536, -472, 792, 1584).
    func testTwoDevicesTallImage() {
        let a = device("a", px: (500, 1000), mm: (50, 100))
        let b = device("b", order: 2, px: (240, 480), mm: (60, 120), scale: 0.5, at: (64, 10), bezel: (2, 4))
        let devices = [a, b]
        let bounds = Geometry.worldBounds(devices)!
        let p = Geometry.imagePlacement(bounds: bounds, imageWidth: 1000, imageHeight: 2000)!
        XCTAssertEqual(p.s, 0.099, accuracy: 1e-12)
        XCTAssertEqual(p.left, -3, accuracy: 1e-9)
        XCTAssertEqual(p.top, -49, accuracy: 1e-9)
        assertRect(Geometry.imageFrame(deviceId: "a", devices: devices, imageWidth: 1000, imageHeight: 2000), -30, -490, 990, 1980)
        assertRect(Geometry.imageFrame(deviceId: "b", devices: devices, imageWidth: 1000, imageHeight: 2000), -536, -472, 792, 1584)
    }

    /// Scale 2, no bezel: 40x80 mm -> 80x160 at (10,20). B = (10,20,80,160), centre (50,100).
    /// Image 800x800: s = max(0.1, 0.2) = 0.2; image 160x160 mm; imgLeft = -30, imgTop = 20.
    /// ppm = 640/80 = 8 -> (-320, 0, 1280, 1280).
    func testScaledDeviceSquareImage() {
        let d = device("a", px: (640, 1280), mm: (40, 80), scale: 2, at: (10, 20), bezel: (0, 0))
        assertRect(Geometry.imageFrame(deviceId: "a", devices: [d], imageWidth: 800, imageHeight: 800), -320, 0, 1280, 1280)
    }

    /// iPod touch 6 (640x1136 px, 326 ppi -> 49.865x88.509 mm) beside a 240x432 px, 30.5x54.9 mm
    /// phone placed by the host rule (5 mm right of bounds, tops of outer rects aligned).
    func testIPodBesideSmallPhone() {
        let wMm = 640.0 / 326.0 * 25.4
        let hMm = 1136.0 / 326.0 * 25.4
        let ipod = device("ipod", px: (640, 1136), mm: (wMm, hMm))
        // ipod outer: (-3, -8, wMm + 6, hMm + 16). Next outer starts at maxX + 5, top -8.
        let nextOuterLeft = wMm + 3 + 5
        let jelly = device("jelly", order: 2, px: (240, 432), mm: (30.5, 54.9), at: (nextOuterLeft + 3, 0))
        let devices = [ipod, jelly]
        let bounds = Geometry.worldBounds(devices)!
        let bw = wMm + 6 + 5 + 36.5
        let bh = hMm + 16
        assertRect(bounds, -3, -8, bw, bh)
        // Image 2048x1365: s = max(bw/2048, bh/1365).
        let s = max(bw / 2048, bh / 1365)
        XCTAssertEqual(s, bh / 1365, accuracy: 1e-12, "height is the limiting side")
        let imgLeft = (-3 + bw / 2) - 2048 * s / 2
        let imgTop = (-8 + bh / 2) - 1365 * s / 2
        XCTAssertEqual(imgTop, -8, accuracy: 1e-9)
        let ppm = 640 / wMm
        XCTAssertEqual(ppm, 326 / 25.4, accuracy: 1e-9)
        assertRect(Geometry.imageFrame(deviceId: "ipod", devices: devices, imageWidth: 2048, imageHeight: 1365),
                   imgLeft * ppm, imgTop * ppm, 2048 * s * ppm, 1365 * s * ppm, accuracy: 1e-6)
        let ppm2 = 240 / 30.5
        assertRect(Geometry.imageFrame(deviceId: "jelly", devices: devices, imageWidth: 2048, imageHeight: 1365),
                   (imgLeft - jelly.x) * ppm2, imgTop * ppm2, 2048 * s * ppm2, 1365 * s * ppm2, accuracy: 1e-6)
    }

    func testImageAlwaysCoversEveryScreen() {
        let a = device("a", px: (500, 1000), mm: (50, 100))
        let b = device("b", order: 2, px: (240, 480), mm: (60, 120), scale: 0.5, at: (64, 10), bezel: (2, 4))
        let c = device("c", order: 3, px: (1000, 600), mm: (150, 90), at: (-200, 140), bezel: (10, 10))
        let devices = [a, b, c]
        for (iw, ih) in [(2048.0, 1365.0), (1365.0, 2048.0), (10.0, 10.0), (4000.0, 50.0)] {
            for d in devices {
                let f = Geometry.imageFrame(deviceId: d.id, devices: devices, imageWidth: iw, imageHeight: ih)!
                XCTAssertLessThanOrEqual(f.x, 1e-6)
                XCTAssertLessThanOrEqual(f.y, 1e-6)
                XCTAssertGreaterThanOrEqual(f.maxX, d.widthPx - 1e-6)
                XCTAssertGreaterThanOrEqual(f.maxY, d.widthPx / (d.widthMm * d.scale) * d.heightMm * d.scale - 1e-6)
                XCTAssertEqual(f.w / f.h, iw / ih, accuracy: 1e-9, "aspect preserved")
            }
        }
    }

    // MARK: Degenerate input

    func testZeroAndInvalidSizesGiveNil() {
        let good = device("a", px: (500, 1000), mm: (50, 100))
        let b = Geometry.worldBounds([good])!
        XCTAssertNil(Geometry.imagePlacement(bounds: b, imageWidth: 0, imageHeight: 100))
        XCTAssertNil(Geometry.imagePlacement(bounds: b, imageWidth: 100, imageHeight: 0))
        XCTAssertNil(Geometry.imagePlacement(bounds: b, imageWidth: -5, imageHeight: 100))
        XCTAssertNil(Geometry.imagePlacement(bounds: b, imageWidth: .nan, imageHeight: 100))
        XCTAssertNil(Geometry.imagePlacement(bounds: MMRect(x: 0, y: 0, w: 0, h: 0), imageWidth: 10, imageHeight: 10))

        let zeroMm = device("z", px: (500, 1000), mm: (0, 0), bezel: (0, 0))
        XCTAssertNil(Geometry.imageFrame(deviceId: "z", devices: [zeroMm], imageWidth: 100, imageHeight: 100))
        let zeroMmWithOthers = device("z", px: (500, 1000), mm: (0, 0))
        XCTAssertNil(Geometry.imageFrame(deviceId: "z", devices: [good, zeroMmWithOthers], imageWidth: 100, imageHeight: 100))
        let zeroPx = device("p", px: (0, 0), mm: (50, 100))
        XCTAssertNil(Geometry.imageFrame(deviceId: "p", devices: [zeroPx], imageWidth: 100, imageHeight: 100))
        let zeroScale = device("s", px: (500, 1000), mm: (50, 100), scale: 0)
        XCTAssertNil(Geometry.imageFrame(deviceId: "s", devices: [zeroScale], imageWidth: 100, imageHeight: 100))
        XCTAssertNil(Geometry.imageFrame(deviceId: "missing", devices: [good], imageWidth: 100, imageHeight: 100))
        XCTAssertNil(Geometry.imageFrame(deviceId: "a", devices: [], imageWidth: 100, imageHeight: 100))
    }
}

final class MapLayoutTests: XCTestCase {
    /// B = (-3,-8,99,116) into (0,0,198,300): scale = min(2, 2.586) = 2, drawn 198x232,
    /// offsetX = 0 + 0 + 6 = 6, offsetY = (300-232)/2 + 16 = 50.
    func testFitWidthLimited() {
        let t = MapLayout.fit(bounds: MMRect(x: -3, y: -8, w: 99, h: 116), into: MMRect(x: 0, y: 0, w: 198, h: 300))!
        XCTAssertEqual(t.scale, 2, accuracy: 1e-12)
        XCTAssertEqual(t.offsetX, 6, accuracy: 1e-9)
        XCTAssertEqual(t.offsetY, 50, accuracy: 1e-9)
        XCTAssertEqual(t.viewX(-3), 0, accuracy: 1e-9)
        XCTAssertEqual(t.viewY(-8), 34, accuracy: 1e-9)
        XCTAssertEqual(t.viewX(96), 198, accuracy: 1e-9)
        XCTAssertEqual(t.viewY(108), 266, accuracy: 1e-9)
        XCTAssertEqual(t.rect(MMRect(x: 0, y: 0, w: 50, h: 100)), MMRect(x: 6, y: 50, w: 100, h: 200))
    }

    /// 100x50 mm into an area at (10,20) sized 100x200: scale 1, centred vertically.
    func testFitWithAreaOriginAndRoundTrip() {
        let t = MapLayout.fit(bounds: MMRect(x: 40, y: 40, w: 100, h: 50), into: MMRect(x: 10, y: 20, w: 100, h: 200))!
        XCTAssertEqual(t.scale, 1, accuracy: 1e-12)
        XCTAssertEqual(t.viewX(40), 10, accuracy: 1e-9)
        XCTAssertEqual(t.viewY(40), 95, accuracy: 1e-9)
        XCTAssertEqual(t.worldX(t.viewX(77.5)), 77.5, accuracy: 1e-9)
        XCTAssertEqual(t.worldY(t.viewY(-12.25)), -12.25, accuracy: 1e-9)
    }

    func testFitDegenerate() {
        XCTAssertNil(MapLayout.fit(bounds: MMRect(x: 0, y: 0, w: 0, h: 10), into: MMRect(x: 0, y: 0, w: 10, h: 10)))
        XCTAssertNil(MapLayout.fit(bounds: MMRect(x: 0, y: 0, w: 10, h: 10), into: MMRect(x: 0, y: 0, w: 0, h: 10)))
        XCTAssertNil(MapLayout.fit(bounds: MMRect(x: 0, y: 0, w: .infinity, h: 10), into: MMRect(x: 0, y: 0, w: 10, h: 10)))
    }

    func testHitTest() {
        let big = device("big", order: 1, px: (100, 100), mm: (100, 100))
        let small = device("small", order: 2, px: (100, 100), mm: (20, 20), at: (10, 10))
        let far = device("far", order: 3, px: (100, 100), mm: (20, 20), at: (200, 0))
        let all = [big, small, far]
        XCTAssertEqual(MapLayout.hitTest(x: 50, y: 50, devices: all, slop: 0), "big")
        XCTAssertEqual(MapLayout.hitTest(x: 15, y: 15, devices: all, slop: 0), "small", "smaller device wins on overlap")
        XCTAssertEqual(MapLayout.hitTest(x: 210, y: 10, devices: all, slop: 0), "far")
        XCTAssertNil(MapLayout.hitTest(x: 150, y: 50, devices: all, slop: 0))
        XCTAssertEqual(MapLayout.hitTest(x: 197, y: 10, devices: all, slop: 4), "far", "slop grows the target")
        XCTAssertNil(MapLayout.hitTest(x: 0, y: 0, devices: [], slop: 5))
    }

    func testHitTestTieGoesToHigherOrder() {
        let a = device("a", order: 1, px: (10, 10), mm: (20, 20))
        let b = device("b", order: 2, px: (10, 10), mm: (20, 20))
        XCTAssertEqual(MapLayout.hitTest(x: 5, y: 5, devices: [a, b], slop: 0), "b")
        XCTAssertEqual(MapLayout.hitTest(x: 5, y: 5, devices: [b, a], slop: 0), "b")
    }
}

final class SnappingTests: XCTestCase {
    func testAxisDeltaPicksNearestWithinThreshold() {
        XCTAssertEqual(Snapping.axisDelta(edges: [10, 20], targets: [21.5, 8.8], threshold: 2), -1.2, accuracy: 1e-12)
        XCTAssertEqual(Snapping.axisDelta(edges: [10], targets: [12], threshold: 2), 2, "exactly 2 mm still snaps")
        XCTAssertEqual(Snapping.axisDelta(edges: [10], targets: [12.01], threshold: 2), 0)
        XCTAssertEqual(Snapping.axisDelta(edges: [10], targets: [], threshold: 2), 0)
        XCTAssertEqual(Snapping.axisDelta(edges: [10], targets: [.nan], threshold: 2), 0)
    }

    /// Dragged outer (57.2, 1.5, 34, 68) next to a fixed outer (-3, -8, 56, 116):
    /// left edge 57.2 vs right edge 53 is 4.2 away (no snap); top 1.5 vs -8 no; nothing in y.
    func testNoSnapWhenFar() {
        let d = Snapping.snap(MMRect(x: 57.2, y: 1.5, w: 34, h: 68), to: [MMRect(x: -3, y: -8, w: 56, h: 116)])
        XCTAssertEqual(d.dx, 0)
        XCTAssertEqual(d.dy, 0)
    }

    /// Left edge 54.2 is 1.2 from the other's right edge 53 -> dx = -1.2.
    /// Top -6.5 is 1.5 from the other's top -8 -> dy = -1.5.
    func testSnapLeftToRightAndTopToTop() {
        let d = Snapping.snap(MMRect(x: 54.2, y: -6.5, w: 34, h: 68), to: [MMRect(x: -3, y: -8, w: 56, h: 116)])
        XCTAssertEqual(d.dx, -1.2, accuracy: 1e-12)
        XCTAssertEqual(d.dy, -1.5, accuracy: 1e-12)
    }

    /// Right edge (x + w = 51.5) snaps to the other's right edge 53; bottom 107 snaps to 108.
    func testSnapRightToRightAndBottomToBottom() {
        let d = Snapping.snap(MMRect(x: 17.5, y: 39, w: 34, h: 68), to: [MMRect(x: -3, y: -8, w: 56, h: 116)])
        XCTAssertEqual(d.dx, 1.5, accuracy: 1e-12)
        XCTAssertEqual(d.dy, 1, accuracy: 1e-12)
    }

    func testSnapChoosesClosestAmongSeveral() {
        let others = [MMRect(x: 0, y: 0, w: 10, h: 10), MMRect(x: 11.5, y: 30, w: 10, h: 10)]
        // Left edge at 10.9: 0.9 from the first's right edge (10), 0.6 from the second's left (11.5).
        let d = Snapping.snap(MMRect(x: 10.9, y: 100, w: 5, h: 5), to: others)
        XCTAssertEqual(d.dx, 0.6, accuracy: 1e-12)
        XCTAssertEqual(d.dy, 0)
    }

    func testSnappedPositionUsesOuterRectsAndIgnoresSelf() {
        let a = device("a", px: (500, 1000), mm: (50, 100))                     // outer (-3,-8,56,116)
        let b = device("b", order: 2, px: (240, 480), mm: (60, 120), scale: 0.5, at: (64, 10), bezel: (2, 4))
        // Propose b's screen at (56.2, -2.5): outer left = 54.2 (1.2 from 53), outer top = -6.5 (1.5 from -8).
        let p = Snapping.snappedPosition(device: b, x: 56.2, y: -2.5, others: [a, b])
        XCTAssertEqual(p.x, 55, accuracy: 1e-9)
        XCTAssertEqual(p.y, -4, accuracy: 1e-9)
        // Alone on the wall nothing snaps, even though its own old rect is in the list.
        let q = Snapping.snappedPosition(device: b, x: 64.5, y: 10.5, others: [b])
        XCTAssertEqual(q.x, 64.5)
        XCTAssertEqual(q.y, 10.5)
    }
}
