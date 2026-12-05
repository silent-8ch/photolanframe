package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** `chimes` in state (PROTOCOL.md, "Chimes (v5)"). */
data class ChimeSettings(val on: Boolean = false, val volume: Double = Chimes.DEFAULT_VOLUME)

/** The valid fields of a `setChimes`; null fields are left unchanged. */
data class ChimesPatch(val on: Boolean? = null, val volume: Double? = null) {
    fun applyTo(c: ChimeSettings): ChimeSettings = ChimeSettings(on ?: c.on, volume ?: c.volume)
}

/** One note of a chord: [voice] 0–3 at pitch [hz], [t] ms after the event's `at`; [hour] for hour strikes. */
data class ChimeNote(val voice: Int, val hz: Double, val t: Long, val hour: Boolean = false)

/** A `chime` event. [at] is host wall time (ms) of the first note. */
data class ChimeEvent(val at: Long, val volume: Double, val players: List<String>, val notes: List<ChimeNote>)

/** A quarter-hour boundary: host wall time [at], [quarter] 1–4, local [hour24] 0–23. */
data class ChimeBoundary(val at: Long, val quarter: Int, val hour24: Int) {
    val hour12: Int get() = Chimes.hour12(hour24)
}

/** A note this device plays: [hz] ([hour] bell or not) in [delayMs] from now (may be slightly negative: late but not skipped). */
data class ScheduledNote(val hz: Double, val hour: Boolean, val delayMs: Double)

/** Westminster Quarters: the pure parts shared by the host (scheduling) and the frames (tune and bell sound). */
object Chimes {
    const val DEFAULT_VOLUME = 0.6
    const val NOTE_GAP_MS = 750L
    const val CHANGE_GAP_MS = 1500L
    const val STRIKE_FIRST_MS = 3000L
    const val STRIKE_GAP_MS = 2500L
    /** The event is broadcast this long before `at`. */
    const val LEAD_MS = 1500L
    /** Notes later than this are skipped. */
    const val MAX_LATE_MS = 200.0
    const val CHIME_NOW_WINDOW_MS = 10_000L
    const val VOICES = 4
    const val MIN_HZ = 20.0
    const val MAX_HZ = 2000.0
    const val SAMPLE_RATE = 44_100
    const val NOTE_SECONDS = 3.0
    const val HOUR_NOTE_SECONDS = 5.0
    /** Exponential decay time constant D (s). */
    const val DECAY_S = 0.8
    const val HOUR_DECAY_S = 1.6
    /** Peak gain at volume 1: keeps four overlapping notes below clipping. */
    const val NOTE_GAIN = 0.5
    const val ATTACK_S = 0.010
    const val END_FADE_S = 0.050
    /** Sanity bounds for a decoded event. */
    const val MAX_NOTES = 256
    const val MAX_PLAYERS = 256
    const val MAX_T_MS = 10L * 60 * 1000

    private const val QUARTER_MS = 15L * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Melody bell frequencies (Hz): G♯4 F♯4 E4 B3. */
    val MELODY_HZ = doubleArrayOf(415.30, 369.99, 329.63, 246.94)

    // No voice goes below B3, the lowest melody bell: the bass (BASS_E/BASS_A/BASS_B) and any other chord
    // note that would fall lower is written an octave or more up so small phone speakers can play it.
    private const val BASS_E = 329.63
    private const val BASS_A = 440.00
    private const val BASS_B = 246.94
    private const val B3 = 246.94
    private const val CS4 = 277.18
    private const val DS4 = 311.13
    private const val E4 = 329.63
    private const val FS4 = 369.99
    private const val GS4 = 415.30
    private const val A4 = 440.00

    /** The hour strike chord (E major), voices 0–3. */
    val HOUR_CHORD = doubleArrayOf(E4, BASS_E, GS4, B3)

    val CHANGES: List<IntArray> = listOf(
        intArrayOf(0, 1, 2, 3),
        intArrayOf(2, 0, 1, 3),
        intArrayOf(2, 1, 0, 2),
        intArrayOf(0, 2, 1, 3),
        intArrayOf(3, 1, 0, 2)
    )

    /** The changes (1-based) of quarters 1–4. */
    private val QUARTERS: List<IntArray> = listOf(
        intArrayOf(1), intArrayOf(2, 3), intArrayOf(4, 5, 1), intArrayOf(2, 3, 4, 5)
    )

    fun hour12(hour24: Int): Int {
        val h = Math.floorMod(hour24, 12)
        return if (h == 0) 12 else h
    }

    /**
     * The chord (Hz of voices 0–3) for melody [bell] 0–3; [last] when it is the last note of its change.
     * Voice 0 is the melody bell itself.
     */
    fun chord(bell: Int, last: Boolean): DoubleArray {
        require(bell in 0..3) { "bell must be 0–3" }
        val m = MELODY_HZ[bell]
        return when (bell) {
            0 -> doubleArrayOf(m, BASS_E, B3, E4)
            1 -> doubleArrayOf(m, BASS_B, DS4, B3)
            2 -> if (last) doubleArrayOf(m, BASS_E, GS4, B3) else doubleArrayOf(m, BASS_A, CS4, A4)
            else -> if (last) doubleArrayOf(m, BASS_B, FS4, DS4) else doubleArrayOf(m, BASS_E, GS4, E4)
        }
    }

