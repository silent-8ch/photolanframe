package dd.p4u1.photowall.core

import org.json.JSONObject

/** The host's own numbers for one device's video stream (PROTOCOL.md, "Device stats"). */
data class StreamNumbers(val level: Int, val fps: Double, val shown: Int, val late: Int, val dropped: Int)

/**
 * What a device last reported in `deviceStats`, plus the host time it arrived ([at]) and the host's
 * stream numbers for it. Every reported field is null when unknown.
 */
data class DeviceStats(
    val battery: Double? = null,
    val charging: Boolean? = null,
    val tempC: Double? = null,
    val thermal: String? = null,
    val fps: Double? = null,
    val mode: String? = null,
    val uptimeS: Double? = null,
    /** Host ms when the report arrived; null when the device never reported. */
    val at: Long? = null,
    val stream: StreamNumbers? = null
)

object DeviceStatsCodec {
    const val MODE_STREAM = "STREAM"
    const val MODE_LOCAL = "LOCAL"
    val THERMAL = listOf("nominal", "fair", "serious", "critical")
    private const val MAX_TEMP_C = 200.0
    private const val MAX_FPS = 1000.0
    private const val MAX_UPTIME_S = 1.0e10

    /** Frame → host: `{"type":"deviceStats",...}`. */
    fun encode(s: DeviceStats): String {
        val o = JSONObject().put("type", "deviceStats")
        fields(o, s)
        return o.toString()
    }

    /** Validates an incoming `deviceStats`; out-of-range or wrongly typed fields become null. */
    fun decode(o: JSONObject): DeviceStats {
        val battery = Protocol.num(o, "battery")?.let { Limits.clamp(it, 0.0, 1.0) }
        val charging = o.opt("charging") as? Boolean
        val tempC = Protocol.num(o, "tempC")?.takeIf { it >= -MAX_TEMP_C && it <= MAX_TEMP_C }
        val thermal = Protocol.str(o, "thermal")?.takeIf { it in THERMAL }
        val fps = Protocol.num(o, "fps")?.takeIf { it >= 0.0 && it <= MAX_FPS }
        val mode = Protocol.str(o, "mode")?.takeIf { it == MODE_STREAM || it == MODE_LOCAL }
        val uptime = Protocol.num(o, "uptimeS")?.takeIf { it >= 0.0 && it <= MAX_UPTIME_S }
        return DeviceStats(battery, charging, tempC, thermal, fps, mode, uptime)
    }

    /** The `stats` object of a device entry in `state`. */
    fun toJson(s: DeviceStats): JSONObject {
        val o = JSONObject()
        fields(o, s)
        o.put("at", s.at ?: JSONObject.NULL)
        val st = s.stream
        o.put(
            "stream", if (st == null) JSONObject.NULL else JSONObject().put("level", st.level)
                .put("fps", round1(st.fps)).put("shown", st.shown).put("late", st.late).put("dropped", st.dropped)
        )
        return o
    }

    private fun fields(o: JSONObject, s: DeviceStats) {
        o.put("battery", num(s.battery)).put("charging", s.charging ?: JSONObject.NULL)
            .put("tempC", num(s.tempC)).put("thermal", s.thermal ?: JSONObject.NULL)
            .put("fps", num(s.fps?.let { if (it.isNaN() || it.isInfinite()) null else round1(it) })).put("mode", s.mode ?: JSONObject.NULL)
            .put("uptimeS", num(s.uptimeS))
    }

    private fun num(v: Double?): Any = if (v == null || v.isNaN() || v.isInfinite()) JSONObject.NULL else v

    private fun round1(v: Double): Double = if (v.isNaN() || v.isInfinite()) 0.0 else Math.round(v * 10.0) / 10.0

    /**
     * The host's numbers for one stream after a `streamStats` [report] ([shown, late, dropped, queue]):
     * encode fps is [encodedFrames] over [elapsedMs] (0 when no time has passed).
     */
    fun streamNumbers(level: Int, encodedFrames: Long, elapsedMs: Double, report: IntArray): StreamNumbers {
        val fps = if (elapsedMs > 0.0 && encodedFrames >= 0) encodedFrames * 1000.0 / elapsedMs else 0.0
        return StreamNumbers(
            level, fps, report.getOrElse(0) { 0 }.coerceAtLeast(0), report.getOrElse(1) { 0 }.coerceAtLeast(0),
            report.getOrElse(2) { 0 }.coerceAtLeast(0)
        )
    }

    /**
     * Android `PowerManager.THERMAL_STATUS_*` (0 none … 6 shutdown) → the protocol's names:
     * none/light → nominal, moderate → fair, severe → serious, critical/emergency/shutdown → critical.
     */
    fun thermalFromAndroid(status: Int): String? = when (status) {
        0, 1 -> "nominal"
        2 -> "fair"
        3 -> "serious"
        4, 5, 6 -> "critical"
        else -> null
    }

    /** Android `BatteryManager.EXTRA_TEMPERATURE` is tenths of °C; non-positive means unknown. */
    fun tempFromAndroid(tenths: Int): Double? = if (tenths <= 0) null else tenths / 10.0

    /** Battery level/scale from the sticky intent; null when either is missing. */
    fun batteryFromAndroid(level: Int, scale: Int): Double? =
        if (level < 0 || scale <= 0) null else Limits.clamp(level.toDouble() / scale, 0.0, 1.0)
}
