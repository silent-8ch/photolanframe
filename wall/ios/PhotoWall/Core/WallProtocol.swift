import Foundation

enum FrameMessage: Equatable {
    case hello(HelloInfo)
    /// `t` is the sender's monotonic clock in ms.
    case ping(t: Double? = nil)
    case setMode(WallMode)
    case moveDevice(id: String, x: Double, y: Double)
    case setDevice(id: String, scale: Double?, bezelX: Double?, bezelY: Double?, rotation: Int? = nil)
    case setImage(url: String)
    case setBrightness(Double)
    case forget(id: String)
    case getState
    case setView(WallView)
    case setEffects(drift: Bool? = nil, transition: TransitionKind? = nil, overlay: OverlayKind? = nil, ball: Bool? = nil)
    case ripple(x: Double, y: Double)
    case nav(dir: Int)
    case ballMove(x: Double, y: Double)
    case ballThrow(x: Double, y: Double, vx: Double, vy: Double)
    case deviceStats(DeviceStats)
    /// PROTOCOL.md "Tilt": gravity in the interface axes; nil when unavailable.
    case sense(gravity: SenseVector?)
    case setCameras(on: Bool)
    case setChimes(on: Bool? = nil, volume: Double? = nil)
    case chimeNow
}

/// PROTOCOL.md "Device stats": sent on the control channel every 10 s. Nil fields go out as null.
struct DeviceStats: Equatable {
    static let interval = 10.0

    /// 0.0–1.0
    var battery: Double?
    var charging: Bool?
    var tempC: Double?
    /// "nominal" | "fair" | "serious" | "critical"
    var thermal: String?
    var fps: Double?
    var streaming: Bool
    var uptimeS: Double
}

enum HostMessage: Equatable {
    /// `t` echoes the ping's `t`; `host` is the host's wall clock in ms (absent on old hosts).
    case pong(t: Double?, host: Double?)
    case error(message: String)
    case state(WallState)
    /// A ripple event at world mm (`x`, `y`), host time `at` (ms).
    case ripple(x: Double, y: Double, at: Double)
    /// PROTOCOL.md "Chimes (v5)".
    case chime(ChimeEvent)
}

enum WallProtocol {
    static let serviceType = "_photowall._tcp."
    static let controlPort = 47801
    static let maxLineLength = 1 << 20
    static let maxDevices = 512
    static let maxStringLength = 4096

    // MARK: Encoding

