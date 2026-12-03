import UIKit

/// The arrange-mode editor: wall map (drag, snap, select) plus device and wall controls.
final class ArrangeView: UIView {
    var onSend: ((FrameMessage) -> Void)?
    var onImageURL: (() -> Void)?
    var onHost: (() -> Void)?
    var onDone: (() -> Void)?
    /// The local debug HUD switch in the FX panel changed.
    var onDebugHUD: ((Bool) -> Void)?

    #if DEBUG
    /// Test hook: preselect the device with this order number.
    var debugSelectOrder: Int?
    /// Test hook: open the FX panel as soon as the editor appears.
    var debugShowFX = false
    #endif

    private struct Drag {
        let id: String
        let startX: Double
        let startY: Double
        let transform: MapTransform
        var throttle = Throttle(minInterval: 0.1)
        var lastX: Double
        var lastY: Double
        var moved = false
    }

    private let backdropClip = UIView()
    private let backdrop = UIImageView()
    private let canvas = MapCanvasView(frame: .zero)
    private let ownLabel = UILabel()
    private let panel = UIView()
    private let titleLabel = UILabel()
    private let forgetButton = UIButton(type: .custom)
    private let rotateButton = UIButton(type: .custom)
    private let scaleRow = StepperRow(title: "Scale")
    private let bezelXRow = StepperRow(title: "Bezel X")
    private let bezelYRow = StepperRow(title: "Bezel Y")
    private let brightnessRow = StepperRow(title: "Brightness")
    private let urlButton = UIButton(type: .custom)
    private let hostButton = UIButton(type: .custom)
    private let fxButton = UIButton(type: .custom)
    private let fxPanel = FXPanelView(frame: .zero)
    private let doneButton = UIButton(type: .custom)
    private let statusLabel = UILabel()
    private let toastLabel = UILabel()

    private var state: WallState?
    private var ownId = ""
    private var selectedId: String?
    private var overrides = ArrangeOverrides()
    private var drag: Drag?
    private var mapArea = CGRect.zero
    private var currentTransform: MapTransform?
    private var currentDevices: [WallDevice] = []
    private var toastTimer: Timer?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true

        backdropClip.clipsToBounds = true
        backdropClip.isUserInteractionEnabled = false
        backdrop.alpha = 0.3
        backdrop.contentMode = .scaleToFill
        backdropClip.addSubview(backdrop)
        addSubview(backdropClip)

        addSubview(canvas)
        canvas.addGestureRecognizer(UIPanGestureRecognizer(target: self, action: #selector(handlePan(_:))))
        canvas.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(handleTap(_:))))

        ownLabel.font = UIFont.systemFont(ofSize: 64, weight: .heavy)
        ownLabel.textAlignment = .left
        ownLabel.shadowColor = .black
        ownLabel.shadowOffset = CGSize(width: 0, height: 1)
        ownLabel.isUserInteractionEnabled = false
        addSubview(ownLabel)

        panel.backgroundColor = UIColor(white: 0.11, alpha: 1)
        addSubview(panel)

        titleLabel.textColor = .white
        titleLabel.font = UIFont.boldSystemFont(ofSize: 15)
        titleLabel.adjustsFontSizeToFitWidth = true
        titleLabel.minimumScaleFactor = 0.7
        statusLabel.textColor = ControlStyle.dim
        statusLabel.font = UIFont.systemFont(ofSize: 11)
        statusLabel.textAlignment = .center
        statusLabel.adjustsFontSizeToFitWidth = true
        statusLabel.minimumScaleFactor = 0.7

