import Foundation

enum WallMode: String {
    case photo
    case arrange
}

struct WallDevice: Equatable {
    var id: String
    var name: String = ""
    var platform: String = ""
    var order: Int = 0
    var online: Bool = false
    var widthPx: Double = 0
    var heightPx: Double = 0
    var widthMm: Double = 0
    var heightMm: Double = 0
    var scale: Double = 1.0
    var x: Double = 0
    var y: Double = 0
    var bezelX: Double = 3.0
    var bezelY: Double = 8.0
    /// 0, 90, 180 or 270: how far the device is physically turned clockwise from upright portrait.
    var rotation: Int = 0
}

struct WallImage: Equatable {
    var rev: Int
    var width: Int
    var height: Int
    var port: Int
    var url: String
    /// Host clock (ms) at which frames start the transition to this picture; 0 when unknown.
    var at: Double = 0
    /// `kind` is `gif` (the fetched file is the original animated GIF); missing or anything else means still.
    var isGif: Bool = false
}

struct WallState: Equatable {
    var rev: Int = 0
    var mode: WallMode = .photo
    var brightness: Double = 1.0
    var image: WallImage?
    var devices: [WallDevice] = []
    // Effects (v2); the defaults are what a frame assumes when an old host omits them.
    var view = WallView()
    var effects = WallEffects()
    var tzOffsetMin: Double = 0
    var ball: WallBall?
    /// Streaming (v4): present when the host streams each device its slice as video.
    var stream: WallStream?
    /// PROTOCOL.md "Camera turn": while true, a frame in photo mode is a live mirror of its own
    /// front camera.
    var cameras: Bool = false
    /// Chimes (v5).
    var chimes = WallChimes()
    /// Clock (v6): non-nil while `effects.clock` is on.
    var clock: WallClock?

    func device(withId id: String) -> WallDevice? {
        return devices.first { $0.id == id }
    }
}

/// What a frame reports about itself in `hello`.
struct HelloInfo: Equatable {
    var id: String
    var name: String
    var platform: String = "ios"
    var widthPx: Int
    var heightPx: Int
    var widthMm: Double
    var heightMm: Double
}

/// Limits from the protocol's "Clamp" rule and the editor step sizes.
enum Limits {
    static let scaleRange: ClosedRange<Double> = 0.25...4.0
    static let bezelRange: ClosedRange<Double> = 0.0...50.0
    static let brightnessRange: ClosedRange<Double> = 0.05...1.0
    static let scaleStep = 0.01
    static let bezelStep = 0.5
    static let brightnessStep = 0.05

    static func clamp(_ value: Double, to range: ClosedRange<Double>) -> Double {
        guard value.isFinite else { return range.lowerBound }
        return min(max(value, range.lowerBound), range.upperBound)
    }
}
