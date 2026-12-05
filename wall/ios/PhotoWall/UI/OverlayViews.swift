import UIKit

/// World millimetres -> points in the stage view, for this device.
struct WorldMapper {
    var deviceX: Double
    var deviceY: Double
    /// points per mm
    var k: Double

    func x(_ worldX: Double) -> CGFloat { return CGFloat((worldX - deviceX) * k) }
    func y(_ worldY: Double) -> CGFloat { return CGFloat((worldY - deviceY) * k) }
    func length(_ mm: Double) -> CGFloat { return CGFloat(mm * k) }
    func worldX(_ pt: CGFloat) -> Double { return deviceX + Double(pt) / k }
    func worldY(_ pt: CGFloat) -> Double { return deviceY + Double(pt) / k }
}

private let noActions: [String: CAAction] = [
    "position": NSNull(), "bounds": NSNull(), "frame": NSNull(), "contents": NSNull(),
    "hidden": NSNull(), "opacity": NSNull(), "transform": NSNull()
]

enum FXImages {
    private static func render(size: Int, _ draw: (CGContext, CGFloat) -> Void) -> CGImage? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let ctx = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0, space: space,
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
        draw(ctx, CGFloat(size))
        return ctx.makeImage()
    }

    private static func components(_ rgb: UInt32) -> (CGFloat, CGFloat, CGFloat) {
        return (CGFloat((rgb >> 16) & 0xFF) / 255, CGFloat((rgb >> 8) & 0xFF) / 255, CGFloat(rgb & 0xFF) / 255)
    }

    /// A white disc.
    static let snow: CGImage? = render(size: 48) { ctx, n in
        ctx.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
        ctx.fillEllipse(in: CGRect(x: 0, y: 0, width: n, height: n))
    }

    /// A firefly: the image spans the 5 mm glow radius; the core is 1.2 mm of it.
    static let firefly: CGImage? = render(size: 96) { ctx, n in
        let (r, g, b) = components(Overlay.fireflyColour)
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let gradient = CGGradient(colorSpace: space, colorComponents: [r, g, b, 0.5, r, g, b, 0], locations: [0, 1], count: 2) else { return }
        let c = CGPoint(x: n / 2, y: n / 2)
        ctx.drawRadialGradient(gradient, startCenter: c, startRadius: 0, endCenter: c, endRadius: n / 2, options: [])
        let core = n / 2 * CGFloat(Overlay.fireflyCore / Overlay.fireflyGlow)
        ctx.setFillColor(red: r, green: g, blue: b, alpha: 1)
        ctx.fillEllipse(in: CGRect(x: c.x - core, y: c.y - core, width: 2 * core, height: 2 * core))
    }

    /// The ball: `#FFD23F` with a lighter highlight up and to the left.
    static let ball: CGImage? = render(size: 96) { ctx, n in
        let (r, g, b) = components(BallMath.colour)
        ctx.setFillColor(red: r, green: g, blue: b, alpha: 1)
        ctx.fillEllipse(in: CGRect(x: 0, y: 0, width: n, height: n))
        // CoreGraphics' y axis points up, so "up" is towards larger y here.
        let h = n * 0.36
        ctx.setFillColor(red: 1, green: 1, blue: 1, alpha: 0.55)
        ctx.fillEllipse(in: CGRect(x: n * 0.2, y: n * 0.8 - h, width: h, height: h))
    }

    /// The sweep band's cross-section: white, alpha rising linearly from 0 to 0.35 and back.
    static let sweep: CGImage? = {
        let n = 128
        var pixels = [UInt8](repeating: 0, count: n * 4)
        for x in 0..<n {
            let d = abs((Double(x) + 0.5) / Double(n) - 0.5) * 2       // 0 in the middle, 1 at the edges
            let a = UInt8((Overlay.sweepAlpha * max(0, 1 - d) * 255).rounded())
            pixels[x * 4] = a
            pixels[x * 4 + 1] = a
            pixels[x * 4 + 2] = a
            pixels[x * 4 + 3] = a
        }
        guard let provider = CGDataProvider(data: Data(pixels) as CFData),
              let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        return CGImage(width: n, height: 1, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: n * 4, space: space,
                       bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                       provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
    }()
}

