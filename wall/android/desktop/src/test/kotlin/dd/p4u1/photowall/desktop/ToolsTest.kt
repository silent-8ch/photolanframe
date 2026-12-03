package dd.p4u1.photowall.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolsTest {
    private val tools = Tools(audio = false)

    @Test fun runReturnsStdout() {
        assertEquals("hi\n", tools.run(listOf("/bin/echo", "hi"), 5))
    }

    @Test fun runReturnsNullOnNonZeroExit() {
        assertNull(tools.run(listOf("/bin/sh", "-c", "echo out; exit 3"), 5))
    }

    @Test fun runReturnsNullWhenTheCommandCannotStart() {
        assertNull(tools.run(listOf("/no/such/tool"), 5))
    }

    @Test fun runGivesUpOnAHungCommandAtItsTimeout() {
        val start = System.nanoTime()
        assertNull(tools.run(listOf("/bin/sleep", "30"), 1))
        assertTrue("took too long", (System.nanoTime() - start) / 1_000_000 < 5000)
    }

    @Test fun runGivesUpEvenWhenAChildKeepsStdoutOpen() {
        val start = System.nanoTime()
        assertNull(tools.run(listOf("/bin/sh", "-c", "/bin/sleep 30; echo late"), 1))
        assertTrue("took too long", (System.nanoTime() - start) / 1_000_000 < 6000)
    }

    @Test fun executeMergesStderrWhenAsked() {
        val r = Tools.execute(listOf("/bin/sh", "-c", "echo a; echo b 1>&2; exit 1"), 5, mergeStderr = true)!!
        assertEquals(1, r.exit)
        val text = String(r.out, Charsets.UTF_8)
        assertTrue(text.contains("a") && text.contains("b"))
    }
}
