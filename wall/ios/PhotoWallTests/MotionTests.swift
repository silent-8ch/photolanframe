import XCTest
@testable import PhotoWall

private let B = MMRect(x: -3, y: -8, w: 99, h: 116)

/// Expected numbers come from an independent Python implementation of the spec formulas
/// (PROTOCOL.md "Motion (v3)"), not from the Swift code.
final class MotionTests: XCTestCase {
    func testPoses() {
        // The second column is the zoom the pose had before drift stopped zooming; it is unused.
        let expected: [(UInt64, Double, Double, Double)] = [
            (0, 1.4416305646765977, 0.2721070125699043, 0.5874458779580891),
            (1, 1.6787521420861593, 0.038747391663491726, 0.7110799700021744),
            (2, 1.5414593339664862, 0.2595600727945566, 0.9857777927536517),
            (3, 1.297662637918256, 0.9324193033389747, 0.3646712712943554)
        ]
        for (k, _, cx, cy) in expected {
            let p = Motion.pose(rev: 7, k: k)
            XCTAssertEqual(p.cx, cx, accuracy: 1e-15, "cx \(k)")
            XCTAssertEqual(p.cy, cy, accuracy: 1e-15, "cy \(k)")
        }
    }

    func testPoseIndexWrapsAsUInt32() {
        var p = Motion.pose(rev: 42, k: 119_743_333)
        XCTAssertEqual(p.cx, 0.5574777498841286, accuracy: 1e-15)
        XCTAssertEqual(p.cy, 0.09580409433692694, accuracy: 1e-15)
        // 3k = 6e9 wraps past 2^32.
        p = Motion.pose(rev: 42, k: 2_000_000_000)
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
        XCTAssertEqual(p.cx, 0.15542720211669803, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.6492629239801317, accuracy: 1e-12)
        // tau = 40.5: k = 2, p = 0.7, e = 0.784.
        p = Motion.currentPose(rev: 7, tau: 40.5)
        XCTAssertEqual(p.cx, 0.7870817095413806, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.49883027992956325, accuracy: 1e-12)
        // Exactly on a boundary the pose is pose k; just before it, almost there.
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: 15).cx, Motion.pose(rev: 7, k: 1).cx, accuracy: 1e-12)
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: 14.999).cx, Motion.pose(rev: 7, k: 1).cx, accuracy: 1e-6)
        // Before the start and with bad input: pose 0.
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: -5), Motion.pose(rev: 7, k: 0))
        XCTAssertEqual(Motion.currentPose(rev: 7, tau: .nan), Motion.pose(rev: 7, k: 0))
        XCTAssertTrue(Motion.currentPose(rev: 7, tau: 1e300).cy.isFinite)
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
        XCTAssertEqual(m.cxp, 0.7870817095413806, accuracy: 1e-12)
        XCTAssertEqual(m.cyp, 0.49883027992956325, accuracy: 1e-12)
        XCTAssertEqual(m.theta, -0.009827965250263724, accuracy: 1e-12)
        XCTAssertTrue(m.enabled)
        XCTAssertEqual(Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: false), .off)
        // Before the picture's start: tau = 0 -> pose 0, sway still from wall time.
        let early = Motion.state(rev: 7, at: 2_000_000, wallTimeMs: 1_040_500, enabled: true)
        XCTAssertEqual(early.cxp, Motion.pose(rev: 7, k: 0).cx)
        XCTAssertEqual(early.theta, m.theta)
        XCTAssertEqual(Motion.state(rev: 7, at: 0, wallTimeMs: .nan, enabled: true), .off)
    }

    /// rev 7, tau 40.5, T = 1040.5, B = (-3,-8,99,116), image 2048x1365.
    func testPlacementNumbers() {
        let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: true)
        var p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(), motion: m)!
        XCTAssertEqual(p.s, 0.04607258302788793, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.5122666381400666, accuracy: 1e-10)
        XCTAssertEqual(p.cy, 0.49921017958723657, accuracy: 1e-10)
        XCTAssertEqual(p.theta, m.theta)
        XCTAssertEqual(p.width, 94.35665004111448, accuracy: 1e-9)
        XCTAssertEqual(p.height, 62.889075833067025, accuracy: 1e-9)
        XCTAssertEqual(p.centerX, 46.5)
        XCTAssertEqual(p.centerY, 50)
        // The picture's centre is at B's centre + (dX, dY).
        var centre = Motion.worldPoint(u: 0.5, v: 0.5, placement: p)
        XCTAssertEqual(centre.x, 46.5 - 1.1568948269896908, accuracy: 1e-8)
        XCTAssertEqual(centre.y, 50 + 0.061043763008077484, accuracy: 1e-8)
        p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 1.5, cx: 0.6, cy: 0.45), motion: m)!
        XCTAssertEqual(p.s, 0.0691088745418319, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.6189113275883195, accuracy: 1e-10)
        XCTAssertEqual(p.cy, 0.4907524045413818, accuracy: 1e-10)
        centre = Motion.worldPoint(u: 0.5, v: 0.5, placement: p)
        XCTAssertEqual(centre.x, 46.5 - 16.82072561342031, accuracy: 1e-8)
        XCTAssertEqual(centre.y, 50 + 1.037720059406597, accuracy: 1e-8)
        // Zoomed past B the picture overflows by the same rule; vx clamps to 0.287, vy to 1.
        p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 8, cx: 0, cy: 1), motion: m)!
        XCTAssertEqual(p.s, 0.3685806642231034, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.3110687052320965, accuracy: 1e-10)
        XCTAssertEqual(p.cy, 0.8883818560000918, accuracy: 1e-10)
        // Zoom clamps to 1 … 8.
        XCTAssertEqual(Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 50, cx: 0, cy: 1), motion: m)!.s,
                       0.3685806642231034, accuracy: 1e-12)
        XCTAssertEqual(Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 0.1, cx: 0.5, cy: 0.5), motion: m)!.s,
                       0.04607258302788793, accuracy: 1e-12)
    }

    /// The spec's test vectors, B = (0, 0, 300, 100), drift off.
    func testSpecVectors() {
        let b = MMRect(x: 0, y: 0, w: 300, h: 100)
        let vectors: [(Double, Double, WallView, Double, Double, Double)] = [
            (1000, 1000, WallView(zoom: 1, cx: 0.5, cy: 0.5), 0.1, 0.5, 0.5),
            (1000, 1000, WallView(zoom: 1, cx: 0, cy: 0.5), 0.1, -0.5, 0.5),
            (1000, 1000, WallView(zoom: 1, cx: 1, cy: 0.5), 0.1, 1.5, 0.5),
            (3000, 500, WallView(zoom: 1, cx: 0.5, cy: 0), 0.1, 0.5, 0),
            (1000, 1000, WallView(zoom: 4, cx: 0, cy: 0.25), 0.4, 0.375, 0.3125)
        ]
        for (iw, ih, view, s, cx, cy) in vectors {
            let p = Motion.placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, motion: .off)!
            XCTAssertEqual(p.s, s, accuracy: 1e-12, "\(iw)x\(ih) \(view)")
            XCTAssertEqual(p.cx, cx, accuracy: 1e-12, "\(iw)x\(ih) \(view)")
            XCTAssertEqual(p.cy, cy, accuracy: 1e-12, "\(iw)x\(ih) \(view)")
            XCTAssertEqual(p.theta, 0)
            XCTAssertEqual(p.width, iw * s, accuracy: 1e-9)
            XCTAssertEqual(p.height, ih * s, accuracy: 1e-9)
            XCTAssertEqual(p.centerX, 150)
            XCTAssertEqual(p.centerY, 50)
        }
    }

    /// With drift on the picture is sized to fit at the largest sway angle, whatever the angle is now.
    func testDriftOnScale() {
        let b = MMRect(x: 0, y: 0, w: 300, h: 100)
        XCTAssertEqual(Motion.maxTheta, 4.5 * Double.pi / 180, accuracy: 1e-15)
        for w in [1_000_000.0, 1_007_250, 1_040_500] {
            let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: w, enabled: true)
            let p = Motion.placement(bounds: b, imageWidth: 1000, imageHeight: 1000, view: WallView(), motion: m)!
            XCTAssertEqual(p.s, 0.09299069354730463, accuracy: 1e-15)
            XCTAssertEqual(Motion.placement(bounds: b, imageWidth: 1000, imageHeight: 1000, view: WallView(zoom: 3, cx: 0.2, cy: 0.9), motion: m)!.s,
                           3 * 0.09299069354730463, accuracy: 1e-14)
        }
    }

    /// With drift off the picture fits B exactly, unrotated, and ignores the motion's pose.
    func testDriftOffFitsAndStandsStill() {
        // 1000x2000 over B (99x116): s = 116 / 2000, the picture is 58 x 116 and centred.
        var p = Motion.placement(bounds: B, imageWidth: 1000, imageHeight: 2000, view: WallView(), motion: .off)!
        XCTAssertEqual(p.s, 0.058, accuracy: 1e-12)
        XCTAssertEqual(p.theta, 0)
        XCTAssertEqual(Motion.worldPoint(u: 0, v: 0, placement: p).x, 46.5 - 29, accuracy: 1e-9)
        XCTAssertEqual(Motion.worldPoint(u: 0, v: 0, placement: p).y, -8, accuracy: 1e-9)
        XCTAssertEqual(Motion.worldPoint(u: 1, v: 1, placement: p).x, 46.5 + 29, accuracy: 1e-9)
        XCTAssertEqual(Motion.worldPoint(u: 1, v: 1, placement: p).y, 108, accuracy: 1e-9)
        // 2048x1365, view (3, 0.1, 0.9): s = 3 * 99 / 2048, Rx = 99, Ry = 40.9758…
        p = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 3, cx: 0.1, cy: 0.9), motion: .off)!
        XCTAssertEqual(p.s, 0.14501953125, accuracy: 1e-12)
        XCTAssertEqual(p.cx, 0.23333333333333334, accuracy: 1e-12)
        XCTAssertEqual(p.cy, 0.6655993389326722, accuracy: 1e-12)
        let centre = Motion.worldPoint(u: 0.5, v: 0.5, placement: p)
        XCTAssertEqual(centre.x, 46.5 + 79.2, accuracy: 1e-9)
        XCTAssertEqual(centre.y, 50 - 32.780664062499994, accuracy: 1e-9)
        // A disabled motion's pose and angle are not used.
        let stale = MotionState(cxp: 0.9, cyp: 0.1, theta: 0.05, enabled: false)
        XCTAssertEqual(Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 3, cx: 0.1, cy: 0.9), motion: stale), p)
    }

    /// At zoom 1 with drift on, the rotated picture's bounding box stays inside B, whatever the
    /// pose, the view's pan and the sway.
    func testPictureStaysInsideTheWall() {
        let bounds = [B, MMRect(x: 0, y: 0, w: 300, h: 60), MMRect(x: 5, y: 5, w: 50, h: 50)]
        for b in bounds {
            for rev in [1, 7, 42] {
                for view in [WallView(), WallView(zoom: 1, cx: 0, cy: 1), WallView(zoom: 1, cx: 1, cy: 0.3)] {
                    var w = 1_000_000.0
                    while w < 1_200_000 {
                        let m = Motion.state(rev: rev, at: 1_000_000, wallTimeMs: w, enabled: true)
                        for (iw, ih) in [(2048.0, 1365.0), (900.0, 1600.0), (1000.0, 1000.0), (3000.0, 500.0)] {
                            let p = Motion.placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, motion: m)!
                            for (u, v) in [(0.0, 0.0), (1.0, 0.0), (0.0, 1.0), (1.0, 1.0)] {
                                let q = Motion.worldPoint(u: u, v: v, placement: p)
                                XCTAssertTrue(q.x >= b.x - 1e-9 && q.x <= b.maxX + 1e-9 && q.y >= b.y - 1e-9 && q.y <= b.maxY + 1e-9,
                                              "picture corner (\(u),\(v)) is at (\(q.x),\(q.y)), outside \(b)")
                            }
                        }
                        w += 3_700
                    }
                }
            }
        }
    }

    /// The picture's centre is at B's centre + (dX, dY), with dX = (1 - 2 vx) Rx and dY = (1 - 2 vy) Ry.
    func testPictureCentreIsOffsetFromTheWallCentre() {
        for enabled in [true, false] {
            for view in [WallView(), WallView(zoom: 1.7, cx: 0.2, cy: 0.8), WallView(zoom: 5, cx: 1, cy: 0)] {
                for (iw, ih) in [(2048.0, 1365.0), (900.0, 1600.0)] {
                    let m = Motion.state(rev: 42, at: 1_000_000, wallTimeMs: 1_017_300, enabled: enabled)
                    let p = Motion.placement(bounds: B, imageWidth: iw, imageHeight: ih, view: view, motion: m)!
                    let theta = enabled ? m.theta : 0
                    let s0 = enabled
                        ? min(B.w / (iw * cos(Motion.maxTheta) + ih * sin(Motion.maxTheta)), B.h / (iw * sin(Motion.maxTheta) + ih * cos(Motion.maxTheta)))
                        : min(B.w / iw, B.h / ih)
                    let pw = iw * s0 * view.zoom, ph = ih * s0 * view.zoom
                    let rx = abs(B.w / 2 - (pw * cos(abs(theta)) + ph * sin(abs(theta))) / 2)
                    let ry = abs(B.h / 2 - (pw * sin(abs(theta)) + ph * cos(abs(theta))) / 2)
                    let vx = min(max((enabled ? m.cxp : 0.5) + view.cx - 0.5, 0), 1)
                    let vy = min(max((enabled ? m.cyp : 0.5) + view.cy - 0.5, 0), 1)
                    let centre = Motion.worldPoint(u: 0.5, v: 0.5, placement: p)
                    XCTAssertEqual(centre.x, B.centerX + (1 - 2 * vx) * rx, accuracy: 1e-9)
                    XCTAssertEqual(centre.y, B.centerY + (1 - 2 * vy) * ry, accuracy: 1e-9)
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
                                      motion: MotionState(cxp: .nan, cyp: 0.5, theta: 0, enabled: true)))
        XCTAssertNil(Motion.placement(bounds: MMRect(x: 0, y: 0, w: 0, h: 0), imageWidth: 10, imageHeight: 10, view: WallView(), motion: .off))
    }

    // MARK: Pinch with motion

    /// The anchored picture point lands under the new centroid when nothing clamps.
    func testPinchKeepsTheAnchorUnderTheCentroid() {
        for enabled in [true, false] {
            let m = Motion.state(rev: 7, at: 1_000_000, wallTimeMs: 1_040_500, enabled: enabled)
            let start = WallView(zoom: 2, cx: 0.4, cy: 0.5)
            let before = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: start, motion: m)!
            let anchor = Motion.pictureFraction(atX: 40, y: 30, placement: before)
            let v = Motion.pinch(view: start, motion: m, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                 fromX: 40, fromY: 30, toX: 44, toY: 27, scale: 1.2)
            XCTAssertEqual(v.zoom, 2.4, accuracy: 1e-12)
            XCTAssertTrue(v.cx > 0 && v.cx < 1 && v.cy > 0 && v.cy < 1, "not clamped: \(v)")
            let after = Motion.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: v, motion: m)!
            let landed = Motion.worldPoint(u: anchor.u, v: anchor.v, placement: after)
            XCTAssertEqual(landed.x, 44, accuracy: 1e-6, "drift \(enabled)")
            XCTAssertEqual(landed.y, 27, accuracy: 1e-6, "drift \(enabled)")
        }
    }

    /// Hand-worked, drift off, B = (0,0,300,100), 1000x1000: at zoom 1 the picture spans x 100…200,
    /// so (125, 50) is picture point (0.25, 0.5). At zoom 2 (200 mm wide, Rx = Ry = 50) that point is
    /// at x = 120 when the centre is at 170: dX = 20 -> view.cx = (1 - 20/50) / 2 = 0.3; dY = 0 -> 0.5.
    func testPinchNumbers() {
        let b = MMRect(x: 0, y: 0, w: 300, h: 100)
        let v = Motion.pinch(view: WallView(), motion: .off, bounds: b, imageWidth: 1000, imageHeight: 1000,
                             fromX: 125, fromY: 50, toX: 120, toY: 50, scale: 2)
        XCTAssertEqual(v.zoom, 2, accuracy: 1e-12)
        XCTAssertEqual(v.cx, 0.3, accuracy: 1e-12)
        XCTAssertEqual(v.cy, 0.5, accuracy: 1e-12)
    }

    /// An axis the picture cannot travel along (Rx or Ry = 0) keeps view 0.5.
    func testPinchAxisWithNoRoomKeepsTheCentre() {
        let b = MMRect(x: 0, y: 0, w: 300, h: 100)
        // 3000x500 at zoom 1 is 300 x 50: Rx = 0, Ry = 25. Dragging by (30, 10): cy = (1 - 10/25) / 2 = 0.3.
        var v = Motion.pinch(view: WallView(zoom: 1, cx: 0.2, cy: 0.5), motion: .off, bounds: b, imageWidth: 3000, imageHeight: 500,
                             fromX: 100, fromY: 50, toX: 130, toY: 60, scale: 1)
        XCTAssertEqual(v.zoom, 1)
        XCTAssertEqual(v.cx, 0.5)
        XCTAssertEqual(v.cy, 0.3, accuracy: 1e-12)
        // 1000x1000 at zoom 1 is 100 x 100: Ry = 0, Rx = 100. Dragging by (-40, 20): cx = (1 + 40/100) / 2 = 0.7.
        v = Motion.pinch(view: WallView(zoom: 1, cx: 0.5, cy: 0.9), motion: .off, bounds: b, imageWidth: 1000, imageHeight: 1000,
                         fromX: 150, fromY: 50, toX: 110, toY: 70, scale: 1)
        XCTAssertEqual(v.cx, 0.7, accuracy: 1e-12)
        XCTAssertEqual(v.cy, 0.5)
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
