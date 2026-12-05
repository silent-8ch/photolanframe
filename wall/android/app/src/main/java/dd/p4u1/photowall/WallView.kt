package dd.p4u1.photowall

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import dd.p4u1.photowall.core.Device
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.IdleAnimation
import dd.p4u1.photowall.core.Limits
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.Palette
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.Rotation
import dd.p4u1.photowall.core.Snapping
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The wall surface. Photo mode: this device's slice of the image on black.
 * Arrange mode: a map of the whole wall plus calibration controls, all drawn with Canvas
 * and sized in physical millimetres so it stays usable on a 240×432 px, 2.45" screen.
 */
@SuppressLint("ViewConstructor")
class WallView(context: Context, private val ctl: WallController, private val host: Host) : View(context) {

    interface Host {
        fun showImageUrlDialog()
        fun showMenu()
        fun showFxDialog()
    }

    private class Btn(val id: Int, val rect: RectF, val label: String, var enabled: Boolean = true)
    private class Stepper(val field: Int, val cell: RectF, val caption: String, val minus: Btn, val plus: Btn)
    private class Xf(val scale: Float, val offX: Float, val offY: Float) {
        fun x(mm: Double): Float = offX + (mm * scale).toFloat()
        fun y(mm: Double): Float = offY + (mm * scale).toFloat()
    }

    private class Drag(val id: String, val downX: Float, val downY: Float, val startX: Double, val startY: Double, val xf: Xf) {
        var moving = false
        var x = startX
        var y = startY
        var lastSent = 0L
        var releasedAt = 0L
    }

    private class Override(val deviceId: String?, val field: Int, val value: Double, val until: Long)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    private var resumed = true
    private val photo = PhotoLayer(this, ctl) {
        // long-press: arrange mode needs a live host; offline it opens the local menu instead
        if (ctl.connected) ctl.send(Protocol.setMode(Mode.ARRANGE)) else host.showMenu()
    }
    private val mapRect = RectF()
    private val panelRect = RectF()
    private val labelRect = RectF()
    private val steppers = ArrayList<Stepper>()
    private val buttons = ArrayList<Btn>()
    private var ui = 1f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var selectedId: String? = null
    private var drag: Drag? = null
    private var override: Override? = null
    private var pressed: Btn? = null
    private var gestureArrange = false
    private var gestureDead = true
    private var downX = 0f
    private var downY = 0f

    private val repeat = object : Runnable {
        override fun run() {
            val p = pressed ?: return
            if (stepFor(p)) postDelayed(this, REPEAT_MS)
        }
    }
    private val redraw = Runnable { invalidate() }
    private val frameTick = Runnable { invalidate() }

    /** Arrange mode needs a live host; while disconnected the last image keeps showing. */
    private fun isArrange(): Boolean = ctl.connected && ctl.state?.mode == Mode.ARRANGE

    fun onWallChanged() {
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        ctl.updateSurface(w, h)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(repeat)
        removeCallbacks(redraw)
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        if (!isArrange() && (ctl.cameraShowing || ctl.streamPlayer?.showing == true)) {
            // The camera preview or the host's video is playing underneath: draw nothing over it (except
            // the debug HUD) and run no local animation at all.
            removeCallbacks(frameTick)
            if (ctl.debugHud) {
                photo.drawHudOnly(canvas)
                if (resumed) postDelayed(frameTick, HUD_TICK_MS)
            }
            return
        }
        canvas.drawColor(0xFF000000.toInt())
        ctl.noteFrame()
        if (isArrange()) drawArrange(canvas) else drawPhoto(canvas)
    }

    private fun drawPhoto(canvas: Canvas) {
        val moving = photo.draw(canvas)
        // Only a device that has never reached a host says so; otherwise the wall stays text-free.
        val msg = when {
            ctl.hostError != null -> ctl.hostError
            !ctl.connected && ctl.state == null ->
                if (ctl.role == WallController.Role.HOST) "Starting host…" else "Searching for host… hold for menu"
            else -> null
        }
        if (msg != null) {
            computeUi()
            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.DEFAULT
            paint.textAlign = Paint.Align.CENTER
            paint.color = 0xFFAAAAAA.toInt()
            paint.textSize = 12f * ui
            paint.setShadowLayer(3f * ui, 0f, 0f, 0xFF000000.toInt())
            canvas.drawText(fit(msg, width * 0.94f), width / 2f, height - 14f * ui, paint)
            paint.clearShadowLayer()
            paint.textAlign = Paint.Align.LEFT
        }
        // Redraw rule: animate at 25 fps only while something is moving; otherwise only on state changes.
        removeCallbacks(frameTick)
        if (resumed && moving) postDelayed(frameTick, FRAME_MS)
    }

