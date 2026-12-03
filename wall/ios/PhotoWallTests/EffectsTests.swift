import XCTest
@testable import PhotoWall

private let B = MMRect(x: -3, y: -8, w: 99, h: 116)
private let T1 = 1000.25
private let T2 = 1796150000.123

/// Expected numbers come from an independent Python implementation of the spec formulas.
final class PlacementTests: XCTestCase {
    func testDriftValues() {
        let d = Drift.values(T: T1, enabled: true)
        XCTAssertEqual(d.zoom, 1.1740336983714166, accuracy: 1e-12)
        XCTAssertEqual(d.x, -0.04513014804646058, accuracy: 1e-12)
        XCTAssertEqual(d.y, -0.00425892829410133, accuracy: 1e-12)
        let e = Drift.values(T: T2, enabled: true)
        XCTAssertEqual(e.zoom, 1.1742805771197988, accuracy: 1e-7)
        XCTAssertEqual(e.x, -0.05742778973475082, accuracy: 1e-7)
        XCTAssertEqual(e.y, 0.048498647516926854, accuracy: 1e-7)
        XCTAssertEqual(Drift.values(T: T1, enabled: false), DriftValues(zoom: 1, x: 0, y: 0))
        XCTAssertEqual(Drift.values(T: .nan, enabled: true), .off)
    }

    func testDriftStaysInItsEnvelope() {
        var t = 0.0
        while t < 2000 {
            let d = Drift.values(T: t, enabled: true)
            XCTAssertTrue(d.zoom >= 1.02 - 1e-12 && d.zoom <= 1.18 + 1e-12)
            XCTAssertTrue(abs(d.x) <= 0.06 + 1e-12 && abs(d.y) <= 0.06 + 1e-12)
            t += 3.7
        }
    }

    /// With the default view and drift off the new formulas give the old cover placement.
    func testDefaultsWithDriftOffReproduceCover() {
        let cases: [(MMRect, Double, Double)] = [
            (B, 2048, 1365), (B, 1000, 2000), (B, 800, 800), (MMRect(x: 10, y: 20, w: 80, h: 160), 800, 800),
            (MMRect(x: -3, y: -8, w: 56, h: 116), 2000, 1000), (MMRect(x: 0, y: 0, w: 49.865, h: 88.51), 640, 1136)
        ]
        for (b, iw, ih) in cases {
            let old = Geometry.imagePlacement(bounds: b, imageWidth: iw, imageHeight: ih)!
            let new = ViewPlacement.placement(bounds: b, imageWidth: iw, imageHeight: ih, view: WallView(), drift: .off)!
            XCTAssertEqual(new.s, old.s)
            XCTAssertEqual(new.left, old.left, accuracy: 1e-9)
            XCTAssertEqual(new.top, old.top, accuracy: 1e-9)
            XCTAssertEqual(new.width, old.width)
            XCTAssertEqual(new.height, old.height)
        }
        // And the hand-computed case from the v1 tests: B = (-3,-8,99,116), image 1000x2000 -> s 0.099, (-3, -49).
        let p = ViewPlacement.placement(bounds: B, imageWidth: 1000, imageHeight: 2000, view: WallView(), drift: .off)!
        XCTAssertEqual(p.s, 0.099, accuracy: 1e-12)
        XCTAssertEqual(p.left, -3, accuracy: 1e-9)
        XCTAssertEqual(p.top, -49, accuracy: 1e-9)
    }

