import XCTest
import CoreMedia
@testable import PhotoWall

/// A real three-frame Constrained Baseline stream (64x48, x264): SPS, PPS, SEI, IDR, P, SPS, PPS, IDR.
private let tinyH264 = Data(base64Encoded: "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")!

final class StreamFramingTests: XCTestCase {
    private func packet(pts: Int64, flags: UInt8, payload: [UInt8]) -> Data {
        var d = Data()
        let n = UInt32(payload.count)
        d.append(contentsOf: [UInt8(n >> 24), UInt8(n >> 16 & 255), UInt8(n >> 8 & 255), UInt8(n & 255)])
        let p = UInt64(bitPattern: pts)
        for shift in stride(from: 56, through: 0, by: -8) { d.append(UInt8(p >> UInt64(shift) & 255)) }
        d.append(flags)
        d.append(contentsOf: payload)
        return d
    }

    private let infoLine = Data("{\"type\":\"streamInfo\",\"width\":590,\"height\":1280,\"fps\":60}\n".utf8)

    func testHello() {
        XCTAssertEqual(String(decoding: StreamParser.hello(deviceId: "abc-123"), as: UTF8.self).contains("\"type\":\"streamHello\""), true)
        let data = StreamParser.hello(deviceId: "abc-123")
        XCTAssertEqual(data.last, 0x0A)
        let o = (try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any]
        XCTAssertEqual(o?["id"] as? String, "abc-123")
        XCTAssertEqual(o?.count, 2)
    }

    func testInfoThenPackets() {
        var p = StreamParser()
        var wire = infoLine
        wire += packet(pts: 1796155081788, flags: 1, payload: [0, 0, 0, 1, 0x65, 9, 9])
        wire += packet(pts: 1796155081805, flags: 0, payload: [0, 0, 1, 0x41, 7])
        let events = p.append(wire)
        XCTAssertEqual(events, [
            .info(StreamInfo(width: 590, height: 1280, fps: 60)),
            .packet(StreamPacket(ptsMs: 1796155081788, keyframe: true, payload: Data([0, 0, 0, 1, 0x65, 9, 9]))),
            .packet(StreamPacket(ptsMs: 1796155081805, keyframe: false, payload: Data([0, 0, 1, 0x41, 7])))
        ])
        XCTAssertEqual(p.bufferedByteCount, 0)
    }

    func testByteByByte() {
        var p = StreamParser()
        var wire = infoLine
        wire += packet(pts: 5, flags: 1, payload: [1, 2, 3])
        wire += packet(pts: -7, flags: 0xFE, payload: [])
        wire += packet(pts: 9, flags: 3, payload: Array(repeating: 0xAB, count: 300))
        var events: [StreamParser.Event] = []
        for byte in wire { events += p.append(Data([byte])) }
        XCTAssertEqual(events.count, 4)
        XCTAssertEqual(events[1], .packet(StreamPacket(ptsMs: 5, keyframe: true, payload: Data([1, 2, 3]))))
        XCTAssertEqual(events[2], .packet(StreamPacket(ptsMs: -7, keyframe: false, payload: Data())), "only bit 0 means keyframe")
        guard case .packet(let last) = events[3] else { return XCTFail() }
        XCTAssertEqual(last.payload.count, 300)
        XCTAssertTrue(last.keyframe)
    }

    func testPartialPacketWaitsForTheRest() {
        var p = StreamParser()
        let pk = packet(pts: 5, flags: 1, payload: [1, 2, 3, 4, 5])
        XCTAssertEqual(p.append(infoLine + pk.prefix(15)).count, 1)
        XCTAssertEqual(p.bufferedByteCount, 15)
        XCTAssertEqual(p.append(pk.dropFirst(15).prefix(2)), [])
        XCTAssertEqual(p.append(Data(pk.dropFirst(17))), [.packet(StreamPacket(ptsMs: 5, keyframe: true, payload: Data([1, 2, 3, 4, 5])))])
    }

    func testBadInfoFails() {
        var p = StreamParser()
        XCTAssertEqual(p.append(Data("{\"type\":\"nope\"}\n".utf8)), [.failed])
        XCTAssertEqual(p.append(infoLine), [], "stays dead until reset")
        p.reset()
        XCTAssertEqual(p.append(infoLine).count, 1)
        var q = StreamParser()
        XCTAssertEqual(q.append(Data(repeating: 0x41, count: 5000)), [.failed], "info line too long")
        var r = StreamParser()
        XCTAssertEqual(r.append(Data("not json\n".utf8)), [.failed])
    }

    func testOversizedPacketFails() {
        var p = StreamParser()
        var wire = infoLine
        wire += Data([0x7F, 0xFF, 0xFF, 0xFF, 0, 0, 0, 0, 0, 0, 0, 0, 1])
        XCTAssertEqual(p.append(wire), [.info(StreamInfo(width: 590, height: 1280, fps: 60)), .failed])
        XCTAssertEqual(p.bufferedByteCount, 0)
    }

    func testInfoDecoding() {
        func info(_ s: String) -> StreamInfo? { return StreamInfo.decode(line: Data(s.utf8)) }
        XCTAssertEqual(info("{\"type\":\"streamInfo\",\"width\":1280,\"height\":720,\"fps\":30,\"extra\":1}"), StreamInfo(width: 1280, height: 720, fps: 30))
        XCTAssertEqual(info("{\"type\":\"streamInfo\",\"width\":16,\"height\":16}")?.fps, 60)
        XCTAssertEqual(info("{\"type\":\"streamInfo\",\"width\":16,\"height\":16,\"fps\":-1}")?.fps, 60)
        XCTAssertNil(info("{\"type\":\"streamInfo\",\"width\":0,\"height\":16}"))
        XCTAssertNil(info("{\"type\":\"streamInfo\",\"width\":\"a\",\"height\":16}"))
        XCTAssertNil(info("{\"type\":\"streamInfo\",\"width\":1e9,\"height\":16}"))
        XCTAssertNil(info("[]"))
    }

