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
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Owns the MediaProjection -> VirtualDisplay -> ImageReader pipeline.
 * Frames are downscaled (long edge <= [MAX_LONG_EDGE]) and analysed on a background
 * thread a few times per second. Results are posted to the main thread.
 *
 * Purely visual: nothing is injected into the game and no input is automated.
 */
class ScreenCaptureManager(
    private val projection: MediaProjection,
    private val onFrame: (FrameAnalyzer.Result) -> Unit,
    private val onWindText: (text: String, glyphDir: Int) -> Unit,
    private val onStopped: () -> Unit
) {
    companion object {
        const val MAX_LONG_EDGE = 1100
    }

    private val thread = HandlerThread("tank-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val analyzer = FrameAnalyzer()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    @Volatile var capW = 0; private set
    @Volatile var capH = 0; private set

    private var pixels = IntArray(0)
    private var rowBuf = IntArray(0)
    private var lastAnalyze = 0L
    private var lastOcr = 0L
    @Volatile private var ocrBusy = false
    @Volatile private var released = false

    @Volatile var intervalMs = 150L
    @Volatile var ocrEnabled = true

    private val projCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            main.post { onStopped() }
        }
    }

    private fun capSize(realW: Int, realH: Int): Pair<Int, Int> {
        val long = max(realW, realH)
        val scale = if (long > MAX_LONG_EDGE) MAX_LONG_EDGE.toFloat() / long else 1f
        // even sizes are friendlier to some encoders / virtual displays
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

    /** Call when the device rotates (portrait <-> landscape). */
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
        val capLandscape = capW > capH
        val realLandscape = realW > realH
        return capLandscape != realLandscape
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd -> process(rd) }, handler)
        return r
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
            if (rowBuf.size < w) rowBuf = IntArray(w)
            for (y in 0 until h) {
                val pos = y * rowStridePx
                if (pos + w > ib.limit()) break
                ib.position(pos)
                ib.get(pixels, y * w, w)
            }

            val res = analyzer.analyze(pixels, w, h)
            // Faster cadence while aiming so the extended parabola tracks the drag smoothly; slower when idle to save battery.
            intervalMs = if (res.dim) 65L else 190L
            main.post { if (!released) onFrame(res) }

            if (ocrEnabled && !res.dim && !ocrBusy && now - lastOcr > 350) {
                lastOcr = now
                runWindOcr(w, h, res.windDir)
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
        val crop = Bitmap.createBitmap(argb, cw, ch, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(crop, cw * 5 / 2, ch * 5 / 2, true)
        ocrBusy = true
        try {
            recognizer.process(InputImage.fromBitmap(scaled, 0))
                .addOnSuccessListener { text ->
                    if (!released) onWindText(text.text, glyphDir)
                }
                .addOnCompleteListener { ocrBusy = false }
        } catch (_: Exception) {
            ocrBusy = false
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
        try { recognizer.close() } catch (_: Exception) {}
    }
}