/// Snow, rain, fireflies and the sweep, each as a handful of GPU-composited layers that are
/// only repositioned per frame. Only particles on this device's screen get a layer.
final class OverlayLayerView: UIView {
    private var kind = OverlayKind.none
    private var pool: [CALayer] = []
    private var used = 0
    private let sweepLayer = CALayer()

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        isOpaque = false
        backgroundColor = .clear
        clipsToBounds = true
        sweepLayer.contents = FXImages.sweep
        sweepLayer.contentsGravity = .resize
        sweepLayer.actions = noActions
        sweepLayer.isHidden = true
        sweepLayer.setAffineTransform(CGAffineTransform(rotationAngle: CGFloat(atan2(0.5, 1.0))))
        layer.addSublayer(sweepLayer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    private func configure(_ l: CALayer, for kind: OverlayKind) {
        l.contents = nil
        l.backgroundColor = nil
        l.opacity = 1
        l.allowsEdgeAntialiasing = false
        l.setAffineTransform(.identity)
        switch kind {
        case .snow:
            l.contents = FXImages.snow
            l.opacity = Float(Overlay.snowAlpha)
        case .rain:
            l.backgroundColor = UIColor.white.cgColor
            l.opacity = Float(Overlay.rainAlpha)
            l.allowsEdgeAntialiasing = true
            // The streak runs from (x, y) up to (x - 0.2 len, y - len): a vertical bar leaning left.
            l.setAffineTransform(CGAffineTransform(rotationAngle: CGFloat(-atan(0.2))))
        case .fireflies:
            l.contents = FXImages.firefly
        case .none, .sweep:
            break
        }
    }

    private func nextLayer() -> CALayer {
        if used < pool.count {
            let l = pool[used]
            used += 1
            l.isHidden = false
            return l
        }
        let l = CALayer()
        l.actions = noActions
        l.contentsGravity = .resize
        configure(l, for: kind)
        layer.insertSublayer(l, below: sweepLayer)
        pool.append(l)
        used += 1
        return l
    }

    /// Call inside a transaction with actions disabled.
    func update(kind newKind: OverlayKind, bounds b: MMRect, T: Double, map: WorldMapper) {
        if newKind != kind {
            kind = newKind
            for l in pool {
                configure(l, for: kind)
                l.isHidden = true
            }
        }
        let previouslyUsed = used
        used = 0
        sweepLayer.isHidden = kind != .sweep
        let visible = bounds
        guard b.isFinite, b.w > 0, b.h > 0, T.isFinite, map.k.isFinite, map.k > 0 else {
            hideUnused(from: 0, to: previouslyUsed)
            sweepLayer.isHidden = true
            return
        }

        switch kind {
        case .none:
            break
        case .snow:
            let n = Overlay.count(bounds: b, area: Overlay.snowArea)
            for i in 0..<n {
                let s = Overlay.snow(i, bounds: b, T: T)
                let r = map.length(s.r)
                let c = CGPoint(x: map.x(s.x), y: map.y(s.y))
                guard c.x.isFinite, c.y.isFinite, visible.insetBy(dx: -r, dy: -r).contains(c) else { continue }
                let l = nextLayer()
                l.bounds = CGRect(x: 0, y: 0, width: 2 * r, height: 2 * r)
                l.position = c
            }
        case .rain:
            let n = Overlay.count(bounds: b, area: Overlay.rainArea)
            let width = max(map.length(Overlay.rainWidth), 1)
            for i in 0..<n {
                let p = Overlay.rain(i, bounds: b, T: T)
                let len = map.length(p.len)
                // Midpoint of the streak.
                let c = CGPoint(x: map.x(p.x - 0.1 * p.len), y: map.y(p.y - 0.5 * p.len))
                guard c.x.isFinite, c.y.isFinite, visible.insetBy(dx: -len, dy: -len).contains(c) else { continue }
                let l = nextLayer()
                l.bounds = CGRect(x: 0, y: 0, width: width, height: len * CGFloat((1.04).squareRoot()))
                l.position = c
            }
        case .fireflies:
            let n = Overlay.count(bounds: b, area: Overlay.fireflyArea)
            let r = map.length(Overlay.fireflyGlow)
            for i in 0..<n {
                let f = Overlay.firefly(i, bounds: b, T: T)
                let c = CGPoint(x: map.x(f.x), y: map.y(f.y))
                guard c.x.isFinite, c.y.isFinite, visible.insetBy(dx: -r, dy: -r).contains(c) else { continue }
                let l = nextLayer()
                l.bounds = CGRect(x: 0, y: 0, width: 2 * r, height: 2 * r)
                l.position = c
                l.opacity = Float(FX.clamp(f.alpha, 0, 1))
            }
        case .sweep:
            let sw = Overlay.sweep(bounds: b, T: T)
            // The band's centre line is a(x, y) = c with a = (x - B.left) + 0.5 (y - B.top).
            // g = (1, 0.5) / sqrt(1.25) is the unit normal; distances across the band shrink by sqrt(1.25).
            let norm = (1.25).squareRoot()
            let p0x = b.x + sw.c / 1.25, p0y = b.y + 0.5 * sw.c / 1.25
            // Slide along the band to the point nearest the screen centre so the layer covers the screen.
            let cxw = map.worldX(visible.midX), cyw = map.worldY(visible.midY)
            let t = ((cxw - p0x) * -0.5 + (cyw - p0y) * 1.0) / norm
            let px = p0x + t * -0.5 / norm, py = p0y + t * 1.0 / norm
            let thickness = map.length(sw.wd / norm)
            let length = (visible.width + visible.height) * 2
            let c = CGPoint(x: map.x(px), y: map.y(py))
            if c.x.isFinite, c.y.isFinite, thickness.isFinite, thickness > 0, abs(c.x) < 1e6, abs(c.y) < 1e6 {
                sweepLayer.bounds = CGRect(x: 0, y: 0, width: thickness, height: length)
                sweepLayer.position = c
            } else {
                sweepLayer.isHidden = true
            }
        }
        hideUnused(from: used, to: previouslyUsed)
    }

    private func hideUnused(from: Int, to: Int) {
        guard from < to else { return }
        for i in from..<min(to, pool.count) {
            pool[i].isHidden = true
        }
    }
}

/// Ripple rings. Only exists on screen while ripples are alive, so it can afford `draw(_:)`.
/// The clock (v6): a translucent black plate and the seven-segment glyphs as one filled path,
/// both in the stage's coordinates. Sits above the ball and below the overlay.
final class ClockLayer: CALayer {
    private let plate = CALayer()
    private let glyphs = CAShapeLayer()

