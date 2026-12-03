import XCTest
@testable import PhotoWall

private let B = MMRect(x: -3, y: -8, w: 99, h: 116)

/// Expected numbers come from an independent Python implementation of the spec formulas.
final class MotionTests: XCTestCase {
    func testPoses() {
        let expected: [(UInt64, Double, Double, Double)] = [
            (0, 1.4416305646765977, 0.2721070125699043, 0.5874458779580891),
            (1, 1.6787521420861593, 0.038747391663491726, 0.7110799700021744),
            (2, 1.5414593339664862, 0.2595600727945566, 0.9857777927536517),
            (3, 1.297662637918256, 0.9324193033389747, 0.3646712712943554)
        ]
        for (k, z, cx, cy) in expected {
            let p = Motion.pose(rev: 7, k: k)
            XCTAssertEqual(p.z, z, accuracy: 1e-15, "z \(k)")
            XCTAssertEqual(p.cx, cx, accuracy: 1e-15, "cx \(k)")
            XCTAssertEqual(p.cy, cy, accuracy: 1e-15, "cy \(k)")
            XCTAssertTrue(p.z >= 1.15 && p.z < 2.0)
        }
    }

    func testPoseIndexWrapsAsUInt32() {
        var p = Motion.pose(rev: 42, k: 119_743_333)
        XCTAssertEqual(p.z, 1.8326928785303607, accuracy: 1e-15)
        XCTAssertEqual(p.cx, 0.5574777498841286, accuracy: 1e-15)
        XCTAssertEqual(p.cy, 0.09580409433692694, accuracy: 1e-15)
        // 3k = 6e9 wraps past 2^32.
        p = Motion.pose(rev: 42, k: 2_000_000_000)
        XCTAssertEqual(p.z, 1.7482429121970198, accuracy: 1e-15)
        XCTAssertEqual(p.cx, 0.21370077482424676, accuracy: 1e-15)
        XCTAssertEqual(p.cy, 0.4678477658890188, accuracy: 1e-15)
        _ = Motion.pose(rev: -1, k: UInt64.max)
        _ = Motion.pose(rev: Int.max, k: 0)
    }

