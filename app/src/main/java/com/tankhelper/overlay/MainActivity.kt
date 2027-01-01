package com.tankhelper.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var etMaxRange: EditText
    private lateinit var etWindFactor: EditText
    private lateinit var etUnitsWidth: EditText
    private lateinit var etNickname: EditText

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveCalibration()
            // Start overlay service first if not running, then promote with MediaProjection
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START_PROJECTION
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Toast.makeText(this, "已开启自动风速识别，请切换到《坦克大决战》", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "未授予屏幕识别权限，将以手动风速模式运行", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "弹道悬浮尺 v1.4"
            textSize = 24f
            paint.isFakeBoldText = true
        }
        val subtitle = TextView(this).apply {
            text = "专为《坦克大决战》优化 · 自动识别风速风向 + 中文昵称自动锁定我方坦克\n（本地离线识别，不读取游戏内存、不上传任何画面）"
            textSize = 13f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(16))
        }
        root.addView(title)
        root.addView(subtitle)

        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        val btnPerm = Button(this).apply {
            text = "1. 授权悬浮窗权限"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(btnPerm)

        val btnStartAuto = Button(this).apply {
            text = "2. 启动悬浮尺 + 自动识别风速（推荐）"
            setOnClickListener {
                if (!ensureOverlayAndNotif()) return@setOnClickListener
                saveCalibration()
                // Request MediaProjection FIRST, then start OverlayService once with mediaProjection FGS type
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        root.addView(btnStartAuto)

        val btnStartManual = Button(this).apply {
            text = "仅启动悬浮尺（手动风速）"
            setOnClickListener {
                if (!ensureOverlayAndNotif()) return@setOnClickListener
                saveCalibration()
                val intent = Intent(this@MainActivity, OverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                Toast.makeText(this@MainActivity, "悬浮窗已启动，请切换到游戏", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(btnStartManual)

        val btnStop = Button(this).apply {
            text = "关闭悬浮窗"
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                Toast.makeText(this@MainActivity, "已关闭悬浮窗", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(btnStop)

        // Calibration section
        val calHeader = TextView(this).apply {
            text = "物理参数校准"
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, dp(20), 0, dp(6))
        }
        root.addView(calHeader)

        fun addField(label: String, defaultVal: Float): EditText {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(8), 0, dp(2))
            }
            val et = EditText(this).apply {
                setText(defaultVal.toString())
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
            root.addView(tv)
            root.addView(et)
            return et
        }

        val nickLabel = TextView(this).apply {
            text = "我的游戏昵称（用于自动识别并锁定我方坦克）"
            textSize = 13f
            setPadding(0, dp(8), 0, dp(2))
        }
        etNickname = EditText(this).apply {
            setText(prefs.getString(OverlayService.KEY_NICKNAME, "你这瓜保甜吗"))
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        root.addView(nickLabel)
        root.addView(etNickname)

        etMaxRange = addField("满力最大射程 (45° / 100力 / 无风)", prefs.getFloat(OverlayService.KEY_MAX_RANGE, 100f))
        etWindFactor = addField("风力影响系数 (k_w，越大风偏越强)", prefs.getFloat(OverlayService.KEY_WIND_FACTOR, 0.035f))
        etUnitsWidth = addField("一屏宽度对应格数（用于像素换算距离）", prefs.getFloat(OverlayService.KEY_UNITS_PER_WIDTH, 100f))

        val btnSaveCal = Button(this).apply {
            text = "保存校准参数"
            setOnClickListener {
                saveCalibration()
                Toast.makeText(this@MainActivity, "参数已保存", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(btnSaveCal)

        val guide = TextView(this).apply {
            text = "\n使用步骤：\n" +
                "1. 开启悬浮窗权限，点击「启动悬浮尺 + 自动识别风速」，系统弹出提示时选择「整个屏幕」并允许。\n" +
                "2. 进入《坦克大决战》横屏对局，画面顶部 TIME 下方的风速区域会出现绿色虚线识别框，自动同步风速与风向。\n" +
                "3. 现已修复横屏拖动限制，青色「我方」与红色「敌方」标点均可全屏任意拖动到屏幕最右侧。\n" +
                "4. 点击「锁定标点」隐藏标点实现全屏触控穿透，正常开炮。"
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(guide)

        setContentView(scroll)
    }

    private fun ensureOverlayAndNotif(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予「显示在其他应用上层」权限", Toast.LENGTH_SHORT).show()
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("auto_request_capture", false)) {
            if (ensureOverlayAndNotif()) {
                saveCalibration()
                stopService(Intent(this, OverlayService::class.java))
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val granted = Settings.canDrawOverlays(this)
        statusText.text = if (granted) "权限状态：✅ 已授权悬浮窗权限" else "权限状态：⚠️ 未授权悬浮窗权限"
        statusText.setTextColor(Color.parseColor(if (granted) "#16A34A" else "#DC2626"))
    }

    private fun saveCalibration() {
        val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val maxRange = etMaxRange.text.toString().toFloatOrNull()?.coerceIn(40f, 300f) ?: 100f
        val windFactor = etWindFactor.text.toString().toFloatOrNull()?.coerceIn(0.005f, 0.2f) ?: 0.035f
        val unitsWidth = etUnitsWidth.text.toString().toFloatOrNull()?.coerceIn(20f, 300f) ?: 100f
        val nickname = etNickname.text.toString().trim().ifEmpty { "你这瓜保甜吗" }
        prefs.edit()
            .putFloat(OverlayService.KEY_MAX_RANGE, maxRange)
            .putFloat(OverlayService.KEY_WIND_FACTOR, windFactor)
            .putFloat(OverlayService.KEY_UNITS_PER_WIDTH, unitsWidth)
            .putString(OverlayService.KEY_NICKNAME, nickname)
            .apply()
    }
}
