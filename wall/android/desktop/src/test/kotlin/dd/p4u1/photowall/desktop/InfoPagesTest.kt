package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.InfoMath
import dd.p4u1.photowall.core.InfoState
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.ScreenState
import dd.p4u1.photowall.core.WallState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.imageio.ImageIO

/** PROTOCOL.md, "Info pages (v7, desktop host)": data, painting and what the renderers draw. No network. */
class InfoPagesTest {
    private val utc = ZoneId.of("UTC")
    private val key = "TEST_KEY-abc123"

    // ---------------------------------------------------------------- sample replies

    private val pointsJson = """{"properties":{
        "forecast":"https://api.weather.gov/gridpoints/BOU/62,61/forecast",
        "forecastHourly":"https://api.weather.gov/gridpoints/BOU/62,61/forecast/hourly",
        "relativeLocation":{"properties":{"city":"Denver","state":"CO"}}}}"""

    private val forecastJson = """{"properties":{"periods":[
        {"name":"Today","isDaytime":true,"temperature":48,"temperatureUnit":"F","shortForecast":"Sunny"},
        {"name":"Tonight","isDaytime":false,"temperature":25,"temperatureUnit":"F","shortForecast":"Mostly Clear"},
        {"name":"Friday","isDaytime":true,"temperature":52,"temperatureUnit":"F","shortForecast":"Partly Sunny"},
        {"name":"Friday Night","isDaytime":false,"temperature":28,"temperatureUnit":"F","shortForecast":"Cloudy"},
        {"name":"Saturday","isDaytime":true,"temperature":39,"temperatureUnit":"F","shortForecast":"Chance Snow Showers"},
        {"name":"Saturday Night","isDaytime":false,"temperature":18,"temperatureUnit":"F","shortForecast":"Snow"},
        {"name":"Sunday","isDaytime":true,"temperature":10,"temperatureUnit":"C","shortForecast":"Sunny"}]}}"""

    private val hourlyJson = """{"properties":{"periods":[
        {"name":"","isDaytime":true,"temperature":44,"temperatureUnit":"F","shortForecast":"Mostly Sunny"},
        {"name":"","isDaytime":true,"temperature":46,"temperatureUnit":"F","shortForecast":"Sunny"}]}}"""

    private fun sessionJson(expirySec: Long) =
        """{"session":"SESSION+token/1","expiry":"$expirySec","tileWidth":512,"tileHeight":512,"imageFormat":"png"}"""

    private val tilePng: ByteArray = ByteArrayOutputStream().also {
        val img = BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(0x40, 0x90, 0x50)
        g.fillRect(0, 0, 512, 512)
        g.dispose()
        ImageIO.write(img, "png", it)
    }.toByteArray()

    private class Request(val method: String, val url: String, val headers: Map<String, String>, val body: ByteArray?)

    /** Answers like the two services and remembers every request. */
    private inner class FakeHttp : InfoHttp {
        val requests = ArrayList<Request>()
        var weatherDown = false
        var googleStatus = 200
        var expirySec = 0L

        override fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpReply {
            requests.add(Request(method, url, headers, body))
            fun ok(s: String) = HttpReply(200, s.toByteArray(Charsets.UTF_8))
            return when {
                url.startsWith("https://api.weather.gov/") -> when {
                    weatherDown -> throw IOException("connect failed to $url")
                    url.contains("/points/") -> ok(pointsJson)
                    url.endsWith("/forecast/hourly") -> ok(hourlyJson)
                    url.endsWith("/forecast") -> ok(forecastJson)
                    else -> HttpReply(404, ByteArray(0))
                }
                googleStatus != 200 -> HttpReply(googleStatus, "denied for $url".toByteArray())
                url.contains("/v1/createSession") -> ok(sessionJson(expirySec))
                url.contains("/v1/2dtiles/") -> HttpReply(200, tilePng)
                url.contains("/tile/v1/viewport") -> ok("""{"copyright":"Map data ©2026 Google","maxZoomRects":[]}""")
                else -> HttpReply(404, ByteArray(0))
            }
        }

        fun count(part: String) = requests.count { it.url.contains(part) }
        fun google() = requests.count { it.url.startsWith("https://tile.googleapis.com/") }
    }

    // ---------------------------------------------------------------- weather

    @Test fun nwsPointsAndForecastParsing() {
        assertEquals("https://api.weather.gov/points/39.7392,-104.9903", Nws.pointsUrl(39.73921, -104.99029))
        assertEquals("https://api.weather.gov/points/40.0000,-105.5000", Nws.pointsUrl(40.0, -105.5))
        val p = Nws.parsePoints(pointsJson)!!
        assertEquals("https://api.weather.gov/gridpoints/BOU/62,61/forecast", p.forecast)
        assertEquals("https://api.weather.gov/gridpoints/BOU/62,61/forecast/hourly", p.hourly)
        assertEquals("Denver, CO", p.place)
        // a reply pointing anywhere else is not followed
        assertNull(Nws.parsePoints(pointsJson.replace("https://api.weather.gov/gridpoints/BOU/62,61/forecast/hourly", "https://evil.example/x")))
        assertNull(Nws.parsePoints("{}"))
        assertNull(Nws.parsePoints("not json"))

        val w = Nws.parse(p.place, forecastJson, hourlyJson)!!
        assertEquals("Denver, CO", w.place)
        assertEquals(44, w.temp) // "now" is the first hourly period
        assertEquals("Mostly Sunny", w.conditions)
        assertEquals(48, w.high)
        assertEquals(25, w.low)
        assertEquals(listOf("Friday", "Saturday", "Sunday"), w.days.map { it.name })
        assertEquals(listOf("Partly Sunny", "Chance Snow Showers", "Sunny"), w.days.map { it.conditions })
        assertEquals(listOf(52, 39, 50), w.days.map { it.high }) // 10 °C is 50 °F
        assertEquals(listOf(28, 18, null), w.days.map { it.low })
    }

