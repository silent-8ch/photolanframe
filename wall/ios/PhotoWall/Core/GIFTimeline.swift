import Foundation

/// PROTOCOL.md "Animated GIFs": which frame to show at a wall time, identical on every device.
struct GIFTimeline: Equatable {
    /// Per-frame delays in ms, after the short-delay rule.
    let delays: [Int]
    /// `Dg`, the loop length in ms.
    let total: Int

    init(delaysMs: [Int]) {
        delays = delaysMs.map(GIFTimeline.effectiveDelay)
        total = delays.reduce(0, +)
    }

    /// From delays in seconds as ImageIO reports them.
    init(delaysSeconds: [Double]) {
        self.init(delaysMs: delaysSeconds.map(GIFTimeline.milliseconds))
    }

    var frameCount: Int { return delays.count }

    /// GIF delays are stored in hundredths of a second: recover hundredths × 10, undoing
    /// floating-point noise.
    static func milliseconds(fromSeconds s: Double) -> Int {
        guard s.isFinite, s > 0, s < 1_000 else { return 0 }
        return Int((s * 100).rounded()) * 10
    }

    /// A delay under 20 ms counts as 100 ms.
    static func effectiveDelay(_ ms: Int) -> Int {
        return ms < 20 ? 100 : ms
    }

    /// `t = (W - at) mod Dg`, with `t = 0` while `W < at`.
    func offset(wallTimeMs w: Double, at: Double) -> Double {
        guard total > 0, w.isFinite, at.isFinite, w >= at else { return 0 }
        let t = (w - at).truncatingRemainder(dividingBy: Double(total))
        return t.isFinite && t >= 0 ? t : 0
    }

    /// The frame whose interval `[start_j, start_j + delay_j)` contains `t`.
    func frameIndex(wallTimeMs w: Double, at: Double) -> Int {
        guard !delays.isEmpty else { return 0 }
        let t = offset(wallTimeMs: w, at: at)
        var start = 0.0
        for (j, d) in delays.enumerated() {
            start += Double(d)
            if t < start { return j }
        }
        return delays.count - 1
    }
}

/// Reads frame delays straight from GIF bytes (Graphic Control Extensions), so every platform
/// derives the timeline from the same numbers regardless of what its image decoder reports.
enum GIFParser {
    /// One entry per image in the file: its delay in ms (hundredths × 10), before the
    /// short-delay rule. Nil if the data is not a GIF. A truncated file yields the frames
    /// that were completely present.
    static func rawDelaysMs(_ data: Data) -> [Int]? {
        let bytes = [UInt8](data.prefix(64 * 1024 * 1024))
        let n = bytes.count
        guard n >= 13, bytes[0] == 0x47, bytes[1] == 0x49, bytes[2] == 0x46, bytes[3] == 0x38,
              bytes[4] == 0x37 || bytes[4] == 0x39, bytes[5] == 0x61 else { return nil }
        var i = 13
        if bytes[10] & 0x80 != 0 {
            i += 3 << (Int(bytes[10] & 0x07) + 1)
        }
        var delays: [Int] = []
        var pending = 0

        /// Skips a chain of data sub-blocks; false if the data ends first.
        func skipSubBlocks() -> Bool {
            while i < n {
                let size = Int(bytes[i])
                i += 1
                if size == 0 { return true }
                i += size
            }
            return false
        }

        while i < n {
            let block = bytes[i]
            i += 1
            switch block {
            case 0x21:                                  // extension
                guard i < n else { return delays }
                let label = bytes[i]
                i += 1
                if label == 0xF9, i + 4 < n, bytes[i] == 4 {
                    pending = (Int(bytes[i + 2]) | Int(bytes[i + 3]) << 8) * 10
                }
                if !skipSubBlocks() { return delays }
            case 0x2C:                                  // image descriptor
                guard i + 9 <= n else { return delays }
                let packed = bytes[i + 8]
                i += 9
                if packed & 0x80 != 0 {
                    i += 3 << (Int(packed & 0x07) + 1)
                }
                i += 1                                  // LZW minimum code size
                guard i <= n, skipSubBlocks() else { return delays }
                delays.append(pending)
                pending = 0
            case 0x3B:                                  // trailer
                return delays
            default:
                return delays                           // not a block we know: stop here
            }
        }
        return delays
    }
}

/// Which GIF frames to decode next so each is ready before the timeline needs it.
enum GIFPrefetch {
    static let window = 4

    /// Frames in the order they will be needed, starting with the first one that can still be
    /// ready on time given how long a decode takes. When decoding is slower than the frames
    /// last, this skips ahead instead of falling behind the shared timeline.
    static func plan(timeline: GIFTimeline, wallTimeMs w: Double, at: Double, decodeMs: Double, count: Int = window) -> [Int] {
        let n = timeline.frameCount
        guard n > 0, count > 0 else { return [] }
        let lead = decodeMs.isFinite ? min(max(decodeMs, 0), 5000) : 0
        let first = timeline.frameIndex(wallTimeMs: w + lead, at: at)
        return (0..<min(count, n)).map { (first + $0) % n }
    }

    /// The next frame worth decoding, or nil when everything in the plan is already decoded.
    static func next(timeline: GIFTimeline, wallTimeMs w: Double, at: Double, decodeMs: Double,
                     cached: Set<Int>, count: Int = window) -> Int? {
        return plan(timeline: timeline, wallTimeMs: w, at: at, decodeMs: decodeMs, count: count).first { !cached.contains($0) }
    }

    /// Decoded frames worth keeping: the one showing now and the ones coming up.
    static func keep(timeline: GIFTimeline, wallTimeMs w: Double, at: Double, decodeMs: Double, count: Int = window) -> Set<Int> {
        var set = Set(plan(timeline: timeline, wallTimeMs: w, at: at, decodeMs: 0, count: count))
        set.formUnion(plan(timeline: timeline, wallTimeMs: w, at: at, decodeMs: decodeMs, count: count))
        return set
    }

    /// Frames of the timeline that went by unshown when the screen moved from frame `from` to `to`.
    static func skipped(from: Int, to: Int, frameCount n: Int) -> Int {
        guard n > 1, from != to, from >= 0, to >= 0 else { return 0 }
        return ((to - from) % n + n) % n - 1
    }
}
