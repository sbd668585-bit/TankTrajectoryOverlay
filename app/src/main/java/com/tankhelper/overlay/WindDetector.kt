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
 * 《坦克大决战》 using MediaProjection + on-device ML Kit OCR + arrow pixel analysis.
 *
 * All processing happens locally on the phone. No screenshots are saved or uploaded.
 */
class WindDetector(
    private val context: Context,
    private val onWindDetected: (windSigned: Double, confidenceLabel: String) -> Unit
) {
    companion object {
        // Default normalized ROI for 《坦克大决战》 landscape wind bar ("5.5 >>" under TIME)
        const val ROI_LEFT = 0.41f
        const val ROI_TOP = 0.12f
        const val ROI_RIGHT = 0.59f
        const val ROI_BOTTOM = 0.24f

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

    val isActive: Boolean get() = running && mediaProjection != null

    fun start(resultCode: Int, data: Intent, width: Int, height: Int, dpi: Int): Boolean {
        stop()
        return try {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: return false
            mediaProjection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post { stop() }
                }
            }, mainHandler)

            captureW = width
            captureH = height
            densityDpi = dpi
            createVirtualDisplay(width, height, dpi)
            running = true
            true
        } catch (_: Exception) {
            stop()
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
            val image = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                // Only run OCR in landscape and at ~1.5 fps to keep battery/CPU super low
                if (!running || processingFrame || width < height || now - lastAnalyzeMs < 650L) {
                    return@setOnImageAvailableListener
                }
                lastAnalyzeMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width

                val fullBmp = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                fullBmp.copyPixelsFromBuffer(buffer)

                val left = (width * ROI_LEFT).toInt().coerceIn(0, width - 2)
                val top = (height * ROI_TOP).toInt().coerceIn(0, height - 2)
                val cropW = (width * (ROI_RIGHT - ROI_LEFT)).toInt().coerceIn(10, width - left)
                val cropH = (height * (ROI_BOTTOM - ROI_TOP)).toInt().coerceIn(10, height - top)
                val roiBmp = Bitmap.createBitmap(fullBmp, left, top, cropW, cropH)
                fullBmp.recycle()

                processingFrame = true
                analyzeRoiBitmap(roiBmp)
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

    private fun analyzeRoiBitmap(roi: Bitmap) {
        val w = roi.width
        val h = roi.height

        // Build high-contrast binary image keeping bright cyan/green/white HUD text & arrows
        val ocrBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val colCounts = IntArray(w)
        var totalGlow = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = roi.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                // 《坦克大决战》 wind indicator is bright mint/cyan/white (high G & B, or very bright)
                val isWindGlow = (g >= 175 && b >= 145) || (r >= 210 && g >= 210 && b >= 210)
                if (isWindGlow) {
                    ocrBmp.setPixel(x, y, Color.BLACK)
                    colCounts[x]++
                    totalGlow++
                } else {
                    ocrBmp.setPixel(x, y, Color.WHITE)
                }
            }
        }
        roi.recycle()

        if (totalGlow < 15) {
            ocrBmp.recycle()
            processingFrame = false
            return
        }

        val input = InputImage.fromBitmap(ocrBmp, 0)
        recognizer.process(input)
            .addOnSuccessListener { visionText ->
                val raw = visionText.text.trim()
                val speed = parseWindSpeed(raw)
                if (speed != null) {
                    var dir = detectDirectionFromText(raw)
                    if (dir == null) {
                        // Compare bright pixel mass on the right vs left of the recognized number bounding box
                        val firstBox = visionText.textBlocks.firstOrNull()?.boundingBox
                        if (firstBox != null) {
                            dir = detectDirectionFromPixels(colCounts, firstBox.left, firstBox.right)
                        }
                    }
                    val finalDir = dir ?: lastDirection
                    if (speed < 0.05) {
                        onWindDetected(0.0, "自动 0.0")
                    } else {
                        lastDirection = finalDir
                        val signed = speed * finalDir
                        val arrow = if (finalDir > 0) "→" else "←"
                        onWindDetected(signed, "自动 $arrow${String.format("%.1f", speed)}")
                    }
                }
            }
            .addOnCompleteListener {
                ocrBmp.recycle()
                processingFrame = false
            }
    }

    private fun parseWindSpeed(text: String): Double? {
        val cleaned = text
            .replace('O', '0')
            .replace('o', '0')
            .replace('S', '5')
            .replace('s', '5')
            .replace(',', '.')
        val m = NUMBER_PATTERN.matcher(cleaned)
        if (!m.find()) return null
        val token = m.group(1) ?: return null
        val rawVal = token.toDoubleOrNull() ?: return null
        // Handle occasional missed decimal point like "55" -> 5.5
        val valNorm = if (rawVal > 15.0 && rawVal <= 150.0 && !token.contains(".")) {
            rawVal / 10.0
        } else {
            rawVal
        }
        return if (valNorm in 0.0..15.0) valNorm else null
    }

    private fun detectDirectionFromText(text: String): Double? {
        val hasRight = text.contains(">") || text.contains("»") || text.contains("→")
        val hasLeft = text.contains("<") || text.contains("«") || text.contains("←")
        return when {
            hasRight && !hasLeft -> 1.0
            hasLeft && !hasRight -> -1.0
            else -> null
        }
    }

    private fun detectDirectionFromPixels(colCounts: IntArray, boxLeft: Int, boxRight: Int): Double? {
        val w = colCounts.size
        val cx = ((boxLeft + boxRight) * 0.5).toInt().coerceIn(1, w - 2)
        // Check pixels outside the digit box (or split across the box center)
        var leftMass = 0
        var rightMass = 0
        for (x in 0 until w) {
            if (x < boxLeft - 2) leftMass += colCounts[x]
            else if (x > boxRight + 2) rightMass += colCounts[x]
        }
        if (abs(rightMass - leftMass) > 20) {
            return if (rightMass > leftMass) 1.0 else -1.0
        }
        // Fallback: compare outside center halves
        leftMass = 0
        rightMass = 0
        for (x in 0 until cx) leftMass += colCounts[x]
        for (x in cx until w) rightMass += colCounts[x]
        return when {
            rightMass > leftMass + 25 -> 1.0
            leftMass > rightMass + 25 -> -1.0
            else -> null
        }
    }
}