    func testStateStreamAndVideoKindDecoding() {
        func state(_ json: String) -> WallState {
            guard case .state(let s)? = WallProtocol.decode(line: Data(json.utf8)) else { XCTFail("not a state"); return WallState() }
            return s
        }
        XCTAssertEqual(state("{\"type\":\"state\",\"stream\":{\"port\":47803,\"fps\":60}}").stream, WallStream(port: 47803, fps: 60))
        XCTAssertEqual(state("{\"type\":\"state\",\"stream\":{\"port\":47803}}").stream, WallStream(port: 47803, fps: 60))
        XCTAssertNil(state("{\"type\":\"state\"}").stream, "no stream field: render locally")
        XCTAssertNil(state("{\"type\":\"state\",\"stream\":null}").stream)
        XCTAssertNil(state("{\"type\":\"state\",\"stream\":{\"port\":0}}").stream)
        XCTAssertNil(state("{\"type\":\"state\",\"stream\":{\"port\":\"x\"}}").stream)
        XCTAssertEqual(state("{\"type\":\"state\",\"stream\":{\"port\":47803,\"fps\":1e9}}").stream?.fps, 60)
        // A video is a still (its poster) as far as local rendering goes.
        let video = state("""
        {"type":"state","image":{"kind":"video","rev":9,"width":1920,"height":1080,"durationMs":12500,"at":1796155081788,"port":47802,"url":"http://x/clip.mp4"}}
        """).image
        XCTAssertEqual(video?.isGif, false)
        XCTAssertEqual(video?.rev, 9)
        XCTAssertEqual(video?.width, 1920)
        XCTAssertEqual(video?.height, 1080)
        XCTAssertEqual(video?.at, 1796155081788)
        XCTAssertEqual(video?.port, 47802)
    }
}

/// A state captured from the live Mac host (v4, with fields this app does not know: `screen`,
/// `displays`, `audio`, `image.durationMs`), to make sure nothing in it stops the stream starting.
final class RealHostStateTests: XCTestCase {
    private let captured = Data(base64Encoded: "eyJpbWFnZSI6eyJyZXYiOjYzOSwiYXQiOjE3OTYyMTk1NzgyNTEsInBvcnQiOjQ3ODAyLCJraW5kIjoidmlkZW8iLCJ3aWR0aCI6MjU2MCwiZHVyYXRpb25NcyI6NjAwNDEsInVybCI6Imh0dHA6Ly8xMjcuMC4wLjE6NDc5MDAvaW1nL2NsaXBfc291cmNlLm1wND92PTE3OTYyMTk1MzYyOTQiLCJoZWlnaHQiOjE0NDB9LCJyZXYiOjQxNzEsImRldmljZXMiOlt7IndpZHRoUHgiOjI0MCwicm90YXRpb24iOjAsInNjYWxlIjowLjU5LCJwbGF0Zm9ybSI6ImFuZHJvaWQiLCJ3aWR0aE1tIjo1MC44LCJoZWlnaHRQeCI6NDMyLCJuYW1lIjoiSmVsbHktUHJvIiwieCI6MzE0LjI5Njc5MDAxOTk0MDEsImJlemVsWSI6Mi41LCJvbmxpbmUiOnRydWUsInkiOjI3My4yOTIyMzk4ODU3NTIxLCJiZXplbFgiOjQuNSwiaWQiOiJhYzYzMTFlOC1lNGY3LTQ4MjctODk1ZS1hOTZmZWYyOGY1YjciLCJvcmRlciI6MSwiaGVpZ2h0TW0iOjkxLjQ0fSx7IndpZHRoUHgiOjExMzYsInJvdGF0aW9uIjoyNzAsInNjYWxlIjoxLCJwbGF0Zm9ybSI6ImlvcyIsIndpZHRoTW0iOjg4LjUxMDQyOTQ0Nzg1Mjc2LCJoZWlnaHRQeCI6NjQwLCJuYW1lIjoiUGF1bOKAmXMgaVBvZCB0b3VjaCIsIngiOjIwOC4wNTg4NzIwNTQzMjYwNiwiYmV6ZWxZIjozLCJvbmxpbmUiOnRydWUsInkiOjIxNy45MjcyMDkyMTA5MDU1MiwiYmV6ZWxYIjoxMSwiaWQiOiI0MmY1MGI3ZS1lODY0LTQyNjEtODk2ZC1kNGI1NjI5NjUyZDkiLCJvcmRlciI6MiwiaGVpZ2h0TW0iOjQ5Ljg2NTAzMDY3NDg0NjYyfSx7IndpZHRoUHgiOjEyODAsInJvdGF0aW9uIjo5MCwic2NhbGUiOjEsInBsYXRmb3JtIjoiYW5kcm9pZCIsIndpZHRoTW0iOjEwMy4wMDAxNjAzOTQ5NDA4OCwiaGVpZ2h0UHgiOjcyMCwibmFtZSI6IlhUMTA1OCIsIngiOjE5OC43OTY2Mjk2MjQ5OTkxOCwiYmV6ZWxZIjozLCJvbmxpbmUiOnRydWUsInkiOjI3My43OTIyMzk4ODU3NTIxLCJiZXplbFgiOjgsImlkIjoiODA2M2VhZjctNzUwYS00MTk0LWI3MjctNWIwYTM4YTFlYjFmIiwib3JkZXIiOjMsImhlaWdodE1tIjo1OC4wMDAwNjM4Nzg3Mjc5OH0seyJ3aWR0aFB4IjoxMDgwLCJyb3RhdGlvbiI6MCwic2NhbGUiOjEsInBsYXRmb3JtIjoiYW5kcm9pZCIsIndpZHRoTW0iOjYzLjk5OTk5OTk5OTk5OTk5LCJoZWlnaHRQeCI6MjY0MCwibmFtZSI6IlNNLUY3MTFVMSIsIngiOjM3Ni42MTM2OTYxNDk4Mjg4NSwiYmV6ZWxZIjo4LCJvbmxpbmUiOnRydWUsInkiOjIyMC4xMjY5NzE1NTUyNjU4NywiYmV6ZWxYIjozLCJpZCI6IjAwNWI0NmQyLWIzOTQtNGQzOS1hNTMzLWJjNWYyYmFiYjNkZiIsIm9yZGVyIjo1LCJoZWlnaHRNbSI6MTU4LjAwMDAyNDAxNjg0OTc1fV0sInNjcmVlbiI6eyJkaXNwbGF5IjowLCJ3IjoxMjgwLCJ4IjowLCJoIjo3MjAsImZwcyI6MzAsImFjdGl2ZSI6ZmFsc2UsInkiOjB9LCJ0eXBlIjoic3RhdGUiLCJ0ek9mZnNldE1pbiI6LTMwMCwiZGlzcGxheXMiOlt7InciOjM0NDAsImgiOjE0NDAsIm5hbWUiOiIzNEdQOTUwRyIsImluZGV4IjowfSx7InciOjMwMjQsImgiOjE5NjQsIm5hbWUiOiJDb2xvciBMQ0QiLCJpbmRleCI6MX1dLCJtb2RlIjoicGhvdG8iLCJiYWxsIjpudWxsLCJ2aWV3Ijp7ImN4IjowLjUwNTEwNTk4Mjk3MDc1MjYsImN5IjowLjQ5ODg1OTk3MDcxOTM4ODksInpvb20iOjF9LCJlZmZlY3RzIjp7ImJhbGwiOmZhbHNlLCJvdmVybGF5Ijoibm9uZSIsIm1vb2QiOmZhbHNlLCJ0cmFuc2l0aW9uIjoiZmFkZSIsImRyaWZ0IjpmYWxzZX0sImJyaWdodG5lc3MiOjEsInN0cmVhbSI6eyJwb3J0Ijo0NzgwMywiZnBzIjo2MH0sImF1ZGlvIjp7InZvbHVtZSI6MC44LCJlbmFibGVkIjpmYWxzZX19")!

