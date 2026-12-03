package dd.p4u1.photowall.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** "Screen sharing (desktop host)": a live region of one of the host computer's screens. */
data class ScreenState(
    val active: Boolean = false,
    /** Index in ffmpeg avfoundation order ("Capture screen N"). */
    val display: Int = 0,
    val x: Int = 0, val y: Int = 0, val w: Int = 1280, val h: Int = 720,
    val fps: Int = 30
)

data class DisplayInfo(val index: Int, val w: Int, val h: Int, val name: String)

/** Provided only by the desktop host; a host without it has no `screen` in state and ignores `setScreen`. */
interface ScreenSupport {
    /** The host's screens with their pixel sizes (cheap: called for every state broadcast). */
    fun displays(): List<DisplayInfo>

    /** A current screenshot JPEG of [display], ≤ 1600 px wide, or null if it cannot be taken. */
    fun screenshot(display: Int): File?
}

object ScreenMath {
    const val MIN_SIDE = 64
    const val MIN_FPS = 5
    const val MAX_FPS = 60
    const val SHOT_MAX_WIDTH = 1600

    /**
     * Clamps the rectangle to its display (minimum 64 × 64) and fps to 5–60. An unknown display
     * falls back to the first one; with no displays known only the minimum size and fps are enforced.
     */
    fun clamp(s: ScreenState, displays: List<DisplayInfo>): ScreenState {
        val fps = s.fps.coerceIn(MIN_FPS, MAX_FPS)
        val d = displays.firstOrNull { it.index == s.display } ?: displays.firstOrNull()
            ?: return s.copy(x = maxOf(0, s.x), y = maxOf(0, s.y), w = maxOf(MIN_SIDE, s.w), h = maxOf(MIN_SIDE, s.h), fps = fps)
        val dw = maxOf(MIN_SIDE, d.w)
        val dh = maxOf(MIN_SIDE, d.h)
        val w = s.w.coerceIn(MIN_SIDE, dw)
        val h = s.h.coerceIn(MIN_SIDE, dh)
        val x = s.x.coerceIn(0, dw - w)
        val y = s.y.coerceIn(0, dh - h)
        return ScreenState(s.active, d.index, x, y, w, h, fps)
    }

    /** [base] with the valid fields of a `setScreen` message applied (not yet clamped). */
    fun patch(base: ScreenState, o: JSONObject): ScreenState = ScreenState(
        (o.opt("active") as? Boolean) ?: base.active,
        Protocol.int(o, "display") ?: base.display,
        Protocol.int(o, "x") ?: base.x,
        Protocol.int(o, "y") ?: base.y,
        Protocol.int(o, "w") ?: base.w,
        Protocol.int(o, "h") ?: base.h,
        Protocol.int(o, "fps") ?: base.fps
    )

    fun toJson(s: ScreenState): JSONObject = JSONObject().put("active", s.active).put("display", s.display)
        .put("x", s.x).put("y", s.y).put("w", s.w).put("h", s.h).put("fps", s.fps)

    fun displaysToJson(list: List<DisplayInfo>): JSONArray {
        val arr = JSONArray()
        for (d in list) arr.put(JSONObject().put("index", d.index).put("w", d.w).put("h", d.h).put("name", d.name))
        return arr
    }

    fun decodeDisplays(arr: JSONArray?): List<DisplayInfo>? {
        if (arr == null) return null
        val out = ArrayList<DisplayInfo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(DisplayInfo(Protocol.int(o, "index") ?: continue, Protocol.int(o, "w") ?: 0, Protocol.int(o, "h") ?: 0, Protocol.str(o, "name") ?: ""))
        }
        return out
    }

    /** `/screen/<display>.jpg` → display index; anything else → null. */
    fun parseShotPath(path: String): Int? {
        val prefix = "/screen/"
        val suffix = ".jpg"
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return null
        val digits = path.substring(prefix.length, path.length - suffix.length)
        if (digits.isEmpty() || digits.length > 2) return null
        for (ch in digits) if (ch < '0' || ch > '9') return null
        return digits.toInt()
    }

    /** `seekVideo`: the new image.at so that [positionMs] (clamped to 0…durationMs) plays at hostNow + lead. */
    fun seekAt(hostNowMs: Long, positionMs: Double, durationMs: Long): Long {
        val p = Limits.clamp(if (positionMs.isNaN()) 0.0 else positionMs, 0.0, maxOf(0L, durationMs).toDouble())
        return hostNowMs + StreamProtocol.LEAD_MS - Math.round(p)
    }
}
