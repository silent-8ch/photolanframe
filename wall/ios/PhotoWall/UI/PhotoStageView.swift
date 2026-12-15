import UIKit

/// Everything photo mode draws, bottom to top: picture (or idle animation) with transition,
/// ball, clock, overlay, ripples. Pictures are layers that are only moved and scaled; one
/// display link (≤ 30 fps) runs while something is moving and is paused otherwise.
/// Also turns touches into the photo-mode gestures.
final class PhotoStageView: UIView {
    /// Wall time W in ms.
    var wallTime: () -> Double = { Date().timeIntervalSince1970 * 1000 }
    var onSend: ((FrameMessage) -> Void)?
    var onLongPress: (() -> Void)?
    /// Called when the stage starts or stops showing a picture (the status line depends on it).
    var onPictureVisibilityChanged: (() -> Void)?
    /// Clock sync figures for the debug HUD: (offset ms, rtt ms); nil while disconnected.
    var clockInfo: (() -> (offset: Double, rtt: Double?)?)?
    /// Local debug HUD: clock offset / rtt and GIF frame expected vs shown.
    var showsHUD = false {
        didSet {
            hudLabel.isHidden = !showsHUD
            refresh()
        }
    }

    private struct Picture {
        let key: String
        /// `image.rev`: seeds this picture's own Ken Burns path.
        let rev: Int
        var frame: CGImage
        let gif: GIFSource?
        let width: Double
        let height: Double
        /// `image.at` of this picture (GIF timeline and motion path origin).
        var at: Double
        var gifIndex = 0
    }

    // Inputs
    private var state: WallState?
    private var ownId = ""
    private var hello: HelloInfo?

    // Streaming (v4): the host's video, below everything local.
    private let streamView = StreamView(frame: .zero)
    private let streamClient = StreamClient()
    private var fallback = StreamFallback()
    private let streamDecoder = StreamDecoder()
    private var streamLink: CADisplayLink?
    private var streamFps = 60.0
    // Per-second figures for `streamStats`.
    private var statsSince: CFTimeInterval = 0
    private var statsShown = 0
    private var statsLate = 0
    private var statsDroppedBase = 0
    private var streaming = false

    // Layers and views, in draw order.
    private let idleView = IdleView(frame: .zero)
    private let oldLayer = CALayer()
    private let newContainer = CALayer()
    private let newLayer = CALayer()
    private let wipeMask = CAGradientLayer()
    private let ballLayer = CALayer()
    private let clockLayer = ClockLayer()
    private let overlayView = OverlayLayerView(frame: .zero)
    private let rippleView = RippleView(frame: .zero)
    /// PROTOCOL.md "Camera turn": covers everything but the HUD while it is visible.
    private var cameraView: UIView?
    private let hudLabel = UILabel()
    private var hudUpdated: CFTimeInterval = 0
    private var gifExpected = -1
    private var gifSkipped = 0

    // Pictures and transition
    private var current: Picture?
    private var previous: Picture?
    private var transitionStart = 0.0

    // View
    private var displayedView = WallView()
    private var localView = WallView()
    private var localViewUntil = 0.0
    private var viewThrottle = Throttle(minInterval: 1.0 / 15.0)
    private var lastStepTime: CFTimeInterval = 0
    private var localFps = 0.0
    private var localFpsSince: CFTimeInterval = 0
    private var localFpsFrames = 0
    private var viewInitialised = false

    // Ball held or thrown from this device, shown until the host's state catches up.
    private var localBall: WallBall?
    private var localBallUntil = 0.0

    private var ripples = RippleSet()
    private var gestures = PhotoGestures()
    private var touchIds: [ObjectIdentifier: Int] = [:]
    private var nextTouchId = 1
    private var longPressTimer: Timer?

    private var link: CADisplayLink?
    private var appActive = true
    private var showsPicture = false

    private final class LinkTarget {
        weak var view: PhotoStageView?
        @objc func tick() { view?.step() }
    }

    private static let layerActions: [String: CAAction] = [
        "position": NSNull(), "bounds": NSNull(), "frame": NSNull(), "contents": NSNull(),
        "hidden": NSNull(), "opacity": NSNull(), "mask": NSNull(), "transform": NSNull(), "anchorPoint": NSNull()
    ]

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true
        isMultipleTouchEnabled = true

