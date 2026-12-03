import Foundation

/// Interface orientations named as UIKit names them, keyed by the protocol's `rotation`
/// (degrees the device has been physically turned clockwise from upright portrait).
enum WallOrientation: Int, CaseIterable {
    case portrait = 0
    case landscapeLeft = 90
    case portraitUpsideDown = 180
    case landscapeRight = 270

    var rotation: Int { return rawValue }
    var isLandscape: Bool { return self == .landscapeLeft || self == .landscapeRight }
}

/// What the app must do to draw upright for a given `rotation`.
struct OrientationPlan: Equatable {
    /// The interface orientation to force.
    let orientation: WallOrientation
    /// Degrees (0/90/180/270) the content view must additionally be turned counter-clockwise
    /// inside that interface orientation. Non-zero only when the OS refuses the wanted one.
    let contentTurn: Int

    /// True when the content view's width/height are swapped relative to the window.
    var swapsContentSize: Bool { return contentTurn % 180 != 0 }
}

enum Rotation {
    static let values = [0, 90, 180, 270]

    static func isValid(_ value: Int) -> Bool {
        return values.contains(value)
    }

    /// Anything that is not exactly 0, 90, 180 or 270 is treated as 0.
    static func normalize(_ value: Int) -> Int {
        return isValid(value) ? value : 0
    }

    /// The value the `Rotate` control sends: +90, wrapping 270 -> 0.
    static func next(_ value: Int) -> Int {
        return (normalize(value) + 90) % 360
    }

    /// PROTOCOL.md "Rotation" table, iOS column.
    static func orientation(for rotation: Int) -> WallOrientation {
        return WallOrientation(rawValue: normalize(rotation)) ?? .portrait
    }

    private static func distance(_ a: Int, _ b: Int) -> Int {
        let d = abs(a - b) % 360
        return min(d, 360 - d)
    }

    /// The orientation to force and the leftover turn for the content view. When the wanted
    /// orientation is not in `allowed`, the nearest allowed one (by angle; ties go to the
    /// smaller rotation value) is used and the content view makes up the difference.
    static func plan(rotation: Int, allowed: Set<WallOrientation>) -> OrientationPlan {
        let wanted = orientation(for: rotation)
        if allowed.contains(wanted) || allowed.isEmpty {
            return OrientationPlan(orientation: allowed.isEmpty ? .portrait : wanted,
                                   contentTurn: allowed.isEmpty ? wanted.rotation : 0)
        }
        let nearest = allowed.min { a, b in
            let da = distance(a.rotation, wanted.rotation)
            let db = distance(b.rotation, wanted.rotation)
            return da != db ? da < db : a.rotation < b.rotation
        } ?? .portrait
        return OrientationPlan(orientation: nearest,
                               contentTurn: ((wanted.rotation - nearest.rotation) % 360 + 360) % 360)
    }

    /// Orientations the OS will actually honour. iPhones without a home button refuse
    /// upside-down; iPod touches, iPads and home-button iPhones allow all four.
    static func allowedOrientations(model: String, isPad: Bool) -> Set<WallOrientation> {
        var all = Set(WallOrientation.allCases)
        if !allowsUpsideDown(model: model, isPad: isPad) {
            all.remove(.portraitUpsideDown)
        }
        return all
    }

    static func allowsUpsideDown(model: String, isPad: Bool) -> Bool {
        if isPad { return true }
        guard let parsed = PPI.parse(model) else { return false }
        switch parsed.family {
        case "iPod", "iPad":
            return true
        case "iPhone":
            if parsed.major <= 9 { return true }                                   // up to iPhone 7
            if parsed.major == 10 { return [1, 2, 4, 5].contains(parsed.minor) }   // 8 / 8 Plus, not X
            return model == "iPhone12,8" || model == "iPhone14,6"                  // SE 2, SE 3
        default:
            return false
        }
    }
}
