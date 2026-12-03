package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.BallPhysics
import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.FireflyField
import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.IdleAnimation
import dd.p4u1.photowall.core.Motion
import dd.p4u1.photowall.core.Overlays
import dd.p4u1.photowall.core.RainField
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.RippleSet
import dd.p4u1.photowall.core.SnowField
import dd.p4u1.photowall.core.Transition
import dd.p4u1.photowall.core.Vec3
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.LinearGradientPaint
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Point2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Draws what one device shows in photo mode (picture or idle animation with transition → ball →
 * overlay → ripples) into an RGB buffer of that device's stream size, using the same
 * pure maths as the phones. The picture is resampled by a tight loop over int arrays (Java2D's
 * transformed drawImage is too slow for 60 fps); the sparse decorations use Java2D.
 */
class DeviceRenderer(val width: Int, val height: Int) {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val pixels: IntArray = (image.raster.dataBuffer as DataBufferInt).data
    private val g: Graphics2D = image.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    }
    private val place = DoubleArray(4)
    private val scratch = DoubleArray(3)
    private val view = DoubleArray(3)
    private val rippleBuf = DoubleArray(RippleSet.MAX * 3)
    private val columnAlpha = IntArray(width)
    private val blobX = DoubleArray(IdleAnimation.BLOBS)
    private val blobY = DoubleArray(IdleAnimation.BLOBS)
    private val ellipse = Ellipse2D.Float()
    private val line = Line2D.Float()
    private val fireflySprite = makeFireflySprite()
    private val audience = AudiencePainter()
    private val window = WindowPainter()
    private val downBuf = DoubleArray(3)
    private val personBuf = DoubleArray(4)
    private var seatsFor: Device? = null
    private var seats: List<Audience.Seat> = emptyList()
    private var snow: SnowField? = null
    private var rain: RainField? = null
    private var fireflies: FireflyField? = null

    private var ox = 0.0
    private var oy = 0.0
    private var ppm = 1.0
    private fun px(wx: Double): Float = ((wx - ox) * ppm).toFloat()
    private fun py(wy: Double): Float = ((wy - oy) * ppm).toFloat()

    /** Renders [dev]'s photo-mode frame for wall time [w] (ms). */
    fun render(scene: Scene, shot: Scene.Shot, dev: Device, w: Double) {
        val b = shot.bounds
        if (b == null || b.width <= 0.0 || b.height <= 0.0) {
            java.util.Arrays.fill(pixels, 0)
            return
        }
        val st = shot.state
        val fx = st.effects
        val t = w / 1000.0
        ox = dev.x
        oy = dev.y
        ppm = width / Geometry.effectiveWidth(dev)
        // ---- screen sharing replaces everything: still, level and sharp (v2 cover, drift off, default view)
        val shared = scene.screenFrame()
        if (shared != null) {
            drawFrame(b, shared, shared.w, shared.h, 0, 0, w, false, 1.0, 0.5, 0.5, 256, null)
            return
        }
        scene.view(w, view)

        // ---- the 3D window replaces the picture (and wins over the audience)
        val scenery = fx.window || fx.audience
        if (fx.window) {
            scene.person(w, personBuf)
            val person = if (personBuf[3] > 0.0) Vec3(personBuf[0], personBuf[1], personBuf[2]) else null
            scene.down(downBuf)
            g.composite = AlphaComposite.SrcOver
            window.paint(g, width, height, b, Vec3(downBuf[0], downBuf[1], downBuf[2]), person, personBuf[3], w, ::px, ::py, ppm)
        } else if (fx.audience) {
            // ---- the audience replaces the picture
            if (seatsFor != dev) {
                seatsFor = dev
                seats = Audience.seats(dev)
            }
            scene.person(w, personBuf)
            val person = if (personBuf[3] > 0.0) Vec3(personBuf[0], personBuf[1], personBuf[2]) else null
            g.composite = AlphaComposite.SrcOver
            audience.paint(g, width, height, seats, person, personBuf[3], w, ::px, ::py, ppm)
        }

        // ---- picture (or idle animation) with transition
        val cur = if (st.image != null && !scenery) scene.current else null
        val curFrame = cur?.frame(w)
        if (scenery) {
            // drawn above
        } else if (cur == null || curFrame == null) {
            drawIdle(b, w)
        } else {
            val start = scene.transitionStartMs
            val p = if (fx.transition == Fx.NONE) (if (w >= start) 1.0 else 0.0) else Transition.progress(w, start)
            if (p >= 1.0) {
                drawPicture(b, cur, curFrame, w, fx.drift, 256, null)
            } else {
                val old = scene.previous
                val oldFrame = old?.frame(w)
                if (old != null && oldFrame != null) drawPicture(b, old, oldFrame, w, fx.drift, 256, null) else drawIdle(b, w)
                if (p > 0.0) {
                    if (fx.transition == Fx.WIPE) {
                        val xe = Transition.wipeEdge(p, b)
                        val f = Transition.wipeFeather(b)
                        for (x in 0 until width) {
                            val wx = ox + (x + 0.5) / ppm
                            columnAlpha[x] = (Transition.wipeAlpha(wx, xe, f) * 256).toInt()
                        }
                        drawPicture(b, cur, curFrame, w, fx.drift, 256, columnAlpha)
                    } else {
                        drawPicture(b, cur, curFrame, w, fx.drift, (p * 256).toInt(), null)
                    }
                }
            }
        }

        g.composite = AlphaComposite.SrcOver

        // ---- ball
        val ball = st.ball
        if (ball != null) {
            val r = (BallPhysics.RADIUS_MM * ppm).toFloat()
            val cx = px(BallPhysics.posX(ball, w))
            val cy = py(BallPhysics.posY(ball, w))
            if (cx > -r && cy > -r && cx < width + r && cy < height + r) {
                g.color = BALL
                ellipse.setFrame(cx - r, cy - r, 2 * r, 2 * r)
                g.fill(ellipse)
                g.color = BALL_HIGHLIGHT
                val hr = r * 0.34f
                ellipse.setFrame(cx - r * 0.3f - hr, cy - r * 0.32f - hr, 2 * hr, 2 * hr)
                g.fill(ellipse)
            }
        }

        // ---- overlay
        when (fx.overlay) {
            Fx.SNOW -> drawSnow(b, t)
            Fx.RAIN -> drawRain(b, t)
            Fx.FIREFLIES -> drawFireflies(b, t)
            Fx.SWEEP -> drawSweep(b, t)
        }

        // ---- ripples
        val n = scene.ripples(w, rippleBuf)
        if (n > 0) {
            g.stroke = BasicStroke(max(1f, (RippleSet.STROKE_MM * ppm).toFloat()))
            for (i in 0 until n) {
                val age = RippleSet.age(rippleBuf[i * 3 + 2], w)
                val fade = RippleSet.fade(age)
                if (fade <= 0.0) continue
                val r = RippleSet.radius(age)
                val cx = px(rippleBuf[i * 3])
                val cy = py(rippleBuf[i * 3 + 1])
                ring(cx, cy, (r * ppm).toFloat(), (RippleSet.OUTER_ALPHA * fade).toFloat())
                val inner = r - RippleSet.INNER_GAP_MM
                if (inner > 0.0) ring(cx, cy, (inner * ppm).toFloat(), (RippleSet.INNER_ALPHA * fade).toFloat())
            }
            g.composite = AlphaComposite.SrcOver
        }
    }

    private fun ring(cx: Float, cy: Float, r: Float, alpha: Float) {
        g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha.coerceIn(0f, 1f))
        g.color = Color.WHITE
        ellipse.setFrame(cx - r, cy - r, 2 * r, 2 * r)
        g.draw(ellipse)
    }

    /**
     * The picture point (cx, cy) sits at B's centre, scaled by s and rotated by θ about it (Motion v3).
     * Every output pixel is mapped back into the source frame and sampled bilinearly in 16.16 fixed
     * point; [alpha] (0..256) and the optional per-column alpha blend it over what is already there.
     */
    private fun drawPicture(b: RectD, pic: Pic, f: Frame, w: Double, drift: Boolean, alpha: Int, columns: IntArray?) {
        val info = pic.info
        drawFrame(b, f, info.width, info.height, info.rev, info.at, w, drift, view[0], view[1], view[2], alpha, columns)
    }

    /** [nw] × [nh] is the picture's nominal size (the frame itself may be a scaled copy of it). */
    private fun drawFrame(
        b: RectD, f: Frame, nw: Int, nh: Int, rev: Long, at: Long, w: Double, drift: Boolean,
        zoom: Double, vcx: Double, vcy: Double, alpha: Int, columns: IntArray?
    ) {
        Motion.place(b, nw, nh, zoom, vcx, vcy, drift, rev, at, w, place, scratch)
        // source pixels per output pixel (the frame may be smaller than the picture's nominal size)
        val sx = f.w / (nw * place[Motion.SCALE] * ppm)
        val sy = f.h / (nh * place[Motion.SCALE] * ppm)
        val th = place[Motion.THETA]
        val c = cos(th)
        val s = sin(th)
        // output pixel (x, y) relative to B's centre, rotated back by θ, then scaled into the source
        val bx = (b.centerX - ox) * ppm
        val by = (b.centerY - oy) * ppm
        val u0 = place[Motion.CX] * f.w
        val v0 = place[Motion.CY] * f.h
        val dudx = (c * sx * 65536).toLong()
        val dvdx = (-s * sy * 65536).toLong()
        if (f.w < 2 || f.h < 2) return // nothing to interpolate
        val src = f.px
        val sw = f.w
        val maxU = ((f.w - 1).toLong() shl 16) - 1
        val maxV = ((f.h - 1).toLong() shl 16) - 1
        val dst = pixels
        for (y in 0 until height) {
            val dy = y + 0.5 - by
            val dx0 = 0.5 - bx
            var u = ((u0 + (dx0 * c + dy * s) * sx - 0.5) * 65536).toLong()
            var v = ((v0 + (-dx0 * s + dy * c) * sy - 0.5) * 65536).toLong()
            var o = y * width
            for (x in 0 until width) {
                val a = if (columns != null) columns[x] else alpha
                if (a > 0) {
                    val uu = if (u < 0) 0 else if (u > maxU) maxU else u
                    val vv = if (v < 0) 0 else if (v > maxV) maxV else v
                    val ix = (uu shr 16).toInt()
                    val iy = (vv shr 16).toInt()
                    val fxp = ((uu and 0xFFFF) shr 8).toInt()
                    val fyp = ((vv and 0xFFFF) shr 8).toInt()
                    val p = iy * sw + ix
                    var c = mix(mix(src[p], src[p + 1], fxp), mix(src[p + sw], src[p + sw + 1], fxp), fyp)
                    if (a < 256) c = mix(dst[o], c, a)
                    dst[o] = c
                }
                o++
                u += dudx
                v += dvdx
            }
        }
    }

    /**
     * a + (b - a) * f / 256 per channel on packed 0xRRGGBB. Red and blue are done together: the sum fits in
     * 32 bits as an unsigned value, so the wrapped Int arithmetic and the logical shift give the exact result.
     */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun mix(a: Int, b: Int, f: Int): Int {
        val g = 256 - f
        return ((((a and 0xFF00FF) * g + (b and 0xFF00FF) * f) ushr 8) and 0xFF00FF) or
            ((((a and 0x00FF00) * g + (b and 0x00FF00) * f) ushr 8) and 0x00FF00)
    }

    /** Six additive radial blobs. They are smooth, so they are evaluated on a coarse grid and interpolated. */
    private fun drawIdle(b: RectD, w: Double) {
        var radius = 1.0
        for (i in 0 until IdleAnimation.BLOBS) {
            val blob = IdleAnimation.blob(i, w, b)
            blobX[i] = blob.cx; blobY[i] = blob.cy; radius = blob.radius
        }
        val step = IDLE_STEP
        val gw = width / step + 2
        val gh = height / step + 2
        if (idleGrid.size < gw * gh) idleGrid = IntArray(gw * gh)
        val grid = idleGrid
        for (gy in 0 until gh) {
            val wy = oy + (gy * step) / ppm
            for (gx in 0 until gw) {
                val wx = ox + (gx * step) / ppm
                var r = 0.0; var gr = 0.0; var bl = 0.0
                for (i in 0 until IdleAnimation.BLOBS) {
                    val dx = wx - blobX[i]
                    val dy = wy - blobY[i]
                    val d = sqrt(dx * dx + dy * dy)
                    if (d >= radius) continue
                    val a = IdleAnimation.CENTRE_ALPHA * (1.0 - d / radius)
                    val col = IdleAnimation.color(i)
                    r += ((col shr 16) and 0xFF) * a; gr += ((col shr 8) and 0xFF) * a; bl += (col and 0xFF) * a
                }
                grid[gy * gw + gx] = (min(255.0, r).toInt() shl 16) or (min(255.0, gr).toInt() shl 8) or min(255.0, bl).toInt()
            }
        }
        val dst = pixels
        for (y in 0 until height) {
            val gy = y / step
            val fy = (y % step) * 256 / step
            var o = y * width
            for (x in 0 until width) {
                val gx = x / step
                val fxp = (x % step) * 256 / step
                val p = gy * gw + gx
                dst[o++] = mix(mix(grid[p], grid[p + 1], fxp), mix(grid[p + gw], grid[p + gw + 1], fxp), fy)
            }
        }
    }

    private var idleGrid = IntArray(0)

    private fun drawSnow(b: RectD, t: Double) {
        val n = Overlays.count(b, Overlays.SNOW_AREA)
        var f = snow
        if (f == null || f.n != n) { f = SnowField(n); snow = f }
        val bottom = oy + height / ppm
        val right = ox + width / ppm
        g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Overlays.SNOW_ALPHA.toFloat())
        g.color = Color.WHITE
        for (i in 0 until n) {
            val r = f.r[i]
            val y = f.y(i, t, b)
            if (y < oy - r || y > bottom + r) continue
            val x = f.x(i, t, b)
            if (x < ox - r || x > right + r) continue
            val pr = max(0.75f, (r * ppm).toFloat())
            ellipse.setFrame(px(x) - pr, py(y) - pr, 2 * pr, 2 * pr)
            g.fill(ellipse)
        }
        g.composite = AlphaComposite.SrcOver
    }

    private fun drawRain(b: RectD, t: Double) {
        val n = Overlays.count(b, Overlays.RAIN_AREA)
        var f = rain
        if (f == null || f.n != n) { f = RainField(n); rain = f }
        val bottom = oy + height / ppm
        val right = ox + width / ppm
        g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Overlays.RAIN_ALPHA.toFloat())
        g.color = Color.WHITE
        g.stroke = BasicStroke(max(1f, (Overlays.RAIN_WIDTH_MM * ppm).toFloat()))
        for (i in 0 until n) {
            val len = f.len[i]
            val y = f.y(i, t, b)
            if (y < oy || y - len > bottom) continue
            val x = f.x(i, b)
            if (x < ox || x - Overlays.RAIN_SLANT * len > right) continue
            line.setLine(px(x), py(y), px(x - Overlays.RAIN_SLANT * len), py(y - len))
            g.draw(line)
        }
        g.composite = AlphaComposite.SrcOver
    }

    private fun drawFireflies(b: RectD, t: Double) {
        val n = Overlays.count(b, Overlays.FIREFLY_AREA)
        var f = fireflies
        if (f == null || f.n != n) { f = FireflyField(n); fireflies = f }
        val glow = Overlays.FIREFLY_GLOW_MM
        val bottom = oy + height / ppm
        val right = ox + width / ppm
        val half = (glow * ppm).toFloat()
        for (i in 0 until n) {
            val x = f.x(i, t, b)
            if (x < ox - glow || x > right + glow) continue
            val y = f.y(i, t, b)
            if (y < oy - glow || y > bottom + glow) continue
            g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, f.alpha(i, t).toFloat().coerceIn(0f, 1f))
            val cx = px(x)
            val cy = py(y)
            g.drawImage(fireflySprite, (cx - half).toInt(), (cy - half).toInt(), (2 * half).toInt(), (2 * half).toInt(), null)
        }
        g.composite = AlphaComposite.SrcOver
    }

    private fun drawSweep(b: RectD, t: Double) {
        val wd = Overlays.sweepWidth(b)
        if (wd <= 0.0) return
        val c = Overlays.sweepCentre(t, b)
        val a0 = c - wd / 2
        val a1 = c + wd / 2
        val p0 = Point2D.Float(px(b.left + a0 / 1.25), py(b.top + 0.5 * a0 / 1.25))
        val p1 = Point2D.Float(px(b.left + a1 / 1.25), py(b.top + 0.5 * a1 / 1.25))
        if (p0.distance(p1) < 0.5) return
        g.paint = LinearGradientPaint(p0, p1, SWEEP_STOPS, SWEEP_COLORS)
        g.fillRect(0, 0, width, height)
    }

    private fun makeFireflySprite(): BufferedImage {
        val size = 64
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val rgb = Overlays.FIREFLY_COLOR
        val half = size / 2.0
        val core = half * Overlays.FIREFLY_CORE_MM / Overlays.FIREFLY_GLOW_MM
        for (y in 0 until size) for (x in 0 until size) {
            val d = sqrt((x + 0.5 - half) * (x + 0.5 - half) + (y + 0.5 - half) * (y + 0.5 - half))
            val a = if (d <= core) 1.0 else max(0.0, 0.5 * (1.0 - d / half))
            img.setRGB(x, y, ((a * 255).toInt() shl 24) or rgb)
        }
        return img
    }

    fun dispose() {
        g.dispose()
    }

    companion object {
        private const val IDLE_STEP = 8
        private val BALL = Color(BallPhysics.COLOR)
        private val BALL_HIGHLIGHT = Color(0xFFF3C4)
        private val SWEEP_STOPS = floatArrayOf(0f, 0.5f, 1f)
        private val SWEEP_COLORS = arrayOf(
            Color(255, 255, 255, 0), Color(255, 255, 255, (Overlays.SWEEP_ALPHA * 255).toInt()), Color(255, 255, 255, 0)
        )
    }
}
