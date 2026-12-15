import Foundation

/// PROTOCOL.md "Streaming (v4)": what the host advertises in `state.stream`.
struct WallStream: Equatable {
    var port: Int
    var fps: Double = 60
}

/// The host's first line on the stream channel.
struct StreamInfo: Equatable {
    var width: Int
    var height: Int
    var fps: Double

    static func decode(line: Data) -> StreamInfo? {
        guard let any = try? JSONSerialization.jsonObject(with: line, options: []),
              let o = any as? [String: Any], o["type"] as? String == "streamInfo",
              let w = (o["width"] as? NSNumber)?.doubleValue, let h = (o["height"] as? NSNumber)?.doubleValue,
              w.isFinite, h.isFinite, w >= 1, h >= 1, w <= 16384, h <= 16384 else { return nil }
        let fps = (o["fps"] as? NSNumber)?.doubleValue ?? 60
        return StreamInfo(width: Int(w), height: Int(h), fps: fps.isFinite && fps >= 1 && fps <= 240 ? fps : 60)
    }
}

/// One access unit from the stream.
struct StreamPacket: Equatable {
    /// Presentation wall time, ms (host clock).
    var ptsMs: Int64
    var keyframe: Bool
    /// Annex-B, start codes included.
    var payload: Data
}

/// Frames the stream channel: one JSON line (`streamInfo`), then
/// `uint32 BE length | int64 BE pts ms | uint8 flags | payload` packets.
struct StreamParser {
    enum Event: Equatable {
        case info(StreamInfo)
        case packet(StreamPacket)
        /// The stream is not what the protocol says; the connection should be dropped.
        case failed
    }

    static let maxInfoLine = 4096
    static let maxPayload = 8 * 1024 * 1024
    static let headerSize = 13

    private var buffer = Data()
    private var gotInfo = false
    private var dead = false

    var bufferedByteCount: Int { return buffer.count }

    /// `{"type":"streamHello","id":"<device id>"}` + newline.
    static func hello(deviceId: String) -> Data {
        let object: [String: Any] = ["type": "streamHello", "id": deviceId]
        guard var data = try? JSONSerialization.data(withJSONObject: object, options: []) else { return Data() }
        data.append(0x0A)
        return data
    }

    mutating func reset() {
        buffer = Data()
        gotInfo = false
        dead = false
    }

    mutating func append(_ data: Data) -> [Event] {
        guard !dead else { return [] }
        buffer.append(data)
        var events: [Event] = []
        var offset = buffer.startIndex

        if !gotInfo {
            guard let nl = buffer[offset...].firstIndex(of: 0x0A) else {
                if buffer.count > StreamParser.maxInfoLine { return fail(&events) }
                return []
            }
            guard nl - offset <= StreamParser.maxInfoLine,
                  let info = StreamInfo.decode(line: Data(buffer[offset..<nl])) else { return fail(&events) }
            gotInfo = true
            events.append(.info(info))
            offset = buffer.index(after: nl)
        }

        while buffer.endIndex - offset >= StreamParser.headerSize {
            let length = StreamParser.uint32(buffer, at: offset)
            guard length <= StreamParser.maxPayload else { return fail(&events) }
            let total = StreamParser.headerSize + Int(length)
            guard buffer.endIndex - offset >= total else { break }
            let pts = Int64(bitPattern: StreamParser.uint64(buffer, at: offset + 4))
            let flags = buffer[offset + 12]
            let start = offset + StreamParser.headerSize
            events.append(.packet(StreamPacket(ptsMs: pts, keyframe: flags & 1 != 0, payload: Data(buffer[start..<start + Int(length)]))))
            offset += total
        }
        buffer = Data(buffer[offset...])
        return events
    }

    private mutating func fail(_ events: inout [Event]) -> [Event] {
        dead = true
        buffer = Data()
        events.append(.failed)
        return events
    }

    private static func uint32(_ d: Data, at i: Data.Index) -> UInt32 {
        return UInt32(d[i]) << 24 | UInt32(d[i + 1]) << 16 | UInt32(d[i + 2]) << 8 | UInt32(d[i + 3])
    }

    private static func uint64(_ d: Data, at i: Data.Index) -> UInt64 {
        return UInt64(uint32(d, at: i)) << 32 | UInt64(uint32(d, at: i + 4))
    }
}

/// Annex-B H.264 helpers: splitting into NAL units and repacking as AVCC (length-prefixed).
enum H264 {
    static let typeSlice: UInt8 = 1
    static let typeIDR: UInt8 = 5
    static let typeSEI: UInt8 = 6
    static let typeSPS: UInt8 = 7
    static let typePPS: UInt8 = 8
    static let typeAUD: UInt8 = 9