    @Test fun nwsForecastStartingAtNight() {
        val evening = """{"properties":{"periods":[
            {"name":"Tonight","isDaytime":false,"temperature":25,"shortForecast":"Clear"},
            {"name":"Friday","isDaytime":true,"temperature":52,"shortForecast":"Sunny"},
            {"name":"Friday Night","isDaytime":false,"temperature":28,"shortForecast":"Cloudy"}]}}"""
        val w = Nws.parse("", evening, "{}")!!
        assertNull(w.high)
        assertEquals(25, w.low)
        assertEquals(25, w.temp) // no hourly data: the first period stands in
        assertEquals("Clear", w.conditions)
        assertEquals(1, w.days.size)
        assertEquals(52, w.days[0].high)
        assertEquals(28, w.days[0].low)
        assertNull(Nws.parse("", "{}", "junk"))
    }

    @Test fun nwsRequestsCarryOnlyTheAgreedHeaders() {
        val http = FakeHttp()
        val (points, weather) = Nws.fetch(http, 39.7392, -104.9903, null)
        assertEquals(44, weather.temp)
        assertEquals(3, http.requests.size)
        for (r in http.requests) {
            assertEquals("GET", r.method)
            assertTrue(r.url.startsWith("https://api.weather.gov/"))
            assertEquals("photowall-host", r.headers["User-Agent"])
            assertEquals(setOf("User-Agent", "Accept"), r.headers.keys)
        }
        // the forecast addresses of a point are remembered
        Nws.fetch(http, 39.7392, -104.9903, points)
        assertEquals(5, http.requests.size)
        assertEquals(1, http.count("/points/"))
    }

    // ---------------------------------------------------------------- map tiles

    @Test fun tileMaths() {
        // zoom 3 with 512 px tiles: the world is 4096 px; a 1280 x 720 page centred on (0, 0) spans x 1408–2688, y 1688–2408
        val c = MapTiles.cover(0.0, 0.0, 3, 1280, 720, 512)
        assertEquals(8, c.tiles.size)
        assertEquals(MapTile(3, 2, 3, -384, -152), c.tiles.first())
        assertEquals(MapTile(3, 5, 4, 1152, 360), c.tiles.last())
        assertEquals(setOf(2, 3, 4, 5), c.tiles.map { it.x }.toSet())
        assertEquals(setOf(3, 4), c.tiles.map { it.y }.toSet())
        assertEquals(-56.25, c.west, 1e-9)
        assertEquals(56.25, c.east, 1e-9)
        assertTrue(c.north > 0 && c.north < 35)
        assertEquals(-c.north, c.south, 1e-9)
        // every page pixel is under a tile
        for (t in c.tiles) assertTrue(t.dx > -512 && t.dx < 1280 && t.dy > -512 && t.dy < 720)
        assertTrue(c.tiles.minOf { it.dx } <= 0 && c.tiles.maxOf { it.dx } + 512 >= 1280)
        assertTrue(c.tiles.minOf { it.dy } <= 0 && c.tiles.maxOf { it.dy } + 512 >= 720)

        // Denver at zoom 12 with 256 px tiles is on tile 853/1554
        val d = MapTiles.cover(39.7392, -104.9903, 12, 2, 2, 256)
        assertTrue(d.tiles.any { it.x == 853 && it.y == 1554 })
        assertEquals(39.7392, (d.north + d.south) / 2, 0.001)
        assertEquals(-104.9903, (d.east + d.west) / 2, 0.001)

        // across the date line the columns wrap; past the pole there are no tiles
        val wrap = MapTiles.cover(0.0, 179.9, 3, 1280, 720, 512)
        assertTrue(wrap.tiles.all { it.x in 0..7 })
        assertTrue(wrap.tiles.any { it.x == 0 } && wrap.tiles.any { it.x == 7 })
        val polar = MapTiles.cover(85.0, 0.0, 3, 1280, 1280, 512)
        assertTrue(polar.tiles.all { it.y in 0..7 })
        assertTrue(polar.tiles.isNotEmpty())
        assertEquals(40.0, MapTiles.latOf(MapTiles.worldY(40.0, 4096.0), 4096.0), 1e-9)
    }

