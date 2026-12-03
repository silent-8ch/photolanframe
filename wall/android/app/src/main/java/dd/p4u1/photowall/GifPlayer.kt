package dd.p4u1.photowall

import android.graphics.Bitmap
import android.os.SystemClock
import dd.p4u1.photowall.core.Gif
import dd.p4u1.photowall.core.GifCompositor
import dd.p4u1.photowall.core.GifPacer
import dd.p4u1.photowall.core.GifTimeline
import dd.p4u1.photowall.core.HostServer

/**
 * Plays a GIF by wall time. A worker thread always has the *next* frame composited and waiting in
 * the back bitmap and swaps it in on the timeline boundary, so a slow decoder does not make frames
 * appear late; if it does fall behind it jumps to the frame that is current, never showing stale
 * ones. Memory is bounded to the file bytes, one compositing canvas and two (optionally
 * subsampled) bitmaps; decoded frames are never accumulated.
 */
class GifPlayer(
    gif: Gif,
    /** `image.at`: host clock (ms) at which the shared timeline starts. May be corrected later. */
    @Volatile var at: Double,
    /** Keep every [sample]-th pixel in each direction (1 = full size) for screens that need less. */
    val sample: Int,
    private val wallTime: () -> Double,
    /** Called on the worker thread after [front] changed. */
    private val onFrame: () -> Unit
) {
    private val compositor = GifCompositor(gif)
    private val timeline = GifTimeline(gif.delaysMs)
    private val pacer = GifPacer(timeline)
    private val monitor = Object()
    private val bw = (gif.width + sample - 1) / sample
    private val bh = (gif.height + sample - 1) / sample
    private val small: IntArray? = if (sample > 1) IntArray(bw * bh) else null
    private var back: Bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    private var running = false
    private var paused = false
    private var lastSwapMs = 0L

    /** The bitmap to draw; swapped when the frame changes. */
    @Volatile
    var front: Bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        private set

    // ---- for the debug HUD
    val frameCount: Int get() = timeline.frameCount
    @Volatile var shownIndex = -1
        private set
    @Volatile var skipped = 0L
        private set
    /** Smoothed time to composite one frame, ms. */
    @Volatile var decodeCostMs = 0.0
        private set

    /** The frame the shared timeline asks for right now. */
    fun expectedIndex(): Int = timeline.frameAt(wallTime(), at)

    init {
        // Have the correct frame before anything is shown.
        step()
    }

    fun start() {
        synchronized(monitor) {
            if (running) return
            running = true
        }
        HostServer.daemon("pw-gif") { loop() }
    }

    /** Stops for good; [front] keeps showing the last frame (used while a picture is the outgoing one). */
    fun stop() {
        synchronized(monitor) {
            running = false
            monitor.notifyAll()
        }
    }

    fun setPaused(value: Boolean) {
        synchronized(monitor) {
            paused = value
            monitor.notifyAll()
        }
    }

    /** Composites frame [index] into the back bitmap and measures how long that took. */
    private fun compositeToBack(index: Int) {
        val t0 = System.nanoTime()
        val from = compositor.index
        compositor.renderTo(index)
        val s = small
        if (s == null) {
            back.setPixels(compositor.canvas, 0, compositor.width, 0, 0, bw, bh)
        } else {
            val src = compositor.canvas
            val w = compositor.width
            var o = 0
            for (y in 0 until bh) {
                var p = y * sample * w
                for (x in 0 until bw) {
                    s[o++] = src[p]
                    p += sample
                }
            }
            back.setPixels(s, 0, bw, 0, 0, bw, bh)
        }
        // cost per composited frame (a jump composites several)
        val frames = if (from in 0 until index) index - from else index + 1
        val per = (System.nanoTime() - t0) / 1_000_000.0 / maxOf(1, frames)
        decodeCostMs = if (decodeCostMs == 0.0) per else decodeCostMs * 0.8 + per * 0.2
    }

    private fun swap() {
        val b = back
        back = front
        front = b
        lastSwapMs = SystemClock.uptimeMillis()
        shownIndex = pacer.shown
        skipped = pacer.skipped
    }

    /** Carries out one pacer step. Returns how long to wait before the next one (0 = go on at once). */
    private fun step(): Long {
        when (val s = pacer.next(wallTime(), at, decodeCostMs)) {
            is GifPacer.Step.ShowPrepared -> {
                swap()
                onFrame()
                return 0
            }
            is GifPacer.Step.RenderAndShow -> {
                compositeToBack(s.index)
                swap()
                onFrame()
                return 0
            }
            is GifPacer.Step.Prepare -> {
                // The bitmap that just left the screen may still be in a frame the renderer is finishing:
                // give it a moment before overwriting, unless the next frame is due too soon for that.
                val sinceSwap = SystemClock.uptimeMillis() - lastSwapMs
                val untilDue = timeline.msUntilNextFrame(wallTime(), at)
                if (sinceSwap < SWAP_GUARD_MS && untilDue > SWAP_GUARD_MS + 2 * decodeCostMs + 4) {
                    Thread.sleep(SWAP_GUARD_MS - sinceSwap)
                }
                compositeToBack(s.index)
                return 0
            }
            is GifPacer.Step.Wait -> return s.ms.coerceIn(1.0, 500.0).toLong()
        }
    }

    private fun loop() {
        while (true) {
            synchronized(monitor) {
                while (running && paused) {
                    try {
                        monitor.wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (!running) return
            }
            val wait = try {
                step()
            } catch (e: InterruptedException) {
                return
            }
            if (wait > 0) {
                synchronized(monitor) {
                    if (!running) return
                    try {
                        monitor.wait(wait)
                    } catch (e: InterruptedException) {
                        return
                    }
                }
            }
        }
    }

    companion object {
        private const val SWAP_GUARD_MS = 20L
    }
}