    /** Called from the activity's onResume/onPause: nothing animates while the activity is not visible. */
    fun setResumed(value: Boolean) {
        resumed = value
        if (value) invalidate() else removeCallbacks(frameTick)
    }

    private fun computeUi() {
        val density = resources.displayMetrics.density
        val s = ctl.surface
        // Size the UI by real millimetres: low-density small panels (Jelly Pro) need bigger px than dp gives.
        val pxPerMm = if (s != null && s.widthMm > 0) (s.widthPx / s.widthMm).toFloat() else density * 160f / 25.4f
        ui = max(density, pxPerMm / 6.3f)
        // Floor for low-pixel-count panels whose reported dpi is useless: 240 px across still gets ui = 1.25.
        ui = max(ui, min(min(width, height) / 192f, 1.25f))
    }

    private fun layoutArrange() {
        computeUi()
        val w = width.toFloat()
        val h = height.toFloat()
        steppers.clear()
        buttons.clear()
        val names = arrayOf("Scale", "Bezel X", "Bezel Y", "Bright")
        if (h >= w) {
            val rows = 4
            var rowH = 40f * ui
            var labelH = 21f * ui
            val maxPanel = h * 0.45f
            if (labelH + rows * rowH > maxPanel) {
                val k = maxPanel / (labelH + rows * rowH)
                ui *= k; rowH *= k; labelH *= k
            }
            val panelH = labelH + rows * rowH
            panelRect.set(0f, h - panelH, w, h)
            mapRect.set(0f, 0f, w, h - panelH)
            labelRect.set(0f, panelRect.top, w, panelRect.top + labelH)
            val top = labelRect.bottom
            addStepper(F_SCALE, names[0], 0f, top, w / 2, top + rowH)
            addStepper(F_BRIGHT, names[3], w / 2, top, w, top + rowH)
            addStepper(F_BEZEL_X, names[1], 0f, top + rowH, w / 2, top + 2 * rowH)
            addStepper(F_BEZEL_Y, names[2], w / 2, top + rowH, w, top + 2 * rowH)
            val bw = w / 3
            var by = top + 2 * rowH
            buttons.add(Btn(B_URL, RectF(0f, by, bw, by + rowH), "URL"))
            buttons.add(Btn(B_ROTATE, RectF(bw, by, 2 * bw, by + rowH), "Rotate"))
            buttons.add(Btn(B_FORGET, RectF(2 * bw, by, w, by + rowH), "Forget"))
            by += rowH
            buttons.add(Btn(B_FX, RectF(0f, by, bw, by + rowH), "FX"))
            buttons.add(Btn(B_MENU, RectF(bw, by, 2 * bw, by + rowH), "Menu"))
            buttons.add(Btn(B_DONE, RectF(2 * bw, by, w, by + rowH), "Done"))
        } else {
            val rows = 6
            var labelH = 21f * ui
            var rowH = 40f * ui
            if (labelH + rows * rowH > h) {
                val k = h / (labelH + rows * rowH)
                ui *= k; rowH *= k; labelH *= k
            }
            val panelW = min(w * 0.5f, 150f * ui)
            val left = w - panelW
            val panelTop = (h - (labelH + rows * rowH)) / 2f
            panelRect.set(left, 0f, w, h)
            mapRect.set(0f, 0f, left, h)
            labelRect.set(left, panelTop, w, panelTop + labelH)
            var y = labelRect.bottom
            addStepper(F_SCALE, names[0], left, y, w, y + rowH); y += rowH
            addStepper(F_BEZEL_X, names[1], left, y, w, y + rowH); y += rowH
            addStepper(F_BEZEL_Y, names[2], left, y, w, y + rowH); y += rowH
            addStepper(F_BRIGHT, names[3], left, y, w, y + rowH); y += rowH
            val third = panelW / 3
            buttons.add(Btn(B_URL, RectF(left, y, left + third, y + rowH), "URL"))
            buttons.add(Btn(B_ROTATE, RectF(left + third, y, left + 2 * third, y + rowH), "Rotate"))
            buttons.add(Btn(B_FORGET, RectF(left + 2 * third, y, w, y + rowH), "Forget"))
            y += rowH
            buttons.add(Btn(B_FX, RectF(left, y, left + third, y + rowH), "FX"))
            buttons.add(Btn(B_MENU, RectF(left + third, y, left + 2 * third, y + rowH), "Menu"))
            buttons.add(Btn(B_DONE, RectF(left + 2 * third, y, w, y + rowH), "Done"))
        }
        val sel = selected(displayDevices())
        for (b in buttons) {
            if (b.id == B_FORGET) b.enabled = sel != null && !sel.online
            if (b.id == B_ROTATE) b.enabled = sel != null
        }
        for (st in steppers) {
            val on = st.field == F_BRIGHT || sel != null
            st.minus.enabled = on
            st.plus.enabled = on
        }
    }

