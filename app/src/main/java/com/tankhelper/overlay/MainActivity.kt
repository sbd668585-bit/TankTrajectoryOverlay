package com.tankhelper.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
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
    private lateinit var etAutoK: EditText
    private lateinit var etNickname: EditText

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            saveCalibration()
            val intent = Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, res.data)
            }
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "已开启自动识别，请切换到《坦克大决战》", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "未授权录屏，自动识别无法开启（可改用手动标尺）", Toast.LENGTH_LONG).show()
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

        root.addView(TextView(this).apply {
            text = "弹道悬浮尺 v4.0 角色硬锚定版"
            textSize = 23f
            paint.isFakeBoldText = true
        })
        root.addView(TextView(this).apply {
            text = "适配《坦克大决战》 · 自动延长游戏粉色预览虚线、自动锁定我方、自动读取风力\n" +
                "纯视觉本机分析：不读内存、不注入游戏、不自动点击、画面不上传"
            textSize = 13f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(16))
        })

        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        root.addView(Button(this).apply {
            text = "1. 授权悬浮窗权限"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else {
                    Toast.makeText(this@MainActivity, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show()
                }
            }
        })

        root.addView(Button(this).apply {
            text = "2. 启动（自动识别 · 推荐）"
            setOnClickListener {
                if (!checkBasics()) return@setOnClickListener
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val intent = if (Build.VERSION.SDK_INT >= 34) {
                    // force "entire screen" so overlay coordinates map 1:1
                    mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                } else {
                    mpm.createScreenCaptureIntent()
                }
                captureLauncher.launch(intent)
            }
        })

        root.addView(Button(this).apply {
            text = "启动（仅手动标尺，无需录屏）"
            setOnClickListener {
                if (!checkBasics()) return@setOnClickListener
                saveCalibration()
                ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, OverlayService::class.java))
                Toast.makeText(this@MainActivity, "手动标尺已启动", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(Button(this).apply {
            text = "关闭悬浮窗"
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                Toast.makeText(this@MainActivity, "已关闭悬浮窗", Toast.LENGTH_SHORT).show()
                refreshStatus()
            }
        })

        root.addView(TextView(this).apply {
            text = "参数校准"
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, dp(20), 0, dp(6))
        })

        fun addField(label: String, defaultVal: Float): EditText {
            root.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(8), 0, dp(2))
            })
            val et = EditText(this).apply {
                setText(defaultVal.toString())
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
            root.addView(et)
            return et
        }

        val nickTv = TextView(this).apply {
            text = "【我方定位】游戏昵称（支持填关键词，离线识别自己坦克位置）"
            textSize = 13f
            setPadding(0, dp(8), 0, dp(2))
        }
        etNickname = EditText(this).apply {
            setText(prefs.getString(OverlayService.KEY_SELF_NICKNAME, "你这瓜保熟吗"))
            hint = "例如：你这瓜保熟吗 或 瓜保熟"
        }
        root.addView(nickTv)
        root.addView(etNickname)

        etAutoK = addField(
            "【自动模式】风偏辅助线强度（默认 0.016，0=关闭蓝虚线辅助；可按顺/逆风实际偏移微调 0.005~0.06）",
            prefs.getFloat(OverlayService.KEY_AUTO_WIND_K, 0.016f)
        )
        etMaxRange = addField("【手动模式】满力最大射程 (45° / 100力 / 无风)", prefs.getFloat(OverlayService.KEY_MAX_RANGE, 100f))
        etWindFactor = addField("【手动模式】风力影响系数 k_w", prefs.getFloat(OverlayService.KEY_WIND_FACTOR, 0.035f))
        etUnitsWidth = addField("【手动模式】一屏宽度对应格数", prefs.getFloat(OverlayService.KEY_UNITS_PER_WIDTH, 100f))

        root.addView(Button(this).apply {
            text = "保存参数"
            setOnClickListener {
                saveCalibration()
                Toast.makeText(this@MainActivity, "参数已保存（悬浮窗重启后生效）", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(TextView(this).apply {
            text = "\n使用方法：\n" +
                "1. 先授权悬浮窗，再点「启动（自动识别）」，系统弹出录屏确认时选择「整个屏幕」并开始。\n" +
                "2. 进入《坦克大决战》对战。轮到你时按住拖动瞄准，游戏会画出一小段粉色虚线——悬浮窗会自动把它延长成完整橙色弹道，红圈为落点/出屏点。\n" +
                "3. 顶部风力（如 «5.2 / 2»）会在非瞄准时自动读取并显示在面板上；你也可以用滑块/快捷键手动改。\n" +
                "4. 面板「模式」可切换：自动延长 / 手动反算 / 手动正算。手动模式下「我方」标点会自动吸附到你的炮口。\n" +
                "5. 不要把悬浮面板拖到屏幕顶部正中（风力区域），以免遮挡识别。\n" +
                "6. 仅做画面辅助显示，请自行评估游戏规则风险。"
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(12), 0, 0)
        })

        setContentView(scroll)
    }

    private fun checkBasics(): Boolean {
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

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val granted = Settings.canDrawOverlays(this)
        val run = when {
            OverlayService.isCapturing -> "自动识别运行中"
            OverlayService.isRunning -> "手动标尺运行中"
            else -> "未运行"
        }
        statusText.text = (if (granted) "悬浮窗权限：✅ 已授权" else "悬浮窗权限：⚠️ 未授权") + "\n运行状态：$run"
        statusText.setTextColor(Color.parseColor(if (granted) "#16A34A" else "#DC2626"))
    }

    private fun saveCalibration() {
        val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val maxRange = etMaxRange.text.toString().toFloatOrNull()?.coerceIn(40f, 300f) ?: 100f
        val windFactor = etWindFactor.text.toString().toFloatOrNull()?.coerceIn(0.005f, 0.2f) ?: 0.035f
        val unitsWidth = etUnitsWidth.text.toString().toFloatOrNull()?.coerceIn(20f, 300f) ?: 100f
        val autoK = etAutoK.text.toString().toFloatOrNull()?.coerceIn(0f, 0.1f) ?: 0.016f
        val nick = etNickname.text.toString().trim().ifEmpty { "你这瓜保熟吗" }
        prefs.edit()
            .putFloat(OverlayService.KEY_MAX_RANGE, maxRange)
            .putFloat(OverlayService.KEY_WIND_FACTOR, windFactor)
            .putFloat(OverlayService.KEY_UNITS_PER_WIDTH, unitsWidth)
            .putFloat(OverlayService.KEY_AUTO_WIND_K, autoK)
            .putString(OverlayService.KEY_SELF_NICKNAME, nick)
            .apply()
    }
}