    override init() {
        super.init()
        setUp()
    }

    override init(layer: Any) {
        super.init(layer: layer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    private func setUp() {
        actions = noActions
        isHidden = true
        plate.actions = noActions
        plate.backgroundColor = UIColor(white: 0, alpha: CGFloat(ClockMath.plateAlpha)).cgColor
        addSublayer(plate)
        var shapeActions = noActions
        shapeActions["path"] = NSNull()
        shapeActions["fillColor"] = NSNull()
        glyphs.actions = shapeActions
        glyphs.strokeColor = nil
        addSublayer(glyphs)
    }

    /// Draws `face` (world mm) through `map`; nil or an undrawable plate hides the clock.
    func show(_ face: ClockMath.Face?, map: WorldMapper) {
        guard let face = face else {
            isHidden = true
            return
        }
        let frame = ClockLayer.rect(face.plate, map: map)
        guard frame.isDrawable else {
            isHidden = true
            return
        }
        plate.frame = frame
        let path = CGMutablePath()
        for r in face.glyphs {
            let g = ClockLayer.rect(r, map: map)
            if g.isDrawable { path.addRect(g) }
        }
        glyphs.path = path
        glyphs.fillColor = UIColor(rgb: face.colour).cgColor
        isHidden = false
    }

    private static func rect(_ r: MMRect, map: WorldMapper) -> CGRect {
        return CGRect(x: map.x(r.x), y: map.y(r.y), width: map.length(r.w), height: map.length(r.h))
    }
}

final class RippleView: UIView {
    struct Ring {
        var centre: CGPoint
        var radius: CGFloat
        var alpha: CGFloat
        var width: CGFloat
    }

    var rings: [Ring] = [] {
        didSet {
            isHidden = rings.isEmpty
            if !rings.isEmpty { setNeedsDisplay() }
        }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        isOpaque = false
        backgroundColor = .clear
        contentMode = .redraw
        isHidden = true
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        for ring in rings where ring.radius.isFinite && ring.radius > 0 && ring.radius < 100_000
            && ring.centre.x.isFinite && ring.centre.y.isFinite {
            ctx.setStrokeColor(UIColor(white: 1, alpha: ring.alpha).cgColor)
            ctx.setLineWidth(ring.width)
            ctx.strokeEllipse(in: CGRect(x: ring.centre.x - ring.radius, y: ring.centre.y - ring.radius,
                                         width: 2 * ring.radius, height: 2 * ring.radius))
        }
    }
}
