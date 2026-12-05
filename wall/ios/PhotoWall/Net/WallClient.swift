import Foundation
import Network

protocol WallClientDelegate: AnyObject {
    func wallClient(_ client: WallClient, didUpdate state: WallState)
    func wallClient(_ client: WallClient, didReceiveError message: String)
    func wallClient(_ client: WallClient, didReceiveRippleAt x: Double, y: Double, at: Double)
    func wallClient(_ client: WallClient, didReceiveChime event: ChimeEvent)
    func wallClientDidChangeConnection(_ client: WallClient)
}

/// The frame side of the control channel: discovery, connect, hello, ping, timeout and
/// reconnect-forever. Everything runs on the main queue.
final class WallClient {
    weak var delegate: WallClientDelegate?

    /// Last known state; restored from disk at launch (always as photo mode).
    private(set) var state: WallState?
    /// Address of the host we are connected to, nil while disconnected.
    private(set) var connectedHost: String?
    private(set) var statusText = "Starting"

    var isConnected: Bool { return active != nil }

    /// Wall time W in ms: the local wall clock corrected towards the host's.
    var wallTimeMs: Double {
        return clock.wallTime(localWallMs: Date().timeIntervalSince1970 * 1000)
    }

    /// Clock sync figures for the debug HUD.
    var clockOffsetMs: Double { return clock.offset }
    var clockRttMs: Double? { return clock.rtt }

    /// What the last `hello` said (the drawing surface), if known yet.
    var currentHello: HelloInfo? { return hello }

    private static let attemptTimeout: TimeInterval = 5
    private static let maxCandidates = 8

    private struct Candidate {
        let host: String
        let port: Int
        let connection: NWConnection
    }

    private let discovery = HostDiscovery()
    private var candidates: [Candidate] = []
    private var active: NWConnection?
    private var framer = LineFramer(maxLineLength: WallProtocol.maxLineLength)
    private var backoff = ReconnectBackoff()
    private var liveness = Liveness(now: 0)
    private var clock = ClockSync()
    private var quickPingTimer: Timer?
    private var quickPingsLeft = 0
    private var attemptTimer: Timer?
    private var retryTimer: Timer?
    private var tickTimer: Timer?
    private var hello: HelloInfo?
    private var sentHello: HelloInfo?
    private var running = false

    init() {
        if let line = Settings.lastStateLine, case .state(var restored)? = WallProtocol.decode(line: line) {
            restored.mode = .photo
            // Only a state heard from the host may turn the camera on.
            restored.cameras = false
            state = restored
        }
        discovery.onResolved = { [weak self] host, port in
            self?.addCandidate(host: host, port: port)
        }
    }

    deinit {
        attemptTimer?.invalidate()
        retryTimer?.invalidate()
        tickTimer?.invalidate()
        quickPingTimer?.invalidate()
        discovery.stop()
        active?.cancel()
        candidates.forEach { $0.connection.cancel() }
    }

    // MARK: Public

    func start() {
        guard !running else { return }
        running = true
        beginAttempt()
    }

    /// If we are waiting between attempts, try again right now (e.g. app became active).
    func retryNow() {
        guard running, active == nil, retryTimer != nil else { return }
        backoff.reset()
        beginAttempt()
    }

    func setManualHost(_ host: String?) {
        Settings.manualHost = host
        guard running, active == nil else { return }
        backoff.reset()
        beginAttempt()
    }

    /// Records what `hello` should say and (re)sends it if it changed while connected.
    func updateHello(_ info: HelloInfo) {
        hello = info
        sendHelloIfNeeded()
    }

    func send(_ message: FrameMessage) {
        guard let connection = active else { return }
        let data = WallProtocol.encode(message)
        guard !data.isEmpty else { return }
        connection.send(content: data, completion: .contentProcessed { [weak self, weak connection] error in
            guard error != nil, let self = self, let connection = connection, connection === self.active else { return }
            self.connectionLost()
        })
    }

    // MARK: Attempts

    private func now() -> TimeInterval {
        return ProcessInfo.processInfo.systemUptime
    }

    private func beginAttempt() {
        retryTimer?.invalidate()
        retryTimer = nil
        attemptTimer?.invalidate()
        dropCandidates()
        setStatus("Searching for host")

        var browse = true
        #if DEBUG
        // Test hook: `-debugNoDiscovery YES` keeps a simulator run away from real hosts on the LAN.
        if UserDefaults.standard.bool(forKey: "debugNoDiscovery") { browse = false }
        #endif
        if browse {
            discovery.start()
        }
        if let manual = Settings.manualHost {
            addCandidate(host: manual, port: WallProtocol.controlPort)
        }
        attemptTimer = Timer.scheduledTimer(withTimeInterval: WallClient.attemptTimeout, repeats: false) { [weak self] _ in
            self?.attemptFailed()
        }
    }

    private func attemptFailed() {
        attemptTimer?.invalidate()
        attemptTimer = nil
        discovery.stop()
        dropCandidates()
        scheduleRetry()
    }

