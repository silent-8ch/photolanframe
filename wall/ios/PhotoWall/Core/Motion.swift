import Foundation

/// PROTOCOL.md "Motion (v3)": a fresh Ken Burns path per picture plus a slow rotation sway.
/// Replaces the v2 drift terms whenever `effects.drift` is true.
struct MotionState: Equatable {
    /// Current Ken Burns pose.
    var zp: Double
    var cxp: Double
    var cyp: Double
    /// Sway in radians, positive = clockwise as seen by the viewer.
    var theta: Double
    /// False reproduces v2 with drift off exactly (no rotation).
    var enabled: Bool

    static let off = MotionState(zp: 1, cxp: 0.5, cyp: 0.5, theta: 0, enabled: false)
}

/// Where a picture goes: the picture point (`cx`, `cy`) (fractions) sits at B's centre, the
/// picture is `width` x `height` mm and is rotated by `theta` about that point.
struct MotionPlacement: Equatable {
    /// mm per image pixel
    var s: Double
    var cx: Double
    var cy: Double
    var theta: Double
    var width: Double
    var height: Double
    var centerX: Double
    var centerY: Double
}

enum Motion {
    static let moveSeconds = 15.0

    struct Pose: Equatable {
        var z: Double
        var cx: Double
        var cy: Double
    }

    /// Pose `k` of picture `rev`; the hash arguments wrap as uint32.
    static func pose(rev: Int, k: UInt64) -> Pose {
        let r = UInt32(truncatingIfNeeded: rev)
        let base = UInt32(truncatingIfNeeded: k) &* 3
        return Pose(z: 1.15 + 0.85 * WallHash.hash(r, base),
                    cx: WallHash.hash(r, base &+ 1),
                    cy: WallHash.hash(r, base &+ 2))
    }

    /// The pose `tau` seconds after the picture's start: 15 s smoothstep moves between poses.
    static func currentPose(rev: Int, tau: Double) -> Pose {
        guard tau.isFinite, tau > 0 else { return pose(rev: rev, k: 0) }
        let q = tau / moveSeconds
        let whole = q.rounded(.down)
        let k = whole < 1.8e19 ? UInt64(whole) : 0
        let p = q - whole
        let e = p * p * (3 - 2 * p)
        let a = pose(rev: rev, k: k)
        let b = pose(rev: rev, k: k &+ 1)
        return Pose(z: a.z + (b.z - a.z) * e, cx: a.cx + (b.cx - a.cx) * e, cy: a.cy + (b.cy - a.cy) * e)
    }

    /// `θ = rad(3.0 * sin(2π T / 29) + 1.5 * sin(2π T / 47 + 0.7))`.
    static func sway(T: Double) -> Double {
        guard T.isFinite else { return 0 }
        let degrees = 3.0 * sin(2 * Double.pi * T / 29) + 1.5 * sin(2 * Double.pi * T / 47 + 0.7)
        return degrees * Double.pi / 180
    }

    /// Motion for picture `rev` that started at host time `at`, at wall time `w`.
    static func state(rev: Int, at: Double, wallTimeMs w: Double, enabled: Bool) -> MotionState {
        guard enabled, w.isFinite else { return .off }
        let tau = at.isFinite ? max(0, (w - at) / 1000) : 0
        let p = currentPose(rev: rev, tau: tau)
        return MotionState(zp: p.z, cxp: p.cx, cyp: p.cy, theta: sway(T: w / 1000), enabled: true)
    }

    /// `f = c + n * max(B.w, B.h) / min(B.w, B.h)`: the extra zoom that keeps the wall covered.
    static func coverFactor(bounds b: MMRect, theta: Double) -> Double {
        let c = cos(abs(theta)), n = sin(abs(theta))
        return c + n * max(b.w, b.h) / min(b.w, b.h)
    }

