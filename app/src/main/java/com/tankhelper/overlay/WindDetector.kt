package com.tankhelper.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.regex.Pattern
import kotlin.math.abs

/**
 * Automatically reads the wind speed & direction from the top-center HUD of
 * 《坦克大决战》 using MediaProjection + dual-pass on-device ML Kit OCR + arrow pixel analysis.
 *
 * All processing happens locally on the phone. No screenshots are saved or uploaded.
 */
class WindDetector(
    private val context: Context,
    private val onWindDetected: (windSigned: Double?, statusLabel: String) -> Unit
) {
    companion object {
        // Normalized ROI for 《坦克大决战》 landscape wind bar ("<< 2" / "5.5 >>" below TIME)
        const val ROI_LEFT = 0.42f
        const val ROI_TOP = 0.12f
        const val ROI_RIGHT = 0.58f
        const val ROI_BOTTOM = 0.23f

        private val NUMBER_PATTERN: Pattern = Pattern.compile("(\\d+(?:[.,]\\d)?)")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureW = 0
    private var captureH = 0
    private var densityDpi = 0

    private var running = false
    private var processingFrame = false
    private var lastAnalyzeMs = 0L
    private var lastDirection = 1.0
    private var frameCount = 0

    val isActive: Boolean get() = running && mediaProjection != null

    fun start(resultCode: Int, data: Intent, width: Int, height: Int, dpi: Int): Boolean {
        stop()
        return try {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: return false
            mediaProjection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        stop()
                        onWindDetected(null, "识别已停止")
                    }
                }
            }, mainHandler)

            captureW = width
            captureH = height
            densityDpi = dpi
            frameCount = 0
            createVirtualDisplay(width, height, dpi)
            running = true
            true
        } catch (e: Exception) {
            stop()
            onWindDetected(null, "录屏异常")
            false
        }
    }

    fun updateSize(width: Int, height: Int, dpi: Int) {
        if (!running || mediaProjection == null) return
        if (width == captureW && height == captureH) return
        captureW = width
        captureH = height
        densityDpi = dpi
        try {
            virtualDisplay?.release()
            imageReader?.close()
            createVirtualDisplay(width, height, dpi)
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun createVirtualDisplay(width: Int, height: Int, dpi: Int) {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val image = try { ir.acquireLatestImage() } catch (_: Exception) { null }
                ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (!running || processingFrame || now - lastAnalyzeMs < 600L) {
                    return@setOnImageAvailableListener
                }
                val imgW = image.width
                val imgH = image.height
                if (imgW < imgH) {
                    // Still in portrait
                    return@setOnImageAvailableListener
                }
                lastAnalyzeMs = now
                frameCount++

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * imgW

                val fullBmp = Bitmap.createBitmap(
                    imgW + rowPadding / pixelStride,
                    imgH,
                    Bitmap.Config.ARGB_8888
                )
                fullBmp.copyPixelsFromBuffer(buffer)

                val left = (imgW * ROI_LEFT).toInt().coerceIn(0, imgW - 2)
                val top = (imgH * ROI_TOP).toInt().coerceIn(0, imgH - 2)
                val cropW = (imgW * (ROI_RIGHT - ROI_LEFT)).toInt().coerceIn(10, imgW - left)
                val cropH = (imgH * (ROI_BOTTOM - ROI_TOP)).toInt().coerceIn(10, imgH - top)
                val roiBmp = Bitmap.createBitmap(fullBmp, left, top, cropW, cropH)
                fullBmp.recycle()

                processingFrame = true
                runDualPassOcr(roiBmp)
            } catch (_: Exception) {
                processingFrame = false
            } finally {
                image.close()
            }
        }, mainHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "TankWindCapture",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
    }

    /**
     * Pass 1: isolate mint/cyan/green HUD digits & arrows (works even on bright white cloud skies!).
     * Pass 2: if Pass 1 fails, send the raw cropped ROI directly to ML Kit neural OCR.
     */
    private fun runDualPassOcr(rawRoi: Bitmap) {
        val w = rawRoi.width
        val h = rawRoi.height
        val maskBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val colCounts = IntArray(w)
        var glowPixels = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = rawRoi.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                // Isolate mint/emerald/cyan wind digits & chevrons: G significantly higher than R
                val isMintHud = (g - r >= 28 && g >= 135 && b >= 110) ||
                    (g - r >= 40 && g >= 120)
                if (isMintHud) {
                    maskBmp.setPixel(x, y, Color.BLACK)
                    colCounts[x]++
                    glowPixels++
                } else {
                    maskBmp.setPixel(x, y, Color.WHITE)
                }
            }
        }

        // Also upscale 2x for sharper OCR on small digits like "2" or "5.5"
        val scaledMask = Bitmap.createScaledBitmap(maskBmp, w * 2, h * 2, true)
        maskBmp.recycle()

        if (glowPixels < 12) {
            scaledMask.recycle()
            runRawFallback(rawRoi, colCounts)
            return
        }

        recognizer.process(InputImage.fromBitmap(scaledMask, 0))
            .addOnSuccessListener { visionText ->
                val rawText = visionText.text.trim()
                val speed = parseWindSpeed(rawText)
                if (speed != null) {
                    val dir = detectDirection(rawText, visionText.textBlocks.firstOrNull()?.boundingBox, colCounts, 2)
                    emitWind(speed, dir)
                    scaledMask.recycle()
                    rawRoi.recycle()
                    processingFrame = false
                } else {
                    scaledMask.recycle()
                    runRawFallback(rawRoi, colCounts)
                }
            }
            .addOnFailureListener {
                scaledMask.recycle()
                runRawFallback(rawRoi, colCounts)
            }
    }

    private fun runRawFallback(rawRoi: Bitmap, colCounts: IntArray) {
        val scaledRaw = Bitmap.createScaledBitmap(rawRoi, rawRoi.width * 2, rawRoi.height * 2, true)
        recognizer.process(InputImage.fromBitmap(scaledRaw, 0))
            .addOnSuccessListener { visionText ->
                val rawText = visionText.text.trim()
                val speed = parseWindSpeed(rawText)
                if (speed != null) {
                    val dir = detectDirection(rawText, visionText.textBlocks.firstOrNull()?.boundingBox, colCounts, 2)
                    emitWind(speed, dir)
                } else if (frameCount % 3 == 0) {
                    onWindDetected(null, "识别中#${frameCount}")
                }
            }
            .addOnFailureListener {
                onWindDetected(null, "OCR错误")
            }
            .addOnCompleteListener {
                scaledRaw.recycle()
                rawRoi.recycle()
                processingFrame = false
            }
    }

    private fun emitWind(speed: Double, dir: Double?) {
        if (speed < 0.05) {
            onWindDetected(0.0, "自动 0.0")
        } else {
            val finalDir = dir ?: lastDirection
            lastDirection = finalDir
            val arrow = if (finalDir > 0) "→" else "←"
            onWindDetected(speed * finalDir, "自动 $arrow${String.format("%.1f", speed)}")
        }
    }

    private fun parseWindSpeed(text: String): Double? {
        val cleaned = text
            .replace('O', '0')
            .replace('o', '0')
            .replace('S', '5')
            .replace('s', '5')
            .replace('l', '1')
            .replace('I', '1')
            .replace(',', '.')
        val m = NUMBER_PATTERN.matcher(cleaned)
        if (!m.find()) return null
        val token = m.group(1) ?: return null
        val rawVal = token.toDoubleOrNull() ?: return null
        val valNorm = if (rawVal > 15.0 && rawVal <= 150.0 && !token.contains(".")) {
            rawVal / 10.0
        } else {
            rawVal
        }
        return if (valNorm in 0.0..15.0) valNorm else null
    }

    private fun detectDirection(
        text: String,
        box: android.graphics.Rect?,
        colCounts: IntArray,
        scale: Int
    ): Double? {
        val hasRight = text.contains(">") || text.contains("»") || text.contains("→")
        val hasLeft = text.contains("<") || text.contains("«") || text.contains("←")
        if (hasRight && !hasLeft) return 1.0
        if (hasLeft && !hasRight) return -1.0

        val w = colCounts.size
        if (box != null) {
            val bLeft = (box.left / scale).coerceIn(0, w - 1)
            val bRight = (box.right / scale).coerceIn(0, w - 1)
            var leftMass = 0
            var rightMass = 0
            for (x in 0 until w) {
                if (x < bLeft - 1) leftMass += colCounts[x]
                else if (x > bRight + 1) rightMass += colCounts[x]
            }
            if (abs(rightMass - leftMass) > 12) {
                return if (rightMass > leftMass) 1.0 else -1.0
            }
            // Also compare asymmetry across the ROI center
            val mid = w / 2
            leftMass = 0
            rightMass = 0
            for (x in 0 until mid) leftMass += colCounts[x]
            for (x in mid until w) rightMass += colCounts[x]
            if (abs(rightMass - leftMass) > 18) {
                return if (rightMass > leftMass) 1.0 else -1.0
            }
        }
        return null
    }
}