    static func nalType(_ nal: Data) -> UInt8 {
        return nal.first.map { $0 & 0x1F } ?? 0
    }

    /// NAL units of an Annex-B byte stream, without start codes (3- or 4-byte) or trailing zeros.
    static func splitNALUnits(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        let n = bytes.count
        var nals: [Data] = []
        var start: Int?
        var i = 0
        func close(at end: Int) {
            guard let s = start else { return }
            var e = end
            while e > s && bytes[e - 1] == 0 { e -= 1 }
            if e > s { nals.append(Data(bytes[s..<e])) }
        }
        while i + 2 < n {
            if bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1 {
                close(at: i)
                start = i + 3
                i += 3
            } else {
                i += 1
            }
        }
        close(at: n)
        return nals
    }

    /// The last SPS and PPS in an access unit, if it carries both.
    static func parameterSets(_ nals: [Data]) -> (sps: Data, pps: Data)? {
        guard let sps = nals.last(where: { nalType($0) == typeSPS }),
              let pps = nals.last(where: { nalType($0) == typePPS }) else { return nil }
        return (sps, pps)
    }

    static func containsIDR(_ nals: [Data]) -> Bool {
        return nals.contains { nalType($0) == typeIDR }
    }

    /// AVCC sample data: each NAL prefixed with its 4-byte big-endian length. Parameter sets and
    /// access unit delimiters are left out (they travel in the format description).
    static func avcc(_ nals: [Data]) -> Data {
        var out = Data()
        for nal in nals {
            let type = nalType(nal)
            if type == typeSPS || type == typePPS || type == typeAUD || nal.isEmpty { continue }
            let length = UInt32(nal.count)
            out.append(contentsOf: [UInt8(length >> 24), UInt8(length >> 16 & 0xFF), UInt8(length >> 8 & 0xFF), UInt8(length & 0xFF)])
            out.append(nal)
        }
        return out
    }
}

/// Wall time <-> the display layer's control timebase (seconds).
enum StreamClock {
    static let resyncInterval = 1.0
    static let resyncThreshold = 0.010

    /// A sample's presentation timestamp: its wall time in seconds.
    static func seconds(ptsMs: Int64) -> Double {
        return Double(ptsMs) / 1000
    }

    /// What the timebase should read at wall time `W` ms.
    static func timebaseSeconds(wallTimeMs w: Double) -> Double {
        return w / 1000
    }

    /// Re-sync at most once a second, and only if the timebase is off by more than 10 ms.
    static func shouldResync(timebaseSeconds t: Double, wallTimeMs w: Double, sinceLastResync dt: Double) -> Bool {
        guard t.isFinite, w.isFinite else { return false }
        return dt >= resyncInterval && abs(t - timebaseSeconds(wallTimeMs: w)) > resyncThreshold
    }

    /// A frame is late (decode but do not show) once it is more than one frame behind.
    static func isLate(ptsMs: Int64, wallTimeMs w: Double, fps: Double) -> Bool {
        let frame = 1000 / (fps > 0 ? fps : 60)
        return Double(ptsMs) < w - frame
    }
}

/// Stream vs local rendering: local whenever there is no stream or no frame for 2 s; back to
/// the stream at the next keyframe (when that keyframe is due on screen).
struct StreamFallback {
    enum Mode: Equatable { case local, stream }

    static let timeout = 2.0

    private(set) var mode = Mode.local
    private var lastFrame: Double?
    private var keyframeDueMs: Double?

    /// No stream (not advertised, not connected, closed): render locally.
    mutating func reset() {
        mode = .local
        lastFrame = nil
        keyframeDueMs = nil
    }

    /// A frame was handed to the decoder at monotonic time `now` (s) for wall time `ptsMs`.
    mutating func frame(now: Double, keyframe: Bool, ptsMs: Double) {
        lastFrame = now
        if mode == .local, keyframe, keyframeDueMs == nil {
            keyframeDueMs = ptsMs
        }
    }

    /// Call regularly. `now` is monotonic seconds, `wallMs` is wall time W.
    mutating func tick(now: Double, wallMs: Double) -> Mode {
        if let last = lastFrame {
            if now - last >= StreamFallback.timeout {
                reset()
            } else if mode == .local, let due = keyframeDueMs, wallMs >= due {
                mode = .stream
                keyframeDueMs = nil
            }
        } else if mode == .stream {
            reset()
        }
        return mode
    }
}

