import Foundation

/// How the capture connection must be oriented. The raw values are
/// `AVCaptureVideoOrientation`'s.
enum CameraPreviewOrientation: Int {
    case portrait = 1
    case portraitUpsideDown = 2
    case landscapeRight = 3
    case landscapeLeft = 4
}

/// PROTOCOL.md "Camera turn": the framework-free decisions.
enum CameraTurn {
    /// The front camera runs (and its preview replaces photo mode) only while the latest `state`
    /// has `cameras` true (nil: no state yet), the frame is in photo mode and the app is active.
    static func shouldRun(cameras: Bool?, mode: WallMode, active: Bool) -> Bool {
        return active && mode == .photo && cameras == true
    }

    /// The video orientation that makes the preview upright in `interface` (the interface as
    /// mounted: the orientation the protocol's `rotation` asks for). Capture orientations are
    /// named like interface orientations, by where the home button is.
    static func previewOrientation(interface: WallOrientation) -> CameraPreviewOrientation {
        switch interface {
        case .portrait: return .portrait
        case .landscapeLeft: return .landscapeLeft
        case .portraitUpsideDown: return .portraitUpsideDown
        case .landscapeRight: return .landscapeRight
        }
    }
}
