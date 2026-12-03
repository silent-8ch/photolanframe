import XCTest
@testable import PhotoWall

/// The photo-mode gesture table, fed synthetic touch sequences (world mm, seconds).
final class GestureTests: XCTestCase {
    private typealias A = PhotoGestures.Action

    // MARK: Tap, double tap, long-press

    func testTap() {
        var g = PhotoGestures()
        XCTAssertEqual(g.began(id: 1, x: 20, y: 30, t: 0, ball: nil), [])
        XCTAssertEqual(g.moved(id: 1, x: 21, y: 30.5, t: 0.05), [])
        XCTAssertEqual(g.ended(id: 1, x: 21, y: 30.5, t: 0.12), [A.tap(x: 20, y: 30)])
        XCTAssertNil(g.longPressDeadline)
    }

    func testSlowPressIsNotATap() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 0.3), [], "300 ms is no longer a tap")
        _ = g.began(id: 1, x: 20, y: 30, t: 1, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 1.299), [A.tap(x: 20, y: 30)])
    }

    func testMovingThreeMillimetresIsNotATap() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        _ = g.moved(id: 1, x: 23, y: 30, t: 0.05)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 0.1), [], "moved 3 mm at some point")
        _ = g.began(id: 1, x: 20, y: 30, t: 1, ball: nil)
        _ = g.moved(id: 1, x: 22.9, y: 30, t: 1.05)
        XCTAssertEqual(g.ended(id: 1, x: 22.9, y: 30, t: 1.1), [A.tap(x: 20, y: 30)])
    }

    func testDoubleTap() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 0.08), [A.tap(x: 20, y: 30)])
        _ = g.began(id: 2, x: 22, y: 31, t: 0.25, ball: nil)
        XCTAssertEqual(g.ended(id: 2, x: 22, y: 31, t: 0.33), [A.doubleTap])
        // A third quick tap starts over as a single tap.
        _ = g.began(id: 3, x: 22, y: 31, t: 0.5, ball: nil)
        XCTAssertEqual(g.ended(id: 3, x: 22, y: 31, t: 0.55), [A.tap(x: 22, y: 31)])
    }

    func testTwoTapsTooFarApartInTimeOrSpaceAreTwoTaps() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        _ = g.ended(id: 1, x: 20, y: 30, t: 0.05)
        _ = g.began(id: 1, x: 20, y: 30, t: 0.6, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 0.65), [A.tap(x: 20, y: 30)], "0.6 s later")
        _ = g.began(id: 1, x: 60, y: 30, t: 0.8, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 60, y: 30, t: 0.85), [A.tap(x: 60, y: 30)], "40 mm away")
    }

    func testLongPress() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 10, ball: nil)
        XCTAssertEqual(g.longPressDeadline, 10.8)
        XCTAssertEqual(g.tick(t: 10.79), [])
        _ = g.moved(id: 1, x: 21, y: 31, t: 10.4)
        XCTAssertEqual(g.tick(t: 10.8), [A.longPress])
        XCTAssertNil(g.longPressDeadline)
        XCTAssertEqual(g.tick(t: 11), [], "fires once")
        XCTAssertEqual(g.moved(id: 1, x: 60, y: 31, t: 11.1), [], "no swipe after a long-press")
        XCTAssertEqual(g.ended(id: 1, x: 60, y: 31, t: 11.2), [])
        // The recogniser is usable again afterwards.
        _ = g.began(id: 2, x: 5, y: 5, t: 12, ball: nil)
        XCTAssertEqual(g.ended(id: 2, x: 5, y: 5, t: 12.1), [A.tap(x: 5, y: 5)])
    }

    func testLongPressCancelledByMovement() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        _ = g.moved(id: 1, x: 20, y: 34, t: 0.4)
        XCTAssertNil(g.longPressDeadline)
        XCTAssertEqual(g.tick(t: 1), [])
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 34, t: 1.5), [])
    }

    // MARK: Swipe

    func testSwipeLeftIsNext() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 40, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 32, y: 30.5, t: 0.1), [])
        XCTAssertEqual(g.moved(id: 1, x: 25, y: 31, t: 0.2), [A.swipe(dir: 1)])
        XCTAssertEqual(g.moved(id: 1, x: 5, y: 31, t: 0.3), [], "one nav per swipe")
        XCTAssertEqual(g.ended(id: 1, x: 5, y: 31, t: 0.35), [])
    }

    func testSwipeRightIsPrevious() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 10, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 25, y: 33, t: 0.3), [A.swipe(dir: -1)])
    }

    func testSwipeDetectedOnReleaseToo() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 40, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 0.2), [A.swipe(dir: 1)])
    }

    func testNotASwipe() {
        var g = PhotoGestures()
        // Too short: 14.9 mm.
        _ = g.began(id: 1, x: 40, y: 30, t: 0, ball: nil)
        _ = g.moved(id: 1, x: 25.1, y: 30, t: 0.2)
        XCTAssertEqual(g.ended(id: 1, x: 25.1, y: 30, t: 0.25), [])
        // Too slow: reaches 15 mm only after 600 ms.
        _ = g.began(id: 1, x: 40, y: 30, t: 1, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 20, y: 30, t: 1.61), [])
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 30, t: 1.7), [])
        // Too diagonal: |dx| must exceed 2 |dy|.
        _ = g.began(id: 1, x: 40, y: 30, t: 2, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 20, y: 40, t: 2.2), [])
        XCTAssertEqual(g.ended(id: 1, x: 20, y: 40, t: 2.25), [])
        // Vertical.
        _ = g.began(id: 1, x: 40, y: 30, t: 3, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 40, y: 70, t: 3.2), [])
        XCTAssertEqual(g.ended(id: 1, x: 40, y: 70, t: 3.25), [])
    }

    // MARK: Pinch / two-finger drag

    func testPinchZoomAndPan() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 10, y: 50, t: 0, ball: nil)
        XCTAssertEqual(g.began(id: 2, x: 30, y: 50, t: 0.05, ball: nil), [])
        XCTAssertTrue(g.isPinching)
        XCTAssertNil(g.longPressDeadline)
        // Finger 2 moves out: spread 20 -> 30, centroid (20,50) -> (25,50).
        XCTAssertEqual(g.moved(id: 2, x: 40, y: 50, t: 0.1),
                       [A.pinch(fromX: 20, fromY: 50, toX: 25, toY: 50, scale: 1.5)])
        // Finger 1 moves down: centroid (25,50) -> (25,55), spread 30 -> sqrt(900 + 100).
        XCTAssertEqual(g.moved(id: 1, x: 10, y: 60, t: 0.15),
                       [A.pinch(fromX: 25, fromY: 50, toX: 25, toY: 55, scale: (1000.0).squareRoot() / 30)])
        XCTAssertEqual(g.ended(id: 2, x: 40, y: 50, t: 0.3), [A.pinchEnd])
        XCTAssertFalse(g.isPinching)
        // The remaining finger does nothing more, not even a tap, swipe or long-press.
        XCTAssertEqual(g.moved(id: 1, x: 60, y: 60, t: 0.35), [])
        XCTAssertEqual(g.tick(t: 5), [])
        XCTAssertEqual(g.ended(id: 1, x: 60, y: 60, t: 0.4), [])
        _ = g.began(id: 3, x: 5, y: 5, t: 6, ball: nil)
        XCTAssertEqual(g.ended(id: 3, x: 5, y: 5, t: 6.1), [A.tap(x: 5, y: 5)])
    }

    func testPinchWithFingersTogetherDoesNotExplode() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 10, y: 50, t: 0, ball: nil)
        _ = g.began(id: 2, x: 10.2, y: 50, t: 0.05, ball: nil)
        XCTAssertEqual(g.moved(id: 2, x: 40, y: 50, t: 0.1), [A.pinch(fromX: 10.1, fromY: 50, toX: 25, toY: 50, scale: 1)])
    }

    func testThirdFingerIsIgnored() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 10, y: 50, t: 0, ball: nil)
        _ = g.began(id: 2, x: 30, y: 50, t: 0, ball: nil)
        XCTAssertEqual(g.began(id: 3, x: 70, y: 70, t: 0.1, ball: nil), [])
        XCTAssertEqual(g.moved(id: 3, x: 80, y: 70, t: 0.2), [])
        XCTAssertEqual(g.ended(id: 3, x: 80, y: 70, t: 0.3), [])
        XCTAssertTrue(g.isPinching)
    }

    func testSecondFingerAfterSwipeDoesNotPinch() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 40, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.moved(id: 1, x: 20, y: 30, t: 0.1), [A.swipe(dir: 1)])
        XCTAssertEqual(g.began(id: 2, x: 60, y: 30, t: 0.2, ball: nil), [])
        XCTAssertEqual(g.moved(id: 2, x: 70, y: 30, t: 0.3), [])
        XCTAssertFalse(g.isPinching)
    }

    // MARK: Ball

    func testBallDragAndThrow() {
        var g = PhotoGestures()
        // Starts 10 mm from the ball (grab distance is 12 mm).
        XCTAssertEqual(g.began(id: 1, x: 56, y: 48, t: 0, ball: (x: 50, y: 40)), [A.ballMove(x: 56, y: 48)])
        XCTAssertTrue(g.isDraggingBall)
        XCTAssertNil(g.longPressDeadline)
        XCTAssertEqual(g.moved(id: 1, x: 57, y: 48, t: 0.02), [], "throttled to 15 per second")
        XCTAssertEqual(g.moved(id: 1, x: 60, y: 48, t: 0.07), [A.ballMove(x: 60, y: 48)])
        XCTAssertEqual(g.moved(id: 1, x: 70, y: 46, t: 0.12), [])
        XCTAssertEqual(g.moved(id: 1, x: 80, y: 44, t: 0.17), [A.ballMove(x: 80, y: 44)])
        // Released at t = 0.2 at (86, 43). Samples within the last 100 ms start at t = 0.12 (70, 46):
        // v = (16, -3) / 0.08 = (200, -37.5) mm/s.
        let out = g.ended(id: 1, x: 86, y: 43, t: 0.2)
        XCTAssertEqual(out.count, 1)
        guard case .ballThrow(let x, let y, let vx, let vy)? = out.first else { return XCTFail("no throw") }
        XCTAssertEqual(x, 86)
        XCTAssertEqual(y, 43)
        XCTAssertEqual(vx, 200, accuracy: 1e-9)
        XCTAssertEqual(vy, -37.5, accuracy: 1e-9)
        XCTAssertFalse(g.isDraggingBall)
    }

    func testBallTakesPriorityOverTapAndSwipe() {
        var g = PhotoGestures()
        // A quick touch on the ball is a hold-and-release, not a ripple.
        XCTAssertEqual(g.began(id: 1, x: 50, y: 40, t: 0, ball: (x: 50, y: 40)), [A.ballMove(x: 50, y: 40)])
        XCTAssertEqual(g.ended(id: 1, x: 50, y: 40, t: 0.1), [A.ballThrow(x: 50, y: 40, vx: 0, vy: 0)])
        // A fast horizontal drag from the ball is a throw, not a nav.
        _ = g.began(id: 1, x: 50, y: 40, t: 1, ball: (x: 50, y: 40))
        let moved = g.moved(id: 1, x: 20, y: 40, t: 1.1)
        XCTAssertEqual(moved, [A.ballMove(x: 20, y: 40)])
        guard case .ballThrow(_, _, let vx, _)? = g.ended(id: 1, x: 20, y: 40, t: 1.1).first else { return XCTFail() }
        XCTAssertEqual(vx, -300, accuracy: 1e-6)
    }

    func testTouchAwayFromBallIsNotABallDrag() {
        var g = PhotoGestures()
        XCTAssertEqual(g.began(id: 1, x: 62.1, y: 40, t: 0, ball: (x: 50, y: 40)), [])
        XCTAssertFalse(g.isDraggingBall)
        XCTAssertEqual(g.ended(id: 1, x: 62.1, y: 40, t: 0.1), [A.tap(x: 62.1, y: 40)])
        XCTAssertEqual(g.began(id: 1, x: 62, y: 40, t: 5, ball: (x: 50, y: 40)), [A.ballMove(x: 62, y: 40)], "exactly 12 mm grabs")
    }

    func testThrowAfterHoldingStillHasNoVelocity() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 50, y: 40, t: 0, ball: (x: 50, y: 40))
        _ = g.moved(id: 1, x: 90, y: 40, t: 0.1)
        _ = g.moved(id: 1, x: 90, y: 40, t: 0.5)
        XCTAssertEqual(g.ended(id: 1, x: 90, y: 40, t: 0.9), [A.ballThrow(x: 90, y: 40, vx: 0, vy: 0)])
    }

    func testSecondFingerDuringBallDragIsIgnored() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 50, y: 40, t: 0, ball: (x: 50, y: 40))
        XCTAssertEqual(g.began(id: 2, x: 10, y: 10, t: 0.1, ball: (x: 50, y: 40)), [])
        XCTAssertEqual(g.moved(id: 2, x: 30, y: 10, t: 0.2), [])
        XCTAssertTrue(g.isDraggingBall)
        XCTAssertFalse(g.isPinching)
    }

    // MARK: Cancel and bad input

    func testCancel() {
        var g = PhotoGestures()
        _ = g.began(id: 1, x: 20, y: 30, t: 0, ball: nil)
        XCTAssertEqual(g.cancelled(t: 0.1), [])
        XCTAssertEqual(g.tick(t: 2), [])
        _ = g.began(id: 1, x: 10, y: 50, t: 3, ball: nil)
        _ = g.began(id: 2, x: 30, y: 50, t: 3, ball: nil)
        XCTAssertEqual(g.cancelled(t: 3.1), [A.pinchEnd])
        _ = g.began(id: 1, x: 50, y: 40, t: 4, ball: (x: 50, y: 40))
        _ = g.moved(id: 1, x: 55, y: 40, t: 4.1)
        XCTAssertEqual(g.cancelled(t: 4.2), [A.ballThrow(x: 55, y: 40, vx: 0, vy: 0)])
        _ = g.began(id: 9, x: 5, y: 5, t: 6, ball: nil)
        XCTAssertEqual(g.ended(id: 9, x: 5, y: 5, t: 6.1), [A.tap(x: 5, y: 5)])
    }

    func testNonFiniteInputIsIgnored() {
        var g = PhotoGestures()
        XCTAssertEqual(g.began(id: 1, x: .nan, y: 0, t: 0, ball: nil), [])
        XCTAssertEqual(g.moved(id: 1, x: 5, y: 5, t: 0.1), [])
        XCTAssertEqual(g.ended(id: 1, x: 5, y: 5, t: 0.2), [])
        _ = g.began(id: 2, x: 5, y: 5, t: 1, ball: nil)
        XCTAssertEqual(g.moved(id: 2, x: .infinity, y: 5, t: 1.05), [])
        XCTAssertEqual(g.ended(id: 2, x: 5, y: 5, t: 1.1), [A.tap(x: 5, y: 5)])
    }

    func testUnknownTouchIdsAreIgnored() {
        var g = PhotoGestures()
        XCTAssertEqual(g.moved(id: 7, x: 1, y: 1, t: 0), [])
        XCTAssertEqual(g.ended(id: 7, x: 1, y: 1, t: 0), [])
        XCTAssertEqual(g.tick(t: 100), [])
    }
}

