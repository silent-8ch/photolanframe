import Foundation

/// Physical pixel density by hardware model identifier (`hw.machine`).
enum PPI {
    static let table: [String: Double] = [
        // iPod touch 5 / 6 / 7
        "iPod5,1": 326, "iPod7,1": 326, "iPod9,1": 326,
        // iPhone 5s, 6, 6 Plus, 6s, 6s Plus, SE
        "iPhone6,1": 326, "iPhone6,2": 326,
        "iPhone7,2": 326, "iPhone7,1": 401,
        "iPhone8,1": 326, "iPhone8,2": 401, "iPhone8,4": 326,
        // iPhone 7, 7 Plus, 8, 8 Plus, X
        "iPhone9,1": 326, "iPhone9,3": 326, "iPhone9,2": 401, "iPhone9,4": 401,
        "iPhone10,1": 326, "iPhone10,4": 326, "iPhone10,2": 401, "iPhone10,5": 401,
        "iPhone10,3": 458, "iPhone10,6": 458,
        // XS, XS Max, XR
        "iPhone11,2": 458, "iPhone11,4": 458, "iPhone11,6": 458, "iPhone11,8": 326,
        // 11, 11 Pro, 11 Pro Max, SE 2
        "iPhone12,1": 326, "iPhone12,3": 458, "iPhone12,5": 458, "iPhone12,8": 326,
        // 12 mini, 12, 12 Pro, 12 Pro Max
        "iPhone13,1": 476, "iPhone13,2": 460, "iPhone13,3": 460, "iPhone13,4": 458,
        // 13 Pro, 13 Pro Max, 13 mini, 13, SE 3, 14, 14 Plus
        "iPhone14,2": 460, "iPhone14,3": 458, "iPhone14,4": 476, "iPhone14,5": 460,
        "iPhone14,6": 326, "iPhone14,7": 460, "iPhone14,8": 458,
        // iPad mini 2, 3, 4, 5, 6, 7
        "iPad4,4": 326, "iPad4,5": 326, "iPad4,6": 326,
        "iPad4,7": 326, "iPad4,8": 326, "iPad4,9": 326,
        "iPad5,1": 326, "iPad5,2": 326,
        "iPad11,1": 326, "iPad11,2": 326,
        "iPad14,1": 326, "iPad14,2": 326,
        "iPad16,1": 326, "iPad16,2": 326
    ]

    /// Splits "iPhone10,3" into ("iPhone", 10, 3).
    static func parse(_ model: String) -> (family: String, major: Int, minor: Int)? {
        guard let digitStart = model.firstIndex(where: { $0 >= "0" && $0 <= "9" }) else { return nil }
        let family = String(model[..<digitStart])
        let parts = model[digitStart...].split(separator: ",", omittingEmptySubsequences: false)
        guard !family.isEmpty, parts.count == 2, let major = Int(parts[0]), let minor = Int(parts[1]) else { return nil }
        return (family, major, minor)
    }

    static func fallback(isPad: Bool, scale: Double) -> Double {
        if isPad { return 264 }
        return scale >= 2.5 ? 460 : 326
    }

    static func lookup(model: String, isPad: Bool, scale: Double) -> Double {
        if let known = table[model] { return known }
        if let parsed = parse(model) {
            switch parsed.family {
            case "iPod":
                return 326
            case "iPhone" where parsed.major >= 15:
                return 460
            case "iPad":
                return 264
            default:
                break
            }
        }
        return fallback(isPad: isPad, scale: scale)
    }

    static func millimetres(pixels: Double, ppi: Double) -> Double {
        guard pixels.isFinite, ppi.isFinite, ppi > 0 else { return 0 }
        return pixels / ppi * 25.4
    }

    /// Builds the size part of `hello` from a view size in points.
    static func surface(widthPoints: Double, heightPoints: Double, nativeScale: Double, ppi: Double)
        -> (widthPx: Int, heightPx: Int, widthMm: Double, heightMm: Double)? {
        let w = (widthPoints * nativeScale).rounded()
        let h = (heightPoints * nativeScale).rounded()
        guard w.isFinite, h.isFinite, w >= 1, h >= 1, w < 100_000, h < 100_000 else { return nil }
        return (Int(w), Int(h), millimetres(pixels: w, ppi: ppi), millimetres(pixels: h, ppi: ppi))
    }
}