    func testDecodesAndAdvertisesTheStream() {
        guard case .state(let s)? = WallProtocol.decode(line: captured) else { return XCTFail("the live host's state does not decode") }
        XCTAssertEqual(s.stream, WallStream(port: 47803, fps: 60))
        XCTAssertEqual(s.mode, .photo)
        XCTAssertEqual(s.devices.count, 4)
        XCTAssertEqual(s.image?.rev, 639)
        XCTAssertEqual(s.image?.isGif, false, "a video is a still (its poster) locally")
        XCTAssertEqual(s.image?.width, 2560)
        XCTAssertEqual(s.image?.at, 1796219578251)
        XCTAssertEqual(s.tzOffsetMin, -300)
        XCTAssertEqual(s.effects.drift, false)
        let ipod = s.devices.first { $0.platform == "ios" }
        XCTAssertEqual(ipod?.widthPx, 1136)
        XCTAssertEqual(ipod?.heightPx, 640)
        XCTAssertEqual(ipod?.rotation, 270)
        XCTAssertEqual(ipod?.online, true)
    }

    func testSurvivesTheLineFramerInSmallChunks() {
        var framer = LineFramer(maxLineLength: WallProtocol.maxLineLength)
        var lines: [Data] = []
        let wire = captured + Data([0x0A])
        for start in stride(from: 0, to: wire.count, by: 97) {
            lines += framer.append(wire.subdata(in: start..<min(start + 97, wire.count)))
        }
        XCTAssertEqual(lines.count, 1)
        guard case .state(let s)? = WallProtocol.decode(line: lines[0]) else { return XCTFail("not a state") }
        XCTAssertNotNil(s.stream)
    }
}

final class H264Tests: XCTestCase {
    func testSplitRealStream() {
        let nals = H264.splitNALUnits(tinyH264)
        XCTAssertEqual(nals.map { H264.nalType($0) }, [7, 8, 6, 5, 1, 7, 8, 5])
        XCTAssertEqual(nals.map { $0.count }, [23, 5, 621, 539, 6, 23, 5, 493])
        XCTAssertEqual(nals[0].first, 0x67)
        XCTAssertEqual(nals[1].first, 0x68)
    }