    private fun addStepper(field: Int, caption: String, l: Float, t: Float, r: Float, b: Float) {
        val bw = min((r - l) * 0.31f, (b - t) * 1.15f)
        val minus = Btn(field * 2 + 100, RectF(l, t, l + bw, b), "−")
        val plus = Btn(field * 2 + 101, RectF(r - bw, t, r, b), "+")
        steppers.add(Stepper(field, RectF(l, t, r, b), caption, minus, plus))
    }

    /** Devices as shown: the host's state plus not-yet-echoed local edits (drag, held stepper). */
    private fun displayDevices(): List<Device> {
        val s = ctl.state ?: return emptyList()
        val now = SystemClock.uptimeMillis()
        val d = drag
        val o = override
        return s.devices.map { dev ->
            var r = dev
            if (d != null && d.id == dev.id && d.moving) {
                if (d.releasedAt == 0L || (now - d.releasedAt < ECHO_MS && (dev.x != d.x || dev.y != d.y))) {
                    r = r.copy(x = d.x, y = d.y)
                }
            }
            if (o != null && o.deviceId == dev.id && now < o.until) {
                r = when (o.field) {
                    F_SCALE -> r.copy(scale = o.value)
                    F_BEZEL_X -> r.copy(bezelX = o.value)
                    F_BEZEL_Y -> r.copy(bezelY = o.value)
                    else -> r
                }
            }
            r
        }
    }

    private fun selected(devices: List<Device>): Device? =
        devices.firstOrNull { it.id == selectedId } ?: devices.firstOrNull { it.id == ctl.deviceId }

    private fun computeXf(bounds: RectD): Xf {
        val pad = 6f * ui
        val availW = max(1f, mapRect.width() - 2 * pad)
        val availH = max(1f, mapRect.height() - 2 * pad)
        val scale = min(availW / max(1.0, bounds.width).toFloat(), availH / max(1.0, bounds.height).toFloat())
        return Xf(
            scale,
            mapRect.centerX() - (bounds.centerX * scale).toFloat(),
            mapRect.centerY() - (bounds.centerY * scale).toFloat()
        )
    }

