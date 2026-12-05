import Foundation

/// The wall view: zoom and the picture point (as fractions) shown at the centre of `B`.
struct WallView: Equatable {
    var zoom: Double = 1.0
    var cx: Double = 0.5
    var cy: Double = 0.5

    static let identity = WallView()

    /// Host clamps: zoom 1–8, cx / cy 0–1. Non-finite values fall back to the defaults.
    func clamped() -> WallView {
        return WallView(zoom: zoom.isFinite ? FX.clamp(zoom, 1, 8) : 1,
                        cx: cx.isFinite ? FX.clamp(cx, 0, 1) : 0.5,
                        cy: cy.isFinite ? FX.clamp(cy, 0, 1) : 0.5)
    }
}

enum TransitionKind: String, CaseIterable {
    case fade, wipe, none
}

enum OverlayKind: String, CaseIterable {
    case none, snow, rain, fireflies, sweep
}

struct WallEffects: Equatable {
    var drift = true
    var transition = TransitionKind.fade
    var overlay = OverlayKind.none
    var ball = false
    /// Clock (v6); switched only from the host's control page.
    var clock = false
}

/// One ball segment: position and velocity (mm, mm/s) at host time `at` (ms).
struct WallBall: Equatable {
    var x: Double
    var y: Double
    var vx: Double
    var vy: Double
    var at: Double
}

/// Small shared helpers from the "Effects (v2)" preamble.
enum FX {
    static func clamp(_ v: Double, _ lo: Double, _ hi: Double) -> Double {
        return min(max(v, lo), hi)
    }

    static func frac(_ v: Double) -> Double {
        return v - v.rounded(.down)
    }
}

// MARK: - View, drift and picture placement

struct DriftValues: Equatable {
    var zoom: Double
    var x: Double
    var y: Double

    static let off = DriftValues(zoom: 1, x: 0, y: 0)
}

enum Drift {
    static func values(T: Double, enabled: Bool) -> DriftValues {
        guard enabled, T.isFinite else { return .off }
        return DriftValues(zoom: 1.10 + 0.08 * sin(2 * Double.pi * T / 97),
                           x: 0.06 * sin(2 * Double.pi * T / 131),
                           y: 0.06 * sin(2 * Double.pi * T / 173 + 1.3))
    }
}

enum ViewPlacement {
    static let easeTime = 0.12

    /// Where the picture sits in world mm for a view and drift. Replaces `Geometry.imagePlacement`;
    /// with the default view and drift off it gives the same result.
    static func placement(bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                          view: WallView, drift: DriftValues) -> Geometry.ImagePlacement? {
        guard b.isFinite, iw.isFinite, ih.isFinite, iw > 0, ih > 0, b.w > 0, b.h > 0,
              view.zoom.isFinite, view.cx.isFinite, view.cy.isFinite else { return nil }
        let z = FX.clamp(view.zoom * drift.zoom, 1, 8)
        let s = max(b.w / iw, b.h / ih) * z
        let halfW = b.w / (2 * iw * s)
        let halfH = b.h / (2 * ih * s)
        let cx = FX.clamp(view.cx + drift.x, halfW, 1 - halfW)
        let cy = FX.clamp(view.cy + drift.y, halfH, 1 - halfH)
        let p = Geometry.ImagePlacement(s: s, left: b.centerX - cx * iw * s, top: b.centerY - cy * ih * s,
                                        width: iw * s, height: ih * s)
        return s.isFinite && p.rect.isFinite ? p : nil
    }

    /// Picture rect in device surface pixels (same `ppm` and origin as before).
    static func frame(for d: WallDevice, placement p: Geometry.ImagePlacement) -> MMRect? {
        let w = d.widthMm * d.scale
        guard w.isFinite, w > 0, d.widthPx.isFinite, d.widthPx > 0 else { return nil }
        let ppm = d.widthPx / w
        let r = MMRect(x: (p.left - d.x) * ppm, y: (p.top - d.y) * ppm, w: p.width * ppm, h: p.height * ppm)
        return r.isFinite ? r : nil
    }

    /// One easing step: `v += (target - v) * (1 - exp(-dt / 0.12 s))`. Snaps when close.
    static func ease(_ v: WallView, toward target: WallView, dt: Double) -> WallView {
        guard dt.isFinite, dt > 0 else { return v }
        let f = 1 - exp(-dt / easeTime)
        let next = WallView(zoom: v.zoom + (target.zoom - v.zoom) * f,
                            cx: v.cx + (target.cx - v.cx) * f,
                            cy: v.cy + (target.cy - v.cy) * f)
        return isSettled(next, target) ? target : next
    }

    static func isSettled(_ v: WallView, _ target: WallView) -> Bool {
        return abs(v.zoom - target.zoom) < 1e-3 && abs(v.cx - target.cx) < 1e-4 && abs(v.cy - target.cy) < 1e-4
    }