    private func scheduleRetry() {
        guard running else { return }
        let delay = backoff.next()
        setStatus("No host, retrying in \(Int(delay)) s")
        retryTimer?.invalidate()
        retryTimer = Timer.scheduledTimer(withTimeInterval: delay, repeats: false) { [weak self] _ in
            self?.retryTimer = nil
            self?.beginAttempt()
        }
    }

    private func dropCandidates() {
        for c in candidates {
            c.connection.stateUpdateHandler = nil
            c.connection.cancel()
        }
        candidates.removeAll()
    }

    private func addCandidate(host: String, port: Int) {
        guard running, active == nil, candidates.count < WallClient.maxCandidates,
              (1...65535).contains(port),
              let nwPort = NWEndpoint.Port(rawValue: UInt16(port)),
              !candidates.contains(where: { $0.host == host && $0.port == port }) else { return }
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = Int(WallClient.attemptTimeout)
        let parameters = NWParameters(tls: nil, tcp: tcp)
        let connection = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: parameters)
        candidates.append(Candidate(host: host, port: port, connection: connection))
        connection.stateUpdateHandler = { [weak self, weak connection] newState in
            guard let self = self, let connection = connection else { return }
            self.connection(connection, host: host, changedTo: newState)
        }
        connection.start(queue: .main)
    }

    private func connection(_ connection: NWConnection, host: String, changedTo newState: NWConnection.State) {
        if connection === active {
            switch newState {
            case .failed, .cancelled, .waiting:
                connectionLost()
            default:
                break
            }
            return
        }
        guard let index = candidates.firstIndex(where: { $0.connection === connection }) else { return }
        switch newState {
        case .ready:
            candidates.remove(at: index)
            promote(connection, host: host)
        case .failed, .waiting, .cancelled:
            connection.stateUpdateHandler = nil
            connection.cancel()
            candidates.remove(at: index)
        default:
            break
        }
    }

    // MARK: Connected

    private func promote(_ connection: NWConnection, host: String) {
        attemptTimer?.invalidate()
        attemptTimer = nil
        discovery.stop()
        dropCandidates()

        active = connection
        connectedHost = host
        framer.reset()
        liveness = Liveness(now: now())
        clock.beginSession()
        sentHello = nil
        setStatus("Connected to \(host)", notify: false)

        tickTimer?.invalidate()
        tickTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            self?.tick()
        }
        sendHelloIfNeeded()
        startQuickPings()
        receive(on: connection)
        delegate?.wallClientDidChangeConnection(self)
    }

    private func sendHelloIfNeeded() {
        guard active != nil, let hello = hello, hello != sentHello else { return }
        sentHello = hello
        send(.hello(hello))
    }

    private func tick() {
        guard active != nil else { return }
        let t = now()
        if liveness.isTimedOut(now: t) {
            connectionLost()
        } else if liveness.shouldPing(now: t) {
            sendPing()
        }
    }

    private func sendPing() {
        send(.ping(t: (now() * 1000).rounded()))
    }

    /// Three pings 200 ms apart right after connecting, to get a clock offset quickly.
    private func startQuickPings() {
        quickPingTimer?.invalidate()
        quickPingsLeft = 2
        sendPing()
        quickPingTimer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] timer in
            guard let self = self, self.active != nil, self.quickPingsLeft > 0 else {
                timer.invalidate()
                return
            }
            self.quickPingsLeft -= 1
            self.sendPing()
            if self.quickPingsLeft == 0 {
                timer.invalidate()
                self.quickPingTimer = nil
            }
        }
    }

    private func receive(on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self, weak connection] data, _, isComplete, error in
            guard let self = self, let connection = connection, connection === self.active else { return }
            if let data = data, !data.isEmpty {
                self.handle(data)
            }
            guard connection === self.active else { return }
            if isComplete || error != nil {
                self.connectionLost()
            } else {
                self.receive(on: connection)
            }
        }
    }

    private func handle(_ data: Data) {
        liveness.received(now: now())
        for line in framer.append(data) {
            guard let message = WallProtocol.decode(line: line) else { continue }
            backoff.reset()
            switch message {
            case .pong(let t, let host):
                clock.addPong(t: t, host: host, nowMonotonicMs: now() * 1000,
                              localWallMs: Date().timeIntervalSince1970 * 1000)
            case .error(let text):
                delegate?.wallClient(self, didReceiveError: text)
            case .ripple(let x, let y, let at):
                delegate?.wallClient(self, didReceiveRippleAt: x, y: y, at: at)
            case .chime(let event):
                delegate?.wallClient(self, didReceiveChime: event)
            case .state(let newState):
                state = newState
                Settings.lastStateLine = line
                delegate?.wallClient(self, didUpdate: newState)
            }
            if active == nil { return }
        }
    }

    private func connectionLost() {
        guard let connection = active else { return }
        active = nil
        connectedHost = nil
        sentHello = nil
        connection.stateUpdateHandler = nil
        connection.cancel()
        tickTimer?.invalidate()
        tickTimer = nil
        quickPingTimer?.invalidate()
        quickPingTimer = nil
        framer.reset()
        delegate?.wallClientDidChangeConnection(self)
        scheduleRetry()
    }

    private func setStatus(_ text: String, notify: Bool = true) {
        statusText = text
        if notify {
            delegate?.wallClientDidChangeConnection(self)
        }
    }
}