    private fun drawArrange(canvas: Canvas) {
        layoutArrange()
        val state = ctl.state ?: return
        val devices = displayDevices()
        val bounds = Geometry.worldBounds(devices)
        val sel = selected(devices)
        val own = devices.firstOrNull { it.id == ctl.deviceId }

        canvas.drawColor(0xFF121212.toInt())

        // ---- map
        canvas.save()
        canvas.clipRect(mapRect)
        if (bounds != null) {
            val d = drag
            val xf = if (d != null && d.moving && d.releasedAt == 0L) d.xf else computeXf(bounds)
            val bmp = ctl.bitmap
            val info = ctl.bitmapInfo
            if (bmp != null && info != null && state.image != null) {
                val img = Geometry.imageRectMm(bounds, info.width, info.height)
                tmpRect.set(xf.x(img.left), xf.y(img.top), xf.x(img.right), xf.y(img.bottom))
                bitmapPaint.alpha = 95
                canvas.drawBitmap(bmp, null, tmpRect, bitmapPaint)
                bitmapPaint.alpha = 255
            }
            // selected on top so it stays grabbable when rects overlap
            for (dev in devices.sortedBy { if (it.id == sel?.id) 1 else 0 }) {
                drawDevice(canvas, xf, dev, dev.id == own?.id, dev.id == sel?.id)
            }
        }
        // this device's own order number, large
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.LEFT
        if (own != null) {
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = 40f * ui
            paint.setShadowLayer(3f * ui, 0f, 0f, 0xFF000000.toInt())
            paint.color = Palette.colorFor(own.order)
            canvas.drawText(own.order.toString(), 5f * ui, 38f * ui, paint)
            paint.clearShadowLayer()
        }
        // status / error line
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 10.5f * ui
        val err = ctl.currentError()
        val status = err ?: when (ctl.role) {
            WallController.Role.HOST -> "Host" + (ctl.localIp?.let { " $it" } ?: "")
            else -> "Frame → " + (ctl.hostAddress?.hostAddress ?: "?")
        }
        val text = fit(status, mapRect.width() - 8f * ui)
        val tw = paint.measureText(text)
        val ty = mapRect.bottom - 5f * ui
        paint.color = if (err != null) 0xE0B00020.toInt() else 0x99000000.toInt()
        canvas.drawRect(mapRect.left, ty - 12f * ui, mapRect.left + tw + 8f * ui, mapRect.bottom, paint)
        paint.color = if (err != null) 0xFFFFFFFF.toInt() else 0xFFBBBBBB.toInt()
        canvas.drawText(text, mapRect.left + 4f * ui, ty, paint)
        canvas.restore()

        // ---- panel
        paint.style = Paint.Style.FILL
        paint.color = 0xFF1E1E1E.toInt()
        canvas.drawRect(panelRect, paint)

        // selected device label
        paint.textAlign = Paint.Align.LEFT
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = 12.5f * ui
        if (sel != null) {
            val chip = labelRect.height() * 0.62f
            val cx = labelRect.left + 4f * ui
            val cy = labelRect.centerY() - chip / 2
            paint.color = Palette.colorFor(sel.order)
            canvas.drawRect(cx, cy, cx + chip, cy + chip, paint)
            val label = "#${sel.order} ${sel.name}" +
                (if (sel.rotation != 0) " ${sel.rotation}°" else "") +
                (if (sel.id == ctl.deviceId) " (this)" else "") + (if (!sel.online) " · offline" else "")
            paint.color = if (sel.online) 0xFFFFFFFF.toInt() else 0xFFFFB0B0.toInt()
            canvas.drawText(
                fit(label, labelRect.width() - chip - 12f * ui),
                cx + chip + 4f * ui, labelRect.centerY() + paint.textSize * 0.36f, paint
            )
        }

        for (st in steppers) drawStepper(canvas, st, sel, state.brightness)
        for (b in buttons) {
            val fill = when {
                b.id == B_DONE -> 0xFF2E8B3A.toInt()
                b.id == B_FORGET && b.enabled -> 0xFF9C2433.toInt()
                else -> 0xFF3A3A3A.toInt()
            }
            drawButton(canvas, b, fill, 13f * ui)
        }
    }

