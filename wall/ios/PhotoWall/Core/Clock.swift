import Foundation

/// PROTOCOL.md "Clock (v6)": one straight segment of the bouncing clock. The centre of the plate
/// was at (`x`, `y`) mm moving at (`vx`, `vy`) mm/s at host time `at` (ms); `n` counts bounces.
struct WallClock: Equatable {
    var x: Double
    var y: Double
    var vx: Double
    var vy: Double
    var at: Double
    var n: Int64 = 0
}

/// The frame side of the clock: the text, its size, where it is and the rects that draw it.
enum ClockMath {
    static let plateAlpha = 0.45
    /// Digit height `H` in world mm: the clock is the same physical size on every wall.
    static let digitHeight = 5.0

    /// All in world mm.
    struct Sizes: Equatable {
        /// Digit height `H`.
        var h: Double
        /// Digit width `Wd`.
        var wd: Double
        /// Segment thickness (and the colon's width).
        var t: Double
        /// Gap between neighbouring glyphs.
        var g: Double
        /// Plate padding.
        var p: Double
        var plateW: Double
        var plateH: Double
    }

    /// The fixed size, `H = 5`: `Wd` 2.5, `t` 0.6, `g` 1, `p` 0.75, plate 16.1 × 6.5.
    static let sizes: Sizes = {
        let h = digitHeight
        let wd = 0.5 * h
        let t = 0.12 * h
        let g = 0.2 * h
        let p = 0.15 * h
        return Sizes(h: h, wd: wd, t: t, g: g, p: p, plateW: 4 * wd + t + 4 * g + 2 * p, plateH: h + 2 * p)
    }()

    // MARK: Time

    /// Hour (1–12) and minute (0–59) of the wall's local time; nil when the inputs are not finite.
    static func time(wallTimeMs w: Double, tzOffsetMin tz: Double) -> (h12: Int, minute: Int)? {
        let m = ((w + tz * 60000) / 60000).rounded(.down)
        guard m.isFinite else { return nil }
        let minute = mod(m, 60)
        let h24 = mod((m / 60).rounded(.down), 24)
        let h = mod(h24, 12)
        return (Int(h == 0 ? 12 : h), Int(minute))
    }

    /// `9:41`, `12:05`; empty when there is no time to show.
    static func text(wallTimeMs w: Double, tzOffsetMin tz: Double) -> String {
        guard let t = time(wallTimeMs: w, tzOffsetMin: tz) else { return "" }
        return "\(t.h12):" + (t.minute < 10 ? "0" : "") + "\(t.minute)"
    }

    /// The non-negative remainder.
    private static func mod(_ a: Double, _ n: Double) -> Double {
        let r = a.truncatingRemainder(dividingBy: n)
        return r < 0 ? r + n : r
    }

    // MARK: Glyphs

    /// The lit segments (`a`–`g`) of a digit; empty for anything else.
    static func segments(for digit: Int) -> String {
        switch digit {
        case 0: return "abcdef"
        case 1: return "bc"
        case 2: return "abdeg"
        case 3: return "abcdg"
        case 4: return "bcfg"
        case 5: return "acdfg"
        case 6: return "acdefg"
        case 7: return "abc"
        case 8: return "abcdefg"
        case 9: return "abcdfg"
        default: return ""
        }
    }

    /// One segment's rect relative to the top-left of its `Wd × H` cell.
    static func segmentRect(_ segment: Character, sizes s: Sizes) -> MMRect? {
        switch segment {
        case "a": return MMRect(x: 0, y: 0, w: s.wd, h: s.t)
        case "b": return MMRect(x: s.wd - s.t, y: 0, w: s.t, h: s.h / 2)
        case "c": return MMRect(x: s.wd - s.t, y: s.h / 2, w: s.t, h: s.h / 2)
        case "d": return MMRect(x: 0, y: s.h - s.t, w: s.wd, h: s.t)
        case "e": return MMRect(x: 0, y: s.h / 2, w: s.t, h: s.h / 2)
        case "f": return MMRect(x: 0, y: 0, w: s.t, h: s.h / 2)
        case "g": return MMRect(x: 0, y: s.h / 2 - s.t / 2, w: s.wd, h: s.t)
        default: return nil
        }
    }

