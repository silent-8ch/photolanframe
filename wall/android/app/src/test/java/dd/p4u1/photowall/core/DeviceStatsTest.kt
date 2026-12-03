package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatsTest {
    @Test fun encodeWritesEveryFieldWithNullsForUnknowns() {
        val o = JSONObject(DeviceStatsCodec.encode(DeviceStats(battery = 0.5, charging = false, fps = 24.96, mode = "LOCAL", uptimeS = 12.5)))
        assertEquals("deviceStats", o.getString("type"))
        assertEquals(0.5, o.getDouble("battery"), 0.0)
        assertEquals(false, o.getBoolean("charging"))
        assertTrue(o.isNull("tempC"))
        assertTrue(o.isNull("thermal"))
        assertEquals(25.0, o.getDouble("fps"), 1e-9)
        assertEquals("LOCAL", o.getString("mode"))
        assertEquals(12.5, o.getDouble("uptimeS"), 0.0)
        assertTrue("at and stream are host-only", !o.has("at") && !o.has("stream"))
    }

    @Test fun encodeDecodeRoundTrip() {
        val s = DeviceStats(0.25, true, 41.2, "serious", 60.0, "STREAM", 3600.0)
        assertEquals(s, DeviceStatsCodec.decode(JSONObject(DeviceStatsCodec.encode(s))))
    }

    @Test fun decodeTidiesJunk() {
        val d = DeviceStatsCodec.decode(
            JSONObject("{\"battery\":-3,\"charging\":1,\"tempC\":500,\"thermal\":\"Nominal\",\"fps\":5000,\"mode\":\"stream\",\"uptimeS\":-1}")
        )
        assertEquals(DeviceStats(battery = 0.0), d)
        assertEquals(DeviceStats(), DeviceStatsCodec.decode(JSONObject("{}")))
    }

    @Test fun nonFiniteValuesNeverReachTheWire() {
        val o = JSONObject(DeviceStatsCodec.encode(DeviceStats(fps = Double.NaN, tempC = Double.POSITIVE_INFINITY)))
        assertTrue(o.isNull("fps"))
        assertTrue(o.isNull("tempC"))
    }

    @Test fun toJsonCarriesAtAndStream() {
        val o = DeviceStatsCodec.toJson(DeviceStats(battery = 1.0, at = 1234L, stream = StreamNumbers(1, 29.94, 30, 2, 3)))
        assertEquals(1234L, o.getLong("at"))
        val st = o.getJSONObject("stream")
        assertEquals(1, st.getInt("level"))
        assertEquals(29.9, st.getDouble("fps"), 1e-9)
        assertEquals(30, st.getInt("shown"))
        assertEquals(2, st.getInt("late"))
        assertEquals(3, st.getInt("dropped"))
        val none = DeviceStatsCodec.toJson(DeviceStats())
        assertTrue(none.isNull("at") && none.isNull("stream") && none.isNull("battery"))
    }

    @Test fun stateEncodesStatsOnlyForDevicesThatHaveThem() {
        val dev = Device("a", "A", "android", 1, true, 100, 200, 50.0, 100.0, 1.0, 0.0, 0.0, 3.0, 8.0)
        val base = WallState(1, Mode.PHOTO, 1.0, null, listOf(dev, dev.copy(id = "b")))
        val o = JSONObject(Protocol.encodeState(base.copy(stats = mapOf("a" to DeviceStats(thermal = "fair", at = 5L)))))
        val arr = o.getJSONArray("devices")
        assertEquals("fair", arr.getJSONObject(0).getJSONObject("stats").getString("thermal"))
        assertTrue(!arr.getJSONObject(1).has("stats"))
        // frames still decode it
        assertEquals(2, Protocol.decodeState(o)!!.devices.size)
    }

    @Test fun androidMappings() {
        assertEquals("nominal", DeviceStatsCodec.thermalFromAndroid(0))
        assertEquals("nominal", DeviceStatsCodec.thermalFromAndroid(1))
        assertEquals("fair", DeviceStatsCodec.thermalFromAndroid(2))
        assertEquals("serious", DeviceStatsCodec.thermalFromAndroid(3))
        for (s in 4..6) assertEquals("critical", DeviceStatsCodec.thermalFromAndroid(s))
        assertNull(DeviceStatsCodec.thermalFromAndroid(-1))
        assertNull(DeviceStatsCodec.thermalFromAndroid(7))
        assertEquals(31.5, DeviceStatsCodec.tempFromAndroid(315)!!, 1e-9)
        assertNull(DeviceStatsCodec.tempFromAndroid(0))
        assertEquals(0.82, DeviceStatsCodec.batteryFromAndroid(82, 100)!!, 1e-9)
        assertNull(DeviceStatsCodec.batteryFromAndroid(-1, 100))
        assertNull(DeviceStatsCodec.batteryFromAndroid(50, 0))
        assertEquals(1.0, DeviceStatsCodec.batteryFromAndroid(120, 100)!!, 0.0)
    }

    @Test fun streamNumbersFromAReport() {
        assertEquals(StreamNumbers(2, 30.0, 28, 1, 2), DeviceStatsCodec.streamNumbers(2, 30, 1000.0, intArrayOf(28, 1, 2, 4)))
        assertEquals(StreamNumbers(0, 0.0, 0, 0, 0), DeviceStatsCodec.streamNumbers(0, 5, 0.0, intArrayOf(-1)))
    }
}
