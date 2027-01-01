package com.tankhelper.overlay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var etMaxRange: EditText
    private lateinit var etWindFactor: EditText
    private lateinit var etUnitsWidth: EditText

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
            text = "弹道悬浮尺"
            textSize = 24f
            paint.isFakeBoldText = true
        }
        val subtitle = TextView(this).apply {
            text = "适用于《坦克大作战》等抛物线炮战手游\n纯视觉悬浮标尺（不读取游戏内存、不注入进程）"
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

        val btnStart = Button(this).apply {
            text = "2. 启动悬浮弹道尺"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "请先授予「显示在其他应用上层」权限", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
                }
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
        root.addView(btnStart)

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
            text = "物理参数校准（启动或重启悬浮窗时生效）"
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
                "1. 开启悬浮窗权限并启动悬浮弹道尺。\n" +
                "2. 打开《坦克大作战》进入对局。\n" +
                "3. 拖动蓝色「我方」标点到自己坦克炮口，拖动红色「敌方」标点到目标位置。\n" +
                "4. 在悬浮面板输入当前风速和仰角，屏幕上会直接画出抛物线并显示建议力度。\n" +
                "5. 点击「锁定标点」即可隐藏标点并实现全屏触控穿透，正常开炮。"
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

    private fun saveCalibration() {
        val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val maxRange = etMaxRange.text.toString().toFloatOrNull()?.coerceIn(40f, 300f) ?: 100f
        val windFactor = etWindFactor.text.toString().toFloatOrNull()?.coerceIn(0.005f, 0.2f) ?: 0.035f
        val unitsWidth = etUnitsWidth.text.toString().toFloatOrNull()?.coerceIn(20f, 300f) ?: 100f
        prefs.edit()
            .putFloat(OverlayService.KEY_MAX_RANGE, maxRange)
            .putFloat(OverlayService.KEY_WIND_FACTOR, windFactor)
            .putFloat(OverlayService.KEY_UNITS_PER_WIDTH, unitsWidth)
            .apply()
    }
}
