package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Effects
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.Vec3
import dd.p4u1.photowall.core.WallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class Window3DTest {
    private val eps = 1e-9
    private val b = RectD(0.0, 0.0, 400.0, 300.0)

    @Test fun projectionFollowsTheSpec() {
        val e = Vec3(100.0, 50.0, 1000.0)
        val out = DoubleArray(2)
        // a point on the wall plane stays where it is
        assertTrue(Window3D.project(e, Vec3(30.0, 70.0, 0.0), out))
        assertEquals(30.0, out[0], eps); assertEquals(70.0, out[1], eps)
        // straight behind the eye: drawn at the eye's x, y
        assertTrue(Window3D.project(e, Vec3(100.0, 50.0, -5000.0), out))
        assertEquals(100.0, out[0], eps); assertEquals(50.0, out[1], eps)
        // E + (Q − E) · E.z / (E.z − Q.z)
        assertTrue(Window3D.project(e, Vec3(300.0, 250.0, -1000.0), out))
        assertEquals(100.0 + 200.0 * 0.5, out[0], eps); assertEquals(50.0 + 200.0 * 0.5, out[1], eps)
        // in front of the wall it spreads out
        assertTrue(Window3D.project(e, Vec3(200.0, 50.0, 500.0), out))
        assertEquals(300.0, out[0], eps)
        // at or behind the viewer: not drawn
        assertFalse(Window3D.project(e, Vec3(0.0, 0.0, 1000.0), out))
        assertFalse(Window3D.project(e, Vec3(0.0, 0.0, 1200.0), out))
    }

    @Test fun uprightBasisGoesStraightIntoTheWall() {
        val bs = Window3D.basis(Vec3(0.0, 1.0, 0.0))
        assertVec(Vec3(1.0, 0.0, 0.0), bs.right)
        assertVec(Vec3(0.0, 1.0, 0.0), bs.down)
        assertVec(Vec3(0.0, 0.0, -1.0), bs.back)
    }

    @Test fun tiltedBasisIsOrthonormalAndLevel() {
        // the wall leans back 30°: gravity has a component into the wall
        val th = Math.toRadians(30.0)
        val down = Vec3(0.05, cos(th), -sin(th))
        val bs = Window3D.basis(down)
        for (v in listOf(bs.right, bs.down, bs.back)) assertEquals(1.0, Window3D.dot(v, v), 1e-9)
        assertEquals(0.0, Window3D.dot(bs.right, bs.down), 1e-9)
        assertEquals(0.0, Window3D.dot(bs.right, bs.back), 1e-9)
        assertEquals(0.0, Window3D.dot(bs.down, bs.back), 1e-9)
        assertTrue("right stays rightward", bs.right.x > 0.9)
        assertTrue("back goes into the wall", bs.back.z < 0.0)
        // the floor's inward normal is straight up in the real room
        val room = Window3D.room(b, down)
        val floor = Window3D.surfaces(room).first { it.name == "floor" }
        val up = Window3D.norm(Window3D.scale(down, -1.0))!!
        assertVec(up, floor.inward)
        // and the floor is a level plane: every corner at the same height along down
        val hts = floor.corners.map { Window3D.dot(it, bs.down) }
        for (h in hts) assertEquals(hts[0], h, 1e-6)
    }

    @Test fun roomIsWholeBehindTheWallAndSizedFromBounds() {
        for (down in listOf(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.8, -0.6), Vec3(0.0, 0.8, 0.6), Vec3(0.3, 0.9, -0.3))) {
            val room = Window3D.room(b, down)
            assertEquals(400.0, room.w, eps); assertEquals(300.0, room.h, eps)
            assertEquals(Window3D.DEPTH * 400.0, room.depth, eps)
            for (s in Window3D.surfaces(room)) {
                for (c in s.corners) assertTrue("${s.name} corner $c sticks out for down $down", c.z <= 1e-6)
                assertTrue("${s.name} has grid lines", s.lines.size >= 4)
            }
        }
        // upright: the opening is exactly the wall's bounds
        val room = Window3D.room(b, Vec3(0.0, 1.0, 0.0))
        assertVec(Vec3(200.0, 150.0, 0.0), room.centre)
    }

    @Test fun onlySurfacesFacingTheEyeAreDrawn() {
        val room = Window3D.room(b, Vec3(0.0, 1.0, 0.0))
        val all = Window3D.surfaces(room)
        val centred = Vec3(200.0, 150.0, 1500.0)
        assertEquals(5, all.count { Window3D.faces(it, centred) })
        // far to the left of the room: its left wall is seen from behind
        val farLeft = Vec3(-500.0, 150.0, 1500.0)
        assertFalse(Window3D.faces(all.first { it.name == "left" }, farLeft))
        assertTrue(Window3D.faces(all.first { it.name == "right" }, farLeft))
    }

    @Test fun eyeFollowsThePersonAndDriftsWithoutOne() {
        val idle = Window3D.eye(b, null, 0.0, 0.0)
        assertEquals(Window3D.DEFAULT_EYE_Z, idle.z, eps)
        assertEquals(200.0, idle.x, eps); assertEquals(150.0, idle.y, eps)
        val later = Window3D.eye(b, null, 0.0, 10_000.0)
        assertNotEquals(idle.x, later.x, 1.0) // it drifts
        assertTrue(abs(later.x - 200.0) <= 100.0 + eps && abs(later.y - 150.0) <= 36.0 + eps)
        val person = Vec3(50.0, 80.0, 900.0)
        val seen = Window3D.eye(b, person, 1.0, 0.0)
        assertVec(person, seen)
        val half = Window3D.eye(b, person, 0.5, 0.0)
        assertEquals((200.0 + 50.0) / 2, half.x, eps); assertEquals((1500.0 + 900.0) / 2, half.z, eps)
        // never right up against the wall
        assertEquals(Window3D.MIN_EYE_Z, Window3D.eye(b, Vec3(0.0, 0.0, 10.0), 1.0, 0.0).z, eps)
    }

    @Test fun objectsAreDeterministicAndPlacedPerSpec() {
        val room = Window3D.room(b, Vec3(0.0, 1.0, 0.0))
        val e = Vec3(200.0, 150.0, 1200.0)
        val a = Window3D.things(room, e, 5_000.0)
        val again = Window3D.things(room, e, 5_000.0)
        assertEquals(Window3D.OBJECTS, a.size)
        assertEquals(a.map { it.centre }, again.map { it.centre })
        assertTrue(a.any { it.cube } && a.any { !it.cube })
        for (t in a) {
            if (t.index < Window3D.FRONT_OBJECTS) {
                assertTrue("in front, at most 0.4 × E.z", t.centre.z > 0.0 && t.centre.z <= Window3D.FRONT_MAX * e.z + eps)
            } else {
                assertTrue("inside the room", t.centre.z < 0.0 && t.centre.z > -room.depth)
            }
            assertTrue(abs(t.centre.x - 200.0) < 200.0)
        }
        // they move over time
        assertNotEquals(a.map { it.centre }, Window3D.things(room, e, 9_000.0).map { it.centre })
    }

    @Test fun cubeFacesAreClosedAndOutward() {
        val room = Window3D.room(b, Vec3(0.0, 1.0, 0.0))
        val cube = Window3D.things(room, Vec3(200.0, 150.0, 1500.0), 1234.0).first { it.cube }
        val faces = Window3D.cubeFaces(cube, room.basis)
        assertEquals(6, faces.size)
        for ((corners, n) in faces) {
            assertEquals(4, corners.size)
            val mid = Window3D.scale(corners.fold(Vec3(0.0, 0.0, 0.0)) { s, v -> Window3D.add(s, v) }, 0.25)
            val out = Window3D.sub(mid, cube.centre)
            assertEquals(cube.size / 2, Window3D.dot(out, n), 1e-6) // face centre half an edge out along its normal
        }
    }

    @Test fun rendererDrawsTheWindowInsteadOfThePictureAndAudience() {
        val d = Device("a", "A", "android", 1, true, 120, 260, 60.0, 130.0, 1.0, 0.0, 0.0, 3.0, 8.0)
        val st = WallState(1, Mode.PHOTO, 1.0, null, listOf(d), effects = Effects(window = true))
        val scene = Scene(Tools(audio = false))
        val shot = Scene.Shot(st, Geometry.worldBounds(st.devices))
        val r = DeviceRenderer(120, 260)
        r.render(scene, shot, d, 1000.0)
        val withWindow = r.pixels.copyOf()
        assertTrue("grid lines and objects give many colours", withWindow.toSet().size > 20)
        // window wins over the audience
        r.render(scene, Scene.Shot(st.copy(effects = Effects(window = true, audience = true)), shot.bounds), d, 1000.0)
        assertEquals(withWindow.toList(), r.pixels.toList())
        r.render(scene, Scene.Shot(st.copy(effects = Effects(audience = true)), shot.bounds), d, 1000.0)
        assertNotEquals(withWindow.toList(), r.pixels.toList())
        r.render(scene, Scene.Shot(st.copy(effects = Effects()), shot.bounds), d, 1000.0)
        assertNotEquals(withWindow.toList(), r.pixels.toList())
        r.dispose()
    }

    private fun assertVec(want: Vec3, got: Vec3) {
        assertEquals(want.x, got.x, 1e-9); assertEquals(want.y, got.y, 1e-9); assertEquals(want.z, got.z, 1e-9)
    }
}
