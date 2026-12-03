import XCTest
import ImageIO
import MobileCoreServices
@testable import PhotoWall

final class GIFSourceTests: XCTestCase {
    private var files: [URL] = []

    override func tearDown() {
        files.forEach { try? FileManager.default.removeItem(at: $0) }
        files = []
        super.tearDown()
    }

    private func tempFile(_ data: Data) -> URL {
        let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("giftest-\(UUID().uuidString).gif")
        try? data.write(to: url)
        files.append(url)
        return url
    }

    /// RGBA of one pixel (x from the left, y from the top).
    private func pixel(_ image: CGImage, _ x: Int, _ y: Int) -> [UInt8] {
        var buffer = [UInt8](repeating: 0, count: image.width * image.height * 4)
        let ctx = CGContext(data: &buffer, width: image.width, height: image.height, bitsPerComponent: 8,
                            bytesPerRow: image.width * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let o = (y * image.width + x) * 4
        return Array(buffer[o..<o + 4])
    }

    private func assertColour(_ image: CGImage?, _ x: Int, _ y: Int, _ rgb: [UInt8], file: StaticString = #file, line: UInt = #line) {
        guard let image = image else { return XCTFail("no image", file: file, line: line) }
        let p = pixel(image, x, y)
        for c in 0..<3 {
            XCTAssertEqual(Double(p[c]), Double(rgb[c]), accuracy: 12, "channel \(c) at (\(x),\(y)): \(p)", file: file, line: line)
        }
        XCTAssertEqual(p[3], 255, "opaque", file: file, line: line)
    }

    /// Builds a GIF of solid-colour frames with ImageIO.
    private func makeGIF(colours: [(CGFloat, CGFloat, CGFloat)], delays: [Double], size: Int = 16) -> URL {
        let url = tempFile(Data())
        let dest = CGImageDestinationCreateWithURL(url as CFURL, kUTTypeGIF, colours.count, nil)!
        for (i, c) in colours.enumerated() {
            let ctx = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
            ctx.setFillColor(red: c.0, green: c.1, blue: c.2, alpha: 1)
            ctx.fill(CGRect(x: 0, y: 0, width: size, height: size))
            let props: [CFString: Any] = [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFDelayTime: delays[i]]]
            CGImageDestinationAddImage(dest, ctx.makeImage()!, props as CFDictionary)
        }
        XCTAssertTrue(CGImageDestinationFinalize(dest))
        return url
    }