    func testPlacementWithDrift() {
        var p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(), drift: Drift.values(T: T1, enabled: true))!
        XCTAssertEqual(p.left, -46.44435250691228, accuracy: 1e-9)
        XCTAssertEqual(p.top, -17.51393996654035, accuracy: 1e-9)
        XCTAssertEqual(p.s, 0.09977136191288229, accuracy: 1e-12)
        p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 2, cx: 0.3, cy: 0.8), drift: Drift.values(T: T1, enabled: true))!
        XCTAssertEqual(p.left, -57.6560053347914, accuracy: 1e-9)
        XCTAssertEqual(p.top, -164.37581802216866, accuracy: 1e-9)
        XCTAssertEqual(p.s, 0.19954272382576457, accuracy: 1e-12)
        p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 2, cx: 0.3, cy: 0.8), drift: Drift.values(T: T2, enabled: true))!
        XCTAssertEqual(p.left, -52.65125345108578, accuracy: 1e-4)
        XCTAssertEqual(p.top, -164.43309389179336, accuracy: 1e-4)
    }

    /// Zoom 3, centre (0.1, 0.9), drift off, image 2048x1365 over B:
    /// cover = max(99/2048, 116/1365) = 0.0849817; s = 0.2549451; picture = 522.13 x 348 mm.
    /// halfW = 99 / (2 * 522.13) = 0.0948, halfH = 116 / 696 = 1/6 -> cx 0.1 stays, cy clamps to 5/6.
    /// imgLeft = 46.5 - 0.1 * 522.13 = -5.7127; imgTop = 50 - 5/6 * 348 = -240.
    func testViewAndClamping() {
        var p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 3, cx: 0.1, cy: 0.9), drift: .off)!
        XCTAssertEqual(p.s, 0.2549450549450549, accuracy: 1e-12)
        XCTAssertEqual(p.left, -5.712747252747249, accuracy: 1e-9)
        XCTAssertEqual(p.top, -240, accuracy: 1e-9)
        // Centre in the corner: both clamp, the picture's edges meet B's edges.
        p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 3, cx: 0, cy: 1), drift: .off)!
        XCTAssertEqual(p.left, -3, accuracy: 1e-9)
        XCTAssertEqual(p.top, -240, accuracy: 1e-9)
        XCTAssertEqual(p.top + p.height, B.maxY, accuracy: 1e-9)
    }

    func testZoomIsClampedToOneAndEight() {
        let cover = max(99.0 / 2048, 116.0 / 1365)
        var p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 0.2, cx: 0.5, cy: 0.5), drift: .off)!
        XCTAssertEqual(p.s, cover, accuracy: 1e-15)
        p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: WallView(zoom: 8, cx: 0.5, cy: 0.5), drift: DriftValues(zoom: 1.18, x: 0, y: 0))!
        XCTAssertEqual(p.s, cover * 8, accuracy: 1e-15)
    }

    func testPictureAlwaysCoversBounds() {
        for zoom in [1.0, 1.5, 4, 8] {
            for cx in [0.0, 0.2, 0.5, 1.0] {
                for cy in [0.0, 0.5, 0.97] {
                    for t in [0.0, 17, 333.3, T2] {
                        let p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365,
                                                        view: WallView(zoom: zoom, cx: cx, cy: cy), drift: Drift.values(T: t, enabled: true))!
                        XCTAssertLessThanOrEqual(p.left, B.x + 1e-6)
                        XCTAssertLessThanOrEqual(p.top, B.y + 1e-6)
                        XCTAssertGreaterThanOrEqual(p.left + p.width, B.maxX - 1e-6)
                        XCTAssertGreaterThanOrEqual(p.top + p.height, B.maxY - 1e-6)
                    }
                }
            }
        }
    }

    func testDegenerateInputGivesNil() {
        XCTAssertNil(ViewPlacement.placement(bounds: MMRect(x: 0, y: 0, w: 0, h: 0), imageWidth: 10, imageHeight: 10, view: WallView(), drift: .off))
        XCTAssertNil(ViewPlacement.placement(bounds: B, imageWidth: 0, imageHeight: 10, view: WallView(), drift: .off))
        XCTAssertNil(ViewPlacement.placement(bounds: B, imageWidth: 10, imageHeight: 10, view: WallView(zoom: .nan, cx: 0.5, cy: 0.5), drift: .off))
        XCTAssertNil(ViewPlacement.placement(bounds: MMRect(x: 0, y: 0, w: .infinity, h: 5), imageWidth: 10, imageHeight: 10, view: WallView(), drift: .off))
        XCTAssertNil(ViewPlacement.placement(bounds: B, imageWidth: 10, imageHeight: 10, view: WallView(), drift: DriftValues(zoom: .nan, x: 0, y: 0)))
    }

    func testFrameInDevicePixels() {
        let d = WallDevice(id: "b", widthPx: 240, heightPx: 480, widthMm: 60, heightMm: 120, scale: 0.5, x: 64, y: 10)
        let p = ViewPlacement.placement(bounds: B, imageWidth: 1000, imageHeight: 2000, view: WallView(), drift: .off)!
        let f = ViewPlacement.frame(for: d, placement: p)!
        XCTAssertEqual(f.x, -536, accuracy: 1e-6)
        XCTAssertEqual(f.y, -472, accuracy: 1e-6)
        XCTAssertEqual(f.w, 792, accuracy: 1e-6)
        XCTAssertEqual(f.h, 1584, accuracy: 1e-6)
        XCTAssertNil(ViewPlacement.frame(for: WallDevice(id: "z"), placement: p))
    }

    func testViewClamped() {
        XCTAssertEqual(WallView(zoom: 20, cx: -1, cy: 2).clamped(), WallView(zoom: 8, cx: 0, cy: 1))
        XCTAssertEqual(WallView(zoom: 0, cx: 0.25, cy: 0.75).clamped(), WallView(zoom: 1, cx: 0.25, cy: 0.75))
        XCTAssertEqual(WallView(zoom: .nan, cx: .infinity, cy: -.infinity).clamped(), WallView())
    }

    // MARK: Easing

    /// dt = 0.12 s -> factor 1 - 1/e = 0.6321205588: zoom 1 -> 2 gives 1.6321205588.
    func testEaseStep() {
        let v = ViewPlacement.ease(WallView(), toward: WallView(zoom: 2, cx: 0.7, cy: 0.1), dt: 0.12)
        XCTAssertEqual(v.zoom, 1.6321205588285577, accuracy: 1e-12)
        XCTAssertEqual(v.cx, 0.5 + 0.2 * 0.6321205588285577, accuracy: 1e-12)
        XCTAssertEqual(v.cy, 0.5 - 0.4 * 0.6321205588285577, accuracy: 1e-12)
        XCTAssertEqual(ViewPlacement.ease(WallView(), toward: WallView(zoom: 2, cx: 0.7, cy: 0.1), dt: 0), WallView())
        XCTAssertEqual(ViewPlacement.ease(WallView(), toward: WallView(zoom: 2, cx: 0.7, cy: 0.1), dt: -1), WallView())
    }

    func testEaseConvergesAndSnaps() {
        var v = WallView()
        let target = WallView(zoom: 4, cx: 0.2, cy: 0.9)
        var steps = 0
        while v != target && steps < 1000 {
            v = ViewPlacement.ease(v, toward: target, dt: 1.0 / 30)
            steps += 1
        }
        XCTAssertEqual(v, target)
        XCTAssertLessThan(steps, 60)
        XCTAssertTrue(ViewPlacement.isSettled(target, target))
    }

    // MARK: Pinch

    private func picturePoint(_ x: Double, _ y: Double, view: WallView, drift: DriftValues) -> (Double, Double) {
        let p = ViewPlacement.placement(bounds: B, imageWidth: 2048, imageHeight: 1365, view: view, drift: drift)!
        return ((x - p.left) / p.width, (y - p.top) / p.height)
    }

    func testPinchKeepsThePointUnderTheCentroid() {
        for drift in [DriftValues.off, Drift.values(T: T1, enabled: true)] {
            let start = WallView(zoom: 2, cx: 0.5, cy: 0.5)
            let before = picturePoint(40, 30, view: start, drift: drift)
            let v = ViewPlacement.pinch(view: start, drift: drift, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                        fromX: 40, fromY: 30, toX: 46, toY: 26, scale: 1.25)
            XCTAssertEqual(v.zoom, 2.5, accuracy: 1e-12)
            let after = picturePoint(46, 26, view: v, drift: drift)
            XCTAssertEqual(after.0, before.0, accuracy: 1e-9)
            XCTAssertEqual(after.1, before.1, accuracy: 1e-9)
        }
    }

    /// Pure pan at zoom 2, drift off: moving the fingers 10 mm right moves the centre left by
    /// 10 / (iw * s) = 10 / (2048 * 2 * 116/1365) = 0.028729.
    func testPanOnly() {
        let v = ViewPlacement.pinch(view: WallView(zoom: 2, cx: 0.5, cy: 0.5), drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                    fromX: 20, fromY: 20, toX: 30, toY: 20, scale: 1)
        XCTAssertEqual(v.zoom, 2)
        XCTAssertEqual(v.cx, 0.5 - 10 / (2048 * 2 * 116.0 / 1365), accuracy: 1e-12)
        XCTAssertEqual(v.cy, 0.5, accuracy: 1e-12)
    }

    func testPinchClampsAndSurvivesBadInput() {
        let start = WallView(zoom: 7, cx: 0.5, cy: 0.5)
        XCTAssertEqual(ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                           fromX: 0, fromY: 0, toX: 0, toY: 0, scale: 100).zoom, 8)
        XCTAssertEqual(ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                           fromX: 0, fromY: 0, toX: 0, toY: 0, scale: 0.0001).zoom, 1)
        let far = ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                      fromX: 0, fromY: 0, toX: 1e7, toY: -1e7, scale: 1)
        XCTAssertEqual(far.cx, 0)
        XCTAssertEqual(far.cy, 1)
        for bad in [Double.nan, .infinity, 0, -1] {
            XCTAssertEqual(ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 2048, imageHeight: 1365,
                                               fromX: 0, fromY: 0, toX: 1, toY: 1, scale: bad), start)
        }
        XCTAssertEqual(ViewPlacement.pinch(view: start, drift: .off, bounds: B, imageWidth: 0, imageHeight: 0,
                                           fromX: 0, fromY: 0, toX: 1, toY: 1, scale: 1.1), start)
    }
}