    @Test fun sessionParsingAndUrls() {
        val s = MapTiles.parseSession(sessionJson(1_800_000_000L))!!
        assertEquals("SESSION+token/1", s.token)
        assertEquals(1_800_000_000L, s.expirySec)
        assertEquals(512, s.tileSize)
        assertNull(MapTiles.parseSession("""{"session":"x","expiry":"soon","tileWidth":256}"""))
        assertNull(MapTiles.parseSession("""{"expiry":"1","tileWidth":256}"""))
        assertNull(MapTiles.parseSession("<html>"))
        // usable until a day before its expiry
        val day = 24L * 3600 * 1000
        assertTrue(MapTiles.usable(s, 1_800_000_000_000L - day - 1))
        assertFalse(MapTiles.usable(s, 1_800_000_000_000L - day))
        assertFalse(MapTiles.usable(null, 0))

        assertEquals("https://tile.googleapis.com/v1/createSession?key=$key", MapTiles.sessionUrl(key))
        assertEquals(
            "https://tile.googleapis.com/v1/2dtiles/12/853/1554?session=SESSION%2Btoken%2F1&key=$key",
            MapTiles.tileUrl(s.token, key, MapTile(12, 853, 1554, 0, 0))
        )
        val v = MapTiles.viewportUrl(s.token, key, 3, MapTiles.cover(0.0, 0.0, 3, 1280, 720, 512))
        assertTrue(v.startsWith("https://tile.googleapis.com/tile/v1/viewport?session=SESSION%2Btoken%2F1&key=$key&zoom=3&north="))
        assertTrue(v.endsWith("&east=56.250000&west=-56.250000"))
        val body = org.json.JSONObject(MapTiles.SESSION_BODY)
        assertEquals("roadmap", body.getString("mapType"))
        assertEquals("layerTraffic", body.getJSONArray("layerTypes").getString(0))
        assertEquals("scaleFactor2x", body.getString("scale"))
        assertEquals(true, body.getBoolean("highDpi"))
        assertEquals(false, body.getBoolean("overlay"))
        assertEquals("Map data ©2026 Google", MapTiles.parseCopyright("""{"copyright":"Map data ©2026 Google"}"""))
        assertEquals("", MapTiles.parseCopyright("nope"))
    }

    @Test fun sessionIsReusedUntilADayBeforeItExpires() {
        val http = FakeHttp()
        val now = 1_700_000_000_000L
        http.expirySec = now / 1000 + 14 * 24 * 3600
        val first = MapTiles.session(http, key, null, now)
        assertEquals(1, http.count("createSession"))
        assertEquals("POST", http.requests[0].method)
        assertEquals(MapTiles.SESSION_BODY, String(http.requests[0].body!!, Charsets.UTF_8))
        assertSame(first, MapTiles.session(http, key, first, now + 12L * 24 * 3600 * 1000))
        assertEquals(1, http.count("createSession"))
        http.expirySec += 14 * 24 * 3600
        val second = MapTiles.session(http, key, first, now + 13L * 24 * 3600 * 1000 + 1)
        assertEquals(2, http.count("createSession"))
        assertEquals(http.expirySec, second.expirySec)
    }

    @Test fun mapIsStitchedFromTheTilesUnderThePage() {
        val http = FakeHttp()
        val s = TileSession("tok", Long.MAX_VALUE / 2000, 512)
        val map = MapTiles.fetch(http, key, s, 0.0, 0.0, 3, 1280, 720)
        assertEquals(8, http.count("/v1/2dtiles/"))
        assertEquals(1, http.count("/tile/v1/viewport"))
        assertEquals(1280, map.image.width)
        assertEquals(720, map.image.height)
        assertEquals("Map data ©2026 Google", map.copyright)
        for ((x, y) in listOf(0 to 0, 1279 to 719, 640 to 360, 1279 to 0)) assertEquals(0x409050, map.image.getRGB(x, y) and 0xFFFFFF)
        // a refused tile fails the whole map, and the failure says nothing of the request
        http.googleStatus = 403
        try {
            MapTiles.fetch(http, key, s, 0.0, 0.0, 3, 1280, 720)
            throw AssertionError("should have failed")
        } catch (e: InfoException) {
            assertEquals(403, e.status)
            assertFalse(e.message!!.contains(key))
            assertFalse(e.message!!.contains("http"))
        }
    }

    // ---------------------------------------------------------------- fetch timing

    private val t0 = 1_700_000_100_000L // a multiple of 300 s
    private val screens = listOf(160.0 to 90.0)

    private inner class Rig(
        var info: InfoState = InfoState(true, 300, 20, 39.7392, -104.9903, 12),
        var apiKey: String = key
    ) {
        var now = t0 + 100_000L
        var online = true
        var screens = this@InfoPagesTest.screens
        val http = FakeHttp().also { it.expirySec = t0 / 1000 + 14L * 24 * 3600 }
        val logs = ArrayList<String>()
        val statuses = ArrayList<Pair<String, String>>()
        val pages = InfoPages(http, { now }, { utc }, { logs.add(it) }).also {
            it.source = { InfoPages.Inputs(info, apiKey, screens, online) }
            it.report = { w, t -> statuses.add(w to t) }
        }

        fun tickAt(ms: Long) {
            now = ms
            pages.tick()
        }
    }

