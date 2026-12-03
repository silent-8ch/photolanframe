import UIKit

/// The `FX` settings in arrange mode: Drift, Transition, Overlay, Ball, Reset view.
final class FXPanelView: UIView {
    var onSend: ((FrameMessage) -> Void)?
    var onClose: (() -> Void)?
    /// Local-only: show the debug HUD in photo mode on this device.
    var onDebugHUD: ((Bool) -> Void)?

    private let titleLabel = UILabel()
    private let backButton = UIButton(type: .custom)
    private let driftButton = UIButton(type: .custom)
    private let ballButton = UIButton(type: .custom)
    private let transitionLabel = UILabel()
    private let overlayLabel = UILabel()
    private let transitionControl = UISegmentedControl(items: ["Fade", "Wipe", "None"])
    private let overlayControl = UISegmentedControl(items: ["None", "Snow", "Rain", "Flies", "Sweep"])
    private let resetButton = UIButton(type: .custom)
    private let debugButton = UIButton(type: .custom)
    private var debugOn = Settings.debugHUD

    private var effects = WallEffects()
    /// Local choice shown until the host's state has had time to echo it.
    private var pending: (effects: WallEffects, stamp: TimeInterval)?

    /// Content area inside the panel (set by the owner's layout).
    var contentInsets = UIEdgeInsets(top: 8, left: 8, bottom: 8, right: 8) {
        didSet { setNeedsLayout() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = UIColor(white: 0.11, alpha: 1)

        titleLabel.text = "Effects"
        titleLabel.textColor = .white
        titleLabel.font = UIFont.boldSystemFont(ofSize: 15)
        for (label, text) in [(transitionLabel, "Transition"), (overlayLabel, "Overlay")] {
            label.text = text
            label.textColor = ControlStyle.dim
            label.font = UIFont.systemFont(ofSize: 13)
            label.adjustsFontSizeToFitWidth = true
            label.minimumScaleFactor = 0.6
        }
        ControlStyle.apply(to: backButton, title: "Back")
        ControlStyle.apply(to: resetButton, title: "Reset view")
        for b in [driftButton, ballButton] {
            ControlStyle.apply(to: b, title: "", size: 14)
        }
        ControlStyle.apply(to: debugButton, title: "", size: 14)
        debugButton.addTarget(self, action: #selector(debugTapped), for: .touchUpInside)
        showDebug()
        backButton.addTarget(self, action: #selector(backTapped), for: .touchUpInside)
        resetButton.addTarget(self, action: #selector(resetTapped), for: .touchUpInside)
        driftButton.addTarget(self, action: #selector(driftTapped), for: .touchUpInside)
        ballButton.addTarget(self, action: #selector(ballTapped), for: .touchUpInside)
        transitionControl.addTarget(self, action: #selector(transitionChanged), for: .valueChanged)
        overlayControl.addTarget(self, action: #selector(overlayChanged), for: .valueChanged)
        for control in [transitionControl, overlayControl] {
            let font = UIFont.boldSystemFont(ofSize: 12)
            if #available(iOS 13.0, *) {
                control.selectedSegmentTintColor = UIColor(white: 0.9, alpha: 1)
                control.backgroundColor = UIColor(white: 1, alpha: 0.12)
                control.setTitleTextAttributes([.foregroundColor: UIColor.white, .font: font], for: .normal)
                control.setTitleTextAttributes([.foregroundColor: UIColor.black, .font: font], for: .selected)
            } else {
                control.tintColor = UIColor(white: 0.9, alpha: 1)
                control.setTitleTextAttributes([.font: font], for: .normal)
            }
            control.apportionsSegmentWidthsByContent = false
        }
        [titleLabel, backButton, driftButton, ballButton, transitionLabel, transitionControl,
         overlayLabel, overlayControl, resetButton, debugButton].forEach(addSubview)
        show(effects)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    /// The host's current effects. A choice made here in the last second wins over it.
    func update(effects new: WallEffects, enabled: Bool) {
        let now = ProcessInfo.processInfo.systemUptime
        if let p = pending, abs(now - p.stamp) < 1.0 {
            effects = p.effects
        } else {
            pending = nil
            effects = new
        }
        show(effects)
        for control in [driftButton, ballButton, resetButton] as [UIButton] {
            control.isEnabled = enabled
            control.alpha = enabled ? 1 : 0.4
        }
        transitionControl.isEnabled = enabled
        overlayControl.isEnabled = enabled
    }

    private func show(_ e: WallEffects) {
        func set(_ button: UIButton, _ name: String, _ on: Bool) {
            button.setTitle("\(name) \(on ? "on" : "off")", for: .normal)
            button.backgroundColor = on ? UIColor(rgb: 0x2E7D32) : ControlStyle.fill
        }
        set(driftButton, "Drift", e.drift)
        set(ballButton, "Ball", e.ball)
        transitionControl.selectedSegmentIndex = TransitionKind.allCases.firstIndex(of: e.transition) ?? 0
        overlayControl.selectedSegmentIndex = OverlayKind.allCases.firstIndex(of: e.overlay) ?? 0
    }

    private func change(_ message: FrameMessage, _ edit: (inout WallEffects) -> Void) {
        edit(&effects)
        pending = (effects, ProcessInfo.processInfo.systemUptime)
        show(effects)
        onSend?(message)
    }

    @objc private func driftTapped() {
        let v = !effects.drift
        change(.setEffects(drift: v)) { $0.drift = v }
    }

    @objc private func ballTapped() {
        let v = !effects.ball
        change(.setEffects(ball: v)) { $0.ball = v }
    }

    @objc private func transitionChanged() {
        let all = TransitionKind.allCases
        guard all.indices.contains(transitionControl.selectedSegmentIndex) else { return }
        let v = all[transitionControl.selectedSegmentIndex]
        change(.setEffects(transition: v)) { $0.transition = v }
    }

    @objc private func overlayChanged() {
        let all = OverlayKind.allCases
        guard all.indices.contains(overlayControl.selectedSegmentIndex) else { return }
        let v = all[overlayControl.selectedSegmentIndex]
        change(.setEffects(overlay: v)) { $0.overlay = v }
    }

    @objc private func resetTapped() {
        onSend?(.setView(WallView()))
    }

    private func showDebug() {
        debugButton.setTitle("Debug \(debugOn ? "on" : "off")", for: .normal)
        debugButton.backgroundColor = debugOn ? UIColor(rgb: 0x2E7D32) : ControlStyle.fill
    }

    @objc private func debugTapped() {
        debugOn.toggle()
        showDebug()
        onDebugHUD?(debugOn)
    }

    @objc private func backTapped() {
        onClose?()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let content = bounds.inset(by: contentInsets)
        guard content.width > 0, content.height > 0 else { return }
        let rows: CGFloat = 5
        let rowH = min(40, content.height / rows)
        func row(_ index: CGFloat) -> CGRect {
            return CGRect(x: content.minX, y: content.minY + index * rowH, width: content.width, height: rowH).insetBy(dx: 0, dy: 2)
        }
        let gap: CGFloat = 6
        let first = row(0)
        let backW = min(80, first.width * 0.28)
        backButton.frame = CGRect(x: first.maxX - backW, y: first.minY, width: backW, height: first.height)
        titleLabel.frame = CGRect(x: first.minX, y: first.minY, width: first.width - backW - gap, height: first.height)

        let toggles = row(1)
        let toggleW = (toggles.width - gap) / 2
        driftButton.frame = CGRect(x: toggles.minX, y: toggles.minY, width: toggleW, height: toggles.height)
        ballButton.frame = CGRect(x: driftButton.frame.maxX + gap, y: toggles.minY, width: toggleW, height: toggles.height)

        let labelW = min(70, content.width * 0.24)
        let t = row(2)
        transitionLabel.frame = CGRect(x: t.minX, y: t.minY, width: labelW, height: t.height)
        transitionControl.frame = CGRect(x: t.minX + labelW + 4, y: t.minY, width: t.width - labelW - 4, height: t.height)
        let o = row(3)
        // Five segments need the whole width on a small screen: the label sits above only if there is room.
        if content.width >= 360 {
            overlayLabel.isHidden = false
            overlayLabel.frame = CGRect(x: o.minX, y: o.minY, width: labelW, height: o.height)
            overlayControl.frame = CGRect(x: o.minX + labelW + 4, y: o.minY, width: o.width - labelW - 4, height: o.height)
        } else {
            overlayLabel.isHidden = true
            overlayControl.frame = o
        }
        let last = row(4)
        let half = (last.width - gap) / 2
        resetButton.frame = CGRect(x: last.minX, y: last.minY, width: half, height: last.height)
        debugButton.frame = CGRect(x: resetButton.frame.maxX + gap, y: last.minY, width: half, height: last.height)
    }
}