final class TransitionTests: XCTestCase {
    func testProgress() {
        XCTAssertEqual(Transition.progress(wallTimeMs: 1000, startMs: 2000), 0)
        XCTAssertEqual(Transition.progress(wallTimeMs: 2000, startMs: 2000), 0)
        XCTAssertEqual(Transition.progress(wallTimeMs: 2750, startMs: 2000), 0.5)
        XCTAssertEqual(Transition.progress(wallTimeMs: 3500, startMs: 2000), 1)
        XCTAssertEqual(Transition.progress(wallTimeMs: 9e12, startMs: 2000), 1)
        XCTAssertEqual(Transition.progress(wallTimeMs: .nan, startMs: 2000), 1)
        XCTAssertEqual(Transition.duration, 1500)
    }

    /// F = 0.15 * 99 = 14.85. p = 0: xe = -17.85 (new picture invisible everywhere in B).
    /// p = 0.5: xe = -17.85 + 0.5 * 113.85 = 39.075. p = 1: xe = 96 = B.right.
    func testWipe() {
        var e = Transition.wipeEdge(bounds: B, progress: 0)
        XCTAssertEqual(e.f, 14.85, accuracy: 1e-12)
        XCTAssertEqual(e.xe, -17.85, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: B.x, xe: e.xe, f: e.f), 0, accuracy: 1e-12)
        e = Transition.wipeEdge(bounds: B, progress: 0.5)
        XCTAssertEqual(e.xe, 39.075, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: 0, xe: e.xe, f: e.f), 1)
        XCTAssertEqual(Transition.wipeAlpha(x: 39.075, xe: e.xe, f: e.f), 1, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: 39.075 + 7.425, xe: e.xe, f: e.f), 0.5, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: 39.075 + 14.85, xe: e.xe, f: e.f), 0, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: 90, xe: e.xe, f: e.f), 0)
        e = Transition.wipeEdge(bounds: B, progress: 1)
        XCTAssertEqual(e.xe, 96, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: B.maxX, xe: e.xe, f: e.f), 1, accuracy: 1e-12)
        XCTAssertEqual(Transition.wipeAlpha(x: 1, xe: 2, f: 0), 1)
        XCTAssertEqual(Transition.wipeAlpha(x: 3, xe: 2, f: 0), 0)
    }
}

