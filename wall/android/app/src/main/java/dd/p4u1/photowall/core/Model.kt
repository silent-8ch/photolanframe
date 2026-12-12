package dd.p4u1.photowall.core

/** Axis-aligned rectangle in double precision (millimetres or pixels depending on context). */
data class RectD(val left: Double, val top: Double, val width: Double, val height: Double) {
    val right: Double get() = left + width
    val bottom: Double get() = top + height
    val centerX: Double get() = left + width / 2.0
    val centerY: Double get() = top + height / 2.0

    fun union(o: RectD): RectD {
        val l = minOf(left, o.left)
        val t = minOf(top, o.top)
        val r = maxOf(right, o.right)
        val b = maxOf(bottom, o.bottom)
        return RectD(l, t, r - l, b - t)
    }

    fun contains(x: Double, y: Double): Boolean = x >= left && x <= right && y >= top && y <= bottom
}

data class Device(
    val id: String,
    val name: String,
    val platform: String,
    val order: Int,
    val online: Boolean,
    val widthPx: Int,
    val heightPx: Int,
    val widthMm: Double,
    val heightMm: Double,
    val scale: Double,
    val x: Double,
    val y: Double,
    val bezelX: Double,
    val bezelY: Double,
    /** How far the device is physically turned clockwise from upright portrait: 0, 90, 180 or 270. */
    val rotation: Int = 0,
    /** Whether this device plays its part of the chimes (v5); missing means true. */
    val chimes: Boolean = true
)

data class ImageInfo(
    val rev: Long, val width: Int, val height: Int, val port: Int, val url: String,
    /** Host clock (ms) at which frames start the transition to this picture; 0 when unknown. */
    val at: Long = 0L,
    /** `still`, `gif` or `video` (a video's relayed file is its poster JPEG). */
    val kind: String = KIND_STILL,
    /** Length of a video in ms; 0 for pictures. */
    val durationMs: Long = 0L
) {
    val isVideo: Boolean get() = kind == KIND_VIDEO
    val isGif: Boolean get() = kind == KIND_GIF

    /** Same relayed file (the port and the transition time are irrelevant to identity). */
    fun sameFile(o: ImageInfo?): Boolean =
        o != null && rev == o.rev && width == o.width && height == o.height && url == o.url && kind == o.kind

    companion object {
        const val KIND_STILL = "still"
        const val KIND_GIF = "gif"
        const val KIND_VIDEO = "video"

        /** A missing or unknown kind means `still`. */
        fun kindOf(s: String?): String = if (s == KIND_GIF || s == KIND_VIDEO) s else KIND_STILL
    }
}

data class WallState(
    val rev: Long,
    val mode: String,
    val brightness: Double,
    val image: ImageInfo?,
    val devices: List<Device>,
    val view: ViewState = ViewState(),
    val effects: Effects = Effects(),
    /** The host's local-time offset from UTC in minutes. */
    val tzOffsetMin: Int = 0,
    /** Non-null exactly when effects.ball is on. */
    val ball: Ball? = null,
    /** Present when the host streams each device's slice as video (v4). */
    val stream: StreamInfo? = null,
    /** Present on the desktop host only: its sound output for videos. */
    val audio: AudioState? = null,
    /** Present on the desktop host only: screen sharing and the screens it can share. */
    val screen: ScreenState? = null,
    val displays: List<DisplayInfo>? = null,
    /** Host side only: per device id, what the device last reported and its stream numbers. Not decoded by frames. */
    val stats: Map<String, DeviceStats> = emptyMap(),
    /** Host side only: per device id, where the device last connected from. Not decoded by frames. */
    val net: Map<String, NetAddr> = emptyMap(),
    /** Host side: the wall's down direction from the devices' gravity, null when none reports it. */
    val tilt: Vec3? = null,
    /** A camera turn is on: frames show their own front camera (PROTOCOL.md, "Camera turn"); missing means false. */
    val cameras: Boolean = false,
    /** Westminster Quarters (v5); missing means the defaults. */
    val chimes: ChimeSettings = ChimeSettings(),
    /** Non-null exactly when effects.clock is on (v6). */
    val clock: ClockSegment? = null,
    /** Present on the desktop host only: the info pages (v7). Never carries the key itself. */
    val info: InfoState? = null
) {
    fun device(id: String): Device? = devices.firstOrNull { it.id == id }
}

