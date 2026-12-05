package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ProtocolTest {
    @Test fun helloRoundTrip() {
        val h = Hello("id-1", "Jelly-Pro", "android", 240, 432, 30.5, 54.9)
        val line = Protocol.hello(h)
        assertFalse(line.contains("\n"))
        val o = Protocol.parse(line)!!
        assertEquals("hello", Protocol.type(o))
        assertEquals(h, Protocol.decodeHello(o))
    }

    @Test fun helloValidation() {
        fun hello(mod: (JSONObject) -> Unit): Hello? {
            val o = JSONObject(Protocol.hello(Hello("id", "n", "ios", 100, 200, 50.0, 100.0)))
            mod(o)
            return Protocol.decodeHello(o)
        }
        assertNotNull(hello { })
        assertNull(hello { it.remove("id") })
        assertNull(hello { it.put("id", "") })
        assertNull(hello { it.put("id", 5) })
        assertNull(hello { it.put("id", "x".repeat(65)) })
        assertNull(hello { it.put("widthPx", 0) })
        assertNull(hello { it.put("heightPx", -4) })
        assertNull(hello { it.put("widthPx", "240") })
        assertNull(hello { it.put("widthMm", 0.0) })
        assertNull(hello { it.remove("heightMm") })
        assertNull(hello { it.put("widthPx", 1e12) })
        assertEquals("Device", hello { it.remove("name") }!!.name)
        assertEquals("unknown", hello { it.remove("platform") }!!.platform)
        assertEquals(64, hello { it.put("name", "y".repeat(500)) }!!.name.length)
        assertEquals("ab", hello { it.put("name", "a\u0000\nb") }!!.name)
        // integral doubles are accepted for pixel sizes
        assertEquals(240, hello { it.put("widthPx", 240.0) }!!.widthPx)
    }

    @Test fun parseRejectsGarbage() {
        assertNull(Protocol.parse(""))
        assertNull(Protocol.parse("   "))
        assertNull(Protocol.parse("hello"))
        assertNull(Protocol.parse("[1,2]"))
        assertNull(Protocol.parse("{"))
        assertNull(Protocol.parse("{\"type\":5}"))
        assertNull(Protocol.parse("{\"nope\":1}"))
        assertNull(Protocol.parse("42"))
        assertNotNull(Protocol.parse("  {\"type\":\"ping\"}\r"))
        assertNotNull(Protocol.parse("{\"type\":\"someFutureThing\",\"extra\":[1,2,3]}"))
    }

    @Test fun frameMessagesEncodeExpectedFields() {
        assertEquals("ping", Protocol.type(Protocol.parse(Protocol.ping())!!))
        assertEquals("pong", Protocol.type(Protocol.parse(Protocol.pong())!!))
        val m = JSONObject(Protocol.moveDevice("a", 1.5, -2.25))
        assertEquals("moveDevice", m.getString("type"))
        assertEquals("a", m.getString("id"))
        assertEquals(1.5, m.getDouble("x"), 0.0)
        assertEquals(-2.25, m.getDouble("y"), 0.0)
        val s = JSONObject(Protocol.setDevice("a", scale = 1.25))
        assertEquals(1.25, s.getDouble("scale"), 0.0)
        assertFalse(s.has("bezelX"))
        assertFalse(s.has("bezelY"))
        val s2 = JSONObject(Protocol.setDevice("a", bezelX = 2.0, bezelY = 9.5))
        assertFalse(s2.has("scale"))
        assertEquals(2.0, s2.getDouble("bezelX"), 0.0)
        assertEquals(9.5, s2.getDouble("bezelY"), 0.0)
        assertEquals("arrange", JSONObject(Protocol.setMode(Mode.ARRANGE)).getString("mode"))
        assertEquals("http://x/y.jpg", JSONObject(Protocol.setImage("http://x/y.jpg")).getString("url"))
        assertEquals(0.35, JSONObject(Protocol.setBrightness(0.35)).getDouble("value"), 0.0)
        assertEquals("zz", JSONObject(Protocol.forget("zz")).getString("id"))
        val e = JSONObject(Protocol.error("bad \"thing\"\nline2"))
        assertEquals("error", e.getString("type"))
        assertEquals("bad \"thing\"\nline2", e.getString("message"))
        assertFalse(Protocol.error("a\nb").contains("\n"))
    }

    @Test fun stateRoundTrip() {
        val state = WallState(
            42, Mode.ARRANGE, 0.6, ImageInfo(3, 2048, 1365, 47802, "http://example.com/a.jpg"),
            listOf(dev("a", order = 1), dev("b", x = 41.5, y = -3.25, order = 2, online = false, scale = 1.07))
        )
        val line = Protocol.encodeState(state)
        assertFalse(line.contains("\n"))
        assertEquals(state, Protocol.decodeState(Protocol.parse(line)!!))
    }

    @Test fun stateCarriesCamerasAndMissingOrInvalidMeansFalse() {
        val on = WallState(1, Mode.PHOTO, 1.0, null, emptyList(), cameras = true)
        val line = Protocol.encodeState(on)
        assertTrue(JSONObject(line).getBoolean("cameras"))
        assertTrue(Protocol.decodeState(Protocol.parse(line)!!)!!.cameras)
        val off = JSONObject(Protocol.encodeState(on.copy(cameras = false)))
        assertTrue(off.has("cameras"))
        assertFalse(off.getBoolean("cameras"))
        assertFalse(WallState(1, Mode.PHOTO, 1.0, null, emptyList()).cameras)
        fun decode(extra: String) = Protocol.decodeState(JSONObject("{\"type\":\"state\",\"rev\":1$extra}"))!!.cameras
        assertFalse(decode(""))
        assertFalse(decode(",\"cameras\":null"))
        assertFalse(decode(",\"cameras\":\"true\""))
        assertFalse(decode(",\"cameras\":1"))
        assertTrue(decode(",\"cameras\":true"))
    }

    @Test fun setCamerasMessage() {
        val o = JSONObject(Protocol.setCameras(true))
        assertEquals("setCameras", o.getString("type"))
        assertTrue(o.getBoolean("on"))
        assertFalse(JSONObject(Protocol.setCameras(false)).getBoolean("on"))
    }

    @Test fun stateWithNullImage() {
        val line = Protocol.encodeState(WallState(1, Mode.PHOTO, 1.0, null, emptyList()))
        assertTrue(JSONObject(line).isNull("image"))
        assertTrue(JSONObject(line).has("image"))
        val s = Protocol.decodeState(Protocol.parse(line)!!)!!
        assertNull(s.image)
        assertTrue(s.devices.isEmpty())
    }

    @Test fun stateDecodeMatchesSpecExampleAndIgnoresUnknownFields() {
        val line = """{"type":"state","rev":42,"mode":"photo","brightness":0.6,"future":{"a":1},
            "image":{"rev":3,"width":2048,"height":1365,"port":47802,"url":"http://x","extra":true},
            "devices":[{"id":"abc","name":"Jelly-Pro","platform":"android","order":1,"online":true,
            "widthPx":240,"heightPx":432,"widthMm":30.5,"heightMm":54.9,"scale":1.0,"x":0.0,"y":0.0,
            "bezelX":3.0,"bezelY":8.0,"colour":"red"}]}""".replace("\n", " ")
        val s = Protocol.decodeState(Protocol.parse(line)!!)!!
        assertEquals(42L, s.rev)
        assertEquals(Mode.PHOTO, s.mode)
        assertEquals(0.6, s.brightness, 0.0)
        assertEquals(ImageInfo(3, 2048, 1365, 47802, "http://x"), s.image)
        val d = s.devices.single()
        assertEquals(Device("abc", "Jelly-Pro", "android", 1, true, 240, 432, 30.5, 54.9, 1.0, 0.0, 0.0, 3.0, 8.0), d)
    }

    @Test fun stateDecodeIsDefensive() {
        val line = """{"type":"state","mode":"weird","brightness":99,"image":{"rev":1,"width":0,"height":5},
            "devices":[5,{"id":"ok","widthPx":10,"heightPx":10,"widthMm":5,"heightMm":5},
            {"id":"zeroWidth","widthPx":10,"heightPx":10,"widthMm":0,"heightMm":5},
            {"id":"zeroScale","widthPx":10,"heightPx":10,"widthMm":5,"heightMm":5,"scale":0},
            {"widthPx":10}]}""".replace("\n", " ")
        val s = Protocol.decodeState(Protocol.parse(line)!!)!!
        assertEquals(Mode.PHOTO, s.mode)
        assertEquals(1.0, s.brightness, 0.0)
        assertNull(s.image)
        assertEquals(listOf("ok"), s.devices.map { it.id })
        assertNull(Protocol.decodeState(JSONObject("{\"type\":\"pong\"}")))
    }

    @Test fun httpUrlValidation() {
        assertTrue(Protocol.isHttpUrl("http://example.com/a.jpg"))
        assertTrue(Protocol.isHttpUrl("HTTPS://example.com/a.jpg?x=1"))
        assertTrue(Protocol.isHttpUrl("http://192.168.1.2:8000/a.png"))
        assertFalse(Protocol.isHttpUrl(null))
        assertFalse(Protocol.isHttpUrl(""))
        assertFalse(Protocol.isHttpUrl("file:///etc/passwd"))
        assertFalse(Protocol.isHttpUrl("ftp://example.com/a.jpg"))
        assertFalse(Protocol.isHttpUrl("content://media/1"))
        assertFalse(Protocol.isHttpUrl("javascript:alert(1)"))
        assertFalse(Protocol.isHttpUrl("example.com/a.jpg"))
        assertFalse(Protocol.isHttpUrl("http:///nohost"))
        assertFalse(Protocol.isHttpUrl("http://exa mple.com/"))
        assertFalse(Protocol.isHttpUrl("http://example.com/" + "a".repeat(3000)))
    }

    @Test fun imagePathParsing() {
        assertEquals(7L, HostServer.parseImagePath("/image/7"))
        assertEquals(123456789012345678L, HostServer.parseImagePath("/image/123456789012345678"))
        for (bad in listOf(
            "/", "/image", "/image/", "/image/abc", "/image/7/", "/image/7?x=1", "/image/-1", "/image/+1",
            "/image/../state.json", "/image/7/../../state.json", "/../image/7", "/image/%37", "image/7",
            "/IMAGE/7", "/image/1234567890123456789", "/image/7 ", "/state.json", "//image/7"
        )) {
            assertNull(bad, HostServer.parseImagePath(bad))
        }
    }

    @Test fun lineReaderSplitsLinesAndStripsCr() {
        val r = LineReader(ByteArrayInputStream("one\r\ntwo\n\nlast".toByteArray()), 100)
        assertEquals("one", r.readLine())
        assertEquals("two", r.readLine())
        assertEquals("", r.readLine())
        assertEquals("last", r.readLine())
        assertNull(r.readLine())
    }

    @Test fun lineReaderHandlesUtf8AndLongLinesAcrossBuffers() {
        val long = "é".repeat(10_000)
        val r = LineReader(ByteArrayInputStream("$long\nx\n".toByteArray(Charsets.UTF_8)), 64 * 1024)
        assertEquals(long, r.readLine())
        assertEquals("x", r.readLine())
    }

    @Test(expected = LineTooLongException::class)
    fun lineReaderRejectsOversizedLine() {
        LineReader(ByteArrayInputStream(ByteArray(5000) { 'a'.code.toByte() }), 1000).readLine()
    }

    @Test fun lineReaderRawReadDrainsBufferFirst() {
        val r = LineReader(ByteArrayInputStream("head\nBODY".toByteArray()), 100)
        assertEquals("head", r.readLine())
        val buf = ByteArray(10)
        val n = r.read(buf, 0, 10)
        assertEquals("BODY", String(buf, 0, n))
        assertEquals(-1, r.read(buf, 0, 10))
    }

    @Test fun rotationFieldParsing() {
        fun rot(json: String) = Protocol.rotation(JSONObject(json))
        assertEquals(0, rot("{\"rotation\":0}"))
        assertEquals(90, rot("{\"rotation\":90}"))
        assertEquals(180, rot("{\"rotation\":180}"))
        assertEquals(270, rot("{\"rotation\":270}"))
        assertEquals(90, rot("{\"rotation\":90.0}"))
        for (bad in listOf("{}", "{\"rotation\":45}", "{\"rotation\":360}", "{\"rotation\":-90}", "{\"rotation\":90.5}",
            "{\"rotation\":\"90\"}", "{\"rotation\":null}", "{\"rotation\":true}", "{\"rotation\":[90]}", "{\"rotation\":1e99}")) {
            assertNull(bad, rot(bad))
        }
    }

    @Test fun setDeviceEncodesRotationOnlyWhenGiven() {
        val r = JSONObject(Protocol.setDevice("a", rotation = 270))
        assertEquals("setDevice", r.getString("type"))
        assertEquals(270, r.getInt("rotation"))
        assertFalse(r.has("scale"))
        assertFalse(r.has("bezelX"))
        assertFalse(JSONObject(Protocol.setDevice("a", scale = 1.0)).has("rotation"))
        assertEquals(0, JSONObject(Protocol.setDevice("a", rotation = 0)).getInt("rotation"))
    }

    @Test fun stateCarriesRotationAndMissingOrInvalidMeansZero() {
        val state = WallState(
            1, Mode.PHOTO, 1.0, null,
            listOf(dev("a", order = 1).copy(rotation = 90), dev("b", order = 2).copy(rotation = 270), dev("c", order = 3))
        )
        val line = Protocol.encodeState(state)
        val arr = JSONObject(line).getJSONArray("devices")
        assertEquals(90, arr.getJSONObject(0).getInt("rotation"))
        assertEquals(0, arr.getJSONObject(2).getInt("rotation"))
        assertEquals(state, Protocol.decodeState(Protocol.parse(line)!!))

        fun decode(rotationJson: String): Int {
            val l = "{\"type\":\"state\",\"devices\":[{\"id\":\"a\",\"widthPx\":10,\"heightPx\":20,\"widthMm\":5,\"heightMm\":9$rotationJson}]}"
            return Protocol.decodeState(Protocol.parse(l)!!)!!.devices.single().rotation
        }
        assertEquals(0, decode(""))
        assertEquals(180, decode(",\"rotation\":180"))
        assertEquals(0, decode(",\"rotation\":45"))
        assertEquals(0, decode(",\"rotation\":\"90\""))
        assertEquals(0, decode(",\"rotation\":null"))
    }

    @Test fun rotateControlWraps() {
        assertEquals(90, Rotation.next(0))
        assertEquals(180, Rotation.next(90))
        assertEquals(270, Rotation.next(180))
        assertEquals(0, Rotation.next(270))
        assertEquals(0, Rotation.next(33))
        assertTrue(Rotation.isLandscape(90) && Rotation.isLandscape(270))
        assertFalse(Rotation.isLandscape(0) || Rotation.isLandscape(180))
        assertFalse(Rotation.isValid(360) || Rotation.isValid(-90) || Rotation.isValid(1))
    }

    @Test fun deviceChimesDefaultTrueRoundTripAndMissingOrInvalidMeansTrue() {
        assertTrue(dev("a", order = 1).chimes)
        val state = WallState(1, Mode.PHOTO, 1.0, null, listOf(dev("a", order = 1).copy(chimes = false), dev("b", order = 2)))
        val line = Protocol.encodeState(state)
        val arr = JSONObject(line).getJSONArray("devices")
        assertFalse(arr.getJSONObject(0).getBoolean("chimes"))
        assertTrue(arr.getJSONObject(1).getBoolean("chimes"))
        assertEquals(state, Protocol.decodeState(Protocol.parse(line)!!))

        fun decode(chimesJson: String): Boolean {
            val l = "{\"type\":\"state\",\"devices\":[{\"id\":\"a\",\"widthPx\":10,\"heightPx\":20,\"widthMm\":5,\"heightMm\":9$chimesJson}]}"
            return Protocol.decodeState(Protocol.parse(l)!!)!!.devices.single().chimes
        }
        assertTrue(decode(""))
        assertFalse(decode(",\"chimes\":false"))
        assertTrue(decode(",\"chimes\":true"))
        assertTrue(decode(",\"chimes\":\"false\""))
        assertTrue(decode(",\"chimes\":0"))
        assertTrue(decode(",\"chimes\":null"))
    }

    @Test fun setDeviceEncodesChimesOnlyWhenGiven() {
        val o = JSONObject(Protocol.setDevice("a", chimes = false))
        assertEquals("setDevice", o.getString("type"))
        assertFalse(o.getBoolean("chimes"))
        assertFalse(o.has("scale"))
        assertFalse(o.has("rotation"))
        assertTrue(JSONObject(Protocol.setDevice("a", chimes = true)).getBoolean("chimes"))
        assertFalse(JSONObject(Protocol.setDevice("a", scale = 1.0)).has("chimes"))
    }
}
