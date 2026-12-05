import UIKit

/// The single screen: the photo stage in photo mode, the editor in arrange mode.
final class WallViewController: UIViewController, WallClientDelegate {
    private let client = WallClient()
    private let imageStore = ImageStore()
    /// Everything is drawn in here. It normally fills the view; when the OS refuses the wanted
    /// orientation it is turned to make up the difference.
    private let contentView = UIView()
    private let stage = PhotoStageView(frame: .zero)
    /// This device's own `rotation` (remembered across launches).
    private var rotation = Settings.rotation
    private let statusLabel = UILabel()
    private let arrangeView = ArrangeView(frame: .zero)
    /// "Done" pressed while disconnected: show photo mode until the host says otherwise.
    private var localPhotoOverride = false
    private var appliedBrightness: CGFloat?
    private var statsTimer: Timer?
    /// PROTOCOL.md "Tilt".
    private let gravitySensor = GravitySensor()
    /// PROTOCOL.md "Camera turn".
    private let cameraView = CameraTurnView(frame: .zero)
    private var appActive = false
    private lazy var chimePlayer = ChimePlayer()
    private var senseTimer: Timer?
    private let launchTime = ProcessInfo.processInfo.systemUptime
    private var streamReason = ""

    private var isRunningTests: Bool {
        return NSClassFromString("XCTestCase") != nil
    }

    override var prefersStatusBarHidden: Bool { return true }
    override var prefersHomeIndicatorAutoHidden: Bool { return true }
    private var plan: OrientationPlan {
        return Rotation.plan(rotation: rotation, allowed: DeviceInfo.allowedOrientations)
    }

    // Never follow the sensor: exactly one orientation is supported at any time.
    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { return plan.orientation.mask }
    override var preferredInterfaceOrientationForPresentation: UIInterfaceOrientation { return plan.orientation.interfaceOrientation }
    override var shouldAutorotate: Bool { return true }
    override var preferredScreenEdgesDeferringSystemGestures: UIRectEdge { return .all }

    deinit {
        statsTimer?.invalidate()
        senseTimer?.invalidate()
        gravitySensor.stop()
        cameraView.setRunning(false)
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.clipsToBounds = true
        contentView.backgroundColor = .black
        contentView.clipsToBounds = true
        view.addSubview(contentView)

        var wallTime: () -> Double = { [weak self] in self?.client.wallTimeMs ?? 0 }
        #if DEBUG
        // Test hook: `-debugWallTime <ms>` freezes every animation at a known wall time.
        let frozen = UserDefaults.standard.double(forKey: "debugWallTime")
        if frozen > 0 { wallTime = { frozen } }
        #endif
        stage.wallTime = wallTime
        stage.onSend = { [weak self] message in self?.client.send(message) }
        stage.onLongPress = { [weak self] in self?.longPressed() }
        stage.onPictureVisibilityChanged = { [weak self] in self?.updateStatusLabel() }
        stage.clockInfo = { [weak self] in
            guard let client = self?.client, client.isConnected else { return nil }
            return (client.clockOffsetMs, client.clockRttMs)
        }
        stage.showsHUD = Settings.debugHUD
        cameraView.onVisibilityChanged = { [weak self] in self?.updateStatusLabel() }
        stage.installCameraView(cameraView)
        contentView.addSubview(stage)

        statusLabel.textColor = UIColor(white: 1, alpha: 0.6)
        statusLabel.font = UIFont.systemFont(ofSize: 12)
        statusLabel.textAlignment = .center
        statusLabel.numberOfLines = 2
        statusLabel.adjustsFontSizeToFitWidth = true
        statusLabel.minimumScaleFactor = 0.7
        statusLabel.isUserInteractionEnabled = false
        contentView.addSubview(statusLabel)

        arrangeView.isHidden = true
        arrangeView.onSend = { [weak self] message in self?.client.send(message) }
        arrangeView.onImageURL = { [weak self] in self?.promptImageURL() }
        arrangeView.onHost = { [weak self] in self?.promptHost() }
        arrangeView.onDone = { [weak self] in self?.doneTapped() }
        arrangeView.onDebugHUD = { [weak self] on in
            Settings.debugHUD = on
            self?.stage.showsHUD = on
        }
        contentView.addSubview(arrangeView)

        #if DEBUG
        let order = UserDefaults.standard.integer(forKey: "debugSelectOrder")
        if order > 0 { arrangeView.debugSelectOrder = order }
        if UserDefaults.standard.bool(forKey: "debugShowFX") { arrangeView.debugShowFX = true }
        if let gesture = UserDefaults.standard.string(forKey: "debugGesture") {
            // Feed synthetic gestures once things have settled, one per second.
            for (i, name) in gesture.split(separator: ",").enumerated() {
                DispatchQueue.main.asyncAfter(deadline: .now() + 6 + Double(i)) { [weak self] in
                    self?.stage.debugGesture(String(name))
                }
            }
        }
        #endif

        imageStore.onChange = { [weak self] in self?.pictureChanged() }
        client.delegate = self
        imageStore.sync(image: client.state?.image, host: nil)
        if !isRunningTests {
            client.start()
            // Device stats for the host, every 10 s.
            UIDevice.current.isBatteryMonitoringEnabled = true
            statsTimer = Timer.scheduledTimer(withTimeInterval: DeviceStats.interval, repeats: true) { [weak self] _ in
                self?.sendDeviceStats()
            }
            // Tilt: gravity once a second after hello.
            gravitySensor.interface = Rotation.orientation(for: rotation)
            senseTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
                self?.sendSense()
            }
        }
        render()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        // Size and turn the content view, then lay everything out inside it.
        let plan = self.plan
        let outer = view.bounds
        let size = plan.swapsContentSize ? CGSize(width: outer.height, height: outer.width) : outer.size
        contentView.transform = .identity
        contentView.bounds = CGRect(origin: .zero, size: size)
        contentView.center = CGPoint(x: outer.midX, y: outer.midY)
        contentView.transform = CGAffineTransform(rotationAngle: -CGFloat(plan.contentTurn) * .pi / 180)

