import Foundation
import CoreMedia
import CoreVideo
import VideoToolbox

/// Decodes the host's H.264 stream with VideoToolbox off the main thread.
///
/// Compressed packets wait in a queue and are decoded just before they are due, so only a few
/// decoded frames (decoder surfaces) are ever outstanding: holding many of them starves the
/// hardware decoder. Socket reading, decoding and display each have their own thread and meet
/// only at a short lock, so a slow or stuck decoder cannot stop the socket being read or the UI.
///
/// `submit`, `pump`, `reset`, `takeFrame`, `clearFrames` and `stats` are safe from any thread.
final class StreamDecoder {
    struct Frame {
        let ptsMs: Int64
        let keyframe: Bool
        let buffer: CVPixelBuffer
    }

    struct Stats: Equatable {
        var decoded = 0
        var dropped = 0
        var errors = 0
        /// Decoded frames waiting to be shown.
        var queued = 0
        /// Compressed packets waiting to be decoded.
        var pending = 0
        /// Frames handed to VideoToolbox that have not come back.
        var inFlight = 0
        /// Times the decoder was rebuilt because frames stopped coming back.
        var restarts = 0
        /// The newest waiting packet's presentation time minus wall time (ms), as last seen; nil when none was waiting.
        var aheadMs: Double?
        /// See `StreamSkew`: not 0 while frames are timed by arrival because the clock looks wrong.
        var skewMs = 0.0
        /// The decode thread has been inside one call for more than 2 s.
        var stuck = false
    }

    static let name = "VideoToolbox"
    /// Decoded frames allowed to exist at once (waiting plus in the decoder).
    static let maxOutstanding = 6
    /// Packets are decoded once they are within this many ms of being due.
    static let leadMs = 120.0
    /// About 3 s at 60 fps; beyond this the stream is cut back to the next keyframe.
    static let maxPending = 180
    /// Frames are in the decoder and none has come back for this long (s): the decoder is rebuilt.
    static let stallS = 1.5

    private let lock = NSLock()
    private let decodeQueue = DispatchQueue(label: "p4u1.dd.photowall.decode", qos: .userInitiated)

    // Guarded by `lock`.
    private var pending: [StreamPacket] = []
    private var frames: [Frame] = []
    private var counters = Stats()
    private var epoch = 0
    private var inFlight = 0
    private var dropUntilKeyframe = false
    private var chainBroken = false
    private var resetRequested = true
    private var pumpScheduled = false
    private var pumpStarted = 0.0
    private var stallLogged = false
    private var loggedFirstFrame = false
    private var skew = StreamSkew()
    private var lastAheadMs: Double?
    /// When a frame last went into or came out of VideoToolbox (system uptime).
    private var lastProgress = 0.0
    private var restarts = 0

    // Decode-queue only.
    private var session: VTDecompressionSession?
    private var format: CMVideoFormatDescription?
    private var parameterSets: (sps: Data, pps: Data)?
    private var needsKeyframe = true
    private var lastErrorLog = 0.0

    deinit {
        if let s = session { VTDecompressionSessionInvalidate(s) }
    }

    // MARK: Any thread

    /// A (re)connect or the end of the stream: forget everything and wait for the first keyframe.
    func reset() {
        lock.lock()
        epoch += 1
        pending.removeAll()
        frames.removeAll()
        inFlight = 0
        dropUntilKeyframe = false
        chainBroken = false
        resetRequested = true
        loggedFirstFrame = false
        skew.reset()
        lastAheadMs = nil
        lock.unlock()
    }

    /// Queues one access unit for decoding. Never blocks.
    func submit(_ packet: StreamPacket) {
        lock.lock()
        defer { lock.unlock() }
        if dropUntilKeyframe {
            guard packet.keyframe else {
                counters.dropped += 1
                return
            }
            dropUntilKeyframe = false
        }
        pending.append(packet)
        if pending.count > StreamDecoder.maxPending {
            // The decoder is not keeping up (or is stuck): cut back to the next keyframe.
            counters.dropped += pending.count
            pending.removeAll()
            dropUntilKeyframe = true
            chainBroken = true
        }
    }

    /// Call regularly (every display frame) with wall time: decodes whatever is about to be due.
    func pump(wallMs: Double) {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        if let newest = pending.last {
            let ahead = Double(newest.ptsMs) - wallMs
            lastAheadMs = ahead
            if skew.update(aheadMs: ahead, now: now) {
                NSLog("PW: stream packets are %.0f ms ahead of the wall clock; shifting frame times by %.0f ms", ahead, skew.skewMs)
            }
        } else {
            lastAheadMs = nil
        }
        if inFlight > 0, now - lastProgress > StreamDecoder.stallS {
            // VideoToolbox took frames and gave nothing back: forget them and build a new session.
            NSLog("PW: stream decoder returned nothing for %.1f s (%d in flight, %d pending); rebuilding it", now - lastProgress, inFlight, pending.count)
            restarts += 1
            epoch += 1
            counters.dropped += inFlight + pending.count
            inFlight = 0
            pending.removeAll()
            dropUntilKeyframe = true
            chainBroken = false
            resetRequested = true
        }
        if pumpScheduled {
            if now - pumpStarted > 2, !stallLogged {
                stallLogged = true
                NSLog("PW: stream decoder has not returned for %.1f s (pending %d)", now - pumpStarted, pending.count)
            }
            lock.unlock()
            return
        }
        guard !pending.isEmpty || resetRequested else {
            lock.unlock()
            return
        }
        pumpScheduled = true
        pumpStarted = now
        lock.unlock()
        decodeQueue.async { [weak self] in
            guard let self = self else { return }
            self.work(wallMs: wallMs)
            self.lock.lock()
            self.pumpScheduled = false
            self.stallLogged = false
            self.lock.unlock()
        }
    }