/// Picking which decoded frame to put on screen at a wall time.
enum StreamQueue {
    /// Index of the newest frame that is due (its wall time has come, to within half a frame),
    /// given presentation times in ascending order. Nil when nothing is due yet.
    static func dueIndex(pts: [Int64], wallMs: Double, frameMs: Double) -> Int? {
        guard wallMs.isFinite else { return nil }
        let limit = wallMs + (frameMs.isFinite && frameMs > 0 ? frameMs : 0) / 2
        var result: Int?
        for (i, p) in pts.enumerated() {
            if Double(p) <= limit { result = i } else { break }
        }
        return result
    }
}

/// A device whose wall clock is far behind the host's never finds a frame due: every packet
/// stays in the future until the backlog is thrown away. When the newest packet stays further
/// ahead than any host's lead for a few seconds, frames are timed by their arrival instead
/// (shifted by `skewMs`), which gives up exact sync with the other devices but shows the video.
struct StreamSkew: Equatable {
    /// More than the longest lead a host uses (2 s).
    static let maxAheadMs = 3000.0
    /// How far ahead of now the newest packet is placed.
    static let targetMs = 400.0
    /// The clock must look wrong for this long (s) before anything is shifted.
    static let persistS = 3.0
    /// A shift is redone when the newest packet has drifted this far from where it was put.
    static let redoAheadMs = 1500.0
    static let redoBehindMs = -500.0

    /// Subtracted from every presentation time; 0 while the clock is trusted.
    private(set) var skewMs = 0.0
    private var aheadSince: Double?

    mutating func reset() {
        skewMs = 0
        aheadSince = nil
    }

    /// `aheadMs` is the newest packet's presentation time minus wall time, unshifted; `now` is
    /// monotonic seconds. True when `skewMs` changed.
    mutating func update(aheadMs: Double, now: Double) -> Bool {
        guard aheadMs.isFinite, now.isFinite else { return false }
        if aheadMs > StreamSkew.maxAheadMs {
            if skewMs == 0 {
                guard let since = aheadSince else {
                    aheadSince = now
                    return false
                }
                guard now - since >= StreamSkew.persistS else { return false }
                skewMs = aheadMs - StreamSkew.targetMs
                return true
            }
            let placed = aheadMs - skewMs
            if placed > StreamSkew.redoAheadMs || placed < StreamSkew.redoBehindMs {
                skewMs = aheadMs - StreamSkew.targetMs
                return true
            }
            return false
        }
        // The clock is plausible (again).
        aheadSince = nil
        if skewMs != 0 {
            skewMs = 0
            return true
        }
        return false
    }
}

/// PROTOCOL.md "Adaptive stream quality": what a streaming device reports every second.
struct StreamStats: Equatable {
    var shown = 0
    var late = 0
    var dropped = 0
    var queue = 0
    /// Free text about the decoder for the host's log; left out of the line when nil.
    var diag: String? = nil

    /// `{"type":"streamStats","shown":N,"late":N,"dropped":N,"queue":N}` + newline, with
    /// `"diag":"..."` added when there is one.
    func line() -> Data {
        var text = "{\"type\":\"streamStats\",\"shown\":\(max(0, shown)),\"late\":\(max(0, late)),\"dropped\":\(max(0, dropped)),\"queue\":\(max(0, queue))"
        if let diag = diag {
            text += ",\"diag\":\"\(StreamStats.plain(diag))\""
        }
        text += "}\n"
        return Data(text.utf8)
    }

    /// Letters, digits, spaces and a little punctuation only (nothing JSON needs escaped), at most 160 characters.
    static func plain(_ text: String) -> String {
        let allowed = Set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 .:+-_/")
        return String(text.filter { allowed.contains($0) }.prefix(160))
    }
}

/// The host's quality levels, to label the stream in the HUD (the level itself is not sent).
enum StreamQuality {
    static let levels: [(fps: Double, cap: Int)] = [(60, 1280), (30, 1280), (30, 960), (30, 720), (20, 540)]

    /// The longer side the host renders for a device whose own longer side is `native` at `level`:
    /// scaled down to the cap, each side rounded down to even.
    static func longerSide(native: Int, level: Int) -> Int {
        guard levels.indices.contains(level), native > 0 else { return 0 }
        return max(16, min(native, levels[level].cap) / 2 * 2)
    }

    /// "Q0" … "Q4", or a range such as "Q1-3" when a small screen makes several levels look the
    /// same, or "Q?" when the stream matches none.
    static func label(width: Int, height: Int, fps: Double, nativeLonger: Int) -> String {
        let longer = max(width, height)
        let matches = levels.indices.filter { i in
            abs(levels[i].fps - fps) < 0.5 && abs(longerSide(native: nativeLonger, level: i) - longer) <= 2
        }
        guard let first = matches.first, let last = matches.last else { return "Q?" }
        return first == last ? "Q\(first)" : "Q\(first)-\(last)"
    }
}
