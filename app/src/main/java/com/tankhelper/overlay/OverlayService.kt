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
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * v3.0 overlay service for 《坦克大决战》.
 *
 * AUTO mode (needs screen-capture consent): reads the game's own pink preview dots,
 * extends them to a full trajectory, locates your tank by the green ▼ marker and reads
 * the wind from the top HUD. MANUAL modes keep the v2.0 two-pin ruler, now with
 * auto-filled wind and auto-snapped tank pin.
 *
 * Purely visual: no memory reading, no injection, no automated input.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.tankhelper.overlay.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val PREFS_NAME = "tank_overlay_prefs"
        const val KEY_MAX_RANGE = "max_range"
        const val KEY_WIND_FACTOR = "wind_factor"
        const val KEY_UNITS_PER_WIDTH = "units_per_width"
        const val KEY_AUTO_WIND_K = "auto_wind_k"
        const val KEY_AUTO_WIND = "auto_wind_enabled"
        private const val CHANNEL_ID = "tank_overlay_channel"
        private const val NOTIF_ID = 1001

        private const val MODE_AUTO = 0
        private const val MODE_SOLVE = 1
        private const val MODE_FORWARD = 2

        @Volatile var isRunning = false
        @Volatile var isCapturing = false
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
    private lateinit var manualBody: LinearLayout
    private lateinit var autoBody: LinearLayout
    private lateinit var powerRow: LinearLayout

    private lateinit var headerTitle: TextView
    private lateinit var statusLabel: TextView
    private lateinit var windLabel: TextView
    private lateinit var windSeek: SeekBar
    private lateinit var angleLabel: TextView
    private lateinit var angleSeek: SeekBar
    private lateinit var powerLabel: TextView
    private lateinit var powerSeek: SeekBar
    private lateinit var kLabel: TextView
    private lateinit var kSeek: SeekBar
    private lateinit var btnMode: Button
    private lateinit var btnAutoWind: Button
    private lateinit var btnLockPins: Button
    private lateinit var btnToggleExpand: Button

    private var mode = MODE_SOLVE
    private var pinsLocked = false
    private var expanded = false
    private var windScreen = 0.0
    private var angleDeg = 45.0
    private var manualPower = 70.0

    private var maxRange = 100.0
    private var windFactor = 0.035
    private var unitsPerScreenWidth = 100.0
    private var autoWindK = 0.016
    private var autoWind = true

    private var screenW = 1080
    private var screenH = 2400
    private var densityDpi = 440
    private var pinSizePx = 0

    // ---- capture state ----
    private var capture: ScreenCaptureManager? = null
    private var lastResult: FrameAnalyzer.Result? = null
    private var lastChain: FrameAnalyzer.Chain? = null
    private var lastChainW = 0
    private var lastChainH = 0
    private var lastChainAt = 0L
    private var lastSelf: FrameAnalyzer.Pt? = null
    private var lastSelfAt = 0L
    private var lastSelfW = 0
    private var lastSelfH = 0
    private var lastGlyphDir = 0
    private var pendingWind: Double? = null
    private var windAutoText = ""
    private var lastTankDragAt = 0L

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        loadPrefs()
        updateScreenSize()
        pinSizePx = (64 * resources.displayMetrics.density).roundToInt()

        startForegroundCompat(withProjection = false)
        setupCanvasOverlay()
        setupPinsOverlay()
        setupControlPanel()
        applyModeUi()
        recalculateAndDraw()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        loadPrefs()
        updateScreenSize()

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (code == Activity.RESULT_OK && data != null) {
            startCapture(code, data)
        }
        applyModeUi()
        recalculateAndDraw()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenW
        val oldH = screenH
        updateScreenSize()
        capture?.resize(screenW, screenH, densityDpi)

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
            safeUpdate(tankPin, tankPinLp)
            safeUpdate(targetPin, targetPinLp)
            safeUpdate(controlRoot, controlLp)
            lastChain = null
            lastSelf = null
            recalculateAndDraw()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        stopCapture()
        safeRemove(canvasView)
        safeRemove(tankPin)
        safeRemove(targetPin)
        safeRemove(controlRoot)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // =====================================================================
    // Capture
    // =====================================================================

    private fun startCapture(code: Int, data: Intent) {
        stopCapture()
        try {
            // Android 14+: must already be a mediaProjection foreground service
            startForegroundCompat(withProjection = true)
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(code, data) ?: run {
                toast("录屏授权无效，请重新授权")
                return
            }
            val mgr = ScreenCaptureManager(
                projection,
                onFrame = { onFrameResult(it) },
                onWindText = { text, dir -> onWindText(text, dir) },
                onStopped = {
                    stopCapture()
                    toast("屏幕识别已停止（录屏被系统或用户关闭）")
                }
            )
            mgr.ocrEnabled = autoWind
            mgr.start(screenW, screenH, densityDpi)
            capture = mgr
            isCapturing = true
            mode = MODE_AUTO
            expanded = false
            toast("自动识别已开启：已收起为迷你条，点「展开」可调设置")
        } catch (e: Exception) {
            toast("开启屏幕识别失败：${e.javaClass.simpleName}")
            stopCapture()
        }
    }

    private fun stopCapture() {
        capture?.release()
        capture = null
        isCapturing = false
        lastChain = null
        lastSelf = null
        lastResult = null
        if (::controlRoot.isInitialized) {
            if (mode == MODE_AUTO) mode = MODE_SOLVE
            applyModeUi()
            recalculateAndDraw()
        }
    }

    private fun onFrameResult(r: FrameAnalyzer.Result) {
        updateScreenSize()
        val cap = capture ?: return
        if (cap.needsResizeFor(screenW, screenH)) cap.resize(screenW, screenH, densityDpi)
        // Ignore frames whose orientation does not match the screen (during rotation)
        if ((r.width > r.height) != (screenW > screenH)) return

        val now = SystemClock.uptimeMillis()
        lastResult = r
        r.chain?.let { next ->
            // Exponential moving average smoothing eliminates jitter/flicker while dragging angle & power
            val prev = lastChain
            lastChain = if (prev != null && r.width == lastChainW && r.height == lastChainH &&
                kotlin.math.hypot((next.near.x - prev.near.x).toDouble(), (next.near.y - prev.near.y).toDouble()) < 80.0
            ) {
                val alpha = 0.45
                val sa = prev.a + alpha * (next.a - prev.a)
                val sb = prev.b + alpha * (next.b - prev.b)
                val sc = prev.c + alpha * (next.c - prev.c)
                val sNear = FrameAnalyzer.Pt(
                    (prev.near.x + alpha * (next.near.x - prev.near.x)).toFloat(),
                    (prev.near.y + alpha * (next.near.y - prev.near.y)).toFloat()
                )
                val sFar = FrameAnalyzer.Pt(
                    (prev.far.x + alpha * (next.far.x - prev.far.x)).toFloat(),
                    (prev.far.y + alpha * (next.far.y - prev.far.y)).toFloat()
                )
                val sDx = prev.dxStep + alpha * (next.dxStep - prev.dxStep)
                FrameAnalyzer.Chain(sa, sb, sc, next.dots, sNear, sFar, sDx)
            } else {
                next
            }
            lastChainW = r.width; lastChainH = r.height; lastChainAt = now
        }
        // Hold briefly while still aiming so a single missed frame never flickers; clear instantly on exit
        if (!r.dim || (r.chain == null && now - lastChainAt > 450)) lastChain = null
        r.selfArrow?.let { next ->
            // Anti-drift: if already locked on a valid green arrow, ignore sudden jumps to distant green text
            val prev = lastSelf
            val jump = if (prev != null && r.width == lastSelfW && r.height == lastSelfH) {
                kotlin.math.hypot((next.x - prev.x).toDouble(), (next.y - prev.y).toDouble())
            } else 0.0
            if (prev == null || jump < 160.0 || now - lastSelfAt > 600) {
                lastSelf = next; lastSelfW = r.width; lastSelfH = r.height; lastSelfAt = now
            }
        }
        if (!r.dim || (r.selfArrow == null && now - lastSelfAt > 200)) lastSelf = null
        if (!r.dim && r.windDir != 0) {
            // Flip wind sign immediately when the cyan arrow switches side (prevents stale sign lag)
            if (lastGlyphDir != 0 && lastGlyphDir != r.windDir && abs(windScreen) >= 0.05) {
                windScreen = -windScreen
                if (::windSeek.isInitialized) windSeek.progress = (windScreen * 10.0 + 100.0).roundToInt()
            }
            lastGlyphDir = r.windDir
        }

        // Auto-snap the manual "我方" pin to the launch point (muzzle) or the ▼ marker
        if (mode != MODE_AUTO && now - lastTankDragAt > 3000) {
            val launch = launchPointOnScreen()
            if (launch != null) {
                val nx = launch[0].roundToInt() - pinSizePx / 2
                val ny = launch[1].roundToInt() - pinSizePx / 2
                if (abs(nx - tankPinLp.x) > dp(6) || abs(ny - tankPinLp.y) > dp(6)) {
                    tankPinLp.x = nx
                    tankPinLp.y = ny
                    safeUpdate(tankPin, tankPinLp)
                }
            }
        }
        recalculateAndDraw()
    }

    /** Launch point in *screen* coordinates (muzzle if preview visible, else below the ▼). */
    private fun launchPointOnScreen(): FloatArray? {
        lastChain?.let { ch ->
            val sx = screenW.toFloat() / lastChainW
            val sy = screenH.toFloat() / lastChainH
            return floatArrayOf(ch.near.x * sx, ch.near.y * sy)
        }
        lastSelf?.let { p ->
            val sx = screenW.toFloat() / lastSelfW
            val sy = screenH.toFloat() / lastSelfH
            // the ▼ floats roughly 7.5% of screen height above the tank body
            return floatArrayOf(p.x * sx, p.y * sy + screenH * 0.075f)
        }
        return null
    }

    private fun onWindText(raw: String, glyphDirAtCrop: Int) {
        if (!autoWind) return
        val dir = if (glyphDirAtCrop != 0) glyphDirAtCrop else lastGlyphDir
        val v = parseWind(raw, dir) ?: return
        // require two identical consecutive reads to avoid OCR flicker
        val p = pendingWind
        pendingWind = v
        if (p == null || abs(p - v) > 0.05) return
        if (abs(windScreen - v) > 0.05) {
            windScreen = v
            if (::windSeek.isInitialized) windSeek.progress = (windScreen * 10.0 + 100.0).roundToInt()
        }
        windAutoText = "自动"
        recalculateAndDraw()
    }

    private fun parseWind(raw: String, glyphDir: Int): Double? {
        val t = raw.replace('\n', ' ').replace(',', '.').replace('。', '.')
            .replace('O', '0').replace('o', '0')
        val m = Regex("(\\d{1,2})(?:\\s*[.·]\\s*(\\d))?").find(t) ?: return null
        val intPart = m.groupValues[1]
        val frac = m.groupValues[2]
        var v = intPart.toDouble() + (if (frac.isNotEmpty()) frac.toDouble() / 10.0 else 0.0)
        if (frac.isEmpty() && intPart.length == 2 && v > 12) v /= 10.0 // "52" -> 5.2 (dot lost)
        if (v > 12) return null
        if (v < 0.05) return 0.0
        var dir = glyphDir
        if (dir == 0) {
            val before = t.substring(0, m.range.first)
            val after = t.substring(m.range.last + 1)
            dir = when {
                before.any { it in "«<‹(K{[" } -> -1
                after.any { it in "»>›)}]" } -> 1
                else -> 0
            }
        }
        if (dir == 0) return null
        return dir * v
    }

    // =====================================================================
    // Setup helpers
    // =====================================================================

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        maxRange = prefs.getFloat(KEY_MAX_RANGE, 100f).toDouble()
        windFactor = prefs.getFloat(KEY_WIND_FACTOR, 0.035f).toDouble()
        unitsPerScreenWidth = prefs.getFloat(KEY_UNITS_PER_WIDTH, 100f).toDouble()
        autoWindK = prefs.getFloat(KEY_AUTO_WIND_K, 0.016f).toDouble()
        autoWind = prefs.getBoolean(KEY_AUTO_WIND, true)
    }

    private fun savePref(block: (android.content.SharedPreferences.Editor) -> Unit) {
        val e = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        block(e)
        e.apply()
    }

    private fun updateScreenSize() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels.coerceAtLeast(320)
        screenH = dm.heightPixels.coerceAtLeast(320)
        densityDpi = dm.densityDpi
    }

    private fun safeRemove(view: View) {
        try { if (view.isAttachedToWindow) wm.removeView(view) } catch (_: Exception) {}
    }

    private fun safeUpdate(view: View, lp: WindowManager.LayoutParams) {
        try { if (view.isAttachedToWindow) wm.updateViewLayout(view, lp) } catch (_: Exception) {}
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun startForegroundCompat(withProjection: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).apply { action = ACTION_STOP }, PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(if (withProjection) "自动识别中（仅本机分析画面，不上传）" else "手动标尺模式运行中")
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notif_stop), stopIntent)
            .setOngoing(true)
            .build()

        var type = 0
        if (Build.VERSION.SDK_INT >= 34) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (withProjection && Build.VERSION.SDK_INT >= 29) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 29 && type != 0) {
            startForeground(NOTIF_ID, notif, type)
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
            pinSizePx, pinSizePx,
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

    private fun resetPinsToCenter() {
        updateScreenSize()
        tankPinLp.x = (screenW * 0.25f).roundToInt() - pinSizePx / 2
        tankPinLp.y = (screenH * 0.62f).roundToInt() - pinSizePx / 2
        targetPinLp.x = (screenW * 0.75f).roundToInt() - pinSizePx / 2
        targetPinLp.y = (screenH * 0.62f).roundToInt() - pinSizePx / 2
        safeUpdate(tankPin, tankPinLp)
        safeUpdate(targetPin, targetPinLp)
        recalculateAndDraw()
    }

    private fun setupPinsOverlay() {
        tankPinLp = makePinLp((screenW * 0.25f).roundToInt(), (screenH * 0.62f).roundToInt())
        targetPinLp = makePinLp((screenW * 0.75f).roundToInt(), (screenH * 0.62f).roundToInt())

        // Blue / red: outside the hue bands used by the screen analyzer
        tankPin = PinMarkerView(this, "我方", Color.parseColor("#FF3B82F6")) { dx, dy ->
            updateScreenSize()
            lastTankDragAt = SystemClock.uptimeMillis()
            tankPinLp.x = (tankPinLp.x + dx.roundToInt()).coerceIn(-pinSizePx / 2, screenW - pinSizePx / 2)
            tankPinLp.y = (tankPinLp.y + dy.roundToInt()).coerceIn(-pinSizePx / 2, screenH - pinSizePx / 2)
            safeUpdate(tankPin, tankPinLp)
            recalculateAndDraw()
        }
        targetPin = PinMarkerView(this, "敌方", Color.parseColor("#FFEF4444")) { dx, dy ->
            updateScreenSize()
            targetPinLp.x = (targetPinLp.x + dx.roundToInt()).coerceIn(-pinSizePx / 2, screenW - pinSizePx / 2)
            targetPinLp.y = (targetPinLp.y + dy.roundToInt()).coerceIn(-pinSizePx / 2, screenH - pinSizePx / 2)
            safeUpdate(targetPin, targetPinLp)
            recalculateAndDraw()
        }
        wm.addView(tankPin, tankPinLp)
        wm.addView(targetPin, targetPinLp)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), Color.parseColor("#44FFFFFF"))
    }

    private fun makeChipButton(text: String, bgColor: Int = Color.parseColor("#38FFFFFF"), onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 10.5f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setPadding(dp(3), dp(1), dp(3), dp(1))
            minimumWidth = 0
            minWidth = 0
            minimumHeight = 0
            minHeight = dp(24)
            background = roundedBg(bgColor, 6)
            setOnClickListener { onClick() }
        }
    }

    private fun smallText(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 10.5f
        setTextColor(Color.WHITE)
    }

    private fun rowLp(w: Float = 1f) = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w).apply {
        setMargins(dp(1), dp(1), dp(1), dp(3))
    }

    private fun seekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun setupControlPanel() {
        controlRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#B80F172A"), 10)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerTitle = TextView(this).apply {
            text = "弹道悬浮尺 v3"
            textSize = 11.5f
            setTextColor(Color.parseColor("#FFFFC857")) // amber, not analyzer colours
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnToggleExpand = makeChipButton(if (expanded) "收起" else "展开") {}
        btnToggleExpand.setOnClickListener {
            expanded = !expanded
            expandedBody.visibility = if (expanded) View.VISIBLE else View.GONE
            btnToggleExpand.text = if (expanded) "收起" else "展开"
        }
        headerRow.addView(headerTitle)
        headerRow.addView(btnToggleExpand)
        controlRoot.addView(headerRow)

        var lastX = 0f
        var lastY = 0f
        headerRow.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = event.rawX; lastY = event.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    updateScreenSize()
                    controlLp.x = (controlLp.x + (event.rawX - lastX).roundToInt()).coerceIn(0, (screenW - dp(80)).coerceAtLeast(0))
                    controlLp.y = (controlLp.y + (event.rawY - lastY).roundToInt()).coerceIn(0, (screenH - dp(40)).coerceAtLeast(0))
                    lastX = event.rawX; lastY = event.rawY
                    safeUpdate(controlRoot, controlLp)
                    true
                }
                else -> false
            }
        }

        expandedBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = if (expanded) View.VISIBLE else View.GONE
        }

        statusLabel = smallText("识别：未开启").apply { setTextColor(Color.parseColor("#FFCBD5E1")) }
        expandedBody.addView(statusLabel)

        // Mode + auto-wind row
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnMode = makeChipButton("模式") {
            mode = when (mode) {
                MODE_AUTO -> MODE_SOLVE
                MODE_SOLVE -> MODE_FORWARD
                else -> if (capture != null) MODE_AUTO else MODE_SOLVE
            }
            if (mode == MODE_SOLVE && capture == null) toast("未开启屏幕识别：在 App 主页点「启动（自动识别）」")
            applyModeUi()
            recalculateAndDraw()
        }
        btnAutoWind = makeChipButton("自动风力") {
            autoWind = !autoWind
            capture?.ocrEnabled = autoWind
            savePref { it.putBoolean(KEY_AUTO_WIND, autoWind) }
            if (!autoWind) windAutoText = ""
            applyModeUi()
            recalculateAndDraw()
        }
        modeRow.addView(btnMode, rowLp(1.2f))
        modeRow.addView(btnAutoWind, rowLp(1f))
        expandedBody.addView(modeRow)

        // Wind
        windLabel = smallText("风速: 无风 0.0")
        expandedBody.addView(windLabel)
        windSeek = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(seekListener { p ->
                windScreen = (p - 100) / 10.0
                windAutoText = ""
                recalculateAndDraw()
            })
        }
        expandedBody.addView(windSeek)
        val windBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        listOf("-1" to -1.0, "-0.5" to -0.5, "0" to 0.0, "+0.5" to 0.5, "+1" to 1.0).forEach { (label, delta) ->
            val bg = if (delta == 0.0) Color.parseColor("#6664748B") else Color.parseColor("#38FFFFFF")
            windBtns.addView(makeChipButton(label, bg) {
                windScreen = if (delta == 0.0) 0.0 else (windScreen + delta).coerceIn(-10.0, 10.0)
                windSeek.progress = (windScreen * 10.0 + 100.0).roundToInt()
                windAutoText = ""
                recalculateAndDraw()
            }, rowLp())
        }
        expandedBody.addView(windBtns)

        // Auto body: wind correction for the extended curve
        autoBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        kLabel = smallText("弹道风修正: 0.000")
        kSeek = SeekBar(this).apply {
            max = 100 // 0 .. 0.100
            progress = (autoWindK * 1000).roundToInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(seekListener { p ->
                autoWindK = p / 1000.0
                savePref { it.putFloat(KEY_AUTO_WIND_K, autoWindK.toFloat()) }
                recalculateAndDraw()
            })
        }
        autoBody.addView(kLabel)
        autoBody.addView(kSeek)
        expandedBody.addView(autoBody)

        // Manual body: angle + power
        manualBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        angleLabel = smallText("仰角: 45°")
        manualBody.addView(angleLabel)
        angleSeek = SeekBar(this).apply {
            max = 84
            progress = 40
            setOnSeekBarChangeListener(seekListener { p -> angleDeg = (p + 5).toDouble(); recalculateAndDraw() })
        }
        manualBody.addView(angleSeek)
        val anglePresets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(20, 30, 45, 65, 80).forEach { ang ->
            anglePresets.addView(makeChipButton("${ang}°") {
                angleDeg = ang.toDouble()
                angleSeek.progress = ang - 5
                recalculateAndDraw()
            }, rowLp())
        }
        manualBody.addView(anglePresets)
        powerRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        powerLabel = smallText("力度: 70")
        powerSeek = SeekBar(this).apply {
            max = 95
            progress = 65
            setOnSeekBarChangeListener(seekListener { p -> manualPower = (p + 5).toDouble(); recalculateAndDraw() })
        }
        powerRow.addView(powerLabel)
        powerRow.addView(powerSeek)
        manualBody.addView(powerRow)
        expandedBody.addView(manualBody)

        // Actions
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(3), 0, 0) }
        val btnReset = makeChipButton("复位") { resetPinsToCenter() }
        btnLockPins = makeChipButton("锁定标点", Color.parseColor("#FF2563EB")) {
            pinsLocked = !pinsLocked
            applyModeUi()
            recalculateAndDraw()
        }
        val btnClose = makeChipButton("关闭", Color.parseColor("#FFDC2626")) { stopSelf() }
        actionRow.addView(btnReset, rowLp(0.8f))
        actionRow.addView(btnLockPins, rowLp(1.1f))
        actionRow.addView(btnClose, rowLp(0.8f))
        expandedBody.addView(actionRow)

        controlRoot.addView(expandedBody)

        controlLp = WindowManager.LayoutParams(
            dp(208),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(46)
        }
        wm.addView(controlRoot, controlLp)
    }

    private fun applyModeUi() {
        if (!::controlRoot.isInitialized) return
        btnMode.text = when (mode) {
            MODE_AUTO -> "模式: 自动延长"
            MODE_SOLVE -> "模式: 手动反算"
            else -> "模式: 手动正算"
        }
        btnAutoWind.text = if (autoWind) "自动风力: 开" else "自动风力: 关"
        autoBody.visibility = if (mode == MODE_AUTO) View.VISIBLE else View.GONE
        manualBody.visibility = if (mode == MODE_AUTO) View.GONE else View.VISIBLE
        powerRow.visibility = if (mode == MODE_FORWARD) View.VISIBLE else View.GONE
        btnLockPins.text = if (pinsLocked) "解锁标点" else "锁定标点"
        expandedBody.visibility = if (expanded) View.VISIBLE else View.GONE
        btnToggleExpand.text = if (expanded) "收起" else "展开"
        val pinsVisible = mode != MODE_AUTO && !pinsLocked
        val vis = if (pinsVisible) View.VISIBLE else View.GONE
        tankPin.visibility = vis
        targetPin.visibility = vis
    }

    // =====================================================================
    // Drawing
    // =====================================================================

    private fun recalculateAndDraw() {
        if (!::canvasView.isInitialized) return
        updateScreenSize()
        val canvasLoc = IntArray(2)
        canvasView.getLocationOnScreen(canvasLoc)
        val offX = canvasLoc[0].toFloat()
        val offY = canvasLoc[1].toFloat()

        // ---- status line ----
        val r = lastResult
        statusLabel.text = when {
            capture == null -> "识别：未开启（主页点「启动·自动识别」）"
            r == null -> "识别：等待画面…"
            else -> {
                val aim = if (r.dim) "瞄准中" else "非瞄准"
                val me = if (lastSelf != null) "我方✔" else "我方—"
                val dots = lastChain?.let { "虚线✔${it.dots.size}点" } ?: "虚线—"
                "识别：$aim · $me · $dots"
            }
        }
        val windDirText = when {
            abs(windScreen) < 0.05 -> "无风 0.0"
            windScreen > 0 -> "→ ${String.format("%.1f", windScreen)}"
            else -> "← ${String.format("%.1f", abs(windScreen))}"
        }
        windLabel.text = "风速: $windDirText" + if (windAutoText.isNotEmpty()) " ($windAutoText)" else ""
        kLabel.text = "风偏辅助线强度: ${String.format("%.3f", autoWindK)}"
        angleLabel.text = "仰角: ${angleDeg.roundToInt()}°"
        powerLabel.text = "力度: ${manualPower.roundToInt()}"

        // ---- auto layer (drawn in every mode when available) ----
        val ch = lastChain
        var windRelationText = ""
        if (ch != null && lastChainW > 0) {
            val sx = screenW.toFloat() / lastChainW
            val sy = screenH.toFloat() / lastChainH
            // Main extended line: pure extrapolation of the game's pink preview (no extra wind added)
            val mainPath = AutoTrajectory.build(ch, lastChainW, lastChainH, 0.0, 0.0)
            canvasView.autoXs = FloatArray(mainPath.count) { mainPath.xs[it] * sx - offX }
            canvasView.autoYs = FloatArray(mainPath.count) { mainPath.ys[it] * sy - offY }
            canvasView.autoCount = mainPath.count
            canvasView.autoApex = if (mainPath.hasApex) floatArrayOf(mainPath.apexX * sx - offX, mainPath.apexY * sy - offY) else null
            canvasView.autoEnd = floatArrayOf(mainPath.endX * sx - offX, mainPath.endY * sy - offY)
            val d = FloatArray(ch.dots.size * 2)
            ch.dots.forEachIndexed { i, p -> d[2 * i] = p.x * sx - offX; d[2 * i + 1] = p.y * sy - offY }
            canvasView.autoDots = d

            // Auxiliary wind-compensated line: adds real-time wind effect (headwind/tailwind)
            val shotDir = if (ch.far.x >= ch.near.x) 1.0 else -1.0
            var auxXs: FloatArray? = null
            var auxYs: FloatArray? = null
            var auxCnt = 0
            if (abs(windScreen) >= 0.05 && autoWindK > 0.0005) {
                val isTailwind = (windScreen * shotDir) > 0.0
                windRelationText = if (isTailwind) "顺" else "逆"
                val wPath = AutoTrajectory.build(ch, lastChainW, lastChainH, windScreen, autoWindK)
                auxXs = FloatArray(wPath.count) { wPath.xs[it] * sx - offX }
                auxYs = FloatArray(wPath.count) { wPath.ys[it] * sy - offY }
                auxCnt = wPath.count
                canvasView.windXs = auxXs
                canvasView.windYs = auxYs
                canvasView.windCount = auxCnt
                canvasView.windEnd = floatArrayOf(wPath.endX * sx - offX, wPath.endY * sy - offY)
                canvasView.windEndLabel = if (isTailwind) "顺风落点" else "逆风落点"
            } else {
                canvasView.windXs = null
                canvasView.windYs = null
                canvasView.windCount = 0
                canvasView.windEnd = null
                canvasView.windEndLabel = null
            }

            // Pure-visual magnetic lock highlight: check if the wind line (or main line when calm) passes near an enemy tank
            val checkXs = auxXs ?: canvasView.autoXs
            val checkYs = auxYs ?: canvasView.autoYs
            val checkCnt = if (auxXs != null) auxCnt else mainPath.count
            val enemies = lastResult?.enemies
            var bestEnemy: FloatArray? = null
            var bestIdx = -1
            var bestDist = 52.0 * (screenW / 1594.0)
            if (checkXs != null && checkYs != null && !enemies.isNullOrEmpty()) {
                for (en in enemies) {
                    val ex = en.x * sx - offX
                    val ey = en.y * sy - offY
                    var minD = Double.MAX_VALUE
                    var minI = -1
                    var i = 0
                    while (i < checkCnt) {
                        val dd = kotlin.math.hypot((checkXs[i] - ex).toDouble(), (checkYs[i] - ey).toDouble())
                        if (dd < minD) { minD = dd; minI = i }
                        i += 2
                    }
                    if (minD < bestDist) {
                        bestDist = minD
                        bestEnemy = floatArrayOf(ex, ey)
                        bestIdx = minI
                    }
                }
            }
            canvasView.lockedEnemy = bestEnemy
            if (bestEnemy != null && auxXs != null && auxYs != null && bestIdx >= 0) {
                // Smooth magnetic visual snap: pull the tail of the blue wind line right onto the locked enemy center
                val snapCnt = (bestIdx + 1).coerceAtMost(auxCnt)
                val snapStart = (snapCnt - 18).coerceAtLeast(0)
                val den = (snapCnt - 1 - snapStart).coerceAtLeast(1).toFloat()
                for (kIdx in snapStart until snapCnt) {
                    val w = ((kIdx - snapStart) / den)
                    val pull = w * w
                    auxXs[kIdx] = auxXs[kIdx] + (bestEnemy[0] - auxXs[kIdx]) * pull
                    auxYs[kIdx] = auxYs[kIdx] + (bestEnemy[1] - auxYs[kIdx]) * pull
                }
                canvasView.windCount = snapCnt
                canvasView.windEnd = bestEnemy
                canvasView.windEndLabel = "锁定敌方"
            }
        } else {
            canvasView.autoXs = null
            canvasView.autoYs = null
            canvasView.autoCount = 0
            canvasView.autoApex = null
            canvasView.autoEnd = null
            canvasView.windXs = null
            canvasView.windYs = null
            canvasView.windCount = 0
            canvasView.windEnd = null
            canvasView.windEndLabel = null
            canvasView.lockedEnemy = null
            canvasView.autoDots = null
        }
        val self = lastSelf
        canvasView.selfMarker = if (self != null && lastSelfW > 0) {
            floatArrayOf(self.x * screenW / lastSelfW - offX, self.y * screenH / lastSelfH - offY)
        } else null

        if (mode == MODE_AUTO) {
            canvasView.showManual = false
            canvasView.autoLabel = null // keep battlefield clean; status lives in the mini header bar
            val relTag = if (windRelationText.isNotEmpty()) "($windRelationText)" else ""
            val lockTag = if (canvasView.lockedEnemy != null) " · 🎯锁定" else ""
            val dotState = lastChain?.let { " · 线${it.dots.size}" } ?: ""
            headerTitle.text = "自动 · 风$windDirText$relTag$dotState$lockTag"
            canvasView.invalidate()
            return
        }

        // ---- manual ruler ----
        canvasView.autoLabel = null
        canvasView.showManual = true
        val tankLoc = IntArray(2)
        val targetLoc = IntArray(2)
        tankPin.getLocationOnScreen(tankLoc)
        targetPin.getLocationOnScreen(targetLoc)
        val tankCx: Float
        val tankCy: Float
        val targetCx: Float
        val targetCy: Float
        if (tankPin.visibility == View.VISIBLE && tankPin.width > 0 && targetPin.width > 0) {
            tankCx = (tankLoc[0] + tankPin.width / 2f) - offX
            tankCy = (tankLoc[1] + tankPin.height / 2f) - offY
            targetCx = (targetLoc[0] + targetPin.width / 2f) - offX
            targetCy = (targetLoc[1] + targetPin.height / 2f) - offY
        } else {
            tankCx = (tankPinLp.x + pinSizePx / 2f) - offX
            tankCy = (tankPinLp.y + pinSizePx / 2f) - offY
            targetCx = (targetPinLp.x + pinSizePx / 2f) - offX
            targetCy = (targetPinLp.y + pinSizePx / 2f) - offY
        }

        val pxPerUnit = (screenW.toFloat() / unitsPerScreenWidth.toFloat()).coerceAtLeast(1f)
        val targetSignedX = (targetCx - tankCx) / pxPerUnit
        val targetElev = (tankCy - targetCy) / pxPerUnit
        val dir = if (targetSignedX >= 0.0) 1.0 else -1.0
        val cfg = BallisticSolver.Config(maxRange = maxRange, windFactor = windFactor)

        val mainShot: BallisticSolver.Shot?
        val refShot: BallisticSolver.Shot?
        val readout: String
        if (mode == MODE_SOLVE) {
            val solved = BallisticSolver.solvePower(cfg, angleDeg, targetSignedX.toDouble(), targetElev.toDouble(), windScreen)
            val solvedZero = BallisticSolver.solvePower(cfg, angleDeg, targetSignedX.toDouble(), targetElev.toDouble(), 0.0)
            mainShot = solved.shot
            refShot = solvedZero.shot
            readout = when {
                !solved.ok -> "无法命中"
                solved.overLimit -> "超限 ${String.format("%.0f", solved.power)}力"
                else -> "力度 ${String.format("%.1f", solved.power)}"
            }
        } else {
            mainShot = BallisticSolver.simulate(cfg, angleDeg, manualPower, windScreen, targetElev.toDouble(), dir)
            refShot = BallisticSolver.simulate(cfg, angleDeg, manualPower, 0.0, targetElev.toDouble(), dir)
            readout = "正算 ${manualPower.roundToInt()}力"
        }
        headerTitle.text = "${angleDeg.roundToInt()}° · $readout"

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
        canvasView.invalidate()
    }
}