    static func jsonObject(for message: FrameMessage) -> [String: Any] {
        switch message {
        case .hello(let h):
            return ["type": "hello", "id": h.id, "name": h.name, "platform": h.platform,
                    "widthPx": h.widthPx, "heightPx": h.heightPx,
                    "widthMm": finite(h.widthMm), "heightMm": finite(h.heightMm)]
        case .ping(let t):
            var o: [String: Any] = ["type": "ping"]
            if let t = t, t.isFinite { o["t"] = t }
            return o
        case .setMode(let mode):
            return ["type": "setMode", "mode": mode.rawValue]
        case .moveDevice(let id, let x, let y):
            return ["type": "moveDevice", "id": id, "x": finite(x), "y": finite(y)]
        case .setDevice(let id, let scale, let bezelX, let bezelY, let rotation):
            var o: [String: Any] = ["type": "setDevice", "id": id]
            if let v = scale { o["scale"] = finite(v) }
            if let v = bezelX { o["bezelX"] = finite(v) }
            if let v = bezelY { o["bezelY"] = finite(v) }
            if let v = rotation, Rotation.isValid(v) { o["rotation"] = v }
            return o
        case .setImage(let url):
            return ["type": "setImage", "url": url]
        case .setBrightness(let value):
            return ["type": "setBrightness", "value": finite(value)]
        case .forget(let id):
            return ["type": "forget", "id": id]
        case .getState:
            return ["type": "getState"]
        case .setView(let v):
            return ["type": "setView", "zoom": finite(v.zoom), "cx": finite(v.cx), "cy": finite(v.cy)]
        case .setEffects(let drift, let transition, let overlay, let ball):
            var o: [String: Any] = ["type": "setEffects"]
            if let v = drift { o["drift"] = v }
            if let v = transition { o["transition"] = v.rawValue }
            if let v = overlay { o["overlay"] = v.rawValue }
            if let v = ball { o["ball"] = v }
            return o
        case .ripple(let x, let y):
            return ["type": "ripple", "x": finite(x), "y": finite(y)]
        case .nav(let dir):
            return ["type": "nav", "dir": dir < 0 ? -1 : 1]
        case .ballMove(let x, let y):
            return ["type": "ballMove", "x": finite(x), "y": finite(y)]
        case .ballThrow(let x, let y, let vx, let vy):
            return ["type": "ballThrow", "x": finite(x), "y": finite(y), "vx": finite(vx), "vy": finite(vy)]
        case .deviceStats(let s):
            func number(_ v: Double?) -> Any { return v.flatMap { $0.isFinite ? $0 as Any : nil } ?? NSNull() }
            return ["type": "deviceStats",
                    "battery": number(s.battery.map { FX.clamp($0, 0, 1) }),
                    "charging": s.charging.map { $0 as Any } ?? NSNull(),
                    "tempC": number(s.tempC),
                    "thermal": s.thermal.map { $0 as Any } ?? NSNull(),
                    "fps": number(s.fps),
                    "mode": s.streaming ? "STREAM" : "LOCAL",
                    "uptimeS": finite(max(0, s.uptimeS))]
        case .sense(let gravity):
            let g: Any = gravity.flatMap { $0.isFinite ? [$0.x, $0.y, $0.z] as Any : nil } ?? NSNull()
            return ["type": "sense", "gravity": g]
        case .setCameras(let on):
            return ["type": "setCameras", "on": on]
        case .setChimes(let on, let volume):
            var o: [String: Any] = ["type": "setChimes"]
            if let v = on { o["on"] = v }
            if let v = volume, v.isFinite { o["volume"] = FX.clamp(v, 0, 1) }
            return o
        case .chimeNow:
            return ["type": "chimeNow"]
        }
    }