final class OverlayTests: XCTestCase {
    func testCounts() {
        // 99 * 116 = 11484: / 150 = 76.56 -> 77; / 120 = 95.7 -> 96; / 600 = 19.14 -> 19 -> clamped to 20.
        XCTAssertEqual(Overlay.count(bounds: B, area: Overlay.snowArea), 77)
        XCTAssertEqual(Overlay.count(bounds: B, area: Overlay.rainArea), 96)
        XCTAssertEqual(Overlay.count(bounds: B, area: Overlay.fireflyArea), 20)
        XCTAssertEqual(Overlay.count(bounds: MMRect(x: 0, y: 0, w: 10, h: 10), area: 150), 20)
        XCTAssertEqual(Overlay.count(bounds: MMRect(x: 0, y: 0, w: 1000, h: 1000), area: 150), 400)
        XCTAssertEqual(Overlay.count(bounds: MMRect(x: 0, y: 0, w: 1e200, h: 1e200), area: 150), 400)
        XCTAssertEqual(Overlay.count(bounds: MMRect(x: 0, y: 0, w: .nan, h: 1), area: 150), 20)
        // 0.5 rounds up: 75 * 2 / 150... choose w*h/A = 20.5 exactly -> 21.
        XCTAssertEqual(Overlay.count(bounds: MMRect(x: 0, y: 0, w: 61.5, h: 50), area: 150), 21)
        XCTAssertEqual(Overlay.area(for: .snow), 150)
        XCTAssertEqual(Overlay.area(for: .rain), 120)
        XCTAssertEqual(Overlay.area(for: .fireflies), 600)
        XCTAssertNil(Overlay.area(for: .sweep))
        XCTAssertNil(Overlay.area(for: .none))
    }

