package com.tankhelper.overlay

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin ballistic physics solver with constant horizontal wind acceleration.
 *
 * Units are normalized so that at angle = 45°, power = 100, wind = 0, ΔH = 0,
 * the horizontal range equals [maxRange] game units.
 *
 * [wind] is relative to the shooter's screen-right axis (+ = wind blowing right, - = left),
 * matching the arrow shown in the game HUD.
 */
object BallisticSolver {

    data class Config(
        val maxRange: Double = 100.0,
        val windFactor: Double = 0.035,
        val g: Double = 1.0
    )

    data class Shot(
        val reachable: Boolean,
        val angleDeg: Double,
        val power: Double,
        val dir: Double, // +1.0 shooting right, -1.0 shooting left
        val vx0: Double,
        val vy0: Double,
        val aw: Double,
        val g: Double,
        val tApex: Double,
        val apexX: Double, // relative signed x
        val apexY: Double, // relative y (upward positive)
        val tHit: Double,
        val xHit: Double,  // relative signed x
        val yHit: Double   // relative y (upward positive)
    ) {
        fun sampleX(t: Double): Double = vx0 * t + 0.5 * aw * t * t
        fun sampleY(t: Double): Double = vy0 * t - 0.5 * g * t * t
    }

    data class SolveResult(
        val ok: Boolean,
        val power: Double,
        val overLimit: Boolean,
        val shot: Shot?
    )

    fun simulate(
        config: Config,
        angleDeg: Double,
        power: Double,
        windScreen: Double,
        targetElev: Double,
        dir: Double
    ): Shot {
        val theta = Math.toRadians(angleDeg.coerceIn(1.0, 89.0))
        val v0 = sqrt(config.maxRange * config.g) * (power / 100.0)
        val vx0 = v0 * cos(theta) * dir
        val vy0 = v0 * sin(theta)
        val g = config.g
        // windScreen > 0 pushes right (+x), windScreen < 0 pushes left (-x)
        val aw = windScreen * config.windFactor * g

        val tApex = vy0 / g
        val apexY = (vy0 * vy0) / (2.0 * g)
        val apexX = vx0 * tApex + 0.5 * aw * tApex * tApex

        val disc = vy0 * vy0 - 2.0 * g * targetElev
        if (disc < 0.0) {
            return Shot(
                reachable = false,
                angleDeg = angleDeg,
                power = power,
                dir = dir,
                vx0 = vx0,
                vy0 = vy0,
                aw = aw,
                g = g,
                tApex = tApex,
                apexX = apexX,
                apexY = apexY,
                tHit = 0.0,
                xHit = 0.0,
                yHit = 0.0
            )
        }

        val tHit = (vy0 + sqrt(disc)) / g
        val xHit = vx0 * tHit + 0.5 * aw * tHit * tHit

        return Shot(
            reachable = true,
            angleDeg = angleDeg,
            power = power,
            dir = dir,
            vx0 = vx0,
            vy0 = vy0,
            aw = aw,
            g = g,
            tApex = tApex,
            apexX = apexX,
            apexY = apexY,
            tHit = tHit,
            xHit = xHit,
            yHit = targetElev
        )
    }

    /**
     * Solves required power so the projectile launched from (0, 0) passes through
     * (targetSignedX, targetElev) under [windScreen].
     */
    fun solvePower(
        config: Config,
        angleDeg: Double,
        targetSignedX: Double,
        targetElev: Double,
        windScreen: Double
    ): SolveResult {
        val dir = if (targetSignedX >= 0.0) 1.0 else -1.0
        val targetAlong = targetSignedX * dir // positive distance toward target
        val maxP = 160.0
        val steps = 160

        var prevP: Double? = null
        var prevDiff: Double? = null

        for (i in 1..steps) {
            val p = (i.toDouble() / steps) * maxP
            val shot = simulate(config, angleDeg, p, windScreen, targetElev, dir)
            if (!shot.reachable) continue
            val alongHit = shot.xHit * dir
            val diff = alongHit - targetAlong

            if (prevDiff != null && prevDiff <= 0.0 && diff >= 0.0 && prevP != null) {
                var lo: Double = prevP
                var hi: Double = p
                repeat(30) {
                    val mid = (lo + hi) * 0.5
                    val midShot = simulate(config, angleDeg, mid, windScreen, targetElev, dir)
                    if (midShot.reachable && midShot.xHit * dir - targetAlong >= 0.0) {
                        hi = mid
                    } else {
                        lo = mid
                    }
                }
                val bestP = (lo + hi) * 0.5
                val bestShot = simulate(config, angleDeg, bestP, windScreen, targetElev, dir)
                return SolveResult(
                    ok = true,
                    power = bestP,
                    overLimit = bestP > 100.0,
                    shot = bestShot
                )
            }
            prevP = p
            prevDiff = diff
        }

        return SolveResult(ok = false, power = 0.0, overLimit = true, shot = null)
    }
}
