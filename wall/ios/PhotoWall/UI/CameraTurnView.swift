import AVFoundation
import UIKit

/// PROTOCOL.md "Camera turn": the device's own front camera as a full-screen live mirror.
/// Nothing is analysed, stored or sent: the session has an input and this preview layer only.
/// The view is hidden unless the camera is actually delivering, so whatever is underneath (the
/// picture or the stream) keeps showing when there is no camera, no permission or an error.
/// A capture session exists only between `setRunning(true)` and `setRunning(false)`.
/// Main queue only.
final class CameraTurnView: UIView {
    /// Called when the preview appears or disappears.
    var onVisibilityChanged: (() -> Void)?

    /// The interface as mounted (the orientation `rotation` asks for).
    var interface: WallOrientation = .portrait {
        didSet { if interface != oldValue { applyConnection() } }
    }

    private let sessionQueue = DispatchQueue(label: "photowall.camera.session")
    private var session: AVCaptureSession?
    private var wanted = false
    private var asking = false
    /// The camera could not be used since it was last wanted: don't keep trying.
    private var failed = false
    private var interrupted = false
    private var observers: [NSObjectProtocol] = []

    override class var layerClass: AnyClass { return AVCaptureVideoPreviewLayer.self }

    private var previewLayer: AVCaptureVideoPreviewLayer? { return layer as? AVCaptureVideoPreviewLayer }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isUserInteractionEnabled = false
        isHidden = true
        previewLayer?.videoGravity = .resizeAspectFill

        let centre = NotificationCenter.default
        observers.append(centre.addObserver(forName: .AVCaptureSessionRuntimeError, object: nil, queue: .main) { [weak self] note in
            guard let self = self, let session = self.session, (note.object as AnyObject?) === session else { return }
            self.fail(session)
        })
        observers.append(centre.addObserver(forName: .AVCaptureSessionWasInterrupted, object: nil, queue: .main) { [weak self] note in
            guard let self = self, let session = self.session, (note.object as AnyObject?) === session else { return }
            self.interrupted = true
            self.setShown(false)
        })
        observers.append(centre.addObserver(forName: .AVCaptureSessionInterruptionEnded, object: nil, queue: .main) { [weak self] note in
            guard let self = self, let session = self.session, (note.object as AnyObject?) === session else { return }
            self.interrupted = false
            self.sessionQueue.async { [weak self] in
                let running = session.isRunning
                DispatchQueue.main.async {
                    guard let self = self, self.session === session, running, !self.interrupted else { return }
                    self.applyConnection()
                    self.setShown(true)
                }
            }
        })
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    deinit {
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        if let session = session {
            sessionQueue.async { CameraTurnView.tearDown(session) }
        }
    }

    /// Turning it on asks for permission if that was never decided, then starts the camera;
    /// turning it off releases the camera entirely (the OS camera indicator goes out).
    func setRunning(_ on: Bool) {
        guard on != wanted else { return }
        wanted = on
        if on { start() } else { release() }
    }

    private func start() {
        guard !failed else { return }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            open()
        case .notDetermined:
            guard !asking else { return }
            asking = true
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async { [weak self] in
                    guard let self = self else { return }
                    self.asking = false
                    if granted && self.wanted { self.open() }
                }
            }
        default:
            break
        }
    }

    private func open() {
        guard session == nil else { return }
        let session = AVCaptureSession()
        self.session = session
        interrupted = false
        previewLayer?.session = session
        sessionQueue.async { [weak self] in
            let ok = CameraTurnView.configure(session)
            if ok { session.startRunning() }
            let running = ok && session.isRunning
            DispatchQueue.main.async {
                guard let self = self, self.session === session else { return }
                guard running else {
                    // An interruption (e.g. the camera is in use elsewhere) resumes by itself.
                    if !(ok && self.interrupted) { self.fail(session) }
                    return
                }
                self.applyConnection()
                if !self.interrupted { self.setShown(true) }
            }
        }
    }

    /// Session queue. False when there is no usable front camera.
    private static func configure(_ session: AVCaptureSession) -> Bool {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front),
              let input = try? AVCaptureDeviceInput(device: device) else { return false }
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if session.canSetSessionPreset(.high) { session.sessionPreset = .high }
        guard session.canAddInput(input) else { return false }
        session.addInput(input)
        return true
    }

    /// Session queue.
    private static func tearDown(_ session: AVCaptureSession) {
        if session.isRunning { session.stopRunning() }
        session.inputs.forEach { session.removeInput($0) }
    }

    /// The camera failed: let go of it and leave the picture showing until the next turn.
    private func fail(_ session: AVCaptureSession) {
        guard self.session === session else { return }
        failed = true
        drop()
    }

    private func release() {
        failed = false
        drop()
    }

    private func drop() {
        setShown(false)
        interrupted = false
        guard let session = session else { return }
        self.session = nil
        previewLayer?.session = nil
        sessionQueue.async { CameraTurnView.tearDown(session) }
    }

    private func setShown(_ shown: Bool) {
        guard isHidden == shown else { return }
        isHidden = !shown
        onVisibilityChanged?()
    }

    /// Upright for the interface as mounted, and mirrored like a mirror.
    private func applyConnection() {
        guard session != nil, let connection = previewLayer?.connection else { return }
        let raw = CameraTurn.previewOrientation(interface: interface).rawValue
        if connection.isVideoOrientationSupported, let target = AVCaptureVideoOrientation(rawValue: raw),
           connection.videoOrientation != target {
            connection.videoOrientation = target
        }
        if connection.isVideoMirroringSupported {
            connection.automaticallyAdjustsVideoMirroring = false
            if !connection.isVideoMirrored { connection.isVideoMirrored = true }
        }
    }
}
