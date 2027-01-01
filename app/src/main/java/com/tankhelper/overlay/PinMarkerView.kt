package com.tankhelper.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * Draggable crosshair marker placed over the player's tank or enemy target.
 */
class PinMarkerView(
    context: Context,
    private val label: String,
    private val ringColor: Int,
    private val onMoveBy: (dx: Float, dy: Float) -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ringColor
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor))
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ringColor
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(3f * density, 0f, 0f, Color.BLACK)
    }

    private var lastRawX = 0f
    private var lastRawY = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = 18f * density

        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, ringPaint)
        canvas.drawLine(cx - r * 1.25f, cy, cx + r * 1.25f, cy, ringPaint)
        canvas.drawLine(cx, cy - r * 1.25f, cx, cy + r * 1.25f, ringPaint)
        canvas.drawCircle(cx, cy, 3f * density, dotPaint)
        canvas.drawText(label, cx, cy + r + 13f * density, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                onMoveBy(dx, dy)
                return true
            }
            MotionEvent.ACTION_UP -> {
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
