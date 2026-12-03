import XCTest
@testable import PhotoWall

final class TimingTests: XCTestCase {
    func testBackoffSequence() {
        var b = ReconnectBackoff()
        XCTAssertEqual((0..<8).map { _ in b.next() }, [1, 2, 4, 8, 10, 10, 10, 10])
    }

    func testBackoffReset() {
        var b = ReconnectBackoff()
        _ = b.next(); _ = b.next(); _ = b.next()
        b.reset()
        XCTAssertEqual(b.next(), 1)
        XCTAssertEqual(b.next(), 2)
    }

    func testBackoffStaysAtTenForever() {
        var b = ReconnectBackoff()
        for _ in 0..<10_000 { _ = b.next() }
        XCTAssertEqual(b.next(), 10)
    }

    func testThrottleAllowsAtMostTenPerSecond() {
        var t = Throttle(minInterval: 0.1)
        var fired = 0
        var now = 100.0
        for _ in 0..<1000 {     // 1000 events over one second
            if t.shouldFire(now: now) { fired += 1 }
            now += 0.001
        }
        XCTAssertLessThanOrEqual(fired, 10)
        XCTAssertGreaterThanOrEqual(fired, 9)
    }

    func testThrottleEdges() {
        var t = Throttle(minInterval: 0.1)
        XCTAssertTrue(t.shouldFire(now: 5))
        XCTAssertFalse(t.shouldFire(now: 5.05))
        XCTAssertTrue(t.shouldFire(now: 5.125))
        XCTAssertTrue(t.shouldFire(now: 1), "clock going backwards must not block forever")
    }

    func testLivenessPingEveryFiveSeconds() {
        var l = Liveness(now: 100)
        XCTAssertFalse(l.shouldPing(now: 104.9))
        XCTAssertTrue(l.shouldPing(now: 105))
        XCTAssertFalse(l.shouldPing(now: 106))
        XCTAssertTrue(l.shouldPing(now: 110))
    }

    func testLivenessTimeoutAfterFifteenSecondsOfSilence() {
        var l = Liveness(now: 100)
        XCTAssertFalse(l.isTimedOut(now: 114.9))
        XCTAssertTrue(l.isTimedOut(now: 115))
        l.received(now: 114)
        XCTAssertFalse(l.isTimedOut(now: 128.9))
        XCTAssertTrue(l.isTimedOut(now: 129))
    }

    func testStepping() {
        XCTAssertEqual(Stepping.step(1.0, by: 1, step: 0.01, range: Limits.scaleRange), 1.01)
        XCTAssertEqual(Stepping.step(1.0, by: -1, step: 0.01, range: Limits.scaleRange), 0.99)
        XCTAssertEqual(Stepping.step(0.25, by: -1, step: 0.01, range: Limits.scaleRange), 0.25)
        XCTAssertEqual(Stepping.step(4.0, by: 1, step: 0.01, range: Limits.scaleRange), 4.0)
        XCTAssertEqual(Stepping.step(3.0, by: 1, step: 0.5, range: Limits.bezelRange), 3.5)
        XCTAssertEqual(Stepping.step(0.0, by: -1, step: 0.5, range: Limits.bezelRange), 0.0)
        XCTAssertEqual(Stepping.step(50, by: 1, step: 0.5, range: Limits.bezelRange), 50)
        XCTAssertEqual(Stepping.step(0.6, by: 1, step: 0.05, range: Limits.brightnessRange), 0.65)
        XCTAssertEqual(Stepping.step(0.05, by: -1, step: 0.05, range: Limits.brightnessRange), 0.05)
        XCTAssertEqual(Stepping.step(1.0, by: 1, step: 0.05, range: Limits.brightnessRange), 1.0)
        XCTAssertEqual(Stepping.step(.nan, by: 1, step: 0.05, range: Limits.brightnessRange), 0.05)
    }

