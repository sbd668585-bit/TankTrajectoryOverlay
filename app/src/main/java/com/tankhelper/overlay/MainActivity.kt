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
import android.widget.CheckBox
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
    private lateinit var cbShowWindBox: CheckBox

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveCalibration()
            val intent = Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Toast.makeText(this, "v3.0 纯视觉自动版已启动，请切换到《坦克大决战》", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "未授予录屏权限，可改用「手动悬浮尺」", Toast.LENGTH_SHORT).show()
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
            text = "弹道悬浮尺 v3.0 视觉校准版"
            textSize = 23f
            paint.isFakeBoldText = true
        }
        val subtitle = TextView(this).apply {
            text = "基于《坦克大决战》真实录屏实测参数打造\n" +
                "• 自动锁定我方绿箭头 ▼\n" +
                "• 自动识别顶部风速与左右箭头（兼容 0 »）\n" +
                "• 自动拟合粉红预览虚线，延长补齐落点\n" +
                "• 纯视觉截屏识别，不读内存、不注入、不自动点击"
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, dp(14))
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
            text = "2. 启动纯视觉自动版（推荐）"
            setOnClickListener {
                if (!ensureOverlayAndNotifPerm()) return@setOnClickListener
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        root.addView(btnStartAuto)

        val btnStartManual = Button(this).apply {
            text = "3. 仅启动手动悬浮尺（无需录屏权限）"
            setOnClickListener {
                if (!ensureOverlayAndNotifPerm()) return@setOnClickListener
                saveCalibration()
                val intent = Intent(this@MainActivity, OverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                Toast.makeText(this@MainActivity, "手动悬浮尺已启动，请切换到《坦克大决战》", Toast.LENGTH_SHORT).show()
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

        cbShowWindBox = CheckBox(this).apply {
            text = "显示顶部风力识别框（校准对齐用）"
            isChecked = prefs.getBoolean(OverlayService.KEY_SHOW_WIND_BOX, false)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(cbShowWindBox)

        // Manual calibration section
        val calHeader = TextView(this).apply {
            text = "手动标尺物理参数（备用模式）"
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, dp(16), 0, dp(6))
        }
        root.addView(calHeader)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun addPreset(label: String, maxR: Float, kw: Float, unitsW: Float) {
            val b = Button(this).apply {
                text = label
                textSize = 12f
                setOnClickListener {
                    etMaxRange.setText(maxR.toString())
                    etWindFactor.setText(kw.toString())
                    etUnitsWidth.setText(unitsW.toString())
                    saveCalibration()
                    Toast.makeText(this@MainActivity, "已套用：$label", Toast.LENGTH_SHORT).show()
                }
            }
            presetRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        addPreset("标准默认", 100f, 0.035f, 100f)
        addPreset("强风敏感", 100f, 0.060f, 100f)
        addPreset("低风重炮", 100f, 0.018f, 100f)
        root.addView(presetRow)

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
            text = "\n使用说明：\n" +
                "1. 启动「纯视觉自动版」时，系统会弹出「共享屏幕/录制屏幕」确认框，请选择「整个屏幕」授权。\n" +
                "2. 进入游戏后，轮到你行动时：\n" +
                "   • 绿色圆环会自动吸附头顶绿色 ▼ 箭头（我方位置）；\n" +
                "   • 顶部青色区域会自动读取风力数字和 « / » 方向；\n" +
                "   • 拖动瞄准出现粉红虚线时，黄色实线会自动补齐后半段抛物线。\n" +
                "3. 若手机不同比例导致风力框偏移，可勾选上方「显示顶部风力识别框」查看对齐位置。\n" +
                "4. 遇到白色虚线特殊技能炮时，可点悬浮条「标尺」一键切换手动模式。"
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(guide)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        val granted = Settings.canDrawOverlays(this)
        statusText.text = if (granted) "权限状态：✅ 已授权悬浮窗权限" else "权限状态：⚠️ 未授权悬浮窗权限"
        statusText.setTextColor(Color.parseColor(if (granted) "#16A34A" else "#DC2626"))
    }

    private fun ensureOverlayAndNotifPerm(): Boolean {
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

    private fun saveCalibration() {
        val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val maxRange = etMaxRange.text.toString().toFloatOrNull()?.coerceIn(40f, 300f) ?: 100f
        val windFactor = etWindFactor.text.toString().toFloatOrNull()?.coerceIn(0.005f, 0.2f) ?: 0.035f
        val unitsWidth = etUnitsWidth.text.toString().toFloatOrNull()?.coerceIn(20f, 300f) ?: 100f
        prefs.edit()
            .putFloat(OverlayService.KEY_MAX_RANGE, maxRange)
            .putFloat(OverlayService.KEY_WIND_FACTOR, windFactor)
            .putFloat(OverlayService.KEY_UNITS_PER_WIDTH, unitsWidth)
            .putBoolean(OverlayService.KEY_SHOW_WIND_BOX, cbShowWindBox.isChecked)
            .apply()
    }
}