    func testSplitStartCodesAndTrailingZeros() {
        // 4-byte, then 3-byte start code, trailing zero bytes after the last NAL.
        let data = Data([0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4, 5, 6, 0, 0])
        XCTAssertEqual(H264.splitNALUnits(data), [Data([0x67, 1, 2]), Data([0x68, 3]), Data([0x65, 4, 5, 6])])
        XCTAssertEqual(H264.splitNALUnits(Data()), [])
        XCTAssertEqual(H264.splitNALUnits(Data([1, 2, 3, 4])), [], "no start code")
        XCTAssertEqual(H264.splitNALUnits(Data([0, 0, 1])), [])
        XCTAssertEqual(H264.splitNALUnits(Data([0, 0, 1, 0, 0, 1, 0x41])), [Data([0x41])], "empty NAL skipped")
        // Emulation prevention bytes (00 00 03) are part of the NAL, not a start code.
        XCTAssertEqual(H264.splitNALUnits(Data([0, 0, 1, 0x65, 0, 0, 3, 1, 9])), [Data([0x65, 0, 0, 3, 1, 9])])
    }

    func testParameterSetsAndKeyframes() {
        let nals = H264.splitNALUnits(tinyH264)
        let first = Array(nals[0..<4]), second = [nals[4]]
        XCTAssertEqual(H264.parameterSets(first)?.sps, nals[0])
        XCTAssertEqual(H264.parameterSets(first)?.pps, nals[1])
        XCTAssertNil(H264.parameterSets(second))
        XCTAssertTrue(H264.containsIDR(first))
        XCTAssertFalse(H264.containsIDR(second))
        XCTAssertEqual(H264.nalType(Data()), 0)
    }

    func testAVCCConversion() {
        let nals = H264.splitNALUnits(tinyH264)
        // Keyframe access unit: SPS and PPS are left out, SEI and IDR are length-prefixed.
        let key = H264.avcc(Array(nals[0..<4]))
        XCTAssertEqual(key.count, 4 + 621 + 4 + 539)
        XCTAssertEqual(Array(key[0..<4]), [0, 0, 0x02, 0x6D])           // 621
        XCTAssertEqual(key[4], 0x06)
        XCTAssertEqual(Array(key[625..<629]), [0, 0, 0x02, 0x1B])       // 539
        XCTAssertEqual(key[629] & 0x1F, 5)
        XCTAssertEqual(Data(key[629...]), nals[3])
        // P frame.
        let p = H264.avcc([nals[4]])
        XCTAssertEqual(Array(p[0..<4]), [0, 0, 0, 6])
        XCTAssertEqual(Data(p[4...]), nals[4])
        XCTAssertEqual(H264.avcc([Data([0x09, 0xF0]), nals[0], nals[1]]), Data(), "AUD and parameter sets only: nothing to decode")
    }

    func testFormatDescriptionAndSampleBuffers() {
        let nals = H264.splitNALUnits(tinyH264)
        guard let format = StreamDecoder.formatDescription(sps: nals[0], pps: nals[1]) else { return XCTFail("no format description") }
        let dims = CMVideoFormatDescriptionGetDimensions(format)
        XCTAssertEqual(dims.width, 64)
        XCTAssertEqual(dims.height, 48)
        XCTAssertNil(StreamDecoder.formatDescription(sps: Data([0x67, 1]), pps: Data([0x68])))

        let avcc = H264.avcc(Array(nals[0..<4]))
        guard let key = StreamDecoder.sampleBuffer(avcc: avcc, format: format, ptsMs: 1796155081788, keyframe: true, display: true) else {
            return XCTFail("no sample buffer")
        }
        XCTAssertEqual(CMSampleBufferGetTotalSampleSize(key), avcc.count)
        XCTAssertEqual(CMSampleBufferGetPresentationTimeStamp(key).seconds, 1796155081.788, accuracy: 1e-6)
        func attachment(_ sample: CMSampleBuffer, _ key: CFString) -> Bool {
            guard let array = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]] else { return false }
            return (array.first?[key] as? Bool) ?? false
        }
        XCTAssertFalse(attachment(key, kCMSampleAttachmentKey_NotSync))
        XCTAssertFalse(attachment(key, kCMSampleAttachmentKey_DoNotDisplay))

        let p = StreamDecoder.sampleBuffer(avcc: H264.avcc([nals[4]]), format: format, ptsMs: 1796155081805, keyframe: false, display: false)!
        XCTAssertTrue(attachment(p, kCMSampleAttachmentKey_NotSync), "non-sync samples are marked")
        XCTAssertTrue(attachment(p, kCMSampleAttachmentKey_DoNotDisplay), "late frames are decoded but not shown")
        XCTAssertNil(StreamDecoder.sampleBuffer(avcc: Data(), format: format, ptsMs: 0, keyframe: true, display: true))
    }
}

final class StreamDecoderTests: XCTestCase {
    /// Newest frame whose time has come, to within half a frame.
    func testDueIndex() {
        let pts: [Int64] = [1000, 1017, 1033, 1050, 1067]
        XCTAssertNil(StreamQueue.dueIndex(pts: pts, wallMs: 900, frameMs: 16.7))
        XCTAssertEqual(StreamQueue.dueIndex(pts: pts, wallMs: 1000, frameMs: 16.7), 0)
        XCTAssertEqual(StreamQueue.dueIndex(pts: pts, wallMs: 992, frameMs: 16.7), 0, "within half a frame")
        XCTAssertNil(StreamQueue.dueIndex(pts: pts, wallMs: 991, frameMs: 16.7))
        XCTAssertEqual(StreamQueue.dueIndex(pts: pts, wallMs: 1040, frameMs: 16.7), 2)
        XCTAssertEqual(StreamQueue.dueIndex(pts: pts, wallMs: 5000, frameMs: 16.7), 4, "behind: jump to the newest")
        XCTAssertNil(StreamQueue.dueIndex(pts: [], wallMs: 5000, frameMs: 16.7))
        XCTAssertNil(StreamQueue.dueIndex(pts: pts, wallMs: .nan, frameMs: 16.7))
        XCTAssertEqual(StreamQueue.dueIndex(pts: pts, wallMs: 1017, frameMs: .nan), 1)
    }

