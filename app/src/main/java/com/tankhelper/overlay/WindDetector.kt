package com.tankhelper.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.regex.Pattern
import kotlin.math.abs

/**
 * Local on-device screen analyzer using MediaProjection + ML Kit OCR:
 * 1. Reads wind speed & direction from the top-center HUD of 《坦克大决战》.
 * 2. Finds the player's own nickname (Chinese OCR) and auto-locks the "我方" tank marker.
 *
 * All processing happens locally on the phone. No screenshots are saved or uploaded.
 */
class WindDetector(
    private val context: Context,
    private val onWindDetected: (windSigned: Double?, statusLabel: String) -> Unit,
    private val onTankDetected: (centerX: Float, centerY: Float, matchedText: String) -> Unit
) {
    companion object {
        // Normalized ROI for 《坦克大决战》 landscape wind bar ("<< 2" / "5.5 >>" below TIME)
        const val ROI_LEFT = 0.41f
        const val ROI_TOP = 0.11f
        const val ROI_RIGHT = 0.59f
        const val ROI_BOTTOM = 0.22f

        private val NUMBER_PATTERN: Pattern = Pattern.compile("(\\d+(?:[.,]\\d)?)")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val chineseRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureW = 0
    private var captureH = 0
    private var densityDpi = 0

    @Volatile var autoTrackTank: Boolean = true
    @Volatile var targetNickname: String = "你这瓜保甜吗"

    private var running = false
    private var processingWind = false
    private var processingTank = false
    private var lastWindMs = 0L
    private var lastTankMs = 0L
    private var lastDirection = 1.0
    private var frameCount = 0

    val isActive: Boolean get() = running && mediaProjection != null

    fun start(resultCode: Int, data: Intent, width: Int, height: Int, dpi: Int): Boolean {
        stop()
        return try {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: run {
                onWindDetected(null, "录屏句柄为空")
                return false
            }
            mediaProjection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        stop()
                        onWindDetected(null, "录屏已停止")
                    }
                }
            }, mainHandler)

            captureW = width
            captureH = height
            densityDpi = dpi
            frameCount = 0
            createVirtualDisplay(width, height, dpi)
            running = true
            onWindDetected(null, "已启动 ${width}x${height}")
            true
        } catch (e: Exception) {
            stop()
            onWindDetected(null, "启动异常:${e.javaClass.simpleName}")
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
            onWindDetected(null, "已切换 ${width}x${height}")
        } catch (e: Exception) {
            onWindDetected(null, "尺寸切换失败")
        }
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
                if (!running) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                val imgW = image.width
                val imgH = image.height

                val needWind = !processingWind && (now - lastWindMs >= 550L)
                val needTank = autoTrackTank && !processingTank && (now - lastTankMs >= 1100L)
                if (!needWind && !needTank) return@setOnImageAvailableListener

                if (imgW < imgH) {
                    if (needWind) {
                        lastWindMs = now
                        onWindDetected(null, "竖屏等待(${imgW}x${imgH})")
                    }
                    return@setOnImageAvailableListener
                }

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

                if (needWind) {
                    lastWindMs = now
                    val left = (imgW * ROI_LEFT).toInt().coerceIn(0, imgW - 2)
                    val top = (imgH * ROI_TOP).toInt().coerceIn(0, imgH - 2)
                    val cropW = (imgW * (ROI_RIGHT - ROI_LEFT)).toInt().coerceIn(10, imgW - left)
                    val cropH = (imgH * (ROI_BOTTOM - ROI_TOP)).toInt().coerceIn(10, imgH - top)
                    val roiBmp = Bitmap.createBitmap(fullBmp, left, top, cropW, cropH)
                    processingWind = true
                    runDualPassWindOcr(roiBmp)
                }

                if (needTank && targetNickname.isNotBlank()) {
                    lastTankMs = now
                    // Crop battlefield band (avoid top HUD & very bottom controls) and downscale for speed
                    val bandTop = (imgH * 0.22f).toInt()
                    val bandH = (imgH * 0.65f).toInt().coerceAtLeast(100)
                    val bandBmp = Bitmap.createBitmap(fullBmp, 0, bandTop, imgW, bandH)
                    val targetW = 1280.coerceAtMost(imgW)
                    val scale = targetW.toFloat() / imgW.toFloat()
                    val scaledH = (bandH * scale).toInt().coerceAtLeast(64)
                    val smallBmp = Bitmap.createScaledBitmap(bandBmp, targetW, scaledH, true)
                    bandBmp.recycle()
                    processingTank = true
                    runTankNicknameOcr(smallBmp, scale, bandTop, imgH)
                }

                fullBmp.recycle()
            } catch (_: Exception) {
                processingWind = false
                processingTank = false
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

    private fun runDualPassWindOcr(rawRoi: Bitmap) {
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
                // Isolate mint/emerald/cyan wind digits & chevrons (works on white sky too!)
                val isMintHud = (g - r >= 22 && g >= 125 && b >= 95) ||
                    (g - r >= 35 && g >= 110)
                if (isMintHud) {
                    maskBmp.setPixel(x, y, Color.BLACK)
                    colCounts[x]++
                    glowPixels++
                } else {
                    maskBmp.setPixel(x, y, Color.WHITE)
                }
            }
        }

        val scaledMask = Bitmap.createScaledBitmap(maskBmp, w * 2, h * 2, true)
        maskBmp.recycle()

        if (glowPixels < 10) {
            scaledMask.recycle()
            runRawWindFallback(rawRoi, colCounts)
            return
        }

        windRecognizer.process(InputImage.fromBitmap(scaledMask, 0))
            .addOnSuccessListener { visionText ->
                val rawText = visionText.text.trim()
                val speed = parseWindSpeed(rawText)
                if (speed != null) {
                    val dir = detectDirection(rawText, visionText.textBlocks.firstOrNull()?.boundingBox, colCounts, 2)
                    emitWind(speed, dir)
                    scaledMask.recycle()
                    rawRoi.recycle()
                    processingWind = false
                } else {
                    scaledMask.recycle()
                    runRawWindFallback(rawRoi, colCounts)
                }
            }
            .addOnFailureListener {
                scaledMask.recycle()
                runRawWindFallback(rawRoi, colCounts)
            }
    }

    private fun runRawWindFallback(rawRoi: Bitmap, colCounts: IntArray) {
        val scaledRaw = Bitmap.createScaledBitmap(rawRoi, rawRoi.width * 2, rawRoi.height * 2, true)
        windRecognizer.process(InputImage.fromBitmap(scaledRaw, 0))
            .addOnSuccessListener { visionText ->
                val rawText = visionText.text.trim()
                val speed = parseWindSpeed(rawText)
                if (speed != null) {
                    val dir = detectDirection(rawText, visionText.textBlocks.firstOrNull()?.boundingBox, colCounts, 2)
                    emitWind(speed, dir)
                } else {
                    val snippet = rawText.replace("\n", " ").take(8)
                    onWindDetected(null, if (snippet.isNotEmpty()) "读到:$snippet" else "抓帧#$frameCount")
                }
            }
            .addOnFailureListener {
                onWindDetected(null, "OCR异常")
            }
            .addOnCompleteListener {
                scaledRaw.recycle()
                rawRoi.recycle()
                processingWind = false
            }
    }

    private fun runTankNicknameOcr(smallBmp: Bitmap, scale: Float, bandTop: Int, fullH: Int) {
        val nick = targetNickname.trim()
        // Build fuzzy keyword list so both "你这瓜保熟吗" and "你这瓜保甜吗" or minor OCR glitches match
        val keys = buildFuzzyKeys(nick)

        chineseRecognizer.process(InputImage.fromBitmap(smallBmp, 0))
            .addOnSuccessListener { visionText ->
                var bestBox: Rect? = null
                var bestScore = 0
                var bestText = ""

                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        val t = line.text.replace(" ", "")
                        val box = line.boundingBox ?: continue
                        var score = 0
                        for (k in keys) {
                            if (t.contains(k)) score += k.length
                        }
                        if (score == 0) {
                            // Character-overlap fallback for OCR misreading 1-2 chars
                            var overlap = 0
                            for (ch in nick) {
                                if (t.contains(ch)) overlap++
                            }
                            if (nick.length >= 3 && overlap >= nick.length - 2 && overlap >= 3) {
                                score = overlap
                            }
                        }
                        if (score > bestScore && score >= 2) {
                            bestScore = score
                            bestBox = box
                            bestText = t
                        }
                    }
                }

                if (bestBox != null) {
                    val realCenterX = bestBox.centerX() / scale
                    val realNameTopY = bandTop + (bestBox.top / scale)
                    // Tank muzzle sits directly above the nickname label & HP bar
                    val tankCenterY = (realNameTopY - fullH * 0.065f).coerceAtLeast(fullH * 0.12f)
                    onTankDetected(realCenterX, tankCenterY, bestText)
                }
            }
            .addOnCompleteListener {
                smallBmp.recycle()
                processingTank = false
            }
    }

    private fun buildFuzzyKeys(nick: String): List<String> {
        val set = linkedSetOf<String>()
        if (nick.isNotEmpty()) set.add(nick)
        // Common homophone / typo variants for the user's nickname
        if (nick.contains("瓜保")) {
            set.add("你这瓜保熟吗")
            set.add("你这瓜保甜吗")
            set.add("你这瓜保")
            set.add("这瓜保熟")
            set.add("这瓜保甜")
            set.add("瓜保熟")
            set.add("瓜保甜")
            set.add("保熟吗")
            set.add("保甜吗")
            set.add("瓜保")
        } else if (nick.length >= 3) {
            set.add(nick.substring(0, 3))
            set.add(nick.substring(nick.length - 3))
        }
        return set.toList()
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
        box: Rect?,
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
            if (abs(rightMass - leftMass) > 10) {
                return if (rightMass > leftMass) 1.0 else -1.0
            }
            val mid = w / 2
            leftMass = 0
            rightMass = 0
            for (x in 0 until mid) leftMass += colCounts[x]
            for (x in mid until w) rightMass += colCounts[x]
            if (abs(rightMass - leftMass) > 15) {
                return if (rightMass > leftMass) 1.0 else -1.0
            }
        }
        return null
    }
}
