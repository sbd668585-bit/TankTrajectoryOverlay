package com.tankhelper.overlay

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Owns the MediaProjection -> VirtualDisplay -> ImageReader pipeline.
 *
 * Uses bundled on-device ML Kit OCR (works offline, no Play Services required):
 *  - Latin OCR for fast top-center wind numbers
 *  - Chinese OCR for:
 *      1) Exact "取消瞄准" button text confirmation (eliminates brown-cloud false triggers)
 *      2) Exact self-character nickname localization (locks directly onto YOUR tank!)
 */
class ScreenCaptureManager(
    private val projection: MediaProjection,
    private val onFrame: (FrameAnalyzer.Result) -> Unit,
    private val onWindText: (text: String, glyphDir: Int) -> Unit,
    private val onCancelAimText: (confirmed: Boolean) -> Unit,
    private val onSelfNameFound: (cx: Float, cy: Float, frameW: Int, frameH: Int) -> Unit,
    private val onStopped: () -> Unit
) {
    companion object {
        const val MAX_LONG_EDGE = 1100
    }

    private val thread = HandlerThread("tank-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val analyzer = FrameAnalyzer()
    private val latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val chineseRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    @Volatile var capW = 0; private set
    @Volatile var capH = 0; private set

    private var pixels = IntArray(0)
    private var lastAnalyze = 0L
    private var lastOcr = 0L
    private var lastCancelOcr = 0L
    private var lastNameOcr = 0L
    @Volatile private var ocrBusy = false
    @Volatile private var cancelOcrBusy = false
    @Volatile private var nameOcrBusy = false
    @Volatile private var released = false

    @Volatile var intervalMs = 150L
    @Volatile var ocrEnabled = true
    @Volatile var selfNickname = "你这瓜保熟吗"
    @Volatile private var knownSelfX = -1f
    @Volatile private var knownSelfY = -1f
    @Volatile private var knownSelfAt = 0L

    private val projCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            main.post { onStopped() }
        }
    }

    private fun capSize(realW: Int, realH: Int): Pair<Int, Int> {
        val long = max(realW, realH)
        val scale = if (long > MAX_LONG_EDGE) MAX_LONG_EDGE.toFloat() / long else 1f
        val w = ((realW * scale).roundToInt() / 2) * 2
        val h = ((realH * scale).roundToInt() / 2) * 2
        return Pair(w.coerceAtLeast(64), h.coerceAtLeast(64))
    }

    fun start(realW: Int, realH: Int, dpi: Int) {
        projection.registerCallback(projCallback, main)
        val (w, h) = capSize(realW, realH)
        capW = w; capH = h
        val r = newReader(w, h)
        reader = r
        display = projection.createVirtualDisplay(
            "tank-overlay-capture", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, handler
        )
    }

    fun resize(realW: Int, realH: Int, dpi: Int) {
        handler.post {
            if (released) return@post
            val (w, h) = capSize(realW, realH)
            if (w == capW && h == capH) return@post
            val nr = newReader(w, h)
            val vd = display ?: return@post
            try {
                vd.resize(w, h, dpi)
                vd.surface = nr.surface
            } catch (_: Exception) {
                nr.close()
                return@post
            }
            val old = reader
            reader = nr
            capW = w; capH = h
            try { old?.close() } catch (_: Exception) {}
        }
    }

    fun needsResizeFor(realW: Int, realH: Int): Boolean {
        if (capW == 0 || capH == 0) return false
        return (capW > capH) != (realW > realH)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd -> process(rd) }, handler)
        return r
    }

    private fun cropBitmap(w: Int, h: Int, x0: Int, y0: Int, cw: Int, ch: Int): Bitmap {
        val argb = IntArray(cw * ch)
        for (y in 0 until ch) {
            val src = (y0 + y) * w + x0
            val dst = y * cw
            for (x in 0 until cw) {
                val p = pixels[src + x]
                val r = p and 0xFF
                val g = (p shr 8) and 0xFF
                val b = (p shr 16) and 0xFF
                argb[dst + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(argb, cw, ch, Bitmap.Config.ARGB_8888)
    }

    private fun process(rd: ImageReader) {
        val img = try { rd.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            if (released || rd !== reader) return
            val now = SystemClock.uptimeMillis()
            if (now - lastAnalyze < intervalMs) return
            lastAnalyze = now

            val w = img.width
            val h = img.height
            val plane = img.planes[0]
            val rowStridePx = plane.rowStride / plane.pixelStride
            val ib = plane.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            if (pixels.size != w * h) pixels = IntArray(w * h)
            for (y in 0 until h) {
                val pos = y * rowStridePx
                if (pos + w > ib.limit()) break
                ib.position(pos)
                ib.get(pixels, y * w, w)
            }

            val selfFresh = knownSelfX >= 0f && (now - knownSelfAt) < 6000L
            val sxArg = if (selfFresh) knownSelfX else -1f
            val syArg = if (selfFresh) knownSelfY else -1f
            val res = analyzer.analyze(pixels, w, h, sxArg, syArg)
            intervalMs = if (res.dim) 65L else 190L
            main.post { if (!released) onFrame(res) }

            // 1. Confirm "取消瞄准" text strictly on candidate dimmed frames (blocks brown clouds!)
            if (res.dim && !cancelOcrBusy && now - lastCancelOcr > 300) {
                lastCancelOcr = now
                runCancelAimOcr(w, h)
            } else if (!res.dim) {
                main.post { if (!released) onCancelAimText(false) }
            }

            // 2. Fast wind OCR in non-aiming frames
            if (ocrEnabled && !res.dim && !ocrBusy && now - lastOcr > 350) {
                lastOcr = now
                runWindOcr(w, h, res.windDir)
            }

            // 3. Locate player's own tank directly by their Chinese nickname (every ~1.2s)
            val nick = selfNickname.trim()
            if (nick.isNotEmpty() && !nameOcrBusy && now - lastNameOcr > 1200) {
                lastNameOcr = now
                runSelfNameOcr(w, h, nick)
            }
        } catch (_: Exception) {
        } finally {
            try { img.close() } catch (_: Exception) {}
        }
    }

    private fun runWindOcr(w: Int, h: Int, glyphDir: Int) {
        val x0 = (w * FrameAnalyzer.WIND_X0).toInt()
        val y0 = (h * FrameAnalyzer.WIND_Y0).toInt()
        val cw = (w * (FrameAnalyzer.WIND_X1 - FrameAnalyzer.WIND_X0)).toInt().coerceAtLeast(8)
        val ch = (h * (FrameAnalyzer.WIND_Y1 - FrameAnalyzer.WIND_Y0)).toInt().coerceAtLeast(8)
        val crop = cropBitmap(w, h, x0, y0, cw, ch)
        val scaled = Bitmap.createScaledBitmap(crop, cw * 5 / 2, ch * 5 / 2, true)
        ocrBusy = true
        try {
            latinRecognizer.process(InputImage.fromBitmap(scaled, 0))
                .addOnSuccessListener { text ->
                    if (!released) onWindText(text.text, glyphDir)
                }
                .addOnCompleteListener { ocrBusy = false }
        } catch (_: Exception) {
            ocrBusy = false
        }
    }

    private fun runCancelAimOcr(w: Int, h: Int) {
        val x0 = (w * 0.89f).toInt().coerceIn(0, w - 8)
        val y0 = (h * 0.21f).toInt().coerceIn(0, h - 8)
        val cw = (w * 0.11f).toInt().coerceIn(8, w - x0)
        val ch = (h * 0.17f).toInt().coerceIn(8, h - y0)
        val crop = cropBitmap(w, h, x0, y0, cw, ch)
        val scaled = Bitmap.createScaledBitmap(crop, cw * 2, ch * 2, true)
        cancelOcrBusy = true
        try {
            chineseRecognizer.process(InputImage.fromBitmap(scaled, 0))
                .addOnSuccessListener { text ->
                    if (released) return@addOnSuccessListener
                    val t = text.text.replace("\\s".toRegex(), "")
                    val hits = "取消瞄准".count { it in t }
                    onCancelAimText(hits >= 2 || "取消" in t || "瞄准" in t)
                }
                .addOnCompleteListener { cancelOcrBusy = false }
        } catch (_: Exception) {
            cancelOcrBusy = false
        }
    }

    private fun runSelfNameOcr(w: Int, h: Int, nick: String) {
        // Scan main battlefield band (skip top HUD & bottom skill bar)
        val x0 = (w * 0.02f).toInt().coerceIn(0, w - 8)
        val y0 = (h * 0.20f).toInt().coerceIn(0, h - 8)
        val cw = (w * 0.96f).toInt().coerceIn(8, w - x0)
        val ch = (h * 0.68f).toInt().coerceIn(8, h - y0)
        val crop = cropBitmap(w, h, x0, y0, cw, ch)
        // Build short match key so even 1 OCR-confused char still locks cleanly
        val key = if (nick.length >= 4) nick.substring(1, nick.length - 1) else nick
        nameOcrBusy = true
        try {
            chineseRecognizer.process(InputImage.fromBitmap(crop, 0))
                .addOnSuccessListener { result ->
                    if (released) return@addOnSuccessListener
                    for (block in result.textBlocks) {
                        for (line in block.lines) {
                            val clean = line.text.replace("\\s".toRegex(), "")
                            if (nick in clean || (key.length >= 2 && key in clean)) {
                                val box = line.boundingBox ?: continue
                                // Tank body sits just above its name label
                                val cx = x0 + box.exactCenterX()
                                val cy = y0 + box.top - h * 0.055f
                                knownSelfX = cx
                                knownSelfY = cy
                                knownSelfAt = SystemClock.uptimeMillis()
                                onSelfNameFound(cx, cy, w, h)
                                return@addOnSuccessListener
                            }
                        }
                    }
                }
                .addOnCompleteListener { nameOcrBusy = false }
        } catch (_: Exception) {
            nameOcrBusy = false
        }
    }

    fun release() {
        if (released) return
        released = true
        try { projection.unregisterCallback(projCallback) } catch (_: Exception) {}
        handler.post {
            try { display?.release() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            display = null
            reader = null
            thread.quitSafely()
        }
        try { projection.stop() } catch (_: Exception) {}
        try { latinRecognizer.close() } catch (_: Exception) {}
        try { chineseRecognizer.close() } catch (_: Exception) {}
    }
}
