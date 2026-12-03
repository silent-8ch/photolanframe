package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Effects
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.Vec3
import dd.p4u1.photowall.core.WallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudienceTest {
    private fun dev(w: Double, h: Double, order: Int = 1) =
        Device("d$order", "d", "android", order, true, 720, 1280, w, h, 1.0, 100.0, 50.0, 3.0, 8.0)

    @Test fun seatsFillTheScreenInRoughlySquareCells() {
        val portrait = Audience.seats(dev(60.0, 130.0))
        assertEquals(2, portrait.size)
        val landscape = Audience.seats(dev(140.0, 65.0))
        assertEquals(2, landscape.size)
        assertEquals(1, Audience.seats(dev(70.0, 80.0)).size)
        for (s in portrait + landscape) {
            assertTrue(s.cx - s.r >= 100.0 && s.cy - s.r >= 50.0)
        }
        assertTrue(portrait[0].cy < portrait[1].cy)
        assertTrue(Audience.seats(dev(0.0, 10.0)).isEmpty())
    }

    @Test fun looksAreStablePerSeatAndVaried() {
        assertEquals(Audience.look(7), Audience.look(7))
        val looks = (0 until 40).map { Audience.look(it) }
        assertTrue(looks.map { it.skin }.toSet().size > 3)
        assertTrue(looks.map { it.hairStyle }.toSet().size > 1)
        assertTrue(looks.all { it.hairStyle in 0 until Audience.HAIR_STYLES })
    }

    @Test fun eyesLookTowardThePerson() {
        val out = DoubleArray(2)
        Audience.gaze(0.0, 0.0, Vec3(0.0, 0.0, 1500.0), out)
        assertEquals(0.0, out[0], 1e-9); assertEquals(0.0, out[1], 1e-9)
        Audience.gaze(0.0, 0.0, Vec3(800.0, -400.0, 1500.0), out) // to the viewer's right and above
        assertTrue(out[0] > 0.3 && out[1] < -0.1)
        Audience.gaze(0.0, 0.0, Vec3(-1e6, 0.0, 10.0), out) // far to the side: pupil at the edge
        assertEquals(-1.0, out[0], 1e-3)
        Audience.gaze(0.0, 0.0, Vec3(10.0, 0.0, -50.0), out) // behind the wall is treated as just in front
        assertTrue(Math.abs(out[0]) <= 1.0)
    }

    @Test fun idleGazeAndBlinkStayInRange() {
        val out = DoubleArray(2)
        val look = Audience.look(3)
        var blinked = false
        var ms = 0.0
        while (ms < 20_000.0) {
            Audience.idleGaze(look, ms, out)
            assertTrue(Math.abs(out[0]) <= 1.0 && Math.abs(out[1]) <= 1.0)
            val b = Audience.blink(look, ms)
            assertTrue(b in 0.0..1.0)
            if (b > 0.5) blinked = true
            ms += 10.0
        }
        assertTrue("blinks within 20 s", blinked)
    }

    @Test fun rendererDrawsTheAudienceInsteadOfThePicture() {
        val d = Device("a", "A", "android", 1, true, 120, 260, 60.0, 130.0, 1.0, 0.0, 0.0, 3.0, 8.0)
        val st = WallState(1, Mode.PHOTO, 1.0, null, listOf(d), effects = Effects(audience = true))
        val scene = Scene(Tools(audio = false))
        val shot = Scene.Shot(st, Geometry.worldBounds(st.devices))
        val r = DeviceRenderer(120, 260)
        r.render(scene, shot, d, 1000.0)
        val withAudience = r.pixels.copyOf()
        // the backdrop colour fills the corners; faces add skin tones in the middle
        val distinct = withAudience.toSet().size
        assertTrue("a drawn face has many colours, got $distinct", distinct > 20)
        r.render(scene, Scene.Shot(st.copy(effects = Effects()), shot.bounds), d, 1000.0)
        assertNotEquals(withAudience.toList(), r.pixels.toList())
        r.dispose()
    }
}
