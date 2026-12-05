import XCTest
@testable import PhotoWall

final class ClockTests: XCTestCase {
    private func state(_ json: String, file: StaticString = #file, line: UInt = #line) -> WallState {
        guard case .state(let s)? = WallProtocol.decode(line: Data(json.utf8)) else {
            XCTFail("not a state", file: file, line: line)
            return WallState()
        }
        return s
    }

    private func assertRect(_ r: MMRect, _ x: Double, _ y: Double, _ w: Double, _ h: Double,
                            file: StaticString = #file, line: UInt = #line) {
        XCTAssertEqual(r.x, x, accuracy: 1e-9, file: file, line: line)
        XCTAssertEqual(r.y, y, accuracy: 1e-9, file: file, line: line)
        XCTAssertEqual(r.w, w, accuracy: 1e-9, file: file, line: line)
        XCTAssertEqual(r.h, h, accuracy: 1e-9, file: file, line: line)
    }

    // MARK: State

    func testStateWithoutClock() {
        let s = state("{\"type\":\"state\",\"effects\":{\"ball\":true}}")
        XCTAssertFalse(s.effects.clock)
        XCTAssertNil(s.clock)
        XCTAssertFalse(state("{\"type\":\"state\"}").effects.clock)
        XCTAssertNil(state("{\"type\":\"state\",\"effects\":{\"clock\":true},\"clock\":null}").clock)
        XCTAssertFalse(state("{\"type\":\"state\",\"effects\":{\"clock\":\"yes\"}}").effects.clock)
    }

    func testStateWithClock() {
        let s = state("{\"type\":\"state\",\"effects\":{\"clock\":true},"
            + "\"clock\":{\"x\":50.0,\"y\":40.0,\"vx\":25.98076211353316,\"vy\":-15.0,\"at\":1796155079788,\"n\":7}}")
        XCTAssertTrue(s.effects.clock)
        XCTAssertEqual(s.clock, WallClock(x: 50, y: 40, vx: 25.98076211353316, vy: -15, at: 1796155079788, n: 7))
    }

    func testClockBounceCountIs64Bit() {
        let s = state("{\"type\":\"state\",\"clock\":{\"x\":1,\"y\":2,\"n\":9007199254740993}}")
        XCTAssertEqual(s.clock, WallClock(x: 1, y: 2, vx: 0, vy: 0, at: 0, n: 9007199254740993))
        XCTAssertEqual(state("{\"type\":\"state\",\"clock\":{\"x\":1,\"y\":2,\"n\":1e30}}").clock?.n, 0)
        XCTAssertEqual(state("{\"type\":\"state\",\"clock\":{\"x\":1,\"y\":2,\"n\":\"3\"}}").clock?.n, 0)
    }

    func testClockNeedsAPosition() {
        XCTAssertNil(state("{\"type\":\"state\",\"clock\":{\"vx\":25.98076211353316,\"vy\":15}}").clock)
        XCTAssertNil(state("{\"type\":\"state\",\"clock\":{\"x\":\"a\",\"y\":2}}").clock)
        XCTAssertNil(state("{\"type\":\"state\",\"clock\":7}").clock)
    }

    // MARK: Time