        arrangeView.frame = contentView.bounds
        stage.frame = contentView.bounds
        let inner = contentView.bounds.insetBy(dx: 16, dy: 12)
        statusLabel.frame = CGRect(x: inner.minX, y: inner.maxY - 34, width: inner.width, height: 34)
        // The drawing surface is the content view; a forced rotation changes its size and
        // that re-sends hello.
        if let hello = DeviceInfo.hello(viewSize: size) {
            client.updateHello(hello)
        }
        render()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        applyOrientation()
    }

    // MARK: Orientation

    /// Takes this device's `rotation` from a state; re-orients if it changed.
    private func adoptRotation(from state: WallState) {
        guard let own = state.device(withId: Settings.deviceId) else { return }
        let value = Rotation.normalize(own.rotation)
        guard value != rotation else { return }
        rotation = value
        Settings.rotation = value
        gravitySensor.interface = Rotation.orientation(for: value)
        applyOrientation()
    }

    /// Forces the interface into the orientation the current rotation calls for.
    private func applyOrientation() {
        guard isViewLoaded else { return }
        let target = plan.orientation
        if #available(iOS 16.0, *) {
            setNeedsUpdateOfSupportedInterfaceOrientations()
            if let scene = view.window?.windowScene {
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: target.mask), errorHandler: { _ in })
            }
        } else {
            let device = UIDevice.current
            // Nudge through "unknown" so UIKit re-evaluates even if the value looks unchanged.
            device.setValue(UIInterfaceOrientation.unknown.rawValue, forKey: "orientation")
            device.setValue(target.interfaceOrientation.rawValue, forKey: "orientation")
            UIViewController.attemptRotationToDeviceOrientation()
        }
        // Covers the cases where only the content turn changes and the interface does not.
        view.setNeedsLayout()
    }

    func appDidBecomeActive() {
        applyOrientation()
        appliedBrightness = nil
        applyBrightness()
        client.retryNow()
        appActive = true
        if !isRunningTests { gravitySensor.start() }
        updateCamera()
    }

    func appDidEnterBackground() {
        appActive = false
        gravitySensor.stop()
        updateCamera()
    }

    // MARK: Rendering

    private var mode: WallMode {
        if localPhotoOverride { return .photo }
        return client.state?.mode ?? .photo
    }

    private func render() {
        guard isViewLoaded else { return }
        let state = client.state
        applyBrightness()

        let arranging = mode == .arrange
        if arranging {
            arrangeView.update(state: state, ownId: Settings.deviceId, image: imageStore.image, status: client.statusText)
        } else if !arrangeView.isHidden {
            arrangeView.cancelInteraction()
        }
        arrangeView.isHidden = !arranging

        // The stage is not drawn (and does not animate) under the editor.
        stage.update(state: state, ownId: Settings.deviceId, hello: client.currentHello)
        stage.isHidden = arranging
        // Streaming (v4): only in photo mode and only while the host advertises it.
        let why: String
        if let stream = state?.stream, !arranging, client.isConnected, let host = client.connectedHost {
            why = "wanted from \(host):\(stream.port)"
            stage.setStream(host: host, port: stream.port, deviceId: Settings.deviceId)
        } else {
            why = state?.stream == nil ? "off: state has no stream" : arranging ? "off: arrange mode"
                : "off: control channel not connected"
            stage.setStream(host: nil, port: 0, deviceId: Settings.deviceId)
        }
        if why != streamReason {
            streamReason = why
            NSLog("PW: stream %@", why)
        }
        updateCamera()
        updateStatusLabel()
    }

    /// Camera turn: runs the front camera's preview exactly while the state asks for it in photo
    /// mode with the app active; otherwise the camera is released.
    private func updateCamera() {
        cameraView.interface = Rotation.orientation(for: rotation)
        cameraView.setRunning(!isRunningTests
            && CameraTurn.shouldRun(cameras: client.state?.cameras, mode: mode, active: appActive))
    }

    /// A small status line, only while disconnected and only over the idle animation.
    private func updateStatusLabel() {
        if mode == .photo && stage.isShowingIdle && !client.isConnected && cameraView.isHidden {
            statusLabel.isHidden = false
            statusLabel.text = "\(client.statusText)\nLong-press to enter the host address"
        } else {
            statusLabel.isHidden = true
        }
    }

    /// The image store finished loading (or dropped) a picture.
    private func pictureChanged() {
        stage.setPicture(imageStore.image?.cgImage, gif: imageStore.gif, info: imageStore.loadedInfo, key: imageStore.loadedKey)
        render()
    }

    private func applyBrightness() {
        guard let state = client.state else { return }
        let value = CGFloat(Limits.clamp(state.brightness, to: Limits.brightnessRange))
        if appliedBrightness == nil || abs(appliedBrightness! - value) > 0.001 {
            appliedBrightness = value
            UIScreen.main.brightness = value
        }
    }

    private func sendDeviceStats() {
        guard client.isConnected else { return }
        let device = UIDevice.current
        let level = Double(device.batteryLevel)
        let charging: Bool?
        switch device.batteryState {
        case .charging, .full: charging = true
        case .unplugged: charging = false
        default: charging = nil
        }
        let thermal: String
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: thermal = "nominal"
        case .fair: thermal = "fair"
        case .serious: thermal = "serious"
        case .critical: thermal = "critical"
        @unknown default: thermal = "nominal"
        }
        client.send(.deviceStats(DeviceStats(battery: level >= 0 ? level : nil, charging: charging, tempC: nil, thermal: thermal,
                                             fps: stage.renderFps, streaming: stage.isStreaming,
                                             uptimeS: ProcessInfo.processInfo.systemUptime - launchTime)))
    }

    private func sendSense() {
        guard client.isConnected, client.currentHello != nil else { return }
        client.send(.sense(gravity: gravitySensor.gravity))
    }

    // MARK: WallClientDelegate

    func wallClient(_ client: WallClient, didUpdate state: WallState) {
        localPhotoOverride = false
        adoptRotation(from: state)
        imageStore.sync(image: state.image, host: client.connectedHost)
        render()
    }

    func wallClient(_ client: WallClient, didReceiveError message: String) {
        if mode == .arrange {
            arrangeView.showError(message)
        }
    }

    func wallClient(_ client: WallClient, didReceiveRippleAt x: Double, y: Double, at: Double) {
        stage.addRipple(x: x, y: y, at: at)
    }

    func wallClient(_ client: WallClient, didReceiveChime event: ChimeEvent) {
        chimePlayer.play(event, deviceId: Settings.deviceId, clockOffsetMs: client.clockOffsetMs)
    }

    func wallClientDidChangeConnection(_ client: WallClient) {
        if client.isConnected {
            imageStore.sync(image: client.state?.image, host: client.connectedHost)
        }
        render()
    }

    // MARK: Actions

    private func longPressed() {
        guard mode == .photo else { return }
        if client.isConnected {
            client.send(.setMode(.arrange))
        } else {
            promptHost()
        }
    }

    private func doneTapped() {
        if client.isConnected {
            client.send(.setMode(.photo))
        } else {
            localPhotoOverride = true
            render()
        }
    }

    private func prompt(title: String, message: String, text: String?, placeholder: String,
                        keyboard: UIKeyboardType, action: String, handler: @escaping (String) -> Void) {
        guard presentedViewController == nil else { return }
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        alert.addTextField { field in
            field.text = text
            field.placeholder = placeholder
            field.keyboardType = keyboard
            field.autocorrectionType = .no
            field.autocapitalizationType = .none
            field.spellCheckingType = .no
            field.clearButtonMode = .always
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel, handler: nil))
        alert.addAction(UIAlertAction(title: action, style: .default) { [weak alert] _ in
            handler(alert?.textFields?.first?.text ?? "")
        })
        present(alert, animated: true, completion: nil)
    }

    private func promptHost() {
        prompt(title: "Host address",
               message: "IP address of the Photo Wall host. Leave empty to rely on automatic discovery.",
               text: Settings.manualHost, placeholder: "192.168.1.50",
               keyboard: .numbersAndPunctuation, action: "Save") { [weak self] text in
            self?.client.setManualHost(HostAddress.normalize(text))
        }
    }

    private func promptImageURL() {
        prompt(title: "Image URL",
               message: "The host downloads this image and shows it across the wall.",
               text: client.state?.image?.url, placeholder: "https://example.com/photo.jpg",
               keyboard: .URL, action: "Set") { [weak self] text in
            let url = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !url.isEmpty, url.count <= 2048 else { return }
            self?.client.send(.setImage(url: url))
        }
    }
}
