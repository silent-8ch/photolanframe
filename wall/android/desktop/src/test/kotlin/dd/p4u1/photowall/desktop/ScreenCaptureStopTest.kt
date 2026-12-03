package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.ScreenState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** A capture that ignores SIGTERM (as a hung avfoundation ffmpeg does) must still be gone after sharing stops. */
class ScreenCaptureStopTest {
    private fun fakeFfmpeg(dir: File): File {
        val f = File(dir, "fake-ffmpeg")
        f.writeText(
            """
            #!/bin/sh
            trap '' TERM
            case "${'$'}*" in
              *list_devices*) echo '[AVFoundation indev] [0] Capture screen 0' >&2 ;;
              *"-f null"*) echo '  Stream #0:0: Video: rawvideo (BGR0), bgr0, 64x64, 30 fps' >&2 ;;
              *rawvideo*) while :; do head -c 16384 /dev/zero; sleep 0.05; done ;;
            esac
            """.trimIndent() + "\n"
        )
        f.setExecutable(true)
        return f
    }

    private fun captures(): List<ProcessHandle> =
        ProcessHandle.current().descendants().filter { h ->
            h.isAlive && h.info().arguments().map { a -> a.any { it == "rawvideo" } }.orElse(false)
        }.toList()

    @Test fun stoppingSharingKillsACaptureThatIgnoresSigterm() {
        val dir = Files.createTempDirectory("pw-screen").toFile()
        try {
            val screens = DesktopScreens(Tools(ffmpeg = fakeFfmpeg(dir).path, audio = false), dir)
            val on = ScreenState(active = true, display = 0, x = 0, y = 0, w = 64, h = 64, fps = 30)
            screens.apply(on)
            var frame = screens.frame()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (frame == null && System.nanoTime() < deadline) {
                Thread.sleep(50)
                frame = screens.frame()
            }
            assertNotNull("capture never delivered a frame", frame)
            val running = captures()
            assertTrue("no capture process found", running.isNotEmpty())
            screens.apply(on.copy(active = false))
            for (h in running) h.onExit().get(5, TimeUnit.SECONDS)
            assertFalse(running.any { it.isAlive })
        } finally {
            DesktopHost.killChildren()
            dir.deleteRecursively()
        }
    }
}
