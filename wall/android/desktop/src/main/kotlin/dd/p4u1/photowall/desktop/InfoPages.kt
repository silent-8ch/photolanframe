package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.InfoMath
import dd.p4u1.photowall.core.InfoState
import dd.p4u1.photowall.core.InfoSupport
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The info pages of PROTOCOL.md, "Info pages (v7, desktop host)": one thread keeps the weather and
 * the traffic map fetched and the three pages painted, once for every screen shape on the wall; the
 * device renderers ask [show] what to draw.
 * The API key and the addresses that carry it are never logged.
 */
class InfoPages(
    private val http: InfoHttp = UrlHttp,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val log: (String) -> Unit = {}
) : InfoSupport {
    /**
     * What the pages are made from: the settings, the stored key, the screen of every device
     * (width × height in mm) and whether a device is online.
     */
    class Inputs(val info: InfoState, val key: String, val screens: List<Pair<Double, Double>>, val online: Boolean)

    /** One page, painted once for every screen shape on the wall. */
    class Page(val frames: List<Frame>) {
        /** The painting whose shape is closest to a screen of [w] × [h]. */
        fun pick(w: Int, h: Int): Frame? {
            if (w <= 0 || h <= 0) return frames.firstOrNull()
            val want = Math.log(w.toDouble() / h)
            return frames.minByOrNull { Math.abs(Math.log(it.w.toDouble() / it.h) - want) }
        }
    }

    /**
     * What to draw at one moment: [base] (a page) instead of the normal rendering, or the normal
     * rendering when it is null; then [over] on top at [alpha] (0..256).
     */
    class Show(val base: Page?, val over: Page?, val alpha: Int)

    @Volatile var source: () -> Inputs? = { null }

    /** Told the `weather` and `traffic` statuses after every pass. */
    @Volatile var report: (String, String) -> Unit = { _, _ -> }

    /** Everything [show] needs, replaced as a whole. */
    private class Prepared(
        val everySec: Int, val pageSec: Int, val clock: Page, val weather: Page?, val weatherAt: Long,
        val traffic: Page?, val trafficAt: Long, val trafficKeepMs: Long
    )

    @Volatile private var prepared: Prepared? = null

    /** A page asked for with `showInfo`: on from [start] (host ms) for [pageMs], whatever the schedule says. */
    private class Manual(val kind: Int, val page: Page, val start: Long, val pageMs: Long, val stamp: String)

    @Volatile private var manual: Manual? = null
    @Volatile private var request = InfoMath.PICTURE

    /** `showInfo`: the next pass fetches what [page] needs and puts it on the screens for one page slot. */
    override fun showNow(page: Int) {
        if (page == InfoMath.CLOCK || page == InfoMath.WEATHER || page == InfoMath.TRAFFIC) request = page
    }
    @Volatile private var running = false
    private var thread: Thread? = null

    // all below: only touched inside tick()
    private var last: InfoState? = null
    private var lastKey = ""
    private var clockFrame: Page? = null
    private var clockStamp = ""
    private var weather: Weather? = null
    private var weatherAt = 0L
    private var weatherTriedAt = NEVER
    private var weatherFailed = false
    private var weatherFrame: Page? = null
    private var weatherStamp = ""
    private var points: Nws.Points? = null
    private var session: TileSession? = null
    private var map: TrafficMap? = null
    private var mapAt = 0L
    private var trafficFrame: Page? = null
    private var trafficStamp = ""
    private var trafficTriedFor = NEVER
    private var trafficFailed = false
    private var trafficWorked = false

    /** Takes its settings from [server] and reports its statuses to it. */
    fun bind(server: HostServer) {
        source = {
            val st = server.snapshot()
            st.info?.let { Inputs(
                    it, server.infoKey(),
                    st.devices.map { d -> Geometry.effectiveWidth(d) to Geometry.effectiveHeight(d) },
                    st.devices.any { d -> d.online }
                )
             }
        }
        report = { weather, traffic -> server.setInfoStatus(weather, traffic) }
    }

    fun start() {
        if (running) return
        running = true
        thread = HostServer.daemon("pw-info") {
            while (running) {
                try {
                    tick()
                } catch (e: InterruptedException) {
                    break
                } catch (e: Throwable) {
                    log("info pages: ${e.javaClass.simpleName}")
                }
                Thread.sleep(TICK_MS)
            }
        }
    }

    fun close() {
        running = false
        thread?.interrupt()
        thread = null
        prepared = null
        manual = null
        request = InfoMath.PICTURE
    }

    /** What the devices show at wall time [w] (ms), or null for the normal rendering alone. */
    fun show(w: Double): Show? {
        val m = manual
        if (m != null) {
            // fades in over the picture, stays for its slot, and the picture fades back in
            val c = w - m.start
            if (c >= 0.0 && c < m.pageMs) {
                val a = (c / InfoMath.FADE_MS * 256).toInt().coerceIn(0, 256)
                return if (a >= 256) Show(m.page, null, 256) else Show(null, m.page, a)
            }
            if (c >= m.pageMs && c < m.pageMs + InfoMath.FADE_MS) {
                return Show(null, m.page, 256 - ((c - m.pageMs) / InfoMath.FADE_MS * 256).toInt().coerceIn(0, 256))
            }
        }
        val p = prepared ?: return null
        val start = InfoMath.cycleStart(w, p.everySec).toLong()
        val weather = p.weather?.takeIf { w - p.weatherAt <= KEEP_WEATHER_MS }
        // the map of a cycle is the one that was there when it began, so the pages never change under way
        val traffic = p.traffic?.takeIf { p.trafficAt <= start && start - p.trafficAt <= p.trafficKeepMs }
        val s = InfoMath.schedule(w, true, p.everySec, p.pageSec, weather != null, traffic != null)
        if (s.top == InfoMath.PICTURE && s.under == InfoMath.PICTURE) return null
        fun frame(page: Int): Page? = when (page) {
            InfoMath.CLOCK -> p.clock
            InfoMath.WEATHER -> weather
            InfoMath.TRAFFIC -> traffic
            else -> null
        }
        val a = (s.alpha * 256).toInt().coerceIn(0, 256)
        return when {
            s.top == InfoMath.PICTURE -> Show(null, frame(s.under), 256 - a) // the picture fading back in
            a >= 256 -> Show(frame(s.top), null, 256)
            s.under == InfoMath.PICTURE -> Show(null, frame(s.top), a)
            else -> Show(frame(s.under), frame(s.top), a)
        }
    }

    /** One pass: paint the clock, fetch what is due, paint what changed, report the statuses. */
    @Synchronized
    fun tick() {
        val inp = try {
            source()
        } catch (e: Exception) {
            null
        }
        if (inp == null) {
            prepared = null
            manual = null
            return
        }
        val now = clock()
        val info = inp.info
        val old = last
        if (old == null || InfoMath.weatherSource(old, info)) {
            weather = null; weatherFrame = null; weatherStamp = ""; points = null
            weatherTriedAt = NEVER; weatherFailed = false
        }
        if (old == null || InfoMath.trafficSource(old, info) || lastKey != inp.key) {
            map = null; trafficFrame = null; trafficStamp = ""
            trafficTriedFor = NEVER; trafficFailed = false; trafficWorked = false
        }
        if (lastKey != inp.key) session = null
        last = info
        lastKey = inp.key

        val lat = info.lat
        val lon = info.lon
        // one painting per screen shape; the map is fetched once, large enough for every one of them
        val sizes = inp.screens.filter { it.first > 0.0 && it.second > 0.0 }
            .map { InfoPainter.size(it.first, it.second) }.distinct().takeIf { it.isNotEmpty() }
        val sizeKey = sizes?.joinToString(",") { "${it.first}x${it.second}" } ?: ""
        val every = info.everySec * 1000L
        if (weather != null && now - weatherAt > KEEP_WEATHER_MS) weather = null
        val mapEvery = info.mapEverySec * 1000L
        // a map that could not be renewed is shown for one more cycle, then dropped
        if (map != null && now - mapAt > mapEvery + 2 * every) map = null

        if (!info.on) {
            // nothing is shown and nothing is fetched; the last weather stays good for its three hours
            prepared = null
            clockFrame = null; clockStamp = ""
            report(InfoMath.OFF, InfoMath.OFF)
            serve(inp, sizes, sizeKey)
            return
        }

        // ---- the clock first, so a slow fetch below never holds up the minute
        if (sizes != null) {
            val stamp = "$sizeKey|${Math.floorDiv(now, 60_000L)}|${zone().id}"
            if (stamp != clockStamp || clockFrame == null) {
                val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zone())
                clockFrame = Page(sizes.map { Pic.toFrame(InfoPainter.clock(it.first, it.second, t)) })
                clockStamp = stamp
            }
            publish(info)
        } else {
            prepared = null
        }

        // ---- weather: every 15 minutes while on
        if (lat != null && lon != null && (weatherTriedAt == NEVER || now - weatherTriedAt >= WEATHER_EVERY_MS)) {
            weatherTriedAt = now
            try {
                val (p, w) = Nws.fetch(http, lat, lon, points)
                points = p
                weather = w
                weatherAt = now
                weatherFailed = false
            } catch (e: Exception) {
                points = null
                weatherFailed = true
                log("info pages: weather failed: ${reason(e)}")
            }
        }

        // ---- traffic: in the minute before the pages start, while a device is online, and only when
        // the map would be `mapEverySec` old by then (so a short cycle does not mean many fetches)
        val next = (Math.floorDiv(now, every) + 1) * every
        if (lat != null && lon != null && inp.key.isNotEmpty() && sizes != null && inp.online &&
            next - now <= TRAFFIC_LEAD_MS && trafficTriedFor != next && (map == null || next - mapAt >= mapEvery)
        ) {
            trafficTriedFor = next
            try {
                val s = MapTiles.session(http, inp.key, session, now)
                session = s
                map = MapTiles.fetch(http, inp.key, s, lat, lon, info.zoom, sizes.maxOf { it.first }, sizes.maxOf { it.second })
                mapAt = now
                trafficFailed = false
                trafficWorked = true
            } catch (e: Exception) {
                // a refused request may mean the session is no longer accepted: the next cycle makes a new one
                if (e is InfoException && e.status in 400..499) session = null
                trafficFailed = true
                log("info pages: traffic map failed: ${reason(e)}")
            }
        }

        // ---- paint what changed
        if (sizes != null) {
            val w = weather
            if (w == null) {
                weatherFrame = null; weatherStamp = ""
            } else {
                val stamp = "$sizeKey|$weatherAt"
                if (stamp != weatherStamp || weatherFrame == null) {
                    weatherFrame = Page(sizes.map { Pic.toFrame(InfoPainter.weather(it.first, it.second, w)) })
                    weatherStamp = stamp
                }
            }
            val m = map
            if (m == null) {
                trafficFrame = null; trafficStamp = ""
            } else {
                val stamp = "$sizeKey|$mapAt"
                if (stamp != trafficStamp || trafficFrame == null) {
                    trafficFrame = Page(sizes.map { Pic.toFrame(InfoPainter.traffic(it.first, it.second, m)) })
                    trafficStamp = stamp
                }
            }
            publish(info)
        }

        serve(inp, sizes, sizeKey)

        val located = lat != null && lon != null
        report(
            if (!located) InfoMath.OFF else if (weather != null) InfoMath.OK else if (weatherFailed) InfoMath.FAILED else InfoMath.WAITING,
            when {
                !located || inp.key.isEmpty() -> InfoMath.OFF
                map != null -> InfoMath.OK
                trafficFailed -> InfoMath.FAILED
                trafficWorked -> InfoMath.OK
                else -> InfoMath.WAITING
            }
        )
    }

    /**
     * `showInfo`: puts the page asked for on the screens, fetching the weather if there is none and
     * always a fresh traffic map. Works while the pages are off. A page that cannot be made is not shown.
     */
    private fun serve(inp: Inputs, sizes: List<Pair<Int, Int>>?, sizeKey: String) {
        val kind = request
        request = InfoMath.PICTURE
        val info = inp.info
        val lat = info.lat
        val lon = info.lon
        val pageMs = info.pageSec * 1000L
        if (kind == InfoMath.PICTURE) {
            // a clock that is on keeps its minute, and every page follows the screens
            val m = manual ?: return
            val now = clock()
            if (now >= m.start + m.pageMs + InfoMath.FADE_MS) {
                manual = null
            } else if (sizes != null && m.kind == InfoMath.CLOCK) {
                val stamp = clockStampOf(sizeKey, now)
                if (stamp != m.stamp) manual = Manual(m.kind, clockPage(sizes, now), m.start, m.pageMs, stamp)
            }
            return
        }
        if (sizes == null) return
        when (kind) {
            InfoMath.CLOCK -> {
                val now = clock()
                manual = Manual(kind, clockPage(sizes, now), now, pageMs, clockStampOf(sizeKey, now))
            }
            InfoMath.WEATHER -> {
                if (weather == null && lat != null && lon != null) {
                    try {
                        val (p, w) = Nws.fetch(http, lat, lon, points)
                        points = p
                        weather = w
                        weatherAt = clock()
                        weatherFailed = false
                    } catch (e: Exception) {
                        points = null
                        log("info pages: weather failed: ${reason(e)}")
                    }
                }
                val w = weather
                if (w == null) {
                    log("info pages: no weather to show")
                    return
                }
                manual = Manual(kind, Page(sizes.map { Pic.toFrame(InfoPainter.weather(it.first, it.second, w)) }), clock(), pageMs, "")
            }
            InfoMath.TRAFFIC -> {
                if (lat != null && lon != null && inp.key.isNotEmpty()) {
                    try {
                        val s = MapTiles.session(http, inp.key, session, clock())
                        session = s
                        // also the map of the cycles that follow, until it is `mapEverySec` old
                        map = MapTiles.fetch(http, inp.key, s, lat, lon, info.zoom, sizes.maxOf { it.first }, sizes.maxOf { it.second })
                        mapAt = clock()
                        trafficFailed = false
                        trafficWorked = true
                    } catch (e: Exception) {
                        if (e is InfoException && e.status in 400..499) session = null
                        log("info pages: traffic map failed: ${reason(e)}")
                    }
                }
                val shown = map // the last one fetched, if this fetch failed
                if (shown == null) {
                    log("info pages: no traffic map to show")
                    return
                }
                manual = Manual(kind, Page(sizes.map { Pic.toFrame(InfoPainter.traffic(it.first, it.second, shown)) }), clock(), pageMs, "")
            }
        }
    }

    private fun clockStampOf(sizeKey: String, now: Long): String = "$sizeKey|${Math.floorDiv(now, 60_000L)}|${zone().id}"

    private fun clockPage(sizes: List<Pair<Int, Int>>, now: Long): Page {
        val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), zone())
        return Page(sizes.map { Pic.toFrame(InfoPainter.clock(it.first, it.second, t)) })
    }

    private fun publish(info: InfoState) {
        val c = clockFrame
        prepared = if (c == null) null else Prepared(
            info.everySec, info.pageSec, c, weatherFrame, weatherAt,
            trafficFrame, mapAt, (info.mapEverySec + info.everySec) * 1000L
        )
    }

    /** Why a fetch failed, without anything of the request in it. */
    private fun reason(e: Exception): String = if (e is InfoException) e.message ?: "failed" else e.javaClass.simpleName

    companion object {
        const val TICK_MS = 250L
        const val WEATHER_EVERY_MS = 15L * 60 * 1000
        const val KEEP_WEATHER_MS = 3L * 3600 * 1000
        const val TRAFFIC_LEAD_MS = 60_000L
        private const val NEVER = Long.MIN_VALUE
    }
}