/// Protocol additions for Effects (v2) and GIFs.
final class EffectsProtocolTests: XCTestCase {
    private func state(_ json: String, file: StaticString = #file, line: UInt = #line) -> WallState {
        guard case .state(let s)? = WallProtocol.decode(line: Data(json.utf8)) else {
            XCTFail("not a state", file: file, line: line)
            return WallState()
        }
        return s
    }

    private func object(_ m: FrameMessage) -> [String: Any] {
        let data = WallProtocol.encode(m)
        XCTAssertEqual(data.last, 0x0A)
        return ((try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any]) ?? [:]
    }

    func testOldStyleStateGetsTheDefaults() {
        let s = state("""
        {"type":"state","rev":42,"mode":"photo","brightness":0.6,\
        "image":{"rev":3,"width":2048,"height":1365,"port":47802,"url":"http://x/a.jpg"},\
        "devices":[{"id":"abc","order":1,"online":true,"widthPx":240,"heightPx":432,"widthMm":30.5,"heightMm":54.9}]}
        """)
        XCTAssertEqual(s.view, WallView(zoom: 1, cx: 0.5, cy: 0.5))
        XCTAssertEqual(s.effects, WallEffects(drift: true, transition: .fade, overlay: .none, ball: false))
        XCTAssertEqual(s.tzOffsetMin, 0)
        XCTAssertNil(s.ball)
        XCTAssertEqual(s.image?.at, 0)
        XCTAssertEqual(s.image?.isGif, false)
    }

