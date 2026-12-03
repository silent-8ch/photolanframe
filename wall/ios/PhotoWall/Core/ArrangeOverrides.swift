import Foundation

/// Local, optimistic edits made in the arrange editor. They are shown instead of the host's
/// values until the host has had time to echo them back.
struct ArrangeOverrides {
    struct Entry: Equatable {
        var x: Double?
        var y: Double?
        var scale: Double?
        var bezelX: Double?
        var bezelY: Double?
        var rotation: Int?
        var stamp: TimeInterval
    }

    static let maxAge: TimeInterval = 1.0

    private(set) var entries: [String: Entry] = [:]
    private(set) var brightness: (value: Double, stamp: TimeInterval)?

    var isEmpty: Bool { return entries.isEmpty && brightness == nil }

    private mutating func edit(_ id: String, now: TimeInterval, _ body: (inout Entry) -> Void) {
        var e = entries[id] ?? Entry(x: nil, y: nil, scale: nil, bezelX: nil, bezelY: nil, rotation: nil, stamp: now)
        e.stamp = now
        body(&e)
        entries[id] = e
    }

    mutating func setPosition(id: String, x: Double, y: Double, now: TimeInterval) {
        edit(id, now: now) { $0.x = x; $0.y = y }
    }

    mutating func setScale(id: String, _ v: Double, now: TimeInterval) {
        edit(id, now: now) { $0.scale = v }
    }

    mutating func setBezelX(id: String, _ v: Double, now: TimeInterval) {
        edit(id, now: now) { $0.bezelX = v }
    }

    mutating func setBezelY(id: String, _ v: Double, now: TimeInterval) {
        edit(id, now: now) { $0.bezelY = v }
    }

    /// Only the value is overridden; the host does the size/bezel swap that goes with it.
    mutating func setRotation(id: String, _ v: Int, now: TimeInterval) {
        edit(id, now: now) { $0.rotation = v }
    }

    mutating func setBrightness(_ v: Double, now: TimeInterval) {
        brightness = (v, now)
    }

    mutating func remove(id: String) {
        entries[id] = nil
    }

    /// Called when a new state arrives: forget edits older than `maxAge`, except for the
    /// device currently being dragged.
    mutating func expire(now: TimeInterval, keeping activeId: String? = nil) {
        entries = entries.filter { $0.key == activeId || abs(now - $0.value.stamp) < ArrangeOverrides.maxAge }
        if let b = brightness, abs(now - b.stamp) >= ArrangeOverrides.maxAge {
            brightness = nil
        }
    }

    func apply(to devices: [WallDevice]) -> [WallDevice] {
        guard !entries.isEmpty else { return devices }
        return devices.map { d in
            guard let e = entries[d.id] else { return d }
            var d = d
            if let v = e.x { d.x = v }
            if let v = e.y { d.y = v }
            if let v = e.scale { d.scale = v }
            if let v = e.bezelX { d.bezelX = v }
            if let v = e.bezelY { d.bezelY = v }
            if let v = e.rotation { d.rotation = v }
            return d
        }
    }

    func brightness(over value: Double) -> Double {
        return brightness?.value ?? value
    }
}

enum Palette {
    /// Device colours by order (1-based, cycling), 0xRRGGBB.
    static let colours: [UInt32] = [0xE6194B, 0x3CB44B, 0x4363D8, 0xF58231, 0x911EB4,
                                    0x42D4F4, 0xF032E6, 0xBFEF45, 0xFABED4, 0x469990]

    static func rgb(forOrder order: Int) -> UInt32 {
        let n = colours.count
        let index = (((order - 1) % n) + n) % n
        return colours[index]
    }
}