    func testTimeTextVectors() {
        XCTAssertEqual(ClockMath.text(wallTimeMs: 0, tzOffsetMin: 0), "12:00")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 1796155079788, tzOffsetMin: -420), "12:57")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 1796155079788, tzOffsetMin: 330), "1:27")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 1796198400000, tzOffsetMin: 0), "8:00")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 1796200259999, tzOffsetMin: -60), "7:30")
        XCTAssertEqual(ClockMath.text(wallTimeMs: -60000, tzOffsetMin: 0), "11:59")
    }

    func testTimeTextEdges() {
        XCTAssertEqual(ClockMath.text(wallTimeMs: 12 * 3600_000 + 5 * 60_000, tzOffsetMin: 0), "12:05")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 9 * 3600_000 + 41 * 60_000 + 59_999, tzOffsetMin: 0), "9:41")
        XCTAssertEqual(ClockMath.text(wallTimeMs: -1, tzOffsetMin: 0), "11:59")
        XCTAssertEqual(ClockMath.text(wallTimeMs: .nan, tzOffsetMin: 0), "")
        XCTAssertEqual(ClockMath.text(wallTimeMs: 0, tzOffsetMin: .infinity), "")
    }

    // MARK: Sizes

    func testFixedSize() {
        let s = ClockMath.sizes
        XCTAssertEqual(s.h, 5, accuracy: 1e-9)
        XCTAssertEqual(s.wd, 2.5, accuracy: 1e-9)
        XCTAssertEqual(s.t, 0.6, accuracy: 1e-9)
        XCTAssertEqual(s.g, 1, accuracy: 1e-9)
        XCTAssertEqual(s.p, 0.75, accuracy: 1e-9)
        XCTAssertEqual(s.plateW, 16.1, accuracy: 1e-9)
        XCTAssertEqual(s.plateH, 6.5, accuracy: 1e-9)
    }

    func testSizeDoesNotDependOnTheWall() {
        // Nothing about the wall (its bounds, where the clock is, the time) changes the plate's size.
        let clocks = [WallClock(x: 0, y: 0, vx: 0, vy: 0, at: 0),
                      WallClock(x: 150, y: 100, vx: 25.98076211353316, vy: 15, at: 0, n: 4),
                      WallClock(x: -4000, y: 9000, vx: -25.98076211353316, vy: -15, at: 5_000, n: 99)]
        for c in clocks {
            for w in [0.0, 60_000, 1796155079788] {
                guard let face = ClockMath.face(c, wallTimeMs: w, tzOffsetMin: 0) else { return XCTFail("no face") }
                XCTAssertEqual(face.plate.w, 16.1, accuracy: 1e-9)
                XCTAssertEqual(face.plate.h, 6.5, accuracy: 1e-9)
            }
        }
    }

    // MARK: Glyphs

    func testDigitSegments() {
        let expected = ["abcdef", "bc", "abdeg", "abcdg", "bcfg", "acdfg", "acdefg", "abc", "abcdefg", "abcdfg"]
        for (digit, segments) in expected.enumerated() {
            XCTAssertEqual(ClockMath.segments(for: digit), segments)
            XCTAssertEqual(ClockMath.digitRects(digit, sizes: ClockMath.sizes).count, segments.count)
        }
        XCTAssertEqual(ClockMath.segments(for: 10), "")
        XCTAssertEqual(ClockMath.segments(for: -1), "")
    }

    func testSegmentRects() {
        // H 5, Wd 2.5, t 0.6.
        let s = ClockMath.sizes
        let expected: [(Character, Double, Double, Double, Double)] = [
            ("a", 0, 0, 2.5, 0.6), ("b", 1.9, 0, 0.6, 2.5), ("c", 1.9, 2.5, 0.6, 2.5), ("d", 0, 4.4, 2.5, 0.6),
            ("e", 0, 2.5, 0.6, 2.5), ("f", 0, 0, 0.6, 2.5), ("g", 0, 2.2, 2.5, 0.6)
        ]
        for (name, x, y, w, h) in expected {
            guard let r = ClockMath.segmentRect(name, sizes: s) else { return XCTFail("no segment \(name)") }
            assertRect(r, x, y, w, h)
        }
        XCTAssertNil(ClockMath.segmentRect("h", sizes: s))
        let colon = ClockMath.colonRects(sizes: s)
        XCTAssertEqual(colon.count, 2)
        assertRect(colon[0], 0, 1.2, 0.6, 0.6)
        assertRect(colon[1], 0, 3.2, 0.6, 0.6)
    }

    func testFourDigitLayout() {
        // H 5, Wd 2.5, t 0.6, g 1, p 0.75: the row is as wide as the plate less its padding.
        let s = ClockMath.sizes
        let plate = MMRect(x: 100, y: 50, w: s.plateW, h: s.plateH)
        XCTAssertEqual(ClockMath.rowWidth(digits: 4, sizes: s), 14.6, accuracy: 1e-9)
        let rects = ClockMath.glyphRects(text: "12:05", plate: plate, sizes: s)
        // 1 (2) + 2 (5) + colon (2) + 0 (6) + 5 (5)
        XCTAssertEqual(rects.count, 20)
        let left = 100 + 0.75, top = 50 + 0.75
        // "1": b, c at the right of the first cell.
        assertRect(rects[0], left + 1.9, top, 0.6, 2.5)
        assertRect(rects[1], left + 1.9, top + 2.5, 0.6, 2.5)
        // "2" starts one cell and one gap on: its first segment is a.
        assertRect(rects[2], left + 3.5, top, 2.5, 0.6)
        // Colon after two digits and two gaps.
        assertRect(rects[7], left + 7, top + 1.2, 0.6, 0.6)
        assertRect(rects[8], left + 7, top + 3.2, 0.6, 0.6)
        // "0" after the colon and a gap; "5" one cell and a gap further.
        assertRect(rects[9], left + 8.6, top, 2.5, 0.6)
        assertRect(rects[15], left + 12.1, top, 2.5, 0.6)
        // Centred: the row's extent is symmetric in the plate.
        XCTAssertEqual(rects.map { $0.maxX }.max() ?? 0, plate.maxX - 0.75, accuracy: 1e-9)
        XCTAssertEqual(rects.map { $0.y }.min() ?? 0, top, accuracy: 1e-9)
        XCTAssertEqual(rects.map { $0.maxY }.max() ?? 0, plate.maxY - 0.75, accuracy: 1e-9)
    }

    func testThreeDigitLayout() {
        let s = ClockMath.sizes
        let plate = MMRect(x: -20, y: 10, w: s.plateW, h: s.plateH)
        // 3 * 2.5 + 0.6 + 3 * 1
        XCTAssertEqual(ClockMath.rowWidth(digits: 3, sizes: s), 11.1, accuracy: 1e-9)
        let rects = ClockMath.glyphRects(text: "8:08", plate: plate, sizes: s)
        // 8 (7) + colon (2) + 0 (6) + 8 (7)
        XCTAssertEqual(rects.count, 22)
        let left = -20 + (16.1 - 11.1) / 2, top = 10 + 0.75
        XCTAssertEqual(rects.map { $0.x }.min() ?? 0, left, accuracy: 1e-9)
        XCTAssertEqual(rects.map { $0.maxX }.max() ?? 0, left + 11.1, accuracy: 1e-9)
        XCTAssertEqual((rects.map { $0.x }.min() ?? 0) - plate.x, plate.maxX - (rects.map { $0.maxX }.max() ?? 0), accuracy: 1e-9)
        assertRect(rects[0], left, top, 2.5, 0.6)
        assertRect(rects[7], left + 3.5, top + 1.2, 0.6, 0.6)
        assertRect(rects[9], left + 5.1, top, 2.5, 0.6)
        assertRect(rects[15], left + 8.6, top, 2.5, 0.6)
        XCTAssertEqual(rects.map { $0.y }.min() ?? 0, top, accuracy: 1e-9)
        XCTAssertEqual(rects.map { $0.maxY }.max() ?? 0, top + 5, accuracy: 1e-9)
    }

    // MARK: Motion

    func testCentreAndPlate() {
        let c = WallClock(x: 50, y: 40, vx: 37, vy: -31, at: 10_000, n: 3)
        let s = ClockMath.sizes
        let p = ClockMath.centre(c, wallTimeMs: 12_000)
        XCTAssertEqual(p.x, 124, accuracy: 1e-9)
        XCTAssertEqual(p.y, -22, accuracy: 1e-9)
        assertRect(ClockMath.plate(c, wallTimeMs: 12_000, sizes: s), 124 - 8.05, -22 - 3.25, 16.1, 6.5)
        // No drag: a long segment is still a straight line.
        XCTAssertEqual(ClockMath.centre(c, wallTimeMs: 110_000).x, 50 + 3700, accuracy: 1e-9)
    }

    func testCentreBeforeTheSegmentStarts() {
        let c = WallClock(x: 50, y: 40, vx: 37, vy: 31, at: 10_000, n: 0)
        let p = ClockMath.centre(c, wallTimeMs: 4_000)
        XCTAssertEqual(p.x, 50)
        XCTAssertEqual(p.y, 40)
        assertRect(ClockMath.plate(c, wallTimeMs: 4_000, sizes: ClockMath.sizes), 41.95, 36.75, 16.1, 6.5)
    }

    func testColour() {
        XCTAssertEqual(ClockMath.paletteIndex(0), 0)
        XCTAssertEqual(ClockMath.paletteIndex(9), 9)
        XCTAssertEqual(ClockMath.paletteIndex(10), 0)
        XCTAssertEqual(ClockMath.paletteIndex(23), 3)
        XCTAssertEqual(ClockMath.paletteIndex(-1), 9)
        XCTAssertEqual(ClockMath.paletteIndex(.max), 7)
        XCTAssertEqual(ClockMath.paletteIndex(.min), 2)
        XCTAssertEqual(ClockMath.colour(0), 0xE6194B)
        XCTAssertEqual(ClockMath.colour(13), 0xF58231)
    }

    func testFace() {
        let c = WallClock(x: 100, y: 100, vx: 37, vy: 31, at: 1796155079788, n: 12)
        guard let face = ClockMath.face(c, wallTimeMs: 1796155079788 + 1000, tzOffsetMin: 330) else {
            return XCTFail("no face")
        }
        assertRect(face.plate, 137 - 8.05, 131 - 3.25, 16.1, 6.5)
        XCTAssertEqual(face.colour, 0x4363D8)
        // One second on the minute has turned: "1:28" is 2 + 2 + 5 + 7 rects.
        XCTAssertEqual(face.glyphs.count, 16)
        XCTAssertNil(ClockMath.face(c, wallTimeMs: .nan, tzOffsetMin: 0))
        XCTAssertNil(ClockMath.face(WallClock(x: .infinity, y: 0, vx: 0, vy: 0, at: 0), wallTimeMs: 0, tzOffsetMin: 0))
    }
}
