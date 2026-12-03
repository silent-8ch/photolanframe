package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenseTest {
    @Test fun centredFaceIsOnAxis() {
        val f = SenseCodec.face(0.45, 0.4, 0.1, 0.2, 60.0, 45.0)
        assertEquals(0.0, f.ax, 1e-9)
        assertEquals(0.0, f.ay, 1e-9)
    }

    @Test fun edgeOfTheFrameIsHalfTheFov() {
        // a zero-size box at the right edge / bottom edge
        val f = SenseCodec.face(1.0, 1.0, 0.0, 0.0, 60.0, 45.0)
        assertEquals(30.0, f.ax, 1e-9)
        assertEquals(22.5, f.ay, 1e-9)
        val g = SenseCodec.face(0.0, 0.0, 0.0, 0.0, 60.0, 45.0)
        assertEquals(-30.0, g.ax, 1e-9)
        assertEquals(-22.5, g.ay, 1e-9)
        // the full width is the whole fov
        assertEquals(60.0, SenseCodec.face(0.0, 0.0, 1.0, 1.0, 60.0, 45.0).aw, 1e-9)
    }

    @Test fun encodeDecodeRoundTrip() {
        val r = SenseReport(SenseCodec.OK, 62.0, 48.0, listOf(SenseCodec.face(0.41, 0.3, 0.12, 0.16, 62.0, 48.0, 12.0, null)))
        val o = JSONObject(SenseCodec.encode(r))
        assertEquals("sense", o.getString("type"))
        assertTrue(o.getJSONArray("faces").getJSONObject(0).isNull("roll"))
        val back = SenseCodec.decode(o)
        assertEquals(r.status, back.status)
        assertEquals(62.0, back.hfov!!, 0.0)
        val a = r.faces[0]; val b = back.faces[0]
        assertEquals(a.x, b.x, 1e-4); assertEquals(a.ax, b.ax, 0.01); assertEquals(a.aw, b.aw, 0.01)
        assertEquals(12.0, b.yaw!!, 0.0); assertNull(b.roll)
    }

    @Test fun decodeValidates() {
        val faces = (0 until 12).joinToString(",") { "{\"x\":0.1,\"y\":0.1,\"w\":0.1,\"h\":0.1}" }
        val r = SenseCodec.decode(JSONObject("{\"status\":\"ok\",\"hfov\":500,\"vfov\":40,\"faces\":[" +
            "{\"x\":-1,\"y\":2,\"w\":5,\"h\":0.5,\"ax\":400,\"ay\":-400,\"aw\":-3,\"yaw\":999,\"roll\":\"x\"}," +
            "{\"y\":0.5,\"w\":0.1,\"h\":0.1},\"junk\",$faces]}"))
        assertNull(r.hfov)
        assertEquals(40.0, r.vfov!!, 0.0)
        assertEquals(SenseCodec.MAX_FACES, r.faces.size)
        val f = r.faces[0]
        assertEquals(SenseFace(0.0, 1.0, 1.0, 0.5, 90.0, -90.0, 0.0, 180.0, null), f)
    }

    @Test fun notOkCarriesNothing() {
        val r = SenseCodec.decode(JSONObject("{\"status\":\"noPermission\",\"hfov\":60,\"faces\":[{\"x\":0,\"y\":0,\"w\":1,\"h\":1}]}"))
        assertEquals(SenseReport(SenseCodec.NO_PERMISSION, null, null, emptyList()), r)
        assertEquals(SenseCodec.ERROR, SenseCodec.decode(JSONObject("{\"status\":\"weird\"}")).status)
        assertEquals(SenseCodec.ERROR, SenseCodec.decode(JSONObject("{}")).status)
    }

    @Test fun forwardCarriesIdAndTime() {
        val o = JSONObject(SenseCodec.forward("a", 99L, SenseReport(SenseCodec.NO_CAMERA, null, null, emptyList())))
        assertEquals("a", o.getString("id"))
        assertEquals(99L, o.getLong("at"))
        assertEquals("noCamera", o.getString("status"))
        assertTrue(o.isNull("hfov"))
        assertEquals(0, o.getJSONArray("faces").length())
    }

    @Test fun offStatusIsAcceptedAndUnknownStillMeansError() {
        val off = SenseCodec.decode(JSONObject("{\"type\":\"sense\",\"status\":\"off\",\"hfov\":60,\"vfov\":45,\"faces\":[{\"x\":0.1,\"y\":0.1,\"w\":0.1,\"h\":0.1}]}"))
        assertEquals(SenseCodec.OFF, off.status)
        assertNull(off.hfov); assertNull(off.vfov)
        assertTrue(off.faces.isEmpty())
        assertEquals(SenseCodec.ERROR, SenseCodec.decode(JSONObject("{\"type\":\"sense\",\"status\":\"Off\"}")).status)
        assertEquals(SenseCodec.ERROR, SenseCodec.decode(JSONObject("{\"type\":\"sense\",\"status\":false}")).status)
    }

    @Test fun offReportEncodesWithoutFacesOrFov() {
        val o = JSONObject(SenseCodec.encode(CameraSwitch.offReport()))
        assertEquals("sense", o.getString("type"))
        assertEquals("off", o.getString("status"))
        assertTrue(o.isNull("hfov")); assertTrue(o.isNull("vfov"))
        assertEquals(0, o.getJSONArray("faces").length())
        val g = CameraSwitch.offReport(Vec3(0.0, 9.8, 0.0))
        assertEquals(SenseCodec.OFF, SenseCodec.decode(JSONObject(SenseCodec.encode(g))).status)
        assertEquals(9.8, SenseCodec.decode(JSONObject(SenseCodec.encode(g))).gravity!!.y, 1e-9)
    }

    @Test fun cameraRunsOnlyWhileSensingAndCamerasAreOn() {
        assertEquals(CameraSwitch.Action.STOP, CameraSwitch.action(sensing = false, cameras = false))
        assertEquals(CameraSwitch.Action.STOP, CameraSwitch.action(sensing = false, cameras = true))
        assertEquals(CameraSwitch.Action.OFF, CameraSwitch.action(sensing = true, cameras = false))
        assertEquals(CameraSwitch.Action.RUN, CameraSwitch.action(sensing = true, cameras = true))
    }

    @Test fun permissionIsAskedOnlyOnceAndOnlyWhenTheCameraIsToRun() {
        assertTrue(CameraSwitch.shouldAsk(CameraSwitch.Action.RUN, granted = false, askedBefore = false))
        assertFalse(CameraSwitch.shouldAsk(CameraSwitch.Action.RUN, granted = false, askedBefore = true))
        assertFalse(CameraSwitch.shouldAsk(CameraSwitch.Action.RUN, granted = true, askedBefore = false))
        assertFalse(CameraSwitch.shouldAsk(CameraSwitch.Action.OFF, granted = false, askedBefore = false))
        assertFalse(CameraSwitch.shouldAsk(CameraSwitch.Action.STOP, granted = false, askedBefore = false))
    }
}
