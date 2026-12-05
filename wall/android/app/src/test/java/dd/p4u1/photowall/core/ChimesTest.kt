package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ChimesTest {
    private val day = 24L * 60 * 60 * 1000
    /** Some UTC midnight. */
    private val d0 = 20_000L * day

    private fun utc(h: Int, m: Int, s: Int = 0, ms: Int = 0) = d0 + ((h * 60L + m) * 60 + s) * 1000 + ms

    /** The melody: voice 0's pitch of each chord, as bell numbers. */
    private fun bells(notes: List<ChimeNote>) =
        notes.filter { it.voice == 0 && !it.hour }.map { n -> Chimes.MELODY_HZ.indexOfFirst { it == n.hz } }
    private fun times(notes: List<ChimeNote>) = notes.filter { it.voice == 0 }.map { it.t }
    private fun strikes(notes: List<ChimeNote>) = notes.filter { it.hour && it.voice == 0 }

    private fun device(id: String, order: Int, platform: String = "android", online: Boolean = true) =
        Device(id, id, platform, order, online, 100, 200, 30.0, 60.0, 1.0, 0.0, 0.0, 3.0, 8.0)

    // ---------------------------------------------------------------- the tune

    @Test fun quarterOne() {
        val n = Chimes.notes(1)
        assertEquals(16, n.size)
        assertEquals(listOf(0, 1, 2, 3), bells(n))
        assertEquals(listOf(0L, 750L, 1500L, 2250L), times(n))
    }

    @Test fun quarterTwo() {
        val n = Chimes.notes(2)
        assertEquals(listOf(2, 0, 1, 3, 2, 1, 0, 2), bells(n))
        assertEquals(listOf(0L, 750L, 1500L, 2250L, 3750L, 4500L, 5250L, 6000L), times(n))
    }

    @Test fun quarterThree() {
        val n = Chimes.notes(3)
        assertEquals(listOf(0, 2, 1, 3, 3, 1, 0, 2, 0, 1, 2, 3), bells(n))
        assertEquals(
            listOf(0L, 750L, 1500L, 2250L, 3750L, 4500L, 5250L, 6000L, 7500L, 8250L, 9000L, 9750L), times(n)
        )
    }

    @Test fun quarterFourWithoutStrikes() {
        val n = Chimes.notes(4)
        assertEquals(listOf(2, 0, 1, 3, 2, 1, 0, 2, 0, 2, 1, 3, 3, 1, 0, 2), bells(n))
        assertEquals(64, n.size)
        assertTrue(n.none { it.hour })
        assertEquals(11250L, times(n)[12])
        assertEquals(13500L, n.last().t)
    }

    // ---------------------------------------------------------------- the harmony

    private val gs4 = 415.30; private val fs4 = 369.99; private val e4 = 329.63; private val b3 = 246.94
    private val e2 = 329.63; private val b2 = 246.94; private val a4 = 440.00; private val ds4 = 311.13
    private val cs4 = 277.18

    /** The spec's table: (melody Hz, last in change) -> voices 0–3. */
    private fun expectedChord(melody: Double, last: Boolean): List<Double> = when (melody) {
        gs4 -> listOf(gs4, e2, b3, e4)
        fs4 -> listOf(fs4, b2, ds4, b3)
        e4 -> if (last) listOf(e4, e2, gs4, b3) else listOf(e4, a4, cs4, a4)
        b3 -> if (last) listOf(b3, b2, fs4, ds4) else listOf(b3, e2, gs4, e4)
        else -> throw AssertionError("not a melody note: $melody")
    }

    @Test fun chordTable() {
        assertEquals(listOf(gs4, e2, b3, e4), Chimes.chord(0, false).toList())
        assertEquals(listOf(gs4, e2, b3, e4), Chimes.chord(0, true).toList())
        assertEquals(listOf(fs4, b2, ds4, b3), Chimes.chord(1, false).toList())
        assertEquals(listOf(fs4, b2, ds4, b3), Chimes.chord(1, true).toList())
        assertEquals(listOf(e4, e2, gs4, b3), Chimes.chord(2, true).toList())
        assertEquals(listOf(e4, a4, cs4, a4), Chimes.chord(2, false).toList())
        assertEquals(listOf(b3, b2, fs4, ds4), Chimes.chord(3, true).toList())
        assertEquals(listOf(b3, e2, gs4, e4), Chimes.chord(3, false).toList())
    }

    @Test fun noNoteIsBelowB3() {
        for (bell in 0..3) for (last in listOf(false, true)) assertTrue(Chimes.chord(bell, last).all { it >= 246.94 })
        assertTrue(Chimes.HOUR_CHORD.all { it >= 246.94 })
        for (q in 1..4) assertTrue("quarter $q", Chimes.notes(q).all { it.hz >= 246.94 })
        for (h in 1..12) assertTrue("hour $h", Chimes.hourNotes(h).all { it.hz >= 246.94 })
        for (h in 0..23) for (q in 1..4) assertTrue(Chimes.notesFor(ChimeBoundary(0, q, h)).all { it.hz >= 246.94 })
    }

    @Test fun everyMelodyNoteIsAFourVoiceChordInEveryQuarter() {
        val changes = listOf(listOf(1), listOf(2, 3), listOf(4, 5, 1), listOf(2, 3, 4, 5))
        for (q in 1..4) {
            val n = Chimes.notes(q)
            val melody = changes[q - 1].flatMap { c -> Chimes.CHANGES[c - 1].toList().mapIndexed { i, bell -> bell to (i == 3) } }
            assertEquals(melody.size * 4, n.size)
            for ((k, mb) in melody.withIndex()) {
                val chord = n.subList(k * 4, k * 4 + 4)
                assertEquals("q$q note $k voices", listOf(0, 1, 2, 3), chord.map { it.voice })
                assertEquals("q$q note $k same t", 1, chord.map { it.t }.toSet().size)
                assertTrue(chord.none { it.hour })
                val (bell, last) = mb
                assertEquals("q$q note $k", expectedChord(Chimes.MELODY_HZ[bell], last), chord.map { it.hz })
            }
        }
    }

    @Test fun hourStrikesAreAnEMajorChord() {
        val three = Chimes.hourNotes(3)
        assertEquals(64 + 3 * 4, three.size)
        val strikes = three.drop(64)
        assertTrue(strikes.all { it.hour })
        for (k in 0 until 3) {
            val chord = strikes.subList(k * 4, k * 4 + 4)
            assertEquals(listOf(0, 1, 2, 3), chord.map { it.voice })
            assertEquals(listOf(e4, e2, gs4, b3), chord.map { it.hz })
            assertEquals(1, chord.map { it.t }.toSet().size)
        }
        assertEquals(listOf(16500L, 19000L, 21500L), times(strikes))
        val twelve = Chimes.hourNotes(12)
        assertEquals(12, strikes(twelve).size)
        assertEquals(48, twelve.count { it.hour })
        assertEquals(16500L + 11 * 2500L, twelve.last().t)
    }

    @Test fun twelveHourClock() {
        assertEquals(12, Chimes.hour12(0))
        assertEquals(12, Chimes.hour12(12))
        assertEquals(1, Chimes.hour12(1))
        assertEquals(1, Chimes.hour12(13))
        assertEquals(11, Chimes.hour12(23))
        assertEquals(7, Chimes.hour12(7))
        assertEquals(9, Chimes.hour12(21))
    }

    @Test fun boundaryNotes() {
        assertEquals(Chimes.notes(1), Chimes.notesFor(ChimeBoundary(0, 1, 13)))
        val noon = Chimes.notesFor(ChimeBoundary(0, 4, 12))
        assertEquals(12, strikes(noon).size)
        val midnight = Chimes.notesFor(ChimeBoundary(0, 4, 0))
        assertEquals(12, strikes(midnight).size)
        val five = Chimes.notesFor(ChimeBoundary(0, 4, 17))
        assertEquals(5, strikes(five).size)
    }

    // ---------------------------------------------------------------- when

    @Test fun nextBoundaryInLocalTime() {
        val tz = 60 // UTC+1
        // local 21:40 -> 21:45, quarter 3
        val b = Chimes.nextBoundary(utc(20, 40), tz)
        assertEquals(utc(20, 45), b.at)
        assertEquals(3, b.quarter)
        assertEquals(21, b.hour24)
        // exactly on a boundary: that boundary
        assertEquals(utc(20, 45), Chimes.nextBoundary(utc(20, 45), tz).at)
        // one ms after: the next one, local 22:00 = quarter 4 of hour 22
        val n = Chimes.nextBoundary(utc(20, 45) + 1, tz)
        assertEquals(utc(21, 0), n.at)
        assertEquals(4, n.quarter)
        assertEquals(22, n.hour24)
        assertEquals(10, n.hour12)
        // quarters 1 and 2
        assertEquals(1, Chimes.nextBoundary(utc(9, 1), tz).quarter)
        assertEquals(2, Chimes.nextBoundary(utc(9, 16), tz).quarter)
    }

    @Test fun nextBoundaryHalfHourZoneAndNegativeZone() {
        // UTC+5:30: local quarters fall on UTC :00/:15/:30/:45 too, but the quarter number shifts
        val b = Chimes.nextBoundary(utc(6, 20), 330) // local 11:50 -> 12:00
        assertEquals(utc(6, 30), b.at)
        assertEquals(4, b.quarter)
        assertEquals(12, b.hour24)
        assertEquals(12, b.hour12)
        // UTC-5 across the UTC day boundary: 02:50 UTC = 21:50 local the day before -> 22:00
        val w = Chimes.nextBoundary(utc(2, 50), -300)
        assertEquals(utc(3, 0), w.at)
        assertEquals(22, w.hour24)
        // UTC-5, 05:00 UTC = 00:00 local: midnight, 12 strikes
        val m = Chimes.nextBoundary(utc(4, 59), -300)
        assertEquals(0, m.hour24)
        assertEquals(12, m.hour12)
        assertEquals(4, m.quarter)
    }

    @Test fun localHour() {
        assertEquals(21, Chimes.localHour(utc(20, 59), 60))
        assertEquals(19, Chimes.localHour(utc(0, 30), -300))
        assertEquals(0, Chimes.localHour(utc(23, 0), 60))
    }

    @Test fun chimesAroundTheClock() {
        val tz = 120
        val on = ChimeSettings(on = true)
        val devs = listOf(device("a", 1))
        fun at(localH: Int, localM: Int) = Chimes.nextBoundary(utc(localH, localM) - tz * 60_000L, tz)
        // no silent period: every quarter of every hour chimes, night included
        for (h in 0..23) for (m in listOf(0, 15, 30, 45)) {
            val b = at(h, m)
            assertEquals(h, b.hour24)
            val e = Chimes.automatic(b, on, devs)
            assertNotNull("$h:$m", e)
            assertEquals(b.at, e!!.at)
            assertEquals(if (m == 0) (if (h % 12 == 0) 12 else h % 12) else 0, strikes(e.notes).size)
        }
        val e = Chimes.automatic(at(7, 0), on, devs)!!
        assertEquals(7, strikes(e.notes).size)
        assertEquals(0.6, e.volume, 0.0)
        assertEquals(12, strikes(Chimes.automatic(at(0, 0), on, devs)!!.notes).size) // midnight
        assertEquals(3, strikes(Chimes.automatic(at(3, 0), on, devs)!!.notes).size)
    }

    @Test fun automaticNeedsOnAndPlayers() {
        val b = ChimeBoundary(utc(12, 15), 1, 12)
        assertNull(Chimes.automatic(b, ChimeSettings(on = false), listOf(device("a", 1))))
        assertNull(Chimes.automatic(b, ChimeSettings(on = true), emptyList()))
        assertNull(Chimes.automatic(b, ChimeSettings(on = true), listOf(device("w", 1, platform = "web"))))
        val e = Chimes.automatic(b, ChimeSettings(on = true, volume = 0.25), listOf(device("a", 1)))!!
        assertEquals(0.25, e.volume, 0.0)
        assertEquals(Chimes.notes(1), e.notes)
    }

    @Test fun chimeNowIsTheHourChimeForTheCurrentLocalHour() {
        val now = utc(13, 37, 5)
        val e = Chimes.now(now, 60, ChimeSettings(), listOf(device("a", 1)))!!
        assertEquals(now + 1500, e.at)
        assertEquals(2, strikes(e.notes).size) // local 14:37 -> 2 o'clock
        assertEquals(64, e.notes.count { !it.hour })
        assertNull(Chimes.now(now, 60, ChimeSettings(), emptyList()))
        // late at night and with chimes off it still plays
        assertNotNull(Chimes.now(utc(23, 0), 60, ChimeSettings(on = false), listOf(device("a", 1))))
    }

    // ---------------------------------------------------------------- who plays

    @Test fun playersAreOnlineAppFramesByOrderThenId() {
        val devs = listOf(
            device("z", 3), device("off", 1, online = false), device("web", 2, platform = "web"),
            device("i", 5, platform = "ios"), device("b", 4), device("a", 4), device("mac", 6, platform = "macos")
        )
        assertEquals(listOf("z", "a", "b", "i"), Chimes.players(devs))
    }

    private fun assignment(n: Int): List<Set<Int>> {
        val players = (1..n).map { "p$it" }
        return players.map { Chimes.voicesOf(it, players) }
    }

    @Test fun voiceAssignment() {
        assertEquals(listOf(setOf(0, 1, 2, 3)), assignment(1))
        assertEquals(listOf(setOf(0, 2), setOf(1, 3)), assignment(2))
        assertEquals(listOf(setOf(0, 3), setOf(1), setOf(2)), assignment(3))
        assertEquals(listOf(setOf(0), setOf(1), setOf(2), setOf(3)), assignment(4))
        assertEquals(listOf(setOf(0), setOf(1), setOf(2), setOf(3), setOf(0)), assignment(5))
        assertEquals(listOf(setOf(0), setOf(1), setOf(2), setOf(3), setOf(0), setOf(1)), assignment(6))
        assertTrue(Chimes.voicesOf("x", listOf("a", "b")).isEmpty())
        assertTrue(Chimes.voicesOf("x", emptyList()).isEmpty())
    }

    @Test fun notesOfEachPlayer() {
        val notes = Chimes.hourNotes(2)
        fun voice(vararg v: Int) = notes.filter { it.voice in v.toSet() }
        val e3 = ChimeEvent(1000, 0.6, listOf("a", "b", "c"), notes)
        assertEquals(voice(0, 3), Chimes.notesOf(e3, "a"))
        assertEquals(voice(1), Chimes.notesOf(e3, "b"))
        assertEquals(voice(2), Chimes.notesOf(e3, "c"))
        assertTrue(Chimes.notesOf(e3, "x").isEmpty())
        // every chord is played whole: each t has all four voices across the players
        val all = listOf("a", "b", "c").flatMap { Chimes.notesOf(e3, it) }
        assertEquals(notes.size, all.size)
        val e6 = ChimeEvent(1000, 0.6, listOf("a", "b", "c", "d", "e", "f"), notes)
        assertEquals(voice(0), Chimes.notesOf(e6, "e")) // doubled
        assertEquals(voice(1), Chimes.notesOf(e6, "f"))
        assertEquals(voice(3), Chimes.notesOf(e6, "d"))
        val e1 = ChimeEvent(1000, 0.6, listOf("a"), notes)
        assertEquals(notes, Chimes.notesOf(e1, "a"))
    }

    @Test fun scheduleSkipsNotesMoreThan200MsLate() {
        val notes = listOf(
            ChimeNote(0, 415.30, 0), ChimeNote(1, 82.41, 0), ChimeNote(0, 369.99, 750), ChimeNote(0, 329.63, 1500, true)
        )
        val e = ChimeEvent(10_000, 0.6, listOf("a", "b"), notes)
        // 950 ms after at: the first is 950 late (skipped), the second 200 late (kept), the third early
        val s = Chimes.schedule(e, "a", 10_950.0)
        assertEquals(listOf(-200.0, 550.0), s.map { it.delayMs })
        assertEquals(listOf(369.99, 329.63), s.map { it.hz })
        assertEquals(listOf(false, true), s.map { it.hour })
        assertEquals(listOf(ScheduledNote(82.41, false, 1000.0)), Chimes.schedule(e, "b", 9_000.0))
        assertTrue(Chimes.schedule(e, "c", 10_000.0).isEmpty())
        assertEquals(1500.0, Chimes.schedule(e, "a", 8_500.0).first().delayMs, 0.0)
    }

    // ---------------------------------------------------------------- the bell sound

    private fun formula(hz: Double, hour: Boolean, volume: Double, i: Int): Double {
        val t = i / 44_100.0
        val n = if (hour) 5 * 44_100 else 3 * 44_100
        val d = if (hour) 1.6 else 0.8
        val attack = minOf(1.0, t / 0.010)
        val fade = minOf(1.0, ((n - 1) / 44_100.0 - t) / 0.050)
        return 0.5 * volume * minOf(attack, fade) * Math.exp(-t / d) * Math.sin(2 * Math.PI * hz * t)
    }

    @Test fun synthLengthStartEndAndPeak() {
        assertEquals(3 * 44_100, Chimes.synth(415.30).size)
        assertEquals(3 * 44_100, Chimes.synth(82.41, hour = false).size)
        assertEquals(5 * 44_100, Chimes.synth(329.63, hour = true).size)
        assertEquals(3 * 44_100, Chimes.length(false))
        assertEquals(5 * 44_100, Chimes.length(true))
        assertEquals(44_100, Chimes.SAMPLE_RATE)
        for (hz in doubleArrayOf(20.0, 82.41, 415.30, 2000.0)) for (hour in listOf(false, true)) {
            val v = Chimes.synth(hz, hour, 0.8)
            assertEquals(0f, v[0], 0f)
            assertEquals(0f, v[v.size - 1], 0f)
            assertTrue(v.all { abs(it) <= 0.5f * 0.8f })
            // the 50 ms end fade: the last ms is near silent
            for (i in v.size - 44 until v.size) assertTrue(abs(v[i]) <= 0.4 * (v.size - 1 - i) / 2205.0 + 1e-6)
        }
        val s = Chimes.synth(415.30, volume = 0.6)
        val peak = s.maxOf { abs(it) }
        assertTrue(peak <= 0.3f)
        assertTrue(peak > 0.25f)
        // the 10 ms attack ramps from 0
        for (i in 0 until 441) assertTrue(abs(s[i]) <= 0.3 * i / 441.0 + 1e-6)
    }

    @Test fun synthMatchesTheFormula() {
        for ((hz, hour) in listOf(329.63 to false, 82.41 to true, 2000.0 to false, 415.30 to true)) {
            val s = Chimes.synth(hz, hour, 0.6)
            for (i in intArrayOf(1, 100, 220, 440, 441, 1000, 50_000, 130_000, s.size - 2000, s.size - 2)) {
                assertEquals("$hz $hour $i", formula(hz, hour, 0.6, i), s[i].toDouble(), 1e-6)
            }
        }
    }

    @Test fun synthIsASingleSine() {
        // a single sine at f crosses zero 2·f times a second; a bell with partials would cross far more often
        for (hz in doubleArrayOf(246.94, 415.30, 1000.0)) {
            val s = Chimes.synth(hz)
            var crossings = 0
            for (i in 1 until 44_100) if ((s[i - 1] < 0f) != (s[i] < 0f) && s[i] != 0f) crossings++
            assertEquals(2 * hz, crossings.toDouble(), 3.0)
        }
        // and between crossings it has a single maximum per half-period (no inner wiggles)
        val s = Chimes.synth(415.30)
        var extrema = 0
        for (i in 1000 until 1000 + 44_100 / 2) {
            val a = s[i] - s[i - 1]
            val b = s[i + 1] - s[i]
            if ((a > 0f && b < 0f) || (a < 0f && b > 0f)) extrema++
        }
        assertEquals(415.30, extrema.toDouble(), 3.0)
    }

    @Test fun hourNotesRingLonger() {
        fun tailEnergy(s: FloatArray, from: Int, to: Int) = (from until to).sumOf { (s[it] * s[it]).toDouble() }
        val note = Chimes.synth(329.63, hour = false)
        val hour = Chimes.synth(329.63, hour = true)
        assertTrue(hour.size > note.size)
        // relative to the first half second, the hour note has much more left at 2–2.9 s
        val r3 = tailEnergy(note, 2 * 44_100, 2 * 44_100 + 39_690) / tailEnergy(note, 0, 22_050)
        val r5 = tailEnergy(hour, 2 * 44_100, 2 * 44_100 + 39_690) / tailEnergy(hour, 0, 22_050)
        assertTrue(r5 > r3 * 2)
    }

    @Test fun pcm16ClipsMixedSamples() {
        val pcm = Chimes.toPcm16(floatArrayOf(0f, 0.5f, 1.7f, -3f, -1f))
        assertEquals(listOf<Short>(0, 16384, 32767, -32767, -32767), pcm.toList())
    }

    // ---------------------------------------------------------------- wire

    @Test fun settingsDefaultsAndRoundTrip() {
        assertEquals(ChimeSettings(false, 0.6), Chimes.decodeSettings(null))
        assertEquals(ChimeSettings(false, 0.6), Chimes.decodeSettings(JSONObject()))
        assertEquals(ChimeSettings(true, 0.6), Chimes.decodeSettings(JSONObject("{\"on\":true}")))
        val c = ChimeSettings(true, 0.35)
        assertEquals(c, Chimes.decodeSettings(Chimes.settingsToJson(c)))
        // invalid ignored, out of range clamped
        assertEquals(ChimeSettings(false, 0.6), Chimes.decodeSettings(JSONObject("{\"on\":\"yes\",\"volume\":\"x\"}")))
        assertEquals(1.0, Chimes.decodeSettings(JSONObject("{\"volume\":7}")).volume, 0.0)
        assertEquals(0.0, Chimes.decodeSettings(JSONObject("{\"volume\":-1}")).volume, 0.0)
    }

    @Test fun stateCarriesChimes() {
        val def = Protocol.decodeState(JSONObject(Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList()))))!!
        assertEquals(ChimeSettings(), def.chimes)
        val line = Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList(), chimes = ChimeSettings(true, 0.2)))
        val o = JSONObject(line).getJSONObject("chimes")
        assertTrue(o.getBoolean("on"))
        assertEquals(0.2, o.getDouble("volume"), 0.0)
        assertEquals(ChimeSettings(true, 0.2), Protocol.decodeState(JSONObject(line))!!.chimes)
        // missing in state from an older host: the defaults
        val old = JSONObject(line).also { it.remove("chimes") }
        assertEquals(ChimeSettings(), Protocol.decodeState(old)!!.chimes)
    }

    @Test fun messages() {
        assertEquals("chimeNow", JSONObject(Protocol.chimeNow()).getString("type"))
        val m = JSONObject(Protocol.setChimes(on = true))
        assertEquals("setChimes", m.getString("type"))
        assertTrue(m.getBoolean("on"))
        assertFalse(m.has("volume"))
        assertEquals(ChimesPatch(volume = 0.4), Chimes.decodePatch(JSONObject(Protocol.setChimes(volume = 0.4))))
        assertEquals(ChimesPatch(), Chimes.decodePatch(JSONObject("{\"on\":1,\"volume\":true}")))
    }

    @Test fun eventRoundTrip() {
        val e = ChimeEvent(1_796_340_600_000L, 0.6, listOf("a", "b"), Chimes.hourNotes(12))
        val line = Chimes.encodeEvent(e)
        val o = JSONObject(line)
        assertEquals("chime", o.getString("type"))
        assertEquals(1_796_340_600_000L, o.getLong("at"))
        val first = o.getJSONArray("notes").getJSONObject(0)
        assertEquals(0, first.getInt("voice"))
        assertEquals(329.63, first.getDouble("hz"), 0.0) // quarter 4 starts on E4
        assertEquals(0L, first.getLong("t"))
        assertFalse(first.getBoolean("hour"))
        val lastNote = o.getJSONArray("notes").getJSONObject(o.getJSONArray("notes").length() - 1)
        assertTrue(lastNote.getBoolean("hour"))
        assertEquals(3, lastNote.getInt("voice"))
        assertEquals(e, Chimes.decodeEvent(Protocol.parse(line)!!))
    }

    @Test fun eventDecodingDropsInvalidParts() {
        val o = JSONObject(
            "{\"type\":\"chime\",\"at\":5000,\"volume\":3,\"players\":[\"a\",7,\"\"],\"notes\":[" +
                "{\"voice\":0,\"hz\":415.3,\"t\":0,\"hour\":false}," +
                "{\"voice\":4,\"hz\":415.3,\"t\":1,\"hour\":false}," +
                "{\"voice\":-1,\"hz\":415.3,\"t\":1,\"hour\":false}," +
                "{\"voice\":1.5,\"hz\":415.3,\"t\":1,\"hour\":false}," +
                "{\"voice\":1,\"hz\":19.99,\"t\":1,\"hour\":false}," +
                "{\"voice\":1,\"hz\":2000.01,\"t\":1,\"hour\":false}," +
                "{\"voice\":1,\"hz\":\"440\",\"t\":1,\"hour\":false}," +
                "{\"voice\":1,\"t\":1,\"hour\":false}," +
                "{\"bell\":0,\"t\":1}," +
                "{\"voice\":2,\"hz\":329.63,\"t\":-1,\"hour\":false}," +
                "{\"voice\":2,\"hz\":329.63,\"t\":1,\"hour\":\"yes\"}," +
                "{\"voice\":3,\"hz\":20,\"t\":900,\"hour\":true}," +
                "{\"voice\":1,\"hz\":2000,\"t\":950}" +
                "]}"
        )
        val e = Chimes.decodeEvent(o)!!
        assertEquals(1.0, e.volume, 0.0)
        assertEquals(listOf("a"), e.players)
        assertEquals(
            listOf(ChimeNote(0, 415.3, 0, false), ChimeNote(3, 20.0, 900, true), ChimeNote(1, 2000.0, 950, false)),
            e.notes
        )
        assertNull(Chimes.decodeEvent(JSONObject("{\"type\":\"chime\",\"players\":[],\"notes\":[]}")))
        assertNull(Chimes.decodeEvent(JSONObject("{\"type\":\"ripple\",\"at\":1,\"players\":[],\"notes\":[]}")))
        assertEquals(0.6, Chimes.decodeEvent(JSONObject("{\"type\":\"chime\",\"at\":1,\"players\":[],\"notes\":[]}"))!!.volume, 0.0)
    }

    // ---------------------------------------------------------------- host state

    @Test fun hostStateSetChimesBumpsRevAndPersists() {
        val s = HostState()
        assertEquals(ChimeSettings(), s.chimes())
        val rev = s.rev()
        assertFalse(s.setChimes(ChimesPatch()))
        assertFalse(s.setChimes(ChimesPatch(on = false, volume = 0.6)))
        assertEquals(rev, s.rev())
        assertTrue(s.setChimes(ChimesPatch(on = true)))
        assertEquals(rev + 1, s.rev())
        assertTrue(s.setChimes(Chimes.decodePatch(JSONObject("{\"volume\":9}"))))
        assertEquals(ChimeSettings(true, 1.0), s.chimes())
        assertEquals(ChimeSettings(true, 1.0), s.snapshot(1).chimes)
        assertEquals(ChimeSettings(true, 1.0), HostState.restore(s.toPersistJson()).chimes())
        // older persisted state: defaults
        assertEquals(ChimeSettings(), HostState.restore("{\"version\":1,\"rev\":3}").chimes())
    }

    @Test fun playersLeaveOutMutedDevicesAndTheRestCoverAllVoices() {
        val devs = listOf(device("a", 1), device("b", 2).copy(chimes = false), device("c", 3), device("d", 4))
        val players = Chimes.players(devs)
        assertEquals(listOf("a", "c", "d"), players)
        assertEquals(listOf(setOf(0, 3), setOf(1), setOf(2)), players.map { Chimes.voicesOf(it, players) })
        assertTrue(Chimes.voicesOf("b", players).isEmpty())
        val e = Chimes.now(0L, 0, ChimeSettings(), devs)!!
        assertEquals(players, e.players)
        assertEquals(e.notes.size, players.sumOf { Chimes.notesOf(e, it).size })
        assertTrue(Chimes.notesOf(e, "b").isEmpty())
        // everyone muted: no event
        val muted = devs.map { it.copy(chimes = false) }
        assertTrue(Chimes.players(muted).isEmpty())
        assertNull(Chimes.now(0L, 0, ChimeSettings(), muted))
        assertNull(Chimes.automatic(Chimes.nextBoundary(12L * 3_600_000, 0), ChimeSettings(on = true), muted))
    }
}
