package dd.p4u1.photowall.desktop

import org.json.JSONArray
import org.json.JSONObject
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan

// PROTOCOL.md, "Info pages (v7, desktop host)", "Data": where the weather and the traffic map come from.

class HttpReply(val code: Int, val body: ByteArray) {
    val ok: Boolean get() = code in 200..299
    fun text(): String = String(body, Charsets.UTF_8)
}

/** One HTTP request. Injected, so tests never touch the network. */
fun interface InfoHttp {
    @Throws(IOException::class)
    fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpReply
}

/**
 * A failed fetch. Its message is safe to print: it never holds a URL (the Google ones carry the
 * API key), only a status code or a few fixed words.
 */
class InfoException(message: String, val status: Int = 0) : IOException(message)

/** The real thing. Nothing personal goes out: the only identifying header is `User-Agent: photowall-host`. */
object UrlHttp : InfoHttp {
    const val TIMEOUT_MS = 8_000
    const val MAX_BYTES = 8 * 1024 * 1024

    override fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpReply {
        try {
            val conn = URL(url).openConnection() as? HttpURLConnection ?: throw InfoException("not http")
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.useCaches = false
                conn.requestMethod = method
                // the weather service redirects to its canonical coordinates; nothing else is followed
                conn.instanceFollowRedirects = url.startsWith(Nws.HOST)
                conn.setRequestProperty("User-Agent", Nws.USER_AGENT)
                for ((k, v) in headers) conn.setRequestProperty(k, v)
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body) }
                }
                val code = conn.responseCode
                val stream = (if (code in 200..299) conn.inputStream else conn.errorStream) ?: return HttpReply(code, ByteArray(0))
                val out = ByteArrayOutputStream()
                stream.use {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = it.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_BYTES) throw InfoException("reply too large")
                        out.write(buf, 0, n)
                    }
                }
                return HttpReply(code, out.toByteArray())
            } finally {
                conn.disconnect()
            }
        } catch (e: InfoException) {
            throw e
        } catch (e: Exception) {
            // java.net puts the URL into its messages; only the kind of failure is passed on
            throw InfoException(e.javaClass.simpleName)
        }
    }
}

// ---------------------------------------------------------------- weather

class WeatherDay(val name: String, val conditions: String, val high: Int?, val low: Int?)

/** Temperatures in °F. */
class Weather(
    val place: String, val temp: Int?, val conditions: String, val high: Int?, val low: Int?, val days: List<WeatherDay>
)

/** US National Weather Service: no key, `User-Agent: photowall-host`. */
object Nws {
    const val HOST = "https://api.weather.gov/"
    const val USER_AGENT = "photowall-host"
    const val MAX_DAYS = 6
    val HEADERS: Map<String, String> = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/geo+json")

    class Points(val forecast: String, val hourly: String, val place: String)

    fun pointsUrl(lat: Double, lon: Double): String = HOST + "points/" + String.format(Locale.US, "%.4f,%.4f", lat, lon)

    /** The reply of `/points/{lat},{lon}`; null when it has no usable forecast addresses. */
    fun parsePoints(json: String): Points? {
        val p = try {
            JSONObject(json).optJSONObject("properties")
        } catch (e: Exception) {
            null
        } ?: return null
        val forecast = p.opt("forecast") as? String ?: return null
        val hourly = p.opt("forecastHourly") as? String ?: return null
        // only ever the weather service itself, whatever the reply says
        if (!forecast.startsWith(HOST) || !hourly.startsWith(HOST)) return null
        val rel = p.optJSONObject("relativeLocation")?.optJSONObject("properties")
        val city = (rel?.opt("city") as? String)?.trim().orEmpty()
        val state = (rel?.opt("state") as? String)?.trim().orEmpty()
        return Points(forecast, hourly, listOf(city, state).filter { it.isNotEmpty() }.joinToString(", ").take(80))
    }

    private fun periods(json: String): JSONArray? = try {
        JSONObject(json).optJSONObject("properties")?.optJSONArray("periods")
    } catch (e: Exception) {
        null
    }

    /** A period's temperature in °F (a plain number, or `{value, unitCode}`). */
    private fun temp(p: JSONObject): Int? {
        val raw = p.opt("temperature")
        val obj = raw as? JSONObject
        val v = ((if (obj != null) obj.opt("value") else raw) as? Number)?.toDouble() ?: return null
        if (v.isNaN() || v.isInfinite()) return null
        val unit = (p.opt("temperatureUnit") as? String) ?: (obj?.opt("unitCode") as? String) ?: "F"
        val celsius = unit == "C" || unit.endsWith("degC")
        return Math.round(if (celsius) v * 9.0 / 5.0 + 32.0 else v).toInt().coerceIn(-200, 200)
    }

