import Foundation

/// PROTOCOL.md "Motion (v3)": the picture is shrunk to fit the wall, and with `effects.drift` on
/// it travels over the wall on a fresh path per picture, with a slow rotation sway.
struct MotionState: Equatable {
    /// Current Ken Burns pose (drift never zooms).
    var cxp: Double
    var cyp: Double
    /// Sway in radians, positive = clockwise as seen by the viewer.
    var theta: Double
    /// False: no path and no sway, the picture stands still.
    var enabled: Bool

    static let off = MotionState(cxp: 0.5, cyp: 0.5, theta: 0, enabled: false)
}

/// Where a picture goes: the picture point (`cx`, `cy`) (fractions, may be outside 0…1) sits at
/// B's centre, the picture is `width` x `height` mm and is rotated by `theta` about that point.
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
        var cx: Double
        var cy: Double
    }

    /// Pose `k` of picture `rev`; the hash arguments wrap as uint32.
    static func pose(rev: Int, k: UInt64) -> Pose {
        let r = UInt32(truncatingIfNeeded: rev)
        let base = UInt32(truncatingIfNeeded: k) &* 3
        // Drift never zooms (PROTOCOL.md, "Ken Burns path"): it only pans and sways.
        return Pose(cx: WallHash.hash(r, base &+ 1),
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
        return Pose(cx: a.cx + (b.cx - a.cx) * e, cy: a.cy + (b.cy - a.cy) * e)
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
        return MotionState(cxp: p.cx, cyp: p.cy, theta: sway(T: w / 1000), enabled: true)
    }

    /// The largest sway angle: with drift on the picture is sized to fit B even at this tilt.
    static let maxTheta = 4.5 * Double.pi / 180

    /// mm per image pixel: the whole picture fits inside B (at any sway angle with drift on),
    /// times the view's zoom.
    static func scale(bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double, zoom: Double, drift: Bool) -> Double {
        let s0: Double
        if drift {
            let cm = cos(maxTheta), nm = sin(maxTheta)
            s0 = min(b.w / (iw * cm + ih * nm), b.h / (iw * nm + ih * cm))
        } else {
            s0 = min(b.w / iw, b.h / ih)
        }
        return s0 * FX.clamp(zoom, 1, 8)
    }

    /// How far the centre of a `pw` x `ph` mm picture tilted by `theta` may be from B's centre.
    private static func travel(bounds b: MMRect, pw: Double, ph: Double, theta: Double) -> (rx: Double, ry: Double) {
        let c = cos(abs(theta)), n = sin(abs(theta))
        return (abs(b.w / 2 - (pw * c + ph * n) / 2), abs(b.h / 2 - (pw * n + ph * c) / 2))
    }

    private static let travelEps = 1e-9

    /// PROTOCOL.md "Placement": the picture is shrunk to fit B and it is the picture that moves
    /// over the wall. With motion off: no path, no sway.
    static func placement(bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                          view: WallView, motion m: MotionState) -> MotionPlacement? {
        guard b.isFinite, iw.isFinite, ih.isFinite, iw > 0, ih > 0, b.w > 0, b.h > 0,
              view.zoom.isFinite, view.cx.isFinite, view.cy.isFinite,
              m.cxp.isFinite, m.cyp.isFinite, m.theta.isFinite else { return nil }
        let theta = m.enabled ? m.theta : 0
        let cxp = m.enabled ? m.cxp : 0.5
        let cyp = m.enabled ? m.cyp : 0.5
        let s = scale(bounds: b, imageWidth: iw, imageHeight: ih, zoom: view.zoom, drift: m.enabled)
        let pw = iw * s, ph = ih * s
        guard s.isFinite, s > 0, pw.isFinite, ph.isFinite, pw > 0, ph > 0 else { return nil }
        let r = travel(bounds: b, pw: pw, ph: ph, theta: theta)
        // The picture's centre relative to B's centre, world mm.
        let dX = (1 - 2 * FX.clamp(cxp + (view.cx - 0.5), 0, 1)) * r.rx
        let dY = (1 - 2 * FX.clamp(cyp + (view.cy - 0.5), 0, 1)) * r.ry
        // The same offset along the picture's own axes.
        let lx = dX * cos(theta) + dY * sin(theta)
        let ly = -dX * sin(theta) + dY * cos(theta)
        let cx = 0.5 - lx / pw
        let cy = 0.5 - ly / ph
        guard cx.isFinite, cy.isFinite else { return nil }
        return MotionPlacement(s: s, cx: cx, cy: cy, theta: theta, width: pw, height: ph,
                               centerX: b.centerX, centerY: b.centerY)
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

    /// Two-finger gesture step using the displayed placement (pose and sway included): the
    /// picture point under the old centroid ends up under the new one, as far as clamping allows.
    /// An axis the picture cannot travel along keeps 0.5.
    static func pinch(view: WallView, motion m: MotionState, bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                      fromX: Double, fromY: Double, toX: Double, toY: Double, scale: Double) -> WallView {
        guard let before = placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, motion: m),
              scale.isFinite, scale > 0, fromX.isFinite, fromY.isFinite, toX.isFinite, toY.isFinite else { return view }
        let anchor = pictureFraction(atX: fromX, y: fromY, placement: before)
        let zoom = FX.clamp(view.zoom * scale, 1, 8)
        let theta = m.enabled ? m.theta : 0
        let cxp = m.enabled ? m.cxp : 0.5
        let cyp = m.enabled ? m.cyp : 0.5
        let s = Motion.scale(bounds: b, imageWidth: iw, imageHeight: ih, zoom: zoom, drift: m.enabled)
        let pw = iw * s, ph = ih * s
        let r = travel(bounds: b, pw: pw, ph: ph, theta: theta)
        // Where the picture's centre must be for the anchor to sit at the new centroid.
        let lx = (anchor.u - 0.5) * pw, ly = (anchor.v - 0.5) * ph
        let c = cos(theta), n = sin(theta)
        let dX = toX - b.centerX - (lx * c - ly * n)
        let dY = toY - b.centerY - (lx * n + ly * c)
        let cx = r.rx > travelEps ? (1 - dX / r.rx) / 2 - cxp + 0.5 : 0.5
        let cy = r.ry > travelEps ? (1 - dY / r.ry) / 2 - cyp + 0.5 : 0.5
        let result = WallView(zoom: zoom, cx: cx, cy: cy)
        guard result.zoom.isFinite, result.cx.isFinite, result.cy.isFinite else { return view }
        return result.clamped()
    }
}