        streamView.isHidden = true
        addSubview(streamView)
        // Socket, parsing and decoding all happen on the stream queue; the main thread only
        // picks up finished frames from its display link.
        let decoder = streamDecoder
        streamClient.onOpened = { decoder.reset() }
        streamClient.onPacket = { packet in decoder.submit(packet) }
        streamClient.onClosed = { decoder.reset() }
        streamClient.onInfo = { [weak self] info in
            guard let self = self else { return }
            self.streamFps = info.fps
            self.fallback.reset()
            self.streamView.reset(info: info)
            self.streamLink?.preferredFramesPerSecond = Int(min(max(info.fps, 1), 60))
            self.streamTick()
        }
        streamClient.onDisconnect = { [weak self] in
            guard let self = self else { return }
            self.fallback.reset()
            self.streamDecoder.clearFrames()
            self.streamView.reset(info: nil)
            self.streamTick()
        }

        addSubview(idleView)
        for l in [oldLayer, newContainer, newLayer, ballLayer] {
            l.actions = PhotoStageView.layerActions
        }
        oldLayer.contentsGravity = .resize
        newLayer.contentsGravity = .resize
        oldLayer.isHidden = true
        newContainer.isHidden = true
        newContainer.masksToBounds = true
        layer.addSublayer(oldLayer)
        newContainer.addSublayer(newLayer)
        layer.addSublayer(newContainer)

        // Wipe mask: opaque up to the edge, then a linear ramp to clear over the feather.
        wipeMask.actions = PhotoStageView.layerActions
        wipeMask.startPoint = CGPoint(x: 0, y: 0.5)
        wipeMask.endPoint = CGPoint(x: 1, y: 0.5)
        wipeMask.colors = [UIColor.black.cgColor, UIColor.black.cgColor, UIColor.clear.cgColor]

        ballLayer.contents = FXImages.ball
        ballLayer.contentsGravity = .resize
        ballLayer.isHidden = true
        layer.addSublayer(ballLayer)
        layer.addSublayer(clockLayer)

        addSubview(overlayView)
        addSubview(rippleView)

        hudLabel.isHidden = true
        hudLabel.isUserInteractionEnabled = false
        hudLabel.numberOfLines = 0
        hudLabel.font = UIFont.monospacedDigitSystemFont(ofSize: 11, weight: .medium)
        hudLabel.textColor = .white
        hudLabel.backgroundColor = UIColor(white: 0, alpha: 0.6)
        addSubview(hudLabel)