    private fun text(p: JSONObject, name: String): String = ((p.opt(name) as? String) ?: "").trim().take(80)

    /**
     * "Now" is the first hourly period; today's high and low and the next days come from the
     * forecast's day and night periods. Null when neither reply has anything to show.
     */
    fun parse(place: String, forecastJson: String, hourlyJson: String): Weather? {
        val now = periods(hourlyJson)?.optJSONObject(0)
        val list = ArrayList<JSONObject>()
        val arr = periods(forecastJson)
        if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
        if (now == null && list.isEmpty()) return null
        var high: Int? = null
        var low: Int? = null
        var i = 0
        if (list.isNotEmpty()) {
            if (list[0].opt("isDaytime") == true) {
                high = temp(list[0])
                i = 1
                if (list.size > 1 && list[1].opt("isDaytime") != true) {
                    low = temp(list[1])
                    i = 2
                }
            } else {
                low = temp(list[0]) // already evening: only tonight's low is left of today
                i = 1
            }
        }
        val days = ArrayList<WeatherDay>()
        while (i < list.size && days.size < MAX_DAYS) {
            val day = list[i++]
            if (day.opt("isDaytime") != true) continue
            val night = list.getOrNull(i)?.takeIf { it.opt("isDaytime") != true }
            if (night != null) i++
            days.add(WeatherDay(text(day, "name"), text(day, "shortForecast"), temp(day), night?.let { temp(it) }))
        }
        val first = list.firstOrNull()
        return Weather(
            place, (now ?: first)?.let { temp(it) }, (now ?: first)?.let { text(it, "shortForecast") } ?: "", high, low, days
        )
    }

    private fun get(http: InfoHttp, url: String): String {
        val r = http.request("GET", url, HEADERS, null)
        if (!r.ok) throw InfoException("HTTP ${r.code}", r.code)
        return r.text()
    }

    /** [known] is an earlier answer for the same place (the forecast addresses of a point do not move). */
    fun fetch(http: InfoHttp, lat: Double, lon: Double, known: Points?): Pair<Points, Weather> {
        val points = known ?: parsePoints(get(http, pointsUrl(lat, lon))) ?: throw InfoException("no forecast for this place")
        val weather = parse(points.place, get(http, points.forecast), get(http, points.hourly))
            ?: throw InfoException("empty forecast")
        return points to weather
    }
}

// ---------------------------------------------------------------- traffic map

class TileSession(val token: String, /** Epoch seconds. */ val expirySec: Long, val tileSize: Int)

/** Tile [x], [y] at zoom [z], drawn with its top-left corner at ([dx], [dy]) on the page. */
data class MapTile(val z: Int, val x: Int, val y: Int, val dx: Int, val dy: Int)

class MapCover(val tiles: List<MapTile>, val north: Double, val south: Double, val east: Double, val west: Double)

class TrafficMap(val image: BufferedImage, val copyright: String)

/** Google Map Tiles API: a roadmap with the traffic layer, stitched from 2D tiles. */
object MapTiles {
    const val HOST = "https://tile.googleapis.com/"
    const val SESSION_BODY = "{\"mapType\":\"roadmap\",\"language\":\"en-US\",\"region\":\"US\"," +
        "\"layerTypes\":[\"layerTraffic\"],\"overlay\":false,\"scale\":\"scaleFactor2x\",\"highDpi\":true}"
    /** A new session is made when the stored one is this close to its expiry. */
    const val RENEW_MS = 24L * 3600 * 1000
    const val MAX_LAT = 85.05112878
    private val HEADERS = mapOf("User-Agent" to Nws.USER_AGENT)
    private val JSON_HEADERS = HEADERS + ("Content-Type" to "application/json")

    fun sessionUrl(key: String): String = HOST + "v1/createSession?key=" + enc(key)

    fun tileUrl(session: String, key: String, t: MapTile): String =
        HOST + "v1/2dtiles/${t.z}/${t.x}/${t.y}?session=" + enc(session) + "&key=" + enc(key)

    fun viewportUrl(session: String, key: String, zoom: Int, c: MapCover): String =
        HOST + "tile/v1/viewport?session=" + enc(session) + "&key=" + enc(key) + "&zoom=" + zoom +
            "&north=" + deg(c.north) + "&south=" + deg(c.south) + "&east=" + deg(c.east) + "&west=" + deg(c.west)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun deg(v: Double): String = String.format(Locale.US, "%.6f", v)

    /** The reply of `createSession`; null when it is unusable. */
    fun parseSession(json: String): TileSession? {
        val o = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        val token = (o.opt("session") as? String)?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        val expiry = when (val e = o.opt("expiry")) {
            is Number -> e.toLong()
            is String -> e.trim().toLongOrNull()
            else -> null
        } ?: return null
        val size = (o.opt("tileWidth") as? Number)?.toInt() ?: return null
        if (size !in 64..4096) return null
        return TileSession(token, expiry, size)
    }