    private fun addChord(out: MutableList<ChimeNote>, hz: DoubleArray, t: Long, hour: Boolean) {
        for (v in 0 until VOICES) out.add(ChimeNote(v, hz[v], t, hour))
    }

    /**
     * The chords of [quarter] (1–4), plus [strikes] hour strike chords after the last change, each as
     * four notes (voices 0–3) with the same `t`. Strikes are only meaningful with quarter 4; pass 0 for none.
     */
    fun notes(quarter: Int, strikes: Int = 0): List<ChimeNote> {
        require(quarter in 1..4) { "quarter must be 1–4" }
        val out = ArrayList<ChimeNote>()
        var start = 0L
        var last = 0L
        for (c in QUARTERS[quarter - 1]) {
            val change = CHANGES[c - 1]
            for ((i, bell) in change.withIndex()) {
                last = start + i * NOTE_GAP_MS
                addChord(out, chord(bell, i == change.size - 1), last, false)
            }
            start = last + CHANGE_GAP_MS
        }
        for (s in 0 until strikes.coerceAtLeast(0)) addChord(out, HOUR_CHORD, last + STRIKE_FIRST_MS + s * STRIKE_GAP_MS, true)
        return out
    }

    /** The full hour chime: quarter 4 plus [hour12] strikes. */
    fun hourNotes(hour12: Int): List<ChimeNote> = notes(4, hour12)

    /** The notes for [b]: its quarter, with the hour's strikes on the hour. */
    fun notesFor(b: ChimeBoundary): List<ChimeNote> = if (b.quarter == 4) hourNotes(b.hour12) else notes(b.quarter)

    private fun localMs(hostMs: Long, tzOffsetMin: Int): Long = hostMs + tzOffsetMin * 60_000L

    /** Local hour 0–23 of host wall time [hostMs]. */
    fun localHour(hostMs: Long, tzOffsetMin: Int): Int =
        (Math.floorMod(localMs(hostMs, tzOffsetMin), DAY_MS) / 3_600_000L).toInt()

    /** The first quarter-hour boundary of local time at or after host wall time [fromMs]. */
    fun nextBoundary(fromMs: Long, tzOffsetMin: Int): ChimeBoundary {
        val local = localMs(fromMs, tzOffsetMin)
        val q = Math.floorDiv(local + QUARTER_MS - 1, QUARTER_MS) * QUARTER_MS
        val minuteOfDay = (Math.floorMod(q, DAY_MS) / 60_000L).toInt()
        val quarter = (minuteOfDay % 60) / 15
        return ChimeBoundary(q - tzOffsetMin * 60_000L, if (quarter == 0) 4 else quarter, minuteOfDay / 60)
    }

    /** Online app frames (android/ios) with chimes on, sorted by order then id. */
    fun players(devices: Collection<Device>): List<String> = devices
        .filter { it.online && it.chimes && (it.platform == "android" || it.platform == "ios") }
        .sortedWith(compareBy<Device>({ it.order }, { it.id }))
        .map { it.id }

    /**
     * The voices device [id] plays among [players]: with n ≤ 4 players, index i plays every voice v with
     * v mod n == i; with n > 4, index i plays voice i mod 4. Empty when [id] is not a player.
     */
    fun voicesOf(id: String, players: List<String>): Set<Int> {
        val i = players.indexOf(id)
        if (i < 0) return emptySet()
        val n = players.size
        return if (n <= VOICES) (0 until VOICES).filter { it % n == i }.toSet() else setOf(i % VOICES)
    }

    /** The notes of [e] that device [id] plays (none when it is not a player). */
    fun notesOf(e: ChimeEvent, id: String): List<ChimeNote> {
        val voices = voicesOf(id, e.players)
        if (voices.isEmpty()) return emptyList()
        return e.notes.filter { it.voice in voices }
    }

    /** [id]'s notes relative to wall time [wallNowMs]; notes more than 200 ms late are skipped. */
    fun schedule(e: ChimeEvent, id: String, wallNowMs: Double): List<ScheduledNote> =
        notesOf(e, id).map { ScheduledNote(it.hz, it.hour, e.at + it.t - wallNowMs) }.filter { it.delayMs >= -MAX_LATE_MS }

    /** The automatic event for [b], or null when off or no players. There is no silent period: it chimes around the clock. */
    fun automatic(b: ChimeBoundary, settings: ChimeSettings, devices: Collection<Device>): ChimeEvent? {
        if (!settings.on) return null
        val players = players(devices)
        if (players.isEmpty()) return null
        return ChimeEvent(b.at, settings.volume, players, notesFor(b))
    }

    /** `chimeNow`: the full hour chime for the current local hour, 1500 ms from [nowMs]; null with no players. */
    fun now(nowMs: Long, tzOffsetMin: Int, settings: ChimeSettings, devices: Collection<Device>): ChimeEvent? {
        val players = players(devices)
        if (players.isEmpty()) return null
        return ChimeEvent(nowMs + LEAD_MS, settings.volume, players, hourNotes(hour12(localHour(nowMs, tzOffsetMin))))
    }