    /// Two-finger gesture step: the centroid moved from (`fromX`,`fromY`) to (`toX`,`toY`) in world
    /// mm and the finger spread changed by `scale`. Returns the view under which the picture
    /// point that was under the old centroid is under the new one (as far as clamping allows).
    static func pinch(view: WallView, drift: DriftValues, bounds b: MMRect, imageWidth iw: Double, imageHeight ih: Double,
                      fromX: Double, fromY: Double, toX: Double, toY: Double, scale: Double) -> WallView {
        guard let before = placement(bounds: b, imageWidth: iw, imageHeight: ih, view: view, drift: drift),
              scale.isFinite, scale > 0, fromX.isFinite, fromY.isFinite, toX.isFinite, toY.isFinite else { return view }
        // Picture fractions under the old centroid, as displayed.
        let u = (fromX - before.left) / before.width
        let v = (fromY - before.top) / before.height
        let zoom = FX.clamp(view.zoom * scale, 1, 8)
        let s = max(b.w / iw, b.h / ih) * FX.clamp(zoom * drift.zoom, 1, 8)
        // Solve toX = B.centerX - cx' * iw * s + u * iw * s for the effective centre, then undo drift.
        let cx = u - (toX - b.centerX) / (iw * s) - drift.x
        let cy = v - (toY - b.centerY) / (ih * s) - drift.y
        let result = WallView(zoom: zoom, cx: cx, cy: cy)
        guard result.zoom.isFinite, result.cx.isFinite, result.cy.isFinite else { return view }
        return result.clamped()
    }
}

// MARK: - Transitions

enum Transition {
    static let duration = 1500.0

    /// `p = clamp((W - start) / D, 0, 1)`.
    static func progress(wallTimeMs w: Double, startMs: Double) -> Double {
        guard w.isFinite, startMs.isFinite else { return 1 }
        return FX.clamp((w - startMs) / duration, 0, 1)
    }

    /// The wipe's soft edge: `F = 0.15 * B.w`, `xe = B.left - F + p * (B.w + F)`.
    static func wipeEdge(bounds b: MMRect, progress p: Double) -> (xe: Double, f: Double) {
        let f = 0.15 * b.w
        return (b.x - f + p * (b.w + f), f)
    }

    /// Alpha of the new picture at world x.
    static func wipeAlpha(x: Double, xe: Double, f: Double) -> Double {
        guard f > 0 else { return x <= xe ? 1 : 0 }
        return FX.clamp((xe - x) / f + 1, 0, 1)
    }
}

// MARK: - Overlays

enum Overlay {
    static let snowArea = 150.0
    static let rainArea = 120.0
    static let fireflyArea = 600.0
    static let snowAlpha = 0.8
    static let rainAlpha = 0.45
    static let rainWidth = 0.4
    static let fireflyColour: UInt32 = 0xFFE680
    static let fireflyCore = 1.2
    static let fireflyGlow = 5.0
    static let sweepPeriod = 14.0
    static let sweepAlpha = 0.35

    struct Snow: Equatable { var x: Double; var y: Double; var r: Double }
    struct Rain: Equatable { var x: Double; var y: Double; var len: Double }
    struct Firefly: Equatable { var x: Double; var y: Double; var alpha: Double }
    struct Sweep: Equatable { var c: Double; var wd: Double; var s: Double }

    /// `N = clamp(round(B.w * B.h / A), 20, 400)`.
    static func count(bounds b: MMRect, area: Double) -> Int {
        let n = (b.w * b.h / area).rounded()
        guard !n.isNaN else { return 20 }
        return Int(FX.clamp(n, 20, 400))
    }

    static func area(for kind: OverlayKind) -> Double? {
        switch kind {
        case .snow: return snowArea
        case .rain: return rainArea
        case .fireflies: return fireflyArea
        case .none, .sweep: return nil
        }
    }

    static func snow(_ i: Int, bounds b: MMRect, T: Double) -> Snow {
        let n = UInt32(truncatingIfNeeded: i)
        let r = 0.6 + 1.2 * WallHash.hash(n, 0)
        let v = 12 + 18 * WallHash.hash(n, 1)
        let a = 4 + 8 * WallHash.hash(n, 2)
        let q = 3 + 4 * WallHash.hash(n, 3)
        let y = b.y - r + FX.frac(WallHash.hash(n, 4) + T * v / (b.h + 2 * r)) * (b.h + 2 * r)
        let x = b.x + WallHash.hash(n, 5) * b.w + a * sin(2 * Double.pi * (T / q + WallHash.hash(n, 6)))
        return Snow(x: x, y: y, r: r)
    }

    /// A line from (`x`, `y`) to (`x - 0.2 * len`, `y - len`).
    static func rain(_ i: Int, bounds b: MMRect, T: Double) -> Rain {
        let n = UInt32(truncatingIfNeeded: i)
        let len = 6 + 6 * WallHash.hash(n, 0)
        let v = 250 + 150 * WallHash.hash(n, 1)
        let y = b.y + FX.frac(WallHash.hash(n, 2) + T * v / (b.h + len)) * (b.h + len)
        let x = b.x + WallHash.hash(n, 3) * (b.w + 0.2 * len)
        return Rain(x: x, y: y, len: len)
    }

