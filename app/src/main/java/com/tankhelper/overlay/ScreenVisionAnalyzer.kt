package com.tankhelper.overlay

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Pure-visual screen analyzer calibrated on real 《坦克大决战》 recordings
 * (mobile 1594x720 & PC 928x536).
 *
 * Detects three visual elements directly from screenshots (zero memory access):
 * 1. Fluorescent green downward self-turn arrow (▼) to lock own tank position.
 * 2. Top-center wind HUD (TIME-below ROI x=[43%..57%], y=[18%..23.5%]) using
 *    cyan chevron centroid vs white digit centroid for direction (handles "0 »").
 * 3. High-saturation magenta-pink preview dots with RANSAC parabola fitting to
 *    extend the truncated in-game aiming arc to the bottom of the screen.
 */
object ScreenVisionAnalyzer {

    data class PointF2(val x: Float, val y: Float)

    data class ArrowHit(
        val normX: Float,
        val normY: Float,
        val tankNormX: Float,
        val tankNormY: Float,
        val area: Int
    )

    data class WindHudSample(
        val found: Boolean,
        val arrowDir: Int, // -1 left («), +1 right (»), 0 unknown
        val arrowCentroidX: Float,
        val digitCentroidX: Float,
        val cropRect: Rect,
        val cropBitmap: Bitmap?
    )

    data class FittedArc(
        val a: Double, // screen-space y = a*x^2 + b*x + c (in normalized [0..1] coords scaled by width)
        val b: Double,
        val c: Double,
        val inliers: List<PointF2>,
        val startX: Float,
        val endDir: Int, // +1 shooting right, -1 shooting left
        val apexX: Float,
        val apexY: Float,
        val frameW: Int,
        val frameH: Int
    ) {
        fun evalY(pxX: Float): Float = (a * pxX * pxX + b * pxX + c).toFloat()
    }

    data class AnalysisResult(
        val selfArrow: ArrowHit?,
        val fittedArc: FittedArc?,
        val windSample: WindHudSample?,
        val frameW: Int,
        val frameH: Int
    )

    fun analyze(
        bitmap: Bitmap,
        runWindCrop: Boolean
    ): AnalysisResult {
        val srcW = bitmap.width
        val srcH = bitmap.height
        // Downscale wide frames to keep per-frame CPU fast (~4-8 ms)
        val maxW = 960
        val scale = if (srcW > maxW) maxW.toFloat() / srcW.toFloat() else 1f
        val w = max(1, (srcW * scale).roundToInt())
        val h = max(1, (srcH * scale).roundToInt())
        val work = if (scale < 0.999f) {
            Bitmap.createScaledBitmap(bitmap, w, h, true)
        } else {
            bitmap
        }

        val pixels = IntArray(w * h)
        work.getPixels(pixels, 0, w, 0, 0, w, h)

        val selfArrow = findGreenSelfArrow(pixels, w, h)
        val fittedArc = findAndFitPinkDots(pixels, w, h, selfArrow)
        val windSample = if (runWindCrop) extractWindHud(bitmap, pixels, w, h) else null

        if (work !== bitmap) {
            work.recycle()
        }

        return AnalysisResult(
            selfArrow = selfArrow,
            fittedArc = fittedArc,
            windSample = windSample,
            frameW = srcW,
            frameH = srcH
        )
    }

    /**
     * Combines OCR text from the wind HUD crop with the geometric cyan-arrow direction.
     * Crucial rule verified on PC & mobile recordings: "0 »" STILL shows a right arrow,
     * so numeric value == 0 always resolves to 0.0 (no wind).
     */
    fun parseWindValue(rawText: String, arrowDir: Int): Double? {
        val cleaned = rawText
            .replace("O", "0")
            .replace("o", "0")
            .replace("l", "1")
            .replace("I", "1")
            .replace(",", ".")
        val match = Regex("""\d+(?:\.\d{1,2})?""").find(cleaned) ?: return null
        val mag = match.value.toDoubleOrNull() ?: return null
        if (mag > 20.0) return null
        if (abs(mag) < 0.05) return 0.0
        return when {
            arrowDir < 0 -> -mag
            arrowDir > 0 -> mag
            else -> mag
        }
    }

