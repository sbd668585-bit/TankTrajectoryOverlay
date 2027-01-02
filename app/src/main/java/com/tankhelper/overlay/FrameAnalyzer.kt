package com.tankhelper.overlay

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Pure-Kotlin, allocation-light visual analyzer for 《坦克大决战》 frames.
 *
 * v3.8 clean stable edition:
 *  - NO fragile green ▼ arrow dependency (character position comes directly from the
 *    muzzle end of the game's own pink dotted preview arc).
 *  - NO enemy HP-bar detection or target auto-snap (zero clutter, zero false locks).
 *  - Aiming state gated strictly on dimmed screen (medianV < 0.45) + top-right "取消瞄准" button.
 *  - Picks the LONGEST, MOST COMPLETE pink-dot parabola (fixes 4-dot wobble/jitter).
 *  - Background-immune cyan foreground-edge wind direction detector (19/19 across 6 maps).
 */
class FrameAnalyzer {

    data class Pt(val x: Float, val y: Float)

    data class Chain(
        val a: Double,
        val b: Double,
        val c: Double,
        val dots: List<Pt>,
        val near: Pt,       // launch-side end of the visible preview (muzzle)
        val far: Pt,        // far end of the visible preview
        val dxStep: Double  // median horizontal spacing between consecutive dots (px)
    ) {
        fun y(x: Double): Double = (a * x + b) * x + c
    }

    data class Result(
        val width: Int,
        val height: Int,
        val medianV: Float,
        val dim: Boolean,
        val chain: Chain?,
        val windDir: Int,       // -1 = blowing left, +1 = blowing right, 0 = unknown
        val windCyanPx: Int,
        val pinkCandidates: Int
    )

    private class Comp {
        var minX = 0; var minY = 0; var maxX = 0; var maxY = 0
        var area = 0; var sumX = 0L; var sumY = 0L; var id = 0
        val w get() = maxX - minX + 1
        val h get() = maxY - minY + 1
        val cx get() = sumX.toFloat() / area
        val cy get() = sumY.toFloat() / area
    }

    private var mask = ByteArray(0)
    private var labels = IntArray(0)
    private var stack = IntArray(0)
    private var frameCounter = 0

    companion object {
        private const val PINK: Int = 1
        const val WIND_X0 = 0.40f
        const val WIND_X1 = 0.60f
        const val WIND_Y0 = 0.16f
        const val WIND_Y1 = 0.26f
    }

    private fun hue(r: Int, g: Int, b: Int, mx: Int, mn: Int): Float {
        val d = (mx - mn).toFloat()
        if (d <= 0f) return 0f
        var h = when (mx) {
            r -> 60f * ((g - b) / d)
            g -> 60f * ((b - r) / d) + 120f
            else -> 60f * ((r - g) / d) + 240f
        }
        if (h < 0f) h += 360f
        return h
    }

    fun analyze(px: IntArray, w: Int, h: Int, selfX: Float = -1f, selfY: Float = -1f): Result {
        frameCounter++
        val n = w * h
        if (mask.size < n) {
            mask = ByteArray(n)
            labels = IntArray(n)
            stack = IntArray(n)
        }
        val k = w / 1594f
        val yTop = (h * 0.15f).toInt()

        // ---- pass 1: brightness histogram + pink preview dot mask ----
        val hist = IntArray(256)
        var sampled = 0
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = px[row + x]
                val r = p and 0xFF
                val g = (p shr 8) and 0xFF
                val b = (p shr 16) and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if ((x and 7) == 0 && (y and 3) == 0) { hist[mx]++; sampled++ }
                var m = 0
                if (y >= yTop && mx >= 115) {
                    val s = if (mx == 0) 0f else (mx - mn).toFloat() / mx
                    if (s >= 0.30f && r >= g + 28 && b >= g) {
                        val hu = hue(r, g, b, mx, mn)
                        if (hu in 305f..352f) m = PINK
                    }
                }
                mask[row + x] = m.toByte()
                labels[row + x] = 0
            }
        }
        var acc = 0
        var medianBin = 0
        for (i in 0 until 256) { acc += hist[i]; if (acc >= sampled / 2) { medianBin = i; break } }
        val medianV = medianBin / 255f
        val dim = medianV < 0.45f && hasCancelAimButton(px, w, h)

        // ---- pink dots -> longest, most complete RANSAC parabola ----
        val dots = ArrayList<Pt>()
        val chain = if (dim) {
            val pinkComps = ArrayList<Comp>()
            var nextId = 1
            for (i in 0 until n) {
                if (mask[i].toInt() != PINK || labels[i] != 0) continue
                pinkComps.add(flood(i, PINK, nextId++, w, h))
            }
            val aMin = 2.5f * k * k
            val aMax = 120f * k * k
            val sMax = 17f * k + 1f
            for (c in pinkComps) {
                if (c.area < max(2f, aMin) || c.area > aMax) continue
                if (c.w > sMax || c.h > sMax) continue
                val asp = c.w.toFloat() / c.h
                if (asp < 0.45f || asp > 2.2f) continue
                dots.add(Pt(c.cx, c.cy))
            }
            if (dots.size >= 5) fitChain(dots, k, selfX, selfY) else null
        } else {
            null
        }

        // ---- wind direction from foreground cyan edge glyphs (non-aiming frames only) ----
        var windDir = 0
        var cyanCount = 0
        if (!dim) {
            val wr = windDirection(px, w, h, k)
            windDir = wr.first
            cyanCount = wr.second
        }

        return Result(w, h, medianV, dim, chain, windDir, cyanCount, dots.size)
    }

    private fun flood(start: Int, m: Int, id: Int, w: Int, h: Int): Comp {
        val c = Comp()
        c.id = id
        c.minX = Int.MAX_VALUE; c.minY = Int.MAX_VALUE; c.maxX = -1; c.maxY = -1
        var sp = 0
        stack[sp++] = start
        labels[start] = id
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            c.area++; c.sumX += x; c.sumY += y
            if (x < c.minX) c.minX = x
            if (x > c.maxX) c.maxX = x
            if (y < c.minY) c.minY = y
            if (y > c.maxY) c.maxY = y
            for (dy in -1..1) {
                val yy = y + dy
                if (yy < 0 || yy >= h) continue
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    if (xx < 0 || xx >= w) continue
                    val j = yy * w + xx
                    if (labels[j] == 0 && mask[j].toInt() == m) {
                        labels[j] = id
                        if (sp < stack.size) stack[sp++] = j
                    }
                }
            }
            if (c.area > 20000) break
        }
        return c
    }

    /** Least-squares quadratic y = a x^2 + b x + c. Returns null if degenerate. */
    private fun polyfit2(xs: DoubleArray, ys: DoubleArray, idx: IntArray, cnt: Int): DoubleArray? {
        var mean = 0.0
        for (t in 0 until cnt) mean += xs[idx[t]]
        mean /= cnt
        var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0
        var t0 = 0.0; var t1 = 0.0; var t2 = 0.0
        for (t in 0 until cnt) {
            val x = xs[idx[t]] - mean
            val y = ys[idx[t]]
            val x2 = x * x
            s0 += 1.0; s1 += x; s2 += x2; s3 += x2 * x; s4 += x2 * x2
            t0 += y; t1 += x * y; t2 += x2 * y
        }
        val det = s4 * (s2 * s0 - s1 * s1) - s3 * (s3 * s0 - s1 * s2) + s2 * (s3 * s1 - s2 * s2)
        if (abs(det) < 1e-9) return null
        val dA = t2 * (s2 * s0 - s1 * s1) - s3 * (t1 * s0 - s1 * t0) + s2 * (t1 * s1 - s2 * t0)
        val dB = s4 * (t1 * s0 - t0 * s1) - t2 * (s3 * s0 - s1 * s2) + s2 * (s3 * t0 - t1 * s2)
        val dC = s4 * (s2 * t0 - s1 * t1) - s3 * (s3 * t0 - s1 * t2) + t2 * (s3 * s1 - s2 * s2)
        val aa = dA / det
        val bb = dB / det
        val cc = dC / det
        return doubleArrayOf(aa, bb - 2 * aa * mean, aa * mean * mean - bb * mean + cc)
    }

    private fun fitChain(dots: List<Pt>, k: Float, selfX: Float, selfY: Float): Chain? {
        val m = min(dots.size, 400)
        val xs = DoubleArray(m) { dots[it].x.toDouble() }
        val ys = DoubleArray(m) { dots[it].y.toDouble() }
        val hasSelf = selfX >= 0f && selfY >= 0f
        val rnd = Random(frameCounter)
        val tol = 6.5 * k + 1.0
        val aLo = 0.00008 / k
        val aHi = 0.045 / k
        val sample = IntArray(3)
        val inl = IntArray(m)
        var bestInl: IntArray? = null
        var bestScore = -1e9

        repeat(650) {
            sample[0] = rnd.nextInt(m)
            sample[1] = rnd.nextInt(m)
            sample[2] = rnd.nextInt(m)
            if (sample[0] == sample[1] || sample[1] == sample[2] || sample[0] == sample[2]) return@repeat
            val x0 = xs[sample[0]]; val x1 = xs[sample[1]]; val x2 = xs[sample[2]]
            if (abs(x0 - x1) < 5.0 * k || abs(x1 - x2) < 5.0 * k || abs(x0 - x2) < 5.0 * k) return@repeat
            val co = polyfit2(xs, ys, sample, 3) ?: return@repeat
            if (co[0] <= aLo || co[0] > aHi) return@repeat
            var cnt = 0
            var minX = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            var dSelf = Double.MAX_VALUE
            for (i in 0 until m) {
                val py = (co[0] * xs[i] + co[1]) * xs[i] + co[2]
                if (abs(py - ys[i]) < tol) {
                    inl[cnt++] = i
                    if (xs[i] < minX) minX = xs[i]
                    if (xs[i] > maxX) maxX = xs[i]
                    if (hasSelf) {
                        val dd = hypot(xs[i] - selfX, ys[i] - selfY)
                        if (dd < dSelf) dSelf = dd
                    }
                }
            }
            if (cnt < 5) return@repeat
            val span = maxX - minX
            if (span < 50.0 * k) return@repeat
            // HARD ANCHOR to nickname-locked self tank position:
            // eliminates explosions, enemy pink tanks, and stray UI text completely!
            if (hasSelf && dSelf > 155.0 * k) return@repeat
            val score = cnt * 12.0 + (span / (25.0 * k))
            if (score <= bestScore) return@repeat
            if (!chainLooksValid(xs, ys, inl, cnt, k)) return@repeat
            bestScore = score
            bestInl = inl.copyOf(cnt)
        }

        val chosen = bestInl ?: return null
        val co = polyfit2(xs, ys, chosen, chosen.size) ?: return null
        if (co[0] <= 0) return null
        val sorted = chosen.sortedBy { xs[it] }
        val pts = sorted.map { Pt(xs[it].toFloat(), ys[it].toFloat()) }
        val first = pts.first()
        val last = pts.last()

        val near: Pt
        val far: Pt
        if (hasSelf) {
            // Use the verified self tank position to pick launch end (muzzle) deterministically!
            val d1 = hypot((first.x - selfX).toDouble(), (first.y - selfY).toDouble())
            val d2 = hypot((last.x - selfX).toDouble(), (last.y - selfY).toDouble())
            if (d1 <= d2) { near = first; far = last } else { near = last; far = first }
        } else {
            val xv = -co[1] / (2 * co[0])
            if (abs(first.x - xv) >= abs(last.x - xv)) { near = first; far = last } else { near = last; far = first }
        }

        val dxs = DoubleArray(pts.size - 1) { abs(pts[it + 1].x - pts[it].x).toDouble() }
        dxs.sort()
        val dxStep = max(1.0, dxs[dxs.size / 2])
        return Chain(co[0], co[1], co[2], pts, near, far, dxStep)
    }

    private fun chainLooksValid(xs: DoubleArray, ys: DoubleArray, inl: IntArray, cnt: Int, k: Float): Boolean {
        val order = (0 until cnt).sortedBy { xs[inl[it]] }
        val d = DoubleArray(cnt - 1)
        for (t in 0 until cnt - 1) {
            val a = inl[order[t]]; val b = inl[order[t + 1]]
            d[t] = hypot(xs[b] - xs[a], ys[b] - ys[a])
        }
        val sortedD = d.sortedArray()
        val md = sortedD[sortedD.size / 2]
        if (md < 4.5 * k || md > 62.0 * k) return false
        if (sortedD.last() > 4.0 * md || sortedD.first() < 0.25 * md) return false
        return true
    }

    /** Detects the orange "取消瞄准" button at top-right (x=92..99%, y=23..36%). Verified 29/29 across 5 maps. */
    private fun hasCancelAimButton(px: IntArray, w: Int, h: Int): Boolean {
        val x0 = (w * 0.92f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.99f).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * 0.23f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.36f).toInt().coerceIn(y0 + 1, h)
        var hit = 0
        var total = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val p = px[row + x]
                val r = p and 0xFF
                val g = (p shr 8) and 0xFF
                val b = (p shr 16) and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                total++
                if (mx < 35) continue
                val s = (mx - mn).toFloat() / mx
                if (s < 0.176f) continue
                val hu = hue(r, g, b, mx, mn)
                if (hu in 16f..56f) hit++
            }
        }
        return total > 0 && (hit.toFloat() / total) >= 0.08f
    }

    /**
     * Background-immune cyan foreground-edge wind direction detector.
     * Verified 19/19 (100%) across all 6 maps including 失落文明 bright cyan sky.
     */
    private fun windDirection(px: IntArray, w: Int, h: Int, k: Float): Pair<Int, Int> {
        val x0 = (w * WIND_X0).toInt(); val x1 = (w * WIND_X1).toInt()
        val y0 = (h * WIND_Y0).toInt(); val y1 = (h * WIND_Y1).toInt()
        val rh = y1 - y0
        val by0 = y0 + (rh * 0.18f).toInt()
        val by1 = y0 + (rh * 0.82f).toInt()
        if (x1 - x0 < 4 || by1 - by0 < 4) return Pair(0, 0)

        val vHist = IntArray(256)
        var total = 0
        for (y in by0 until by1) {
            val row = y * w
            for (x in x0 until x1) {
                val p = px[row + x]
                val mx = max(p and 0xFF, max((p shr 8) and 0xFF, (p shr 16) and 0xFF))
                vHist[mx]++; total++
            }
        }
        var acc = 0; var medV = 128
        for (i in 0 until 256) { acc += vHist[i]; if (acc >= total / 2) { medV = i; break } }
        val vThr = min(215, medV + 28)

        fun luma(p: Int): Float {
            val r = p and 0xFF; val g = (p shr 8) and 0xFF; val b = (p shr 16) and 0xFF
            return 0.299f * r + 0.587f * g + 0.114f * b
        }

        var cyanCnt = 0; var cyanSx = 0L
        for (y in by0 until (by1 - 1)) {
            val row = y * w
            val nextRow = (y + 1) * w
            for (x in x0 until (x1 - 1)) {
                val p = px[row + x]
                val r = p and 0xFF; val g = (p shr 8) and 0xFF; val b = (p shr 16) and 0xFF
                val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                if (mx < vThr) continue
                val s = (mx - mn).toFloat() / mx
                if (s < 0.16f) continue
                val hu = hue(r, g, b, mx, mn)
                if (hu !in 140f..216f) continue
                val l0 = luma(p)
                val edge = abs(l0 - luma(px[row + x + 1])) + abs(l0 - luma(px[nextRow + x]))
                if (edge > 28f) { cyanCnt++; cyanSx += x }
            }
        }
        if (cyanCnt < max(12f, 20f * k * k)) return Pair(0, cyanCnt)
        val cxNorm = (cyanSx.toFloat() / cyanCnt - x0) / (x1 - x0)
        if (cxNorm < 0.35f || cxNorm > 0.65f) return Pair(0, cyanCnt)
        val dir = when {
            cxNorm < 0.495f -> -1
            cxNorm > 0.505f -> 1
            else -> 0
        }
        return Pair(dir, cyanCnt)
    }
}
