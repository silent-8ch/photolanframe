package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Socket

/** PROTOCOL.md, "Info pages (v7, desktop host)": state, `setInfo` and the schedule. */
class InfoTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun patch(json: String, base: InfoState = InfoState()) = InfoMath.clamp(InfoMath.patch(base, JSONObject(json)))

    @Test fun defaultsAreTheSpecs() {
        val o = InfoMath.toJson(InfoState())
        assertEquals(false, o.getBoolean("on"))
        assertEquals(300, o.getInt("everySec"))
        assertEquals(20, o.getInt("pageSec"))
        assertTrue(o.isNull("lat") && o.has("lat"))
        assertTrue(o.isNull("lon") && o.has("lon"))
        assertEquals(12, o.getInt("zoom"))
        assertEquals(false, o.getBoolean("hasKey"))
        assertEquals("off", o.getString("weather"))
        assertEquals("off", o.getString("traffic"))
        assertEquals(1200, o.getInt("mapEverySec"))
        assertEquals(10, o.length())
        // the map's own interval: set, clamped like everySec, persisted, and no reason to refetch
        assertEquals(600, InfoMath.patch(InfoState(), JSONObject("""{"mapEverySec":600}""")).mapEverySec)
        assertEquals(60, InfoMath.patch(InfoState(), JSONObject("""{"mapEverySec":1}""")).mapEverySec)
        assertEquals(1200, InfoMath.patch(InfoState(), JSONObject("""{"mapEverySec":"600"}""")).mapEverySec)
        assertEquals(900, InfoMath.restore(InfoMath.toPersistJson(InfoState(mapEverySec = 900))).mapEverySec)
        assertEquals(900, InfoMath.decode(InfoMath.toJson(InfoState(mapEverySec = 900)))!!.mapEverySec)
        assertFalse(InfoMath.trafficSource(InfoState(), InfoState(mapEverySec = 900, everySec = 600)))
    }

    @Test fun patchAppliesValidFieldsAndClamps() {
        val s = patch("""{"on":true,"everySec":120,"pageSec":10,"lat":39.7392,"lon":-104.9903,"zoom":14,"key":"AIza_b-9"}""")
        assertEquals(InfoState(true, 120, 10, 39.7392, -104.9903, 14, "AIza_b-9", "waiting", "waiting"), s)
        // clamped to the ranges, zoom rounded
        val c = patch("""{"everySec":5,"pageSec":9999,"lat":123,"lon":-500.5,"zoom":12.6}""")
        assertEquals(60, c.everySec)
        assertEquals(300, c.pageSec)
        assertEquals(90.0, c.lat!!, 0.0)
        assertEquals(-180.0, c.lon!!, 0.0)
        assertEquals(13, c.zoom)
        assertEquals(86_400, patch("""{"everySec":1e9}""").everySec)
        assertEquals(5, patch("""{"pageSec":-3}""").pageSec)
        assertEquals(3, patch("""{"zoom":0}""").zoom)
        assertEquals(18, patch("""{"zoom":40}""").zoom)
    }

    @Test fun wrongTypesAreIgnoredAndNullClearsTheLocation() {
        val base = InfoState(true, 120, 10, 1.5, 2.5, 9, "k")
        val same = patch("""{"on":"yes","everySec":"60","pageSec":true,"lat":"1","lon":[2],"zoom":"3","key":5}""", base)
        assertEquals(InfoMath.clamp(base), same)
        val cleared = patch("""{"lat":null,"lon":null}""", base)
        assertNull(cleared.lat)
        assertNull(cleared.lon)
        assertEquals("k", cleared.key)
        // a message without a field leaves it alone
        assertEquals(1.5, patch("""{"zoom":4}""", base).lat!!, 0.0)
    }

    @Test fun keyRules() {
        val base = InfoState(key = "old")
        assertEquals("New_Key-1", patch("""{"key":"New_Key-1"}""", base).key)
        assertEquals("", patch("""{"key":""}""", base).key) // "" removes it
        assertEquals("old", patch("""{"key":"has space"}""", base).key)
        assertEquals("old", patch("""{"key":"a&b=c"}""", base).key)
        assertEquals("old", patch("""{"key":"${"x".repeat(129)}"}""", base).key)
        assertEquals(128, patch("""{"key":"${"x".repeat(128)}"}""", base).key.length)
        assertTrue(InfoState(key = "k").hasKey)
        assertFalse(InfoState().hasKey)
    }

    @Test fun statusesFollowWhatCanBeShown() {
        assertEquals("off", patch("""{"on":true}""").weather) // no location
        val located = patch("""{"on":true,"lat":40,"lon":-105}""")
        assertEquals("waiting", located.weather)
        assertEquals("off", located.traffic) // no key
        assertEquals("waiting", patch("""{"key":"k"}""", located).traffic)
        val off = patch("""{"on":false}""", located.copy(weather = "ok"))
        assertEquals("off", off.weather)
        assertEquals("ok", InfoMath.settle(located.copy(weather = "ok")).weather)
        assertEquals("waiting", InfoMath.settle(located.copy(weather = "bogus")).weather)
    }

    @Test fun theKeyIsNeverInState() {
        val secret = "SECRET_KEY-123"
        val info = InfoMath.clamp(InfoState(true, 300, 20, 40.0, -105.0, 12, secret))
        val o = InfoMath.toJson(info)
        assertFalse(o.has("key"))
        assertEquals(true, o.getBoolean("hasKey"))
        val line = Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList(), info = info))
        assertFalse(line.contains(secret))
        val back = Protocol.decodeState(JSONObject(line))!!.info!!
        assertEquals("", back.key)
        assertTrue(back.hasKey)
        assertEquals(info.copy(key = "", keyStored = true), back)
        // a host without info pages: no `info`
        val plain = Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList()))
        assertFalse(JSONObject(plain).has("info"))
        assertNull(Protocol.decodeState(JSONObject(plain))!!.info)
    }

    @Test fun decodeReadsTheStatuses() {
        val s = InfoMath.decode(
            JSONObject("""{"on":true,"everySec":600,"pageSec":15,"lat":1,"lon":2,"zoom":9,"hasKey":true,"weather":"ok","traffic":"failed","key":"x"}""")
        )!!
        assertEquals(InfoState(true, 600, 15, 1.0, 2.0, 9, "", "ok", "failed", keyStored = true), s)
        assertNull(InfoMath.decode(null))
    }

    @Test fun persistenceKeepsTheKeyButNotTheStatuses() {
        val host = HostState()
        assertTrue(host.setInfo(patch("""{"on":true,"everySec":600,"pageSec":30,"lat":40.5,"lon":-105.25,"zoom":10,"key":"KEY_1"}""")))
        assertTrue(host.setInfoStatus("ok", "failed"))
        assertFalse(host.setInfoStatus("ok", "failed")) // unchanged: nothing to broadcast
        assertEquals("ok", host.info().weather)
        val json = host.toPersistJson()
        val stored = JSONObject(json).getJSONObject("info")
        assertEquals("KEY_1", stored.getString("key"))
        assertFalse(stored.has("weather"))
        assertFalse(stored.has("traffic"))
        assertFalse(stored.has("hasKey"))
        val back = HostState.restore(json).info()
        assertEquals(host.info().copy(weather = "waiting", traffic = "waiting"), back)
        // state written before v7, and junk
        assertEquals(InfoState(), HostState.restore("""{"version":1,"rev":3}""").info())
        assertEquals(InfoState(), InfoMath.restore(JSONObject("""{"on":"x","key":"bad key"}""")))
    }

    @Test fun hostStateResetsStatusesWhenTheSourceChanges() {
        val host = HostState()
        host.setInfo(patch("""{"on":true,"lat":40,"lon":-105,"key":"k"}"""))
        host.setInfoStatus("ok", "ok")
        val rev = host.rev()
        assertFalse(host.setInfo(host.info())) // no change
        assertEquals(rev, host.rev())
        // another page length changes neither source
        host.setInfo(patch("""{"pageSec":30}""", host.info()))
        assertEquals("ok", host.info().weather)
        assertEquals("ok", host.info().traffic)
        // another zoom is another map, the same weather
        host.setInfo(patch("""{"zoom":15}""", host.info()))
        assertEquals("ok", host.info().weather)
        assertEquals("waiting", host.info().traffic)
        host.setInfoStatus("ok", "ok")
        host.setInfo(patch("""{"lat":41}""", host.info()))
        assertEquals("waiting", host.info().weather)
        assertEquals("waiting", host.info().traffic)
        // a page that cannot be shown stays off whatever is reported
        host.setInfo(patch("""{"key":""}""", host.info()))
        host.setInfoStatus("ok", "ok")
        assertEquals("off", host.info().traffic)
        assertFalse(host.setInfoStatus("ok", "nonsense"))
        host.setInfo(patch("""{"on":false}""", host.info()))
        assertEquals("off", host.info().weather)
    }

    // ---------------------------------------------------------------- schedule

    private val t0 = 1_700_000_100_000.0 // a multiple of 300 s

    private fun at(ms: Double, weather: Boolean = true, traffic: Boolean = true, every: Int = 300, page: Int = 20) =
        InfoMath.schedule(t0 + ms, true, every, page, weather, traffic)

    private val picture = InfoShow(InfoMath.PICTURE, InfoMath.PICTURE, 1.0)

    @Test fun pagesStartOnEveryMultipleOfEverySec() {
        assertEquals(0.0, t0 % 300_000.0, 0.0)
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 0.0), at(0.0))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 0.25), at(250.0))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 1.0), at(1_000.0))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 1.0), at(19_999.0))
        assertEquals(InfoShow(InfoMath.WEATHER, InfoMath.CLOCK, 0.0), at(20_000.0))
        assertEquals(InfoShow(InfoMath.WEATHER, InfoMath.CLOCK, 0.5), at(20_500.0))
        assertEquals(InfoShow(InfoMath.TRAFFIC, InfoMath.WEATHER, 0.75), at(40_750.0))
        assertEquals(InfoShow(InfoMath.TRAFFIC, InfoMath.WEATHER, 1.0), at(59_999.0))
        // the picture fades back in over the first second after the last page's slot
        assertEquals(InfoShow(InfoMath.PICTURE, InfoMath.TRAFFIC, 0.0), at(60_000.0))
        assertEquals(InfoShow(InfoMath.PICTURE, InfoMath.TRAFFIC, 0.5), at(60_500.0))
        assertEquals(picture, at(61_000.0))
        assertEquals(picture, at(150_000.0))
        assertEquals(picture, at(299_999.0))
        // the next cycle, and one before the epoch
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 0.5), at(300_500.0))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 0.5), InfoMath.schedule(-299_500.0, true, 300, 20, true, true))
        assertEquals(t0 + 300_000.0, InfoMath.cycleStart(t0 + 300_500.0, 300), 0.0)
    }

    @Test fun aPageWithoutDataIsLeftOutAndTheRestMoveUp() {
        assertEquals(InfoShow(InfoMath.TRAFFIC, InfoMath.CLOCK, 0.5), at(20_500.0, weather = false))
        assertEquals(InfoShow(InfoMath.PICTURE, InfoMath.TRAFFIC, 0.5), at(40_500.0, weather = false))
        assertEquals(picture, at(41_000.0, weather = false))
        assertEquals(InfoShow(InfoMath.WEATHER, InfoMath.CLOCK, 1.0), at(30_000.0, traffic = false))
        assertEquals(InfoShow(InfoMath.PICTURE, InfoMath.WEATHER, 0.1), at(40_100.0, traffic = false))
        // the clock alone
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 1.0), at(19_000.0, weather = false, traffic = false))
        assertEquals(InfoShow(InfoMath.PICTURE, InfoMath.CLOCK, 0.5), at(20_500.0, weather = false, traffic = false))
        assertEquals(picture, at(21_000.0, weather = false, traffic = false))
    }

    @Test fun laterPagesAreCutOffByTheNextCycle() {
        // 3 x 25 s does not fit into 60 s: the traffic page is cut short by the next clock page
        assertEquals(InfoShow(InfoMath.TRAFFIC, InfoMath.WEATHER, 1.0), at(59_999.0, every = 60, page = 25))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 0.0), at(60_000.0, every = 60, page = 25))
        assertEquals(InfoShow(InfoMath.CLOCK, InfoMath.PICTURE, 1.0), at(61_000.0, every = 60, page = 25))
        // a page longer than the cycle: only ever the clock
        for (ms in listOf(1_000.0, 30_000.0, 59_999.0, 100_000.0)) {
            assertEquals(InfoMath.CLOCK, at(ms, every = 60, page = 300).top)
        }
    }

    @Test fun nothingIsShownWhileOff() {
        for (ms in listOf(0.0, 500.0, 10_000.0, 30_000.0, 60_500.0)) {
            assertEquals(picture, InfoMath.schedule(t0 + ms, false, 300, 20, true, true))
        }
        assertEquals(picture, InfoMath.schedule(Double.NaN, true, 300, 20, true, true))
    }

    // ---------------------------------------------------------------- host

    private val processor = object : ImageProcessor {
        override fun process(src: File, dst: File): ImageSize = ImageSize(1, 1)
    }

    /** Sends [lines] and returns the state the host answers a final `getState` with. */
    private fun talk(server: HostServer, vararg lines: String): JSONObject {
        Socket(InetAddress.getLoopbackAddress(), server.controlPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            for (l in lines) out.write((l + "\n").toByteArray(Charsets.UTF_8))
            // a ping after the messages: once its pong is back they have all been handled
            out.write("{\"type\":\"ping\",\"t\":1}\n".toByteArray(Charsets.UTF_8))
            out.flush()
            while (true) {
                val o = JSONObject(reader.readLine() ?: throw AssertionError("closed"))
                if (o.optString("type") == "pong") break
            }
            out.write("{\"type\":\"getState\"}\n".toByteArray(Charsets.UTF_8))
            out.flush()
            var last: JSONObject? = null
            while (true) {
                val o = JSONObject(reader.readLine() ?: throw AssertionError("closed"))
                if (o.optString("type") != "state") continue
                last = o
                // states broadcast for the changes may still be on their way; the answer to getState is the newest
                if (!reader.ready()) {
                    Thread.sleep(50)
                    if (!reader.ready()) break
                }
            }
            return last!!
        }
    }

    @Test fun onlyAHostWithInfoSupportHasInfoAndTakesSetInfo() {
        val set = """{"type":"setInfo","on":true,"everySec":30,"lat":40.1,"lon":-105.2,"zoom":11,"key":"TOP_SECRET"}"""
        val phone = HostServer(tmp.newFolder("phone"), processor, 0, 0)
        phone.start()
        try {
            assertFalse(talk(phone, set).has("info"))
            assertNull(phone.snapshot().info)
            assertEquals("", phone.infoKey())
        } finally {
            phone.stop()
        }

        val dir = tmp.newFolder("desktop")
        val desktop = HostServer(dir, processor, 0, 0, infoSupport = object : InfoSupport {})
        desktop.start()
        try {
            val before = talk(desktop)
            assertEquals("off", before.getJSONObject("info").getString("weather"))
            val state = talk(desktop, set)
            assertFalse(state.toString().contains("TOP_SECRET"))
            val info = state.getJSONObject("info")
            assertEquals(true, info.getBoolean("on"))
            assertEquals(60, info.getInt("everySec"))
            assertEquals(40.1, info.getDouble("lat"), 0.0)
            assertEquals(true, info.getBoolean("hasKey"))
            assertEquals("waiting", info.getString("weather"))
            assertEquals("waiting", info.getString("traffic"))
            assertFalse(info.has("key"))
            // the desktop side reads the key and reports what it has
            assertEquals("TOP_SECRET", desktop.infoKey())
            val snap = desktop.snapshot().info
            assertNotNull(snap)
            assertEquals("", snap!!.key)
            assertTrue(snap.hasKey)
            val rev = desktop.snapshot().rev
            desktop.setInfoStatus("ok", "failed")
            assertEquals(rev + 1, desktop.snapshot().rev)
            desktop.setInfoStatus("ok", "failed") // unchanged: no new state
            assertEquals(rev + 1, desktop.snapshot().rev)
            val after = talk(desktop).getJSONObject("info")
            assertEquals("ok", after.getString("weather"))
            assertEquals("failed", after.getString("traffic"))
        } finally {
            desktop.stop()
        }
        // persisted with the key; a restart keeps the settings and starts waiting again
        val again = HostServer(dir, processor, 0, 0, infoSupport = object : InfoSupport {})
        again.start()
        try {
            assertEquals("TOP_SECRET", again.infoKey())
            val info = again.snapshot().info!!
            assertEquals(InfoState(true, 60, 20, 40.1, -105.2, 11, "", "waiting", "waiting", keyStored = true), info)
        } finally {
            again.stop()
        }
    }

    @Test fun showInfoReachesTheDesktopHostsPagesAndChangesNoState() {
        assertEquals(InfoMath.CLOCK, InfoMath.pageOf("clock"))
        assertEquals(InfoMath.WEATHER, InfoMath.pageOf("weather"))
        assertEquals(InfoMath.TRAFFIC, InfoMath.pageOf("traffic"))
        for (bad in listOf("Clock", "picture", "", null)) assertNull(InfoMath.pageOf(bad))

        val asked = java.util.Collections.synchronizedList(ArrayList<Int>())
        val desktop = HostServer(tmp.newFolder("show"), processor, 0, 0, infoSupport = object : InfoSupport {
            override fun showNow(page: Int) {
                asked.add(page)
            }
        })
        desktop.start()
        try {
            val rev = desktop.snapshot().rev
            talk(
                desktop, """{"type":"showInfo","page":"traffic"}""", """{"type":"showInfo","page":"clock"}""",
                """{"type":"showInfo","page":"map"}""", """{"type":"showInfo","page":2}""", """{"type":"showInfo"}"""
            )
            assertEquals(listOf(InfoMath.TRAFFIC, InfoMath.CLOCK), asked.toList())
            assertEquals(rev, desktop.snapshot().rev)
        } finally {
            desktop.stop()
        }
        // a phone host has no pages: ignored
        val phone = HostServer(tmp.newFolder("showPhone"), processor, 0, 0)
        phone.start()
        try {
            talk(phone, """{"type":"showInfo","page":"clock"}""")
        } finally {
            phone.stop()
        }
    }
}