        let centre = NotificationCenter.default
        centre.addObserver(self, selector: #selector(becameActive), name: UIApplication.didBecomeActiveNotification, object: nil)
        centre.addObserver(self, selector: #selector(resignedActive), name: UIApplication.willResignActiveNotification, object: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not used")
    }

    deinit {
        link?.invalidate()
        streamLink?.invalidate()
        streamClient.stop()
        longPressTimer?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    // MARK: Inputs

    /// True while the host's video is what is on screen.
    var isStreaming: Bool { return streaming }

    /// Frames per second actually being drawn: the stream's when streaming, the local display
    /// link's while something local is animating, nil when nothing is moving.
    var renderFps: Double? {
        if streaming { return streamView.measuredFps > 0 ? streamView.measuredFps : nil }
        return link != nil && localFps > 0 ? localFps : nil
    }

    /// True while there is no picture to draw and the idle animation is what is shown.
    var isShowingIdle: Bool { return current == nil }

    func update(state: WallState?, ownId: String, hello: HelloInfo?) {
        // The surface changed size (rotation): the host closes the stream; ask for a new one.
        if let old = self.hello, let new = hello, old.widthPx != new.widthPx || old.heightPx != new.heightPx {
            streamClient.restart()
        }
        self.state = state
        self.ownId = ownId
        self.hello = hello
        if let info = state?.image {
            // The picture on screen follows the state's current `image.at` (it can change without
            // the picture changing, e.g. after a host restart), so its GIF timeline and motion
            // path stay the ones every other device is using.
            if current != nil, ImageStore.key(for: info) == current?.key, info.at.isFinite, current?.at != info.at {
                current?.at = info.at
            }
        } else {
            clearPictures()
        }
        refresh()
    }

    /// A newly loaded picture (or nil when there is none). The one on screen becomes the
    /// "previous picture" and the transition starts at `image.at`, or now if that has passed.
    func setPicture(_ image: CGImage?, gif: GIFSource?, info: WallImage?, key: String?) {
        guard let image = image, let info = info, let key = key else {
            clearPictures()
            refresh()
            return
        }
        guard key != current?.key else { return }
        let w = info.width > 0 ? Double(info.width) : Double(image.width)
        let h = info.height > 0 ? Double(info.height) : Double(image.height)
        // At most two decoded pictures: whatever was mid-transition is dropped.
        previous = current
        // `image.at` from the newest state if it still describes this picture, else from the load.
        var at = info.at
        if let live = state?.image, ImageStore.key(for: live) == key { at = live.at }
        current = Picture(key: key, rev: info.rev, frame: image, gif: gif, width: w, height: h, at: at.isFinite ? at : 0, gifIndex: 0)
        gifSkipped = 0
        gifExpected = -1
        transitionStart = max(info.at.isFinite ? info.at : 0, wallTime())
        oldLayer.contents = previous?.frame
        newLayer.contents = image
        refresh()
    }

    // MARK: Streaming

    /// Starts or stops receiving the host's video. `host` nil means no stream: render locally.
    func setStream(host: String?, port: Int, deviceId: String) {
        if let host = host {
            streamClient.start(host: host, port: port, deviceId: deviceId)
            setStreamLink(running: appActive)
        } else if streamClient.isStarted || streamLink != nil {
            streamClient.stop()
            setStreamLink(running: false)
            fallback.reset()
            streamDecoder.clearFrames()
            streamView.reset(info: nil)
            streamTick()
        }
    }

    private final class StreamLinkTarget {
        weak var view: PhotoStageView?
        @objc func tick() { view?.streamTick() }
    }

    /// The stream's own display link: runs while a stream is wanted and the app is active.
    private func setStreamLink(running: Bool) {
        if running, streamLink == nil {
            let target = StreamLinkTarget()
            target.view = self
            let l = CADisplayLink(target: target, selector: #selector(StreamLinkTarget.tick))
            l.preferredFramesPerSecond = Int(min(max(streamFps, 1), 60))
            l.add(to: .main, forMode: .common)
            streamLink = l
        } else if !running, let l = streamLink {
            l.invalidate()
            streamLink = nil
        }
    }

    /// Once per display frame while a stream is wanted: show the frame that is due, run the
    /// fallback state machine, and switch between video and local drawing.
    private func streamTick() {
        let now = CACurrentMediaTime()
        let w = wallTime()
        let frameMs = 1000 / max(streamFps, 1)
        if streamClient.isStarted, appActive {
            streamDecoder.pump(wallMs: w)
            if let due = streamDecoder.takeFrame(wallMs: w, frameMs: frameMs) {
                CATransaction.begin()
                CATransaction.setDisableActions(true)
                let shown = streamView.show(due.frame.buffer)
                CATransaction.commit()
                if shown {
                    // Presented now: this is what the 2 s rule and the keyframe switch count.
                    fallback.frame(now: now, keyframe: due.sawKeyframe, ptsMs: Double(due.frame.ptsMs))
                    statsShown += 1
                    if w - Double(due.frame.ptsMs) > frameMs { statsLate += 1 }
                }
            }
            // Adaptive quality: report the last second to the host.
            if statsSince == 0 { statsSince = now }
            if now - statsSince >= 1 {
                let stats = streamDecoder.stats()
                if streamClient.isConnected {
                    streamClient.send(StreamStats(shown: statsShown, late: statsLate,
                                                  dropped: max(0, stats.dropped - statsDroppedBase),
                                                  queue: stats.queued + stats.pending,
                                                  diag: streamDiag(stats)))
                }
                statsSince = now
                statsShown = 0
                statsLate = 0
                statsDroppedBase = stats.dropped
            }
        }
        // A frame is shown up to half a frame before its wall time; allow for that here.
        let mode = fallback.tick(now: now, wallMs: w + 1000 / max(streamFps, 1))
        let wantStreaming = mode == .stream && appActive && streamClient.isStarted
        if wantStreaming != streaming {
            streaming = wantStreaming
            streamView.isHidden = !streaming
            NSLog("PW: now rendering %@", streaming ? "STREAM" : "LOCAL")
            if streaming {
                // The video carries everything; local drawing stops.
                CATransaction.begin()
                CATransaction.setDisableActions(true)
                idleView.isHidden = true
                oldLayer.isHidden = true
                newContainer.isHidden = true
                ballLayer.isHidden = true
                clockLayer.isHidden = true
                overlayView.isHidden = true
                rippleView.isHidden = true
                CATransaction.commit()
                setLink(running: false)
            } else {
                overlayView.isHidden = false
                refresh()
            }
        }
        if streaming, showsHUD, now - hudUpdated > 0.2 {
            hudUpdated = now
            updateHUD()
        }
    }

    /// What the decoder is doing, for the host's log: this is how a stream that shows nothing
    /// can be told apart from afar (decoder silent, clock wrong, nothing arriving).
    private func streamDiag(_ stats: StreamDecoder.Stats) -> String {
        var parts = ["dec \(stats.decoded)", "err \(stats.errors)", "fly \(stats.inFlight)",
                     "pend \(stats.pending)", "q \(stats.queued)", "rst \(stats.restarts)"]
        if let ahead = stats.aheadMs, ahead.isFinite { parts.append(String(format: "ahead %.0f", ahead)) }
        if stats.skewMs != 0 { parts.append(String(format: "skew %.0f", stats.skewMs)) }
        if stats.stuck { parts.append("stuck") }
        if let clock = clockInfo?() {
            parts.append(String(format: "off %.0f", clock.offset))
            if let rtt = clock.rtt { parts.append(String(format: "rtt %.0f", rtt)) }
        }
        return parts.joined(separator: " ")
    }

    func addRipple(x: Double, y: Double, at: Double) {
        ripples.add(Ripple(x: x, y: y, at: at), wallTimeMs: wallTime())
        refresh()
    }

    private func clearPictures() {
        guard current != nil || previous != nil else { return }
        current = nil
        previous = nil
        oldLayer.contents = nil
        newLayer.contents = nil
        newContainer.mask = nil
    }

    /// Puts the camera turn's preview above everything photo mode draws, below the debug HUD.
    func installCameraView(_ view: UIView) {
        cameraView?.removeFromSuperview()
        cameraView = view
        view.frame = bounds
        insertSubview(view, belowSubview: hudLabel)
    }

    // MARK: Running

    override var isHidden: Bool {
        didSet { if isHidden != oldValue { refresh() } }
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        refresh()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        streamView.frame = bounds
        idleView.frame = bounds
        overlayView.frame = bounds
        rippleView.frame = bounds
        cameraView?.frame = bounds
        refresh()
    }

    @objc private func becameActive() {
        appActive = true
        if streamClient.isStarted {
            // The decoder does not survive the background: reconnect and start at a keyframe.
            fallback.reset()
            streamDecoder.clearFrames()
            streamView.reset(info: streamView.info)
            streamClient.restart()
            setStreamLink(running: true)
        }
        refresh()
    }

    @objc private func resignedActive() {
        appActive = false
        setStreamLink(running: false)
        streamTick()
        setLink(running: false)
    }

    /// Draws one frame and starts or stops the display link as needed.
    func refresh() {
        step()
    }

    private func setLink(running: Bool) {
        // A GIF swaps frames on the display link, so run it at full rate while one plays.
        let fps = current?.gif != nil ? 60 : 30
        if running, let l = link, l.preferredFramesPerSecond != fps {
            l.preferredFramesPerSecond = fps
        }
        if running, link == nil {
            let target = LinkTarget()
            target.view = self
            let l = CADisplayLink(target: target, selector: #selector(LinkTarget.tick))
            l.preferredFramesPerSecond = fps
            l.add(to: .main, forMode: .common)
            link = l
        } else if !running, let l = link {
            l.invalidate()
            link = nil
            lastStepTime = 0
        }
    }

    // MARK: One frame

    private func mapper() -> (map: WorldMapper, placement: IdleAnimation.Placement)? {
        let nativeScale = Double(UIScreen.main.nativeScale)
        guard nativeScale > 0,
              let p = IdleAnimation.placement(deviceId: ownId, devices: state?.devices ?? [],
                                              ownWidthPx: Double(hello?.widthPx ?? 0),
                                              ownWidthMm: hello?.widthMm ?? 0, ownHeightMm: hello?.heightMm ?? 0) else { return nil }
        let k = p.ppm / nativeScale
        guard k.isFinite, k > 0 else { return nil }
        return (WorldMapper(deviceX: p.deviceX, deviceY: p.deviceY, k: k), p)
    }

    /// Sizes, anchors and rotates a picture layer: the picture point (cx, cy) sits at B's centre
    /// and the layer turns about it, so a frame costs one transform. False if it cannot be drawn.
    private func place(_ layer: CALayer, picture: Picture, bounds: MMRect, view: WallView, wallTimeMs w: Double,
                       motionOn: Bool, map: WorldMapper) -> Bool {
        let motion = Motion.state(rev: picture.rev, at: picture.at, wallTimeMs: w, enabled: motionOn)
        guard let p = Motion.placement(bounds: bounds, imageWidth: picture.width, imageHeight: picture.height,
                                       view: view, motion: motion) else { return false }
        let size = CGSize(width: map.length(p.width), height: map.length(p.height))
        let centre = CGPoint(x: map.x(p.centerX), y: map.y(p.centerY))
        guard CGRect(origin: centre, size: size).isDrawable, p.theta.isFinite else { return false }
        layer.setAffineTransform(.identity)
        layer.anchorPoint = CGPoint(x: p.cx, y: p.cy)
        layer.bounds = CGRect(origin: .zero, size: size)
        layer.position = centre
        layer.setAffineTransform(CGAffineTransform(rotationAngle: CGFloat(p.theta)))
        return true
    }

    private var effects: WallEffects { return state?.effects ?? WallEffects() }

    private func step() {
        if streaming {
            // The host draws everything; nothing local moves.
            setLink(running: false)
            return
        }
        guard !isHidden, window != nil, bounds.width > 0, bounds.height > 0, let (map, placement) = mapper() else {
            setLink(running: false)
            return
        }
        let w = wallTime()
        let t = w / 1000
        let now = CACurrentMediaTime()
        // Time only counts between consecutive display-link frames; a one-off refresh has no dt.
        let dt = link != nil && lastStepTime > 0 ? min(max(now - lastStepTime, 0), 0.25) : 0
        lastStepTime = now
        if link != nil {
            localFpsFrames += 1
            if localFpsSince == 0 {
                localFpsSince = now
                localFpsFrames = 0
            } else if now - localFpsSince >= 1 {
                localFps = Double(localFpsFrames) / (now - localFpsSince)
                localFpsSince = now
                localFpsFrames = 0
            }
        } else {
            localFpsSince = 0
        }
        let b = placement.bounds
        let fx = effects
        var moving = false

        CATransaction.begin()
        CATransaction.setDisableActions(true)

        // View: the device being touched applies its own gesture at once; everyone else eases.
        let target: WallView
        if gestures.isPinching || now < localViewUntil {
            target = localView
        } else {
            target = state?.view ?? WallView()
        }
        if gestures.isPinching || (!viewInitialised && state != nil) {
            displayedView = target
            viewInitialised = true
        } else {
            displayedView = ViewPlacement.ease(displayedView, toward: target, dt: dt)
        }
        if displayedView != target { moving = true }

        // Picture and transition.
        var progress = 1.0
        if let cur = current {
            if fx.transition == .none {
                progress = w >= transitionStart ? 1 : 0
            } else {
                progress = Transition.progress(wallTimeMs: w, startMs: transitionStart)
            }
            if progress >= 1, previous != nil {
                previous = nil
                oldLayer.contents = nil
            }
            if progress < 1 { moving = true }
            if fx.drift { moving = true }

            // Animated GIF: the frame comes from wall time alone.
            // The GIF clock never pauses (transitions included) and a GIF that loads late joins
            // the shared timeline: frames are decoded ahead and swapped in when their time comes.
            if let gif = cur.gif {
                moving = true
                let result = gif.service(wallTimeMs: w, at: cur.at) { [weak self] in self?.gifFrameLanded() }
                gifExpected = result.expected
                if result.expected != cur.gifIndex, let image = result.image {
                    gifSkipped += GIFPrefetch.skipped(from: cur.gifIndex, to: result.expected, frameCount: gif.timeline.frameCount)
                    newLayer.contents = image
                    current?.gifIndex = result.expected
                    current?.frame = image
                }
            } else {
                gifExpected = -1
            }

            newContainer.frame = bounds
            if place(newLayer, picture: cur, bounds: b, view: displayedView, wallTimeMs: w, motionOn: fx.drift, map: map) {
                newContainer.isHidden = progress <= 0
                switch fx.transition {
                case .fade where progress < 1:
                    newContainer.mask = nil
                    newContainer.opacity = Float(progress)
                case .wipe where progress < 1:
                    newContainer.opacity = 1
                    applyWipe(bounds: b, progress: progress, map: map)
                default:
                    newContainer.mask = nil
                    newContainer.opacity = 1
                }
            } else {
                newContainer.isHidden = true
            }
            // The outgoing picture keeps following its own path; the sway is shared.
            if progress < 1, let prev = previous,
               place(oldLayer, picture: prev, bounds: b, view: displayedView, wallTimeMs: w, motionOn: fx.drift, map: map) {
                oldLayer.isHidden = false
            } else {
                oldLayer.isHidden = true
            }
        } else {
            newContainer.isHidden = true
            oldLayer.isHidden = true
        }

        // Idle animation: when there is no picture, or as the "previous picture" under a first one.
        let idleVisible = current == nil || (previous == nil && progress < 1)
        if idleVisible {
            idleView.placement = placement
            idleView.step(wallTimeMs: w)
            moving = true
        }
        idleView.isHidden = !idleVisible

        // Ball.
        let ball = now < localBallUntil ? localBall : (fx.ball ? state?.ball : nil)
        if let ball = ball {
            let p = BallMath.position(ball, wallTimeMs: w)
            let r = map.length(BallMath.radius)
            let frame = CGRect(x: map.x(p.x) - r, y: map.y(p.y) - r, width: 2 * r, height: 2 * r)
            if frame.isDrawable {
                ballLayer.frame = frame
                ballLayer.isHidden = false
            } else {
                ballLayer.isHidden = true
            }
            if BallMath.speed(ball, wallTimeMs: w) > 0.5 || now < localBallUntil { moving = true }
        } else {
            ballLayer.isHidden = true
        }

        // Clock.
        if fx.clock, let clock = state?.clock {
            clockLayer.show(ClockMath.face(clock, wallTimeMs: w, tzOffsetMin: state?.tzOffsetMin ?? 0), map: map)
            moving = true
        } else {
            clockLayer.isHidden = true
        }

        // Overlay.
        overlayView.update(kind: fx.overlay, bounds: b, T: t, map: map)
        if fx.overlay != .none { moving = true }

        // Ripples.
        ripples.prune(wallTimeMs: w)
        if ripples.isEmpty {
            if !rippleView.isHidden { rippleView.rings = [] }
        } else {
            moving = true
            var rings: [RippleView.Ring] = []
            for ripple in ripples.items {
                let centre = CGPoint(x: map.x(ripple.x), y: map.y(ripple.y))
                for ring in ripple.rings(wallTimeMs: w) {
                    rings.append(RippleView.Ring(centre: centre, radius: map.length(ring.radius),
                                                 alpha: CGFloat(ring.alpha), width: map.length(Ripple.strokeWidth)))
                }
            }
            rippleView.rings = rings
        }

        CATransaction.commit()

        if showsHUD, now - hudUpdated > 0.2 {
            hudUpdated = now
            updateHUD()
        }

        if (current != nil) != showsPicture {
            showsPicture = current != nil
            onPictureVisibilityChanged?()
        }
        setLink(running: moving && appActive)
    }

    /// A decoded GIF frame arrived: let the next decode start, and show it if it is due.
    private func gifFrameLanded() {
        guard link == nil || current?.gif != nil else { return }
        refresh()
    }

    private func updateHUD() {
        var lines: [String] = []
        if streaming {
            let stats = streamDecoder.stats()
            lines.append(String(format: "STREAM %.0f fps  dropped %d", streamView.measuredFps, stats.dropped))
            if let info = streamView.info {
                let native = max(hello?.widthPx ?? 0, hello?.heightPx ?? 0)
                let level = StreamQuality.label(width: info.width, height: info.height, fps: info.fps, nativeLonger: native)
                lines.append(String(format: "%@  %dx%d@%.0f  %@", level, info.width, info.height, info.fps, StreamDecoder.name))
                lines.append("queue \(stats.queued)+\(stats.pending)  errors \(stats.errors)")
                if stats.skewMs != 0 || stats.restarts > 0 {
                    lines.append(String(format: "clock shift %.0f ms  decoder rebuilt %d", stats.skewMs, stats.restarts))
                }
            }
        } else {
            if streamClient.isStarted {
                let stats = streamDecoder.stats()
                lines.append(streamClient.isConnected
                    ? "LOCAL (stream up, no frame yet: dec \(stats.decoded) err \(stats.errors) q \(stats.queued)+\(stats.pending) fly \(stats.inFlight) rst \(stats.restarts))"
                    : "LOCAL (stream not connected)")
            } else {
                lines.append("LOCAL")
            }
        }
        if let info = clockInfo?() {
            let rtt = info.rtt.map { String(format: "%.0f ms", $0) } ?? "–"
            lines.append(String(format: "clock %+.0f ms  rtt %@", info.offset, rtt))
        } else {
            lines.append("OFFLINE")
        }
        if let cur = current, let gif = cur.gif {
            let state = gifExpected == cur.gifIndex ? "ok" : "LATE"
            lines.append("gif wanted \(gifExpected) shown \(cur.gifIndex)/\(gif.timeline.frameCount)  \(state)")
            lines.append(String(format: "skipped %d  decode %.0f ms/frame  scale %.2f", gifSkipped, gif.decodeMs, gif.decodeScale))
        } else {
            lines.append(current == nil ? "no picture" : "still picture")
        }
        hudLabel.text = lines.joined(separator: "\n")
        let size = hudLabel.sizeThatFits(CGSize(width: bounds.width - 16, height: bounds.height))
        hudLabel.frame = CGRect(x: 8, y: 8 + safeAreaInsets.top, width: min(size.width + 8, bounds.width - 16), height: size.height + 4)
    }

    /// Positions the gradient mask so the new picture has alpha `clamp((xe - x) / F + 1, 0, 1)`.
    private func applyWipe(bounds b: MMRect, progress: Double, map: WorldMapper) {
        let edge = Transition.wipeEdge(bounds: b, progress: progress)
        let xe = map.x(edge.xe)
        let f = max(map.length(edge.f), 0.5)
        let width = bounds.width
        if !xe.isFinite || !f.isFinite || xe >= width {
            newContainer.mask = nil                 // the edge has passed this device
        } else if xe + f <= 0 {
            newContainer.mask = nil
            newContainer.isHidden = true            // the edge has not reached it yet
        } else {
            // Opaque for `solid` points left of the edge, then the ramp; everything further right is clear.
            let solid = width + 1
            wipeMask.frame = CGRect(x: xe - solid, y: 0, width: solid + f, height: bounds.height)
            wipeMask.locations = [0, NSNumber(value: Double(solid / (solid + f))), 1]
            if newContainer.mask !== wipeMask { newContainer.mask = wipeMask }
        }
    }

    // MARK: Touches -> gestures

    private func id(for touch: UITouch) -> Int {
        let key = ObjectIdentifier(touch)
        if let existing = touchIds[key] { return existing }
        nextTouchId += 1
        touchIds[key] = nextTouchId
        return nextTouchId
    }

    private func ballPosition() -> (x: Double, y: Double)? {
        guard effects.ball, let ball = CACurrentMediaTime() < localBallUntil ? localBall : state?.ball else { return nil }
        let p = BallMath.position(ball, wallTimeMs: wallTime())
        return p.x.isFinite && p.y.isFinite ? p : nil
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let (map, _) = mapper() else { return }
        for touch in touches {
            let p = touch.location(in: self)
            handle(gestures.began(id: id(for: touch), x: map.worldX(p.x), y: map.worldY(p.y), t: touch.timestamp, ball: ballPosition()))
        }
        scheduleLongPress()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let (map, _) = mapper() else { return }
        for touch in touches {
            let p = touch.location(in: self)
            handle(gestures.moved(id: id(for: touch), x: map.worldX(p.x), y: map.worldY(p.y), t: touch.timestamp))
        }
        scheduleLongPress()
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        let map = mapper()?.map
        for touch in touches {
            let p = touch.location(in: self)
            handle(gestures.ended(id: id(for: touch), x: map?.worldX(p.x) ?? .nan, y: map?.worldY(p.y) ?? .nan, t: touch.timestamp))
            touchIds[ObjectIdentifier(touch)] = nil
        }
        scheduleLongPress()
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        handle(gestures.cancelled(t: ProcessInfo.processInfo.systemUptime))
        touchIds.removeAll()
        scheduleLongPress()
    }

    private func scheduleLongPress() {
        longPressTimer?.invalidate()
        longPressTimer = nil
        guard let deadline = gestures.longPressDeadline else { return }
        let delay = max(0.01, deadline - ProcessInfo.processInfo.systemUptime)
        longPressTimer = Timer.scheduledTimer(withTimeInterval: delay, repeats: false) { [weak self] _ in
            guard let self = self else { return }
            self.longPressTimer = nil
            self.handle(self.gestures.tick(t: ProcessInfo.processInfo.systemUptime + 0.001))
            self.scheduleLongPress()
        }
    }

    private func handle(_ actions: [PhotoGestures.Action]) {
        guard !actions.isEmpty else { return }
        let now = CACurrentMediaTime()
        let w = wallTime()
        for action in actions {
            switch action {
            case .longPress:
                onLongPress?()
            case .tap(let x, let y):
                onSend?(.ripple(x: x, y: y))
            case .doubleTap:
                localView = WallView()
                localViewUntil = now + 0.6
                onSend?(.setView(localView))
            case .pinch(let fromX, let fromY, let toX, let toY, let scale):
                guard let cur = current, let (_, placement) = mapper() else { break }
                let base = now < localViewUntil ? localView : displayedView
                // Anchor maths on the displayed placement: this picture's pose, the sway and the cover factor.
                let motion = Motion.state(rev: cur.rev, at: cur.at, wallTimeMs: w, enabled: effects.drift)
                localView = Motion.pinch(view: base, motion: motion,
                                         bounds: placement.bounds, imageWidth: cur.width, imageHeight: cur.height,
                                         fromX: fromX, fromY: fromY, toX: toX, toY: toY, scale: scale)
                localViewUntil = now + 0.6
                if viewThrottle.shouldFire(now: now) {
                    onSend?(.setView(localView))
                }
            case .pinchEnd:
                guard current != nil else { break }
                localViewUntil = now + 0.6
                onSend?(.setView(localView))
            case .swipe(let dir):
                onSend?(.nav(dir: dir))
            case .ballMove(let x, let y):
                localBall = WallBall(x: x, y: y, vx: 0, vy: 0, at: w)
                localBallUntil = now + 0.5
                onSend?(.ballMove(x: x, y: y))
            case .ballThrow(let x, let y, var vx, var vy):
                let speed = hypot(vx, vy)
                if speed > BallMath.maxSpeed {
                    vx *= BallMath.maxSpeed / speed
                    vy *= BallMath.maxSpeed / speed
                }
                localBall = WallBall(x: x, y: y, vx: vx, vy: vy, at: w)
                localBallUntil = now + 0.4
                onSend?(.ballThrow(x: x, y: y, vx: vx, vy: vy))
            }
        }
        refresh()
    }

    #if DEBUG
    /// Test hook: feeds a synthetic touch sequence through the real gesture path.
    func debugGesture(_ name: String) {
        guard let (map, _) = mapper() else { return }
        let cx = map.worldX(bounds.midX), cy = map.worldY(bounds.midY)
        var g = PhotoGestures()
        var out: [PhotoGestures.Action] = []
        switch name {
        case "tap":
            out += g.began(id: 1, x: cx, y: cy, t: 0, ball: nil)
            out += g.ended(id: 1, x: cx, y: cy, t: 0.1)
        case "doubletap":
            out += g.began(id: 1, x: cx, y: cy, t: 0, ball: nil)
            out += g.ended(id: 1, x: cx, y: cy, t: 0.1)
            out += g.began(id: 2, x: cx, y: cy, t: 0.2, ball: nil)
            out += g.ended(id: 2, x: cx, y: cy, t: 0.3)
        case "swipe":
            out += g.began(id: 1, x: cx + 15, y: cy, t: 0, ball: nil)
            out += g.moved(id: 1, x: cx - 10, y: cy + 1, t: 0.2)
            out += g.ended(id: 1, x: cx - 10, y: cy + 1, t: 0.25)
        case "pinch":
            out += g.began(id: 1, x: cx - 8, y: cy, t: 0, ball: nil)
            out += g.began(id: 2, x: cx + 8, y: cy, t: 0, ball: nil)
            out += g.moved(id: 2, x: cx + 24, y: cy, t: 0.1)
            out += g.ended(id: 2, x: cx + 24, y: cy, t: 0.2)
            out += g.ended(id: 1, x: cx - 8, y: cy, t: 0.2)
        case "ball":
            guard let ball = ballPosition() else { return }
            out += g.began(id: 1, x: ball.x + 2, y: ball.y, t: 0, ball: ball)
            out += g.moved(id: 1, x: ball.x + 12, y: ball.y - 2, t: 0.1)
            out += g.ended(id: 1, x: ball.x + 22, y: ball.y - 4, t: 0.15)
        case "longpress":
            out += g.began(id: 1, x: cx, y: cy, t: 0, ball: nil)
            out += g.tick(t: 0.9)
        default:
            return
        }
        handle(out)
    }
    #endif
}
