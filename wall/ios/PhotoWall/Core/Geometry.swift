import Foundation

/// A rectangle in millimetres (or any other unit; it is just four doubles). +x right, +y down.
struct MMRect: Equatable {
    var x: Double
    var y: Double
    var w: Double
    var h: Double

    var maxX: Double { return x + w }
    var maxY: Double { return y + h }
    var centerX: Double { return x + w / 2 }
    var centerY: Double { return y + h / 2 }
    var isFinite: Bool { return x.isFinite && y.isFinite && w.isFinite && h.isFinite }

    func union(_ other: MMRect) -> MMRect {
        let minX = min(x, other.x)
        let minY = min(y, other.y)
        let maxX = max(self.maxX, other.maxX)
        let maxY = max(self.maxY, other.maxY)
        return MMRect(x: minX, y: minY, w: maxX - minX, h: maxY - minY)
    }

    func contains(x px: Double, y py: Double) -> Bool {
        return px >= x && px <= maxX && py >= y && py <= maxY
    }

    func expanded(by d: Double) -> MMRect {
        return MMRect(x: x - d, y: y - d, w: w + 2 * d, h: h + 2 * d)
    }

    func offset(dx: Double, dy: Double) -> MMRect {
        return MMRect(x: x + dx, y: y + dy, w: w, h: h)
    }
}

/// The geometry section of PROTOCOL.md, verbatim.
enum Geometry {
    /// Where the image sits in world millimetres.
    struct ImagePlacement: Equatable {
        /// mm per image pixel
        var s: Double
        var left: Double
        var top: Double
        var width: Double
        var height: Double

        var rect: MMRect { return MMRect(x: left, y: top, w: width, h: height) }
    }

    static func screenRect(_ d: WallDevice) -> MMRect {
        return MMRect(x: d.x, y: d.y, w: d.widthMm * d.scale, h: d.heightMm * d.scale)
    }

    static func outerRect(_ d: WallDevice) -> MMRect {
        let w = d.widthMm * d.scale
        let h = d.heightMm * d.scale
        return MMRect(x: d.x - d.bezelX, y: d.y - d.bezelY, w: w + 2 * d.bezelX, h: h + 2 * d.bezelY)
    }

    /// Union of the outer rects of all devices (online or not). Nil when there are none or
    /// the result is not a finite rectangle.
    static func worldBounds(_ devices: [WallDevice]) -> MMRect? {
        guard let first = devices.first else { return nil }
        var bounds = outerRect(first)
        for d in devices.dropFirst() {
            bounds = bounds.union(outerRect(d))
        }
        return bounds.isFinite ? bounds : nil
    }

    /// Aspect-fill, centred placement of an `iw` x `ih` pixel image over `bounds`.
    static func imagePlacement(bounds: MMRect, imageWidth iw: Double, imageHeight ih: Double) -> ImagePlacement? {
        guard bounds.isFinite, iw.isFinite, ih.isFinite, iw > 0, ih > 0, bounds.w > 0, bounds.h > 0 else { return nil }
        let s = max(bounds.w / iw, bounds.h / ih)
        let left = bounds.centerX - iw * s / 2
        let top = bounds.centerY - ih * s / 2
        let p = ImagePlacement(s: s, left: left, top: top, width: iw * s, height: ih * s)
        return p.rect.isFinite && s.isFinite ? p : nil
    }

    /// The rectangle, in surface pixels of device `d`, into which the whole image is drawn.
    static func imageFrame(for d: WallDevice, bounds: MMRect, imageWidth iw: Double, imageHeight ih: Double) -> MMRect? {
        let w = d.widthMm * d.scale
        guard w.isFinite, w > 0, d.widthPx.isFinite, d.widthPx > 0,
              let p = imagePlacement(bounds: bounds, imageWidth: iw, imageHeight: ih) else { return nil }
        let ppm = d.widthPx / w
        let r = MMRect(x: (p.left - d.x) * ppm,
                       y: (p.top - d.y) * ppm,
                       w: iw * p.s * ppm,
                       h: ih * p.s * ppm)
        return r.isFinite ? r : nil
    }

    /// Convenience: frame for the device with `deviceId` given a whole state's devices.
    static func imageFrame(deviceId: String, devices: [WallDevice], imageWidth iw: Double, imageHeight ih: Double) -> MMRect? {
        guard let d = devices.first(where: { $0.id == deviceId }),
              let b = worldBounds(devices) else { return nil }
        return imageFrame(for: d, bounds: b, imageWidth: iw, imageHeight: ih)
    }
}

/// Maps world millimetres to view points for the arrange-mode map.
struct MapTransform: Equatable {
    /// points per mm
    var scale: Double
    var offsetX: Double
    var offsetY: Double

    func viewX(_ mm: Double) -> Double { return mm * scale + offsetX }
    func viewY(_ mm: Double) -> Double { return mm * scale + offsetY }
    func worldX(_ pt: Double) -> Double { return (pt - offsetX) / scale }
    func worldY(_ pt: Double) -> Double { return (pt - offsetY) / scale }

    func rect(_ r: MMRect) -> MMRect {
        return MMRect(x: viewX(r.x), y: viewY(r.y), w: r.w * scale, h: r.h * scale)
    }
}

enum MapLayout {
    /// Scale `bounds` (mm) to fit inside `area` (points), centred.
    static func fit(bounds: MMRect, into area: MMRect) -> MapTransform? {
        guard bounds.isFinite, area.isFinite, bounds.w > 0, bounds.h > 0, area.w > 0, area.h > 0 else { return nil }
        let scale = min(area.w / bounds.w, area.h / bounds.h)
        guard scale.isFinite, scale > 0 else { return nil }
        let offsetX = area.x + (area.w - bounds.w * scale) / 2 - bounds.x * scale
        let offsetY = area.y + (area.h - bounds.h * scale) / 2 - bounds.y * scale
        guard offsetX.isFinite, offsetY.isFinite else { return nil }
        return MapTransform(scale: scale, offsetX: offsetX, offsetY: offsetY)
    }

    /// The device whose screen rect (grown by `slop` mm) contains the point. When several do,
    /// the smallest one wins so a small device on top of a big one stays reachable; ties go to
    /// the higher order number.
    static func hitTest(x: Double, y: Double, devices: [WallDevice], slop: Double) -> String? {
        var best: (id: String, area: Double, order: Int)?
        for d in devices {
            let r = Geometry.screenRect(d)
            guard r.isFinite, r.expanded(by: max(0, slop)).contains(x: x, y: y) else { continue }
            let area = r.w * r.h
            if let b = best {
                if area < b.area || (area == b.area && d.order > b.order) {
                    best = (d.id, area, d.order)
                }
            } else {
                best = (d.id, area, d.order)
            }
        }
        return best?.id
    }
}
