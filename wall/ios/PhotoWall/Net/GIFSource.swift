import Foundation
import ImageIO
import CoreGraphics

/// An animated GIF on disk: its timeline plus lazily decoded, fully composited frames.
/// Frames are decoded ahead of the shared timeline, one at a time on a private queue, and only
/// a handful are ever held. Everything except the decode itself is main-thread only.
final class GIFSource {
    static let maxFrames = 5000

    let timeline: GIFTimeline
    let width: Int
    let height: Int
    /// Rolling estimate of how long one frame takes to decode on this device, ms.
    private(set) var decodeMs = 30.0
    /// Decoded size relative to the GIF's own size (1 = full size).
    let decodeScale: Double

    private let source: CGImageSource
    private let maxPixelSize: Int
    private let queue = DispatchQueue(label: "p4u1.dd.photowall.gif", qos: .userInitiated)
    private var cache: [Int: CGImage] = [:]
    private var inFlight: Int?

    /// Nil unless the file is a GIF with more than one frame. `maxPixelSize` caps the decoded
    /// frames' longest side (pass the screen's, so a small device does not decode 2048 px frames).
    init?(url: URL, maxPixelSize: Int = 2048) {
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe),
              let src = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let type = CGImageSourceGetType(src), (type as String) == "com.compuserve.gif" else { return nil }
        let decodable = min(CGImageSourceGetCount(src), GIFSource.maxFrames)
        guard decodable > 1 else { return nil }
        // Frame count and delays come from the file's own bytes with the same rules as Android
        // (a truncated final frame is dropped, parsing stops at garbage between blocks), so Dg
        // is identical everywhere. ImageIO only supplies pixels; its own count and delays are
        // used only if the bytes cannot be parsed at all.
        if let raw = GIFParser.rawDelaysMs(data), !raw.isEmpty {
            let count = min(raw.count, decodable)
            guard count > 1 else { return nil }
            timeline = GIFTimeline(delaysMs: Array(raw.prefix(count)))
        } else {
            timeline = GIFTimeline(delaysSeconds: (0..<decodable).map { GIFSource.delaySeconds(src, index: $0) })
        }
        self.maxPixelSize = max(64, min(maxPixelSize, 2048))
        guard let first = GIFSource.decodeFrame(src, index: 0, maxPixelSize: self.maxPixelSize) else { return nil }
        source = src
        width = first.width
        height = first.height
        if let full = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
           let w = (full[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue, w > 0 {
            decodeScale = Double(first.width) / w
        } else {
            decodeScale = 1
        }
        cache[0] = first
    }

    /// The raw GIF delay of a frame in seconds as ImageIO reports it (unclamped where available).
    static func delaySeconds(_ source: CGImageSource, index: Int) -> Double {
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any],
              let gif = props[kCGImagePropertyGIFDictionary] as? [CFString: Any] else { return 0 }
        if let v = (gif[kCGImagePropertyGIFUnclampedDelayTime] as? NSNumber)?.doubleValue { return v }
        return (gif[kCGImagePropertyGIFDelayTime] as? NSNumber)?.doubleValue ?? 0
    }

    /// Decodes one frame as ImageIO composites it. Frames with alpha, or larger than
    /// `maxPixelSize`, are redrawn over black into an opaque bitmap of the right size.
    static func decodeFrame(_ source: CGImageSource, index: Int, maxPixelSize: Int = 2048) -> CGImage? {
        let options: [CFString: Any] = [kCGImageSourceShouldCacheImmediately: true]
        guard let raw = CGImageSourceCreateImageAtIndex(source, index, options as CFDictionary),
              raw.width > 0, raw.height > 0 else { return nil }
        let longest = max(raw.width, raw.height)
        let scale = longest > maxPixelSize ? Double(maxPixelSize) / Double(longest) : 1
        let opaque = raw.alphaInfo == .none || raw.alphaInfo == .noneSkipLast || raw.alphaInfo == .noneSkipFirst
        if scale == 1 && opaque { return raw }
        let w = max(1, Int((Double(raw.width) * scale).rounded()))
        let h = max(1, Int((Double(raw.height) * scale).rounded()))
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return raw }
        ctx.setFillColor(red: 0, green: 0, blue: 0, alpha: 1)
        ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
        ctx.interpolationQuality = scale < 1 ? .low : .none
        ctx.draw(raw, in: CGRect(x: 0, y: 0, width: w, height: h))
        return ctx.makeImage() ?? raw
    }

    /// Call every display frame. Returns the frame the shared timeline expects right now and its
    /// decoded image if it is ready, and keeps one decode running ahead of the timeline.
    /// `ready` runs on the main thread each time a decode lands.
    func service(wallTimeMs w: Double, at: Double, ready: @escaping () -> Void) -> (expected: Int, image: CGImage?) {
        let expected = timeline.frameIndex(wallTimeMs: w, at: at)
        let keep = GIFPrefetch.keep(timeline: timeline, wallTimeMs: w, at: at, decodeMs: decodeMs)
        if cache.count > keep.count || !cache.keys.allSatisfy(keep.contains) {
            cache = cache.filter { keep.contains($0.key) }
        }
        if inFlight == nil,
           let target = GIFPrefetch.next(timeline: timeline, wallTimeMs: w, at: at, decodeMs: decodeMs, cached: Set(cache.keys)) {
            inFlight = target
            let src = source
            let limit = maxPixelSize
            queue.async { [weak self] in
                let started = ProcessInfo.processInfo.systemUptime
                let image = GIFSource.decodeFrame(src, index: target, maxPixelSize: limit)
                let took = (ProcessInfo.processInfo.systemUptime - started) * 1000
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    self.inFlight = nil
                    self.decodeMs = self.decodeMs * 0.7 + min(max(took, 1), 2000) * 0.3
                    if let image = image {
                        self.cache[target] = image
                    }
                    ready()
                }
            }
        }
        return (expected, cache[expected])
    }

    /// Synchronous decode, for tests and one-off uses off the main thread.
    func decodeNow(_ index: Int) -> CGImage? {
        guard index >= 0, index < timeline.frameCount else { return nil }
        return queue.sync { GIFSource.decodeFrame(source, index: index, maxPixelSize: maxPixelSize) }
    }
}