    func testNewFields() {
        let s = state("""
        {"type":"state","view":{"zoom":2.5,"cx":0.25,"cy":0.75},\
        "effects":{"drift":false,"transition":"wipe","overlay":"fireflies","mood":true,"ball":true},\
        "tzOffsetMin":-420,"ball":{"x":50.0,"y":40.0,"vx":12.5,"vy":-3.0,"at":1796155079788},\
        "image":{"rev":4,"width":320,"height":240,"port":47802,"url":"u","at":1796155081788,"kind":"gif"}}
        """)
        XCTAssertEqual(s.view, WallView(zoom: 2.5, cx: 0.25, cy: 0.75))
        XCTAssertEqual(s.effects, WallEffects(drift: false, transition: .wipe, overlay: .fireflies, ball: true))
        XCTAssertEqual(s.tzOffsetMin, -420)
        XCTAssertEqual(s.ball, WallBall(x: 50, y: 40, vx: 12.5, vy: -3, at: 1796155079788))
        XCTAssertEqual(s.image?.at, 1796155081788)
        XCTAssertEqual(s.image?.isGif, true)
    }

    func testEveryTransitionAndOverlayName() {
        for t in ["fade", "wipe", "none"] {
            XCTAssertEqual(state("{\"type\":\"state\",\"effects\":{\"transition\":\"\(t)\"}}").effects.transition.rawValue, t)
        }
        for o in ["none", "snow", "rain", "fireflies", "sweep"] {
            XCTAssertEqual(state("{\"type\":\"state\",\"effects\":{\"overlay\":\"\(o)\"}}").effects.overlay.rawValue, o)
        }
    }

