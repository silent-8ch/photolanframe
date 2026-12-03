import UIKit

/// A button that fires once on touch down and then repeats while held.
final class RepeatButton: UIButton {
    var onFire: (() -> Void)?
    private var timer: Timer?

    override init(frame: CGRect) {
        super.init(frame: frame)
        addTarget(self, action: #selector(pressed), for: .touchDown)
        addTarget(self, action: #selector(released), for: [.touchUpInside, .touchUpOutside, .touchCancel, .touchDragExit])
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    deinit {
        timer?.invalidate()
    }

    override var isEnabled: Bool {
        didSet {
            alpha = isEnabled ? 1 : 0.35
            if !isEnabled { released() }
        }
    }

    override func willMove(toWindow newWindow: UIWindow?) {
        super.willMove(toWindow: newWindow)
        if newWindow == nil { released() }
    }

    @objc private func pressed() {
        released()
        onFire?()
        schedule(after: 0.45, repeats: false) { [weak self] in
            self?.schedule(after: 0.08, repeats: true) { [weak self] in
                guard let self = self else { return }
                if self.isTracking && self.isEnabled && self.window != nil {
                    self.onFire?()
                } else {
                    self.released()
                }
            }
        }
    }

    private func schedule(after interval: TimeInterval, repeats: Bool, _ body: @escaping () -> Void) {
        timer?.invalidate()
        let t = Timer(timeInterval: interval, repeats: repeats) { _ in body() }
        RunLoop.main.add(t, forMode: .common)
        timer = t
    }

    @objc private func released() {
        timer?.invalidate()
        timer = nil
    }
}

enum ControlStyle {
    static let fill = UIColor(white: 1, alpha: 0.16)
    static let text = UIColor.white
    static let dim = UIColor(white: 1, alpha: 0.6)

    static func apply(to button: UIButton, title: String, size: CGFloat = 15) {
        button.setTitle(title, for: .normal)
        button.setTitleColor(text, for: .normal)
        button.setTitleColor(UIColor(white: 1, alpha: 0.4), for: .highlighted)
        button.titleLabel?.font = UIFont.boldSystemFont(ofSize: size)
        button.titleLabel?.adjustsFontSizeToFitWidth = true
        button.titleLabel?.minimumScaleFactor = 0.6
        button.backgroundColor = fill
        button.layer.cornerRadius = 6
    }
}

/// "Title  [−]  value  [+]"
final class StepperRow: UIView {
    /// Called with -1 or +1.
    var onStep: ((Int) -> Void)?

    private let titleLabel = UILabel()
    private let valueLabel = UILabel()
    private let minus = RepeatButton(frame: .zero)
    private let plus = RepeatButton(frame: .zero)

    init(title: String) {
        super.init(frame: .zero)
        titleLabel.text = title
        titleLabel.textColor = ControlStyle.dim
        titleLabel.font = UIFont.systemFont(ofSize: 14)
        titleLabel.adjustsFontSizeToFitWidth = true
        titleLabel.minimumScaleFactor = 0.6
        valueLabel.textColor = ControlStyle.text
        valueLabel.font = UIFont.monospacedDigitSystemFont(ofSize: 16, weight: .semibold)
        valueLabel.textAlignment = .center
        valueLabel.adjustsFontSizeToFitWidth = true
        valueLabel.minimumScaleFactor = 0.6
        ControlStyle.apply(to: minus, title: "\u{2212}", size: 20)
        ControlStyle.apply(to: plus, title: "+", size: 20)
        minus.accessibilityLabel = "\(title) minus"
        plus.accessibilityLabel = "\(title) plus"
        minus.onFire = { [weak self] in self?.onStep?(-1) }
        plus.onFire = { [weak self] in self?.onStep?(1) }
        [titleLabel, minus, valueLabel, plus].forEach(addSubview)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    var value: String? {
        get { return valueLabel.text }
        set { valueLabel.text = newValue }
    }

    var isEnabled: Bool = true {
        didSet {
            minus.isEnabled = isEnabled
            plus.isEnabled = isEnabled
            valueLabel.alpha = isEnabled ? 1 : 0.35
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let h = bounds.height
        let buttonW = min(max(h * 1.4, 44), bounds.width * 0.22)
        let titleW = min(72, bounds.width * 0.26)
        let inset: CGFloat = 2
        titleLabel.frame = CGRect(x: 0, y: 0, width: titleW, height: h)
        plus.frame = CGRect(x: bounds.width - buttonW, y: inset, width: buttonW, height: h - 2 * inset)
        let minusX = titleW + 4
        minus.frame = CGRect(x: minusX, y: inset, width: buttonW, height: h - 2 * inset)
        valueLabel.frame = CGRect(x: minus.frame.maxX + 4, y: 0,
                                  width: max(0, plus.frame.minX - minus.frame.maxX - 8), height: h)
    }
}
