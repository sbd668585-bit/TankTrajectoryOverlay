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
 * Full-screen transparent, touch-pass-through view.
 *
 * NOTE: every colour here deliberately avoids the hue bands the screen analyzer looks for
 * (pink 305-350°, green 65-150°, cyan 150-205°), because MediaProjection also captures
 * our own overlay.
 */
class TrajectoryCanvasView(context: Context) : View(context) {

    // ---- manual ruler ----
    var showManual: Boolean = true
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

    // ---- auto (screen-analysis) layer, already in view coordinates ----
    var autoXs: FloatArray? = null
    var autoYs: FloatArray? = null
    var autoCount: Int = 0
    var autoApex: FloatArray? = null     // [x, y]
    var autoEnd: FloatArray? = null      // [x, y]
    // Wind-compensated auxiliary curve drawn alongside the main extended preview
    var windXs: FloatArray? = null
    var windYs: FloatArray? = null
    var windCount: Int = 0
    var windEnd: FloatArray? = null      // [x, y]
    var windEndLabel: String? = null
    var lockedEnemy: FloatArray? = null  // [x, y] magnetic visual lock highlight when wind line crosses an enemy
    var autoDots: FloatArray? = null     // x0,y0,x1,y1...
    var selfMarker: FloatArray? = null   // [x, y]
    var autoLabel: String? = null

    private val density = resources.displayMetrics.density

    private val mainLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD23F") // warm yellow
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

