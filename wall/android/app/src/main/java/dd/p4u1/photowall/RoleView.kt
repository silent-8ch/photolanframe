package dd.p4u1.photowall

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/** First-launch prompt: is this phone the Host or a Frame? */
@SuppressLint("ViewConstructor")
class RoleView(context: Context, private val onChosen: (WallController.Role) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hostRect = RectF()
    private val frameRect = RectF()
    private var pressed: RectF? = null

    private fun layoutRects() {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = w * 0.08f
        if (h >= w) {
            val top = h * 0.34f
            val bh = h * 0.22f
            hostRect.set(m, top, w - m, top + bh)
            frameRect.set(m, top + bh + m, w - m, top + 2 * bh + m)
        } else {
            val top = h * 0.42f
            hostRect.set(m, top, w / 2 - m / 2, h - m)
            frameRect.set(w / 2 + m / 2, top, w - m, h - m)
        }
    }

    override fun onDraw(canvas: Canvas) {
        layoutRects()
        val w = width.toFloat()
        val h = height.toFloat()
        val unit = minOf(w, h)
        canvas.drawColor(0xFF101010.toInt())
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.color = 0xFFFFFFFF.toInt()
        paint.textSize = unit * 0.13f
        val titleY = if (h >= w) h * 0.15f else h * 0.18f
        canvas.drawText("Photo Wall", w / 2, titleY, paint)
        paint.typeface = Typeface.DEFAULT
        paint.color = 0xFFBBBBBB.toInt()
        paint.textSize = unit * 0.07f
        canvas.drawText("This phone is a…", w / 2, titleY + unit * 0.13f, paint)
        drawButton(canvas, hostRect, "Host", "runs the wall (one phone)", 0xFF3CB44B.toInt())
        drawButton(canvas, frameRect, "Frame", "joins a host", 0xFF4363D8.toInt())
    }

    private fun drawButton(canvas: Canvas, r: RectF, title: String, subtitle: String, color: Int) {
        val unit = minOf(width, height).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = if (pressed === r) 150 else 255
        canvas.drawRoundRect(r, unit * 0.04f, unit * 0.04f, paint)
        paint.alpha = 255
        paint.color = 0xFFFFFFFF.toInt()
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = minOf(r.height() * 0.36f, unit * 0.13f)
        canvas.drawText(title, r.centerX(), r.centerY() + paint.textSize * 0.1f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = minOf(r.height() * 0.17f, unit * 0.06f)
        // keep the subtitle inside narrow buttons
        while (paint.textSize > 6f && paint.measureText(subtitle) > r.width() * 0.94f) paint.textSize -= 1f
        canvas.drawText(subtitle, r.centerX(), r.bottom - r.height() * 0.14f, paint)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        layoutRects()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = hit(event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val p = pressed
                pressed = null
                invalidate()
                if (p != null && p === hit(event.x, event.y)) {
                    performClick()
                    onChosen(if (p === hostRect) WallController.Role.HOST else WallController.Role.FRAME)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = null
                invalidate()
            }
        }
        return true
    }

    private fun hit(x: Float, y: Float): RectF? = when {
        hostRect.contains(x, y) -> hostRect
        frameRect.contains(x, y) -> frameRect
        else -> null
    }
}
