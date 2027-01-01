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
            text = "弹道悬浮尺 v2.0 极简版"
            textSize = 23f
            paint.isFakeBoldText = true
        }
        val subtitle = TextView(this).apply {
            text = "适配《坦克大决战》 · 极轻省电、秒开即用\n像素级对齐双标点抛物线，无录屏权限、不读取游戏内存"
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
            text = "2. 启动弹道悬浮尺"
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
                Toast.makeText(this@MainActivity, "悬浮尺已启动，请切换到《坦克大决战》", Toast.LENGTH_SHORT).show()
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
            text = "物理参数预设与校准"
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, dp(20), 0, dp(6))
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
            text = "\n快捷使用：\n" +
                "1. 打开悬浮窗后进入《坦克大决战》。\n" +
                "2. 拖动「我方」到自己坦克，「敌方」到目标位置（支持全屏拖动，无挖孔偏移）。\n" +
                "3. 悬浮条自带 -2 / -1 / -0.5 / 0 / +0.5 / +1 / +2 快捷风速按钮，1 秒即可调准风速。\n" +
                "4. 点击「锁定标点」隐藏标点实现全屏触控穿透；标点若移偏可随时点「复位」。"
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
