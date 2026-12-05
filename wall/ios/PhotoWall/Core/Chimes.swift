import Foundation

/// PROTOCOL.md "Chimes (v5)": the `chimes` part of `state`.
struct WallChimes: Equatable {
    static let defaultVolume = 0.6

    var on: Bool = false
    /// 0–1, multiplies the device's own media volume.
    var volume: Double = WallChimes.defaultVolume
}

/// One note of a `chime` event: voice `voice` (0–3) of the chord at `t` ms after the event's `at`,
/// pitch `hz` (20–2000); `hour` for hour strikes (longer bell).
struct ChimeNote: Equatable {
    var voice: Int
    var hz: Double
    var t: Double
    var hour: Bool = false
}

/// PROTOCOL.md "Chimes (v5)": the host's `chime` event.
struct ChimeEvent: Equatable {
    /// Host wall time (ms) of the first note.
    var at: Double
    var volume: Double
    /// Online app frames, sorted by order; see `Chimes.voices(players:deviceId:)`.
    var players: [String]
    var notes: [ChimeNote]
}

enum Chimes {
    static let sampleRate = 44100.0
    static let voiceCount = 4
    static let minHz = 20.0
    static let maxHz = 2000.0
    /// Notes later than this (ms) are skipped.
    static let lateLimitMs = 200.0
    static let maxNotes = 256
    static let maxPlayers = 512

    /// Peak amplitude at volume 1; keeps four overlapping notes below clipping.
    static let gain = 0.5
    static let attackSeconds = 0.010
    static let fadeSeconds = 0.050
    /// Decay time constant D in seconds.
    static func decaySeconds(hour: Bool) -> Double {
        return hour ? 1.6 : 0.8
    }

    static func isValidVoice(_ voice: Int) -> Bool {
        return voice >= 0 && voice < voiceCount
    }

    static func isValidHz(_ hz: Double) -> Bool {
        return hz.isFinite && hz >= minHz && hz <= maxHz
    }

    /// Length of a note's sound in seconds: 3 s, 5 s for hour notes.
    static func duration(hour: Bool) -> Double {
        return hour ? 5.0 : 3.0
    }

    static func sampleCount(hour: Bool) -> Int {
        return Int((duration(hour: hour) * sampleRate).rounded())
    }

    /// Whether `deviceId` plays voice `voice` given the event's `players`: with n ≤ 4 players,
    /// voice v goes to players[v mod n]; with n > 4, player i plays voice i mod 4.
    static func plays(voice: Int, players: [String], deviceId: String) -> Bool {
        guard isValidVoice(voice), !players.isEmpty,
              let index = players.firstIndex(of: deviceId) else { return false }
        let n = players.count
        return n <= voiceCount ? voice % n == index : index % voiceCount == voice
    }

    /// The voices (0–3) this device plays; empty when it is not a player.
    static func voices(players: [String], deviceId: String) -> [Int] {
        return (0..<voiceCount).filter { plays(voice: $0, players: players, deviceId: deviceId) }
    }

    struct ScheduledNote: Equatable {
        var voice: Int
        var hz: Double
        var hour: Bool
        /// Local wall clock (ms since the Unix epoch) at which the note sounds.
        var localMs: Double
    }

    /// This device's notes in local wall time (`at + t - clockOffset`), skipping notes more than
    /// 200 ms late at `nowLocalMs`. Sorted by time (stable for notes at the same time).
    static func schedule(_ event: ChimeEvent, deviceId: String, clockOffsetMs: Double,
                         nowLocalMs: Double) -> [ScheduledNote] {
        let voices = Set(self.voices(players: event.players, deviceId: deviceId))
        guard !voices.isEmpty else { return [] }
        return event.notes
            .filter { voices.contains($0.voice) && isValidHz($0.hz) }
            .map { ScheduledNote(voice: $0.voice, hz: $0.hz, hour: $0.hour, localMs: event.at + $0.t - clockOffsetMs) }
            .filter { $0.localMs.isFinite && !isTooLate(targetMs: $0.localMs, nowMs: nowLocalMs) }
            .enumerated()
            .sorted { $0.element.localMs != $1.element.localMs ? $0.element.localMs < $1.element.localMs : $0.offset < $1.offset }
            .map { $0.element }
    }

    static func isTooLate(targetMs: Double, nowMs: Double) -> Bool {
        return nowMs - targetMs > lateLimitMs
    }

    /// Seconds from now until a note at local wall time `localMs` must be handed to the output so
    /// that it leaves the speaker then: the time left minus the output latency and the IO buffer
    /// duration. Never negative; invalid latencies count as 0.
    static func startDelaySeconds(localMs: Double, nowMs: Double, outputLatency: Double,
                                  ioBufferDuration: Double) -> Double {
        func latency(_ x: Double) -> Double { return x.isFinite && x > 0 ? x : 0 }
        let delay = (localMs - nowMs) / 1000 - latency(outputLatency) - latency(ioBufferDuration)
        return delay.isFinite ? max(0, delay) : 0
    }

    /// The sound for frequency `hz`: a plain sine, mono, 44 100 Hz, 3 s (5 s for hour notes):
    /// `0.5 · volume · A(t) · e^(−t/D) · sin(2π·f·t)`, A a 10 ms linear attack and a 50 ms linear
    /// fade to 0 at the end, D 0.8 s (1.6 s for hour notes).
    static func synthesize(hz: Double, hour: Bool, volume: Double) -> [Float] {
        guard isValidHz(hz) else { return [] }
        let v = volume.isFinite ? min(max(volume, 0), 1) : 0
        let n = sampleCount(hour: hour)
        let d = decaySeconds(hour: hour)
        let w = 2 * Double.pi * hz
        let end = Double(n - 1) / sampleRate
        var out = [Float](repeating: 0, count: n)
        for i in 0..<n {
            let t = Double(i) / sampleRate
            let a = min(1, t / attackSeconds, (end - t) / fadeSeconds)
            out[i] = Float(gain * v * a * exp(-t / d) * sin(w * t))
        }
        return out
    }
}
