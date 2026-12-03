package dd.p4u1.photowall.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class WallTimeTest {
    @Test fun hashMatchesSpecVectorsExactly() {
        assertEquals(0.0, Hash.hash(0, 0), 0.0)
        assertEquals(0.5081244609318674, Hash.hash(1, 0), 0.0)
        assertEquals(0.7682745542842895, Hash.hash(0, 1), 0.0)
        assertEquals(0.6220613436307758, Hash.hash(7, 3), 0.0)
        assertEquals(0.08783966512419283, Hash.hash(123, 5), 0.0)
        assertEquals(0.18122751754708588, Hash.hash(4095, 9), 0.0)
    }

    @Test fun hashMatchesAnIndependentUnsignedReferenceAndStaysInRange() {
        fun reference(i: Long, k: Long): Double {
            val m = 0xFFFFFFFFL
            var u = (i * 374761393L + k * 668265263L) and m
            u = ((u xor (u ushr 13)) * 1274126177L) and m
            u = u xor (u ushr 16)
            return u / 4294967296.0
        }
        for (i in listOf(0, 1, 2, 5, 6, 99, 4095, 65536, 1_000_000, Int.MAX_VALUE)) {
            for (k in 0..12) {
                val h = Hash.hash(i, k)
                assertEquals("hash($i,$k)", reference(i.toLong(), k.toLong()), h, 0.0)
                assertTrue(h >= 0.0 && h < 1.0)
            }
        }
    }

    @Test fun offsetIsZeroBeforeAnySample() {
        val c = ClockSync()
        assertEquals(0.0, c.offsetMs, 0.0)
        assertEquals(1234.0, c.wallTimeMs(1234.0), 0.0)
    }

    @Test fun offsetFormula() {
        val c = ClockSync()
        // ping at mono 1000, pong at mono 1040 (rtt 40); host said 500_000 while local wall is 499_000
        assertTrue(c.onPong(1000.0, 500_000.0, 1040.0, 499_000.0))
        assertEquals(500_000.0 + 20.0 - 499_000.0, c.offsetMs, 0.0)
        assertEquals(499_500.0 + 1020.0, c.wallTimeMs(499_500.0), 0.0)
    }

    @Test fun usesTheSampleWithTheSmallestRttOfTheLastEight() {
        val c = ClockSync()
        fun sample(rtt: Double, offset: Double) = c.onPong(0.0, offset - rtt / 2 + 1000.0, rtt, 1000.0)
        sample(50.0, 500.0)
        assertEquals(500.0, c.offsetMs, 1e-9)
        sample(10.0, 100.0)
        assertEquals(100.0, c.offsetMs, 1e-9)
        sample(30.0, 300.0)
        assertEquals(100.0, c.offsetMs, 1e-9) // still the rtt-10 sample
        // six more slower samples: the window now holds rtt 10 plus seven others
        for (n in 1..6) sample(40.0 + n, 400.0 + n)
        assertEquals(8, c.sampleCount())
        assertEquals(100.0, c.offsetMs, 1e-9)
        // one more pushes the rtt-10 sample out; best of the remaining eight is rtt 30
        sample(60.0, 600.0)
        assertEquals(8, c.sampleCount())
        assertEquals(300.0, c.offsetMs, 1e-9)
        // equal rtt: the most recent wins
        sample(30.0, 333.0)
        assertEquals(333.0, c.offsetMs, 1e-9)
    }

    @Test fun oldHostWithoutHostFieldMeansOffsetZero() {
        val c = ClockSync()
        c.onPong(0.0, 9_999.0, 10.0, 0.0)
        assertTrue(c.offsetMs != 0.0)
        assertFalse(c.onPong(5.0, null, 20.0, 0.0))
        assertEquals(0.0, c.offsetMs, 0.0)
        assertEquals(0, c.sampleCount())
        assertFalse(c.onPong(null, null, 20.0, 0.0))
        assertEquals(0.0, c.offsetMs, 0.0)
    }

    @Test fun unusablePongsAreIgnored() {
        val c = ClockSync()
        assertFalse(c.onPong(null, 5_000.0, 10.0, 0.0)) // no echoed t
        assertFalse(c.onPong(100.0, 5_000.0, 50.0, 0.0)) // negative rtt
        assertFalse(c.onPong(Double.NaN, 5_000.0, 50.0, 0.0))
        assertFalse(c.onPong(0.0, 5_000.0, 1e9, 0.0)) // absurd rtt
        assertEquals(0, c.sampleCount())
        assertEquals(0.0, c.offsetMs, 0.0)
    }

    @Test fun restartDropsSamplesButKeepsTheEstimateUntilANewOne() {
        val c = ClockSync()
        c.onPong(0.0, 1_000.0, 10.0, 0.0)
        val before = c.offsetMs
        c.restart()
        assertEquals(0, c.sampleCount())
        assertEquals(before, c.offsetMs, 0.0)
        c.onPong(0.0, 2_000.0, 500.0, 0.0) // worse rtt, but the only sample of the new connection
        assertEquals(2_250.0, c.offsetMs, 0.0)
    }

    @Test fun blobPositionsFollowTheSpecFormulas() {
        val b = RectD(-10.0, 20.0, 300.0, 120.0)
        for (w in listOf(0.0, 1_000.0, 1_733_000_000_123.0, 1_733_000_045_678.5)) {
            for (i in 0 until IdleAnimation.BLOBS) {
                val t = w / 1000.0
                val p1 = 40 + 50 * Hash.hash(i, 2)
                val p2 = 40 + 50 * Hash.hash(i, 3)
                val cx = b.centerX + 0.5 * b.width * sin(2 * PI * (t / p1 + Hash.hash(i, 0)))
                val cy = b.centerY + 0.5 * b.height * sin(2 * PI * (t / p2 + Hash.hash(i, 1)))
                val blob = IdleAnimation.blob(i, w, b)
                assertEquals(cx, blob.cx, 0.0)
                assertEquals(cy, blob.cy, 0.0)
                assertEquals(0.45 * 300.0, blob.radius, 0.0)
                assertTrue(blob.cx >= b.left && blob.cx <= b.right)
                assertTrue(blob.cy >= b.top && blob.cy <= b.bottom)
            }
        }
        // radius follows the longer side
        assertEquals(0.45 * 500.0, IdleAnimation.blob(0, 0.0, RectD(0.0, 0.0, 100.0, 500.0)).radius, 0.0)
    }

    @Test fun blobZeroAtTimeZeroIsAtTheCentre() {
        // hash(0,0) = hash(0,1)... only hash(0,0) is 0, so x sits on the centre line at T = 0
        val b = RectD(0.0, 0.0, 200.0, 100.0)
        val blob = IdleAnimation.blob(0, 0.0, b)
        assertEquals(100.0, blob.cx, 0.0)
        assertEquals(50.0 + 50.0 * sin(2 * PI * 0.7682745542842895), blob.cy, 1e-12)
    }

    @Test fun blobPeriodsAreBetween40And90SecondsAndMotionIsSlow() {
        val b = RectD(0.0, 0.0, 100.0, 100.0)
        for (i in 0 until IdleAnimation.BLOBS) {
            val p1 = 40 + 50 * Hash.hash(i, 2)
            assertTrue(p1 >= 40.0 && p1 < 90.0)
            val a = IdleAnimation.blob(i, 5_000_000.0, b)
            val c = IdleAnimation.blob(i, 5_000_040.0, b) // one 25 fps frame later
            assertTrue(Math.abs(a.cx - c.cx) < 0.5 && Math.abs(a.cy - c.cy) < 0.5)
            // after exactly one period in x the blob is back at the same x
            val d = IdleAnimation.blob(i, 5_000_000.0 + p1 * 1000.0, b)
            assertEquals(a.cx, d.cx, 1e-6)
        }
    }

    @Test fun blobColoursAreTheFirstSixPaletteColours() {
        assertEquals(
            listOf(0xFFE6194B, 0xFF3CB44B, 0xFF4363D8, 0xFFF58231, 0xFF911EB4, 0xFF42D4F4).map { it.toInt() },
            (0 until IdleAnimation.BLOBS).map { IdleAnimation.color(it) }
        )
    }

    @Test fun pingAndPongWireFormat() {
        assertEquals("{\"type\":\"ping\"}", Protocol.ping())
        val p = JSONObject(Protocol.ping(123456789L))
        assertEquals("ping", p.getString("type"))
        assertEquals(123456789L, p.getLong("t"))
        assertEquals(123456789L, Protocol.pingTime(p)!!.toLong())
        assertEquals(null, Protocol.pingTime(JSONObject("{\"type\":\"ping\"}")))
        assertEquals(null, Protocol.pingTime(JSONObject("{\"type\":\"ping\",\"t\":\"soon\"}")))
        assertEquals(1.5, Protocol.pingTime(JSONObject("{\"type\":\"ping\",\"t\":1.5}"))!!.toDouble(), 0.0)

        val full = JSONObject(Protocol.pong(123456789L, 1_733_000_000_123L))
        assertEquals("pong", full.getString("type"))
        assertEquals(123456789L, full.getLong("t"))
        assertEquals(1_733_000_000_123L, full.getLong("host"))
        val noT = JSONObject(Protocol.pong(null, 5L))
        assertFalse(noT.has("t"))
        assertEquals(5L, noT.getLong("host"))
        assertEquals("{\"type\":\"pong\"}", Protocol.pong())
    }
}
