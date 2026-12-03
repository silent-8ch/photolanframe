import UIKit

enum DeviceInfo {
    /// e.g. "iPod7,1". On the simulator this is the simulated model.
    static let modelIdentifier: String = {
        if let simulated = ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"], !simulated.isEmpty {
            return simulated
        }
        var size = 0
        guard sysctlbyname("hw.machine", nil, &size, nil, 0) == 0, size > 0 else { return "" }
        var buffer = [CChar](repeating: 0, count: size + 1)
        guard sysctlbyname("hw.machine", &buffer, &size, nil, 0) == 0 else { return "" }
        return String(cString: buffer)
    }()

    static var ppi: Double {
        return PPI.lookup(model: modelIdentifier,
                          isPad: UIDevice.current.userInterfaceIdiom == .pad,
                          scale: Double(UIScreen.main.scale))
    }

    /// Orientations this hardware will accept when forced.
    static var allowedOrientations: Set<WallOrientation> {
        return Rotation.allowedOrientations(model: modelIdentifier,
                                            isPad: UIDevice.current.userInterfaceIdiom == .pad)
    }

    /// `hello` for a drawing surface of `viewSize` points.
    static func hello(viewSize: CGSize) -> HelloInfo? {
        guard let s = PPI.surface(widthPoints: Double(viewSize.width),
                                  heightPoints: Double(viewSize.height),
                                  nativeScale: Double(UIScreen.main.nativeScale),
                                  ppi: ppi) else { return nil }
        return HelloInfo(id: Settings.deviceId,
                         name: UIDevice.current.name,
                         platform: "ios",
                         widthPx: s.widthPx,
                         heightPx: s.heightPx,
                         widthMm: s.widthMm,
                         heightMm: s.heightMm)
    }
}

extension WallOrientation {
    var interfaceOrientation: UIInterfaceOrientation {
        switch self {
        case .portrait: return .portrait
        case .landscapeLeft: return .landscapeLeft
        case .portraitUpsideDown: return .portraitUpsideDown
        case .landscapeRight: return .landscapeRight
        }
    }

    var mask: UIInterfaceOrientationMask {
        switch self {
        case .portrait: return .portrait
        case .landscapeLeft: return .landscapeLeft
        case .portraitUpsideDown: return .portraitUpsideDown
        case .landscapeRight: return .landscapeRight
        }
    }
}

extension UIColor {
    convenience init(rgb: UInt32, alpha: CGFloat = 1) {
        self.init(red: CGFloat((rgb >> 16) & 0xFF) / 255,
                  green: CGFloat((rgb >> 8) & 0xFF) / 255,
                  blue: CGFloat(rgb & 0xFF) / 255,
                  alpha: alpha)
    }

    static func wallColour(order: Int) -> UIColor {
        return UIColor(rgb: Palette.rgb(forOrder: order))
    }
}

extension CGRect {
    init(_ r: MMRect) {
        self.init(x: r.x, y: r.y, width: r.w, height: r.h)
    }

    /// True when the rect is safe to hand to Core Animation / Core Graphics.
    var isDrawable: Bool {
        let limit: CGFloat = 1_000_000
        return origin.x.isFinite && origin.y.isFinite && width.isFinite && height.isFinite
            && abs(origin.x) < limit && abs(origin.y) < limit && width > 0 && height > 0
            && width < limit && height < limit
    }
}

extension MMRect {
    init(_ r: CGRect) {
        self.init(x: Double(r.origin.x), y: Double(r.origin.y), w: Double(r.width), h: Double(r.height))
    }
}