    /// A digit's rects relative to its cell's top-left.
    static func digitRects(_ digit: Int, sizes s: Sizes) -> [MMRect] {
        return segments(for: digit).compactMap { segmentRect($0, sizes: s) }
    }

    /// The colon's two squares relative to the top-left of its `t × H` cell.
    static func colonRects(sizes s: Sizes) -> [MMRect] {
        return [MMRect(x: 0, y: 0.3 * s.h - s.t / 2, w: s.t, h: s.t),
                MMRect(x: 0, y: 0.7 * s.h - s.t / 2, w: s.t, h: s.t)]
    }

    /// Width of the glyph row for a text with `digits` digits and the colon.
    static func rowWidth(digits n: Int, sizes s: Sizes) -> Double {
        return Double(n) * s.wd + s.t + Double(n) * s.g
    }

    /// Every rect to fill for `text` (digits and one colon), in world mm, the row centred in `plate`.
    static func glyphRects(text: String, plate: MMRect, sizes s: Sizes) -> [MMRect] {
        let digits = text.filter { $0 != ":" }.count
        var x = plate.x + (plate.w - rowWidth(digits: digits, sizes: s)) / 2
        let y = plate.y + (plate.h - s.h) / 2
        var out: [MMRect] = []
        for ch in text {
            let cell: [MMRect]
            let width: Double
            if ch == ":" {
                cell = colonRects(sizes: s)
                width = s.t
            } else {
                cell = digitRects(ch.wholeNumberValue ?? -1, sizes: s)
                width = s.wd
            }
            for r in cell {
                out.append(MMRect(x: x + r.x, y: y + r.y, w: r.w, h: r.h))
            }
            x += width + s.g
        }
        return out
    }

    // MARK: Motion

    /// `centre = (x, y) + (vx, vy) * τ`, `τ = max(0, (W - at) / 1000)`; no drag.
    static func centre(_ c: WallClock, wallTimeMs w: Double) -> (x: Double, y: Double) {
        let tau = max(0, (w - c.at) / 1000)
        return (c.x + c.vx * tau, c.y + c.vy * tau)
    }

    static func plate(_ c: WallClock, wallTimeMs w: Double, sizes s: Sizes) -> MMRect {
        let p = centre(c, wallTimeMs: w)
        return MMRect(x: p.x - s.plateW / 2, y: p.y - s.plateH / 2, w: s.plateW, h: s.plateH)
    }

    /// `n mod 10` as a non-negative remainder.
    static func paletteIndex(_ n: Int64) -> Int {
        let count = Int64(Palette.colours.count)
        return Int(((n % count) + count) % count)
    }

    /// 0xRRGGBB: the device palette colour for bounce count `n`.
    static func colour(_ n: Int64) -> UInt32 {
        return Palette.colours[paletteIndex(n)]
    }

    /// Everything a frame draws for the clock at one moment, in world mm.
    struct Face: Equatable {
        var plate: MMRect
        var glyphs: [MMRect]
        var colour: UInt32
    }

    /// Nil when there is nothing drawable (a wall time or segment that is not finite).
    static func face(_ c: WallClock, wallTimeMs w: Double, tzOffsetMin tz: Double) -> Face? {
        let s = sizes
        let plate = self.plate(c, wallTimeMs: w, sizes: s)
        let text = self.text(wallTimeMs: w, tzOffsetMin: tz)
        guard plate.isFinite, !text.isEmpty else { return nil }
        return Face(plate: plate, glyphs: glyphRects(text: text, plate: plate, sizes: s), colour: colour(c.n))
    }
}