    private fun drawDevice(canvas: Canvas, xf: Xf, d: Device, isOwn: Boolean, isSelected: Boolean) {
        val color = Palette.colorFor(d.order)
        val sr = Geometry.screenRect(d)
        val or = Geometry.outerRect(d)
        val l = xf.x(sr.left)
        val t = xf.y(sr.top)
        val r = xf.x(sr.right)
        val b = xf.y(sr.bottom)

        // screen rect, filled with the device colour (dimmed + hatched when offline)
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = if (d.online) 205 else 70
        canvas.drawRect(l, t, r, b, paint)
        if (!d.online) {
            canvas.save()
            canvas.clipRect(l, t, r, b)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = max(1f, 1f * ui)
            paint.color = color
            paint.alpha = 190
            val step = 7f * ui
            var x = l - (b - t)
            while (x < r) {
                canvas.drawLine(x, b, x + (b - t), t, paint)
                x += step
            }
            canvas.restore()
        }

        // outer rect outline
        paint.style = Paint.Style.STROKE
        paint.alpha = 255
        paint.color = if (isSelected) 0xFFFFE000.toInt() else color
        paint.strokeWidth = if (isSelected) 2f * ui else max(1f, 1f * ui)
        if (!d.online && !isSelected) paint.alpha = 130
        canvas.drawRect(xf.x(or.left), xf.y(or.top), xf.x(or.right), xf.y(or.bottom), paint)

        // highlight this device's own screen
        if (isOwn) {
            paint.color = 0xFFFFFFFF.toInt()
            paint.strokeWidth = 2f * ui
            val i = paint.strokeWidth / 2
            canvas.drawRect(l + i, t + i, r - i, b - i, paint)
        }

        // order number, centred
        paint.style = Paint.Style.FILL
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = max(8f * ui, min((b - t) * 0.5f, (r - l) * 0.7f))
        paint.color = 0xFFFFFFFF.toInt()
        paint.alpha = if (d.online) 255 else 170
        paint.setShadowLayer(2f * ui, 0f, 0f, 0xFF000000.toInt())
        canvas.drawText(d.order.toString(), (l + r) / 2, (t + b) / 2 + paint.textSize * 0.36f, paint)
        paint.clearShadowLayer()
        paint.alpha = 255
        paint.textAlign = Paint.Align.LEFT
    }

    private fun drawStepper(canvas: Canvas, st: Stepper, sel: Device?, brightness: Double) {
        drawButton(canvas, st.minus, 0xFF3A3A3A.toInt(), 22f * ui)
        drawButton(canvas, st.plus, 0xFF3A3A3A.toInt(), 22f * ui)
        val value = valueOf(st.field, sel, brightness)
        val text = when {
            value == null -> "–"
            st.field == F_SCALE || st.field == F_BRIGHT -> String.format(Locale.US, "%.2f", value)
            else -> String.format(Locale.US, "%.1f", value)
        }
        val cx = (st.minus.rect.right + st.plus.rect.left) / 2
        val room = st.plus.rect.left - st.minus.rect.right - 2f * ui
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT
        paint.color = 0xFFAAAAAA.toInt()
        paint.textSize = 9.5f * ui
        while (paint.textSize > 5f && paint.measureText(st.caption) > room) paint.textSize -= 0.5f
        canvas.drawText(st.caption, cx, st.cell.top + st.cell.height() * 0.36f, paint)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.color = 0xFFFFFFFF.toInt()
        paint.textSize = 14f * ui
        while (paint.textSize > 5f && paint.measureText(text) > room) paint.textSize -= 0.5f
        canvas.drawText(text, cx, st.cell.top + st.cell.height() * 0.80f, paint)
        paint.textAlign = Paint.Align.LEFT
    }

    private fun drawButton(canvas: Canvas, b: Btn, fill: Int, textSize: Float) {
        val inset = 1.5f * ui
        tmpRect.set(b.rect.left + inset, b.rect.top + inset, b.rect.right - inset, b.rect.bottom - inset)
        paint.style = Paint.Style.FILL
        paint.color = if (pressed === b || pressed?.id == b.id) 0xFF777777.toInt() else fill
        if (!b.enabled) paint.color = 0xFF262626.toInt()
        canvas.drawRoundRect(tmpRect, 4f * ui, 4f * ui, paint)
        paint.color = if (b.enabled) 0xFFFFFFFF.toInt() else 0xFF5A5A5A.toInt()
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = textSize
        while (paint.textSize > 5f && paint.measureText(b.label) > tmpRect.width() - 2f * ui) paint.textSize -= 0.5f
        canvas.drawText(b.label, tmpRect.centerX(), tmpRect.centerY() + paint.textSize * 0.36f, paint)
        paint.textAlign = Paint.Align.LEFT
    }

    /** Truncates with an ellipsis so text never overflows a tiny screen. Uses the paint's current size. */
    private fun fit(text: String, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var s = text
        while (s.length > 1 && paint.measureText("$s…") > maxWidth) s = s.substring(0, s.length - 1)
        return "$s…"
    }

    // ------------------------------------------------------------------ values