    private func packets() -> [StreamPacket] {
        // Rebuild the three access units of the canned stream with 4-byte start codes.
        let nals = H264.splitNALUnits(tinyH264)
        func unit(_ range: Range<Int>) -> Data {
            var d = Data()
            for nal in nals[range] { d.append(contentsOf: [0, 0, 0, 1]); d.append(nal) }
            return d
        }
        return [StreamPacket(ptsMs: 10_000, keyframe: true, payload: unit(0..<4)),
                StreamPacket(ptsMs: 10_033, keyframe: false, payload: unit(4..<5)),
                StreamPacket(ptsMs: 10_067, keyframe: true, payload: unit(5..<8))]
    }

    /// Pumps the decoder at `wallMs` until it has dealt with `count` packets (or a few seconds pass).
    private func drain(_ decoder: StreamDecoder, wallMs: Double, count: Int) {
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            decoder.pump(wallMs: wallMs)
            let s = decoder.stats()
            if s.decoded + s.dropped >= count && s.pending == 0 { break }
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
        RunLoop.current.run(until: Date().addingTimeInterval(0.05))
    }

    func testDecodesARealStreamOffTheCallingThread() {
        let decoder = StreamDecoder()
        let all = packets()
        // A P frame before any keyframe cannot be decoded.
        decoder.submit(all[1])
        decoder.submit(all[0])
        decoder.submit(all[1])
        decoder.submit(all[2])
        XCTAssertEqual(decoder.stats().pending, 4, "nothing is decoded until it is nearly due")
        // Far from due: still nothing.
        decoder.pump(wallMs: 5_000)
        RunLoop.current.run(until: Date().addingTimeInterval(0.1))
        XCTAssertEqual(decoder.stats().decoded, 0)
        XCTAssertEqual(decoder.stats().pending, 4)

        drain(decoder, wallMs: 10_000, count: 4)
        XCTAssertEqual(decoder.stats().decoded, 3)
        XCTAssertEqual(decoder.stats().errors, 0)
        XCTAssertEqual(decoder.stats().dropped, 1)
        XCTAssertEqual(decoder.stats().queued, 3)
        XCTAssertEqual(decoder.stats().pending, 0)

        // Nothing is due before the first frame's time.
        XCTAssertNil(decoder.takeFrame(wallMs: 9_000, frameMs: 33))
        guard let first = decoder.takeFrame(wallMs: 10_000, frameMs: 33) else { return XCTFail("no frame due") }
        XCTAssertEqual(first.frame.ptsMs, 10_000)
        XCTAssertTrue(first.sawKeyframe)
        XCTAssertEqual(CVPixelBufferGetWidth(first.frame.buffer), 64)
        XCTAssertEqual(CVPixelBufferGetHeight(first.frame.buffer), 48)
        XCTAssertEqual(CVPixelBufferGetPixelFormatType(first.frame.buffer), kCVPixelFormatType_32BGRA)
        XCTAssertNotNil(CVPixelBufferGetIOSurface(first.frame.buffer), "can be shown as layer contents")
        // Behind by two frames: the newest is taken, the one skipped counts as dropped.
        guard let last = decoder.takeFrame(wallMs: 10_500, frameMs: 33) else { return XCTFail("no frame due") }
        XCTAssertEqual(last.frame.ptsMs, 10_067)
        XCTAssertTrue(last.sawKeyframe)
        XCTAssertEqual(decoder.stats().dropped, 2)
        XCTAssertEqual(decoder.stats().queued, 0)
    }

    func testResetNeedsAKeyframeAgainAndDropsEverythingQueued() {
        let decoder = StreamDecoder()
        let all = packets()
        decoder.submit(all[0])
        drain(decoder, wallMs: 10_000, count: 1)
        XCTAssertEqual(decoder.stats().queued, 1)
        decoder.submit(all[1])
        decoder.reset()
        XCTAssertEqual(decoder.stats().queued, 0)
        XCTAssertEqual(decoder.stats().pending, 0)
        decoder.submit(all[1])          // after a reconnect, wait for a keyframe
        decoder.submit(all[2])
        drain(decoder, wallMs: 10_100, count: 3)
        XCTAssertEqual(decoder.stats().decoded, 2)
        XCTAssertEqual(decoder.takeFrame(wallMs: 99_999, frameMs: 33)?.frame.ptsMs, 10_067)
    }

    func testGarbageDoesNotCrashOrQueue() {
        let decoder = StreamDecoder()
        decoder.submit(StreamPacket(ptsMs: 1, keyframe: true, payload: Data()))
        decoder.submit(StreamPacket(ptsMs: 2, keyframe: true, payload: Data([1, 2, 3, 4, 5])))
        decoder.submit(StreamPacket(ptsMs: 3, keyframe: true, payload: Data([0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3])))
        drain(decoder, wallMs: 1_000, count: 3)
        XCTAssertEqual(decoder.stats().queued, 0)
        XCTAssertEqual(decoder.stats().pending, 0)
        XCTAssertEqual(decoder.stats().decoded, 0)
        XCTAssertEqual(decoder.stats().dropped, 3)
        decoder.reset()
        decoder.clearFrames()
    }