    private fun findGreenSelfArrow(pixels: IntArray, w: Int, h: Int): ArrowHit? {
        val yMin = (h * 0.20f).toInt()
        val yMax = (h * 0.85f).toInt()
        val xMin = (w * 0.04f).toInt()
        val xMax = (w * 0.96f).toInt()

        val mask = BooleanArray(w * h)
        val hsv = FloatArray(3)
        for (y in yMin until yMax) {
            val rowOff = y * w
            for (x in xMin until xMax) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                // Fast pre-reject before HSV conversion
                if (g < 130 || g <= r + 15 || g <= b + 20) continue
                Color.RGBToHSV(r, g, b, hsv)
                // OpenCV H[38..72] == Android H[76..144]
                if (hsv[0] in 76f..144f && hsv[1] >= 0.46f && hsv[2] >= 0.50f) {
                    mask[rowOff + x] = true
                }
            }
        }

        val minArea = max(40, ((h * h) * 0.00018f).toInt())
        val maxArea = max(800, ((h * h) * 0.0040f).toInt())
        val minDim = max(7, (h * 0.016f).toInt())
        val maxDim = max(24, (h * 0.088f).toInt())

        val comps = connectedComponents(mask, w, h, xMin, yMin, xMax, yMax, minArea, maxArea)
        var best: ArrowHit? = null
        var bestScore = -1f
        for (comp in comps) {
            val bw = comp.maxX - comp.minX + 1
            val bh = comp.maxY - comp.minY + 1
            if (bw !in minDim..maxDim || bh !in minDim..maxDim) continue
            val aspect = bw.toFloat() / max(bh, 1).toFloat()
            if (aspect !in 0.55f..1.75f) continue
            val fill = comp.area.toFloat() / (bw * bh).toFloat()
            // Triangle fills ~0.40..0.78 of its bounding box
            if (fill !in 0.32f..0.85f) continue
            val score = comp.area.toFloat()
            if (score > bestScore) {
                bestScore = score
                val nx = comp.cx / w.toFloat()
                val ny = comp.cy / h.toFloat()
                best = ArrowHit(
                    normX = nx,
                    normY = ny,
                    tankNormX = nx,
                    tankNormY = (ny + 0.068f).coerceAtMost(0.95f),
                    area = comp.area
                )
            }
        }
        return best
    }

    private fun extractWindHud(
        origBitmap: Bitmap,
        pixels: IntArray,
        w: Int,
        h: Int
    ): WindHudSample {
        // Verified ROI on 1594x720 mobile & 928x536 PC: below TIME countdown
        val x1 = (w * 0.42f).toInt().coerceIn(0, w - 1)
        val x2 = (w * 0.58f).toInt().coerceIn(x1 + 1, w)
        val y1 = (h * 0.165f).toInt().coerceIn(0, h - 1)
        val y2 = (h * 0.245f).toInt().coerceIn(y1 + 1, h)

        val hsv = FloatArray(3)
        var cyanSumX = 0.0
        var cyanSumY = 0.0
        var cyanCount = 0

        for (y in y1 until y2) {
            val rowOff = y * w
            for (x in x1 until x2) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (g < 85 && b < 85) continue
                Color.RGBToHSV(r, g, b, hsv)
                // Cyan double chevron « » (lower V threshold handles dimmed aiming overlay)
                // OpenCV H[72..105] == Android H[144..210]
                if (hsv[0] in 144f..212f && hsv[1] >= 0.23f && hsv[2] >= 0.34f) {
                    cyanSumX += x
                    cyanSumY += y
                    cyanCount++
                }
            }
        }

        val scaleX = origBitmap.width.toFloat() / w.toFloat()
        val scaleY = origBitmap.height.toFloat() / h.toFloat()
        val cropRect = Rect(
            (x1 * scaleX).toInt().coerceIn(0, origBitmap.width - 1),
            (y1 * scaleY).toInt().coerceIn(0, origBitmap.height - 1),
            (x2 * scaleX).toInt().coerceIn(1, origBitmap.width),
            (y2 * scaleY).toInt().coerceIn(1, origBitmap.height)
        )

        if (cyanCount < 18) {
            return WindHudSample(false, 0, 0f, 0f, cropRect, null)
        }

        val cyanCx = (cyanSumX / cyanCount).toFloat()
        val cyanCy = (cyanSumY / cyanCount).toFloat()

        // Find white digit pixels near the exact row of the cyan chevron
        val bandHalf = max(8, (h * 0.022f).toInt())
        val wy1 = (cyanCy - bandHalf).toInt().coerceIn(y1, y2 - 1)
        val wy2 = (cyanCy + bandHalf).toInt().coerceIn(wy1 + 1, y2)

        val whiteMask = BooleanArray(w * h)
        var whiteCount = 0
        for (y in wy1 until wy2) {
            val rowOff = y * w
            for (x in x1 until x2) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val maxCh = max(r, max(g, b))
                val minCh = min(r, min(g, b))
                val sat = if (maxCh == 0) 0f else (maxCh - minCh).toFloat() / maxCh.toFloat()
                if (maxCh >= 120 && sat <= 0.24f) {
                    whiteMask[rowOff + x] = true
                    whiteCount++
                }
            }
        }

        val minDigitArea = max(8, (h * 0.012f).toInt())
        val maxDigitArea = max(250, ((h * h) * 0.0022f).toInt())
        val comps = connectedComponents(whiteMask, w, h, x1, wy1, x2, wy2, minDigitArea, maxDigitArea)
        var digitSumX = 0.0
        var digitWeight = 0.0
        for (comp in comps) {
            val bh = comp.maxY - comp.minY + 1
            val bw = comp.maxX - comp.minX + 1
            if (bh in max(6, (h * 0.013f).toInt())..max(28, (h * 0.055f).toInt()) &&
                bw <= max(38, (w * 0.06f).toInt())
            ) {
                digitSumX += comp.cx * comp.area
                digitWeight += comp.area
            }
        }

        val digitCx = if (digitWeight > 0.0) (digitSumX / digitWeight).toFloat() else cyanCx
        val arrowDir = when {
            digitWeight <= 0.0 -> 0
            cyanCx < digitCx - 1f -> -1 // chevron on left of number -> left wind «
            cyanCx > digitCx + 1f -> +1 // chevron on right of number -> right wind »
            else -> 0
        }

        val cropW = max(1, cropRect.width())
        val cropH = max(1, cropRect.height())
        val rawCrop = Bitmap.createBitmap(origBitmap, cropRect.left, cropRect.top, cropW, cropH)
        // Upscale 2.5x for crisp ML Kit digit OCR
        val upCrop = Bitmap.createScaledBitmap(rawCrop, (cropW * 2.5f).toInt(), (cropH * 2.5f).toInt(), true)
        rawCrop.recycle()

        return WindHudSample(
            found = whiteCount > 10,
            arrowDir = arrowDir,
            arrowCentroidX = cyanCx / w.toFloat(),
            digitCentroidX = digitCx / w.toFloat(),
            cropRect = cropRect,
            cropBitmap = upCrop
        )
    }

    private fun findAndFitPinkDots(
        pixels: IntArray,
        w: Int,
        h: Int,
        selfArrow: ArrowHit?
    ): FittedArc? {
        // When self arrow is locked, search in a generous box around own tank to suppress lanterns
        val xMin: Int
        val xMax: Int
        val yMin: Int
        val yMax: Int
        if (selfArrow != null) {
            xMin = ((selfArrow.tankNormX - 0.50f) * w).toInt().coerceIn(0, w - 1)
            xMax = ((selfArrow.tankNormX + 0.50f) * w).toInt().coerceIn(xMin + 1, w)
            yMin = ((selfArrow.tankNormY - 0.45f) * h).toInt().coerceIn(0, h - 1)
            yMax = ((selfArrow.tankNormY + 0.25f) * h).toInt().coerceIn(yMin + 1, h)
        } else {
            xMin = (w * 0.05f).toInt()
            xMax = (w * 0.95f).toInt()
            yMin = (h * 0.14f).toInt()
            yMax = (h * 0.85f).toInt()
        }

        val mask = BooleanArray(w * h)
        val hsv = FloatArray(3)
        for (y in yMin until yMax) {
            val rowOff = y * w
            for (x in xMin until xMax) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                // Magenta-pink preview dots always have high R and moderate-to-high B > G
                if (r < 120 || r < g + 35 || b < 60) continue
                Color.RGBToHSV(r, g, b, hsv)
                // OpenCV H[155..176] == Android H[310..352]
                if (hsv[0] in 306f..353f && hsv[1] >= 0.31f && hsv[2] >= 0.45f) {
                    mask[rowOff + x] = true
                }
            }
        }

        val minArea = max(3, ((h * h) * 0.000009f).toInt())
        val maxArea = max(65, ((h * h) * 0.00032f).toInt())
        val maxDim = max(12, (h * 0.026f).toInt())

        val comps = connectedComponents(mask, w, h, xMin, yMin, xMax, yMax, minArea, maxArea)
        val candidates = ArrayList<PointF2>()
        for (comp in comps) {
            val bw = comp.maxX - comp.minX + 1
            val bh = comp.maxY - comp.minY + 1
            if (bw > maxDim || bh > maxDim) continue
            val aspect = bw.toFloat() / max(bh, 1).toFloat()
            if (aspect !in 0.5f..2.0f) continue
            candidates.add(PointF2(comp.cx, comp.cy))
        }

        if (candidates.size < 5) return null

        val tol = max(4.5f, h * 0.0085f)
        val rng = Random(42)
        val maxIter = 240
        val minA = 0.0004 / (w / 960.0)
        val maxA = 0.060 / (w / 960.0)

        var bestInliers: List<PointF2> = emptyList()
        var bestCoef: DoubleArray? = null

        val n = candidates.size
        for (iter in 0 until maxIter) {
            val i1 = rng.nextInt(n)
            var i2 = rng.nextInt(n)
            var i3 = rng.nextInt(n)
            if (i2 == i1) i2 = (i2 + 1) % n
            if (i3 == i1 || i3 == i2) i3 = (i3 + 2) % n
            val p1 = candidates[i1]
            val p2 = candidates[i2]
            val p3 = candidates[i3]
            if (abs(p1.x - p2.x) < 4f || abs(p2.x - p3.x) < 4f || abs(p1.x - p3.x) < 4f) continue

            val coef = solveQuadratic3(
                p1.x.toDouble(), p1.y.toDouble(),
                p2.x.toDouble(), p2.y.toDouble(),
                p3.x.toDouble(), p3.y.toDouble()
            ) ?: continue

            val a = coef[0]
            // Screen Y points downward, so real gravity parabola has a > 0
            if (a < minA || a > maxA) continue

            val inliers = ArrayList<PointF2>()
            for (p in candidates) {
                val py = a * p.x * p.x + coef[1] * p.x + coef[2]
                if (abs(py - p.y) <= tol) {
                    inliers.add(p)
                }
            }
            if (inliers.size > bestInliers.size) {
                bestInliers = inliers
                bestCoef = coef
            }
        }

        if (bestCoef == null || bestInliers.size < 5) return null

        // Verify dots span a reasonable horizontal arc width (prevents vertical UI noise)
        val minDotX = bestInliers.minOf { it.x }
        val maxDotX = bestInliers.maxOf { it.x }
        if (maxDotX - minDotX < w * 0.045f) return null

        // Refit with least-squares over all inliers
        val refined = fitQuadraticLeastSquares(bestInliers) ?: bestCoef
        val a = refined[0]
        val b = refined[1]
        val c = refined[2]
        if (a < minA || a > maxA) return null

        val apexX = (-b / (2.0 * a)).toFloat()
        val apexY = (a * apexX * apexX + b * apexX + c).toFloat()

        // Infer firing direction from self arrow if present, else from midpoint vs apex
        val endDir = if (selfArrow != null) {
            val tankPxX = selfArrow.tankNormX * w
            val avgDotX = bestInliers.map { it.x }.average().toFloat()
            if (avgDotX >= tankPxX) 1 else -1
        } else {
            val midX = (minDotX + maxDotX) * 0.5f
            if (apexX >= midX) 1 else -1
        }

        val startX = if (endDir > 0) minDotX else maxDotX

        return FittedArc(
            a = a,
            b = b,
            c = c,
            inliers = bestInliers.sortedBy { if (endDir > 0) it.x else -it.x },
            startX = startX,
            endDir = endDir,
            apexX = apexX,
            apexY = apexY,
            frameW = w,
            frameH = h
        )
    }

    private data class Component(
        val area: Int,
        val minX: Int,
        val minY: Int,
        val maxX: Int,
        val maxY: Int,
        val cx: Float,
        val cy: Float
    )

    private fun connectedComponents(
        mask: BooleanArray,
        w: Int,
        h: Int,
        xMin: Int,
        yMin: Int,
        xMax: Int,
        yMax: Int,
        minArea: Int,
        maxArea: Int
    ): List<Component> {
        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h / 4 + 16)
        val out = ArrayList<Component>()

        for (y in yMin until yMax) {
            val rowOff = y * w
            for (x in xMin until xMax) {
                val idx = rowOff + x
                if (!mask[idx] || visited[idx]) continue
                var head = 0
                var tail = 0
                queue[tail++] = idx
                visited[idx] = true

                var area = 0
                var sumX = 0L
                var sumY = 0L
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y

                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / w
                    val cx = cur - cy * w
                    area++
                    sumX += cx
                    sumY += cy
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    // 4-connected neighbors
                    if (cx > xMin) {
                        val nIdx = cur - 1
                        if (mask[nIdx] && !visited[nIdx] && tail < queue.size) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                    if (cx + 1 < xMax) {
                        val nIdx = cur + 1
                        if (mask[nIdx] && !visited[nIdx] && tail < queue.size) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                    if (cy > yMin) {
                        val nIdx = cur - w
                        if (mask[nIdx] && !visited[nIdx] && tail < queue.size) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                    if (cy + 1 < yMax) {
                        val nIdx = cur + w
                        if (mask[nIdx] && !visited[nIdx] && tail < queue.size) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }

                if (area in minArea..maxArea) {
                    out.add(
                        Component(
                            area = area,
                            minX = minX,
                            minY = minY,
                            maxX = maxX,
                            maxY = maxY,
                            cx = sumX.toFloat() / area.toFloat(),
                            cy = sumY.toFloat() / area.toFloat()
                        )
                    )
                }
            }
        }
        return out
    }

    private fun solveQuadratic3(
        x1: Double, y1: Double,
        x2: Double, y2: Double,
        x3: Double, y3: Double
    ): DoubleArray? {
        val denom = (x1 - x2) * (x1 - x3) * (x2 - x3)
        if (abs(denom) < 1e-6) return null
        val a = (x3 * (y2 - y1) + x2 * (y1 - y3) + x1 * (y3 - y2)) / denom
        val b = (x3 * x3 * (y1 - y2) + x2 * x2 * (y3 - y1) + x1 * x1 * (y2 - y3)) / denom
        val c = (x2 * x3 * (x2 - x3) * y1 + x3 * x1 * (x3 - x1) * y2 + x1 * x2 * (x1 - x2) * y3) / denom
        return doubleArrayOf(a, b, c)
    }

    private fun fitQuadraticLeastSquares(pts: List<PointF2>): DoubleArray? {
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        var s3 = 0.0
        var s4 = 0.0
        var sy0 = 0.0
        var sy1 = 0.0
        var sy2 = 0.0
        for (p in pts) {
            val x = p.x.toDouble()
            val y = p.y.toDouble()
            val x2 = x * x
            s0 += 1.0
            s1 += x
            s2 += x2
            s3 += x2 * x
            s4 += x2 * x2
            sy0 += y
            sy1 += x * y
            sy2 += x2 * y
        }
        // Solve 3x3 normal equations via Gaussian elimination with partial pivoting
        val m = arrayOf(
            doubleArrayOf(s4, s3, s2, sy2),
            doubleArrayOf(s3, s2, s1, sy1),
            doubleArrayOf(s2, s1, s0, sy0)
        )
        for (col in 0 until 3) {
            var pivot = col
            for (row in col + 1 until 3) {
                if (abs(m[row][col]) > abs(m[pivot][col])) pivot = row
            }
            if (abs(m[pivot][col]) < 1e-12) return null
            if (pivot != col) {
                val tmp = m[col]
                m[col] = m[pivot]
                m[pivot] = tmp
            }
            val div = m[col][col]
            for (j in col until 4) m[col][j] /= div
            for (row in 0 until 3) {
                if (row == col) continue
                val f = m[row][col]
                for (j in col until 4) m[row][j] -= f * m[col][j]
            }
        }
        return doubleArrayOf(m[0][3], m[1][3], m[2][3])
    }
}