    static func firefly(_ i: Int, bounds b: MMRect, T: Double) -> Firefly {
        let n = UInt32(truncatingIfNeeded: i)
        let x = b.centerX + 0.5 * b.w * sin(2 * Double.pi * (T / (20 + 40 * WallHash.hash(n, 2)) + WallHash.hash(n, 0)))
        let y = b.centerY + 0.5 * b.h * sin(2 * Double.pi * (T / (20 + 40 * WallHash.hash(n, 3)) + WallHash.hash(n, 1)))
        let alpha = 0.15 + 0.85 * (0.5 + 0.5 * sin(2 * Double.pi * (T / (2 + 3 * WallHash.hash(n, 4)) + WallHash.hash(n, 5))))
        return Firefly(x: x, y: y, alpha: alpha)
    }

    /// The band of light: centre `c` along `a(x,y) = (x - B.left) + 0.5 * (y - B.top)`, width `Wd`.
    static func sweep(bounds b: MMRect, T: Double) -> Sweep {
        let s = b.w + 0.5 * b.h
        let wd = 0.25 * s
        return Sweep(c: -wd + FX.frac(T / sweepPeriod) * (s + 2 * wd), wd: wd, s: s)
    }

    /// White alpha of the sweep at a world point.
    static func sweepAlpha(x: Double, y: Double, bounds b: MMRect, T: Double) -> Double {
        let sw = sweep(bounds: b, T: T)
        guard sw.wd > 0 else { return 0 }
        let a = (x - b.x) + 0.5 * (y - b.y)
        return sweepAlpha * max(0, 1 - abs(a - sw.c) / (sw.wd / 2))
    }
}

// MARK: - Ripples

struct Ripple: Equatable {
    static let life = 2.5
    static let speed = 120.0
    static let strokeWidth = 2.0

    var x: Double
    var y: Double
    var at: Double

    struct Ring: Equatable { var radius: Double; var alpha: Double }

    func age(wallTimeMs w: Double) -> Double {
        return (w - at) / 1000
    }

    func isAlive(wallTimeMs w: Double) -> Bool {
        return age(wallTimeMs: w) <= Ripple.life
    }

    /// The rings to draw now: radius `r` at `0.6 * fade` and `r - 8` (if positive) at `0.3 * fade`.
    func rings(wallTimeMs w: Double) -> [Ring] {
        let age = self.age(wallTimeMs: w)
        guard age.isFinite, age >= 0, age <= Ripple.life else { return [] }
        let r = Ripple.speed * age
        let fade = (1 - age / Ripple.life) * (1 - age / Ripple.life)
        var rings: [Ring] = []
        if r > 0 { rings.append(Ring(radius: r, alpha: 0.6 * fade)) }
        if r - 8 > 0 { rings.append(Ring(radius: r - 8, alpha: 0.3 * fade)) }
        return rings
    }
}

/// At most 8 live ripples; the oldest is dropped first.
struct RippleSet {
    static let capacity = 8

    private(set) var items: [Ripple] = []

    var isEmpty: Bool { return items.isEmpty }

    /// Ignores events that are already older than the ripple's life (or not finite).
    mutating func add(_ r: Ripple, wallTimeMs w: Double) {
        guard r.x.isFinite, r.y.isFinite, r.at.isFinite, r.isAlive(wallTimeMs: w) else { return }
        items.append(r)
        if items.count > RippleSet.capacity {
            items.removeFirst(items.count - RippleSet.capacity)
        }
    }

    mutating func prune(wallTimeMs w: Double) {
        items.removeAll { !$0.isAlive(wallTimeMs: w) }
    }

    mutating func removeAll() {
        items.removeAll()
    }
}

// MARK: - Ball

enum BallMath {
    static let radius = 6.0
    static let k = 0.6
    static let colour: UInt32 = 0xFFD23F
    static let maxSpeed = 1500.0
    /// A drag starting within this distance of the ball grabs it.
    static let grabDistance = max(12.0, 2 * radius)

    /// `pos(τ) = (x, y) + (vx, vy) * (1 - exp(-k τ)) / k`, `τ = max(0, (W - at) / 1000)`.
    static func position(_ b: WallBall, wallTimeMs w: Double) -> (x: Double, y: Double) {
        let tau = max(0, (w - b.at) / 1000)
        let f = (1 - exp(-k * tau)) / k
        return (b.x + b.vx * f, b.y + b.vy * f)
    }

    /// Current speed in mm/s (used only to decide whether anything is still moving).
    static func speed(_ b: WallBall, wallTimeMs w: Double) -> Double {
        let tau = max(0, (w - b.at) / 1000)
        return (b.vx * b.vx + b.vy * b.vy).squareRoot() * exp(-k * tau)
    }
}