    // ---------------------------------------------------------------- sound

    /** Samples in a note (3 s, 5 s for [hour] notes). */
    fun length(hour: Boolean): Int =
        Math.round((if (hour) HOUR_NOTE_SECONDS else NOTE_SECONDS) * SAMPLE_RATE).toInt()

    /**
     * A note at [hz] ([hour]: longer decay and length) at [volume], mono 44.1 kHz floats:
     * `0.5 · volume · A(t) · e^(−t/D) · sin(2π·f·t)` with a 10 ms linear attack and a 50 ms linear
     * fade to 0 ending on the last sample.
     */
    fun synth(hz: Double, hour: Boolean = false, volume: Double = 1.0): FloatArray {
        require(hz > 0 && hz.isFinite()) { "hz must be positive" }
        val n = length(hour)
        val out = FloatArray(n)
        val d = if (hour) HOUR_DECAY_S else DECAY_S
        val gain = NOTE_GAIN * volume
        val w = 2.0 * PI * hz
        val attack = ATTACK_S * SAMPLE_RATE
        val fade = END_FADE_S * SAMPLE_RATE
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val a = minOf(1.0, i / attack, (n - 1 - i) / fade)
            out[i] = (gain * a * exp(-t / d) * sin(w * t)).toFloat()
        }
        return out
    }

    /** Clips to ±1 and converts to 16-bit PCM. */
    fun toPcm16(src: FloatArray, dst: ShortArray = ShortArray(src.size), count: Int = src.size): ShortArray {
        for (i in 0 until count) {
            val v = src[i].coerceIn(-1f, 1f)
            dst[i] = Math.round(v * 32767f).toShort()
        }
        return dst
    }

    // ---------------------------------------------------------------- wire

    fun settingsToJson(c: ChimeSettings): JSONObject = JSONObject().put("on", c.on).put("volume", c.volume)

    /** The valid fields of [o]: `on` must be a boolean, `volume` a number (clamped 0–1). */
    fun decodePatch(o: JSONObject?): ChimesPatch {
        if (o == null) return ChimesPatch()
        return ChimesPatch(
            on = o.opt("on") as? Boolean,
            volume = Protocol.num(o, "volume")?.let { Limits.clamp(it, 0.0, 1.0) }
        )
    }

    /** `chimes` in state; missing object or fields mean the defaults. */
    fun decodeSettings(o: JSONObject?): ChimeSettings = decodePatch(o).applyTo(ChimeSettings())

    fun setChimes(on: Boolean? = null, volume: Double? = null): String {
        val o = JSONObject().put("type", "setChimes")
        if (on != null) o.put("on", on)
        if (volume != null) o.put("volume", volume)
        return o.toString()
    }

    fun chimeNow(): String = "{\"type\":\"chimeNow\"}"

    fun encodeEvent(e: ChimeEvent): String {
        val players = JSONArray()
        for (p in e.players) players.put(p)
        val notes = JSONArray()
        for (n in e.notes) notes.put(JSONObject().put("voice", n.voice).put("hz", n.hz).put("t", n.t).put("hour", n.hour))
        return JSONObject().put("type", "chime").put("at", e.at).put("volume", e.volume)
            .put("players", players).put("notes", notes).toString()
    }

    /** A `chime` event, or null when unusable. Invalid notes and players are dropped; volume is clamped 0–1. */
    fun decodeEvent(o: JSONObject): ChimeEvent? {
        if (Protocol.type(o) != "chime") return null
        val at = Protocol.long(o, "at") ?: return null
        val volume = Limits.clamp(Protocol.num(o, "volume") ?: DEFAULT_VOLUME, 0.0, 1.0)
        val pa = o.optJSONArray("players") ?: return null
        val players = ArrayList<String>()
        for (i in 0 until minOf(pa.length(), MAX_PLAYERS)) {
            val p = pa.opt(i) as? String ?: continue
            if (p.isNotEmpty() && p.length <= Protocol.MAX_ID_LENGTH) players.add(p)
        }
        val na = o.optJSONArray("notes") ?: return null
        val notes = ArrayList<ChimeNote>()
        for (i in 0 until minOf(na.length(), MAX_NOTES)) {
            val n = na.optJSONObject(i) ?: continue
            val voiceD = Protocol.num(n, "voice") ?: continue
            val voice = voiceD.toInt()
            if (voice.toDouble() != voiceD || voice !in 0 until VOICES) continue
            val hz = Protocol.num(n, "hz") ?: continue
            if (!(hz >= MIN_HZ && hz <= MAX_HZ)) continue
            val t = Protocol.long(n, "t") ?: continue
            if (t < 0 || t > MAX_T_MS) continue
            val hour = when (val h = n.opt("hour")) {
                null -> false
                is Boolean -> h
                else -> continue
            }
            notes.add(ChimeNote(voice, hz, t, hour))
        }
        return ChimeEvent(at, volume, players, notes)
    }
}