    static func placement(bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                          view: WallView, motion m: MotionState) -> MotionPlacement? {
        guard m.enabled else {
            // Exactly v2 with drift off.
            guard let p = ViewPlacement.placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, drift: .off) else { return nil }
            return MotionPlacement(s: p.s, cx: (b.centerX - p.left) / p.width, cy: (b.centerY - p.top) / p.height, theta: 0,
                                   width: p.width, height: p.height, centerX: b.centerX, centerY: b.centerY)
        }
        guard b.isFinite, iw.isFinite, ih.isFinite, iw > 0, ih > 0, b.w > 0, b.h > 0,
              view.zoom.isFinite, view.cx.isFinite, view.cy.isFinite,
              m.zp.isFinite, m.cxp.isFinite, m.cyp.isFinite, m.theta.isFinite else { return nil }
        let c = cos(abs(m.theta)), n = sin(abs(m.theta))
        let f = c + n * max(b.w, b.h) / min(b.w, b.h)
        let s0 = max(b.w / iw, b.h / ih)
        let z = FX.clamp(view.zoom * m.zp, 1, 8) * f
        let s = s0 * z
        let halfW = (b.w * c + b.h * n) / (2 * iw * s)
        let halfH = (b.w * n + b.h * c) / (2 * ih * s)
        let cx = halfW >= 0.5 ? 0.5 : FX.clamp(m.cxp + (view.cx - 0.5), halfW, 1 - halfW)
        let cy = halfH >= 0.5 ? 0.5 : FX.clamp(m.cyp + (view.cy - 0.5), halfH, 1 - halfH)
        let p = MotionPlacement(s: s, cx: cx, cy: cy, theta: m.theta, width: iw * s, height: ih * s,
                                centerX: b.centerX, centerY: b.centerY)
        return s.isFinite && p.width.isFinite && p.height.isFinite && cx.isFinite && cy.isFinite ? p : nil
    }

    /// The picture point (fractions of its width / height) shown at a world point.
    static func pictureFraction(atX x: Double, y: Double, placement p: MotionPlacement) -> (u: Double, v: Double) {
        let dx = x - p.centerX, dy = y - p.centerY
        let c = cos(p.theta), n = sin(p.theta)
        // Undo the clockwise rotation (y points down).
        let px = dx * c + dy * n
        let py = -dx * n + dy * c
        return (p.cx + px / p.width, p.cy + py / p.height)
    }

    /// The world point at which a picture fraction is shown.
    static func worldPoint(u: Double, v: Double, placement p: MotionPlacement) -> (x: Double, y: Double) {
        let px = (u - p.cx) * p.width, py = (v - p.cy) * p.height
        let c = cos(p.theta), n = sin(p.theta)
        return (p.centerX + px * c - py * n, p.centerY + px * n + py * c)
    }

    /// Two-finger gesture step using the displayed placement (pose, sway and cover factor
    /// included): the picture point under the old centroid ends up under the new one.
    static func pinch(view: WallView, motion m: MotionState, bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                      fromX: Double, fromY: Double, toX: Double, toY: Double, scale: Double) -> WallView {
        guard m.enabled else {
            return ViewPlacement.pinch(view: view, drift: .off, bounds: b, imageWidth: iw, imageHeight: ih,
                                       fromX: fromX, fromY: fromY, toX: toX, toY: toY, scale: scale)
        }
        guard let before = placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, motion: m),
              scale.isFinite, scale > 0, fromX.isFinite, fromY.isFinite, toX.isFinite, toY.isFinite else { return view }
        let anchor = pictureFraction(atX: fromX, y: fromY, placement: before)
        let zoom = FX.clamp(view.zoom * scale, 1, 8)
        let s = max(b.w / iw, b.h / ih) * FX.clamp(zoom * m.zp, 1, 8) * coverFactor(bounds: b, theta: m.theta)
        // Offset of the new centroid from B's centre, in the picture's own axes.
        let dx = toX - b.centerX, dy = toY - b.centerY
        let c = cos(m.theta), n = sin(m.theta)
        let px = dx * c + dy * n
        let py = -dx * n + dy * c
        // Effective centre that puts the anchor there, then back to `view` terms.
        let cx = anchor.u - px / (iw * s) - m.cxp + 0.5
        let cy = anchor.v - py / (ih * s) - m.cyp + 0.5
        let result = WallView(zoom: zoom, cx: cx, cy: cy)
        guard result.zoom.isFinite, result.cx.isFinite, result.cy.isFinite else { return view }
        return result.clamped()
    }
}