    private fun valueOf(field: Int, sel: Device?, brightness: Double): Double? {
        if (field == F_BRIGHT) {
            val o = override
            return if (o != null && o.field == F_BRIGHT && SystemClock.uptimeMillis() < o.until) o.value else brightness
        }
        return when (field) {
            F_SCALE -> sel?.scale
            F_BEZEL_X -> sel?.bezelX
            F_BEZEL_Y -> sel?.bezelY
            else -> null
        }
    }

    /** Applies one −/+ step for a stepper button. Returns false when the button is not a usable stepper. */
    private fun stepFor(b: Btn): Boolean {
        if (b.id < 100 || !b.enabled || !isArrange()) return false
        val field = (b.id - 100) / 2
        val dir = if ((b.id - 100) % 2 == 0) -1.0 else 1.0
        val state = ctl.state ?: return false
        val sel = selected(displayDevices())
        val cur = valueOf(field, sel, state.brightness) ?: return false
        val until = SystemClock.uptimeMillis() + ECHO_MS
        when (field) {
            F_BRIGHT -> {
                val v = Limits.step(cur, dir * Limits.BRIGHTNESS_STEP, Limits.BRIGHTNESS_MIN, Limits.BRIGHTNESS_MAX)
                override = Override(null, field, v, until)
                ctl.send(Protocol.setBrightness(v))
            }
            F_SCALE -> {
                val id = sel?.id ?: return false
                val v = Limits.step(cur, dir * Limits.SCALE_STEP, Limits.SCALE_MIN, Limits.SCALE_MAX)
                override = Override(id, field, v, until)
                ctl.send(Protocol.setDevice(id, scale = v))
            }
            else -> {
                val id = sel?.id ?: return false
                val v = Limits.step(cur, dir * Limits.BEZEL_STEP, Limits.BEZEL_MIN, Limits.BEZEL_MAX)
                override = Override(id, field, v, until)
                ctl.send(if (field == F_BEZEL_X) Protocol.setDevice(id, bezelX = v) else Protocol.setDevice(id, bezelY = v))
            }
        }
        removeCallbacks(redraw)
        postDelayed(redraw, ECHO_MS + 20)
        invalidate()
        return true
    }