    /** Still more than a day from its expiry. */
    fun usable(s: TileSession?, nowMs: Long): Boolean = s != null && s.expirySec * 1000L - nowMs > RENEW_MS

    /** [stored] while it is usable, else a new session. */
    fun session(http: InfoHttp, key: String, stored: TileSession?, nowMs: Long): TileSession {
        if (stored != null && usable(stored, nowMs)) return stored
        val r = http.request("POST", sessionUrl(key), JSON_HEADERS, SESSION_BODY.toByteArray(Charsets.UTF_8))
        if (!r.ok) throw InfoException("session: HTTP ${r.code}", r.code)
        return parseSession(r.text()) ?: throw InfoException("session: bad reply")
    }

    /** Web Mercator: world x of [lon] where the whole world is [n] wide. */
    fun worldX(lon: Double, n: Double): Double = (lon + 180.0) / 360.0 * n

    fun worldY(lat: Double, n: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * n
    }

    fun lonOf(x: Double, n: Double): Double = x / n * 360.0 - 180.0
    fun latOf(y: Double, n: Double): Double = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / n))))

    /**
     * The tiles under a [pw] × [ph] px page centred on ([lat], [lon]) at [zoom], one tile being
     * [tileSize] px wide and high, and the page's edges in degrees. Tiles wrap around the date line;
     * past the poles there are none.
     */
    fun cover(lat: Double, lon: Double, zoom: Int, pw: Int, ph: Int, tileSize: Int): MapCover {
        val count = 1 shl zoom
        val n = tileSize.toDouble() * count
        val left = Math.round(worldX(lon, n) - pw / 2.0)
        val top = Math.round(worldY(lat, n) - ph / 2.0)
        val x0 = floor(left / tileSize.toDouble()).toLong()
        val x1 = ceil((left + pw) / tileSize.toDouble()).toLong() - 1
        val y0 = floor(top / tileSize.toDouble()).toLong()
        val y1 = ceil((top + ph) / tileSize.toDouble()).toLong() - 1
        val tiles = ArrayList<MapTile>()
        for (ty in y0..y1) {
            if (ty < 0 || ty >= count) continue
            for (tx in x0..x1) {
                val wrapped = (((tx % count) + count) % count).toInt()
                tiles.add(MapTile(zoom, wrapped, ty.toInt(), (tx * tileSize - left).toInt(), (ty * tileSize - top).toInt()))
            }
        }
        val north = latOf(top.toDouble().coerceIn(0.0, n), n)
        val south = latOf((top + ph).toDouble().coerceIn(0.0, n), n)
        val west = lonOf(left.toDouble(), n).coerceIn(-180.0, 180.0)
        val east = lonOf((left + pw).toDouble(), n).coerceIn(-180.0, 180.0)
        return MapCover(tiles, north, south, east, west)
    }

    /** The `copyright` of a viewport reply ("" when there is none). */
    fun parseCopyright(json: String): String = try {
        val s = (JSONObject(json).opt("copyright") as? String) ?: ""
        s.filter { it >= ' ' && it != '\u007f' }.trim().take(200)
    } catch (e: Exception) {
        ""
    }

    const val MAX_TILES = 64

    /** Fetches and stitches the map under a [pw] × [ph] page, and its copyright line. */
    fun fetch(http: InfoHttp, key: String, s: TileSession, lat: Double, lon: Double, zoom: Int, pw: Int, ph: Int): TrafficMap {
        val cover = cover(lat, lon, zoom, pw, ph, s.tileSize)
        if (cover.tiles.isEmpty() || cover.tiles.size > MAX_TILES) throw InfoException("map: page not coverable")
        val image = BufferedImage(pw, ph, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = Color.BLACK
            g.fillRect(0, 0, pw, ph)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            for (t in cover.tiles) {
                val r = http.request("GET", tileUrl(s.token, key, t), HEADERS, null)
                if (!r.ok) throw InfoException("tile: HTTP ${r.code}", r.code)
                val tile = try {
                    ImageIO.read(ByteArrayInputStream(r.body))
                } catch (e: Exception) {
                    null
                } ?: throw InfoException("tile: not an image")
                g.drawImage(tile, t.dx, t.dy, s.tileSize, s.tileSize, null)
            }
        } finally {
            g.dispose()
        }
        val v = http.request("GET", viewportUrl(s.token, key, zoom, cover), HEADERS, null)
        if (!v.ok) throw InfoException("viewport: HTTP ${v.code}", v.code)
        return TrafficMap(image, parseCopyright(v.text()))
    }
}
