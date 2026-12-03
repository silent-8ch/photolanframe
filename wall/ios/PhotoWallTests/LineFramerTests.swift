import XCTest
@testable import PhotoWall

final class LineFramerTests: XCTestCase {
    private func d(_ s: String) -> Data { return Data(s.utf8) }
    private func s(_ lines: [Data]) -> [String] { return lines.map { String(decoding: $0, as: UTF8.self) } }

    func testSingleLine() {
        var f = LineFramer()
        XCTAssertEqual(s(f.append(d("{\"type\":\"pong\"}\n"))), ["{\"type\":\"pong\"}"])
        XCTAssertEqual(f.bufferedByteCount, 0)
    }

    func testSeveralLinesInOneRead() {
        var f = LineFramer()
        XCTAssertEqual(s(f.append(d("a\nbb\nccc\n"))), ["a", "bb", "ccc"])
    }

    func testPartialLineAcrossReads() {
        var f = LineFramer()
        XCTAssertEqual(f.append(d("{\"type\":")), [])
        XCTAssertEqual(f.bufferedByteCount, 8)
        XCTAssertEqual(f.append(d("\"po")), [])
        XCTAssertEqual(s(f.append(d("ng\"}\n{\"ty"))), ["{\"type\":\"pong\"}"])
        XCTAssertEqual(s(f.append(d("pe\":1}\n"))), ["{\"type\":1}"])
    }

    func testByteByByte() {
        var f = LineFramer()
        var out: [Data] = []
        for byte in d("one\ntwo\n\nthree\n") {
            out += f.append(Data([byte]))
        }
        XCTAssertEqual(s(out), ["one", "two", "three"])
    }

    func testNewlineArrivingAlone() {
        var f = LineFramer()
        XCTAssertEqual(f.append(d("abc")), [])
        XCTAssertEqual(s(f.append(d("\n"))), ["abc"])
    }

    func testEmptyLinesAndCRLF() {
        var f = LineFramer()
        XCTAssertEqual(s(f.append(d("\n\r\na\r\n\nb\n"))), ["a", "b"])
    }

    func testCRSplitFromLF() {
        var f = LineFramer()
        XCTAssertEqual(f.append(d("abc\r")), [])
        XCTAssertEqual(s(f.append(d("\n"))), ["abc"])
    }

    func testEmptyInput() {
        var f = LineFramer()
        XCTAssertEqual(f.append(Data()), [])
    }

    func testMultiByteUTF8SplitAcrossReads() {
        var f = LineFramer()
        let bytes = Array("héllo wörld ✓\n".utf8)
        var out: [Data] = []
        out += f.append(Data(bytes[0..<2]))     // splits the two-byte "é"
        out += f.append(Data(bytes[2...]))
        XCTAssertEqual(s(out), ["héllo wörld ✓"])
    }

    func testSliceWithNonZeroStartIndex() {
        var f = LineFramer()
        let whole = d("xxxxa\nb\nc")
        let slice = whole[4...]
        XCTAssertEqual(slice.startIndex, 4)
        XCTAssertEqual(s(f.append(slice)), ["a", "b"])
        XCTAssertEqual(s(f.append(d("\n"))), ["c"])
    }

    func testEmittedLinesAreZeroBased() {
        var f = LineFramer()
        let lines = f.append(d("abc\ndef\n"))
        XCTAssertEqual(lines[1].startIndex, 0)
        XCTAssertEqual(lines[1][0], UInt8(ascii: "d"))
    }

    func testOversizedLineInOneReadIsDropped() {
        var f = LineFramer(maxLineLength: 8)
        XCTAssertEqual(s(f.append(d("123456789\nok\n"))), ["ok"])
        XCTAssertEqual(f.droppedLines, 1)
    }

    func testLineOfExactlyMaxLengthIsKept() {
        var f = LineFramer(maxLineLength: 8)
        XCTAssertEqual(s(f.append(d("12345678\n"))), ["12345678"])
        XCTAssertEqual(f.droppedLines, 0)
    }

    func testOversizedLineAcrossReadsIsDroppedAndBufferStaysBounded() {
        var f = LineFramer(maxLineLength: 8)
        XCTAssertEqual(f.append(d("12345")), [])
        XCTAssertEqual(f.append(d("6789")), [])
        XCTAssertEqual(f.bufferedByteCount, 0)
        for _ in 0..<1000 {
            XCTAssertEqual(f.append(d("zzzzzzzzzzzzzzzz")), [])
            XCTAssertEqual(f.bufferedByteCount, 0)
        }
        XCTAssertEqual(s(f.append(d("tail\nnext\n"))), ["next"], "the rest of the oversized line is skipped")
        XCTAssertEqual(f.droppedLines, 1)
        XCTAssertEqual(s(f.append(d("again\n"))), ["again"])
    }

    func testOversizedTailAfterGoodLine() {
        var f = LineFramer(maxLineLength: 4)
        XCTAssertEqual(s(f.append(d("ab\n123456"))), ["ab"])
        XCTAssertEqual(s(f.append(d("78\ncd\n"))), ["cd"])
        XCTAssertEqual(f.droppedLines, 1)
    }

    func testReset() {
        var f = LineFramer(maxLineLength: 8)
        _ = f.append(d("partial"))
        f.reset()
        XCTAssertEqual(f.bufferedByteCount, 0)
        XCTAssertEqual(s(f.append(d("x\n"))), ["x"])
        _ = f.append(d("0123456789"))   // enters discard mode
        f.reset()
        XCTAssertEqual(s(f.append(d("y\n"))), ["y"])
    }

    func testLargeStateLineSplitIntoChunks() {
        let payload = String(repeating: "x", count: 200_000)
        let line = d("{\"type\":\"error\",\"message\":\"\(payload)\"}\n")
        var f = LineFramer()
        var out: [Data] = []
        var offset = 0
        while offset < line.count {
            let end = min(offset + 1460, line.count)
            out += f.append(line.subdata(in: offset..<end))
            offset = end
        }
        XCTAssertEqual(out.count, 1)
        XCTAssertEqual(out.first?.count, line.count - 1)
    }
}
