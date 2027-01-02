package com.tankhelper.overlay

import kotlin.math.abs

/**
 * Extends the game's truncated pink preview into a full trajectory.
 *
 * The visible preview is modelled as a parabola y = a x^2 + b x + c (screen px, y down).
 * We assume a constant horizontal speed of one "tick" per median dot spacing, which gives
 * an equivalent gravity g = 2 a dx^2. With windK == 0 the result is exactly the fitted
 * parabola (the game preview already includes wind, as verified on recorded shots);
 * windK > 0 adds an extra horizontal wind acceleration aw = windK * wind * g for players
 * who find their shots still drift.
 */
object AutoTrajectory {

    class Path(
        val xs: FloatArray,
        val ys: FloatArray,
        val count: Int,
        val apexX: Float,
        val apexY: Float,
        val hasApex: Boolean,
        val endX: Float,
        val endY: Float
    )

    fun build(ch: FrameAnalyzer.Chain, w: Int, h: Int, wind: Double, windK: Double): Path {
        val dir = if (ch.far.x >= ch.near.x) 1.0 else -1.0
        val x0 = ch.near.x.toDouble()
        val y0 = ch.y(x0)
        val vx = dir * ch.dxStep
        val slope = 2 * ch.a * x0 + ch.b
        val vy = slope * vx
        val g = 2 * ch.a * ch.dxStep * ch.dxStep
        // Smooth sub-linear compression so strong wind (5-6+) bends realistically instead of plunging vertically
        val absW = abs(wind)
        val effWind = (if (wind >= 0.0) 1.0 else -1.0) * (absW / (1.0 + 0.06 * absW))
        val aw = windK * effWind * g

        val maxPts = 1600
        val xs = FloatArray(maxPts)
        val ys = FloatArray(maxPts)
        var cnt = 0
        var t = 0.0
        val dt = 0.25
        var apexX = 0f; var apexY = 0f; var hasApex = false
        if (g > 0) {
            val tAp = -vy / g
            if (tAp > 0) {
                hasApex = true
                apexX = (x0 + vx * tAp + 0.5 * aw * tAp * tAp).toFloat()
                apexY = (y0 + vy * tAp + 0.5 * g * tAp * tAp).toFloat()
            }
        }
        while (cnt < maxPts) {
            val x = x0 + vx * t + 0.5 * aw * t * t
            val y = y0 + vy * t + 0.5 * g * t * t
            xs[cnt] = x.toFloat(); ys[cnt] = y.toFloat(); cnt++
            if (y > h * 1.02 || x < -0.05 * w || x > 1.05 * w) break
            if (abs(vx) < 1e-6 && t > 4000) break
            t += dt
        }
        return Path(xs, ys, cnt, apexX, apexY, hasApex, xs[cnt - 1], ys[cnt - 1])
    }
}