    func testPartialAndInvalidValuesFallBackToDefaults() {
        var s = state("{\"type\":\"state\",\"view\":{\"zoom\":3},\"effects\":{\"mood\":true},\"ball\":null,\"image\":{\"rev\":1,\"kind\":\"still\"}}")
        XCTAssertEqual(s.view, WallView(zoom: 3, cx: 0.5, cy: 0.5))
        XCTAssertEqual(s.effects, WallEffects(drift: true, transition: .fade, overlay: .none, ball: false))
        XCTAssertNil(s.ball)
        XCTAssertEqual(s.image?.isGif, false)
        s = state("""
        {"type":"state","view":{"zoom":99,"cx":-4,"cy":"x"},"effects":{"drift":"no","transition":"spin","overlay":7,"mood":null},\
        "tzOffsetMin":"late","ball":{"x":"a","y":2},"image":{"rev":1,"at":"soon","kind":"GIF"}}
        """)
        XCTAssertEqual(s.view, WallView(zoom: 8, cx: 0, cy: 0.5))
        XCTAssertEqual(s.effects, WallEffects())
        XCTAssertEqual(s.tzOffsetMin, 0)
        XCTAssertNil(s.ball)
        XCTAssertEqual(s.image?.at, 0)
        XCTAssertEqual(s.image?.isGif, false, "kind is case-sensitive")
        s = state("{\"type\":\"state\",\"view\":[1,2,3],\"effects\":\"all\",\"ball\":7,\"tzOffsetMin\":1e9}")
        XCTAssertEqual(s.view, WallView())
        XCTAssertEqual(s.effects, WallEffects())
        XCTAssertNil(s.ball)
        XCTAssertEqual(s.tzOffsetMin, 1440)
    }