    @Test fun weatherIsFetchedEveryFifteenMinutesAndKeptThreeHours() {
        val r = Rig(apiKey = "")
        r.tickAt(t0 + 100_000)
        assertEquals(3, r.http.requests.size)
        assertEquals("ok" to "off", r.statuses.last())
        r.tickAt(t0 + 101_000)
        r.tickAt(t0 + 100_000 + 15 * 60_000 - 1)
        assertEquals(3, r.http.requests.size)
        r.tickAt(t0 + 100_000 + 15 * 60_000)
        assertEquals(5, r.http.requests.size) // the point is known: only the two forecasts
        assertEquals(0, r.http.google())

        // refreshes fail: the last good data stays for three hours from when it was fetched
        r.http.weatherDown = true
        val good = t0 + 100_000 + 15 * 60_000
        r.tickAt(good + 15 * 60_000)
        assertEquals("ok" to "off", r.statuses.last())
        val cycle = (good + 2 * 3600_000L) / 300_000 * 300_000
        assertNotNull(r.pages.show(cycle + 25_000.0)) // the weather page is on
        r.tickAt(good + 3 * 3600_000L)
        assertEquals("ok" to "off", r.statuses.last())
        r.tickAt(good + 3 * 3600_000L + 1)
        assertEquals("failed" to "off", r.statuses.last())
        assertNull(r.pages.show((good + 4 * 3600_000L) / 300_000 * 300_000 + 25_000.0)) // clock only: the picture is back
        assertTrue(r.logs.isNotEmpty())
        assertTrue(r.logs.none { it.contains("http") }) // no addresses in the log

        // it comes back
        r.http.weatherDown = false
        r.tickAt(good + 3 * 3600_000L + 15 * 60_000)
        assertEquals("ok" to "off", r.statuses.last())
    }

    @Test fun nothingIsFetchedWhileOffOrWithoutALocation() {
        val off = Rig(InfoState(false, 300, 20, 39.7392, -104.9903, 12))
        off.tickAt(t0 + 250_000)
        assertEquals(0, off.http.requests.size)
        assertEquals("off" to "off", off.statuses.last())
        assertNull(off.pages.show(t0 + 5_000.0))
        val nowhere = Rig(InfoState(true, 300, 20, null, null, 12))
        nowhere.tickAt(t0 + 250_000)
        assertEquals(0, nowhere.http.requests.size)
        assertEquals("off" to "off", nowhere.statuses.last())
        assertNotNull(nowhere.pages.show(t0 + 300_000 + 5_000.0)) // the clock needs neither
    }

    @Test fun trafficIsFetchedInTheMinuteBeforeThePagesAndOnlyWhenTheMapIsOld() {
        val r = Rig() // pages every 300 s, a new map every 1200 s
        assertEquals(1200, r.info.mapEverySec)
        r.tickAt(t0 + 100_000)
        assertEquals(0, r.http.google())
        assertEquals("ok" to "waiting", r.statuses.last())
        r.tickAt(t0 + 239_999)
        assertEquals(0, r.http.google())
        r.tickAt(t0 + 240_000)
        val tiles = r.http.count("/v1/2dtiles/")
        assertTrue(tiles in 1..16)
        assertEquals(1, r.http.count("createSession"))
        assertEquals(1, r.http.count("/tile/v1/viewport"))
        assertEquals("ok" to "ok", r.statuses.last())
        val after = r.http.google()
        r.tickAt(t0 + 250_000)
        r.tickAt(t0 + 299_999)
        assertEquals(after, r.http.google())

        // that map is the third page of the cycle starting at t0 + 300 s
        val next = t0 + 300_000.0
        r.tickAt(t0 + 300_000)
        val traffic = r.pages.show(next + 45_000)!!
        assertNotNull(traffic.base)
        assertNull(traffic.over)
        assertTrue(traffic.base!!.frames.single().px.any { it and 0xFFFFFF == 0x409050 }) // the map's colour
        assertSame(traffic.base, r.pages.show(next + 60_250)!!.over) // the picture fading back in over it
        assertNull(r.pages.show(next + 61_000))

        // and of the cycles after it, without another fetch, until it would be 1200 s old
        for (cycle in listOf(600_000L, 900_000L, 1_200_000L)) {
            r.tickAt(t0 + cycle - 55_000)
            r.tickAt(t0 + cycle)
            assertEquals("cycle $cycle", after, r.http.google())
            assertSame(traffic.base, r.pages.show(t0 + cycle + 45_000.0)!!.base)
        }
        // before the cycle at 1500 s it is 1260 s old: fetched again, with the same session
        r.tickAt(t0 + 1_500_000 - 55_000)
        assertEquals(1, r.http.count("createSession"))
        assertEquals(2 * tiles, r.http.count("/v1/2dtiles/"))
        // the next cycle has the new map
        r.tickAt(t0 + 1_500_000)
        val newer = r.pages.show(t0 + 1_500_000 + 45_000.0)!!.base
        assertNotNull(newer)
        assertFalse(newer === traffic.base)

        // a shorter map time than the cycle: every cycle again
        r.info = r.info.copy(mapEverySec = 60)
        r.tickAt(t0 + 1_800_000 - 30_000)
        assertEquals(3 * tiles, r.http.count("/v1/2dtiles/"))

        // every request: the fixed agent and nothing personal
        for (q in r.http.requests) {
            assertEquals("photowall-host", q.headers["User-Agent"])
            assertTrue(q.headers.keys.all { it == "User-Agent" || it == "Accept" || it == "Content-Type" })
        }
        assertTrue(r.logs.isEmpty())
    }