    func testSnow() {
        let expected: [(Int, Double, Double, Double)] = [
            (0, 7.64551910070865, 86.13312695084525, 0.6),
            (7, 58.92278350257173, 20.36196487343164, 1.0117137383669614),
            (123, -1.9906904818928295, 17.0876677134334, 1.4686496062204242)
        ]
        for (i, x, y, r) in expected {
            let s = Overlay.snow(i, bounds: B, T: T1)
            XCTAssertEqual(s.x, x, accuracy: 1e-9, "x \(i)")
            XCTAssertEqual(s.y, y, accuracy: 1e-9, "y \(i)")
            XCTAssertEqual(s.r, r, accuracy: 1e-12, "r \(i)")
        }
        let late = Overlay.snow(7, bounds: B, T: T2)
        XCTAssertEqual(late.x, 73.96529815011307, accuracy: 1e-3)
        XCTAssertEqual(late.y, 16.36300351034212, accuracy: 1e-3)
    }

    func testSnowStaysInItsBand() {
        for i in 0..<77 {
            for t in [0.0, 1.5, 99.9, T1] {
                let s = Overlay.snow(i, bounds: B, T: t)
                XCTAssertGreaterThanOrEqual(s.y, B.y - s.r - 1e-9)
                XCTAssertLessThan(s.y, B.maxY + s.r + 1e-9)
                XCTAssertTrue(s.r >= 0.6 && s.r < 1.8)
                XCTAssertTrue(s.x >= B.x - 12 && s.x <= B.maxX + 12)
            }
        }
    }