    func testCurrentPose() {
        var p = Motion.currentPose(rev: 7, tau: 0)
        XCTAssertEqual(p, Motion.pose(rev: 7, k: 0))
        // tau = 7.5: half-way through the first move, e = 0.5.
        p = Motion.currentPose(rev: 7, tau: 7.5)
        XCTAssertEqual(p.z, 1.5601913533813785, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.15542720211669803, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.6492629239801317, accuracy: 1e-12)
        // tau = 40.5: k = 2, p = 0.7, e = 0.784.
        p = Motion.currentPose(rev: 7, tau: 40.5)
        XCTAssertEqual(p.z, 1.3503227242646738, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.7870817095413806, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.49883027992956325, accuracy: 1e-12)
        // Exactly on a boundary the pose is pose k; just before it, almost there.
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: 15).z, Motion.pose(rev: 7, k: 1).z, accuracy: 1e-12)
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: 14.999).z, Motion.pose(rev: 7, k: 1).z, accuracy: 1e-6)
        // Before the start and with bad input: pose 0.
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: -5), Motion.pose(rev: 7, k: 0))
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: .nan), Motion.pose(rev: 7, k: 0))
        XCTAssertTrue(Motion.currentPose(rev: 7, tau: 1e300).z.isFinite)
        XCTAssertTrue(Motion.currentPose(rev: 7, tau: 1.8e9).cx.isFinite)
    }

    func testDifferentPicturesTakeDifferentPaths() {
        XCTAssertNotEqual(Motion.pose(rev: 7, k: 0), Motion.pose(rev: 8, k: 0))
    }

    func testSway() {
        XCTAssertEqual(Motion.sway(T: 1000.25), 0.019097603941817577, accuracy: 1e-12)
        XCTAssertEqual(Motion.sway(T: 1040.5), -0.009827965250263724, accuracy: 1e-12)
        XCTAssertEqual(Motion.sway(T: 1796150000.123), -0.040329791605517064, accuracy: 1e-6)
        XCTAssertEqual(Motion.sway(T: 0), 1.5 * sin(0.7) * Double.pi / 180, accuracy: 1e-15)
        XCTAssertEqual(Motion.sway(T: .nan), 0)
        var t = 0.0
        while t < 3000 {
            XCTAssertLessThanOrEqual(abs(Motion.sway(T: t)), 4.5 * Double.pi / 180 + 1e-12)
            t += 1.3
        }
    }

    func testStateUsesPictureStartAndWallTime() {
        let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: true)
        XCTAssertEqual(m.zp, 1.3503227242646738, accuracy: 1e-12)
        XCTAssertEqual(m.cxp, 0.7870817095413806, accuracy: 1e-12)
        XCTAssertEqual(m.cyp, 0.49883027992956325, accuracy: 1e-12)
        XCTAssertEqual(m.theta, -0.009827965250263724, accuracy: 1e-12)
        XCTAssertTrue(m.enabled)
        XCTAssertEqual(Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: false), .off)
        // Before the picture's start: tau = 0 -> pose 0, sway still from wall time.
        let early = Motion.state(rev: 7, at: 2_000_000, wallTimeMs: 1_040_500, enabled: true)
        XCTAssertEqual(early.zp, 1.4416305646765977, accuracy: 1e-12)
        XCTAssertEqual(early.theta, m.theta)
        XCTAssertEqual(Motion.state(rev: 7, at: 0, wallTimeMs: .nan, enabled: true), .off)
    }

    /// rev 7, tau 40.5, T = 1040.5, B = (-3,-8,99,116), image 2048x1365.
    func testPlacementNumbers() {
        let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: true)
        XCTAssertEqual(Motion.coverFactor(bounds: B, theta: m.theta), 1.0114671162061253, accuracy: 1e-12)
        var p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(), motion: m)!
        XCTAssertEqual(p.s, 0.11606858292726174, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.7870817095413806, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.49883027992956325, accuracy: 1e-12)
        XCTAssertEqual(p.theta, m.theta)
        XCTAssertEqual(p.width, 2048 * p.s, accuracy: 1e-9)
        XCTAssertEqual(p.height, 1365 * p.s, accuracy: 1e-9)
        XCTAssertEqual(p.centerX, 46.5)
        XCTAssertEqual(p.centerY, 50)
        p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 1.5, cx: 0.6, cy: 0.45), motion: m)!
        XCTAssertEqual(p.s, 0.17410287439089261, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.859582552767363, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.44883027992956326, accuracy: 1e-12)
        // Zoom clamps to 8 before the cover factor; cy clamps to 1 - halfH.
        p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 8, cx: 0, cy: 1), motion: m)!
        XCTAssertEqual(p.s, 0.6876494387100984, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.28708170954138057, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.9376932765067725, accuracy: 1e-12)
    }

    /// With drift off, placement is exactly v2 with drift off, and unrotated.
    func testDriftOffReproducesV2() {
        for view in [WallView(), WallView(zoom: 3, cx: 0.1, cy: 0.9), WallView(zoom: 8, cx: 1, cy: 0)] {
            for (iw, ih) in [(2048.0, 1365.0), (1000.0, 2000.0), (480.0, 320.0)] {
                let v2 = ViewPlacement.placement(bounds: B, imageWidth: iw, imageHeight: ih, view: view, drift: .off)!
                let p = Motion.placement(bounds: B, imageWidth: iw, imageHeight: ih, view: view, motion: .off)!
                XCTAssertEqual(p.theta, 0)
                XCTAssertEqual(p.s, v2.s)
                XCTAssertEqual(p.width, v2.width)
                XCTAssertEqual(p.height, v2.height)
                // Top-left corner of the picture lands where v2 puts it.
                let corner = Motion.worldPoint(u: 0, v: 0, placement: p)
                XCTAssertEqual(corner.x, v2.left, accuracy: 1e-9)
                XCTAssertEqual(corner.y, v2.top, accuracy: 1e-9)
            }
        }
        // The hand-computed v1 case: image 1000x2000 over B -> s 0.099, top-left (-3, -49).
        let p = Motion.placement(bounds: B, imageWidth: 1000, imageHeight: 2000, view: WallView(), motion: .off)!
        XCTAssertEqual(p.s, 0.099, accuracy: 1e-12)
        XCTAssertEqual(Motion.worldPoint(u: 0, v: 0, placement: p).x, -3, accuracy: 1e-9)
        XCTAssertEqual(Motion.worldPoint(u: 0, v: 0, placement: p).y, -49, accuracy: 1e-9)
    }

    /// Whatever the pose, view and sway, every corner of B stays inside the rotated picture.
    func testWallStaysCovered() {
        let bounds = [B, MMRect(x: 0, y: 0, w: 300, h: 60), MMRect(x: 5, y: 5, w: 50, h: 50)]
        for b in bounds {
            for rev in [1, 7, 42] {
                for view in [WallView(), WallView(zoom: 2, cx: 0, cy: 1), WallView(zoom: 8, cx: 1, cy: 0.3)] {
                    var w = 1_000_000.0
                    while w < 1_200_000 {
                        let m = Motion.state(rev: rev, at: 1_000_000, wallTimeMs: w, enabled: true)
                        for (iw, ih) in [(2048.0, 1365.0), (900.0, 1600.0)] {
                            let p = Motion.placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, motion: m)!
                            for (x, y) in [(b.x, b.y), (b.maxX, b.y), (b.x, b.maxY), (b.maxX, b.maxY)] {
                                let f = Motion.pictureFraction(atX: x, y: y, placement: p)
                                XCTAssertTrue(f.u >= -1e-9 && f.u <= 1 + 1e-9 && f.v >= -1e-9 && f.v <= 1 + 1e-9,
                                              "corner (\(x),\(y)) shows picture point (\(f.u),\(f.v))")
                            }
                        }
                        w += 3_700
                    }
                }
            }
        }
    }

    func testRotationIsClockwiseAboutTheCentre() {
        let p = MotionPlacement(s: 1, cx: 0.5, cy: 0.5, theta: Double.pi / 2, width: 100, height: 100, centerX: 10, centerY: 20)
        // The picture's centre stays at B's centre.
        let centre = Motion.worldPoint(u: 0.5, v: 0.5, placement: p)
        XCTAssertEqual(centre.x, 10, accuracy: 1e-9)
        XCTAssertEqual(centre.y, 20, accuracy: 1e-9)
        // A point 50 mm to the right of the centre ends up 50 mm below it (y points down): clockwise.
        let right = Motion.worldPoint(u: 1, v: 0.5, placement: p)
        XCTAssertEqual(right.x, 10, accuracy: 1e-9)
        XCTAssertEqual(right.y, 70, accuracy: 1e-9)
        let back = Motion.pictureFraction(atX: right.x, y: right.y, placement: p)
        XCTAssertEqual(back.u, 1, accuracy: 1e-9)
        XCTAssertEqual(back.v, 0.5, accuracy: 1e-9)
    }

    func testDegenerateInput() {
        let m = Motion.state(rev: 7, at: 0, wallTimeMs: 1_040_500, enabled: true)
        XCTAssertNil(Motion.placement(bounds: MMRect(x: 0, y: 0, w: 0, h: 0), imageWidth: 10, imageHeight: 10, view: WallView(), motion: m))
        XCTAssertNil(Motion.placement(bounds: B, imageWidth: 0, imageHeight: 10, view: WallView(), motion: m))
        XCTAssertNil(Motion.placement(bounds: B, imageWidth: 10, imageHeight: 10, view: WallView(zoom: .nan, cx: 0.5, cy: 0.5), motion: m))
        XCTAssertNil(Motion.placement(bounds: B, imageWidth: 10, imageHeight: 10, view: WallView(),
                                      motion: MotionState(zp: .nan, cxp: 0.5, cyp: 0.5, theta: 0, enabled: true)))
        XCTAssertNil(Motion.placement(bounds: MMRect(x: 0, y: 0, w: 0, h: 0), imageWidth: 10, imageHeight: 10, view: WallView(), motion: .off))
    }

    // MARK: Pinch with motion

    func testPinchKeepsTheAnchorUnderTheCentroid() {
        let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: true)
        let start = WallView(zoom: 2, cx: 0.4, cy: 0.5)
        let before = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: start, motion: m)!
        let anchor = Motion.pictureFraction(atX: 40, y: 30, placement: before)
        let v = Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                             fromX: 40, fromY: 30, toX: 44, toY: 27, scale: 1.2)
        XCTAssertEqual(v.zoom, 2.4, accuracy: 1e-12)
        let after = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: v, motion: m)!
        let landed = Motion.worldPoint(u: anchor.u, v: anchor.v, placement: after)
        XCTAssertEqual(landed.x, 44, accuracy: 1e-6)
        XCTAssertEqual(landed.y, 27, accuracy: 1e-6)
    }

    func testPinchWithMotionOffIsTheV2Pinch() {
        let start = WallView(zoom: 2, cx: 0.5, cy: 0.5)
        let a = Motion.pinch(view: start, motion: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                             fromX: 40, fromY: 30, toX: 46, toY: 26, scale: 1.25)
        let b = ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                    fromX: 40, fromY: 30, toX: 46, toY: 26, scale: 1.25)
        XCTAssertEqual(a, b)
    }

    func testPinchClampsAndSurvivesBadInput() {
        let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: true)
        let start = WallView(zoom: 7, cx: 0.5, cy: 0.5)
        XCTAssertEqual(Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                    fromX: 0, fromY: 0, toX: 0, toY: 0, scale: 100).zoom, 8)
        XCTAssertEqual(Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                    fromX: 0, fromY: 0, toX: 0, toY: 0, scale: 0.001).zoom, 1)
        let far = Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                               fromX: 0, fromY: 0, toX: 1e7, toY: -1e7, scale: 1)
        XCTAssertTrue(far.cx >= 0 && far.cx <= 1 && far.cy >= 0 && far.cy <= 1)
        for bad in [Double.nan, .infinity, 0, -1] {
            XCTAssertEqual(Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                        fromX: 0, fromY: 0, toX: 1, toY: 1, scale: bad), start)
        }
    }
}
