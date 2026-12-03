package dd.p4u1.photowall.desktop

import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.TimeUnit

class KillChildrenTest {
    @Test fun killsChildrenAndGrandchildren() {
        // sh starts a sleep of its own and waits on it: a child and a grandchild.
        val sh = ProcessBuilder("/bin/sh", "-c", "/bin/sleep 60 & wait").start()
        var grandchild: ProcessHandle? = null
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (grandchild == null && System.nanoTime() < deadline) {
            grandchild = sh.toHandle().children().findFirst().orElse(null)
            if (grandchild == null) Thread.sleep(20)
        }
        DesktopHost.killChildren(sh.toHandle().parent().get())
        sh.waitFor(5, TimeUnit.SECONDS)
        grandchild?.onExit()?.get(5, TimeUnit.SECONDS)
        assertFalse(sh.isAlive)
        assertFalse(grandchild?.isAlive ?: false)
    }
}