    func testHugeNumbersInNewFieldsStayFinite() {
        let s = state("""
        {"type":"state","view":{"zoom":1e300,"cx":1e300,"cy":-1e300},"tzOffsetMin":-1e300,\
        "ball":{"x":1e308,"y":-1e308,"vx":1e308,"vy":1e308,"at":1e308},"image":{"rev":1,"width":10,"height":10,"at":1e308}}
        """)
        XCTAssertEqual(s.view, WallView(zoom: 8, cx: 1, cy: 0))
        XCTAssertEqual(s.tzOffsetMin, -1440)
        // Whatever comes out of the maths must not crash; non-finite results are filtered by the UI.
        _ = BallMath.position(s.ball!, wallTimeMs: 0)
        XCTAssertEqual(Transition.progress(wallTimeMs: 5, startMs: s.image!.at), 0)
    }

    func testRippleEventAndNav() {
        func decode(_ s: String) -> HostMessage? { return WallProtocol.decode(line: Data(s.utf8)) }
        XCTAssertEqual(decode("{\"type\":\"ripple\",\"x\":12.5,\"y\":-3,\"at\":1796155079788}"), .ripple(x: 12.5, y: -3, at: 1796155079788))
        XCTAssertNil(decode("{\"type\":\"ripple\",\"x\":12.5,\"y\":-3}"))
        XCTAssertNil(decode("{\"type\":\"ripple\",\"x\":\"a\",\"y\":-3,\"at\":5}"))
        XCTAssertNil(decode("{\"type\":\"nav\",\"dir\":1}"), "frames ignore nav")
    }

