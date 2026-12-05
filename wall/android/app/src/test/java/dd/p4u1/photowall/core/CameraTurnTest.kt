package dd.p4u1.photowall.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraTurnTest {
    private val eps = 1e-3

    /** Where the view point ([x], [y]) ends up under matrix [m] (android.graphics.Matrix value order). */
    private fun map(m: FloatArray, x: Double, y: Double) = Pair(m[0] * x + m[1] * y + m[2], m[3] * x + m[4] * y + m[5])

    private fun assertMaps(m: FloatArray, x: Double, y: Double, wantX: Double, wantY: Double) {
        val (gx, gy) = map(m, x, y)
        assertEquals("x of ($x, $y)", wantX, gx, eps)
        assertEquals("y of ($x, $y)", wantY, gy, eps)
    }

    @Test fun cameraRunsOnlyDuringATurnInPhotoModeInTheForeground() {
        assertTrue(CameraTurn.shouldRun(cameras = true, photoMode = true, hasRole = true, resumed = true))
        assertFalse(CameraTurn.shouldRun(cameras = false, photoMode = true, hasRole = true, resumed = true))
        assertFalse(CameraTurn.shouldRun(cameras = true, photoMode = false, hasRole = true, resumed = true))
        assertFalse(CameraTurn.shouldRun(cameras = true, photoMode = true, hasRole = false, resumed = true))
        assertFalse(CameraTurn.shouldRun(cameras = true, photoMode = true, hasRole = true, resumed = false))
    }

    @Test fun permissionIsAskedOnlyOnceAndOnlyWhenTheCameraIsNeeded() {
        assertTrue(CameraTurn.shouldAsk(wanted = true, granted = false, askedBefore = false))
        assertFalse(CameraTurn.shouldAsk(wanted = true, granted = false, askedBefore = true))
        assertFalse(CameraTurn.shouldAsk(wanted = true, granted = true, askedBefore = false))
        assertFalse(CameraTurn.shouldAsk(wanted = false, granted = false, askedBefore = false))
    }

    @Test fun legacyOrientationFollowsThePlatformFormula() {
        // the usual front camera (270) on a portrait-natural phone, display at 0/90/180/270
        assertEquals(90, CameraTurn.legacyOrientation(270, 0, true))
        assertEquals(0, CameraTurn.legacyOrientation(270, 1, true))
        assertEquals(270, CameraTurn.legacyOrientation(270, 2, true))
        assertEquals(180, CameraTurn.legacyOrientation(270, 3, true))
        // a front camera mounted the other way
        assertEquals(270, CameraTurn.legacyOrientation(90, 0, true))
        assertEquals(180, CameraTurn.legacyOrientation(90, 1, true))
        // a back camera is not mirrored
        assertEquals(90, CameraTurn.legacyOrientation(90, 0, false))
        assertEquals(0, CameraTurn.legacyOrientation(90, 1, false))
        assertEquals(180, CameraTurn.legacyOrientation(90, 3, false))
        // rotations wrap
        assertEquals(CameraTurn.legacyOrientation(270, 1, true), CameraTurn.legacyOrientation(270, 5, true))
        assertEquals(CameraTurn.legacyOrientation(270, 3, true), CameraTurn.legacyOrientation(270, -1, true))
    }

    @Test fun camera2TurnUndoesTheDisplayRotation() {
        assertEquals(0, CameraTurn.camera2Turn(0))
        assertEquals(270, CameraTurn.camera2Turn(1))
        assertEquals(180, CameraTurn.camera2Turn(2))
        assertEquals(90, CameraTurn.camera2Turn(3))
        assertEquals(270, CameraTurn.camera2Turn(5))
    }

    @Test fun sameAspectUprightIsTheIdentity() {
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            CameraTurn.transform(1080, 1920, 1080, 1920, 0, false), 1e-6f
        )
        // only the aspect counts, not the resolution
        assertArrayEquals(
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            CameraTurn.transform(1080, 1920, 540, 960, 0, false), 1e-6f
        )
    }

    @Test fun widerContentIsCroppedLeftAndRightAndStaysCentred() {
        // a 4:3 picture in a square view: filled top to bottom, a sixth cut off on each side
        val m = CameraTurn.transform(300, 300, 400, 300, 0, false)
        assertMaps(m, 150.0, 150.0, 150.0, 150.0)
        assertMaps(m, 0.0, 0.0, -50.0, 0.0)
        assertMaps(m, 300.0, 300.0, 350.0, 300.0)
    }

    @Test fun tallerContentIsCroppedTopAndBottom() {
        // a 3:4 picture in a 16:9 view: filled side to side
        val m = CameraTurn.transform(1600, 900, 300, 400, 0, false)
        val h = 1600.0 * 4 / 3
        assertMaps(m, 0.0, 0.0, 0.0, 450.0 - h / 2)
        assertMaps(m, 1600.0, 900.0, 1600.0, 450.0 + h / 2)
    }

    @Test fun aQuarterTurnKeepsTheAspectAndFillsTheView() {
        // landscape view; the texture holds a portrait 1080×1920 picture that must be turned 270° clockwise
        val m = CameraTurn.transform(1920, 1080, 1080, 1920, 270, false)
        // the texture's top-left corner goes to the bottom-left, its top-right to the top-left
        assertMaps(m, 0.0, 0.0, 0.0, 1080.0)
        assertMaps(m, 1920.0, 0.0, 0.0, 0.0)
        assertMaps(m, 1920.0, 1080.0, 1920.0, 0.0)
        assertMaps(m, 960.0, 540.0, 960.0, 540.0)
        // and 90° the other way round
        val n = CameraTurn.transform(1920, 1080, 1080, 1920, 90, false)
        assertMaps(n, 0.0, 0.0, 1920.0, 0.0)
        assertMaps(n, 1920.0, 0.0, 1920.0, 1080.0)
    }

    @Test fun aHalfTurnFlipsBothAxes() {
        val m = CameraTurn.transform(1080, 1920, 1080, 1920, 180, false)
        assertMaps(m, 0.0, 0.0, 1080.0, 1920.0)
        assertMaps(m, 1080.0, 0.0, 0.0, 1920.0)
        assertEquals(m.toList(), CameraTurn.transform(1080, 1920, 1080, 1920, -180, false).toList())
    }

    @Test fun mirrorFlipsLeftAndRightOnTheScreen() {
        val m = CameraTurn.transform(1080, 1920, 1080, 1920, 0, true)
        assertMaps(m, 0.0, 0.0, 1080.0, 0.0)
        assertMaps(m, 1080.0, 1920.0, 0.0, 1920.0)
        // after a turn it is still the screen's left and right that swap
        val plain = CameraTurn.transform(1920, 1080, 1080, 1920, 270, false)
        val flipped = CameraTurn.transform(1920, 1080, 1080, 1920, 270, true)
        for ((x, y) in listOf(0.0 to 0.0, 1920.0 to 0.0, 300.0 to 700.0)) {
            val (px, py) = map(plain, x, y)
            assertMaps(flipped, x, y, 1920.0 - px, py)
        }
    }

    @Test fun nonsenseSizesGiveTheIdentity() {
        val identity = listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        assertEquals(identity, CameraTurn.transform(0, 100, 10, 10, 0, false).toList())
        assertEquals(identity, CameraTurn.transform(100, 100, 10, 0, 90, true).toList())
    }

    @Test fun legacyPreviewIsAlreadyUprightAndOnlyNeedsItsAspect() {
        // portrait: sensor 270, display 0 → the camera turns it 90°, so 640×480 arrives as 480×640
        val p = CameraTurn.previewMatrix(true, 270, 0, 640, 480, 480, 640)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), p, 1e-6f)
        assertEquals(p.toList(), CameraTurn.transform(480, 640, 480, 640, 0, false).toList())
        // landscape: turned 0°, so it stays 640×480; a 16:9 view crops top and bottom
        val l = CameraTurn.previewMatrix(true, 270, 1, 640, 480, 1280, 720)
        assertEquals(l.toList(), CameraTurn.transform(1280, 720, 640, 480, 0, false).toList())
        assertMaps(l, 0.0, 0.0, 0.0, 360.0 - 480.0)
        // upside-down portrait is as upright as portrait
        assertEquals(p.toList(), CameraTurn.previewMatrix(true, 270, 2, 640, 480, 480, 640).toList())
    }

    @Test fun camera2PreviewIsTurnedForTheDisplay() {
        // natural portrait: upright already, 1920×1080 from a sideways sensor is 1080×1920
        val p = CameraTurn.previewMatrix(false, 270, 0, 1920, 1080, 1080, 1920)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), p, 1e-6f)
        // display turned to landscape: the portrait picture is turned back
        assertEquals(
            CameraTurn.transform(1920, 1080, 1080, 1920, 270, false).toList(),
            CameraTurn.previewMatrix(false, 270, 1, 1920, 1080, 1920, 1080).toList()
        )
        assertEquals(
            CameraTurn.transform(1920, 1080, 1080, 1920, 90, false).toList(),
            CameraTurn.previewMatrix(false, 90, 3, 1920, 1080, 1920, 1080).toList()
        )
        assertEquals(
            CameraTurn.transform(1080, 1920, 1080, 1920, 180, false).toList(),
            CameraTurn.previewMatrix(false, 270, 2, 1920, 1080, 1080, 1920).toList()
        )
        // a sensor that is not sideways (natural-landscape tablet) keeps its size
        assertEquals(
            CameraTurn.transform(1280, 800, 1280, 720, 0, false).toList(),
            CameraTurn.previewMatrix(false, 0, 0, 1280, 720, 1280, 800).toList()
        )
    }

    @Test fun previewSizeMatchesTheViewsAspectAndCoversIt() {
        val sizes = listOf(3840 to 2160, 1920 to 1080, 1440 to 1080, 1280 to 720, 1280 to 960, 640 to 480, 640 to 360, 320 to 240)
        // 16:9 screens, either way up
        assertEquals(1920 to 1080, CameraTurn.pickSize(sizes, 1080, 1920))
        assertEquals(1920 to 1080, CameraTurn.pickSize(sizes, 1920, 1080))
        assertEquals(1280 to 720, CameraTurn.pickSize(sizes, 720, 1280))
        assertEquals(640 to 360, CameraTurn.pickSize(sizes, 360, 640))
        assertEquals(640 to 480, CameraTurn.pickSize(sizes, 480, 640))
        // bigger than anything allowed: the largest of the right shape
        assertEquals(1920 to 1080, CameraTurn.pickSize(sizes, 1440, 2560))
        // a 4:3 screen
        assertEquals(1280 to 960, CameraTurn.pickSize(sizes, 768, 1024))
        // a tall phone gets the closest shape there is
        assertEquals(1920 to 1080, CameraTurn.pickSize(sizes, 1080, 2400))
        // only 4:3 on offer
        assertEquals(640 to 480, CameraTurn.pickSize(listOf(320 to 240, 640 to 480), 1080, 1920))
    }

    @Test fun previewSizeEdgeCases() {
        assertNull(CameraTurn.pickSize(emptyList(), 1080, 1920))
        assertNull(CameraTurn.pickSize(listOf(0 to 480, 640 to -1), 1080, 1920))
        // everything is over the limit: the smallest
        assertEquals(2560 to 1440, CameraTurn.pickSize(listOf(3840 to 2160, 2560 to 1440), 1080, 1920))
        // a view that is not laid out yet does not crash
        assertEquals(640 to 480, CameraTurn.pickSize(listOf(640 to 480), 0, 0))
    }
}
