import AVFoundation
import CoreMotion
import UIKit
import Vision

/// PROTOCOL.md "Camera sensing": watches the room with the front camera and turns each analysed
/// frame into a `SenseReport` (numbers only; no picture leaves this class). `onReport` is
/// called on the main queue. Start/stop from the main queue. While running it also averages
/// Core Motion's gravity (PROTOCOL.md "Gravity (tilt)"), read with `gravity`.
/// The camera itself only runs while `cameras` is also true (PROTOCOL.md "Turning the cameras on
/// and off"); otherwise it is released and the report is `off`.
final class FaceSensor: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    /// Latest report, on the main queue. Nil until the camera's status is known.
    private(set) var latest: SenseReport?
    /// The report and when it was made (`systemUptime`; for camera frames, when analysis began).
    var onReport: ((SenseReport, Double) -> Void)?

    /// Minimum seconds between analysed frames.
    static let analysisInterval = SenseRate.okInterval
    private static let frameRate: Int32 = 15
    private static let restartDelay = 2.0

    private let sessionQueue = DispatchQueue(label: "photowall.sense.session")
    private let videoQueue = DispatchQueue(label: "photowall.sense.video")
    private let session = AVCaptureSession()
    private var configured = false        // sessionQueue
    private var output: AVCaptureVideoDataOutput?   // sessionQueue
    private var wanted = false            // main: started (app active)
    private var camerasOn = false         // main: the latest received state's `cameras`
    private var observers: [NSObjectProtocol] = []

    private static let motionInterval = 1.0 / 15
    private let motion = CMMotionManager()
    private var gravityAverage = GravityAverage()   // main

    // Shared between queues.
    private let lock = NSLock()
    private var _interface: WallOrientation = .portrait
    private var _sensorHFov: Double = 0
    private var _running = false

    // videoQueue only.
    private var lastAnalysis: Double = -.infinity

    override init() {
        super.init()
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: .AVCaptureSessionRuntimeError, object: session, queue: .main) { [weak self] note in
            self?.runtimeError(note)
        })
        observers.append(center.addObserver(forName: .AVCaptureSessionWasInterrupted, object: session, queue: .main) { [weak self] _ in
            guard let self = self, self.cameraWanted, self.latest?.status == .ok else { return }
            self.publish(SenseReport(status: .error))
        })
        observers.append(center.addObserver(forName: .AVCaptureSessionInterruptionEnded, object: session, queue: .main) { [weak self] _ in
            // Frames resume by themselves; the next analysed one reports ok again.
            guard let self = self, self.cameraWanted else { return }
            self.sessionQueue.async {
                guard self.isRunningWanted, !self.session.isRunning else { return }
                self.session.startRunning()
            }
        })
    }

    deinit {
        motion.stopDeviceMotionUpdates()
        observers.forEach { NotificationCenter.default.removeObserver($0) }
    }

    /// The interface as mounted (the orientation `rotation` asks for).
    var interface: WallOrientation {
        get { lock.lock(); defer { lock.unlock() }; return _interface }
        set {
            lock.lock(); _interface = newValue; lock.unlock()
            sessionQueue.async { [weak self] in self?.applyOrientation() }
        }
    }

    // MARK: Start / stop

    /// The latest received state's `cameras`. Turning it on starts the camera (asking for
    /// permission only if never asked); turning it off releases it and reports `off`.
    var cameras: Bool {
        get { return camerasOn }
        set {
            guard newValue != camerasOn else { return }
            camerasOn = newValue
            if wanted { applyCameraSwitch() }
        }
    }

    private var cameraWanted: Bool {
        return CameraSwitch.shouldRun(active: wanted, cameras: camerasOn)
    }

    /// Starts sensing (gravity always; the camera while `cameras` is true).
    func start() {
        wanted = true
        startMotion()
        applyCameraSwitch()
    }

    func stop() {
        wanted = false
        stopMotion()
        stopCamera()
    }

    private func applyCameraSwitch() {
        if cameraWanted {
            startCamera()
        } else {
            stopCamera()
            if wanted { publish(SenseReport(status: .off)) }
        }
    }

    /// Asks for permission if not yet decided, then runs the camera.
    private func startCamera() {
        // Don't keep repeating `off` while the camera comes up.
        if latest?.status == .off { latest = nil }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            startSession()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async { [weak self] in
                    guard let self = self, self.cameraWanted else { return }
                    if granted { self.startSession() } else { self.publish(SenseReport(status: .noPermission)) }
                }
            }
        default:
            publish(SenseReport(status: .noPermission))
        }
    }

    /// Stops the capture session completely, so the OS camera indicator goes out.
    private func stopCamera() {
        setRunning(false)
        sessionQueue.async { [weak self] in
            guard let self = self, self.session.isRunning else { return }
            self.session.stopRunning()
        }
    }

    private func startSession() {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if !self.configured {
                if let failure = self.configure() {
                    DispatchQueue.main.async {
                        guard self.cameraWanted else { return }
                        self.publish(SenseReport(status: failure))
                    }
                    return
                }
                self.configured = true
            }
            DispatchQueue.main.async {
                // Stopped (backgrounded or cameras off) while configuring.
                guard self.cameraWanted else { return }
                self.setRunning(true)
                self.sessionQueue.async {
                    guard self.isRunningWanted, !self.session.isRunning else { return }
                    self.applyOrientation()
                    self.session.startRunning()
                }
            }
        }
    }

    private func runtimeError(_ note: Notification) {
        guard cameraWanted else { return }
        publish(SenseReport(status: .error))
        // Try again shortly (also covers media services being reset).
        DispatchQueue.main.asyncAfter(deadline: .now() + FaceSensor.restartDelay) { [weak self] in
            guard let self = self, self.cameraWanted else { return }
            self.sessionQueue.async {
                guard self.isRunningWanted, !self.session.isRunning else { return }
                self.session.startRunning()
            }
        }
    }

    private var isRunningWanted: Bool {
        lock.lock(); defer { lock.unlock() }; return _running
    }

    private func setRunning(_ on: Bool) {
        lock.lock(); _running = on; lock.unlock()
    }

    private func publish(_ report: SenseReport, at time: Double = ProcessInfo.processInfo.systemUptime) {
        latest = report
        onReport?(report, time)
    }

    // MARK: Gravity (main)

    /// The last ~0.5 s of gravity in m/s², in the interface axes as mounted; nil when unavailable.
    var gravity: SenseVector? {
        return gravityAverage.average(now: ProcessInfo.processInfo.systemUptime)
    }

    private func startMotion() {
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        gravityAverage.reset()
        motion.deviceMotionUpdateInterval = FaceSensor.motionInterval
        motion.startDeviceMotionUpdates(to: .main) { [weak self] data, _ in
            guard let self = self, self.wanted, let data = data else { return }
            let g = data.gravity
            guard let v = GravityMath.interfaceGravity(gx: g.x, gy: g.y, gz: g.z, interface: self.interface) else { return }
            self.gravityAverage.add(v, at: data.timestamp)
        }
    }

    private func stopMotion() {
        if motion.isDeviceMotionActive { motion.stopDeviceMotionUpdates() }
        gravityAverage.reset()
    }

    // MARK: Session (sessionQueue)

    /// Nil on success, else the status to report.
    private func configure() -> SenseReport.Status? {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front) else {
            return .noCamera
        }
        guard let input = try? AVCaptureDeviceInput(device: device) else { return .error }
        session.beginConfiguration()
        if session.canSetSessionPreset(.vga640x480) {
            session.sessionPreset = .vga640x480
        } else if session.canSetSessionPreset(.low) {
            session.sessionPreset = .low
        }
        guard session.canAddInput(input) else {
            session.commitConfiguration()
            return .error
        }
        session.addInput(input)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange]
        output.setSampleBufferDelegate(self, queue: videoQueue)
        guard session.canAddOutput(output) else {
            session.commitConfiguration()
            return .error
        }
        session.addOutput(output)
        self.output = output
        if let connection = output.connection(with: .video), connection.isVideoMirroringSupported {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.isVideoMirrored = true
        }
        session.commitConfiguration()
        applyOrientation()

        // Fewer frames than the default: only ~5 a second are analysed.
        if (try? device.lockForConfiguration()) != nil {
            let duration = CMTime(value: 1, timescale: FaceSensor.frameRate)
            let fps = Double(FaceSensor.frameRate)
            if device.activeFormat.videoSupportedFrameRateRanges.contains(where: { $0.minFrameRate <= fps && fps <= $0.maxFrameRate }) {
                device.activeVideoMaxFrameDuration = duration
                device.activeVideoMinFrameDuration = duration
            }
            device.unlockForConfiguration()
        }
        let fov = Double(device.activeFormat.videoFieldOfView)
        lock.lock(); _sensorHFov = fov; lock.unlock()
        return nil
    }

    private func applyOrientation() {
        guard let connection = output?.connection(with: .video), connection.isVideoOrientationSupported else { return }
        let target = videoOrientation(interface)
        if connection.videoOrientation != target {
            connection.videoOrientation = target
        }
    }

    // MARK: Frames (videoQueue)

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        let now = ProcessInfo.processInfo.systemUptime
        guard now - lastAnalysis >= FaceSensor.analysisInterval,
              let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        lastAnalysis = now

        lock.lock()
        let interface = _interface
        let sensorHFov = _sensorHFov
        let running = _running
        lock.unlock()
        guard running else { return }

        guard let bufferOrientation = wallOrientation(connection.videoOrientation) else { return }
        let geometry = SenseGeometry(bufferOrientation: bufferOrientation, mirrored: connection.isVideoMirrored, interface: interface)
        guard let fov = SenseMath.fov(sensorHFov: sensorHFov,
                                      bufferWidth: CVPixelBufferGetWidth(pixels),
                                      bufferHeight: CVPixelBufferGetHeight(pixels),
                                      geometry: geometry) else {
            deliver(SenseReport(status: .error), at: now)
            return
        }

        let request = VNDetectFaceRectanglesRequest()
        do {
            try VNImageRequestHandler(cvPixelBuffer: pixels, orientation: .up, options: [:]).perform([request])
        } catch {
            deliver(SenseReport(status: .error), at: now)
            return
        }
        let observations = (request.results as? [VNFaceObservation]) ?? []
        let faces = observations.compactMap { o -> SenseFace? in
            let box = o.boundingBox
            return SenseMath.face(visionX: Double(box.origin.x), visionY: Double(box.origin.y),
                                  width: Double(box.width), height: Double(box.height),
                                  yawDegrees: o.yaw.map { SenseMath.degrees($0.doubleValue) },
                                  rollDegrees: o.roll.map { SenseMath.degrees($0.doubleValue) },
                                  hfov: fov.h, vfov: fov.v, geometry: geometry)
        }
        deliver(SenseReport(status: .ok, hfov: fov.h, vfov: fov.v, faces: SenseMath.largestFirst(faces)), at: now)
    }

    private func deliver(_ report: SenseReport, at time: Double) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.cameraWanted else { return }
            self.publish(report, at: time)
        }
    }

    // MARK: Orientation mapping

    private func videoOrientation(_ o: WallOrientation) -> AVCaptureVideoOrientation {
        switch o {
        case .portrait: return .portrait
        case .landscapeLeft: return .landscapeLeft
        case .portraitUpsideDown: return .portraitUpsideDown
        case .landscapeRight: return .landscapeRight
        }
    }

    private func wallOrientation(_ o: AVCaptureVideoOrientation) -> WallOrientation? {
        switch o {
        case .portrait: return .portrait
        case .landscapeLeft: return .landscapeLeft
        case .portraitUpsideDown: return .portraitUpsideDown
        case .landscapeRight: return .landscapeRight
        @unknown default: return nil
        }
    }
}
