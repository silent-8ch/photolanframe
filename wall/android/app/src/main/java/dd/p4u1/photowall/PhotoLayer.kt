package dd.p4u1.photowall

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import dd.p4u1.photowall.core.BallPhysics
import dd.p4u1.photowall.core.ClockFace
import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Effects
import dd.p4u1.photowall.core.FireflyField
import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.GestureMachine
import dd.p4u1.photowall.core.Hello
import dd.p4u1.photowall.core.IdleAnimation
import dd.p4u1.photowall.core.Motion
import dd.p4u1.photowall.core.Overlays
import dd.p4u1.photowall.core.Placement
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.RainField
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.RippleSet
import dd.p4u1.photowall.core.SnowField
import dd.p4u1.photowall.core.Transition
import dd.p4u1.photowall.core.ViewState
import dd.p4u1.photowall.core.WallState
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Photo mode: draws picture / idle animation with transition → ball → clock → overlay → ripples
 * (PROTOCOL.md "Effects"), and turns touches into the photo-mode gestures. Everything is positioned
 * in world millimetres. All paints, shaders, matrices and scratch arrays are created once; a frame
 * allocates nothing.
 */
class PhotoLayer(private val view: View, private val ctl: WallController, private val onArrange: () -> Unit) {

    // ---- this device's window onto the world (refreshed when the state or the surface changes)
    private var frameState: WallState? = null
    private var frameSurface: Hello? = null
    private var haveFrame = false
    private var inWall = false
    private var bounds = RectD(0.0, 0.0, 1.0, 1.0)
    private var ballBounds = RectD(0.0, 0.0, 0.0, 0.0)
    private var ox = 0.0
    private var oy = 0.0
    private var ppm = 1.0

    // ---- displayed (eased) view
    private var dvZoom = 1.0
    private var dvCx = 0.5
    private var dvCy = 0.5
    private var dvInit = false
    private var lastFrameMs = 0L
    private var gestureView = false
    private var gestureViewHoldUntil = 0L

    // ---- pinch
    private var pinchOk = false
    private var pinchZoom = 1.0
    private val pinchAnchor = DoubleArray(2)

    // ---- ball held by this device's finger
    private var localBall = false
    private var localBallX = 0.0
    private var localBallY = 0.0
    private var localBallAt = 0.0
    private var localBallUntil = 0L

