import UIKit

/// The idle animation: six additive radial-gradient blobs. Each blob is one layer with a small
/// cached gradient image, so a frame only repositions six layers and the GPU does the rest.
/// The owner calls `step(wallTimeMs:)` from its display link.
final class IdleView: UIView {
    var placement: IdleAnimation.Placement?

    private var blobLayers: [CALayer] = []

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isOpaque = true
        clipsToBounds = true
        isUserInteractionEnabled = false
        for i in 0..<IdleAnimation.blobCount {
            let layer = CALayer()
            layer.contents = IdleView.gradientImage(rgb: IdleAnimation.colour(i))
            layer.contentsGravity = .resize
            layer.magnificationFilter = .linear
            layer.actions = ["position": NSNull(), "bounds": NSNull(), "frame": NSNull(), "contents": NSNull(), "hidden": NSNull()]
            self.layer.addSublayer(layer)
            blobLayers.append(layer)
        }
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    /// Moves the blobs to where they are at wall time `now`. Call inside a transaction with
    /// actions disabled.
    func step(wallTimeMs now: Double) {
        guard let placement = placement else { return }
        let nativeScale = Double(UIScreen.main.nativeScale)
        guard nativeScale > 0 else { return }
        for (i, layer) in blobLayers.enumerated() {
            let blob = IdleAnimation.blob(i, bounds: placement.bounds, wallTimeMs: now)
            let c = IdleAnimation.circle(for: blob, deviceX: placement.deviceX, deviceY: placement.deviceY, ppm: placement.ppm)
            // Surface pixels -> points.
            let r = c.radius / nativeScale
            let frame = CGRect(x: c.cx / nativeScale - r, y: c.cy / nativeScale - r, width: 2 * r, height: 2 * r)
            if frame.isDrawable {
                layer.isHidden = false
                layer.frame = frame
            } else {
                layer.isHidden = true
            }
        }
    }

    /// A radial gradient: `rgb` at alpha 0.55 in the centre fading linearly to 0 at the edge.
    /// The pixels are premultiplied colour with the alpha channel left at zero, so ordinary
    /// source-over compositing (dst = src + dst * (1 - 0)) adds them: the same result as
    /// `.plusLighter`, without an offscreen pass and on every iOS version.
    static func gradientImage(rgb: UInt32, size n: Int = 256) -> CGImage? {
        let r = Double((rgb >> 16) & 0xFF), g = Double((rgb >> 8) & 0xFF), b = Double(rgb & 0xFF)
        var pixels = [UInt8](repeating: 0, count: n * n * 4)
        let centre = Double(n) / 2
        for y in 0..<n {
            for x in 0..<n {
                let dx = Double(x) + 0.5 - centre, dy = Double(y) + 0.5 - centre
                let d = (dx * dx + dy * dy).squareRoot() / centre
                guard d < 1 else { continue }
                let a = IdleAnimation.centreAlpha * (1 - d)
                let o = (y * n + x) * 4
                pixels[o] = UInt8((r * a).rounded())
                pixels[o + 1] = UInt8((g * a).rounded())
                pixels[o + 2] = UInt8((b * a).rounded())
                pixels[o + 3] = 0
            }
        }
        guard let provider = CGDataProvider(data: Data(pixels) as CFData),
              let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        return CGImage(width: n, height: n, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: n * 4,
                       space: space, bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                       provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
    }
}
