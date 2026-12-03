import UIKit

/// Draws the arrange-mode map: every device's screen rect, outer rect and order number.
final class MapCanvasView: UIView {
    private var devices: [WallDevice] = []
    private var transform2: MapTransform?
    private var ownId = ""
    private var selectedId: String?

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = false
        backgroundColor = .clear
        contentMode = .redraw
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    func configure(devices: [WallDevice], transform: MapTransform?, ownId: String, selectedId: String?) {
        self.devices = devices
        self.transform2 = transform
        self.ownId = ownId
        self.selectedId = selectedId
        setNeedsDisplay()
    }

    override func draw(_ rect: CGRect) {
        guard let t = transform2, let ctx = UIGraphicsGetCurrentContext() else { return }
        // Own and selected devices last so their highlights stay on top.
        let ordered = devices.sorted { rank($0) < rank($1) }
        for d in ordered {
            draw(d, transform: t, in: ctx)
        }
    }

    private func rank(_ d: WallDevice) -> Int {
        if d.id == selectedId { return 2 }
        if d.id == ownId { return 1 }
        return 0
    }

    private func draw(_ d: WallDevice, transform t: MapTransform, in ctx: CGContext) {
        let screen = CGRect(t.rect(Geometry.screenRect(d)))
        let outer = CGRect(t.rect(Geometry.outerRect(d)))
        guard screen.isDrawable, outer.isDrawable else { return }
        let colour = UIColor.wallColour(order: d.order)
        let isOwn = d.id == ownId
        let isSelected = d.id == selectedId

        ctx.saveGState()

        // Screen rect.
        ctx.setFillColor(colour.withAlphaComponent(d.online ? 0.85 : 0.22).cgColor)
        ctx.fill(screen)
        if !d.online {
            ctx.saveGState()
            ctx.clip(to: screen)
            ctx.setStrokeColor(colour.withAlphaComponent(0.7).cgColor)
            ctx.setLineWidth(1)
            let visible = screen.intersection(bounds)
            if !visible.isNull, visible.width + visible.height < 20_000 {
                var x = visible.minX - visible.height
                while x < visible.maxX {
                    ctx.move(to: CGPoint(x: x, y: visible.maxY))
                    ctx.addLine(to: CGPoint(x: x + visible.height, y: visible.minY))
                    x += 6
                }
                ctx.strokePath()
            }
            ctx.restoreGState()
        }

        // Outer rect outline.
        ctx.setStrokeColor(colour.withAlphaComponent(d.online ? 1 : 0.6).cgColor)
        ctx.setLineWidth(1)
        if !d.online {
            ctx.setLineDash(phase: 0, lengths: [3, 3])
        }
        ctx.stroke(outer.insetBy(dx: 0.5, dy: 0.5))
        ctx.setLineDash(phase: 0, lengths: [])

        if isOwn {
            ctx.setStrokeColor(UIColor.white.cgColor)
            ctx.setLineWidth(3)
            ctx.stroke(screen.insetBy(dx: 1.5, dy: 1.5))
        }
        if isSelected {
            ctx.setStrokeColor(UIColor.yellow.cgColor)
            ctx.setLineWidth(2)
            ctx.setLineDash(phase: 0, lengths: [6, 4])
            ctx.stroke(outer.insetBy(dx: -2, dy: -2))
            ctx.setLineDash(phase: 0, lengths: [])
        }
        ctx.restoreGState()

        // Order number, centred.
        let fontSize = min(max(min(screen.width, screen.height) * 0.5, 9), 44)
        let shadow = NSShadow()
        shadow.shadowColor = UIColor.black
        shadow.shadowBlurRadius = 2
        shadow.shadowOffset = .zero
        let attributes: [NSAttributedString.Key: Any] = [
            .font: UIFont.boldSystemFont(ofSize: fontSize),
            .foregroundColor: UIColor.white.withAlphaComponent(d.online ? 1 : 0.7),
            .shadow: shadow
        ]
        let text = "\(d.order)" as NSString
        let size = text.size(withAttributes: attributes)
        text.draw(at: CGPoint(x: screen.midX - size.width / 2, y: screen.midY - size.height / 2),
                  withAttributes: attributes)
    }
}