    @Test fun aMapThatCannotBeRenewedIsDroppedAndTheButtonsMapCounts() {
        val r = Rig()
        r.tickAt(t0 + 240_000)
        r.http.googleStatus = 403
        // renewals fail from the cycle at 1500 s on: shown once more, then left out
        for (cycle in listOf(1_500_000L, 1_800_000L, 2_100_000L)) {
            r.tickAt(t0 + cycle - 55_000)
            r.tickAt(t0 + cycle)
            if (cycle == 1_500_000L) assertNotNull(r.pages.show(t0 + cycle + 45_000.0)!!.base)
        }
        assertNull(r.pages.show(t0 + 2_100_000 + 45_000.0))
        assertEquals("failed", r.statuses.last().second)

        // a map fetched for the button is the map of the cycles after it
        r.http.googleStatus = 200
        val fresh = Rig()
        fresh.pages.showNow(InfoMath.TRAFFIC)
        fresh.tickAt(t0 + 100_000)
        val used = fresh.http.google()
        assertTrue(used > 0)
        assertEquals("ok", fresh.statuses.last().second)
        fresh.tickAt(t0 + 245_000)
        fresh.tickAt(t0 + 300_000)
        assertEquals(used, fresh.http.google())
        assertNotNull(fresh.pages.show(t0 + 300_000 + 45_000.0)!!.base)
    }

    @Test fun trafficNeedsADeviceOnlineAndAKey() {
        val r = Rig()
        r.online = false
        r.tickAt(t0 + 245_000)
        assertEquals(0, r.http.google())
        assertEquals("waiting", r.statuses.last().second)
        // a device comes online inside the minute: fetched then
        r.online = true
        r.tickAt(t0 + 250_000)
        assertTrue(r.http.google() > 0)

        val noKey = Rig(apiKey = "")
        noKey.tickAt(t0 + 245_000)
        assertEquals(0, noKey.http.google())
        assertEquals("off", noKey.statuses.last().second)
    }

    @Test fun aFailedMapIsSkippedAndNeverLogsTheKey() {
        val r = Rig()
        r.http.googleStatus = 403
        r.tickAt(t0 + 245_000)
        assertEquals(1, r.http.google()) // the session was refused; nothing else was tried
        assertEquals("failed", r.statuses.last().second)
        r.tickAt(t0 + 260_000)
        assertEquals(1, r.http.google()) // not again in this cycle
        assertEquals(1, r.logs.size)
        assertTrue(r.logs[0].contains("403"))
        assertTrue(r.logs.none { it.contains(key) || it.contains("googleapis") })
        // the traffic page is left out: after the weather the picture comes back
        r.tickAt(t0 + 300_000)
        assertNull(r.pages.show(t0 + 300_000 + 45_000.0))
        // the next cycle tries again
        r.http.googleStatus = 200
        r.tickAt(t0 + 300_000 + 245_000)
        assertEquals("ok", r.statuses.last().second)
    }

    @Test fun anotherPlaceDropsWhatWasFetched() {
        val r = Rig()
        r.tickAt(t0 + 245_000)
        assertEquals("ok" to "ok", r.statuses.last())
        val before = r.http.requests.size
        r.info = r.info.copy(lat = 41.0)
        r.tickAt(t0 + 246_000)
        assertEquals(1, r.http.requests.drop(before).count { it.url.contains("/points/41.0000,") })
        assertTrue(r.http.requests.drop(before).any { it.url.contains("/v1/2dtiles/") }) // the map for the new place
        assertEquals(1, r.http.count("createSession"))
        // another key is another session
        r.apiKey = "OTHER_KEY"
        r.tickAt(t0 + 247_000)
        assertEquals(2, r.http.count("createSession"))
    }

    @Test fun aPageAskedForIsShownAtOnceForOneSlotEvenWhileOff() {
        val r = Rig(InfoState(false, 300, 20, 39.7392, -104.9903, 12))
        val t = t0 + 100_000
        r.tickAt(t)
        assertNull(r.pages.show(t + 5_000.0))
        assertEquals(0, r.http.requests.size)

        // the clock: nothing to fetch
        r.pages.showNow(InfoMath.CLOCK)
        r.tickAt(t)
        assertEquals(0, r.http.requests.size)
        val fadingIn = r.pages.show(t + 500.0)!!
        assertNull(fadingIn.base)
        assertEquals(128, fadingIn.alpha)
        val clock = r.pages.show(t + 5_000.0)!!
        assertSame(fadingIn.over, clock.base)
        assertNull(clock.over)
        assertEquals(listOf(1280 to 720), clock.base!!.frames.map { it.w to it.h })
        val fadingOut = r.pages.show(t + 20_500.0)!!
        assertNull(fadingOut.base)
        assertEquals(128, fadingOut.alpha)
        assertNull(r.pages.show(t + 21_000.0))
        assertNull(r.pages.show(t - 1.0))
        // the minute turns while it is on: repainted, same slot
        r.tickAt(t + 10_000)
        assertSame(clock.base, r.pages.show(t + 12_000.0)!!.base)
        r.tickAt(t + 20_000) // t is 40 s into its minute
        assertNotNull(r.pages.show(t + 20_500.0))
        assertFalse(clock.base === r.pages.show(t + 20_500.0)!!.over)

        // the weather is fetched for it, the map always
        r.pages.showNow(InfoMath.WEATHER)
        r.tickAt(t + 60_000)
        assertEquals(3, r.http.requests.size)
        assertEquals(0, r.http.google())
        assertNotNull(r.pages.show(t + 65_000.0)!!.base)
        r.pages.showNow(InfoMath.TRAFFIC)
        r.tickAt(t + 61_000)
        assertEquals(1, r.http.count("createSession"))
        val map = r.pages.show(t + 66_000.0)!!.base!!
        assertTrue(map.frames.single().px.any { it and 0xFFFFFF == 0x409050 })
        assertNull(r.pages.show(t + 61_000.0 + 21_000))
        // still off: nothing else was fetched, and the statuses say off
        assertEquals("off" to "off", r.statuses.last())
        val before = r.http.requests.size
        r.tickAt(t + 200_000)
        r.tickAt(t + 250_000)
        assertEquals(before, r.http.requests.size)
        assertTrue(r.logs.isEmpty())
    }

