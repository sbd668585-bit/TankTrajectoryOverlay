package com.tankhelper.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * TankTrajectoryOverlay v3.0:
 * Combines pure-visual auto-assistance (calibrated on real 《坦克大决战》 captures)
 * with the lightweight manual dual-pin ballistic ruler.
 *
 * - Auto-locks self tank via fluorescent green downward arrow (▼)
 * - Auto-reads wind HUD (TIME-below ROI) using cyan chevron side vs digit centroid (handles "0 »")
 * - Auto-extends game's pink preview dots via RANSAC quadratic parabola fit
 * - Zero memory reading, zero process injection, zero auto-clicking
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.tankhelper.overlay.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "mp_result_code"
        const val EXTRA_RESULT_DATA = "mp_result_data"
        const val PREFS_NAME = "tank_overlay_prefs"
        const val KEY_MAX_RANGE = "max_range"
        const val KEY_WIND_FACTOR = "wind_factor"
        const val KEY_UNITS_PER_WIDTH = "units_per_width"
        const val KEY_SHOW_WIND_BOX = "show_wind_box"
        private const val CHANNEL_ID = "tank_overlay_channel"
        private const val NOTIF_ID = 1001
        private const val FRAME_INTERVAL_MS = 180L
        private const val WIND_OCR_INTERVAL_MS = 650L
    }

    private lateinit var wm: WindowManager
    private lateinit var canvasView: TrajectoryCanvasView
    private lateinit var tankPin: PinMarkerView
    private lateinit var targetPin: PinMarkerView
    private lateinit var tankPinLp: WindowManager.LayoutParams
    private lateinit var targetPinLp: WindowManager.LayoutParams
    private lateinit var controlRoot: LinearLayout
    private lateinit var controlLp: WindowManager.LayoutParams
    private lateinit var expandedBody: LinearLayout
    private lateinit var powerRow: LinearLayout

    // UI references
    private lateinit var headerTitle: TextView
    private lateinit var statusLine: TextView
    private lateinit var windLabel: TextView
    private lateinit var windSeek: SeekBar
    private lateinit var angleLabel: TextView
    private lateinit var angleSeek: SeekBar
    private lateinit var powerLabel: TextView
    private lateinit var powerSeek: SeekBar
    private lateinit var btnAutoVision: Button
    private lateinit var btnMode: Button
    private lateinit var btnLockPins: Button

    // Overlay state
    private var solveMode = true
    private var pinsLocked = false
    private var expanded = true
    private var autoVisionEnabled = false
    private var manualPinsVisible = true
    private var windScreen = 0.0
    private var angleDeg = 45.0
    private var manualPower = 70.0

    private var maxRange = 100.0
    private var windFactor = 0.035
    private var unitsPerScreenWidth = 100.0
    private var showDebugWindBox = false

    private var screenW = 1080
    private var screenH = 2400
    private var screenDpi = 420
    private var pinSizePx = 0

    // MediaProjection visual capture (pure screenshot, no injection)
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var visionThread: HandlerThread? = null
    private var visionHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val textRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var lastWindOcrMs = 0L
    private var windOcrInFlight = false
    private var visionActive = false
    private var lastArcHits = 0
    private var selfLocked = false
    private var captureW = 0
    private var captureH = 0

    private val captureTick = object : Runnable {
        override fun run() {
            if (!visionActive) return
            processLatestFrame()
            visionHandler?.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        loadPrefs()
        updateScreenSize()
        pinSizePx = (64 * resources.displayMetrics.density).roundToInt()

        startForegroundNotif(hasMediaProjection = false)
        setupCanvasOverlay()
        setupPinsOverlay()
        setupControlPanel()
        recalculateAndDraw()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        loadPrefs()
        updateScreenSize()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            // Android 14+ requires starting FGS with mediaProjection type BEFORE getMediaProjection()
            startForegroundNotif(hasMediaProjection = true)
            startMediaProjection(resultCode, resultData)
            autoVisionEnabled = true
            manualPinsVisible = false
            applyVisibilityState()
        }

        recalculateAndDraw()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenW
        val oldH = screenH
        updateScreenSize()

        if (oldW > 0 && oldH > 0 && (oldW != screenW || oldH != screenH)) {
            val tankRelX = (tankPinLp.x + pinSizePx / 2f) / oldW.toFloat()
            val tankRelY = (tankPinLp.y + pinSizePx / 2f) / oldH.toFloat()
            val targetRelX = (targetPinLp.x + pinSizePx / 2f) / oldW.toFloat()
            val targetRelY = (targetPinLp.y + pinSizePx / 2f) / oldH.toFloat()

            tankPinLp.x = (tankRelX.coerceIn(0.08f, 0.92f) * screenW - pinSizePx / 2f).roundToInt()
            tankPinLp.y = (tankRelY.coerceIn(0.18f, 0.85f) * screenH - pinSizePx / 2f).roundToInt()
            targetPinLp.x = (targetRelX.coerceIn(0.08f, 0.92f) * screenW - pinSizePx / 2f).roundToInt()
            targetPinLp.y = (targetRelY.coerceIn(0.18f, 0.85f) * screenH - pinSizePx / 2f).roundToInt()

            controlLp.x = controlLp.x.coerceIn(0, (screenW - dp(120)).coerceAtLeast(0))
            controlLp.y = controlLp.y.coerceIn(0, (screenH - dp(60)).coerceAtLeast(0))

            safeUpdateView(tankPin, tankPinLp)
            safeUpdateView(targetPin, targetPinLp)
            safeUpdateView(controlRoot, controlLp)

            // Recreate virtual display for new landscape/portrait dimensions
            if (mediaProjection != null) {
                recreateVirtualDisplay()
            }
        }
        recalculateAndDraw()
    }

    override fun onDestroy() {
        stopMediaProjection()
        runCatching { textRecognizer.close() }
        safeRemoveView(controlRoot)
        safeRemoveView(targetPin)
        safeRemoveView(tankPin)
        safeRemoveView(canvasView)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        stopMediaProjection()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data) ?: return
        mediaProjection = mp

        if (visionThread == null) {
            visionThread = HandlerThread("TankVisionThread").apply { start() }
            visionHandler = Handler(visionThread!!.looper)
        }

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    visionActive = false
                    autoVisionEnabled = false
                    manualPinsVisible = true
                    applyVisibilityState()
                    recalculateAndDraw()
                }
            }
        }, visionHandler)

        recreateVirtualDisplay()
        visionActive = true
        visionHandler?.removeCallbacks(captureTick)
        visionHandler?.postDelayed(captureTick, 250L)
    }

    private fun recreateVirtualDisplay() {
        val mp = mediaProjection ?: return
        updateScreenSize()
        captureW = screenW.coerceAtLeast(320)
        captureH = screenH.coerceAtLeast(240)

        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "TankTrajectoryVision",
            captureW,
            captureH,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            visionHandler
        )
    }

    private fun stopMediaProjection() {
        visionActive = false
        visionHandler?.removeCallbacks(captureTick)
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { visionThread?.quitSafely() }
        visionThread = null
        visionHandler = null
    }

    private fun processLatestFrame() {
        if (!autoVisionEnabled) return
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        var fullBmp: Bitmap? = null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedW = image.width + rowPadding / pixelStride
            val rawBmp = Bitmap.createBitmap(paddedW, image.height, Bitmap.Config.ARGB_8888)
            rawBmp.copyPixelsFromBuffer(buffer)
            fullBmp = if (paddedW != image.width) {
                val cropped = Bitmap.createBitmap(rawBmp, 0, 0, image.width, image.height)
                rawBmp.recycle()
                cropped
            } else {
                rawBmp
            }
        } catch (_: Throwable) {
            fullBmp?.recycle()
            return
        } finally {
            image.close()
        }

        val bmp = fullBmp ?: return
        val now = System.currentTimeMillis()
        val doWind = !windOcrInFlight && (now - lastWindOcrMs >= WIND_OCR_INTERVAL_MS)
        if (doWind) lastWindOcrMs = now

        val result = try {
            ScreenVisionAnalyzer.analyze(bmp, runWindCrop = doWind)
        } catch (_: Throwable) {
            bmp.recycle()
            return
        }

        val windSample = result.windSample
        if (windSample != null && windSample.found && windSample.cropBitmap != null) {
            windOcrInFlight = true
            val crop = windSample.cropBitmap
            val arrowDir = windSample.arrowDir
            val input = InputImage.fromBitmap(crop, 0)
            textRecognizer.process(input)
                .addOnSuccessListener { visionText ->
                    val parsed = ScreenVisionAnalyzer.parseWindValue(visionText.text, arrowDir)
                    if (parsed != null) {
                        mainHandler.post {
                            windScreen = parsed.coerceIn(-10.0, 10.0)
                            windSeek.progress = ((windScreen + 10.0) * 10.0).roundToInt().coerceIn(0, 200)
                            recalculateAndDraw()
                        }
                    }
                }
                .addOnCompleteListener {
                    windOcrInFlight = false
                    crop.recycle()
                }
        } else {
            windSample?.cropBitmap?.recycle()
        }

        bmp.recycle()

        mainHandler.post {
            selfLocked = result.selfArrow != null
            lastArcHits = result.fittedArc?.inliers?.size ?: 0
            canvasView.autoSelfArrow = result.selfArrow
            canvasView.autoFittedArc = result.fittedArc
            canvasView.autoWindLabel = formatWindShort(windScreen)
            if (result.selfArrow != null) {
                val targetX = (result.selfArrow.tankNormX * screenW - pinSizePx / 2f).roundToInt()
                val targetY = (result.selfArrow.tankNormY * screenH - pinSizePx / 2f).roundToInt()
                tankPinLp.x = targetX.coerceIn(0, (screenW - pinSizePx).coerceAtLeast(0))
                tankPinLp.y = targetY.coerceIn(0, (screenH - pinSizePx).coerceAtLeast(0))
                if (manualPinsVisible && !pinsLocked) {
                    safeUpdateView(tankPin, tankPinLp)
                }
            }
            updateStatusText()
            canvasView.invalidate()
        }
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        maxRange = prefs.getFloat(KEY_MAX_RANGE, 100f).toDouble()
        windFactor = prefs.getFloat(KEY_WIND_FACTOR, 0.035f).toDouble()
        unitsPerScreenWidth = prefs.getFloat(KEY_UNITS_PER_WIDTH, 100f).toDouble()
        showDebugWindBox = prefs.getBoolean(KEY_SHOW_WIND_BOX, false)
    }

    private fun updateScreenSize() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels.coerceAtLeast(320)
        screenH = dm.heightPixels.coerceAtLeast(320)
        screenDpi = dm.densityDpi.coerceAtLeast(160)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun safeUpdateView(v: View, lp: WindowManager.LayoutParams) {
        try {
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        } catch (_: Throwable) {
        }
    }

    private fun safeRemoveView(v: View) {
        try {
            if (v.isAttachedToWindow) wm.removeView(v)
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundNotif(hasMediaProjection: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "弹道悬浮尺",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val stopIntent = Intent(this, OverlayService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("弹道悬浮尺 v3.0 运行中")
            .setContentText(if (hasMediaProjection) "纯视觉自动续线 + 风力识别已启用" else "手动悬浮尺模式")
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stopPi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (hasMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIF_ID, notif, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (hasMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            if (type != 0) startForeground(NOTIF_ID, notif, type) else startForeground(NOTIF_ID, notif)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun setupCanvasOverlay() {
        canvasView = TrajectoryCanvasView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(canvasView, lp)
    }

    private fun createPinLp(initX: Int, initY: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            pinSizePx,
            pinSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun attachPinDrag(view: View, lp: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val nx = startX + (ev.rawX - downRawX).roundToInt()
                    val ny = startY + (ev.rawY - downRawY).roundToInt()
                    lp.x = nx.coerceIn(-pinSizePx / 2, (screenW - pinSizePx / 2).coerceAtLeast(0))
                    lp.y = ny.coerceIn(-pinSizePx / 2, (screenH - pinSizePx / 2).coerceAtLeast(0))
                    safeUpdateView(view, lp)
                    recalculateAndDraw()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupPinsOverlay() {
        tankPin = PinMarkerView(this, Color.parseColor("#FF06B6D4"), "我方")
        targetPin = PinMarkerView(this, Color.parseColor("#FFEF4444"), "敌方")

        tankPinLp = createPinLp((screenW * 0.28f - pinSizePx / 2f).roundToInt(), (screenH * 0.62f - pinSizePx / 2f).roundToInt())
        targetPinLp = createPinLp((screenW * 0.72f - pinSizePx / 2f).roundToInt(), (screenH * 0.62f - pinSizePx / 2f).roundToInt())

        attachPinDrag(tankPin, tankPinLp)
        attachPinDrag(targetPin, targetPinLp)

        wm.addView(tankPin, tankPinLp)
        wm.addView(targetPin, targetPinLp)
    }

    private fun resetPinPositions() {
        tankPinLp.x = (screenW * 0.28f - pinSizePx / 2f).roundToInt()
        tankPinLp.y = (screenH * 0.62f - pinSizePx / 2f).roundToInt()
        targetPinLp.x = (screenW * 0.72f - pinSizePx / 2f).roundToInt()
        targetPinLp.y = (screenH * 0.62f - pinSizePx / 2f).roundToInt()
        safeUpdateView(tankPin, tankPinLp)
        safeUpdateView(targetPin, targetPinLp)
        recalculateAndDraw()
    }

    private fun applyVisibilityState() {
        canvasView.autoVisionEnabled = autoVisionEnabled
        canvasView.showManualPins = manualPinsVisible
        canvasView.showDebugWindBox = showDebugWindBox

        val pinVis = if (manualPinsVisible && !pinsLocked) View.VISIBLE else View.GONE
        tankPin.visibility = pinVis
        targetPin.visibility = pinVis

        btnAutoVision.text = if (autoVisionEnabled) "自动:开" else "自动:关"
        btnAutoVision.background = chipBg(Color.parseColor(if (autoVisionEnabled) "#FF16A34A" else "#FF475569"))
        updateStatusText()
        canvasView.invalidate()
    }

    private fun chipBg(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(6).toFloat()
    }

    private fun makeChipButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10f
            setTextColor(Color.WHITE)
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = chipBg(bgColor)
            setOnClickListener { onClick() }
        }
    }

    private fun btnLp(weight: Float): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
            setMargins(dp(1), 0, dp(1), 0)
        }
    }

    private fun setupControlPanel() {
        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#DD0F172A"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#5522D3EE"))
        }

        controlRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // Draggable header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerTitle = TextView(this).apply {
            text = "弹道悬浮尺 v3.0"
            setTextColor(Color.parseColor("#FF22D3EE"))
            textSize = 12f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnToggle = makeChipButton("收起", Color.parseColor("#FF334155")) {
            expanded = !expanded
            expandedBody.visibility = if (expanded) View.VISIBLE else View.GONE
            (it as? Button)?.text = if (expanded) "收起" else "展开"
        }
        header.addView(headerTitle)
        header.addView(btnToggle)

        var downX = 0f
        var downY = 0f
        var sX = 0
        var sY = 0
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; sX = controlLp.x; sY = controlLp.y; true
                }
                MotionEvent.ACTION_MOVE -> {
                    controlLp.x = (sX + (ev.rawX - downX).roundToInt()).coerceIn(0, (screenW - dp(100)).coerceAtLeast(0))
                    controlLp.y = (sY + (ev.rawY - downY).roundToInt()).coerceIn(0, (screenH - dp(40)).coerceAtLeast(0))
                    safeUpdateView(controlRoot, controlLp)
                    true
                }
                else -> false
            }
        }
        controlRoot.addView(header)

        expandedBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }

        statusLine = TextView(this).apply {
            text = "视觉待命（未授予录屏权限时可用手动标尺）"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 10f
            setPadding(0, 0, 0, dp(4))
        }
        expandedBody.addView(statusLine)

        // Vision toggle row
        val visionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnAutoVision = makeChipButton("自动:关", Color.parseColor("#FF475569")) {
            if (mediaProjection == null) {
                statusLine.text = "请在 App 主界面点「2. 启动自动视觉」授权录屏"
                return@makeChipButton
            }
            autoVisionEnabled = !autoVisionEnabled
            manualPinsVisible = !autoVisionEnabled
            applyVisibilityState()
            recalculateAndDraw()
        }
        val btnToggleManual = makeChipButton("标尺", Color.parseColor("#FF0E7490")) {
            manualPinsVisible = !manualPinsVisible
            applyVisibilityState()
            recalculateAndDraw()
        }
        val btnWindBox = makeChipButton("风区框", Color.parseColor("#FF334155")) {
            showDebugWindBox = !showDebugWindBox
            applyVisibilityState()
        }
        visionRow.addView(btnAutoVision, btnLp(1.1f))
        visionRow.addView(btnToggleManual, btnLp(0.8f))
        visionRow.addView(btnWindBox, btnLp(0.9f))
        expandedBody.addView(visionRow)

        // Wind controls
        windLabel = TextView(this).apply {
            text = "风速: 无风 0.0"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
        }
        expandedBody.addView(windLabel)

        windSeek = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        windScreen = (progress - 100) / 10.0
                        recalculateAndDraw()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        expandedBody.addView(windSeek)

        val windChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(-2.0 to "-2", -1.0 to "-1", -0.5 to "-.5", 0.0 to "归0", 0.5 to "+.5", 1.0 to "+1", 2.0 to "+2").forEach { (delta, label) ->
            windChips.addView(makeChipButton(label, Color.parseColor("#FF334155")) {
                windScreen = if (delta == 0.0) 0.0 else (windScreen + delta).coerceIn(-10.0, 10.0)
                windSeek.progress = ((windScreen + 10.0) * 10.0).roundToInt()
                recalculateAndDraw()
            }, btnLp(1f))
        }
        expandedBody.addView(windChips)

        // Angle controls
        angleLabel = TextView(this).apply {
            text = "仰角: 45°"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
        }
        expandedBody.addView(angleLabel)

        angleSeek = SeekBar(this).apply {
            max = 88
            progress = 44
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        angleDeg = (progress + 1).toDouble()
                        recalculateAndDraw()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        expandedBody.addView(angleSeek)

        // Forward-sim manual power row
        powerRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        powerLabel = TextView(this).apply {
            text = "力度: 70"
            setTextColor(Color.WHITE)
            textSize = 11f
        }
        powerSeek = SeekBar(this).apply {
            max = 100
            progress = 70
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        manualPower = progress.toDouble().coerceAtLeast(1.0)
                        recalculateAndDraw()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        powerRow.addView(powerLabel)
        powerRow.addView(powerSeek)
        expandedBody.addView(powerRow)

        // Action row
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, 0)
        }
        btnMode = makeChipButton("反算", Color.parseColor("#FF0284C7")) {
            solveMode = !solveMode
            btnMode.text = if (solveMode) "反算" else "正算"
            powerRow.visibility = if (solveMode) View.GONE else View.VISIBLE
            recalculateAndDraw()
        }
        val btnReset = makeChipButton("复位", Color.parseColor("#FF475569")) {
            resetPinPositions()
        }
        btnLockPins = makeChipButton("锁定标点", Color.parseColor("#FF2563EB")) {
            pinsLocked = !pinsLocked
            btnLockPins.text = if (pinsLocked) "解锁标点" else "锁定标点"
            canvasView.markersLocked = pinsLocked
            applyVisibilityState()
        }
        val btnClose = makeChipButton("关闭", Color.parseColor("#FFDC2626")) {
            stopSelf()
        }
        actionRow.addView(btnMode, btnLp(0.75f))
        actionRow.addView(btnReset, btnLp(0.75f))
        actionRow.addView(btnLockPins, btnLp(1.1f))
        actionRow.addView(btnClose, btnLp(0.75f))
        expandedBody.addView(actionRow)

        controlRoot.addView(expandedBody)

        controlLp = WindowManager.LayoutParams(
            dp(236),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(42)
        }
        wm.addView(controlRoot, controlLp)
    }

    private fun formatWindShort(w: Double): String = when {
        abs(w) < 0.05 -> "无风 0"
        w > 0 -> "风→${String.format("%.1f", w)}"
        else -> "风←${String.format("%.1f", abs(w))}"
    }

    private fun updateStatusText() {
        statusLine.text = if (autoVisionEnabled) {
            val selfTxt = if (selfLocked) "我方:已锁▼" else "我方:搜寻中"
            val arcTxt = if (lastArcHits >= 5) "虚线:${lastArcHits}点" else "虚线:等待瞄准"
            "$selfTxt | $arcTxt | ${formatWindShort(windScreen)}"
        } else {
            "手动标尺模式 | ${formatWindShort(windScreen)}"
        }
    }

    private fun recalculateAndDraw() {
        updateScreenSize()

        val canvasLoc = IntArray(2)
        val tankLoc = IntArray(2)
        val targetLoc = IntArray(2)
        canvasView.getLocationOnScreen(canvasLoc)
        tankPin.getLocationOnScreen(tankLoc)
        targetPin.getLocationOnScreen(targetLoc)

        val tankCx: Float
        val tankCy: Float
        val targetCx: Float
        val targetCy: Float

        if (tankPin.visibility == View.VISIBLE && tankPin.width > 0 && targetPin.width > 0) {
            tankCx = (tankLoc[0] + tankPin.width / 2f) - canvasLoc[0]
            tankCy = (tankLoc[1] + tankPin.height / 2f) - canvasLoc[1]
            targetCx = (targetLoc[0] + targetPin.width / 2f) - canvasLoc[0]
            targetCy = (targetLoc[1] + targetPin.height / 2f) - canvasLoc[1]
        } else {
            tankCx = (tankPinLp.x + pinSizePx / 2f) - canvasLoc[0]
            tankCy = (tankPinLp.y + pinSizePx / 2f) - canvasLoc[1]
            targetCx = (targetPinLp.x + pinSizePx / 2f) - canvasLoc[0]
            targetCy = (targetPinLp.y + pinSizePx / 2f) - canvasLoc[1]
        }

        val pxPerUnit = (screenW.toFloat() / unitsPerScreenWidth.toFloat()).coerceAtLeast(1f)
        val targetSignedX = (targetCx - tankCx) / pxPerUnit
        val targetElev = (tankCy - targetCy) / pxPerUnit
        val dir = if (targetSignedX >= 0.0) 1.0 else -1.0

        val cfg = BallisticSolver.Config(maxRange = maxRange, windFactor = windFactor)

        windLabel.text = "风速: ${formatWindShort(windScreen)}"
        angleLabel.text = "仰角: ${angleDeg.roundToInt()}°"
        powerLabel.text = "力度: ${manualPower.roundToInt()}"

        val mainShot: BallisticSolver.Shot?
        val refShot: BallisticSolver.Shot?
        val readout: String

        if (solveMode) {
            val solved = BallisticSolver.solvePower(cfg, angleDeg, targetSignedX.toDouble(), targetElev.toDouble(), windScreen)
            val solvedZero = BallisticSolver.solvePower(cfg, angleDeg, targetSignedX.toDouble(), targetElev.toDouble(), 0.0)
            mainShot = solved.shot
            refShot = solvedZero.shot
            readout = when {
                !solved.ok -> "无法命中"
                solved.overLimit -> "超限 ${String.format("%.0f", solved.power)}力"
                else -> "力度 ${String.format("%.1f", solved.power)}"
            }
            headerTitle.text = if (autoVisionEnabled) {
                "v3.0 自动 | ${formatWindShort(windScreen)}"
            } else {
                "${angleDeg.roundToInt()}° · $readout"
            }
        } else {
            mainShot = BallisticSolver.simulate(cfg, angleDeg, manualPower, windScreen, targetElev.toDouble(), dir)
            refShot = BallisticSolver.simulate(cfg, angleDeg, manualPower, 0.0, targetElev.toDouble(), dir)
            readout = "正算 ${manualPower.roundToInt()}力"
            headerTitle.text = "${angleDeg.roundToInt()}° · $readout"
        }

        canvasView.tankX = tankCx
        canvasView.tankY = tankCy
        canvasView.targetX = targetCx
        canvasView.targetY = targetCy
        canvasView.pxPerUnit = pxPerUnit
        canvasView.windScreen = windScreen
        canvasView.autoWindLabel = formatWindShort(windScreen)
        canvasView.mainShot = mainShot
        canvasView.refShot = refShot
        canvasView.recommendedPowerText = readout
        canvasView.markersLocked = pinsLocked
        updateStatusText()
        canvasView.invalidate()
    }
}