        ControlStyle.apply(to: forgetButton, title: "Forget")
        forgetButton.backgroundColor = UIColor(rgb: 0xB00020)
        ControlStyle.apply(to: rotateButton, title: "Rotate")
        rotateButton.addTarget(self, action: #selector(rotateTapped), for: .touchUpInside)
        ControlStyle.apply(to: urlButton, title: "Image URL")
        ControlStyle.apply(to: hostButton, title: "Host")
        ControlStyle.apply(to: fxButton, title: "FX")
        fxButton.addTarget(self, action: #selector(fxTapped), for: .touchUpInside)
        fxPanel.isHidden = true
        fxPanel.onSend = { [weak self] message in self?.onSend?(message) }
        fxPanel.onClose = { [weak self] in self?.fxPanel.isHidden = true }
        fxPanel.onDebugHUD = { [weak self] on in self?.onDebugHUD?(on) }
        ControlStyle.apply(to: doneButton, title: "Done")
        doneButton.backgroundColor = UIColor(rgb: 0x2E7D32)
        forgetButton.addTarget(self, action: #selector(forgetTapped), for: .touchUpInside)
        urlButton.addTarget(self, action: #selector(urlTapped), for: .touchUpInside)
        hostButton.addTarget(self, action: #selector(hostTapped), for: .touchUpInside)
        doneButton.addTarget(self, action: #selector(doneTapped), for: .touchUpInside)

        scaleRow.onStep = { [weak self] dir in self?.stepSelected(.scale, dir) }
        bezelXRow.onStep = { [weak self] dir in self?.stepSelected(.bezelX, dir) }
        bezelYRow.onStep = { [weak self] dir in self?.stepSelected(.bezelY, dir) }
        brightnessRow.onStep = { [weak self] dir in self?.stepBrightness(dir) }

        [titleLabel, forgetButton, rotateButton, scaleRow, bezelXRow, bezelYRow, brightnessRow,
         urlButton, hostButton, fxButton, doneButton, statusLabel, fxPanel].forEach(panel.addSubview)

        forgetButton.isHidden = true
        rotateButton.isHidden = true

        toastLabel.backgroundColor = UIColor(rgb: 0xB00020, alpha: 0.95)
        toastLabel.textColor = .white
        toastLabel.font = UIFont.boldSystemFont(ofSize: 13)
        toastLabel.textAlignment = .center
        toastLabel.numberOfLines = 3
        toastLabel.layer.cornerRadius = 6
        toastLabel.clipsToBounds = true
        toastLabel.isHidden = true
        toastLabel.isUserInteractionEnabled = false
        addSubview(toastLabel)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    deinit {
        toastTimer?.invalidate()
    }

    // MARK: Input from the controller

    func update(state: WallState?, ownId: String, image: UIImage?, status: String) {
        self.state = state
        self.ownId = ownId
        if backdrop.image !== image {
            backdrop.image = image
        }
        statusLabel.text = status
        overrides.expire(now: now(), keeping: drag?.id)
        #if DEBUG
        if debugShowFX {
            debugShowFX = false
            fxPanel.isHidden = false
        }
        if selectedId == nil, let order = debugSelectOrder, let d = state?.devices.first(where: { $0.order == order }) {
            selectedId = d.id
            debugSelectOrder = nil
        }
        #endif
        refresh()
    }

    func showError(_ message: String) {
        toastTimer?.invalidate()
        toastLabel.text = message.isEmpty ? "Error" : String(message.prefix(200))
        toastLabel.isHidden = false
        setNeedsLayout()
        toastTimer = Timer.scheduledTimer(withTimeInterval: 4, repeats: false) { [weak self] _ in
            self?.toastLabel.isHidden = true
        }
    }

    /// Ends any drag in progress (e.g. when the editor is hidden).
    func cancelInteraction() {
        if drag != nil {
            drag = nil
            refresh()
        }
    }

    // MARK: Layout

    override func safeAreaInsetsDidChange() {
        super.safeAreaInsetsDidChange()
        setNeedsLayout()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let safe = bounds.inset(by: safeAreaInsets)
        guard safe.width > 0, safe.height > 0 else { return }
        let landscape = safe.width > safe.height
        let pad: CGFloat = 8
        let statusH: CGFloat = 16
        let rows: CGFloat = 6

        let area: CGRect
        let content: CGRect
        if landscape {
            let panelW = min(300, max(200, safe.width * 0.42))
            panel.frame = CGRect(x: safe.maxX - panelW, y: 0, width: bounds.width - (safe.maxX - panelW), height: bounds.height)
            content = CGRect(x: pad, y: safe.minY + pad, width: panelW - 2 * pad, height: safe.height - 2 * pad)
            area = CGRect(x: 0, y: 0, width: panel.frame.minX, height: bounds.height)
        } else {
            let rowH = min(38, max(28, safe.height * 0.065))
            let panelH = rows * rowH + statusH + 2 * pad
            let top = safe.maxY - panelH
            panel.frame = CGRect(x: 0, y: top, width: bounds.width, height: bounds.height - top)
            content = CGRect(x: safe.minX + pad, y: pad, width: safe.width - 2 * pad, height: panelH - 2 * pad)
            area = CGRect(x: 0, y: 0, width: bounds.width, height: top)
        }
        let rowH = min(40, (content.height - statusH) / rows)

        func row(_ index: CGFloat) -> CGRect {
            return CGRect(x: content.minX, y: content.minY + index * rowH, width: content.width, height: rowH).insetBy(dx: 0, dy: 1)
        }
        let first = row(0)
        // Title | Rotate | Forget (Forget only takes room while it is shown).
        let buttonW: CGFloat = min(80, first.width * 0.26)
        var right = first.maxX
        if !forgetButton.isHidden {
            forgetButton.frame = CGRect(x: right - buttonW, y: first.minY + 1, width: buttonW, height: first.height - 2)
            right = forgetButton.frame.minX - 6
        }
        if !rotateButton.isHidden {
            rotateButton.frame = CGRect(x: right - buttonW, y: first.minY + 1, width: buttonW, height: first.height - 2)
            right = rotateButton.frame.minX - 6
        }
        titleLabel.frame = CGRect(x: first.minX, y: first.minY, width: max(0, right - first.minX), height: first.height)
        scaleRow.frame = row(1)
        bezelXRow.frame = row(2)
        bezelYRow.frame = row(3)
        brightnessRow.frame = row(4)
        let buttons = row(5).insetBy(dx: 0, dy: 1)
        let gap: CGFloat = 6
        let unit = (buttons.width - 3 * gap) / 10
        urlButton.frame = CGRect(x: buttons.minX, y: buttons.minY, width: unit * 3.4, height: buttons.height)
        hostButton.frame = CGRect(x: urlButton.frame.maxX + gap, y: buttons.minY, width: unit * 2.2, height: buttons.height)
        fxButton.frame = CGRect(x: hostButton.frame.maxX + gap, y: buttons.minY, width: unit * 1.8, height: buttons.height)
        doneButton.frame = CGRect(x: fxButton.frame.maxX + gap, y: buttons.minY, width: unit * 2.6, height: buttons.height)
        // The FX settings take over the whole control panel while open.
        fxPanel.frame = panel.bounds
        fxPanel.contentInsets = UIEdgeInsets(top: content.minY, left: content.minX, bottom: panel.bounds.height - content.maxY,
                                             right: panel.bounds.width - content.maxX)
        statusLabel.frame = CGRect(x: content.minX, y: content.minY + rows * rowH, width: content.width, height: statusH)

        backdropClip.frame = area
        canvas.frame = area
        let insets = UIEdgeInsets(top: max(safeAreaInsets.top, 0) + 10, left: max(safeAreaInsets.left, 0) + 10,
                                  bottom: (landscape ? safeAreaInsets.bottom : 0) + 10, right: 10)
        mapArea = area.inset(by: insets)

        ownLabel.frame = CGRect(x: area.minX + safeAreaInsets.left + 10, y: area.minY + safeAreaInsets.top + 2, width: 140, height: 70)
        let toastW = min(area.width - 20, 320)
        toastLabel.frame = CGRect(x: area.midX - toastW / 2, y: mapArea.maxY - 54, width: toastW, height: 54)

        refresh()
    }

    // MARK: Rendering

    private func now() -> TimeInterval {
        return ProcessInfo.processInfo.systemUptime
    }

    private func refresh() {
        guard let state = state else {
            currentDevices = []
            currentTransform = nil
            canvas.configure(devices: [], transform: nil, ownId: ownId, selectedId: nil)
            backdrop.isHidden = true
            ownLabel.text = nil
            updatePanel()
            return
        }
        let devices = overrides.apply(to: state.devices)
        if let sel = selectedId, !devices.contains(where: { $0.id == sel }) {
            selectedId = nil
        }
        if let d = drag, !devices.contains(where: { $0.id == d.id }) {
            drag = nil
        }
        let bounds = Geometry.worldBounds(devices)
        let transform: MapTransform?
        if let d = drag {
            transform = d.transform
        } else if let b = bounds, mapArea.width > 0, mapArea.height > 0 {
            transform = MapLayout.fit(bounds: b, into: MMRect(mapArea))
        } else {
            transform = nil
        }
        currentDevices = devices
        currentTransform = transform
        canvas.configure(devices: devices, transform: transform, ownId: ownId, selectedId: selectedId)

        // Dimmed image behind the map, in its B-covering position.
        var backdropFrame: CGRect?
        if let t = transform, let b = bounds, let info = state.image, let image = backdrop.image {
            let iw = info.width > 0 ? Double(info.width) : Double(image.size.width)
            let ih = info.height > 0 ? Double(info.height) : Double(image.size.height)
            if let p = Geometry.imagePlacement(bounds: b, imageWidth: iw, imageHeight: ih) {
                let r = CGRect(t.rect(p.rect)).offsetBy(dx: -backdropClip.frame.minX, dy: -backdropClip.frame.minY)
                if r.isDrawable { backdropFrame = r }
            }
        }
        if let f = backdropFrame {
            backdrop.frame = f
            backdrop.isHidden = false
        } else {
            backdrop.isHidden = true
        }

        if let own = devices.first(where: { $0.id == ownId }) {
            ownLabel.text = "\(own.order)"
            ownLabel.textColor = UIColor.wallColour(order: own.order)
        } else {
            ownLabel.text = nil
        }
        updatePanel()
    }

    private func updatePanel() {
        let selected = currentDevices.first { $0.id == selectedId }
        if let d = selected {
            let name = d.name.isEmpty ? "Device" : d.name
            titleLabel.text = "#\(d.order) \(d.rotation)\u{00B0} \(name)" + (d.id == ownId ? " (this)" : "") + (d.online ? "" : " (offline)")
            titleLabel.textColor = .white
            scaleRow.value = String(format: "%.2f", d.scale)
            bezelXRow.value = String(format: "%.1f mm", d.bezelX)
            bezelYRow.value = String(format: "%.1f mm", d.bezelY)
        } else {
            titleLabel.text = state == nil ? "Waiting for host" : "Tap a device to select, drag to move"
            titleLabel.textColor = ControlStyle.dim
            scaleRow.value = "\u{2013}"
            bezelXRow.value = "\u{2013}"
            bezelYRow.value = "\u{2013}"
        }
        scaleRow.isEnabled = selected != nil
        bezelXRow.isEnabled = selected != nil
        bezelYRow.isEnabled = selected != nil
        let forgetHidden = !(selected.map { !$0.online } ?? false)
        let rotateHidden = selected == nil
        if forgetButton.isHidden != forgetHidden || rotateButton.isHidden != rotateHidden {
            forgetButton.isHidden = forgetHidden
            rotateButton.isHidden = rotateHidden
            setNeedsLayout()
        }
        fxPanel.update(effects: state?.effects ?? WallEffects(), enabled: state != nil)
        if let s = state {
            brightnessRow.value = "\(Int((overrides.brightness(over: s.brightness) * 100).rounded()))%"
            brightnessRow.isEnabled = true
        } else {
            brightnessRow.value = "\u{2013}"
            brightnessRow.isEnabled = false
        }
    }

    // MARK: Controls

    private enum Field { case scale, bezelX, bezelY }

    private func stepSelected(_ field: Field, _ direction: Int) {
        guard let d = currentDevices.first(where: { $0.id == selectedId }) else { return }
        let t = now()
        switch field {
        case .scale:
            let v = Stepping.step(d.scale, by: direction, step: Limits.scaleStep, range: Limits.scaleRange)
            overrides.setScale(id: d.id, v, now: t)
            onSend?(.setDevice(id: d.id, scale: v, bezelX: nil, bezelY: nil))
        case .bezelX:
            let v = Stepping.step(d.bezelX, by: direction, step: Limits.bezelStep, range: Limits.bezelRange)
            overrides.setBezelX(id: d.id, v, now: t)
            onSend?(.setDevice(id: d.id, scale: nil, bezelX: v, bezelY: nil))
        case .bezelY:
            let v = Stepping.step(d.bezelY, by: direction, step: Limits.bezelStep, range: Limits.bezelRange)
            overrides.setBezelY(id: d.id, v, now: t)
            onSend?(.setDevice(id: d.id, scale: nil, bezelX: nil, bezelY: v))
        }
        refresh()
    }

    private func stepBrightness(_ direction: Int) {
        guard let s = state else { return }
        let v = Stepping.step(overrides.brightness(over: s.brightness), by: direction,
                              step: Limits.brightnessStep, range: Limits.brightnessRange)
        overrides.setBrightness(v, now: now())
        onSend?(.setBrightness(v))
        refresh()
    }

    @objc private func forgetTapped() {
        guard let d = currentDevices.first(where: { $0.id == selectedId }), !d.online else { return }
        onSend?(.forget(id: d.id))
        overrides.remove(id: d.id)
        selectedId = nil
        refresh()
    }

    @objc private func rotateTapped() {
        guard let d = currentDevices.first(where: { $0.id == selectedId }) else { return }
        let v = Rotation.next(d.rotation)
        overrides.setRotation(id: d.id, v, now: now())
        onSend?(.setDevice(id: d.id, scale: nil, bezelX: nil, bezelY: nil, rotation: v))
        refresh()
    }

    @objc private func fxTapped() {
        fxPanel.isHidden = false
        updatePanel()
    }

    @objc private func urlTapped() { onImageURL?() }
    @objc private func hostTapped() { onHost?() }
    @objc private func doneTapped() { onDone?() }

    // MARK: Map gestures

    private func device(at point: CGPoint) -> String? {
        guard let t = currentTransform else { return nil }
        return MapLayout.hitTest(x: t.worldX(Double(point.x)), y: t.worldY(Double(point.y)),
                                 devices: currentDevices, slop: 8 / t.scale)
    }

    @objc private func handleTap(_ g: UITapGestureRecognizer) {
        guard g.state == .ended else { return }
        selectedId = device(at: g.location(in: canvas))
        refresh()
    }

    @objc private func handlePan(_ g: UIPanGestureRecognizer) {
        let translation = g.translation(in: canvas)
        switch g.state {
        case .began:
            let location = g.location(in: canvas)
            let start = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
            guard let t = currentTransform, let id = device(at: start),
                  let d = currentDevices.first(where: { $0.id == id }) else {
                drag = nil
                return
            }
            selectedId = id
            drag = Drag(id: id, startX: d.x, startY: d.y, transform: t, lastX: d.x, lastY: d.y)
            dragMoved(translation)
        case .changed:
            dragMoved(translation)
        case .ended, .cancelled, .failed:
            guard let d = drag else { return }
            drag = nil
            if d.moved {
                overrides.setPosition(id: d.id, x: d.lastX, y: d.lastY, now: now())
                onSend?(.moveDevice(id: d.id, x: d.lastX, y: d.lastY))
            }
            refresh()
        default:
            break
        }
    }

    private func dragMoved(_ translation: CGPoint) {
        guard var d = drag, let device = currentDevices.first(where: { $0.id == d.id }) else { return }
        let proposedX = d.startX + Double(translation.x) / d.transform.scale
        let proposedY = d.startY + Double(translation.y) / d.transform.scale
        guard proposedX.isFinite, proposedY.isFinite else { return }
        let snapped = Snapping.snappedPosition(device: device, x: proposedX, y: proposedY, others: currentDevices)
        guard snapped.x != d.lastX || snapped.y != d.lastY else { return }
        d.lastX = snapped.x
        d.lastY = snapped.y
        d.moved = true
        let t = now()
        overrides.setPosition(id: d.id, x: snapped.x, y: snapped.y, now: t)
        if d.throttle.shouldFire(now: t) {
            onSend?(.moveDevice(id: d.id, x: snapped.x, y: snapped.y))
        }
        drag = d
        refresh()
    }
}