    /// The newest frame due at wall time `wallMs`, removing it and everything older. Frames that
    /// were skipped over count as dropped; `sawKeyframe` tells whether any of them was a keyframe.
    func takeFrame(wallMs: Double, frameMs: Double) -> (frame: Frame, sawKeyframe: Bool)? {
        lock.lock()
        defer { lock.unlock() }
        guard let index = StreamQueue.dueIndex(pts: frames.map { $0.ptsMs }, wallMs: wallMs, frameMs: frameMs) else { return nil }
        let frame = frames[index]
        let key = frames[0...index].contains { $0.keyframe }
        counters.dropped += index
        frames.removeFirst(index + 1)
        return (frame, key)
    }

    func clearFrames() {
        lock.lock()
        frames.removeAll()
        lock.unlock()
    }

    func stats() -> Stats {
        lock.lock()
        defer { lock.unlock() }
        var s = counters
        s.queued = frames.count
        s.pending = pending.count
        s.inFlight = inFlight
        s.restarts = restarts
        s.aheadMs = lastAheadMs
        s.skewMs = skew.skewMs
        s.stuck = pumpScheduled && ProcessInfo.processInfo.systemUptime - pumpStarted > 2
        return s
    }

    // MARK: Decode queue

    private func teardownSession() {
        if let s = session {
            VTDecompressionSessionInvalidate(s)
            session = nil
        }
    }

    private func work(wallMs: Double) {
        lock.lock()
        if resetRequested {
            resetRequested = false
            lock.unlock()
            teardownSession()
            format = nil
            parameterSets = nil
            needsKeyframe = true
            lock.lock()
        }
        if chainBroken {
            chainBroken = false
            needsKeyframe = true
        }
        // Behind: if a later keyframe is already due, start again from it.
        let shift = skew.skewMs
        if let key = pending.lastIndex(where: { $0.keyframe && Double($0.ptsMs) - shift <= wallMs }), key > 0 {
            counters.dropped += key
            pending.removeFirst(key)
        }
        lock.unlock()

        while true {
            lock.lock()
            let skewMs = skew.skewMs
            guard let next = pending.first, Double(next.ptsMs) - skewMs <= wallMs + StreamDecoder.leadMs,
                  frames.count + inFlight < StreamDecoder.maxOutstanding else {
                lock.unlock()
                return
            }
            pending.removeFirst()
            let myEpoch = epoch
            lock.unlock()
            decode(next, epoch: myEpoch, skewMs: skewMs)
        }
    }

    private func count(dropped: Int = 0, errors: Int = 0) {
        lock.lock()
        counters.dropped += dropped
        counters.errors += errors
        lock.unlock()
    }

    private func logError(_ what: String, _ status: OSStatus) {
        let now = ProcessInfo.processInfo.systemUptime
        guard now - lastErrorLog > 1 else { return }
        lastErrorLog = now
        NSLog("PW: stream decoder %@ failed (%d)", what, Int(status))
    }