    /// One JSON object followed by `\n`.
    static func encode(_ message: FrameMessage) -> Data {
        let object = jsonObject(for: message)
        guard JSONSerialization.isValidJSONObject(object),
              var data = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return Data()
        }
        data.append(0x0A)
        return data
    }

    // MARK: Decoding

    /// Decodes one line from the host. Nil for malformed input and unknown types.
    static func decode(line: Data) -> HostMessage? {
        guard !line.isEmpty, line.count <= maxLineLength,
              let any = try? JSONSerialization.jsonObject(with: line, options: []),
              let object = any as? [String: Any],
              let type = object["type"] as? String else { return nil }
        switch type {
        case "pong":
            return .pong(t: optionalDouble(object["t"]), host: optionalDouble(object["host"]))
        case "error":
            return .error(message: string(object["message"], ""))
        case "state":
            return .state(decodeState(object))
        case "ripple":
            guard let x = optionalDouble(object["x"]), let y = optionalDouble(object["y"]),
                  let at = optionalDouble(object["at"]) else { return nil }
            return .ripple(x: x, y: y, at: at)
        case "chime":
            return decodeChime(object).map { .chime($0) }
        default:
            return nil
        }
    }

    static func decodeState(_ object: [String: Any]) -> WallState {
        var state = WallState()
        state.rev = int(object["rev"], 0)
        state.mode = WallMode(rawValue: string(object["mode"], "")) ?? .photo
        state.brightness = Limits.clamp(double(object["brightness"], 1.0), to: Limits.brightnessRange)
        if let image = object["image"] as? [String: Any] {
            state.image = WallImage(rev: int(image["rev"], 0),
                                    width: int(image["width"], 0),
                                    height: int(image["height"], 0),
                                    port: int(image["port"], 0),
                                    url: string(image["url"], ""),
                                    at: double(image["at"], 0),
                                    isGif: string(image["kind"], "still") == "gif")
        }
        if let view = object["view"] as? [String: Any] {
            state.view = WallView(zoom: double(view["zoom"], 1), cx: double(view["cx"], 0.5), cy: double(view["cy"], 0.5)).clamped()
        }
        if let fx = object["effects"] as? [String: Any] {
            state.effects.drift = bool(fx["drift"], true)
            state.effects.transition = TransitionKind(rawValue: string(fx["transition"], "")) ?? .fade
            state.effects.overlay = OverlayKind(rawValue: string(fx["overlay"], "")) ?? .none
            state.effects.ball = bool(fx["ball"], false)
            state.effects.clock = bool(fx["clock"], false)
        }
        if let stream = object["stream"] as? [String: Any] {
            let port = int(stream["port"], 0)
            let fps = double(stream["fps"], 60)
            if (1...65535).contains(port) {
                state.stream = WallStream(port: port, fps: fps >= 1 && fps <= 240 ? fps : 60)
            }
        }
        state.cameras = bool(object["cameras"], false)
        if let chimes = object["chimes"] as? [String: Any] {
            state.chimes.on = bool(chimes["on"], false)
            state.chimes.volume = volume(chimes["volume"])
        }
        state.tzOffsetMin = FX.clamp(double(object["tzOffsetMin"], 0), -1440, 1440)
        if let ball = object["ball"] as? [String: Any],
           let x = optionalDouble(ball["x"]), let y = optionalDouble(ball["y"]) {
            state.ball = WallBall(x: x, y: y, vx: double(ball["vx"], 0), vy: double(ball["vy"], 0), at: double(ball["at"], 0))
        }
        if let clock = object["clock"] as? [String: Any],
           let x = optionalDouble(clock["x"]), let y = optionalDouble(clock["y"]) {
            state.clock = WallClock(x: x, y: y, vx: double(clock["vx"], 0), vy: double(clock["vy"], 0),
                                    at: double(clock["at"], 0), n: int64(clock["n"], 0))
        }
        if let devices = object["devices"] as? [Any] {
            var seen = Set<String>()
            for case let d as [String: Any] in devices.prefix(maxDevices) {
                guard let id = d["id"] as? String, !id.isEmpty, id.count <= 128, !seen.contains(id) else { continue }
                seen.insert(id)
                state.devices.append(WallDevice(
                    id: id,
                    name: string(d["name"], ""),
                    platform: string(d["platform"], ""),
                    order: int(d["order"], 0),
                    online: bool(d["online"], false),
                    widthPx: double(d["widthPx"], 0),
                    heightPx: double(d["heightPx"], 0),
                    widthMm: double(d["widthMm"], 0),
                    heightMm: double(d["heightMm"], 0),
                    scale: double(d["scale"], 1.0),
                    x: double(d["x"], 0),
                    y: double(d["y"], 0),
                    bezelX: double(d["bezelX"], 3.0),
                    bezelY: double(d["bezelY"], 8.0),
                    rotation: rotation(d["rotation"])))
            }
        }
        return state
    }

    /// Nil without a usable `at` or `notes`. Notes with a voice outside 0–3, `hz` outside 20–2000
    /// or no `t` are dropped; a missing `hour` means false.
    static func decodeChime(_ object: [String: Any]) -> ChimeEvent? {
        guard let at = optionalDouble(object["at"]), let rawNotes = object["notes"] as? [Any] else { return nil }
        var notes: [ChimeNote] = []
        for case let n as [String: Any] in rawNotes.prefix(Chimes.maxNotes) {
            guard let voice = optionalDouble(n["voice"]), voice == voice.rounded(), voice >= 0, voice < 4,
                  let hz = optionalDouble(n["hz"]), Chimes.isValidHz(hz),
                  let t = optionalDouble(n["t"]) else { continue }
            notes.append(ChimeNote(voice: Int(voice), hz: hz, t: t, hour: bool(n["hour"], false)))
        }
        var players: [String] = []
        if let raw = object["players"] as? [Any] {
            for case let id as String in raw.prefix(Chimes.maxPlayers) where !id.isEmpty && id.count <= 128 {
                players.append(id)
            }
        }
        return ChimeEvent(at: at, volume: volume(object["volume"]), players: players, notes: notes)
    }

    // MARK: Image URL

    /// `http://<host>:<port>/image/<rev>`; IPv6 literals are bracketed.
    static func imageURL(host: String, port: Int, rev: Int) -> URL? {
        guard !host.isEmpty, (1...65535).contains(port), rev >= 0 else { return nil }
        var h = host
        if h.contains(":") && !h.hasPrefix("[") {
            h = "[" + h.replacingOccurrences(of: "%", with: "%25") + "]"
        }
        return URL(string: "http://\(h):\(port)/image/\(rev)")
    }

    // MARK: Helpers

    private static func finite(_ v: Double) -> Double {
        return v.isFinite ? v : 0
    }

    private static func double(_ any: Any?, _ fallback: Double) -> Double {
        guard let n = any as? NSNumber else { return fallback }
        let v = n.doubleValue
        return v.isFinite ? v : fallback
    }

    private static func optionalDouble(_ any: Any?) -> Double? {
        guard let n = any as? NSNumber else { return nil }
        let v = n.doubleValue
        return v.isFinite ? v : nil
    }

    /// 0–1; missing or invalid means the default 0.6.
    private static func volume(_ any: Any?) -> Double {
        guard let n = any as? NSNumber else { return WallChimes.defaultVolume }
        let v = n.doubleValue
        return v.isFinite ? FX.clamp(v, 0, 1) : WallChimes.defaultVolume
    }

    private static func int(_ any: Any?, _ fallback: Int) -> Int {
        guard let n = any as? NSNumber else { return fallback }
        let v = n.doubleValue
        guard v.isFinite, abs(v) < 1e15 else { return fallback }
        return Int(v.rounded())
    }

    /// A 64-bit integer; missing, not finite or out of range means the fallback.
    private static func int64(_ any: Any?, _ fallback: Int64) -> Int64 {
        guard let n = any as? NSNumber else { return fallback }
        let v = n.doubleValue
        guard v.isFinite, abs(v) < 9.2e18 else { return fallback }
        return n.int64Value
    }

    /// Exactly 0, 90, 180 or 270; missing or anything else means 0.
    private static func rotation(_ any: Any?) -> Int {
        guard let n = any as? NSNumber else { return 0 }
        let v = n.doubleValue
        guard v == 0 || v == 90 || v == 180 || v == 270 else { return 0 }
        return Int(v)
    }

    private static func bool(_ any: Any?, _ fallback: Bool) -> Bool {
        return (any as? NSNumber)?.boolValue ?? fallback
    }

    private static func string(_ any: Any?, _ fallback: String) -> String {
        guard let s = any as? String else { return fallback }
        return s.count > maxStringLength ? String(s.prefix(maxStringLength)) : s
    }
}

enum HostAddress {
    /// Cleans up a manually typed host (IP or hostname). Nil when empty or implausible.
    static func normalize(_ text: String?) -> String? {
        guard var s = text?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty else { return nil }
        if s.hasPrefix("[") && s.hasSuffix("]") {
            s = String(s.dropFirst().dropLast())
        }
        guard !s.isEmpty, s.count <= 253 else { return nil }
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-:%_")
        guard s.unicodeScalars.allSatisfy({ allowed.contains($0) }) else { return nil }
        return s
    }
}
