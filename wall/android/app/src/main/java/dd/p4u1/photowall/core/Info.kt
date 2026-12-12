package dd.p4u1.photowall.core

import org.json.JSONObject

/** "Info pages (v7, desktop host)": the clock, weather and traffic pages the desktop host shows now and then. */
data class InfoState(
    val on: Boolean = false,
    val everySec: Int = InfoMath.DEFAULT_EVERY_SEC,
    val pageSec: Int = InfoMath.DEFAULT_PAGE_SEC,
    /** Null = not set. */
    val lat: Double? = null,
    val lon: Double? = null,
    val zoom: Int = InfoMath.DEFAULT_ZOOM,
    /** The Google Maps API key ("" = none). Never part of `state`; blank in every snapshot. */
    val key: String = "",
    val weather: String = InfoMath.OFF,
    val traffic: String = InfoMath.OFF,
    /** Set instead of [key] where the key itself is not carried (snapshots, a decoded `state`). */
    val keyStored: Boolean = false,
    /** How old the traffic map may get before it is fetched again, in seconds. */
    val mapEverySec: Int = InfoMath.DEFAULT_MAP_EVERY_SEC
) {
    val hasKey: Boolean get() = keyStored || key.isNotEmpty()
    val located: Boolean get() = lat != null && lon != null
}

/** Provided only by the desktop host; a host without it has no `info` in state and ignores `setInfo`. */
interface InfoSupport {
    /** `showInfo`: show [page] ([InfoMath.CLOCK], [InfoMath.WEATHER] or [InfoMath.TRAFFIC]) now, for one page slot. */
    fun showNow(page: Int) {}
}

/** What to draw at one moment: [top] at [alpha] over [under]; each is a page or [InfoMath.PICTURE]. */
data class InfoShow(val top: Int, val under: Int, val alpha: Double)

object InfoMath {
    const val MIN_EVERY_SEC = 60
    const val MAX_EVERY_SEC = 86_400
    const val DEFAULT_EVERY_SEC = 300
    const val DEFAULT_MAP_EVERY_SEC = 1200
    const val MIN_PAGE_SEC = 5
    const val MAX_PAGE_SEC = 300
    const val DEFAULT_PAGE_SEC = 20
    const val MIN_ZOOM = 3
    const val MAX_ZOOM = 18
    const val DEFAULT_ZOOM = 12
    const val MAX_KEY_LENGTH = 128

    const val OFF = "off"
    const val WAITING = "waiting"
    const val OK = "ok"
    const val FAILED = "failed"

    /** The normal rendering (the slideshow picture). */
    const val PICTURE = -1
    const val CLOCK = 0
    const val WEATHER = 1
    const val TRAFFIC = 2

    /** The page a `showInfo` message names, or null. */
    fun pageOf(name: String?): Int? = when (name) {
        "clock" -> CLOCK
        "weather" -> WEATHER
        "traffic" -> TRAFFIC
        else -> null
    }

    /** Cross-fade length in ms. */
    const val FADE_MS = 1000.0

    private val PICTURE_ONLY = InfoShow(PICTURE, PICTURE, 1.0)

    fun isStatus(s: String?): Boolean = s == OFF || s == WAITING || s == OK || s == FAILED

    /** A usable key: at most 128 characters from `A-Z a-z 0-9 _ -` ("" removes the stored one). */
    fun isKey(s: String): Boolean {
        if (s.length > MAX_KEY_LENGTH) return false
        for (ch in s) {
            val ok = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '_' || ch == '-'
            if (!ok) return false
        }
        return true
    }

    /** `lat`/`lon`: a number sets it, an explicit null clears it, anything else leaves [base]. */
    private fun coordinate(o: JSONObject, name: String, base: Double?): Double? {
        if (!o.has(name)) return base
        if (o.isNull(name)) return null
        return Protocol.num(o, name) ?: base
    }

    private fun rounded(o: JSONObject, name: String, base: Int, min: Int, max: Int): Int {
        val v = Protocol.num(o, name) ?: return base
        return Math.round(Limits.clamp(v, min.toDouble(), max.toDouble())).toInt()
    }

    /** [base] with the valid fields of a `setInfo` message applied; a field of the wrong type is ignored. */
    fun patch(base: InfoState, o: JSONObject): InfoState {
        val key = Protocol.str(o, "key")?.takeIf { isKey(it) }
        return base.copy(
            on = (o.opt("on") as? Boolean) ?: base.on,
            everySec = rounded(o, "everySec", base.everySec, MIN_EVERY_SEC, MAX_EVERY_SEC),
            pageSec = rounded(o, "pageSec", base.pageSec, MIN_PAGE_SEC, MAX_PAGE_SEC),
            mapEverySec = rounded(o, "mapEverySec", base.mapEverySec, MIN_EVERY_SEC, MAX_EVERY_SEC),
            lat = coordinate(o, "lat", base.lat),
            lon = coordinate(o, "lon", base.lon),
            zoom = rounded(o, "zoom", base.zoom, MIN_ZOOM, MAX_ZOOM),
            key = key ?: base.key
        )
    }