    // ------------------------------------------------------------------ touch

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    @SuppressLint("ClickableViewAccessibility") // performClick is called from the gesture handlers below
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            gestureDead = false
            gestureArrange = isArrange()
            downX = event.x
            downY = event.y
        } else if (!gestureDead && gestureArrange != isArrange()) {
            // The wall switched mode mid-gesture (e.g. the long-press itself): drop the rest of it.
            cancelGesture()
        }
        if (action == MotionEvent.ACTION_UP && !gestureArrange) performClick()
        if (gestureDead) return true
        if (gestureArrange) arrangeTouch(event) else photoTouch(event)
        return true
    }

    private fun cancelGesture() {
        val wasPhoto = !gestureDead && !gestureArrange
        gestureDead = true
        if (wasPhoto) photo.cancelTouch()
        removeCallbacks(repeat)
        pressed = null
        val d = drag
        if (d != null && d.releasedAt == 0L) drag = null
        invalidate()
    }

    private fun photoTouch(e: MotionEvent) {
        photo.onTouch(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) gestureDead = true
    }

    private fun arrangeTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                layoutArrange()
                val b = buttonAt(e.x, e.y)
                if (b != null) {
                    if (!b.enabled) return
                    pressed = b
                    if (b.id >= 100) {
                        stepFor(b)
                        postDelayed(repeat, REPEAT_START_MS)
                    }
                    invalidate()
                } else if (mapRect.contains(e.x, e.y)) {
                    beginDrag(e.x, e.y)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val p = pressed
                if (p != null) {
                    if (!p.rect.contains(e.x, e.y)) {
                        pressed = null
                        removeCallbacks(repeat)
                        invalidate()
                    }
                    return
                }
                val d = drag ?: return
                if (d.releasedAt != 0L) return
                if (!d.moving && (abs(e.x - d.downX) > touchSlop || abs(e.y - d.downY) > touchSlop)) {
                    d.moving = true
                    selectedId = d.id
                }
                if (d.moving) moveDrag(d, e.x, e.y, false)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(repeat)
                val p = pressed
                pressed = null
                if (p != null) {
                    if (p.id < 100 && p.rect.contains(e.x, e.y)) click(p)
                    performClick()
                } else {
                    val d = drag
                    if (d != null && d.releasedAt == 0L) {
                        if (d.moving) {
                            moveDrag(d, e.x, e.y, true)
                            d.releasedAt = SystemClock.uptimeMillis()
                            removeCallbacks(redraw)
                            postDelayed(redraw, ECHO_MS + 20)
                        } else {
                            selectedId = d.id // tap selects
                            drag = null
                            performClick()
                        }
                    }
                }
                gestureDead = true
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> cancelGesture()
        }
    }

    private fun buttonAt(x: Float, y: Float): Btn? {
        for (st in steppers) {
            if (st.minus.rect.contains(x, y)) return st.minus
            if (st.plus.rect.contains(x, y)) return st.plus
        }
        return buttons.firstOrNull { it.rect.contains(x, y) }
    }

    private fun click(b: Btn) {
        when (b.id) {
            B_URL -> host.showImageUrlDialog()
            B_MENU -> host.showMenu()
            B_FX -> host.showFxDialog()
            B_DONE -> ctl.send(Protocol.setMode(Mode.PHOTO))
            B_ROTATE -> {
                val sel = selected(displayDevices()) ?: return
                ctl.send(Protocol.setDevice(sel.id, rotation = Rotation.next(sel.rotation)))
            }
            B_FORGET -> {
                val sel = selected(displayDevices()) ?: return
                if (!sel.online) {
                    ctl.send(Protocol.forget(sel.id))
                    selectedId = null
                }
            }
        }
    }

    private fun beginDrag(x: Float, y: Float) {
        val devices = displayDevices()
        val bounds = Geometry.worldBounds(devices) ?: return
        val xf = computeXf(bounds)
        val mx = ((x - xf.offX) / xf.scale).toDouble()
        val my = ((y - xf.offY) / xf.scale).toDouble()
        val sel = selected(devices)
        // The selected device wins when rects overlap; otherwise the smallest rect under the finger.
        val hits = devices.filter { Geometry.outerRect(it).contains(mx, my) }
        val hit = hits.firstOrNull { it.id == sel?.id && selectedId != null }
            ?: hits.minByOrNull { Geometry.outerRect(it).let { r -> r.width * r.height } }
            ?: return
        drag = Drag(hit.id, x, y, hit.x, hit.y, xf)
    }

    private fun moveDrag(d: Drag, x: Float, y: Float, final: Boolean) {
        val devices = ctl.state?.devices ?: return
        val dev = devices.firstOrNull { it.id == d.id } ?: return
        var nx = d.startX + (x - d.downX) / d.xf.scale
        var ny = d.startY + (y - d.downY) / d.xf.scale
        val outer = Geometry.outerRect(dev.copy(x = nx, y = ny))
        val others = devices.filter { it.id != d.id }.map { Geometry.outerRect(it) }
        val (sx, sy) = Snapping.snap(outer, others)
        nx += sx
        ny += sy
        d.x = nx
        d.y = ny
        val now = SystemClock.uptimeMillis()
        if (final || now - d.lastSent >= MOVE_INTERVAL_MS) {
            d.lastSent = now
            ctl.send(Protocol.moveDevice(d.id, nx, ny))
        }
        invalidate()
    }

    companion object {
        private const val REPEAT_START_MS = 400L
        private const val REPEAT_MS = 80L
        private const val MOVE_INTERVAL_MS = 100L
        /** How long a local edit is shown before the host's echo is trusted again. */
        private const val ECHO_MS = 700L

        private const val F_SCALE = 0
        private const val F_BEZEL_X = 1
        private const val F_BEZEL_Y = 2
        private const val F_BRIGHT = 3

        private const val B_URL = 1
        private const val B_FORGET = 2
        private const val B_MENU = 3
        private const val B_DONE = 4
        private const val B_ROTATE = 5
        private const val B_FX = 6
        /** 25 fps while something moves. */
        private const val FRAME_MS = 40L
        private const val HUD_TICK_MS = 250L
    }
}
