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
 * Full-screen transparent, touch-pass-through view that renders either:
 * - Pure-visual auto-extended parabola from the game's pink preview dots + green self lock
 * - Manual wind-compensated parabolic ruler (v2.0 fallback)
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

    // v3.0 vision overlay state
    var autoVisionEnabled: Boolean = false
    var autoSelfArrow: ScreenVisionAnalyzer.ArrowHit? = null
    var autoFittedArc: ScreenVisionAnalyzer.FittedArc? = null
    var autoWindLabel: String = ""
    var showManualPins: Boolean = true
    var showDebugWindBox: Boolean = false

    private val density = resources.displayMetrics.density

    private val mainLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        setShadowLayer(4f * density, 0f, 0f, Color.parseColor("#AA000000"))
    }

    private val autoArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFACC15") // High-contrast yellow on darkened aiming background
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        setShadowLayer(5f * density, 0f, 0f, Color.parseColor("#CC000000"))
    }

    private val autoDotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EE22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val autoSelfRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EE22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        setShadowLayer(4f * density, 0f, 0f, Color.parseColor("#AA000000"))
    }

    private val windBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9938BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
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
        color = Color.parseColor("#CC0F172A")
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

        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val offX = loc[0].toFloat()
        val offY = loc[1].toFloat()
        val fullW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(width.toFloat())
        val fullH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(height.toFloat())

        if (autoVisionEnabled) {
            if (showDebugWindBox) {
                canvas.drawRect(
                    fullW * 0.42f - offX,
                    fullH * 0.165f - offY,
                    fullW * 0.58f - offX,
                    fullH * 0.245f - offY,
                    windBoxPaint
                )
            }

            // Green self-turn arrow lock ring
            autoSelfArrow?.let { arrow ->
                val ax = arrow.normX * fullW - offX
                val ay = arrow.normY * fullH - offY
                val r = 16f * density
                canvas.drawCircle(ax, ay, r, autoSelfRingPaint)
            }

            // Fitted parabola extension from pink preview dots
            val arc = autoFittedArc
            if (arc != null) {
                val sx = fullW / arc.frameW.toFloat()
                val sy = fullH / arc.frameH.toFloat()

                // Highlight matched game dots
                for (pt in arc.inliers) {
                    canvas.drawCircle(pt.x * sx - offX, pt.y * sy - offY, 5.5f * density, autoDotRingPaint)
                }

                // Draw smooth extended parabola all the way down to screen bottom
                path.reset()
                var started = false
                val stepPx = 4f
                if (arc.endDir > 0) {
                    var x = arc.startX
                    while (x <= arc.frameW.toFloat()) {
                        val y = arc.evalY(x)
                        val px = x * sx - offX
                        val py = y * sy - offY
                        if (py in -40f..(height + 40f)) {
                            if (!started) {
                                path.moveTo(px, py)
                                started = true
                            } else {
                                path.lineTo(px, py)
                            }
                        }
                        if (started && y > arc.frameH.toFloat()) break
                        x += stepPx
                    }
                } else {
                    var x = arc.startX
                    while (x >= 0f) {
                        val y = arc.evalY(x)
                        val px = x * sx - offX
                        val py = y * sy - offY
                        if (py in -40f..(height + 40f)) {
                            if (!started) {
                                path.moveTo(px, py)
                                started = true
                            } else {
                                path.lineTo(px, py)
                            }
                        }
                        if (started && y > arc.frameH.toFloat()) break
                        x -= stepPx
                    }
                }
                if (started) {
                    canvas.drawPath(path, autoArcPaint)
                }

                // Apex dot
                val apexScreenX = arc.apexX * sx - offX
                val apexScreenY = arc.apexY * sy - offY
                if (apexScreenY in 0f..height.toFloat()) {
                    canvas.drawCircle(apexScreenX, apexScreenY, 4.5f * density, apexDotPaint)
                }

                // Floating status pill above apex
                val pillText = buildString {
                    append("续线 ${arc.inliers.size}点")
                    if (autoWindLabel.isNotEmpty()) {
                        append(" | ")
                        append(autoWindLabel)
                    }
                }
                drawPill(canvas, pillText, apexScreenX, (apexScreenY - 22f * density).coerceAtLeast(36f * density))
            }
        }

        // Manual dual-pin trajectory ruler
        if (showManualPins) {
            canvas.drawLine(tankX, tankY, targetX, targetY, sightLinePaint)

            refShot?.let { shot ->
                if (shot.reachable) drawShotPath(canvas, shot, refLinePaint)
            }

            mainShot?.let { shot ->
                if (shot.reachable) {
                    drawShotPath(canvas, shot, mainLinePaint)

                    val ax = tankX + (shot.apexX * pxPerUnit).toFloat()
                    val ay = tankY - (shot.apexY * pxPerUnit).toFloat()
                    if (ay > -20f && ay < height + 20f) {
                        canvas.drawCircle(ax, ay, 4f * density, apexDotPaint)
                    }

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
    }

    private fun drawPill(canvas: Canvas, text: String, cx: Float, cy: Float) {
        val textW = labelTextPaint.measureText(text)
        val padH = 8f * density
        val pillH = 22f * density
        val pillCx = cx.coerceIn(textW / 2f + padH + 8f, (width - textW / 2f - padH - 8f).coerceAtLeast(textW / 2f + padH + 8f))
        val pillCy = cy.coerceAtLeast(pillH + 8f)
        canvas.drawRoundRect(
            pillCx - textW / 2f - padH,
            pillCy - pillH / 2f,
            pillCx + textW / 2f + padH,
            pillCy + pillH / 2f,
            pillH / 2f,
            pillH / 2f,
            labelBgPaint
        )
        canvas.drawText(text, pillCx, pillCy + 4.5f * density, labelTextPaint)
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
