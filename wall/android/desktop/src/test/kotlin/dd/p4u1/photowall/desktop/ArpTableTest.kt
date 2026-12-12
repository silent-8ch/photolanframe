package dd.p4u1.photowall.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArpTableTest {
    private val sample = """
        ? (192.168.1.1) at 80:cc:9c:25:3:ce on en0 ifscope [ethernet]
        ? (192.168.1.6) at 5c:a:5b:49:93:19 on en0 ifscope [ethernet]
        ? (192.168.1.9) at (incomplete) on en0 ifscope [ethernet]
        ? (192.168.1.255) at ff:ff:ff:ff:ff:ff on en0 ifscope [ethernet]
        ? (192.168.1.40) at B8-FF-61-55-72-21 on en0
        ? (999.1.1.1) at 80:cc:9c:25:3:ce on en0
        junk
    """.trimIndent()

    @Test fun readsAddressesAndPadsShortPairs() {
        val t = ArpTable.parse(sample)
        assertEquals("80:cc:9c:25:03:ce", t["192.168.1.1"])
        assertEquals("5c:0a:5b:49:93:19", t["192.168.1.6"])
        assertEquals("b8:ff:61:55:72:21", t["192.168.1.40"])
        assertEquals(3, t.size) // unfinished, broadcast and impossible entries are left out
    }

    @Test fun answersFromTheLastReadingAndReadsAgainOnlyWhenItIsOld() {
        var now = 1_000L
        var reads = 0
        var text = sample
        val pending = ArrayList<() -> Unit>()
        val t = ArpTable(read = { reads++; text }, clock = { now }, background = { pending.add(it) })
        assertNull(t.mac("192.168.1.1")) // nothing read yet; never waits
        assertNull(t.mac("192.168.1.1"))
        assertEquals(1, pending.size) // one reading at a time
        pending.removeAt(0)()
        assertEquals("80:cc:9c:25:03:ce", t.mac("192.168.1.1"))
        now += ArpTable.FRESH_MS - 1
        t.mac("192.168.1.1")
        assertEquals(0, pending.size)
        now += 1
        text = "? (192.168.1.1) at 0:11:22:33:44:55 on en0"
        assertEquals("80:cc:9c:25:03:ce", t.mac("192.168.1.1")) // the old answer until the new one is in
        pending.removeAt(0)()
        assertEquals("00:11:22:33:44:55", t.mac("192.168.1.1"))
        assertEquals(2, reads)
    }

    @Test fun aFailedReadingLeavesTheTableAsItWas() {
        var fail = false
        var now = 0L
        val t = ArpTable(read = { if (fail) throw java.io.IOException("no arp") else sample }, clock = { now }, background = { it() })
        t.mac("192.168.1.1")
        fail = true
        now += ArpTable.FRESH_MS
        t.mac("192.168.1.1")
        assertEquals("80:cc:9c:25:03:ce", t.mac("192.168.1.1"))
    }
}