    @Test fun aPageThatCannotBeMadeIsNotShown() {
        val r = Rig(InfoState(true, 300, 20), apiKey = "") // no location, no key
        val t = t0 + 100_000
        r.pages.showNow(InfoMath.WEATHER)
        r.tickAt(t)
        assertNull(r.pages.show(t + 5_000.0))
        r.pages.showNow(InfoMath.TRAFFIC)
        r.tickAt(t)
        assertNull(r.pages.show(t + 5_000.0))
        r.pages.showNow(99)
        r.tickAt(t)
        assertNull(r.pages.show(t + 5_000.0))
        assertEquals(0, r.http.requests.size)
        assertFalse(r.logs.any { it.contains(key) })
        // over the schedule: asked for during the scheduled clock, it is the page shown
        r.pages.showNow(InfoMath.CLOCK)
        r.tickAt(t0 + 300_000 + 5_000)
        assertNotNull(r.pages.show(t0 + 300_000 + 10_000.0)!!.base)
        assertNull(r.pages.show(t0 + 300_000 + 5_500.0)!!.base) // fading in again
    }

    // ---------------------------------------------------------------- painting

    private fun lit(img: BufferedImage): Int {
        var n = 0
        for (y in 0 until img.height) for (x in 0 until img.width) if (img.getRGB(x, y) and 0xFFFFFF != 0) n++
        return n
    }

    @Test fun pagesHaveTheScreensAspectAndALongSideOf1280() {
        assertEquals(1280 to 720, InfoPainter.size(160.0, 90.0))
        assertEquals(720 to 1280, InfoPainter.size(90.0, 160.0))
        assertEquals(1280 to 1280, InfoPainter.size(50.0, 50.0))
        assertEquals(1280 to 427, InfoPainter.size(300.0, 100.0))
        assertEquals(1280 to 16, InfoPainter.size(100_000.0, 1.0))
        assertEquals(1280 to 1280, InfoPainter.size(0.0, 10.0))
    }

    @Test fun clockText() {
        val morning = ZonedDateTime.of(2026, 12, 10, 0, 5, 59, 0, utc)
        assertEquals("12:05", InfoPainter.time(morning))
        assertEquals("AM", InfoPainter.amPm(morning))
        assertEquals("Thursday, December 10", InfoPainter.date(morning))
        val afternoon = ZonedDateTime.of(2026, 7, 4, 13, 7, 0, 0, utc)
        assertEquals("1:07", InfoPainter.time(afternoon))
        assertEquals("PM", InfoPainter.amPm(afternoon))
        assertEquals("Saturday, July 4", InfoPainter.date(afternoon))
        val noon = ZonedDateTime.of(2026, 7, 4, 12, 0, 0, 0, utc)
        assertEquals("12:00", InfoPainter.time(noon))
        assertEquals("PM", InfoPainter.amPm(noon))
        assertEquals("11:59", InfoPainter.time(ZonedDateTime.of(2026, 7, 4, 23, 59, 0, 0, utc)))
    }

    @Test fun everyPageIsPaintedAtThePageSizeOnBlack() {
        val t = ZonedDateTime.of(2026, 12, 10, 9, 41, 0, 0, utc)
        val weather = Nws.parse("Denver, CO", forecastJson, hourlyJson)!!
        val map = MapTiles.fetch(FakeHttp(), key, TileSession("tok", Long.MAX_VALUE / 2000, 512), 0.0, 0.0, 3, 1280, 720)
        for ((w, h) in listOf(1280 to 720, 720 to 1280, 1280 to 300, 1280 to 1280)) {
            val clock = InfoPainter.clock(w, h, t)
            assertEquals(w, clock.width)
            assertEquals(h, clock.height)
            assertEquals(BufferedImage.TYPE_INT_RGB, clock.type)
            val clockLit = lit(clock)
            assertTrue("clock $w x $h", clockLit > 0 && clockLit < w * h / 2) // text on black
            assertEquals(0, clock.getRGB(0, 0) and 0xFFFFFF)
            // another minute is another picture
            assertFalse(sameImage(clock, InfoPainter.clock(w, h, t.plusMinutes(1))))

            val page = InfoPainter.weather(w, h, weather)
            assertEquals(w, page.width)
            assertEquals(h, page.height)
            val weatherLit = lit(page)
            assertTrue("weather $w x $h", weatherLit > 0 && weatherLit < w * h / 2)

            val traffic = InfoPainter.traffic(w, h, map)
            assertEquals(w, traffic.width)
            assertEquals(h, traffic.height)
            assertEquals(0x409050, traffic.getRGB(w / 2, 0) and 0xFFFFFF) // the map fills the page
        }
        // a page of weather without any numbers still paints
        assertTrue(lit(InfoPainter.weather(1280, 720, Weather("", null, "", null, null, emptyList()))) > 0)
    }