    /// Only a few decoded frames exist at once, however far ahead the stream runs.
    func testFewDecodedFramesAreOutstanding() {
        let decoder = StreamDecoder()
        let all = packets()
        // 40 frames 16 ms apart, key / P alternating, starting at 20 000.
        for i in 0..<40 {
            var p = i % 2 == 0 ? all[0] : all[1]
            p.ptsMs = Int64(20_000 + i * 16)
            decoder.submit(p)
        }
        XCTAssertEqual(decoder.stats().pending, 40)
        // At W = 20 000 only frames within the 120 ms lead are decoded, and never more than the cap.
        for _ in 0..<30 {
            decoder.pump(wallMs: 20_000)
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
        var s = decoder.stats()
        XCTAssertLessThanOrEqual(s.queued, StreamDecoder.maxOutstanding)
        XCTAssertGreaterThan(s.queued, 0)
        XCTAssertEqual(s.queued + s.pending, 40)
        // Showing frames frees room for the next ones.
        XCTAssertEqual(decoder.takeFrame(wallMs: 20_000, frameMs: 16)?.frame.ptsMs, 20_000)
        for _ in 0..<30 {
            decoder.pump(wallMs: 20_016)
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
        s = decoder.stats()
        XCTAssertLessThanOrEqual(s.queued, StreamDecoder.maxOutstanding)
        XCTAssertEqual(s.queued + s.pending, 39)
        // Far behind: jump to the last keyframe that is due instead of grinding through the backlog.
        for _ in 0..<50 {
            decoder.pump(wallMs: 30_000)
            _ = decoder.takeFrame(wallMs: 30_000, frameMs: 16)
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
        s = decoder.stats()
        XCTAssertEqual(s.pending, 0)
        XCTAssertEqual(s.queued, 0)
        XCTAssertGreaterThan(s.dropped, 20)
    }

    /// A decoder that never gets pumped (stuck) cannot make the packet queue grow without bound.
    func testBacklogIsCutBackToAKeyframe() {
        let decoder = StreamDecoder()
        let all = packets()
        for i in 0...StreamDecoder.maxPending {
            var p = all[1]
            p.ptsMs = Int64(50_000 + i * 16)
            decoder.submit(p)
        }
        XCTAssertEqual(decoder.stats().pending, 0, "cut back")
        XCTAssertEqual(decoder.stats().dropped, StreamDecoder.maxPending + 1)
        decoder.submit(all[1])
        XCTAssertEqual(decoder.stats().pending, 0, "non-key frames are refused until a keyframe")
        decoder.submit(all[0])
        decoder.submit(all[1])
        XCTAssertEqual(decoder.stats().pending, 2)
    }
}

final class StreamSkewTests: XCTestCase {
    func testAPlausibleClockIsNeverShifted() {
        var skew = StreamSkew()
        for i in 0..<100 {
            XCTAssertFalse(skew.update(aheadMs: Double(i % 7) * 400 - 300, now: Double(i)))
        }
        XCTAssertEqual(skew.skewMs, 0)
    }

    func testPacketsFarAheadForThreeSecondsAreShifted() {
        var skew = StreamSkew()
        XCTAssertFalse(skew.update(aheadMs: 12_000, now: 100))
        XCTAssertFalse(skew.update(aheadMs: 12_000, now: 102.9))
        XCTAssertEqual(skew.skewMs, 0)
        // A plausible moment in between starts the wait again.
        XCTAssertFalse(skew.update(aheadMs: 500, now: 103))
        XCTAssertFalse(skew.update(aheadMs: 12_000, now: 104))
        XCTAssertFalse(skew.update(aheadMs: 12_000, now: 106.9))
        XCTAssertTrue(skew.update(aheadMs: 12_000, now: 107))
        // The newest packet is now 400 ms ahead.
        XCTAssertEqual(skew.skewMs, 11_600)
        // Jitter does not move it.
        XCTAssertFalse(skew.update(aheadMs: 12_900, now: 108))
        XCTAssertFalse(skew.update(aheadMs: 11_200, now: 109))
        XCTAssertEqual(skew.skewMs, 11_600)
        // Drift does.
        XCTAssertTrue(skew.update(aheadMs: 13_200, now: 110))
        XCTAssertEqual(skew.skewMs, 12_800)
        XCTAssertTrue(skew.update(aheadMs: 12_200, now: 111))
        XCTAssertEqual(skew.skewMs, 11_800)
    }

    func testTheShiftEndsWhenTheClockIsRightAgain() {
        var skew = StreamSkew()
        _ = skew.update(aheadMs: 9_000, now: 0)
        XCTAssertTrue(skew.update(aheadMs: 9_000, now: 3))
        XCTAssertTrue(skew.update(aheadMs: 600, now: 4))
        XCTAssertEqual(skew.skewMs, 0)
        XCTAssertFalse(skew.update(aheadMs: 600, now: 5))
        skew = StreamSkew()
        _ = skew.update(aheadMs: 9_000, now: 0)
        _ = skew.update(aheadMs: 9_000, now: 3)
        skew.reset()
        XCTAssertEqual(skew, StreamSkew())
        XCTAssertFalse(skew.update(aheadMs: .nan, now: 1))
    }
}

final class StreamStatsTests: XCTestCase {
    func testStatsLineWithDiag() {
        let line = StreamStats(shown: 1, late: 0, dropped: 0, queue: 2, diag: "dec 5 err 0 \"x\"\\\n ahead -12 off 3.5").line()
        XCTAssertEqual(line.last, 0x0A)
        let o = (try? JSONSerialization.jsonObject(with: line.dropLast(), options: [])) as? [String: Any]
        XCTAssertEqual(o?["diag"] as? String, "dec 5 err 0 x ahead -12 off 3.5")
        XCTAssertEqual(o?["queue"] as? Int, 2)
        XCTAssertEqual(StreamStats.plain(String(repeating: "a", count: 500)).count, 160)
    }

    func testStatsLine() {
        let line = StreamStats(shown: 58, late: 3, dropped: 2, queue: 7).line()
        XCTAssertEqual(String(decoding: line, as: UTF8.self), "{\"type\":\"streamStats\",\"shown\":58,\"late\":3,\"dropped\":2,\"queue\":7}\n")
        let o = (try? JSONSerialization.jsonObject(with: line.dropLast(), options: [])) as? [String: Any]
        XCTAssertEqual(o?["type"] as? String, "streamStats")
        XCTAssertEqual(o?["shown"] as? Int, 58)
        XCTAssertEqual(o?["late"] as? Int, 3)
        XCTAssertEqual(o?["dropped"] as? Int, 2)
        XCTAssertEqual(o?["queue"] as? Int, 7)
        XCTAssertEqual(o?.count, 5)
        XCTAssertEqual(line.filter { $0 == 0x0A }.count, 1)
        XCTAssertEqual(String(decoding: StreamStats().line(), as: UTF8.self), "{\"type\":\"streamStats\",\"shown\":0,\"late\":0,\"dropped\":0,\"queue\":0}\n")
        XCTAssertTrue(String(decoding: StreamStats(shown: -5, late: -1, dropped: -1, queue: -1).line(), as: UTF8.self).contains("\"shown\":0"))
    }

    func testDeviceStatsEncoding() {
        func object(_ stats: DeviceStats) -> [String: Any] {
            let data = WallProtocol.encode(.deviceStats(stats))
            XCTAssertEqual(data.last, 0x0A)
            return ((try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])) as? [String: Any]) ?? [:]
        }
        var o = object(DeviceStats(battery: 0.83, charging: true, tempC: nil, thermal: "fair", fps: 59.7, streaming: true, uptimeS: 3605.5))
        XCTAssertEqual(o["type"] as? String, "deviceStats")
        XCTAssertEqual(o["battery"] as! Double, 0.83, accuracy: 1e-9)
        XCTAssertEqual(o["charging"] as? Bool, true)
        XCTAssertTrue(o["tempC"] is NSNull)
        XCTAssertEqual(o["thermal"] as? String, "fair")
        XCTAssertEqual(o["fps"] as! Double, 59.7, accuracy: 1e-9)
        XCTAssertEqual(o["mode"] as? String, "STREAM")
        XCTAssertEqual(o["uptimeS"] as? Double, 3605.5)
        XCTAssertEqual(o.count, 8)
        // Unknown values go out as null; the mode is LOCAL when not streaming.
        o = object(DeviceStats(battery: nil, charging: nil, tempC: nil, thermal: nil, fps: nil, streaming: false, uptimeS: -3))
        XCTAssertTrue(o["battery"] is NSNull)
        XCTAssertTrue(o["charging"] is NSNull)
        XCTAssertTrue(o["thermal"] is NSNull)
        XCTAssertTrue(o["fps"] is NSNull)
        XCTAssertEqual(o["mode"] as? String, "LOCAL")
        XCTAssertEqual(o["uptimeS"] as? Double, 0)
        XCTAssertEqual(o.count, 8)
        let text = String(decoding: WallProtocol.encode(.deviceStats(DeviceStats(battery: 2, charging: false, tempC: 31.5, thermal: "nominal", fps: .nan, streaming: false, uptimeS: 1))), as: UTF8.self)
        XCTAssertTrue(text.contains("\"charging\":false"), text)
        XCTAssertTrue(text.contains("\"battery\":1"), text)
        XCTAssertTrue(text.contains("\"fps\":null"), text)
        XCTAssertTrue(text.contains("\"tempC\":31.5"), text)
    }

    func testQualityLabel() {
        // iPod touch: 1136x640 native.
        XCTAssertEqual(StreamQuality.label(width: 1136, height: 640, fps: 60, nativeLonger: 1136), "Q0")
        XCTAssertEqual(StreamQuality.label(width: 1136, height: 640, fps: 30, nativeLonger: 1136), "Q1")
        XCTAssertEqual(StreamQuality.label(width: 960, height: 540, fps: 30, nativeLonger: 1136), "Q2")
        XCTAssertEqual(StreamQuality.label(width: 720, height: 404, fps: 30, nativeLonger: 1136), "Q3")
        XCTAssertEqual(StreamQuality.label(width: 540, height: 304, fps: 20, nativeLonger: 1136), "Q4")
        // Portrait and a larger native size capped at 1280.
        XCTAssertEqual(StreamQuality.label(width: 590, height: 1280, fps: 60, nativeLonger: 2622), "Q0")
        XCTAssertEqual(StreamQuality.label(width: 442, height: 960, fps: 30, nativeLonger: 2622), "Q2")
        // A small screen looks the same at several levels.
        XCTAssertEqual(StreamQuality.label(width: 240, height: 432, fps: 30, nativeLonger: 432), "Q1-3")
        XCTAssertEqual(StreamQuality.label(width: 240, height: 432, fps: 60, nativeLonger: 432), "Q0")
        XCTAssertEqual(StreamQuality.label(width: 800, height: 600, fps: 25, nativeLonger: 1136), "Q?")
        XCTAssertEqual(StreamQuality.longerSide(native: 1136, level: 3), 720)
        XCTAssertEqual(StreamQuality.longerSide(native: 433, level: 0), 432)
        XCTAssertEqual(StreamQuality.longerSide(native: 1136, level: 9), 0)
    }
}

final class StreamClockTests: XCTestCase {
    func testMapping() {
        XCTAssertEqual(StreamClock.seconds(ptsMs: 1796155081788), 1796155081.788, accuracy: 1e-6)
        XCTAssertEqual(StreamClock.timebaseSeconds(wallTimeMs: 1796155081788.5), 1796155081.7885, accuracy: 1e-6)
        // A frame stamped for wall time W is due exactly when the timebase reads W / 1000.
        XCTAssertEqual(StreamClock.seconds(ptsMs: 5_000), StreamClock.timebaseSeconds(wallTimeMs: 5_000))
    }

