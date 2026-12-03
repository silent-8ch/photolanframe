import UIKit
import CoreVideo

/// Shows decoded stream frames. A frame is an IOSurface-backed pixel buffer handed to an ordinary
/// layer as its contents; the owner decides when (at the frame's wall time), so nothing about
/// timing is left to the render server.
final class StreamView: UIView {
    private(set) var info: StreamInfo?
    private(set) var measuredFps = 0.0
    private(set) var presented = 0

    private var current: CVPixelBuffer?
    private var fpsWindowStart: CFTimeInterval = 0
    private var fpsWindowFrames = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isOpaque = true
        isUserInteractionEnabled = false
        // The device scales the video to fill its surface.
        layer.contentsGravity = .resize
        layer.actions = ["contents": NSNull()]
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    /// A (re)connect or the end of the stream: drop what is on screen.
    func reset(info: StreamInfo?) {
        self.info = info
        current = nil
        layer.contents = nil
        measuredFps = 0
        fpsWindowFrames = 0
        fpsWindowStart = 0
    }

    /// Puts a decoded frame on screen. False if the buffer cannot be shown.
    @discardableResult
    func show(_ buffer: CVPixelBuffer) -> Bool {
        guard let surface = CVPixelBufferGetIOSurface(buffer)?.takeUnretainedValue() else { return false }
        current = buffer                     // keeps the surface alive while it is displayed
        layer.contents = surface
        presented += 1
        let now = CACurrentMediaTime()
        fpsWindowFrames += 1
        if fpsWindowStart == 0 {
            fpsWindowStart = now
            fpsWindowFrames = 0
        } else if now - fpsWindowStart >= 1 {
            measuredFps = Double(fpsWindowFrames) / (now - fpsWindowStart)
            fpsWindowStart = now
            fpsWindowFrames = 0
        }
        return true
    }
}
