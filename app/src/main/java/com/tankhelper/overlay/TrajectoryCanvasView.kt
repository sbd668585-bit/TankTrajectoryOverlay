package com.tankhelper.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.abs

/**
 * Full-screen transparent, touch-pass-through view that renders the wind-compensated
 * parabolic trajectory directly on top of the running game.
 */
class TrajectoryCanvasView(context: Context) : View(context) {

    var tankX: Float = 260f
    var tankY: Float = 680f
    var targetX: Float = 860f
    var targetY: Float = 680f
    var pxPerUnit: Float = 10f
    var windScreen: Double = 0.0
    var mainShot: BallisticSolver.Shot? = null
    var refShot: BallisticSolver.Shot? = null
    var recommendedPowerText: String = "--"
    var markersLocked: Boolean = false
    var showWindRoiBox: Boolean = false

    private val density = resources.displayMetrics.density

    private val roiBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8822C55E")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val mainLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF22D3EE") // Bright cyan stands out on dark & bright games
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        setShadowLayer(4f * density, 0f, 0f, Color.parseColor("#AA000000"))
    }

    private val refLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BBFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)
    }

    private val sightLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
    }

    private val tankAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC06B6D4")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val targetAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCEF4444")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val apexDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFACC15")
        style = Paint.Style.FILL
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BB0F172A")
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val path = Path()

    init {
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Subtle wind OCR scan region indicator (landscape only)
        if (showWindRoiBox && width > height) {
            canvas.drawRoundRect(
                width * WindDetector.ROI_LEFT,
                height * WindDetector.ROI_TOP,
                width * WindDetector.ROI_RIGHT,
                height * WindDetector.ROI_BOTTOM,
                6f * density,
                6f * density,
                roiBoxPaint
            )
        }

        // Subtle baseline connecting tank and target
        canvas.drawLine(tankX, tankY, targetX, targetY, sightLinePaint)

        // Draw no-wind reference trajectory (dashed)
        refShot?.let { shot ->
            if (shot.reachable) {
                drawShotPath(canvas, shot, refLinePaint)
            }
        }

        // Draw wind-compensated trajectory (solid)
        mainShot?.let { shot ->
            if (shot.reachable) {
                drawShotPath(canvas, shot, mainLinePaint)

                // Apex marker
                val ax = tankX + (shot.apexX * pxPerUnit).toFloat()
                val ay = tankY - (shot.apexY * pxPerUnit).toFloat()
                if (ay > -20f && ay < height + 20f) {
                    canvas.drawCircle(ax, ay, 4f * density, apexDotPaint)
                }

                // Landing point marker when forward predicting
                val lx = tankX + (shot.xHit * pxPerUnit).toFloat()
                val ly = tankY - (shot.yHit * pxPerUnit).toFloat()
                canvas.drawCircle(lx, ly, 5f * density, apexDotPaint)
            }
        }

        // When pins are locked (touch pass-through mode), draw subtle static rings
        if (markersLocked) {
            val r = 10f * density
            canvas.drawCircle(tankX, tankY, r, tankAnchorPaint)
            canvas.drawCircle(targetX, targetY, r, targetAnchorPaint)
            canvas.drawLine(targetX - r * 1.3f, targetY, targetX + r * 1.3f, targetY, targetAnchorPaint)
            canvas.drawLine(targetX, targetY - r * 1.3f, targetX, targetY + r * 1.3f, targetAnchorPaint)
        }

        // Floating readout pill near the target
        val pillText = buildString {
            append(recommendedPowerText)
            if (abs(windScreen) >= 0.05) {
                val arrow = if (windScreen > 0) "→" else "←"
                append(" | 风$arrow${String.format("%.1f", abs(windScreen))}")
            }
        }
        val textW = labelTextPaint.measureText(pillText)
        val padH = 8f * density
        val pillH = 22f * density
        val pillCx = targetX.coerceIn(textW / 2f + padH + 8f, width - textW / 2f - padH - 8f)
        val pillCy = (targetY - 38f * density).coerceAtLeast(pillH + 8f)
        canvas.drawRoundRect(
            pillCx - textW / 2f - padH,
            pillCy - pillH / 2f,
            pillCx + textW / 2f + padH,
            pillCy + pillH / 2f,
            pillH / 2f,
            pillH / 2f,
            labelBgPaint
        )
        canvas.drawText(pillText, pillCx, pillCy + 4.5f * density, labelTextPaint)
    }

    private fun drawShotPath(canvas: Canvas, shot: BallisticSolver.Shot, paint: Paint) {
        path.reset()
        val steps = 72
        for (i in 0..steps) {
            val t = (i.toDouble() / steps) * shot.tHit
            val wx = shot.sampleX(t)
            val wy = shot.sampleY(t)
            val sx = tankX + (wx * pxPerUnit).toFloat()
            val sy = tankY - (wy * pxPerUnit).toFloat()
            if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        canvas.drawPath(path, paint)
    }
}