    // ---- reusable drawing objects
    private val place = DoubleArray(4)
    private val poseScratch = DoubleArray(3)
    private val rect = RectF()
    private val matrix = Matrix()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val idleShaders = Array(IdleAnimation.BLOBS) { i ->
        val c = IdleAnimation.color(i) and 0x00FFFFFF
        val centre = c or ((IdleAnimation.CENTRE_ALPHA * 255).roundToInt() shl 24)
        RadialGradient(0f, 0f, 1f, centre, c, Shader.TileMode.CLAMP)
    }
    private val idlePaints = Array(IdleAnimation.BLOBS) {
        Paint().apply {
            isDither = true
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
    }
    private val wipeShader = LinearGradient(0f, 0f, 1f, 0f, 0xFF000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
    private val wipePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() or BallPhysics.COLOR }
    private val ballHighlight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFF3C4.toInt() }
    private val clockPlatePaint = Paint().apply {
        color = 0xFF000000.toInt()
        alpha = (ClockFace.PLATE_ALPHA * 255).roundToInt()
    }
    private val clockPaint = Paint()
    private val clockRects = DoubleArray(ClockFace.MAX_RECTS * 4)
    private val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        alpha = (Overlays.SNOW_ALPHA * 255).roundToInt()
    }
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        alpha = (Overlays.RAIN_ALPHA * 255).roundToInt()
        style = Paint.Style.STROKE
    }
    private val rainLines = FloatArray(400 * 4)
    private val fireflyPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fireflySprite: Bitmap = makeFireflySprite()
    private val sweepShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(0x00FFFFFF, ((Overlays.SWEEP_ALPHA * 255).roundToInt() shl 24) or 0xFFFFFF, 0x00FFFFFF),
        floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
    )
    private val sweepPaint = Paint()
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
    }
    private var snow: SnowField? = null
    private var rain: RainField? = null
    private var fireflies: FireflyField? = null

    // ---- gestures
    private val machine = GestureMachine { _ ->
        val b = ctl.state?.ball
        if (!inWall || b == null) null else {
            val w = ctl.wallTimeMs()
            doubleArrayOf(BallPhysics.posX(b, w), BallPhysics.posY(b, w))
        }
    }
    private val longPressTimer = Runnable { run(machine.timer(SystemClock.uptimeMillis())) }

    /** True when photo mode currently shows no picture at all (the idle animation). */
    var showingIdle = false
        private set

    private fun refreshFrame() {
        val s = ctl.state
        val surf = ctl.surface
        if (s === frameState && surf === frameSurface && haveFrame) return
        frameState = s
        frameSurface = surf
        val own: Device? = s?.device(ctl.deviceId)
        val b = s?.let { Geometry.worldBounds(it.devices) }
        if (s != null && own != null && b != null) {
            inWall = true
            bounds = b
            ox = own.x
            oy = own.y
            ppm = Geometry.pixelsPerMm(own)
            haveFrame = true
        } else if (surf != null) {
            // not part of a wall (yet): the world is just this screen at 0,0
            inWall = false
            bounds = RectD(0.0, 0.0, surf.widthMm, surf.heightMm)
            ox = 0.0
            oy = 0.0
            ppm = surf.widthPx / surf.widthMm
            haveFrame = true
        } else {
            haveFrame = false
        }
        ballBounds = BallPhysics.bounds(bounds)
    }

    private fun px(wx: Double): Float = ((wx - ox) * ppm).toFloat()
    private fun py(wy: Double): Float = ((wy - oy) * ppm).toFloat()

    // ------------------------------------------------------------------ drawing

    /** Draws one frame. Returns true while something is moving and another frame is needed soon. */
    fun draw(canvas: Canvas): Boolean {
        refreshFrame()
        showingIdle = false
        if (!haveFrame || bounds.width <= 0.0 || bounds.height <= 0.0) return false
        val s = ctl.state
        val fx: Effects = s?.effects ?: DEFAULT_EFFECTS
        val w = ctl.wallTimeMs()
        val t = w / 1000.0
        var moving = easeView(s?.view ?: DEFAULT_VIEW)

        // ---- picture (or idle animation) with transition
        val pic = if (inWall && s?.image != null) ctl.picture else null
        if (pic == null) {
            drawIdle(canvas, w)
            showingIdle = true
            moving = true
        } else if (ctl.transitionActive) {
            val start = ctl.transitionStartMs
            val p = if (fx.transition == Fx.NONE) (if (w >= start) 1.0 else 0.0) else Transition.progress(w, start)
            if (p >= 1.0) {
                ctl.finishTransition()
                drawPicture(canvas, pic, 255, fx.drift, t)
                if (fx.drift) moving = true
            } else {
                val old = ctl.previous
                if (old != null) drawPicture(canvas, old, 255, fx.drift, t) else drawIdle(canvas, w)
                if (p > 0.0) {
                    if (fx.transition == Fx.WIPE) drawWipe(canvas, pic, p, fx.drift, t)
                    else drawPicture(canvas, pic, (p * 255).roundToInt(), fx.drift, t)
                }
                moving = true
            }
        } else {
            drawPicture(canvas, pic, 255, fx.drift, t)
            if (fx.drift) moving = true
        }

        // ---- ball
        val ball = s?.ball
        if (ball != null && inWall) {
            var bx = BallPhysics.posX(ball, w)
            var by = BallPhysics.posY(ball, w)
            if (localBall) {
                // our own finger is ahead of the host's echo; drop the override once the host has caught up
                val released = localBallUntil != 0L
                if (released && (ball.at != localBallAt || SystemClock.uptimeMillis() > localBallUntil)) {
                    localBall = false
                } else {
                    bx = localBallX
                    by = localBallY
                }
            }
            val r = (BallPhysics.RADIUS_MM * ppm).toFloat()
            val cx = px(bx)
            val cy = py(by)
            if (cx > -r && cy > -r && cx < view.width + r && cy < view.height + r) {
                canvas.drawCircle(cx, cy, r, ballPaint)
                canvas.drawCircle(cx - r * 0.3f, cy - r * 0.32f, r * 0.34f, ballHighlight)
            }
            if (localBall || BallPhysics.speed(ball, w) > BALL_REST_MM_S) moving = true
        } else {
            localBall = false
        }

        // ---- clock (PROTOCOL.md, "Clock (v6)"): drawn wherever its segment puts it, never clipped or bounced here
        val clock = s?.clock
        if (clock != null && inWall) {
            val size = ClockFace.SIZE
            val cx = ClockFace.centreX(clock, w)
            val cy = ClockFace.centreY(clock, w)
            val left = px(cx - size.pw / 2)
            val top = py(cy - size.ph / 2)
            val right = px(cx + size.pw / 2)
            val bottom = py(cy + size.ph / 2)
            if (right > 0f && bottom > 0f && left < view.width && top < view.height) {
                canvas.drawRect(left, top, right, bottom, clockPlatePaint)
                clockPaint.color = ClockFace.color(clock.n)
                val n = ClockFace.rects(ClockFace.hhmm(w, s?.tzOffsetMin ?: 0), cx, cy, size, clockRects)
                for (i in 0 until n) {
                    val l = clockRects[i * 4]
                    val t0 = clockRects[i * 4 + 1]
                    canvas.drawRect(px(l), py(t0), px(l + clockRects[i * 4 + 2]), py(t0 + clockRects[i * 4 + 3]), clockPaint)
                }
            }
            moving = true
        }

        // ---- overlay
        when (fx.overlay) {
            Fx.SNOW -> { drawSnow(canvas, t); moving = true }
            Fx.RAIN -> { drawRain(canvas, t); moving = true }
            Fx.FIREFLIES -> { drawFireflies(canvas, t); moving = true }
            Fx.SWEEP -> { drawSweep(canvas, t); moving = true }
        }

        // ---- ripples
        val ripples = ctl.ripples
        ripples.prune(w)
        if (ripples.count > 0) {
            ripplePaint.strokeWidth = max(1f, (RippleSet.STROKE_MM * ppm).toFloat())
            for (i in 0 until ripples.count) {
                val age = ripples.ageOf(i, w)
                val fade = RippleSet.fade(age)
                if (fade <= 0.0) continue
                val r = RippleSet.radius(age)
                val cx = px(ripples.x(i))
                val cy = py(ripples.y(i))
                ripplePaint.alpha = (RippleSet.OUTER_ALPHA * fade * 255).roundToInt()
                canvas.drawCircle(cx, cy, (r * ppm).toFloat(), ripplePaint)
                val inner = r - RippleSet.INNER_GAP_MM
                if (inner > 0.0) {
                    ripplePaint.alpha = (RippleSet.INNER_ALPHA * fade * 255).roundToInt()
                    canvas.drawCircle(cx, cy, (inner * ppm).toFloat(), ripplePaint)
                }
            }
            moving = true
        }

        // ---- debug HUD (local)
        if (ctl.debugHud) {
            drawHud(canvas)
            moving = true
        }
        return moving
    }

    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        typeface = android.graphics.Typeface.MONOSPACE
        setShadowLayer(3f, 0f, 0f, 0xFF000000.toInt())
    }
    private val hudBack = Paint().apply { color = 0x99000000.toInt() }
    private val hudText = StringBuilder(96)

    /** Clock offset / rtt and, for a GIF, the frame the timeline expects vs the one on screen. */
    private fun drawHud(canvas: Canvas) {
        val size = max(9f, min(view.width, view.height) / 22f)
        hudPaint.textSize = size
        val stream = ctl.streamPlayer
        val streaming = stream?.showing == true
        val gif = if (streaming) null else ctl.picture?.gif
        canvas.drawRect(0f, 0f, view.width.toFloat(), size * (if (gif != null) 4.8f else 2.6f), hudBack)
        hudText.setLength(0)
        hudText.append("off ").append(Math.round(ctl.clockOffsetMs())).append("ms rtt ")
        val rtt = ctl.clockRttMs()
        if (rtt < 0) hudText.append("-") else hudText.append(Math.round(rtt)).append("ms")
        if (!ctl.connected) hudText.append(" OFFLINE")
        canvas.drawText(hudText, 0, hudText.length, size * 0.3f, size * 1.1f, hudPaint)
        // STREAM or LOCAL, stream fps, dropped frames, decoder name
        hudText.setLength(0)
        if (ctl.cameraShowing) {
            hudText.append("CAMERA")
        } else if (streaming && stream != null) {
            hudText.append("STREAM ")
            if (stream.level >= 0) hudText.append('Q').append(stream.level).append(' ')
            hudText.append(Math.round(stream.fps)).append("fps drop ").append(stream.dropped)
                .append(' ').append(stream.decoderName)
        } else {
            hudText.append("LOCAL")
            if (stream != null && stream.connected) {
                hudText.append(" (stream ").append(Math.round(stream.fps)).append("fps late ").append(stream.dropped).append(')')
            }
        }
        canvas.drawText(hudText, 0, hudText.length, size * 0.3f, size * 2.2f, hudPaint)
        if (gif != null) {
            val expected = gif.expectedIndex()
            hudText.setLength(0)
            hudText.append("gif want ").append(expected).append(" shown ").append(gif.shownIndex)
                .append('/').append(gif.frameCount).append(if (expected == gif.shownIndex) "" else " LATE")
            canvas.drawText(hudText, 0, hudText.length, size * 0.3f, size * 3.3f, hudPaint)
            hudText.setLength(0)
            hudText.append("skip ").append(gif.skipped).append(" dec ").append(Math.round(gif.decodeCostMs))
                .append("ms 1/").append(gif.sample)
            canvas.drawText(hudText, 0, hudText.length, size * 0.3f, size * 4.4f, hudPaint)
        }
    }

    /** While the stream or the camera preview is on screen only the HUD is drawn locally. */
    fun drawHudOnly(canvas: Canvas) {
        drawHud(canvas)
    }

    /** Eases the displayed view toward the state's; returns true while it is still moving. */
    private fun easeView(target: ViewState): Boolean {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 0.0 else ((now - lastFrameMs).coerceIn(0L, 250L)) / 1000.0
        lastFrameMs = now
        if (!dvInit) {
            dvInit = true
            dvZoom = target.zoom; dvCx = target.cx; dvCy = target.cy
            return false
        }
        if (gestureView) {
            // the touched device shows its own gesture immediately; follow the host again once it has echoed it
            val caughtUp = abs(target.zoom - dvZoom) < 1e-6 && abs(target.cx - dvCx) < 1e-6 && abs(target.cy - dvCy) < 1e-6
            if (gestureViewHoldUntil != 0L && (caughtUp || now > gestureViewHoldUntil)) gestureView = false
            return true
        }
        val dz = target.zoom - dvZoom
        val dx = target.cx - dvCx
        val dy = target.cy - dvCy
        if (abs(dz) < 1e-4 && abs(dx) < 1e-5 && abs(dy) < 1e-5) {
            dvZoom = target.zoom; dvCx = target.cx; dvCy = target.cy
            return false
        }
        dvZoom = Placement.ease(dvZoom, target.zoom, dt)
        dvCx = Placement.ease(dvCx, target.cx, dt)
        dvCy = Placement.ease(dvCy, target.cy, dt)
        return true
    }

    /**
     * Draws a picture with its own motion path (Motion v3): the picture point (cx, cy) sits at B's centre,
     * scaled by s and rotated by θ about B's centre. [t] is wall time in seconds.
     */
    private fun drawPicture(canvas: Canvas, pic: WallController.Picture, alpha: Int, drift: Boolean, t: Double) {
        val info = pic.info
        val iw = info.width
        val ih = info.height
        Motion.place(bounds, iw, ih, dvZoom, dvCx, dvCy, drift, info.rev, info.at, t * 1000.0, place, poseScratch)
        val s = place[Motion.SCALE] * ppm
        val w = (iw * s).toFloat()
        val h = (ih * s).toFloat()
        val l = (-place[Motion.CX] * iw * s).toFloat()
        val tp = (-place[Motion.CY] * ih * s).toFloat()
        rect.set(l, tp, l + w, tp + h)
        bitmapPaint.alpha = alpha
        val theta = place[Motion.THETA]
        canvas.save()
        canvas.translate(px(bounds.centerX), py(bounds.centerY))
        if (theta != 0.0) canvas.rotate(Math.toDegrees(theta).toFloat())
        canvas.drawBitmap(pic.bitmap, null, rect, bitmapPaint)
        // black around the picture, blended the same way, so whatever is underneath fades out with it
        if (Build.VERSION.SDK_INT >= 26) canvas.clipOutRect(rect) else {
            @Suppress("DEPRECATION")
            canvas.clipRect(rect, Region.Op.DIFFERENCE)
        }
        aroundPaint.alpha = alpha
        canvas.drawPaint(aroundPaint)
        canvas.restore()
    }
    private val aroundPaint = Paint().apply { color = Color.BLACK }

    /** New picture left of the edge, plus a soft band of width F drawn through a small alpha-masked layer. */
    private fun drawWipe(canvas: Canvas, pic: WallController.Picture, p: Double, drift: Boolean, t: Double) {
        val xe = px(Transition.wipeEdge(p, bounds))
        val f = (Transition.wipeFeather(bounds) * ppm).toFloat()
        val h = view.height.toFloat()
        val w = view.width.toFloat()
        if (xe > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, xe.coerceAtMost(w), h)
            drawPicture(canvas, pic, 255, drift, t)
            canvas.restore()
        }
        val bandL = xe.coerceAtLeast(0f)
        val bandR = (xe + f).coerceAtMost(w)
        if (f > 0f && bandR > bandL) {
            rect.set(bandL, 0f, bandR, h)
            val layer = if (Build.VERSION.SDK_INT >= 21) canvas.saveLayer(rect, null) else {
                @Suppress("DEPRECATION")
                canvas.saveLayer(rect, null, Canvas.ALL_SAVE_FLAG) // Android 4.4
            }
            canvas.clipRect(bandL, 0f, bandR, h)
            drawPicture(canvas, pic, 255, drift, t)
            matrix.setScale(f, 1f)
            matrix.postTranslate(xe, 0f)
            wipeShader.setLocalMatrix(matrix)
            wipePaint.shader = wipeShader
            canvas.drawRect(bandL, 0f, bandR, h, wipePaint)
            canvas.restoreToCount(layer)
        }
    }

    private fun drawIdle(canvas: Canvas, w: Double) {
        for (i in 0 until IdleAnimation.BLOBS) {
            val blob = IdleAnimation.blob(i, w, bounds)
            val r = (blob.radius * ppm).toFloat()
            matrix.setScale(r, r)
            matrix.postTranslate(px(blob.cx), py(blob.cy))
            val shader = idleShaders[i]
            shader.setLocalMatrix(matrix)
            val p = idlePaints[i]
            p.shader = shader // re-set so the hardware renderer picks up the new matrix on every API level
            canvas.drawPaint(p)
        }
    }

    private fun drawSnow(canvas: Canvas, t: Double) {
        val n = Overlays.count(bounds, Overlays.SNOW_AREA)
        var f = snow
        if (f == null || f.n != n) {
            f = SnowField(n)
            snow = f
        }
        val bottom = oy + view.height / ppm
        val right = ox + view.width / ppm
        for (i in 0 until n) {
            val r = f.r[i]
            val y = f.y(i, t, bounds)
            if (y < oy - r || y > bottom + r) continue
            val x = f.x(i, t, bounds)
            if (x < ox - r || x > right + r) continue
            canvas.drawCircle(px(x), py(y), max(0.75f, (r * ppm).toFloat()), snowPaint)
        }
    }

    private fun drawRain(canvas: Canvas, t: Double) {
        val n = Overlays.count(bounds, Overlays.RAIN_AREA)
        var f = rain
        if (f == null || f.n != n) {
            f = RainField(n)
            rain = f
        }
        val bottom = oy + view.height / ppm
        val right = ox + view.width / ppm
        var k = 0
        for (i in 0 until n) {
            val len = f.len[i]
            val y = f.y(i, t, bounds)
            if (y < oy || y - len > bottom) continue
            val x = f.x(i, bounds)
            if (x < ox || x - Overlays.RAIN_SLANT * len > right) continue
            rainLines[k++] = px(x)
            rainLines[k++] = py(y)
            rainLines[k++] = px(x - Overlays.RAIN_SLANT * len)
            rainLines[k++] = py(y - len)
        }
        if (k > 0) {
            rainPaint.strokeWidth = max(1f, (Overlays.RAIN_WIDTH_MM * ppm).toFloat())
            canvas.drawLines(rainLines, 0, k, rainPaint)
        }
    }

    private fun drawFireflies(canvas: Canvas, t: Double) {
        val n = Overlays.count(bounds, Overlays.FIREFLY_AREA)
        var f = fireflies
        if (f == null || f.n != n) {
            f = FireflyField(n)
            fireflies = f
        }
        val g = Overlays.FIREFLY_GLOW_MM
        val bottom = oy + view.height / ppm
        val right = ox + view.width / ppm
        val half = (g * ppm).toFloat()
        for (i in 0 until n) {
            val x = f.x(i, t, bounds)
            if (x < ox - g || x > right + g) continue
            val y = f.y(i, t, bounds)
            if (y < oy - g || y > bottom + g) continue
            val cx = px(x)
            val cy = py(y)
            rect.set(cx - half, cy - half, cx + half, cy + half)
            fireflyPaint.alpha = (f.alpha(i, t) * 255).roundToInt()
            canvas.drawBitmap(fireflySprite, null, rect, fireflyPaint)
        }
    }

    /** The band is a linear gradient across a = (x - B.left) + 0.5 (y - B.top), i.e. along (1, 0.5). */
    private fun drawSweep(canvas: Canvas, t: Double) {
        val wd = Overlays.sweepWidth(bounds)
        if (wd <= 0.0) return
        val c = Overlays.sweepCentre(t, bounds)
        // the point with coordinate a on the line through B's top-left along (1, 0.5) is topLeft + (1, 0.5) * a / 1.25
        val a0 = c - wd / 2
        val x0 = px(bounds.left + a0 / 1.25)
        val y0 = py(bounds.top + 0.5 * a0 / 1.25)
        val len = (wd / sqrt(1.25) * ppm).toFloat()
        matrix.setScale(len, len)
        matrix.postRotate(SWEEP_ANGLE_DEG)
        matrix.postTranslate(x0, y0)
        sweepShader.setLocalMatrix(matrix)
        sweepPaint.shader = sweepShader
        canvas.drawPaint(sweepPaint)
    }

    private fun makeFireflySprite(): Bitmap {
        val size = 64
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val half = size / 2f
        val rgb = Overlays.FIREFLY_COLOR
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = RadialGradient(half, half, half, (0x80 shl 24) or rgb, rgb, Shader.TileMode.CLAMP)
        c.drawCircle(half, half, half, p)
        p.shader = null
        p.color = 0xFF000000.toInt() or rgb
        c.drawCircle(half, half, (half * Overlays.FIREFLY_CORE_MM / Overlays.FIREFLY_GLOW_MM).toFloat(), p)
        return b
    }

    // ------------------------------------------------------------------ touch

    fun onTouch(e: MotionEvent) {
        refreshFrame()
        if (!haveFrame) return
        val t = e.eventTime
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                run(machine.down(e.getPointerId(i), ox + e.getX(i) / ppm, oy + e.getY(i) / ppm, t))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                run(machine.move(e.getPointerId(i), ox + e.getX(i) / ppm, oy + e.getY(i) / ppm, t))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                run(machine.up(e.getPointerId(i), ox + e.getX(i) / ppm, oy + e.getY(i) / ppm, t))
            }
            MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        view.removeCallbacks(longPressTimer)
        machine.longPressAt?.let { view.postDelayed(longPressTimer, max(0L, it - SystemClock.uptimeMillis())) }
    }

    fun cancelTouch() {
        view.removeCallbacks(longPressTimer)
        run(machine.cancel())
    }

    private fun run(actions: List<GestureMachine.Action>) {
        for (a in actions) {
            when (a) {
                is GestureMachine.Action.Arrange -> onArrange()
                is GestureMachine.Action.Ripple -> if (inWall) ctl.send(Protocol.ripple(a.x, a.y))
                is GestureMachine.Action.ResetView -> ctl.send(Protocol.setView(ViewState()))
                is GestureMachine.Action.Nav -> ctl.send(Protocol.nav(a.dir))
                is GestureMachine.Action.PinchBegin -> beginPinch(a)
                is GestureMachine.Action.Pinch -> pinch(a)
                is GestureMachine.Action.BallMove -> {
                    localBall = true
                    localBallUntil = 0L
                    localBallX = BallPhysics.clampX(a.x, ballBounds)
                    localBallY = BallPhysics.clampY(a.y, ballBounds)
                    if (a.send) ctl.send(Protocol.ballMove(a.x, a.y))
                    view.invalidate()
                }
                is GestureMachine.Action.BallThrow -> {
                    ctl.send(Protocol.ballThrow(a.x, a.y, a.vx, a.vy))
                    // keep showing the release point until the host's new segment arrives
                    localBallAt = ctl.state?.ball?.at ?: 0.0
                    localBallUntil = SystemClock.uptimeMillis() + ECHO_HOLD_MS
                    view.invalidate()
                }
            }
        }
    }

    private fun beginPinch(a: GestureMachine.Action.PinchBegin) {
        val s = ctl.state
        val pic = ctl.picture
        pinchOk = inWall && s != null && pic != null && ctl.connected
        if (!pinchOk) return
        // the anchor is the picture point under the centroid in the placement actually on screen
        val info = pic!!.info
        pinchZoom = dvZoom
        Motion.place(
            bounds, info.width, info.height, dvZoom, dvCx, dvCy, s!!.effects.drift, info.rev, info.at,
            ctl.wallTimeMs(), place, poseScratch
        )
        Motion.pictureFraction(bounds, info.width, info.height, place, a.cx, a.cy, pinchAnchor)
        gestureView = true
        gestureViewHoldUntil = 0L
    }

    private fun pinch(a: GestureMachine.Action.Pinch) {
        if (!pinchOk) return
        val s = ctl.state
        val pic = ctl.picture
        if (s == null || pic == null) return
        val v = Motion.pinchView(
            bounds, pic.info.width, pic.info.height, pinchZoom, a.scale, pinchAnchor[0], pinchAnchor[1],
            a.cx, a.cy, s.effects.drift, pic.info.rev, pic.info.at, ctl.wallTimeMs()
        )
        dvZoom = v.zoom; dvCx = v.cx; dvCy = v.cy
        if (a.send) ctl.send(Protocol.setView(v))
        if (a.final) {
            gestureViewHoldUntil = SystemClock.uptimeMillis() + ECHO_HOLD_MS
            pinchOk = false
        }
        view.invalidate()
    }

    companion object {
        private val DEFAULT_EFFECTS = Effects()
        private val DEFAULT_VIEW = ViewState()
        private const val BALL_REST_MM_S = 0.5
        private const val ECHO_HOLD_MS = 600L
        private val SWEEP_ANGLE_DEG = Math.toDegrees(atan2(0.5, 1.0)).toFloat()
    }
}