    private func makeSession(_ format: CMVideoFormatDescription) -> VTDecompressionSession? {
        // BGRA, IOSurface-backed: can be handed straight to a CALayer.
        let attributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
        ]
        var out: VTDecompressionSession?
        let status = VTDecompressionSessionCreate(allocator: kCFAllocatorDefault, formatDescription: format,
                                                  decoderSpecification: nil, imageBufferAttributes: attributes as CFDictionary,
                                                  outputCallback: nil, decompressionSessionOut: &out)
        let dims = CMVideoFormatDescriptionGetDimensions(format)
        NSLog("PW: stream decoder session %dx%d create status %d", Int(dims.width), Int(dims.height), Int(status))
        return status == noErr ? out : nil
    }

    private func decode(_ packet: StreamPacket, epoch myEpoch: Int, skewMs: Double) {
        let nals = H264.splitNALUnits(packet.payload)
        guard !nals.isEmpty else {
            count(dropped: 1)
            return
        }
        if let sets = H264.parameterSets(nals), parameterSets == nil || sets != parameterSets! {
            guard let description = StreamDecoder.formatDescription(sps: sets.sps, pps: sets.pps) else {
                count(dropped: 1, errors: 1)
                logError("format description", -1)
                return
            }
            teardownSession()                   // new size or stream: new decompression session
            format = description
            parameterSets = sets
            needsKeyframe = true
        }
        let isKey = H264.containsIDR(nals)
        guard let format = format, !needsKeyframe || isKey else {
            count(dropped: 1)                   // nothing can be decoded before the first keyframe
            return
        }
        if session == nil {
            session = makeSession(format)
        }
        guard let session = session,
              let sample = StreamDecoder.sampleBuffer(avcc: H264.avcc(nals), format: format, ptsMs: packet.ptsMs,
                                                      keyframe: isKey, display: true) else {
            count(dropped: 1, errors: 1)
            needsKeyframe = true
            return
        }
        lock.lock()
        inFlight += 1
        lastProgress = ProcessInfo.processInfo.systemUptime
        lock.unlock()
        // The time the frame is due on this device's wall clock.
        let pts = packet.ptsMs - Int64(skewMs.rounded())
        var info = VTDecodeInfoFlags()
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample,
                                                       flags: [._EnableAsynchronousDecompression],
                                                       infoFlagsOut: &info) { [weak self] status, _, image, _, _ in
            self?.decoded(status: status, image: image, ptsMs: pts, keyframe: isKey, epoch: myEpoch)
        }
        if status != noErr {
            // The session is gone (e.g. the app was in the background): start over at a keyframe.
            lock.lock()
            if myEpoch == epoch { inFlight = max(0, inFlight - 1) }
            counters.dropped += 1
            counters.errors += 1
            lock.unlock()
            logError("decode", status)
            teardownSession()
            needsKeyframe = true
            return
        }
        needsKeyframe = false
    }

    /// VideoToolbox's callback thread.
    private func decoded(status: OSStatus, image: CVImageBuffer?, ptsMs: Int64, keyframe: Bool, epoch frameEpoch: Int) {
        lock.lock()
        defer { lock.unlock() }
        guard frameEpoch == epoch else { return }
        inFlight = max(0, inFlight - 1)
        lastProgress = ProcessInfo.processInfo.systemUptime
        guard status == noErr, let image = image else {
            counters.errors += 1
            counters.dropped += 1
            return
        }
        if !loggedFirstFrame {
            loggedFirstFrame = true
            NSLog("PW: stream decoder produced a frame %dx%d (keyframe %d)", CVPixelBufferGetWidth(image), CVPixelBufferGetHeight(image), keyframe ? 1 : 0)
        }
        counters.decoded += 1
        // No B-frames: decode order is display order. Keep it sorted anyway.
        if let last = frames.last, last.ptsMs > ptsMs {
            let i = frames.firstIndex { $0.ptsMs > ptsMs } ?? frames.count
            frames.insert(Frame(ptsMs: ptsMs, keyframe: keyframe, buffer: image), at: i)
        } else {
            frames.append(Frame(ptsMs: ptsMs, keyframe: keyframe, buffer: image))
        }
    }

    // MARK: Sample buffers

    static func formatDescription(sps: Data, pps: Data) -> CMVideoFormatDescription? {
        var description: CMFormatDescription?
        let status: OSStatus = sps.withUnsafeBytes { (spsRaw: UnsafeRawBufferPointer) -> OSStatus in
            pps.withUnsafeBytes { (ppsRaw: UnsafeRawBufferPointer) -> OSStatus in
                guard let s = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                      let p = ppsRaw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                let pointers: [UnsafePointer<UInt8>] = [s, p]
                let sizes: [Int] = [sps.count, pps.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: kCFAllocatorDefault, parameterSetCount: 2,
                                                                           parameterSetPointers: pointers, parameterSetSizes: sizes,
                                                                           nalUnitHeaderLength: 4, formatDescriptionOut: &description)
            }
        }
        return status == noErr ? description : nil
    }

    /// One AVCC access unit as a ready sample buffer with presentation time `ptsMs` (wall time).
    static func sampleBuffer(avcc: Data, format: CMVideoFormatDescription, ptsMs: Int64, keyframe: Bool, display: Bool) -> CMSampleBuffer? {
        guard !avcc.isEmpty else { return nil }
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count,
                                                 blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0,
                                                 dataLength: avcc.count, flags: kCMBlockBufferAssureMemoryNowFlag,
                                                 blockBufferOut: &block) == kCMBlockBufferNoErr, let buffer = block else { return nil }
        let copied: OSStatus = avcc.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(with: base, blockBuffer: buffer, offsetIntoDestination: 0, dataLength: avcc.count)
        }
        guard copied == kCMBlockBufferNoErr else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMTime(value: ptsMs, timescale: 1000),
                                        decodeTimeStamp: .invalid)
        var size = avcc.count
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: buffer, formatDescription: format,
                                        sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
                                        sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample) == noErr,
              let result = sample else { return nil }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(result, createIfNecessary: true), CFArrayGetCount(attachments) > 0 {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            if !keyframe {
                CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                                     Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
            }
            if !display {
                CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_DoNotDisplay).toOpaque(),
                                     Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
            }
        }
        return result
    }
}
