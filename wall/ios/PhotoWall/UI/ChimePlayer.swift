import AVFoundation

/// PROTOCOL.md "Chimes (v5)": plays this device's voices of a `chime` event at shared wall time.
/// One cached buffer per (hz, hour); each note gets its own player node so simultaneous and
/// overlapping notes mix. When every node is busy the oldest note is cut off.
/// The engine starts on the first note and stops once nothing has played for a while.
/// Main queue only.
final class ChimePlayer {
    /// How long before a note it is handed to the audio engine (scheduled there at an exact host time).
    private static let leadSeconds = 0.3
    private static let idleSeconds = 3.0
    private static let maxNodes = 32
    private static let maxBuffers = 32

    private let engine = AVAudioEngine()
    private let format = AVAudioFormat(standardFormatWithSampleRate: Chimes.sampleRate, channels: 1)
    private struct BufferKey: Hashable {
        var hz: Double
        var hour: Bool
    }

    private var buffers: [BufferKey: AVAudioPCMBuffer] = [:]
    private var nodes: [AVAudioPlayerNode] = []
    /// Playing nodes, each with the token of its current note.
    private var busy: [ObjectIdentifier: Int] = [:]
    private var nextToken = 0
    private var pending: [UUID: DispatchWorkItem] = [:]
    private var idleTimer: Timer?
    private var sessionActive = false
    private var observer: NSObjectProtocol?

    init() {
        observer = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) { [weak self] _ in
            self?.engineReset()
        }
    }

    deinit {
        if let o = observer { NotificationCenter.default.removeObserver(o) }
        idleTimer?.invalidate()
        pending.values.forEach { $0.cancel() }
        engine.stop()
    }

    /// Schedules the notes of `event` that belong to `deviceId`.
    func play(_ event: ChimeEvent, deviceId: String, clockOffsetMs: Double) {
        let nowMs = ChimePlayer.localNowMs()
        let notes = Chimes.schedule(event, deviceId: deviceId, clockOffsetMs: clockOffsetMs, nowLocalMs: nowMs)
        guard !notes.isEmpty else { return }
        idleTimer?.invalidate()
        idleTimer = nil
        let volume = Float(event.volume.isFinite ? min(max(event.volume, 0), 1) : WallChimes.defaultVolume)
        for note in notes {
            _ = buffer(hz: note.hz, hour: note.hour)
            let key = UUID()
            let item = DispatchWorkItem { [weak self] in
                self?.pending[key] = nil
                self?.fire(hz: note.hz, hour: note.hour, localMs: note.localMs, volume: volume)
            }
            pending[key] = item
            let delay = max(0, (note.localMs - nowMs) / 1000 - ChimePlayer.leadSeconds - ChimePlayer.outputLatency())
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
        }
    }

    // MARK: Private

    private static func localNowMs() -> Double {
        return Date().timeIntervalSince1970 * 1000
    }

    /// Time from handing audio to the engine until it leaves the speaker.
    private static func outputLatency() -> Double {
        let session = AVAudioSession.sharedInstance()
        return max(0, session.outputLatency) + max(0, session.ioBufferDuration)
    }

    private func fire(hz: Double, hour: Bool, localMs: Double, volume: Float) {
        defer { scheduleIdleStop() }
        let nowMs = ChimePlayer.localNowMs()
        guard !Chimes.isTooLate(targetMs: localMs, nowMs: nowMs),
              let buffer = buffer(hz: hz, hour: hour), startEngine(), let node = freeNode() else { return }
        let session = AVAudioSession.sharedInstance()
        let delay = Chimes.startDelaySeconds(localMs: localMs, nowMs: nowMs, outputLatency: session.outputLatency,
                                             ioBufferDuration: session.ioBufferDuration)
        let when = AVAudioTime(hostTime: mach_absolute_time() + AVAudioTime.hostTime(forSeconds: delay))
        let id = ObjectIdentifier(node)
        nextToken += 1
        let token = nextToken
        busy[id] = token
        node.volume = volume
        node.scheduleBuffer(buffer, at: nil, options: [], completionCallbackType: .dataPlayedBack) { [weak self] _ in
            DispatchQueue.main.async { self?.finished(id, token: token) }
        }
        node.play(at: when)
    }

    private func finished(_ id: ObjectIdentifier, token: Int) {
        guard busy[id] == token else { return }
        busy[id] = nil
        scheduleIdleStop()
    }

    private func buffer(hz: Double, hour: Bool) -> AVAudioPCMBuffer? {
        let key = BufferKey(hz: hz, hour: hour)
        if let b = buffers[key] { return b }
        guard let format = format else { return nil }
        // The host only sends a handful of distinct pitches; bound the cache anyway.
        if buffers.count >= ChimePlayer.maxBuffers { buffers.removeAll() }
        // Unit volume; the event's volume is applied by the player node.
        let samples = Chimes.synthesize(hz: hz, hour: hour, volume: 1)
        guard !samples.isEmpty,
              let b = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(samples.count)),
              let channel = b.floatChannelData?[0] else { return nil }
        samples.withUnsafeBufferPointer { channel.update(from: $0.baseAddress!, count: samples.count) }
        b.frameLength = AVAudioFrameCount(samples.count)
        buffers[key] = b
        return b
    }

    private func freeNode() -> AVAudioPlayerNode? {
        if let node = nodes.first(where: { busy[ObjectIdentifier($0)] == nil }) {
            node.stop()
            return node
        }
        guard nodes.count < ChimePlayer.maxNodes else { return oldestNode() }
        guard let format = format else { return nil }
        let node = AVAudioPlayerNode()
        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        nodes.append(node)
        return node
    }

    /// Every node is busy: stop the one whose note started first and reuse it.
    private func oldestNode() -> AVAudioPlayerNode? {
        guard let node = nodes.min(by: { (busy[ObjectIdentifier($0)] ?? 0) < (busy[ObjectIdentifier($1)] ?? 0) })
        else { return nil }
        busy[ObjectIdentifier(node)] = nil
        node.stop()
        return node
    }

    private func startEngine() -> Bool {
        if !sessionActive {
            let session = AVAudioSession.sharedInstance()
            do {
                try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
                try session.setActive(true)
                sessionActive = true
            } catch {
                return false
            }
        }
        if engine.isRunning { return true }
        if nodes.isEmpty, let format = format {
            // The engine needs a connected source before it will start.
            let node = AVAudioPlayerNode()
            engine.attach(node)
            engine.connect(node, to: engine.mainMixerNode, format: format)
            nodes.append(node)
        }
        engine.prepare()
        do {
            try engine.start()
            return true
        } catch {
            return false
        }
    }

    /// The engine stopped by itself (route or format change): drop what was playing.
    private func engineReset() {
        busy.removeAll()
        nodes.forEach { $0.stop() }
        scheduleIdleStop()
    }

    private func scheduleIdleStop() {
        idleTimer?.invalidate()
        idleTimer = nil
        guard pending.isEmpty, busy.isEmpty else { return }
        idleTimer = Timer.scheduledTimer(withTimeInterval: ChimePlayer.idleSeconds, repeats: false) { [weak self] _ in
            self?.stopIfIdle()
        }
    }

    private func stopIfIdle() {
        idleTimer = nil
        guard pending.isEmpty, busy.isEmpty else { return }
        nodes.forEach { $0.stop() }
        engine.stop()
        if sessionActive {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            sessionActive = false
        }
    }
}