    private fun sameImage(a: BufferedImage, b: BufferedImage): Boolean {
        for (y in 0 until a.height) for (x in 0 until a.width) if (a.getRGB(x, y) != b.getRGB(x, y)) return false
        return true
    }

    @Test fun attributionSitsInTheBottomCornersWithoutOverlapping() {
        val copyright = "Map data ©2026 Google, INEGI"
        for ((w, h) in listOf(1280 to 720, 720 to 1280, 1280 to 200, 200 to 1280, 96 to 1280)) {
            val g = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).createGraphics()
            val a = InfoPainter.attribution(g, w, h, copyright)
            g.dispose()
            val page = java.awt.Rectangle(0, 0, w, h)
            val copy = a.copyright!!
            assertFalse("$w x $h", a.logo.intersects(copy))
            assertTrue("$w x $h logo", page.contains(a.logo))
            assertTrue("$w x $h copyright", page.contains(copy))
            // the bottom of the page: the name in the left corner
            assertTrue(a.logo.x < w / 4 && a.logo.y + a.logo.height > h - h / 10)
        }
        // wide: one in each bottom corner; narrow: stacked in the left one
        val g = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).createGraphics()
        val wide = InfoPainter.attribution(g, 1280, 720, copyright)
        assertTrue(wide.copyright!!.x > wide.logo.x + wide.logo.width)
        assertTrue(wide.copyright!!.x + wide.copyright!!.width > 1280 - 30)
        val narrow = InfoPainter.attribution(g, 96, 1280, copyright)
        assertTrue(narrow.copyright!!.y + narrow.copyright!!.height <= narrow.logo.y)
        assertNull(InfoPainter.attribution(g, 1280, 720, "").copyright)
        g.dispose()

        // and both are really drawn: white text on the map, near the bottom
        val map = TrafficMap(BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB), copyright)
        val page = InfoPainter.traffic(1280, 720, map)
        fun white(r: java.awt.Rectangle): Int {
            var n = 0
            for (y in r.y until r.y + r.height) for (x in r.x until r.x + r.width) if (page.getRGB(x, y) and 0xFF > 0x80) n++
            return n
        }
        assertTrue(white(wide.logo) > 20)
        assertTrue(white(wide.copyright!!) > 20)
    }

    // ---------------------------------------------------------------- rendering

    // a bezel-less 64 x 128 mm screen at 10 px/mm: B is the screen, so the page is 640 x 1280 and maps 1:1
    private val dev = Device("a", "A", "android", 1, true, 640, 1280, 64.0, 128.0, 1.0, 0.0, 0.0, 0.0, 0.0)
    private val wall = WallState(1, Mode.PHOTO, 1.0, null, listOf(dev))

    private fun render(scene: Scene, st: WallState, w: Double): IntArray {
        val r = DeviceRenderer(640, 1280)
        r.render(scene, Scene.Shot(st, Geometry.worldBounds(st.devices)), dev, w)
        val out = IntArray(r.pixels.size) { r.pixels[it] and 0xFFFFFF }
        r.dispose()
        return out
    }

    private fun sceneWithPages(info: InfoState = InfoState(true, 300, 20)): Pair<Scene, InfoPages> {
        val pages = InfoPages(FakeHttp(), { t0 + 5_000 }, { utc })
        pages.source = { InfoPages.Inputs(info, "", wall.devices.map { Geometry.effectiveWidth(it) to Geometry.effectiveHeight(it) }, true) }
        pages.tick()
        val scene = Scene(Tools(audio = false))
        scene.info = pages
        return scene to pages
    }

    @Test fun rendererShowsTheWholePageOnTheScreenWhenItIsFullyOn() {
        val (scene, _) = sceneWithPages()
        val time = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(t0 + 5_000), utc)
        val page = Pic.toFrame(InfoPainter.clock(640, 1280, time))
        val whole = IntArray(page.px.size) { page.px[it] and 0xFFFFFF }
        val shown = render(scene, wall, t0 + 5_000.0)
        assertArrayEquals(whole, shown)
        assertTrue(shown.any { it == 0xFFFFFF })
        // still, level and sharp whatever the time and the effects are
        val busy = wall.copy(effects = dd.p4u1.photowall.core.Effects(overlay = dd.p4u1.photowall.core.Fx.SNOW, ball = true))
        assertArrayEquals(whole, render(scene, busy, t0 + 12_000.0))
    }

    @Test fun everyScreenShowsTheWholePageInItsOwnShape() {
        // a tall and a wide screen side by side: neither shows a part of one wall-wide page
        val tall = dev
        val wide = Device("b", "B", "android", 2, true, 1280, 640, 128.0, 64.0, 1.0, 64.0, 0.0, 0.0, 0.0)
        val both = wall.copy(devices = listOf(tall, wide))
        val pages = InfoPages(FakeHttp(), { t0 + 5_000 }, { utc })
        pages.source = { InfoPages.Inputs(InfoState(true, 300, 20), "", listOf(64.0 to 128.0, 128.0 to 64.0, 64.0 to 128.0), true) }
        pages.tick()
        val clock = pages.show(t0 + 5_000.0)!!.base!!
        assertEquals(listOf(640 to 1280, 1280 to 640), clock.frames.map { it.w to it.h })
        assertEquals(640, clock.pick(720, 1440)!!.w)
        assertEquals(1280, clock.pick(1920, 1080)!!.w)
        assertEquals(1280, clock.pick(1000, 999)!!.w)
        val scene = Scene(Tools(audio = false))
        scene.info = pages
        val time = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(t0 + 5_000), utc)
        val shot = Scene.Shot(both, Geometry.worldBounds(both.devices))
        fun shown(d: Device, w: Int, h: Int): IntArray {
            val r = DeviceRenderer(w, h)
            r.render(scene, shot, d, t0 + 5_000.0)
            val out = IntArray(r.pixels.size) { r.pixels[it] and 0xFFFFFF }
            r.dispose()
            return out
        }
        val tallPage = Pic.toFrame(InfoPainter.clock(640, 1280, time))
        val widePage = Pic.toFrame(InfoPainter.clock(1280, 640, time))
        assertArrayEquals(IntArray(tallPage.px.size) { tallPage.px[it] and 0xFFFFFF }, shown(tall, 640, 1280))
        assertArrayEquals(IntArray(widePage.px.size) { widePage.px[it] and 0xFFFFFF }, shown(wide, 1280, 640))
        // scaled down onto a smaller stream: the whole page is still there, edge to edge
        val small = shown(wide, 320, 160)
        fun box(px: IntArray, w: Int): List<Double> {
            var x0 = w; var x1 = -1; var y0 = Int.MAX_VALUE; var y1 = -1
            for (i in px.indices) if (px[i] and 0xFF > 128) {
                x0 = minOf(x0, i % w); x1 = maxOf(x1, i % w); y0 = minOf(y0, i / w); y1 = maxOf(y1, i / w)
            }
            val h = px.size / w
            return listOf(x0.toDouble() / w, x1.toDouble() / w, y0.toDouble() / h, y1.toDouble() / h)
        }
        val a = box(shown(wide, 1280, 640), 1280)
        val c = box(small, 320)
        for (i in 0 until 4) assertEquals(a[i], c[i], 0.02)
    }

    @Test fun oneMapIsFetchedForEveryScreenShapeAndCroppedToFill() {
        val r = Rig()
        r.screens = listOf(90.0 to 160.0, 160.0 to 90.0)
        r.tickAt(t0 + 240_000)
        assertEquals(1, r.http.count("createSession"))
        assertEquals(1, r.http.count("/tile/v1/viewport"))
        r.tickAt(t0 + 300_000)
        val map = r.pages.show(t0 + 300_000.0 + 45_000)!!.base!!
        assertEquals(listOf(720 to 1280, 1280 to 720), map.frames.map { it.w to it.h })
        for (f in map.frames) assertEquals(0x409050, f.px[f.w / 2] and 0xFFFFFF) // the map fills each of them
    }

    @Test fun rendererCrossFadesAndLeavesThePictureAloneOtherwise() {
        val (scene, _) = sceneWithPages()
        val plain = Scene(Tools(audio = false))
        // between cycles: exactly the normal rendering
        assertArrayEquals(render(plain, wall, t0 + 100_000.0), render(scene, wall, t0 + 100_000.0))
        // half-way through the fade in: between the idle animation and the page
        val idle = render(plain, wall, t0 + 500.0)
        val half = render(scene, wall, t0 + 500.0)
        val full = render(scene, wall, t0 + 1_000.0)
        assertFalse(half.contentEquals(idle))
        assertFalse(half.contentEquals(full))
        val white = full.indexOfFirst { it == 0xFFFFFF }
        assertTrue(white >= 0)
        fun red(v: Int) = (v shr 16) and 0xFF
        assertEquals((red(idle[white]) + 255) / 2.0, red(half[white]).toDouble(), 2.0)
        // and half-way through the fade back out after the clock's slot (no weather, no map)
        val out = render(scene, wall, t0 + 20_500.0)
        val idleOut = render(plain, wall, t0 + 20_500.0)
        assertEquals((red(idleOut[white]) + 255) / 2.0, red(out[white]).toDouble(), 2.0)
        assertArrayEquals(render(plain, wall, t0 + 21_000.0), render(scene, wall, t0 + 21_000.0))
    }

    @Test fun noPagesWhileAScreenIsSharedOrInfoIsOff() {
        val (scene, _) = sceneWithPages()
        val plain = Scene(Tools(audio = false))
        val sharing = wall.copy(screen = ScreenState(active = true))
        assertArrayEquals(render(plain, sharing, t0 + 5_000.0), render(scene, sharing, t0 + 5_000.0))
        val (off, pages) = sceneWithPages(InfoState(false, 300, 20))
        assertNull(pages.show(t0 + 5_000.0))
        assertArrayEquals(render(plain, wall, t0 + 5_000.0), render(off, wall, t0 + 5_000.0))
        assertEquals(InfoMath.OFF, InfoState().weather)
    }
}
