import XCTest
@testable import PhotoWall

final class ChimesTests: XCTestCase {
    private func decode(_ json: String) -> HostMessage? {
        return WallProtocol.decode(line: Data(json.utf8))
    }

    private func state(_ json: String, file: StaticString = #file, line: UInt = #line) -> WallState {
        guard case .state(let s)? = decode(json) else {
            XCTFail("not a state", file: file, line: line)
            return WallState()
        }
        return s
    }

    private func object(_ m: FrameMessage) -> [String: Any] {
        let data = WallProtocol.encode(m)
        let any = try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])
        return (any as? [String: Any]) ?? [:]
    }

    // MARK: State

    func testChimesDefaults() {
        let s = state("{\"type\":\"state\"}")
        XCTAssertFalse(s.chimes.on)
        XCTAssertEqual(s.chimes.volume, 0.6)
        let empty = state("{\"type\":\"state\",\"chimes\":{}}")
        XCTAssertEqual(empty.chimes, WallChimes(on: false, volume: 0.6))
        let bad = state("{\"type\":\"state\",\"chimes\":{\"on\":\"yes\",\"volume\":\"loud\"}}")
        XCTAssertEqual(bad.chimes, WallChimes(on: false, volume: 0.6))
    }

    func testChimesDecoded() {
        let s = state("{\"type\":\"state\",\"chimes\":{\"on\":true,\"volume\":0.25}}")
        XCTAssertTrue(s.chimes.on)
        XCTAssertEqual(s.chimes.volume, 0.25)
        XCTAssertEqual(state("{\"type\":\"state\",\"chimes\":{\"volume\":3}}").chimes.volume, 1)
        XCTAssertEqual(state("{\"type\":\"state\",\"chimes\":{\"volume\":-1}}").chimes.volume, 0)
    }

    // MARK: Event

    func testChimeEvent() {
        let json = "{\"type\":\"chime\",\"at\":1796340600000,\"volume\":0.4,\"players\":[\"a\",\"b\"]," +
            "\"notes\":[{\"voice\":0,\"hz\":415.30,\"t\":0,\"hour\":false}," +
            "{\"voice\":1,\"hz\":82.41,\"t\":0,\"hour\":false}," +
            "{\"voice\":3,\"hz\":246.94,\"t\":3000,\"hour\":true}]}"
        guard case .chime(let e)? = decode(json) else { return XCTFail("not a chime") }
        XCTAssertEqual(e.at, 1796340600000)
        XCTAssertEqual(e.volume, 0.4)
        XCTAssertEqual(e.players, ["a", "b"])
        XCTAssertEqual(e.notes, [ChimeNote(voice: 0, hz: 415.30, t: 0, hour: false),
                                 ChimeNote(voice: 1, hz: 82.41, t: 0, hour: false),
                                 ChimeNote(voice: 3, hz: 246.94, t: 3000, hour: true)])
    }

    func testChimeEventDefaultsAndBadNotes() {
        let json = "{\"type\":\"chime\",\"at\":1000,\"notes\":[" +
            "{\"voice\":4,\"hz\":300,\"t\":0}," +      // voice too high
            "{\"voice\":-1,\"hz\":300,\"t\":0}," +     // voice negative
            "{\"voice\":1.5,\"hz\":300,\"t\":0}," +    // voice not an integer
            "{\"voice\":\"1\",\"hz\":300,\"t\":0}," +  // voice not a number
            "{\"hz\":300,\"t\":0}," +                  // no voice
            "{\"voice\":0,\"hz\":19.9,\"t\":0}," +     // hz too low
            "{\"voice\":0,\"hz\":2000.1,\"t\":0}," +   // hz too high
            "{\"voice\":0,\"t\":0}," +                 // no hz
            "{\"voice\":0,\"hz\":\"300\",\"t\":0}," +  // hz not a number
            "{\"voice\":0,\"hz\":300}," +              // no t
            "{\"voice\":0,\"hz\":300,\"t\":\"0\"}," +  // t not a number
            "{\"bell\":0,\"t\":0}," +                  // old format
            "\"x\"," +
            "{\"voice\":2,\"hz\":20,\"t\":10}," +      // bounds are valid; no hour → false
            "{\"voice\":3,\"hz\":2000,\"t\":20,\"hour\":true}]}"
        guard case .chime(let e)? = decode(json) else { return XCTFail("not a chime") }
        XCTAssertEqual(e.volume, 0.6)
        XCTAssertEqual(e.players, [])
        XCTAssertEqual(e.notes, [ChimeNote(voice: 2, hz: 20, t: 10, hour: false),
                                 ChimeNote(voice: 3, hz: 2000, t: 20, hour: true)])
    }

    func testChimeEventWithoutAtOrNotesIsDropped() {
        XCTAssertNil(decode("{\"type\":\"chime\",\"notes\":[]}"))
        XCTAssertNil(decode("{\"type\":\"chime\",\"at\":1}"))
        XCTAssertNil(decode("{\"type\":\"chime\",\"at\":\"x\",\"notes\":[]}"))
    }

    // MARK: Encoding

    func testSetChimes() {
        var o = object(.setChimes(on: true, volume: 0.3))
        XCTAssertEqual(o["type"] as? String, "setChimes")
        XCTAssertEqual(o["on"] as? Bool, true)
        XCTAssertEqual(o["volume"] as? Double, 0.3)
        o = object(.setChimes(on: false))
        XCTAssertEqual(o.count, 2)
        XCTAssertEqual(o["on"] as? Bool, false)
        o = object(.setChimes(volume: 2))
        XCTAssertEqual(o.count, 2)
        XCTAssertEqual(o["volume"] as? Double, 1)
        XCTAssertEqual(object(.setChimes(volume: .nan)).count, 1)
    }

    func testChimeNow() {
        XCTAssertEqual(String(decoding: WallProtocol.encode(.chimeNow), as: UTF8.self), "{\"type\":\"chimeNow\"}\n")
    }

    // MARK: Voice assignment

    func testOnePlayerPlaysEveryVoice() {
        XCTAssertEqual(Chimes.voices(players: ["a"], deviceId: "a"), [0, 1, 2, 3])
    }

    func testTwoPlayers() {
        let p = ["a", "b"]
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "a"), [0, 2])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "b"), [1, 3])
    }

    func testThreePlayers() {
        let p = ["a", "b", "c"]
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "a"), [0, 3])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "b"), [1])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "c"), [2])
    }

    func testFourPlayers() {
        let p = ["a", "b", "c", "d"]
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "a"), [0])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "b"), [1])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "c"), [2])
        XCTAssertEqual(Chimes.voices(players: p, deviceId: "d"), [3])
    }

    func testFivePlayersDoubleVoiceZero() {
        let p = ["a", "b", "c", "d", "e"]
        XCTAssertEqual(p.map { Chimes.voices(players: p, deviceId: $0) }, [[0], [1], [2], [3], [0]])
    }

    func testSixPlayersDoubleVoicesZeroAndOne() {
        let p = ["a", "b", "c", "d", "e", "f"]
        XCTAssertEqual(p.map { Chimes.voices(players: p, deviceId: $0) }, [[0], [1], [2], [3], [0], [1]])
    }

    func testNotAPlayer() {
        XCTAssertEqual(Chimes.voices(players: ["a", "b"], deviceId: "z"), [])
        XCTAssertEqual(Chimes.voices(players: [], deviceId: "a"), [])
        XCTAssertFalse(Chimes.plays(voice: 4, players: ["a"], deviceId: "a"))
        XCTAssertFalse(Chimes.plays(voice: -1, players: ["a"], deviceId: "a"))
        let e = ChimeEvent(at: 0, volume: 1, players: ["a"], notes: [ChimeNote(voice: 0, hz: 415.30, t: 0)])
        XCTAssertEqual(Chimes.schedule(e, deviceId: "z", clockOffsetMs: 0, nowLocalMs: 0), [])
    }

    // MARK: Schedule

    private func chord(_ t: Double, _ hz: [Double], hour: Bool = false) -> [ChimeNote] {
        return hz.enumerated().map { ChimeNote(voice: $0.offset, hz: $0.element, t: t, hour: hour) }
    }

    func testScheduleUsesOffsetAndOwnVoices() {
        let notes = chord(750, [369.99, 123.47, 311.13, 246.94]) + chord(0, [415.30, 82.41, 246.94, 329.63])
        let e = ChimeEvent(at: 10_000, volume: 1, players: ["a", "b"], notes: notes)
        let s = Chimes.schedule(e, deviceId: "a", clockOffsetMs: 500, nowLocalMs: 9_000)
        XCTAssertEqual(s, [
            Chimes.ScheduledNote(voice: 0, hz: 415.30, hour: false, localMs: 9_500),
            Chimes.ScheduledNote(voice: 2, hz: 246.94, hour: false, localMs: 9_500),
            Chimes.ScheduledNote(voice: 0, hz: 369.99, hour: false, localMs: 10_250),
            Chimes.ScheduledNote(voice: 2, hz: 311.13, hour: false, localMs: 10_250),
        ])
    }

    func testScheduleKeepsHourFlagAndDoubledVoices() {
        let e = ChimeEvent(at: 0, volume: 1, players: ["a", "b", "c", "d", "e"],
                           notes: chord(3000, [329.63, 329.63, 415.30, 246.94], hour: true))
        let s = Chimes.schedule(e, deviceId: "e", clockOffsetMs: 0, nowLocalMs: 0)
        XCTAssertEqual(s, [Chimes.ScheduledNote(voice: 0, hz: 329.63, hour: true, localMs: 3000)])
    }

    func testScheduleDropsInvalidHz() {
        let e = ChimeEvent(at: 0, volume: 1, players: ["a"],
                           notes: [ChimeNote(voice: 0, hz: 5, t: 0), ChimeNote(voice: 1, hz: .nan, t: 0),
                                   ChimeNote(voice: 2, hz: 300, t: 0)])
        XCTAssertEqual(Chimes.schedule(e, deviceId: "a", clockOffsetMs: 0, nowLocalMs: 0).map { $0.voice }, [2])
    }

    func testLateNotesSkipped() {
        let notes = chord(0, [415.30, 82.41]) + chord(750, [369.99, 123.47]) + chord(1500, [329.63, 110])
        let e = ChimeEvent(at: 0, volume: 1, players: ["a"], notes: notes)
        // At 950: the first chord is 950 ms late (skipped), the second exactly 200 ms late (kept).
        let s = Chimes.schedule(e, deviceId: "a", clockOffsetMs: 0, nowLocalMs: 950)
        XCTAssertEqual(s.map { $0.hz }, [369.99, 123.47, 329.63, 110])
        XCTAssertEqual(Chimes.schedule(e, deviceId: "a", clockOffsetMs: 0, nowLocalMs: 951).map { $0.hz },
                       [329.63, 110])
        XCTAssertTrue(Chimes.isTooLate(targetMs: 0, nowMs: 200.5))
        XCTAssertFalse(Chimes.isTooLate(targetMs: 0, nowMs: 200))
        XCTAssertFalse(Chimes.isTooLate(targetMs: 1000, nowMs: 0))
    }

    // MARK: Latency compensation

    func testStartDelaySubtractsLatencies() {
        let d = Chimes.startDelaySeconds(localMs: 10_300, nowMs: 10_000, outputLatency: 0.05, ioBufferDuration: 0.01)
        XCTAssertEqual(d, 0.24, accuracy: 1e-9)
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 10_300, nowMs: 10_000, outputLatency: 0, ioBufferDuration: 0),
                       0.3, accuracy: 1e-9)
        // Bluetooth-sized latency.
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 2_000, nowMs: 1_000, outputLatency: 0.2, ioBufferDuration: 0.023),
                       0.777, accuracy: 1e-9)
    }

    func testStartDelayNeverNegative() {
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 1_000, nowMs: 1_000, outputLatency: 0.05, ioBufferDuration: 0.01), 0)
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 900, nowMs: 1_000, outputLatency: 0, ioBufferDuration: 0), 0)
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: .nan, nowMs: 1_000, outputLatency: 0, ioBufferDuration: 0), 0)
    }

    func testStartDelayIgnoresInvalidLatencies() {
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 1_500, nowMs: 1_000, outputLatency: -1, ioBufferDuration: .nan),
                       0.5, accuracy: 1e-9)
        XCTAssertEqual(Chimes.startDelaySeconds(localMs: 1_500, nowMs: 1_000, outputLatency: .infinity, ioBufferDuration: 0.1),
                       0.4, accuracy: 1e-9)
    }

    // MARK: Synthesis

    private func expected(_ hz: Double, _ i: Int, hour: Bool = false, volume: Double = 1) -> Double {
        let t = Double(i) / 44100
        let end = Double((hour ? 5 : 3) * 44100 - 1) / 44100
        let a = min(1, t / 0.010, (end - t) / 0.050)
        return 0.5 * volume * a * exp(-t / (hour ? 1.6 : 0.8)) * sin(2 * Double.pi * hz * t)
    }

    func testSynthesisLength() {
        for hz in [82.41, 246.94, 415.30] {
            XCTAssertEqual(Chimes.synthesize(hz: hz, hour: false, volume: 1).count, 132_300)
            XCTAssertEqual(Chimes.synthesize(hz: hz, hour: true, volume: 1).count, 220_500)
        }
        XCTAssertEqual(Chimes.synthesize(hz: 19, hour: false, volume: 1), [])
        XCTAssertEqual(Chimes.synthesize(hz: 2001, hour: false, volume: 1), [])
        XCTAssertEqual(Chimes.synthesize(hz: .nan, hour: false, volume: 1), [])
    }

    func testSynthesisStartsAndEndsAtZeroAndPeakWithinHalfVolume() {
        for hz in [20, 82.41, 246.94, 415.30, 2000] {
            for hour in [false, true] {
                let s = Chimes.synthesize(hz: hz, hour: hour, volume: 0.6)
                XCTAssertEqual(s[0], 0)
                XCTAssertEqual(s[s.count - 1], 0)
                let peak = s.map { abs($0) }.max() ?? 0
                XCTAssertLessThanOrEqual(peak, 0.3)
                XCTAssertGreaterThan(peak, 0.1)
                // Within the last 50 ms the sound fades out.
                let lastMs = s[(s.count - 44)...].map { abs($0) }.max() ?? 1
                XCTAssertLessThan(lastMs, 0.001)
            }
        }
    }

    func testSynthesisAttack() {
        let s = Chimes.synthesize(hz: 415.30, hour: false, volume: 1)
        // Halfway through the 10 ms ramp the envelope is 0.5; after it, 1.
        XCTAssertEqual(Double(s[220]), expected(415.30, 220), accuracy: 1e-6)
        XCTAssertEqual(Double(s[441]), expected(415.30, 441), accuracy: 1e-6)
        let early = s[0..<5].map { abs($0) }.max() ?? 0
        XCTAssertLessThan(early, 0.01)
    }

    func testSynthesisMatchesFormula() {
        let s = Chimes.synthesize(hz: 329.63, hour: false, volume: 0.5)
        for i in [100, 1_000, 10_000, 50_000, 130_000, 131_500, 132_299] {
            XCTAssertEqual(Double(s[i]), expected(329.63, i, volume: 0.5), accuracy: 1e-6)
        }
        let h = Chimes.synthesize(hz: 82.41, hour: true, volume: 0.5)
        for i in [100, 10_000, 200_000, 219_000, 220_499] {
            XCTAssertEqual(Double(h[i]), expected(82.41, i, hour: true, volume: 0.5), accuracy: 1e-6)
        }
    }

    func testSynthesisIsSingleSine() {
        // A plain sine of f Hz crosses zero 2·f times a second.
        for hz in [82.41, 246.94, 415.30, 1000] {
            let s = Chimes.synthesize(hz: hz, hour: false, volume: 1)
            let window = s[441..<44_541]  // 1 s after the attack
            var crossings = 0
            var prev = window.first!
            for x in window.dropFirst() {
                if (prev < 0 && x >= 0) || (prev >= 0 && x < 0) { crossings += 1 }
                prev = x
            }
            XCTAssertEqual(Double(crossings), 2 * hz, accuracy: 2, "hz \(hz)")
        }
    }

    func testSynthesisScalesWithVolume() {
        let a = Chimes.synthesize(hz: 246.94, hour: false, volume: 1)
        let b = Chimes.synthesize(hz: 246.94, hour: false, volume: 0.25)
        XCTAssertEqual(Double(b[5000]), Double(a[5000]) * 0.25, accuracy: 1e-6)
        XCTAssertEqual(Chimes.synthesize(hz: 246.94, hour: false, volume: 0).map { abs($0) }.max(), 0)
        XCTAssertLessThanOrEqual(a.map { abs($0) }.max() ?? 1, 0.5)
    }

    func testHourNoteRingsLonger() {
        // Same pitch: the hour note's slower decay keeps more in the second before the normal note's fade.
        func tail(_ s: [Float]) -> Float {
            return s[88_200..<128_000].map { abs($0) }.max() ?? 0
        }
        let hour = Chimes.synthesize(hz: 329.63, hour: true, volume: 1)
        let other = Chimes.synthesize(hz: 329.63, hour: false, volume: 1)
        XCTAssertGreaterThan(hour.count, other.count)
        XCTAssertGreaterThan(tail(hour), tail(other) * 1.5)
    }
}