    func testSteppingSnapsOffGridValuesAndDoesNotDrift() {
        XCTAssertEqual(Stepping.step(1.004, by: 1, step: 0.01, range: Limits.scaleRange), 1.01)
        var v = 0.25
        for _ in 0..<375 { v = Stepping.step(v, by: 1, step: 0.01, range: Limits.scaleRange) }
        XCTAssertEqual(v, 4.0)
        for _ in 0..<100 { v = Stepping.step(v, by: -1, step: 0.01, range: Limits.scaleRange) }
        XCTAssertEqual(v, 3.0)
    }

    func testClamp() {
        XCTAssertEqual(Limits.clamp(5, to: Limits.scaleRange), 4)
        XCTAssertEqual(Limits.clamp(0, to: Limits.brightnessRange), 0.05)
        XCTAssertEqual(Limits.clamp(.infinity, to: Limits.brightnessRange), 0.05)
        XCTAssertEqual(Limits.clamp(0.5, to: Limits.brightnessRange), 0.5)
    }
}

final class ArrangeOverridesTests: XCTestCase {
    private let a = WallDevice(id: "a", widthMm: 50, heightMm: 100, x: 1, y: 2)
    private let b = WallDevice(id: "b", widthMm: 50, heightMm: 100, x: 60, y: 0)

    func testApplyOnlyTouchesOverriddenFields() {
        var o = ArrangeOverrides()
        XCTAssertTrue(o.isEmpty)
        o.setPosition(id: "a", x: 10, y: 20, now: 0)
        o.setScale(id: "b", 1.5, now: 0)
        o.setBezelX(id: "b", 4, now: 0)
        o.setBezelY(id: "b", 9, now: 0)
        let out = o.apply(to: [a, b])
        XCTAssertEqual(out[0].x, 10)
        XCTAssertEqual(out[0].y, 20)
        XCTAssertEqual(out[0].scale, 1.0)
        XCTAssertEqual(out[1].x, 60)
        XCTAssertEqual(out[1].scale, 1.5)
        XCTAssertEqual(out[1].bezelX, 4)
        XCTAssertEqual(out[1].bezelY, 9)
        XCTAssertFalse(o.isEmpty)
    }

    func testExpireDropsOldEntriesButKeepsActiveDrag() {
        var o = ArrangeOverrides()
        o.setPosition(id: "a", x: 10, y: 20, now: 0)
        o.setPosition(id: "b", x: 30, y: 40, now: 0)
        o.expire(now: 0.5)
        XCTAssertEqual(o.apply(to: [a, b]).map { $0.x }, [10, 30])
        o.expire(now: 1.0, keeping: "b")
        XCTAssertEqual(o.apply(to: [a, b]).map { $0.x }, [1, 30])
        o.expire(now: 2.0)
        XCTAssertEqual(o.apply(to: [a, b]), [a, b])
        XCTAssertTrue(o.isEmpty)
    }

    func testBrightnessOverride() {
        var o = ArrangeOverrides()
        XCTAssertEqual(o.brightness(over: 0.6), 0.6)
        o.setBrightness(0.65, now: 10)
        XCTAssertEqual(o.brightness(over: 0.6), 0.65)
        o.expire(now: 10.5)
        XCTAssertEqual(o.brightness(over: 0.6), 0.65)
        o.expire(now: 11)
        XCTAssertEqual(o.brightness(over: 0.6), 0.6)
    }

    func testRemove() {
        var o = ArrangeOverrides()
        o.setScale(id: "a", 2, now: 0)
        o.remove(id: "a")
        XCTAssertEqual(o.apply(to: [a]), [a])
    }

    func testPalette() {
        XCTAssertEqual(Palette.rgb(forOrder: 1), 0xE6194B)
        XCTAssertEqual(Palette.rgb(forOrder: 2), 0x3CB44B)
        XCTAssertEqual(Palette.rgb(forOrder: 10), 0x469990)
        XCTAssertEqual(Palette.rgb(forOrder: 11), 0xE6194B)
        XCTAssertEqual(Palette.rgb(forOrder: 23), 0x4363D8)
        XCTAssertEqual(Palette.rgb(forOrder: 0), 0x469990, "out-of-range orders still map to a colour")
        XCTAssertEqual(Palette.rgb(forOrder: -1), 0xFABED4)
        XCTAssertEqual(Palette.colours.count, 10)
    }
}