/** A device's network address as the host saw it; [mac] is null when the host cannot look it up. */
data class NetAddr(val ip: String, val mac: String? = null) {
    companion object {
        /** [s] when it is a dotted IPv4 address of another machine, else null (loopback says nothing). */
        fun lan(s: String?): String? {
            val parts = s?.split('.') ?: return null
            if (parts.size != 4) return null
            for (p in parts) {
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' } || p.toInt() > 255) return null
            }
            if (parts[0] == "127" || parts[0] == "0") return null
            return s
        }

        /** A hardware address as six two-digit lowercase hex pairs, or null when [s] is not one. */
        fun mac(s: String?): String? {
            val parts = s?.trim()?.split(':', '-') ?: return null
            if (parts.size != 6) return null
            val sb = StringBuilder()
            for (p in parts) {
                if (p.isEmpty() || p.length > 2 || !p.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                if (sb.isNotEmpty()) sb.append(':')
                sb.append(p.lowercase().padStart(2, '0'))
            }
            val out = sb.toString()
            return if (out == "00:00:00:00:00:00" || out == "ff:ff:ff:ff:ff:ff") null else out
        }
    }
}

data class Hello(
    val id: String,
    val name: String,
    val platform: String,
    val widthPx: Int,
    val heightPx: Int,
    val widthMm: Double,
    val heightMm: Double
)

/** The desktop host's audio controls: on/off and volume 0.0–1.0. */
data class AudioState(val enabled: Boolean = true, val volume: Double = 0.8) {
    fun clamped(): AudioState = AudioState(enabled, if (volume.isNaN()) 0.8 else Limits.clamp(volume, 0.0, 1.0))

    /** ffplay's `-volume` value, 0–100. */
    val percent: Int get() = Math.round(clamped().volume * 100).toInt()
}

object Rotation {
    fun isValid(r: Int): Boolean = r == 0 || r == 90 || r == 180 || r == 270
    /** True for the landscape rotations (90/270). */
    fun isLandscape(r: Int): Boolean = r == 90 || r == 270
    /** The value the `Rotate` control sends: +90, wrapping 270 → 0. */
    fun next(r: Int): Int = if (isValid(r)) (r + 90) % 360 else 0
}

object Mode {
    const val PHOTO = "photo"
    const val ARRANGE = "arrange"
    fun isValid(m: String?): Boolean = m == PHOTO || m == ARRANGE
}

object Limits {
    const val SCALE_MIN = 0.25
    const val SCALE_MAX = 4.0
    const val BEZEL_MIN = 0.0
    const val BEZEL_MAX = 50.0
    const val BRIGHTNESS_MIN = 0.05
    const val BRIGHTNESS_MAX = 1.0
    const val SCALE_STEP = 0.01
    const val BEZEL_STEP = 0.5
    const val BRIGHTNESS_STEP = 0.05
    const val DEFAULT_SCALE = 1.0
    const val DEFAULT_BEZEL_X = 3.0
    const val DEFAULT_BEZEL_Y = 8.0
    const val NEW_DEVICE_GAP_MM = 5.0
    const val SNAP_MM = 2.0
    /** Sanity bound for world coordinates so a hostile client cannot poison geometry with huge values. */
    const val COORD_MAX = 1.0e6

    fun clamp(v: Double, min: Double, max: Double): Double = if (v < min) min else if (v > max) max else v
    fun scale(v: Double) = clamp(v, SCALE_MIN, SCALE_MAX)
    fun bezel(v: Double) = clamp(v, BEZEL_MIN, BEZEL_MAX)
    fun brightness(v: Double) = clamp(v, BRIGHTNESS_MIN, BRIGHTNESS_MAX)
    fun coord(v: Double) = clamp(v, -COORD_MAX, COORD_MAX)

    /** value + delta, rounded to 2 decimals to avoid float drift, clamped. */
    fun step(value: Double, delta: Double, min: Double, max: Double): Double =
        clamp(Math.round((value + delta) * 100.0) / 100.0, min, max)
}

object Palette {
    private val COLORS = intArrayOf(
        0xE6194B, 0x3CB44B, 0x4363D8, 0xF58231, 0x911EB4,
        0x42D4F4, 0xF032E6, 0xBFEF45, 0xFABED4, 0x469990
    )

    /** Opaque ARGB colour for a 1-based order, cycling. */
    fun colorFor(order: Int): Int {
        val n = COLORS.size
        val idx = (((order - 1) % n) + n) % n
        return (0xFF000000.toInt()) or COLORS[idx]
    }
}
