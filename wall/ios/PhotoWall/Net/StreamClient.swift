import Foundation
import Network

/// The stream channel: connect, `streamHello`, then `streamInfo` and video packets.
/// All socket work, parsing and the packet callback run on a private queue, so a busy or stalled
/// stream can never hold up the main thread. Reconnects (1, 2, 4, 8, 10 s) while started.
/// `start`, `stop`, `restart` and the two flags are main-thread API.
final class StreamClient {
    /// Main thread.
    var onInfo: ((StreamInfo) -> Void)?
    /// Main thread: the connection went away; a reconnect is already scheduled.
    var onDisconnect: (() -> Void)?
    /// Stream queue: a new connection is up; decoder state must start afresh.
    var onOpened: (() -> Void)?
    /// Stream queue: one access unit.
    var onPacket: ((StreamPacket) -> Void)?
    /// Stream queue: streaming stopped for good.
    var onClosed: (() -> Void)?

    private(set) var isStarted = false
    private(set) var isConnected = false

    let queue = DispatchQueue(label: "p4u1.dd.photowall.stream", qos: .userInitiated)

    // Main-thread copy of the target, to ignore repeated identical `start` calls.
    private var wanted: (host: String, port: Int, id: String)?

    // Queue-confined.
    private var target: (host: String, port: Int, id: String)?
    private var connection: NWConnection?
    private var parser = StreamParser()
    private var backoff = ReconnectBackoff()
    private var generation = 0
    private var gotInfo = false

    /// Starts (or, if the target changed, restarts) streaming from `host:port`.
    func start(host: String, port: Int, deviceId: String) {
        if let w = wanted, w.host == host, w.port == port, w.id == deviceId { return }
        wanted = (host, port, deviceId)
        isStarted = true
        NSLog("PW: stream start %@:%d", host, port)
        queue.async { [weak self] in
            guard let self = self else { return }
            self.target = (host, port, deviceId)
            self.backoff.reset()
            self.connect()
        }
    }

    func stop() {
        guard isStarted else { return }
        isStarted = false
        isConnected = false
        wanted = nil
        NSLog("PW: stream stop")
        queue.async { [weak self] in
            guard let self = self else { return }
            self.target = nil
            self.generation += 1
            self.drop()
            self.onClosed?()
        }
    }

    /// Drop the current connection and open a fresh one (e.g. after the surface size changed).
    func restart() {
        guard isStarted else { return }
        queue.async { [weak self] in
            guard let self = self, self.target != nil else { return }
            self.backoff.reset()
            self.connect()
        }
    }

    /// The once-per-second `streamStats` line (the only thing sent after `streamHello`).
    func send(_ stats: StreamStats) {
        guard isStarted, isConnected else { return }
        let line = stats.line()
        queue.async { [weak self] in
            guard let self = self, self.gotInfo, let c = self.connection else { return }
            c.send(content: line, completion: .contentProcessed { _ in })
        }
    }

    // MARK: Stream queue

    private func drop() {
        if let c = connection {
            c.stateUpdateHandler = nil
            c.cancel()
            connection = nil
        }
        parser.reset()
        gotInfo = false
    }

    private func connect() {
        generation += 1
        drop()
        guard let target = target, (1...65535).contains(target.port),
              let nwPort = NWEndpoint.Port(rawValue: UInt16(target.port)) else { return }
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 5
        let c = NWConnection(host: NWEndpoint.Host(target.host), port: nwPort, using: NWParameters(tls: nil, tcp: tcp))
        connection = c
        NSLog("PW: stream connecting to %@:%d", target.host, target.port)
        let hello = StreamParser.hello(deviceId: target.id)
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self = self, let c = c, c === self.connection else { return }
            switch state {
            case .ready:
                NSLog("PW: stream connected, sending streamHello")
                self.onOpened?()
                c.send(content: hello, completion: .contentProcessed { _ in })
                self.receive(on: c)
                DispatchQueue.main.async { [weak self] in
                    guard let self = self, self.isStarted else { return }
                    self.isConnected = true
                }
            case .failed(let error):
                self.lost("failed: \(error)")
            case .waiting(let error):
                self.lost("waiting: \(error)")
            case .cancelled:
                self.lost("cancelled")
            default:
                break
            }
        }
        c.start(queue: queue)
    }

    private func receive(on c: NWConnection) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 256 * 1024) { [weak self, weak c] data, _, isComplete, error in
            guard let self = self, let c = c, c === self.connection else { return }
            if let data = data, !data.isEmpty {
                for event in self.parser.append(data) {
                    switch event {
                    case .info(let info):
                        self.backoff.reset()
                        self.gotInfo = true
                        NSLog("PW: stream info %dx%d @ %.0f fps", info.width, info.height, info.fps)
                        DispatchQueue.main.async { [weak self] in
                            guard let self = self, self.isStarted else { return }
                            self.onInfo?(info)
                        }
                    case .packet(let packet):
                        self.onPacket?(packet)
                    case .failed:
                        self.lost("bad data from host")
                        return
                    }
                }
            }
            if isComplete || error != nil {
                self.lost(error.map { "read error: \($0)" } ?? "closed by host")
            } else {
                self.receive(on: c)
            }
        }
    }

    private func lost(_ reason: String) {
        // A stream that was running and is closed by the host (new size or quality level) is
        // reopened at once; anything else backs off 1, 2, 4, 8, 10 s.
        let delay = gotInfo ? 0.1 : backoff.next()
        NSLog("PW: stream lost (%@), reconnecting in %.1f s", reason, delay)
        drop()
        generation += 1
        let gen = generation
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.isStarted else { return }
            self.isConnected = false
            self.onDisconnect?()
        }
        guard target != nil else { return }
        queue.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self = self, gen == self.generation, self.target != nil else { return }
            self.connect()
        }
    }
}