    func testGeneratedGIFDelaysAndFrames() {
        let url = makeGIF(colours: [(1, 0, 0), (0, 1, 0), (0, 0, 1), (1, 1, 1)], delays: [0.1, 0.05, 0.02, 0.01])
        guard let gif = GIFSource(url: url) else { return XCTFail("not recognised as an animated GIF") }
        XCTAssertEqual(gif.width, 16)
        XCTAssertEqual(gif.height, 16)
        XCTAssertEqual(gif.timeline.frameCount, 4)
        // 10 ms is under 20 ms -> counts as 100 ms. ImageIO's own clamping is not relied on.
        XCTAssertEqual(gif.timeline.delays, [100, 50, 20, 100])
        XCTAssertEqual(gif.timeline.total, 270)
        assertColour(gif.decodeNow(0), 8, 8, [255, 0, 0])
        assertColour(gif.decodeNow(1), 8, 8, [0, 255, 0])
        assertColour(gif.decodeNow(2), 8, 8, [0, 0, 255])
        assertColour(gif.decodeNow(3), 8, 8, [255, 255, 255])
        XCTAssertNil(gif.decodeNow(4))
        XCTAssertNil(gif.decodeNow(-1))
        // Timeline picks the frame from wall time alone.
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 5_000, at: 5_000), 0)
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 5_120, at: 5_000), 1)
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 5_160, at: 5_000), 2)
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 5_200, at: 5_000), 3)
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 5_270, at: 5_000), 0)
        XCTAssertEqual(gif.timeline.frameIndex(wallTimeMs: 4_000, at: 5_000), 0)
    }

    /// A hand-built 8x8 GIF: frame 0 is all red (20 cs); frame 1 is a 4x4 green patch at (2,2)
    /// with "do not dispose" (1 cs); frame 2 is full-size, transparent except a 2x2 blue corner (30 cs).
    /// Correct compositing shows the earlier frames through the later ones.
    func testPartialFramesAndTransparencyAreComposited() {
        let base64 = "R0lGODlhCAAIAJEAAAAAAP8AAAD/AAAA/yH/C05FVFNDQVBFMi4wAwEAAAAh+QQEFAAAACwAAAAACAAIAAACJUyYMGHChAkTJkyYMGHChAkTJkyYMGHChAkTJkyYMGHChAkTJgUAIfkEBAEAAAAsAgACAAQABAAAAgqUKFGiRIkSJUoFACH5BAUeAAAALAAAAAAIAAgAAAIl3AgQIMCNAAECBAgQIECAAAECBAgQIECAAAECBAgQIECAAAECBQA7"
        let url = tempFile(Data(base64Encoded: base64)!)
        guard let gif = GIFSource(url: url) else { return XCTFail("not recognised as an animated GIF") }
        XCTAssertEqual(gif.timeline.delays, [200, 100, 300], "1 cs counts as 100 ms")
        XCTAssertEqual(gif.width, 8)
        let f0 = gif.decodeNow(0)
        assertColour(f0, 0, 0, [255, 0, 0])
        assertColour(f0, 4, 4, [255, 0, 0])
        let f1 = gif.decodeNow(1)
        assertColour(f1, 0, 0, [255, 0, 0])
        assertColour(f1, 7, 7, [255, 0, 0])
        assertColour(f1, 3, 3, [0, 255, 0])
        assertColour(f1, 5, 5, [0, 255, 0])
        assertColour(f1, 6, 3, [255, 0, 0])
        let f2 = gif.decodeNow(2)
        assertColour(f2, 0, 0, [0, 0, 255])
        assertColour(f2, 1, 1, [0, 0, 255])
        assertColour(f2, 4, 4, [0, 255, 0])
        assertColour(f2, 7, 0, [255, 0, 0])
        // Random access after the fact still gives the composited frame.
        assertColour(gif.decodeNow(1), 3, 3, [0, 255, 0])
        assertColour(gif.decodeNow(0), 3, 3, [255, 0, 0])
    }

    /// Frames are decoded ahead of the timeline and are there when their time comes.
    func testServiceDecodesAheadAndFollowsTheTimeline() {
        let colours: [(CGFloat, CGFloat, CGFloat)] = (0..<12).map { (CGFloat($0) / 11, 0, 1 - CGFloat($0) / 11) }
        let url = makeGIF(colours: colours, delays: Array(repeating: 0.1, count: 12))
        guard let gif = GIFSource(url: url) else { return XCTFail("no gif") }
        XCTAssertEqual(gif.timeline.total, 1200)
        // At t = 0 frame 0 is ready at once (decoded with the file).
        var r = gif.service(wallTimeMs: 50_000, at: 50_000) {}
        XCTAssertEqual(r.expected, 0)
        XCTAssertNotNil(r.image)
        // Keep servicing at a fixed wall time until the look-ahead frames have landed.
        for _ in 0..<50 {
            let landed = expectation(description: "decode")
            var fulfilled = false
            let done = { if !fulfilled { fulfilled = true; landed.fulfill() } }
            _ = gif.service(wallTimeMs: 50_000, at: 50_000, ready: done)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: done)
            wait(for: [landed], timeout: 2)
        }
        // 250 ms later the timeline wants frame 2, and it is already decoded.
        r = gif.service(wallTimeMs: 50_250, at: 50_000) {}
        XCTAssertEqual(r.expected, 2)
        assertColour(r.image, 8, 8, [UInt8((2.0 / 11 * 255).rounded()), 0, UInt8(((1 - 2.0 / 11) * 255).rounded())])
        // A jump far ahead: the frame is not there yet, and is not faked.
        r = gif.service(wallTimeMs: 50_850, at: 50_000) {}
        XCTAssertEqual(r.expected, 8)
        XCTAssertNil(r.image)
        // A GIF joined late lands on the shared frame, not frame 0.
        XCTAssertEqual(gif.service(wallTimeMs: 50_000 + 1200 * 1000 + 730, at: 50_000) {}.expected, 7)
    }

    func testFramesAreCappedToTheRequestedPixelSize() {
        let url = makeGIF(colours: [(1, 0, 0), (0, 1, 0)], delays: [0.1, 0.1], size: 200)
        guard let gif = GIFSource(url: url, maxPixelSize: 100) else { return XCTFail("no gif") }
        XCTAssertEqual(gif.width, 100)
        XCTAssertEqual(gif.decodeNow(1)?.width, 100)
        assertColour(gif.decodeNow(1), 50, 50, [0, 255, 0])
    }

    // MARK: Raw delay parsing

    private let handmade = "R0lGODlhCAAIAJEAAAAAAP8AAAD/AAAA/yH/C05FVFNDQVBFMi4wAwEAAAAh+QQEFAAAACwAAAAACAAIAAACJUyYMGHChAkTJkyYMGHChAkTJkyYMGHChAkTJkyYMGHChAkTJgUAIfkEBAEAAAAsAgACAAQABAAAAgqUKFGiRIkSJUoFACH5BAUeAAAALAAAAAAIAAgAAAIl3AgQIMCNAAECBAgQIECAAAECBAgQIECAAAECBAgQIECAAAECBQA7"

    func testRawDelaysFromHandBuiltGIF() {
        let data = Data(base64Encoded: handmade)!
        // Delays in the file are 20, 1 and 30 hundredths.
        XCTAssertEqual(GIFParser.rawDelaysMs(data), [200, 10, 300])
        XCTAssertEqual(GIFTimeline(delaysMs: GIFParser.rawDelaysMs(data)!).delays, [200, 100, 300])
    }

    func testRawDelaysMatchImageIOForGeneratedGIF() {
        let delays = [0.1, 0.05, 0.02, 0.01, 0.0, 0.33, 2.5]
        let colours: [(CGFloat, CGFloat, CGFloat)] = delays.indices.map { (CGFloat($0) / 7, 0.5, 0.2) }
        let url = makeGIF(colours: colours, delays: delays)
        let data = try! Data(contentsOf: url)
        XCTAssertEqual(GIFParser.rawDelaysMs(data), [100, 50, 20, 10, 0, 330, 2500])
        XCTAssertEqual(GIFSource(url: url)?.timeline.delays, [100, 50, 20, 100, 100, 330, 2500])
    }

    func testRawDelaysDegenerateInput() {
        XCTAssertNil(GIFParser.rawDelaysMs(Data()))
        XCTAssertNil(GIFParser.rawDelaysMs(Data("not a gif at all".utf8)))
        XCTAssertNil(GIFParser.rawDelaysMs(Data("GIF89a".utf8)))
        XCTAssertEqual(GIFParser.rawDelaysMs(Data("GIF89a".utf8) + Data([8, 0, 8, 0, 0, 0, 0, 0x3B])), [])
        let data = Data(base64Encoded: handmade)!
        // Truncated inside the last frame: only the complete frames count. Never a crash.
        XCTAssertEqual(GIFParser.rawDelaysMs(data.prefix(data.count - 10)), [200, 10])
        for cut in stride(from: 0, to: data.count, by: 3) {
            _ = GIFParser.rawDelaysMs(data.prefix(cut))
        }
        var junk = data
        junk[40] = 0x99
        _ = GIFParser.rawDelaysMs(junk)
        // An image with no Graphic Control Extension before it has delay 0.
        var noGCE = Data("GIF87a".utf8) + Data([1, 0, 1, 0, 0, 0, 0])
        noGCE += Data([0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 0x01, 0, 0x3B])
        XCTAssertEqual(GIFParser.rawDelaysMs(noGCE), [0])
    }

    /// A GIF cut off inside its last frame: that frame is dropped from the timeline (as on
    /// Android), whatever the image decoder makes of it.
    func testTruncatedFinalFrameIsDroppedFromTheTimeline() {
        let data = Data(base64Encoded: handmade)!
        guard let gif = GIFSource(url: tempFile(data.prefix(data.count - 10))) else {
            // Acceptable too: the decoder refuses the damaged file and it is handled as a still.
            return
        }
        XCTAssertEqual(gif.timeline.delays, [200, 100])
        XCTAssertEqual(gif.timeline.total, 300)
    }

    func testDecodeScaleIsReported() {
        let url = makeGIF(colours: [(1, 0, 0), (0, 1, 0)], delays: [0.1, 0.1], size: 200)
        XCTAssertEqual(GIFSource(url: url, maxPixelSize: 100)?.decodeScale ?? 0, 0.5, accuracy: 1e-9)
        XCTAssertEqual(GIFSource(url: url)?.decodeScale ?? 0, 1, accuracy: 1e-9)
    }

    // MARK: Prefetch planning

    func testPrefetchPlan() {
        let t = GIFTimeline(delaysMs: [100, 100, 100, 100, 100, 100, 100, 100])
        // Fast decoder: start with the frame showing now.
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 10), [0, 1, 2, 3])
        // 60 ms to decode at t = 50: frame 0 will be over, so the first useful frame is 1.
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 60), [1, 2, 3, 4])
        // A slow device (250 ms per decode) skips ahead rather than falling behind.
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 250), [3, 4, 5, 6])
        // Wraps around the loop.
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_650, at: 1_000, decodeMs: 10), [6, 7, 0, 1])
        // Before the start everything is frame 0.
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 0, at: 1_000, decodeMs: 10), [0, 1, 2, 3])
        // Short GIFs and bad input.
        XCTAssertEqual(GIFPrefetch.plan(timeline: GIFTimeline(delaysMs: [100, 100]), wallTimeMs: 1_150, at: 1_000, decodeMs: 0), [1, 0])
        XCTAssertEqual(GIFPrefetch.plan(timeline: GIFTimeline(delaysMs: []), wallTimeMs: 0, at: 0, decodeMs: 0), [])
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: .nan), [0, 1, 2, 3])
        XCTAssertEqual(GIFPrefetch.plan(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: -5), [0, 1, 2, 3])
    }

    func testPrefetchNextAndKeep() {
        let t = GIFTimeline(delaysMs: [100, 100, 100, 100, 100, 100, 100, 100])
        XCTAssertEqual(GIFPrefetch.next(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 10, cached: []), 0)
        XCTAssertEqual(GIFPrefetch.next(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 10, cached: [0, 1]), 2)
        XCTAssertNil(GIFPrefetch.next(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 10, cached: [0, 1, 2, 3]))
        // Behind: the frame showing now is not decoded, but decoding it would finish too late.
        XCTAssertEqual(GIFPrefetch.next(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 250, cached: [7]), 3)
        // The frame on screen is kept together with the ones coming up.
        XCTAssertEqual(GIFPrefetch.keep(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 250), [0, 1, 2, 3, 4, 5, 6])
        XCTAssertEqual(GIFPrefetch.keep(timeline: t, wallTimeMs: 1_050, at: 1_000, decodeMs: 10), [0, 1, 2, 3])
    }

    func testSkippedCount() {
        XCTAssertEqual(GIFPrefetch.skipped(from: 2, to: 3, frameCount: 8), 0)
        XCTAssertEqual(GIFPrefetch.skipped(from: 2, to: 5, frameCount: 8), 2)
        XCTAssertEqual(GIFPrefetch.skipped(from: 7, to: 0, frameCount: 8), 0)
        XCTAssertEqual(GIFPrefetch.skipped(from: 6, to: 1, frameCount: 8), 2)
        XCTAssertEqual(GIFPrefetch.skipped(from: 3, to: 3, frameCount: 8), 0)
        XCTAssertEqual(GIFPrefetch.skipped(from: 0, to: 1, frameCount: 1), 0)
    }

    func testStillsAndJunkAreNotGIFSources() {
        XCTAssertNil(GIFSource(url: makeGIF(colours: [(1, 0, 0)], delays: [0.1])), "one frame is a still")
        XCTAssertNil(GIFSource(url: tempFile(Data("GIF89a but not really".utf8))))
        XCTAssertNil(GIFSource(url: tempFile(Data())))
        XCTAssertNil(GIFSource(url: URL(fileURLWithPath: "/nonexistent/x.gif")))
    }
}