    func testResyncRule() {
        // 15 ms off, a second since the last re-sync: yes.
        XCTAssertTrue(StreamClock.shouldResync(timebaseSeconds: 100.015, wallTimeMs: 100_000, sinceLastResync: 1.0))
        XCTAssertTrue(StreamClock.shouldResync(timebaseSeconds: 99.985, wallTimeMs: 100_000, sinceLastResync: 5))
        // Within 10 ms: leave it alone.
        XCTAssertFalse(StreamClock.shouldResync(timebaseSeconds: 100.009, wallTimeMs: 100_000, sinceLastResync: 5))
        // Off, but re-synced less than a second ago.
        XCTAssertFalse(StreamClock.shouldResync(timebaseSeconds: 100.5, wallTimeMs: 100_000, sinceLastResync: 0.9))
        XCTAssertFalse(StreamClock.shouldResync(timebaseSeconds: .nan, wallTimeMs: 100_000, sinceLastResync: 5))
    }

    func testLateFrames() {
        // 60 fps: one frame is 16.67 ms.
        XCTAssertFalse(StreamClock.isLate(ptsMs: 10_250, wallTimeMs: 10_000, fps: 60), "250 ms early, as the host sends them")
        XCTAssertFalse(StreamClock.isLate(ptsMs: 9_990, wallTimeMs: 10_000, fps: 60), "less than a frame late")
        XCTAssertTrue(StreamClock.isLate(ptsMs: 9_980, wallTimeMs: 10_000, fps: 60))
        XCTAssertFalse(StreamClock.isLate(ptsMs: 9_980, wallTimeMs: 10_000, fps: 30))
        XCTAssertTrue(StreamClock.isLate(ptsMs: 9_980, wallTimeMs: 10_000, fps: 0), "bad fps counts as 60")
    }
}

final class StreamFallbackTests: XCTestCase {
    func testStartsLocalAndSwitchesWhenTheKeyframeIsDue() {
        var f = StreamFallback()
        XCTAssertEqual(f.mode, .local)
        XCTAssertEqual(f.tick(now: 0, wallMs: 1000), .local)
        // Non-key frames alone never start the stream.
        f.frame(now: 0.1, keyframe: false, ptsMs: 1350)
        XCTAssertEqual(f.tick(now: 0.5, wallMs: 1500), .local)
        // Keyframe for wall time 2250 arrives at W = 2000: switch only once it is due.
        f.frame(now: 1.0, keyframe: true, ptsMs: 2250)
        XCTAssertEqual(f.tick(now: 1.1, wallMs: 2100), .local)
        XCTAssertEqual(f.tick(now: 1.25, wallMs: 2250), .stream)
        f.frame(now: 1.3, keyframe: false, ptsMs: 2300)
        XCTAssertEqual(f.tick(now: 1.4, wallMs: 2400), .stream)
    }