    /** Numbers into their ranges, an unusable key dropped, and the statuses made to fit the settings. */
    fun clamp(s: InfoState): InfoState {
        val lat = s.lat?.takeIf { !it.isNaN() && !it.isInfinite() }?.let { Limits.clamp(it, -90.0, 90.0) }
        val lon = s.lon?.takeIf { !it.isNaN() && !it.isInfinite() }?.let { Limits.clamp(it, -180.0, 180.0) }
        return settle(
            s.copy(
                everySec = s.everySec.coerceIn(MIN_EVERY_SEC, MAX_EVERY_SEC),
                pageSec = s.pageSec.coerceIn(MIN_PAGE_SEC, MAX_PAGE_SEC),
                mapEverySec = s.mapEverySec.coerceIn(MIN_EVERY_SEC, MAX_EVERY_SEC),
                lat = lat, lon = lon,
                zoom = s.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM),
                key = if (isKey(s.key)) s.key else ""
            )
        )
    }

    /**
     * `weather`/`traffic` are `off` exactly when they cannot be shown (info off, no location, or for
     * traffic no key); a status that can no longer be `off` becomes `waiting`.
     */
    fun settle(s: InfoState): InfoState {
        val weatherOff = !s.on || !s.located
        val trafficOff = weatherOff || !s.hasKey
        return s.copy(weather = status(s.weather, weatherOff), traffic = status(s.traffic, trafficOff))
    }

    private fun status(current: String, off: Boolean): String =
        if (off) OFF else if (current == OFF || !isStatus(current)) WAITING else current

    /** What a fetch depends on changed between [a] and [b], so what was fetched for [a] no longer counts. */
    fun weatherSource(a: InfoState, b: InfoState): Boolean = a.lat != b.lat || a.lon != b.lon

    fun trafficSource(a: InfoState, b: InfoState): Boolean =
        weatherSource(a, b) || a.zoom != b.zoom || a.key != b.key

    private fun settingsJson(s: InfoState): JSONObject = JSONObject().put("on", s.on)
        .put("everySec", s.everySec).put("pageSec", s.pageSec).put("mapEverySec", s.mapEverySec)
        .put("lat", s.lat ?: JSONObject.NULL).put("lon", s.lon ?: JSONObject.NULL).put("zoom", s.zoom)

    /** The `info` object of `state`: never the key, only whether one is stored. */
    fun toJson(s: InfoState): JSONObject = settingsJson(s).put("hasKey", s.hasKey)
        .put("weather", s.weather).put("traffic", s.traffic)

    /** What the host keeps on disk: the settings and the key, not the statuses. */
    fun toPersistJson(s: InfoState): JSONObject = settingsJson(s).put("key", s.key)

    /** Restores [toPersistJson] output; missing or invalid means the defaults. */
    fun restore(o: JSONObject?): InfoState = clamp(if (o == null) InfoState() else patch(InfoState(), o))

    /** The `info` of a received `state` (null when the host has none). The key is never in it. */
    fun decode(o: JSONObject?): InfoState? {
        if (o == null) return null
        val s = patch(InfoState(), o).copy(key = "", keyStored = o.opt("hasKey") == true)
        val c = clamp(s)
        return c.copy(
            weather = Protocol.str(o, "weather")?.takeIf { isStatus(it) } ?: c.weather,
            traffic = Protocol.str(o, "traffic")?.takeIf { isStatus(it) } ?: c.traffic
        )
    }

    /** Start (host ms) of the cycle [wallMs] is in. */
    fun cycleStart(wallMs: Double, everySec: Int): Double {
        val e = everySec.coerceIn(MIN_EVERY_SEC, MAX_EVERY_SEC) * 1000.0
        return Math.floor(wallMs / e) * e
    }

    /**
     * The schedule of PROTOCOL.md: at host time [wallMs] the pages are the clock, then the weather and
     * the traffic map if they have data, each for `pageSec` from every multiple of `everySec`. A page
     * fades in over the first second of its slot on top of what was there before, and the picture fades
     * back in over the first second after the last page's slot.
     */
    fun schedule(
        wallMs: Double, on: Boolean, everySec: Int, pageSec: Int, hasWeather: Boolean, hasTraffic: Boolean
    ): InfoShow {
        if (!on || wallMs.isNaN() || wallMs.isInfinite()) return PICTURE_ONLY
        val p = pageSec.coerceIn(MIN_PAGE_SEC, MAX_PAGE_SEC) * 1000.0
        val c = wallMs - cycleStart(wallMs, everySec) // floored, so never negative
        val count = 1 + (if (hasWeather) 1 else 0) + (if (hasTraffic) 1 else 0)
        val i = Math.floor(c / p).toInt()
        if (i > count) return PICTURE_ONLY
        val alpha = Limits.clamp((c - i * p) / FADE_MS, 0.0, 1.0)
        if (i == count) return if (alpha >= 1.0) PICTURE_ONLY else InfoShow(PICTURE, page(count - 1, hasWeather), alpha)
        return InfoShow(page(i, hasWeather), if (i == 0) PICTURE else page(i - 1, hasWeather), alpha)
    }

    /** The [i]th page shown: a page without data is left out and the ones after it move up. */
    private fun page(i: Int, hasWeather: Boolean): Int = when (i) {
        0 -> CLOCK
        1 -> if (hasWeather) WEATHER else TRAFFIC
        else -> TRAFFIC
    }
}