    func testRain() {
        let expected: [(Int, Double, Double, Double)] = [
            (0, 51.95627766321413, -0.04943189780897228, 6.0),
            (7, 59.586657833083535, 36.29001090777226, 8.058568691834807),
            (95, 16.758152784890694, -5.598426312671847, 11.636695441324264)
        ]
        for (i, x, y, len) in expected {
            let r = Overlay.rain(i, bounds: B, T: T1)
            XCTAssertEqual(r.x, x, accuracy: 1e-9, "x \(i)")
            XCTAssertEqual(r.y, y, accuracy: 1e-8, "y \(i)")
            XCTAssertEqual(r.len, len, accuracy: 1e-12, "len \(i)")
        }
        let late = Overlay.rain(7, bounds: B, T: T2)
        XCTAssertEqual(late.y, 11.771207334466506, accuracy: 0.05)
    }

    func testFireflies() {
        let expected: [(Int, Double, Double, Double)] = [
            (0, 81.4743781364298, 10.670129026658934, 0.29750908963682177),
            (7, 88.54365054757247, 29.294440721807604, 0.8939304683860734),
            (19, 15.449860288694769, 13.680019969729855, 0.6635670093330325)
        ]
        for (i, x, y, a) in expected {
            let f = Overlay.firefly(i, bounds: B, T: T1)
            XCTAssertEqual(f.x, x, accuracy: 1e-9, "x \(i)")
            XCTAssertEqual(f.y, y, accuracy: 1e-9, "y \(i)")
            XCTAssertEqual(f.alpha, a, accuracy: 1e-9, "alpha \(i)")
            XCTAssertTrue(f.alpha >= 0.15 - 1e-12 && f.alpha <= 1 + 1e-12)
            XCTAssertTrue(B.contains(x: f.x, y: f.y))
        }
    }

    /// S = 99 + 58 = 157, Wd = 39.25. At T = 7 (half a period): c = -39.25 + 0.5 * 235.5 = 78.5 = S / 2.
    func testSweep() {
        let s = Overlay.sweep(bounds: B, T: 7)
        XCTAssertEqual(s.s, 157, accuracy: 1e-12)
        XCTAssertEqual(s.wd, 39.25, accuracy: 1e-12)
        XCTAssertEqual(s.c, 78.5, accuracy: 1e-9)
        XCTAssertEqual(Overlay.sweep(bounds: B, T: 0).c, -39.25, accuracy: 1e-12)
        XCTAssertEqual(Overlay.sweep(bounds: B, T: T1).c, 65.8839285714281, accuracy: 1e-8)
        // On the band's centre line a = c: world (-3 + 78.5, -8) and (-3 + 28.5, -8 + 100).
        XCTAssertEqual(Overlay.sweepAlpha(x: 75.5, y: -8, bounds: B, T: 7), 0.35, accuracy: 1e-12)
        XCTAssertEqual(Overlay.sweepAlpha(x: 25.5, y: 92, bounds: B, T: 7), 0.35, accuracy: 1e-12)
        // Half-way to the band edge (|a - c| = Wd / 4) and at / beyond the edge.
        XCTAssertEqual(Overlay.sweepAlpha(x: 75.5 + 9.8125, y: -8, bounds: B, T: 7), 0.175, accuracy: 1e-12)
        XCTAssertEqual(Overlay.sweepAlpha(x: 75.5 + 19.625, y: -8, bounds: B, T: 7), 0, accuracy: 1e-12)
        XCTAssertEqual(Overlay.sweepAlpha(x: -3, y: -8, bounds: B, T: 7), 0)
        // At T = 0 the band is wholly before the wall's top-left corner.
        XCTAssertEqual(Overlay.sweepAlpha(x: -3, y: -8, bounds: B, T: 0), 0)
    }
}