    private val autoOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA111111")
        style = Paint.Style.STROKE
        strokeWidth = 3.8f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val autoLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFA726") // crisp balanced orange line
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Wind-compensated auxiliary trajectory: crisp balanced dashed royal blue
    private val windAuxOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.STROKE
        strokeWidth = 3.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 7f * density), 0f)
    }

    private val windAuxLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF60A5FA") // bright sky-royal blue (H ~212°, safe outside cyan 150-205°)
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 7f * density), 0f)
    }

    private val windEndPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF60A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val lockOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD23F") // glowing amber-gold lock crosshair
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
    }

    private val lockInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF5252") // crisp inner target ring
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val lockFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38FFD23F")
        style = Paint.Style.FILL
    }

    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }

    private val sightLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
    }

    private val tankAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val targetAnchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCEF4444")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val selfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
    }

    private val apexDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFACC15")
        style = Paint.Style.FILL
    }

    private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFEF4444")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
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
        drawAuto(canvas)
        if (showManual) drawManual(canvas)
    }

    private fun drawAuto(canvas: Canvas) {
        selfMarker?.let { p ->
            val r = 14f * density
            canvas.drawCircle(p[0], p[1], r, selfPaint)
            drawPill(canvas, "我方", p[0], p[1] - r - 12f * density)
        }

        val xs = autoXs
        val ys = autoYs
        if (xs != null && ys != null && autoCount >= 2) {
            path.reset()
            path.moveTo(xs[0], ys[0])
            for (i in 1 until autoCount) path.lineTo(xs[i], ys[i])
            canvas.drawPath(path, autoOutlinePaint)
            canvas.drawPath(path, autoLinePaint)

            autoDots?.let { d ->
                var i = 0
                while (i + 1 < d.size) {
                    canvas.drawCircle(d[i], d[i + 1], 3.3f * density, dotRingPaint)
                    i += 2
                }
            }
            autoApex?.let { canvas.drawCircle(it[0], it[1], 3.8f * density, apexDotPaint) }
            autoEnd?.let { e ->
                val ex = e[0].coerceIn(8f * density, width - 8f * density)
                val ey = e[1].coerceIn(8f * density, height - 8f * density)
                canvas.drawCircle(ex, ey, 7.5f * density, endPaint)
            }
        }

        // Draw wind-compensated auxiliary curve alongside the main line when wind is active
        val wxs = windXs
        val wys = windYs
        if (wxs != null && wys != null && windCount >= 2) {
            path.reset()
            path.moveTo(wxs[0], wys[0])
            for (i in 1 until windCount) path.lineTo(wxs[i], wys[i])
            canvas.drawPath(path, windAuxOutlinePaint)
            canvas.drawPath(path, windAuxLinePaint)

            windEnd?.let { e ->
                val ex = e[0].coerceIn(8f * density, width - 8f * density)
                val ey = e[1].coerceIn(8f * density, height - 8f * density)
                canvas.drawCircle(ex, ey, 7.5f * density, windEndPaint)
                windEndLabel?.let { lbl ->
                    drawPill(canvas, lbl, ex, ey - 18f * density)
                }
            }
        }

        // Visual magnetic target-lock highlight when the wind line passes through an enemy tank
        lockedEnemy?.let { en ->
            val r = 24f * density
            canvas.drawCircle(en[0], en[1], r, lockFillPaint)
            canvas.drawCircle(en[0], en[1], r, lockOuterPaint)
            canvas.drawCircle(en[0], en[1], r * 0.55f, lockInnerPaint)
            canvas.drawLine(en[0] - r * 1.4f, en[1], en[0] + r * 1.4f, en[1], lockOuterPaint)
            canvas.drawLine(en[0], en[1] - r * 1.4f, en[0], en[1] + r * 1.4f, lockOuterPaint)
            drawPill(canvas, "🎯 锁定!", en[0], en[1] - r - 14f * density)
        }
        autoLabel?.let { drawPill(canvas, it, width / 2f, height - 20f * density) }
    }

    private fun drawManual(canvas: Canvas) {
        canvas.drawLine(tankX, tankY, targetX, targetY, sightLinePaint)

        refShot?.let { shot -> if (shot.reachable) drawShotPath(canvas, shot, refLinePaint) }

        mainShot?.let { shot ->
            if (shot.reachable) {
                drawShotPath(canvas, shot, mainLinePaint)
                val ax = tankX + (shot.apexX * pxPerUnit).toFloat()
                val ay = tankY - (shot.apexY * pxPerUnit).toFloat()
                if (ay > -20f && ay < height + 20f) canvas.drawCircle(ax, ay, 4f * density, apexDotPaint)
                val lx = tankX + (shot.xHit * pxPerUnit).toFloat()
                val ly = tankY - (shot.yHit * pxPerUnit).toFloat()
                canvas.drawCircle(lx, ly, 5f * density, apexDotPaint)
            }
        }

        if (markersLocked) {
            val r = 10f * density
            canvas.drawCircle(tankX, tankY, r, tankAnchorPaint)
            canvas.drawCircle(targetX, targetY, r, targetAnchorPaint)
            canvas.drawLine(targetX - r * 1.3f, targetY, targetX + r * 1.3f, targetY, targetAnchorPaint)
            canvas.drawLine(targetX, targetY - r * 1.3f, targetX, targetY + r * 1.3f, targetAnchorPaint)
        }

        val pillText = buildString {
            append(recommendedPowerText)
            if (abs(windScreen) >= 0.05) {
                val arrow = if (windScreen > 0) "→" else "←"
                append(" | 风$arrow${String.format("%.1f", abs(windScreen))}")
            }
        }
        drawPill(canvas, pillText, targetX, targetY - 38f * density)
    }

    private fun drawPill(canvas: Canvas, text: String, cx: Float, cy: Float) {
        val textW = labelTextPaint.measureText(text)
        val padH = 8f * density
        val pillH = 22f * density
        val pillCx = cx.coerceIn(textW / 2f + padH + 8f, (width - textW / 2f - padH - 8f).coerceAtLeast(textW / 2f + padH + 8f))
        val pillCy = cy.coerceIn(pillH + 8f, (height - pillH / 2f - 4f).coerceAtLeast(pillH + 8f))
        canvas.drawRoundRect(
            pillCx - textW / 2f - padH, pillCy - pillH / 2f,
            pillCx + textW / 2f + padH, pillCy + pillH / 2f,
            pillH / 2f, pillH / 2f, labelBgPaint
        )
        canvas.drawText(text, pillCx, pillCy + 4.5f * density, labelTextPaint)
    }

    private fun drawShotPath(canvas: Canvas, shot: BallisticSolver.Shot, paint: Paint) {
        path.reset()
        val steps = 72
        for (i in 0..steps) {
            val t = (i.toDouble() / steps) * shot.tHit
            val sx = tankX + (shot.sampleX(t) * pxPerUnit).toFloat()
            val sy = tankY - (shot.sampleY(t) * pxPerUnit).toFloat()
            if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        canvas.drawPath(path, paint)
    }
}
