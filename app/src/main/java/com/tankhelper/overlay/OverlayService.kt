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
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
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
import kotlin.math.abs
import kotlin.math.roundToInt

class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.tankhelper.overlay.ACTION_STOP"
        const val ACTION_START_PROJECTION = "com.tankhelper.overlay.ACTION_START_PROJECTION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        const val PREFS_NAME = "tank_overlay_prefs"
        const val KEY_MAX_RANGE = "max_range"
        const val KEY_WIND_FACTOR = "wind_factor"
        const val KEY_UNITS_PER_WIDTH = "units_per_width"
        const val KEY_NICKNAME = "player_nickname"
        private const val CHANNEL_ID = "tank_overlay_channel"
        private const val NOTIF_ID = 1001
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

    private var windDetector: WindDetector? = null
    private var autoWindStatus = "手动"
    private var autoTrackTank = true
    private var tankTrackStatus = ""
    private var playerNickname = "你这瓜保甜吗"
    private val watchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val prevW = screenW
            val prevH = screenH
            updateScreenSize()
            if (prevW != screenW || prevH != screenH) {
                windDetector?.updateSize(screenW, screenH, densityDpi)
                recalculateAndDraw()
            } else if (windDetector?.isActive == true) {
                // Ensure VirtualDisplay is sized to current display even if orientation changed before start
                windDetector?.updateSize(screenW, screenH, densityDpi)
            }
            watchdogHandler.postDelayed(this, 1000L)
        }
    }

    // UI references
    private lateinit var headerTitle: TextView
    private lateinit var windLabel: TextView
    private lateinit var windSeek: SeekBar
    private lateinit var angleLabel: TextView
    private lateinit var angleSeek: SeekBar
    private lateinit var powerLabel: TextView
    private lateinit var powerSeek: SeekBar
    private lateinit var btnMode: Button
    private lateinit var btnLockPins: Button
    private lateinit var btnAutoTank: Button

    // Overlay state
    private var solveMode = true // true = inverse solve power from pins; false = forward predict
    private var pinsLocked = false
    private var expanded = true
    private var windScreen = 0.0
    private var angleDeg = 45.0
    private var manualPower = 70.0

    private var maxRange = 100.0
    private var windFactor = 0.035
    private var unitsPerScreenWidth = 100.0

    private var screenW = 1080
    private var screenH = 2400
    private var densityDpi = 420
    private var pinSizePx = 0

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        loadPrefs()
        updateScreenSize()
        pinSizePx = (64 * resources.displayMetrics.density).roundToInt()

        startForegroundNotif(withMediaProjection = false)
        setupCanvasOverlay()
        setupPinsOverlay()
        setupControlPanel()

        windDetector = WindDetector(
            context = this,
            onWindDetected = { signedWind, status ->
                autoWindStatus = status
                if (signedWind != null) {
                    windScreen = signedWind.coerceIn(-15.0, 15.0)
                    windSeek.progress = (windScreen.coerceIn(-10.0, 10.0) * 10.0 + 100.0).roundToInt()
                }
                recalculateAndDraw()
            },
            onTankDetected = { cx, cy, _ ->
                if (!autoTrackTank) return@WindDetector
                updateScreenSize()
                val newX = (cx - pinSizePx / 2f).roundToInt().coerceIn(-pinSizePx / 2, screenW - pinSizePx / 2)
                val newY = (cy - pinSizePx / 2f).roundToInt().coerceIn(-pinSizePx / 2, screenH - pinSizePx / 2)
                if (abs(newX - tankPinLp.x) > 4 || abs(newY - tankPinLp.y) > 4) {
                    tankPinLp.x = newX
                    tankPinLp.y = newY
                    try {
                        if (tankPin.isAttachedToWindow) wm.updateViewLayout(tankPin, tankPinLp)
                    } catch (_: Exception) {}
                }
                tankTrackStatus = "·已锁"
                recalculateAndDraw()
            }
        ).apply {
            targetNickname = playerNickname
            autoTrackTank = this@OverlayService.autoTrackTank
        }

        watchdogHandler.postDelayed(watchdogRunnable, 1000L)
        recalculateAndDraw()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        loadPrefs()
        updateScreenSize()

        if (intent?.action == ACTION_START_PROJECTION) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (resultCode == Activity.RESULT_OK && data != null) {
                try {
                    // Promote foreground service type before calling getMediaProjection on Android 14+
                    startForegroundNotif(withMediaProjection = true)
                    val ok = windDetector?.start(resultCode, data, screenW, screenH, densityDpi) ?: false
                    if (ok) {
                        canvasView.showWindRoiBox = true
                    }
                } catch (e: Exception) {
                    autoWindStatus = "权限异常:${e.javaClass.simpleName}"
                }
            } else {
                autoWindStatus = "未授权录屏"
            }
        }

        recalculateAndDraw()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenW
        val oldH = screenH
        updateScreenSize()

        // Proportionally reposition pins & control panel on portrait <-> landscape switch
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

            try {
                if (tankPin.isAttachedToWindow) wm.updateViewLayout(tankPin, tankPinLp)
                if (targetPin.isAttachedToWindow) wm.updateViewLayout(targetPin, targetPinLp)
                if (controlRoot.isAttachedToWindow) wm.updateViewLayout(controlRoot, controlLp)
            } catch (_: Exception) {}

            windDetector?.updateSize(screenW, screenH, densityDpi)
            recalculateAndDraw()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watchdogHandler.removeCallbacks(watchdogRunnable)
        windDetector?.stop()
        safeRemove(canvasView)
        safeRemove(tankPin)
        safeRemove(targetPin)
        safeRemove(controlRoot)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        maxRange = prefs.getFloat(KEY_MAX_RANGE, 100f).toDouble()
        windFactor = prefs.getFloat(KEY_WIND_FACTOR, 0.035f).toDouble()
        unitsPerScreenWidth = prefs.getFloat(KEY_UNITS_PER_WIDTH, 100f).toDouble()
        playerNickname = prefs.getString(KEY_NICKNAME, "你这瓜保甜吗")?.trim().orEmpty().ifEmpty { "你这瓜保甜吗" }
        windDetector?.targetNickname = playerNickname
    }

    /**
     * Always reads the LIVE display dimensions so landscape orientation immediately
     * unlocks full-screen dragging from left edge to right edge.
     */
    private fun updateScreenSize() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels.coerceAtLeast(320)
        screenH = dm.heightPixels.coerceAtLeast(320)
        densityDpi = dm.densityDpi.coerceAtLeast(160)
    }

    private fun safeRemove(view: View) {
        try {
            if (view.isAttachedToWindow) wm.removeView(view)
        } catch (_: Exception) {}
    }

    private fun startForegroundNotif(withMediaProjection: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(if (withMediaProjection) "自动风速识别已开启" else getString(R.string.notif_text))
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notif_stop), stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            startForeground(NOTIF_ID, notif, fgsType)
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(canvasView, lp)
    }

    private fun makePinLp(centerX: Int, centerY: Int): WindowManager.LayoutParams {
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = centerX - pinSizePx / 2
            y = centerY - pinSizePx / 2
        }
    }

    private fun setupPinsOverlay() {
        val initTankX = (screenW * 0.22f).roundToInt()
        val initTankY = (screenH * 0.62f).roundToInt()
        val initTargetX = (screenW * 0.78f).roundToInt()
        val initTargetY = (screenH * 0.62f).roundToInt()

        tankPinLp = makePinLp(initTankX, initTankY)
        targetPinLp = makePinLp(initTargetX, initTargetY)

        tankPin = PinMarkerView(this, "我方", Color.parseColor("#FF06B6D4")) { dx, dy ->
            updateScreenSize()
            tankPinLp.x = (tankPinLp.x + dx.roundToInt()).coerceIn(-pinSizePx / 2, screenW - pinSizePx / 2)
            tankPinLp.y = (tankPinLp.y + dy.roundToInt()).coerceIn(-pinSizePx / 2, screenH - pinSizePx / 2)
            wm.updateViewLayout(tankPin, tankPinLp)
            recalculateAndDraw()
        }

        targetPin = PinMarkerView(this, "敌方", Color.parseColor("#FFEF4444")) { dx, dy ->
            updateScreenSize()
            targetPinLp.x = (targetPinLp.x + dx.roundToInt()).coerceIn(-pinSizePx / 2, screenW - pinSizePx / 2)
            targetPinLp.y = (targetPinLp.y + dy.roundToInt()).coerceIn(-pinSizePx / 2, screenH - pinSizePx / 2)
            wm.updateViewLayout(targetPin, targetPinLp)
            recalculateAndDraw()
        }

        wm.addView(tankPin, tankPinLp)
        wm.addView(targetPin, targetPinLp)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
    }

    private fun makeChipButton(text: String, bgColor: Int = Color.parseColor("#44FFFFFF"), onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 10.5f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setPadding(dp(4), dp(1), dp(4), dp(1))
            minimumWidth = 0
            minWidth = 0
            minimumHeight = 0
            minHeight = dp(24)
            background = roundedBg(bgColor, 6)
            setOnClickListener { onClick() }
        }
    }

    private fun setupControlPanel() {
        controlRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#CC0F172A"), 10)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // Draggable header row
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        headerTitle = TextView(this).apply {
            text = "45° · --力"
            textSize = 11.5f
            setTextColor(Color.parseColor("#FF22D3EE"))
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnToggleExpand = makeChipButton("收起") {}
        btnToggleExpand.setOnClickListener {
            expanded = !expanded
            expandedBody.visibility = if (expanded) View.VISIBLE else View.GONE
            btnToggleExpand.text = if (expanded) "收起" else "展开"
        }

        headerRow.addView(headerTitle)
        headerRow.addView(btnToggleExpand)
        controlRoot.addView(headerRow)

        // Allow dragging control panel by header bar
        var lastX = 0f
        var lastY = 0f
        headerRow.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    updateScreenSize()
                    controlLp.x = (controlLp.x + (event.rawX - lastX).roundToInt()).coerceIn(0, (screenW - dp(80)).coerceAtLeast(0))
                    controlLp.y = (controlLp.y + (event.rawY - lastY).roundToInt()).coerceIn(0, (screenH - dp(40)).coerceAtLeast(0))
                    lastX = event.rawX
                    lastY = event.rawY
                    wm.updateViewLayout(controlRoot, controlLp)
                    true
                }
                else -> false
            }
        }

        // Expanded body
        expandedBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }

        // Wind row
        windLabel = TextView(this).apply {
            text = "风速: 无风 0.0"
            textSize = 10.5f
            setTextColor(Color.WHITE)
        }
        expandedBody.addView(windLabel)

        windSeek = SeekBar(this).apply {
            max = 200 // represents -10.0 to +10.0
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    windScreen = (p - 100) / 10.0
                    autoWindStatus = "手动"
                    recalculateAndDraw()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        expandedBody.addView(windSeek)

        val windBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf("-1" to -1.0, "-0.5" to -0.5, "归零" to 0.0, "+0.5" to 0.5, "+1" to 1.0).forEach { (label, delta) ->
            val b = makeChipButton(label) {
                windScreen = if (delta == 0.0) 0.0 else (windScreen + delta).coerceIn(-10.0, 10.0)
                autoWindStatus = "手动"
                windSeek.progress = (windScreen * 10.0 + 100.0).roundToInt()
                recalculateAndDraw()
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(1), dp(1), dp(1), dp(3))
            }
            windBtns.addView(b, lp)
        }
        expandedBody.addView(windBtns)

        // Angle row
        angleLabel = TextView(this).apply {
            text = "仰角: 45°"
            textSize = 10.5f
            setTextColor(Color.WHITE)
        }
        expandedBody.addView(angleLabel)

        angleSeek = SeekBar(this).apply {
            max = 84 // 5..89
            progress = 40
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    angleDeg = (p + 5).toDouble()
                    recalculateAndDraw()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        expandedBody.addView(angleSeek)

        val anglePresets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(20, 30, 45, 65, 80).forEach { ang ->
            val b = makeChipButton("${ang}°") {
                angleDeg = ang.toDouble()
                angleSeek.progress = ang - 5
                recalculateAndDraw()
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(1), dp(1), dp(1), dp(3))
            }
            anglePresets.addView(b, lp)
        }
        expandedBody.addView(anglePresets)

        // Forward mode manual power slider
        powerRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        powerLabel = TextView(this).apply {
            text = "力度: 70"
            textSize = 10.5f
            setTextColor(Color.WHITE)
        }
        powerSeek = SeekBar(this).apply {
            max = 95 // 5..100
            progress = 65
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    manualPower = (p + 5).toDouble()
                    recalculateAndDraw()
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
            setPadding(0, dp(3), 0, 0)
        }

        btnMode = makeChipButton("模式:反算") {
            solveMode = !solveMode
            btnMode.text = if (solveMode) "模式:反算" else "模式:正算"
            powerRow.visibility = if (solveMode) View.GONE else View.VISIBLE
            recalculateAndDraw()
        }

        btnLockPins = makeChipButton("锁定标点", Color.parseColor("#FF2563EB")) {
            pinsLocked = !pinsLocked
            btnLockPins.text = if (pinsLocked) "解锁标点" else "锁定标点"
            val vis = if (pinsLocked) View.GONE else View.VISIBLE
            tankPin.visibility = vis
            targetPin.visibility = vis
            canvasView.markersLocked = pinsLocked
            canvasView.invalidate()
        }

        val btnClose = makeChipButton("关闭", Color.parseColor("#FFDC2626")) {
            stopSelf()
        }

        val btnLp = { w: Float ->
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(1), 0, dp(1), 0)
            }
        }
        actionRow.addView(btnMode, btnLp(1f))
        actionRow.addView(btnLockPins, btnLp(1f))
        actionRow.addView(btnClose, btnLp(0.62f))
        expandedBody.addView(actionRow)

        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(3), 0, 0)
        }
        btnAutoTank = makeChipButton("自锁我方:开", Color.parseColor("#FF059669")) {
            autoTrackTank = !autoTrackTank
            windDetector?.autoTrackTank = autoTrackTank
            btnAutoTank.text = if (autoTrackTank) "自锁我方:开" else "自锁我方:关"
            btnAutoTank.background = roundedBg(
                Color.parseColor(if (autoTrackTank) "#FF059669" else "#44FFFFFF"),
                6
            )
            if (!autoTrackTank) tankTrackStatus = ""
            recalculateAndDraw()
        }
        autoRow.addView(btnAutoTank, btnLp(1f))
        val btnEnableOcr = makeChipButton("开启识别", Color.parseColor("#FF7C3AED")) {
            val open = Intent(this@OverlayService, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("auto_request_capture", true)
            }
            startActivity(open)
        }
        autoRow.addView(btnEnableOcr, btnLp(0.85f))
        expandedBody.addView(autoRow)

        controlRoot.addView(expandedBody)

        controlLp = WindowManager.LayoutParams(
            dp(215),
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
        val targetElev = (tankCy - targetCy) / pxPerUnit // upward positive
        val dir = if (targetSignedX >= 0.0) 1.0 else -1.0

        val cfg = BallisticSolver.Config(maxRange = maxRange, windFactor = windFactor)

        val windDirText = when {
            abs(windScreen) < 0.05 -> "无风 0.0"
            windScreen > 0 -> "向右 → ${String.format("%.1f", windScreen)}"
            else -> "← 向左 ${String.format("%.1f", abs(windScreen))}"
        }
        windLabel.text = "风速($autoWindStatus$tankTrackStatus): $windDirText"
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
            headerTitle.text = "${angleDeg.roundToInt()}° · $readout"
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
        canvasView.mainShot = mainShot
        canvasView.refShot = refShot
        canvasView.recommendedPowerText = readout
        canvasView.markersLocked = pinsLocked
        canvasView.showWindRoiBox = windDetector?.isActive == true
        canvasView.invalidate()
    }
}