    func testEncodeSetView() {
        let o = object(.setView(WallView(zoom: 2.5, cx: 0.25, cy: 0.75)))
        XCTAssertEqual(o["type"] as? String, "setView")
        XCTAssertEqual(o["zoom"] as? Double, 2.5)
        XCTAssertEqual(o["cx"] as? Double, 0.25)
        XCTAssertEqual(o["cy"] as? Double, 0.75)
        XCTAssertEqual(o.count, 4)
        XCTAssertEqual(object(.setView(WallView(zoom: .nan, cx: 0.5, cy: 0.5)))["zoom"] as? Double, 0)
    }

    func testEncodeSetEffectsOnlyIncludesGivenFields() {
        var o = object(.setEffects(overlay: .snow))
        XCTAssertEqual(o["type"] as? String, "setEffects")
        XCTAssertEqual(o["overlay"] as? String, "snow")
        XCTAssertEqual(o.count, 2)
        o = object(.setEffects(drift: false))
        XCTAssertEqual(o["drift"] as? Bool, false)
        XCTAssertEqual(o.count, 2)
        XCTAssertTrue(String(decoding: WallProtocol.encode(.setEffects(drift: false)), as: UTF8.self).contains("\"drift\":false"))
        XCTAssertTrue(String(decoding: WallProtocol.encode(.setEffects(ball: true)), as: UTF8.self).contains("\"ball\":true"))
        o = object(.setEffects(drift: true, transition: TransitionKind.none, overlay: OverlayKind.none, ball: false))
        XCTAssertEqual(o["transition"] as? String, "none")
        XCTAssertEqual(o["overlay"] as? String, "none")
        XCTAssertNil(o["mood"])
        XCTAssertEqual(o["ball"] as? Bool, false)
        XCTAssertEqual(o.count, 5)
        XCTAssertEqual(object(.setEffects(transition: .wipe))["transition"] as? String, "wipe")
    }

    func testEncodeRippleNavBallGetState() {
        var o = object(.ripple(x: 12.5, y: -3))
        XCTAssertEqual(o["type"] as? String, "ripple")
        XCTAssertEqual(o["x"] as? Double, 12.5)
        XCTAssertEqual(o["y"] as? Double, -3)
        o = object(.nav(dir: 1))
        XCTAssertEqual(o["type"] as? String, "nav")
        XCTAssertEqual(o["dir"] as? Int, 1)
        XCTAssertEqual(object(.nav(dir: -1))["dir"] as? Int, -1)
        XCTAssertEqual(object(.nav(dir: -7))["dir"] as? Int, -1)
        XCTAssertEqual(object(.nav(dir: 0))["dir"] as? Int, 1)
        o = object(.ballMove(x: 1, y: 2))
        XCTAssertEqual(o["type"] as? String, "ballMove")
        XCTAssertEqual(o.count, 3)
        o = object(.ballThrow(x: 1, y: 2, vx: 300, vy: -40))
        XCTAssertEqual(o["type"] as? String, "ballThrow")
        XCTAssertEqual(o["vx"] as? Double, 300)
        XCTAssertEqual(o["vy"] as? Double, -40)
        XCTAssertEqual(object(.ballThrow(x: 1, y: 2, vx: .infinity, vy: .nan))["vx"] as? Double, 0)
        XCTAssertEqual(String(decoding: WallProtocol.encode(.getState), as: UTF8.self), "{\"type\":\"getState\"}\n")
    }

    func testClockSyncSessionRules() {
        var c = ClockSync()
        c.addPong(t: 0, host: 10_100, nowMonotonicMs: 100, localWallMs: 10_000)   // rtt 100, offset 150
        c.addPong(t: 200, host: 10_300, nowMonotonicMs: 300, localWallMs: 10_000) // rtt 100, offset 350
        XCTAssertEqual(c.offset, 350, "equal rtt: the most recent sample wins")
        c.beginSession()
        XCTAssertEqual(c.offset, 350, "kept across a reconnect until a new sample arrives")
        c.addPong(t: 1000, host: 20_000, nowMonotonicMs: 1500, localWallMs: 10_000) // rtt 500, offset 10250
        XCTAssertEqual(c.samples.count, 1, "old connection's samples are gone")
        XCTAssertEqual(c.offset, 10_250)
        var empty = ClockSync()
        empty.beginSession()
        empty.addPong(t: 0, host: 10_100, nowMonotonicMs: 100, localWallMs: 10_000)
        XCTAssertEqual(empty.offset, 150)
    }
}