    func testFallsBackAfterTwoSecondsWithoutFrames() {
        var f = StreamFallback()
        f.frame(now: 0, keyframe: true, ptsMs: 0)
        XCTAssertEqual(f.tick(now: 0.1, wallMs: 100), .stream)
        XCTAssertEqual(f.tick(now: 1.99, wallMs: 1990), .stream)
        XCTAssertEqual(f.tick(now: 2.0, wallMs: 2000), .local)
        // Frames resume, but only a keyframe brings the stream back.
        f.frame(now: 2.5, keyframe: false, ptsMs: 2750)
        XCTAssertEqual(f.tick(now: 3.0, wallMs: 3000), .local)
        f.frame(now: 3.1, keyframe: true, ptsMs: 3350)
        XCTAssertEqual(f.tick(now: 3.2, wallMs: 3200), .local)
        XCTAssertEqual(f.tick(now: 3.4, wallMs: 3400), .stream)
    }

    func testResetGoesLocalAtOnce() {
        var f = StreamFallback()
        f.frame(now: 0, keyframe: true, ptsMs: 0)
        XCTAssertEqual(f.tick(now: 0.1, wallMs: 100), .stream)
        f.reset()
        XCTAssertEqual(f.mode, .local)
        XCTAssertEqual(f.tick(now: 0.2, wallMs: 200), .local)
        // A keyframe seen before the reset does not count afterwards.
        f.frame(now: 0.3, keyframe: false, ptsMs: 550)
        XCTAssertEqual(f.tick(now: 0.6, wallMs: 600), .local)
    }

    func testSteadyStreamStaysOnStream() {
        var f = StreamFallback()
        var now = 0.0
        f.frame(now: now, keyframe: true, ptsMs: 250)
        for i in 1...600 {
            now = Double(i) / 60
            f.frame(now: now, keyframe: i % 120 == 0, ptsMs: now * 1000 + 250)
            let mode = f.tick(now: now, wallMs: now * 1000)
            if now * 1000 >= 250 { XCTAssertEqual(mode, .stream) }
        }
    }
}
