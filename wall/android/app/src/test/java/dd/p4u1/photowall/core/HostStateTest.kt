package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class HostStateTest {
    private val eps = 1e-9
    private fun hello(id: String, wMm: Double = 30.0, hMm: Double = 54.0, name: String = "n") =
        Hello(id, name, "android", 240, 432, wMm, hMm)

    @Test fun firstDeviceGetsDefaults() {
        val s = HostState()
        val d = s.hello(hello("a"))
        assertEquals(1, d.order)
        assertTrue(d.online)
        assertEquals(1.0, d.scale, eps)
        assertEquals(0.0, d.x, eps)
        assertEquals(0.0, d.y, eps)
        assertEquals(3.0, d.bezelX, eps)
        assertEquals(8.0, d.bezelY, eps)
        assertEquals(1L, s.rev())
    }

    @Test fun newDevicesArePlacedFiveMmRightOfBoundsTopAligned() {
        val s = HostState()
        s.hello(hello("a"))
        s.moveDevice("a", 10.0, 20.0)
        val before = Geometry.worldBounds(s.snapshot(1).devices)!!
        val b = s.hello(hello("b", wMm = 60.0, hMm = 100.0))
        val outer = Geometry.outerRect(b)
        assertEquals(before.right + 5.0, outer.left, eps)
        assertEquals(before.top, outer.top, eps)
        assertEquals(2, b.order)
        // third goes right of the union of the first two
        val before2 = Geometry.worldBounds(s.snapshot(1).devices)!!
        val c = s.hello(hello("c"))
        assertEquals(before2.right + 5.0, Geometry.outerRect(c).left, eps)
        assertEquals(before2.top, Geometry.outerRect(c).top, eps)
    }

    @Test fun orderIsLowestUnusedPositiveInteger() {
        val s = HostState()
        s.hello(hello("a")); s.hello(hello("b")); s.hello(hello("c"))
        s.setOnline("b", false)
        assertEquals(HostState.ForgetResult.REMOVED, s.forget("b"))
        assertEquals(2, s.hello(hello("d")).order)
        assertEquals(4, s.hello(hello("e")).order)
    }

    @Test fun reconnectKeepsOrderPositionAndCalibrationRefreshesTheRest() {
        val s = HostState()
        s.hello(hello("a"))
        s.hello(hello("b"))
        s.moveDevice("b", 77.0, 88.0)
        s.setDevice("b", 1.5, 4.0, 9.0)
        s.setOnline("b", false)
        val d = s.hello(Hello("b", "renamed", "ios", 432, 240, 55.0, 31.0))
        assertEquals(2, d.order)
        assertEquals(77.0, d.x, eps)
        assertEquals(88.0, d.y, eps)
        assertEquals(1.5, d.scale, eps)
        assertEquals(4.0, d.bezelX, eps)
        assertEquals(9.0, d.bezelY, eps)
        assertTrue(d.online)
        assertEquals("renamed", d.name)
        assertEquals("ios", d.platform)
        assertEquals(432, d.widthPx)
        assertEquals(240, d.heightPx)
        assertEquals(55.0, d.widthMm, eps)
        assertEquals(31.0, d.heightMm, eps)
        assertEquals(2, s.deviceCount())
    }

    @Test fun clamps() {
        val s = HostState()
        s.hello(hello("a"))
        s.setDevice("a", 99.0, -5.0, 51.0)
        var d = s.device("a")!!
        assertEquals(4.0, d.scale, eps)
        assertEquals(0.0, d.bezelX, eps)
        assertEquals(50.0, d.bezelY, eps)
        s.setDevice("a", 0.0, null, null)
        d = s.device("a")!!
        assertEquals(0.25, d.scale, eps)
        assertEquals(0.0, d.bezelX, eps)
        s.setBrightness(5.0)
        assertEquals(1.0, s.snapshot(1).brightness, eps)
        s.setBrightness(0.0)
        assertEquals(0.05, s.snapshot(1).brightness, eps)
        s.moveDevice("a", 1e300, -1e300)
        d = s.device("a")!!
        assertEquals(Limits.COORD_MAX, d.x, eps)
        assertEquals(-Limits.COORD_MAX, d.y, eps)
    }

    @Test fun setDeviceOnlyTouchesGivenFields() {
        val s = HostState()
        s.hello(hello("a"))
        assertTrue(s.setDevice("a", null, 1.5, null))
        val d = s.device("a")!!
        assertEquals(1.0, d.scale, eps)
        assertEquals(1.5, d.bezelX, eps)
        assertEquals(8.0, d.bezelY, eps)
    }

    @Test fun mutatorsReportChangesAndBumpRev() {
        val s = HostState()
        s.hello(hello("a"))
        val r0 = s.rev()
        assertFalse(s.setMode("photo"))
        assertFalse(s.setMode("bogus"))
        assertFalse(s.setMode(null))
        assertFalse(s.moveDevice("nope", 1.0, 1.0))
        assertFalse(s.moveDevice("a", 0.0, 0.0))
        assertFalse(s.moveDevice("a", Double.NaN, 0.0))
        assertFalse(s.setDevice("a", null, null, null))
        assertFalse(s.setDevice("a", Double.NaN, null, null))
        assertFalse(s.setDevice("nope", 2.0, null, null))
        assertFalse(s.setBrightness(1.0))
        assertFalse(s.setBrightness(Double.NaN))
        assertFalse(s.setOnline("a", true))
        assertEquals(r0, s.rev())
        assertTrue(s.setMode("arrange"))
        assertTrue(s.moveDevice("a", 1.0, 2.0))
        assertTrue(s.setDevice("a", 1.1, null, null))
        assertTrue(s.setBrightness(0.5))
        assertTrue(s.setOnline("a", false))
        assertEquals(r0 + 5, s.rev())
    }

    @Test fun forgetOnlyRemovesOfflineDevices() {
        val s = HostState()
        s.hello(hello("a"))
        assertEquals(HostState.ForgetResult.ONLINE, s.forget("a"))
        assertEquals(HostState.ForgetResult.NOT_FOUND, s.forget("zzz"))
        s.setOnline("a", false)
        assertEquals(HostState.ForgetResult.REMOVED, s.forget("a"))
        assertEquals(0, s.deviceCount())
    }

    @Test fun imageRevsIncreaseAndSnapshotCarriesPort() {
        val s = HostState()
        assertNull(s.snapshot(47802).image)
        assertEquals(1L, s.peekNextImageRev())
        assertEquals(1L, s.setImage(100, 50, "http://a"))
        assertEquals(2L, s.setImage(200, 100, "http://b"))
        assertEquals(ImageInfo(2, 200, 100, 1234, "http://b"), s.snapshot(1234).image!!.copy(at = 0))
    }

    @Test fun snapshotSortsByOrder() {
        val s = HostState()
        s.hello(hello("a")); s.hello(hello("b")); s.hello(hello("c"))
        s.setOnline("a", false); s.forget("a")
        s.hello(hello("z"))
        assertEquals(listOf(1, 2, 3), s.snapshot(1).devices.map { it.order })
        assertEquals(listOf("z", "b", "c"), s.snapshot(1).devices.map { it.id })
    }

    @Test fun persistAndRestore() {
        val s = HostState()
        s.hello(hello("a")); s.hello(hello("b"))
        s.moveDevice("b", 50.5, -4.0)
        s.setDevice("b", 1.25, 2.0, 6.5)
        s.setMode("arrange")
        s.setBrightness(0.35)
        s.setImage(2048, 1365, "https://example.com/x.jpg")
        val r = HostState.restore(s.toPersistJson())
        val snap = r.snapshot(9)
        assertEquals(Mode.PHOTO, snap.mode) // always restored as photo
        assertEquals(0.35, snap.brightness, eps)
        assertEquals(ImageInfo(1, 2048, 1365, 9, "https://example.com/x.jpg"), snap.image!!.copy(at = 0))
        assertEquals(s.snapshot(9).image, snap.image) // image.at survives a restart
        assertEquals(s.rev(), r.rev())
        val expected = s.snapshot(9).devices.map { it.copy(online = false) }
        assertEquals(expected, snap.devices)
        // image revs are never reused, even after the image is dropped
        r.clearImage()
        assertNull(r.snapshot(9).image)
        val again = HostState.restore(r.toPersistJson())
        assertNull(again.snapshot(9).image)
        assertEquals(2L, again.setImage(1, 1, "http://c"))
    }

    @Test fun camerasDefaultOffChangeBumpsRevAndPersist() {
        val s = HostState()
        assertFalse(s.cameras())
        assertFalse(s.snapshot(9).cameras)
        val rev = s.rev()
        assertFalse(s.setCameras(false))
        assertEquals(rev, s.rev())
        assertTrue(s.setCameras(true))
        assertEquals(rev + 1, s.rev())
        assertFalse(s.setCameras(true))
        assertTrue(s.snapshot(9).cameras)
        assertTrue(HostState.restore(s.toPersistJson()).snapshot(9).cameras)
        s.setCameras(false)
        assertFalse(HostState.restore(s.toPersistJson()).cameras())
        // state written by older versions has no field: off
        assertFalse(HostState.restore("{\"version\":1,\"rev\":3}").cameras())
        assertFalse(HostState.restore("{\"version\":1,\"rev\":3,\"cameras\":\"yes\"}").cameras())
    }

    @Test fun removedSensingFieldsInAPersistedStateAreTolerated() {
        val old = "{\"version\":1,\"rev\":7,\"cameras\":true," +
            "\"effects\":{\"drift\":false,\"audience\":true,\"window\":true}," +
            "\"calibration\":{\"faceScale\":1.2,\"cameras\":{\"a\":{\"a\":1.1,\"b\":0.1,\"dy\":2}},\"at\":5}}"
        val s = HostState.restore(old)
        assertEquals(7L, s.rev())
        assertTrue(s.cameras())
        assertEquals(Effects(drift = false, window = true), s.snapshot(9).effects)
        val again = JSONObject(s.toPersistJson())
        assertFalse(again.has("calibration"))
        assertFalse(again.getJSONObject("effects").has("audience"))
    }

    @Test fun restoreToleratesGarbage() {
        assertEquals(0, HostState.restore(null).deviceCount())
        assertEquals(0, HostState.restore("").deviceCount())
        assertEquals(0, HostState.restore("not json").deviceCount())
        assertEquals(0, HostState.restore("[]").deviceCount())
        val odd = """{"brightness":44,"devices":[7,{"id":"a","order":1,"widthPx":1,"heightPx":1,"widthMm":1,
            "heightMm":1,"scale":100,"bezelX":-3,"x":1e99},{"id":"dup","order":1,"widthPx":1,"heightPx":1,
            "widthMm":1,"heightMm":1},{"id":"bad","order":0,"widthPx":1,"heightPx":1,"widthMm":1,"heightMm":1}]}"""
        val r = HostState.restore(odd)
        assertEquals(1.0, r.snapshot(1).brightness, eps)
        val d = r.snapshot(1).devices.single()
        assertEquals("a", d.id)
        assertEquals(4.0, d.scale, eps)
        assertEquals(0.0, d.bezelX, eps)
        assertEquals(Limits.COORD_MAX, d.x, eps)
        assertFalse(d.online)
    }

    @Test fun concurrentMutationIsConsistent() {
        val s = HostState()
        val n = 8
        val per = 200
        val start = CountDownLatch(1)
        val threads = (0 until n).map { t ->
            thread {
                start.await()
                for (i in 0 until per) {
                    s.hello(hello("d$t-${i % 5}"))
                    s.moveDevice("d$t-${i % 5}", i.toDouble(), t.toDouble())
                    s.snapshot(1)
                    s.toPersistJson()
                }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        val snap = s.snapshot(1)
        assertEquals(n * 5, snap.devices.size)
        assertEquals((1..n * 5).toList(), snap.devices.map { it.order })
        assertEquals(n * 5, snap.devices.map { it.id }.toSet().size)
    }

    private fun rotatable(): HostState {
        val s = HostState()
        s.hello(Hello("a", "n", "android", 240, 432, 30.0, 54.0))
        s.moveDevice("a", 10.0, 20.0)
        s.setDevice("a", 1.5, 3.0, 8.0)
        return s
    }

    private fun centre(d: Device) = Pair(d.x + d.widthMm * d.scale / 2, d.y + d.heightMm * d.scale / 2)

    @Test fun newDeviceHasRotationZero() {
        assertEquals(0, HostState().hello(hello("a")).rotation)
    }

    @Test fun everyParityChangeSwapsSizesAndBezelsAndKeepsCentre() {
        for ((from, to) in listOf(0 to 90, 0 to 270, 180 to 90, 180 to 270, 90 to 0, 90 to 180, 270 to 0, 270 to 180)) {
            val s = rotatable()
            if (from != 0) s.setDevice("a", null, null, null, from)
            val before = s.device("a")!!
            assertEquals(from, before.rotation)
            val rev = s.rev()
            assertTrue("$from->$to", s.setDevice("a", null, null, null, to))
            val after = s.device("a")!!
            assertEquals(to, after.rotation)
            assertEquals(before.heightPx, after.widthPx)
            assertEquals(before.widthPx, after.heightPx)
            assertEquals(before.heightMm, after.widthMm, eps)
            assertEquals(before.widthMm, after.heightMm, eps)
            assertEquals(before.bezelY, after.bezelX, eps)
            assertEquals(before.bezelX, after.bezelY, eps)
            assertEquals(before.scale, after.scale, eps)
            assertEquals(before.order, after.order)
            assertEquals(centre(before).first, centre(after).first, eps)
            assertEquals(centre(before).second, centre(after).second, eps)
            assertEquals(rev + 1, s.rev())
        }
    }

    @Test fun parityChangeExactNumbers() {
        val s = rotatable() // 30x54 mm at scale 1.5 => 45x81 at (10,20); centre (32.5, 60.5)
        s.setDevice("a", null, null, null, 90)
        val d = s.device("a")!!
        assertEquals(432, d.widthPx)
        assertEquals(240, d.heightPx)
        assertEquals(54.0, d.widthMm, eps)
        assertEquals(30.0, d.heightMm, eps)
        assertEquals(8.0, d.bezelX, eps)
        assertEquals(3.0, d.bezelY, eps)
        assertEquals(32.5 - 40.5, d.x, eps)
        assertEquals(60.5 - 22.5, d.y, eps)
    }

    @Test fun sameParityChangeAltersOnlyRotation() {
        for ((from, to) in listOf(0 to 180, 180 to 0, 90 to 270, 270 to 90)) {
            val s = rotatable()
            if (from != 0) s.setDevice("a", null, null, null, from)
            val before = s.device("a")!!
            assertTrue(s.setDevice("a", null, null, null, to))
            assertEquals(before.copy(rotation = to), s.device("a")!!)
        }
    }

    @Test fun invalidOrUnchangedRotationIsIgnored() {
        val s = rotatable()
        val before = s.device("a")!!
        val rev = s.rev()
        for (bad in listOf(45, 360, -90, 1, 91)) assertFalse(s.setDevice("a", null, null, null, bad))
        assertFalse(s.setDevice("a", null, null, null, 0))
        assertFalse(s.setDevice("nope", null, null, null, 90))
        assertEquals(before, s.device("a")!!)
        assertEquals(rev, s.rev())
        // an invalid rotation does not stop the other fields in the same message
        assertTrue(s.setDevice("a", 2.0, null, null, 45))
        assertEquals(before.copy(scale = 2.0), s.device("a")!!)
    }

    @Test fun calibrationInSameMessageAppliesBeforeTheSwap() {
        val s = rotatable()
        s.setDevice("a", null, 1.0, 9.0, 90)
        val d = s.device("a")!!
        assertEquals(9.0, d.bezelX, eps)
        assertEquals(1.0, d.bezelY, eps)
    }

    @Test fun fullTurnReturnsToTheStart() {
        val s = rotatable()
        val start = s.device("a")!!
        for (r in listOf(90, 180, 270, 0)) s.setDevice("a", null, null, null, r)
        val end = s.device("a")!!
        assertEquals(start.copy(x = end.x, y = end.y), end)
        assertEquals(start.x, end.x, 1e-9)
        assertEquals(start.y, end.y, 1e-9)
    }

    @Test fun helloAfterRotationConfirmsSizeAndKeepsRotationAndPosition() {
        val s = rotatable()
        s.setDevice("a", null, null, null, 90)
        val swapped = s.device("a")!!
        val d = s.hello(Hello("a", "n", "android", 432, 240, 54.0, 30.0))
        assertEquals(swapped, d)
    }

    @Test fun rotationPersistsAndOldStateWithoutTheFieldLoadsAsZero() {
        val s = rotatable()
        s.hello(hello("b"))
        s.setDevice("a", null, null, null, 270)
        val json = s.toPersistJson()
        val r = HostState.restore(json)
        assertEquals(270, r.device("a")!!.rotation)
        assertEquals(0, r.device("b")!!.rotation)
        assertEquals(s.snapshot(1).devices.map { it.copy(online = false) }, r.snapshot(1).devices)

        // state written by the previous app version: no rotation key at all
        val o = org.json.JSONObject(json)
        val arr = o.getJSONArray("devices")
        for (i in 0 until arr.length()) arr.getJSONObject(i).remove("rotation")
        val old = HostState.restore(o.toString())
        assertEquals(2, old.deviceCount())
        assertEquals(0, old.device("a")!!.rotation)
        assertEquals(s.device("a")!!.copy(online = false, rotation = 0), old.device("a")!!)
        // garbage in the file is treated as 0 too
        arr.getJSONObject(0).put("rotation", 45)
        assertEquals(0, HostState.restore(o.toString()).snapshot(1).devices[0].rotation)
    }

    @Test fun chimesDefaultTrueAndSetDeviceTogglesIt() {
        val s = HostState()
        assertTrue(s.hello(hello("a")).chimes)
        val rev = s.rev()
        assertTrue(s.setDevice("a", null, null, null, null, false))
        assertFalse(s.device("a")!!.chimes)
        assertEquals(rev + 1, s.rev())
        assertFalse(s.setDevice("a", null, null, null, null, false)) // unchanged
        assertFalse(s.setDevice("a", null, null, null, null, null))
        assertFalse(s.setDevice("nope", null, null, null, null, true))
        // other fields leave it alone; hello keeps it
        assertTrue(s.setDevice("a", 1.5, null, null))
        assertFalse(s.device("a")!!.chimes)
        assertFalse(s.hello(hello("a")).chimes)
        assertTrue(s.setDevice("a", null, null, null, null, true))
        assertTrue(s.device("a")!!.chimes)
    }

    @Test fun chimesPersistsAndOldStateWithoutTheFieldLoadsAsTrue() {
        val s = HostState()
        s.hello(hello("a"))
        s.hello(hello("b"))
        s.setDevice("a", null, null, null, null, false)
        val json = s.toPersistJson()
        val r = HostState.restore(json)
        assertFalse(r.device("a")!!.chimes)
        assertTrue(r.device("b")!!.chimes)

        val o = org.json.JSONObject(json)
        val arr = o.getJSONArray("devices")
        for (i in 0 until arr.length()) arr.getJSONObject(i).remove("chimes")
        val old = HostState.restore(o.toString())
        assertEquals(2, old.deviceCount())
        assertTrue(old.device("a")!!.chimes)
        assertEquals(s.device("a")!!.copy(online = false, chimes = true), old.device("a")!!)
        arr.getJSONObject(0).put("chimes", "no")
        assertTrue(HostState.restore(o.toString()).snapshot(1).devices[0].chimes)
    }
}
