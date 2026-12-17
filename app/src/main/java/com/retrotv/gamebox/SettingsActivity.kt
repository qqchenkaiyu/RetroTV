package com.retrotv.gamebox

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.data.GameStore

class SettingsActivity : AppCompatActivity() {

    private lateinit var etCacheLimit: EditText
    private lateinit var tvScanThreads: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        etCacheLimit = findViewById(R.id.etCacheLimit)
        tvScanThreads = findViewById(R.id.tvScanThreads)
        etCacheLimit.setText(GameStore.cacheLimit(this).toString())

        findViewById<Button>(R.id.btnSpeedToggle).setOnClickListener {
            EmulatorSettings.setFastForward(this, !EmulatorSettings.fastForward(this))
            render()
        }
        findViewById<Button>(R.id.btnSpeedRate).setOnClickListener {
            val cur = EmulatorSettings.speed(this)
            val next = EmulatorSettings.SPEEDS.firstOrNull { it > cur + 0.001f }
                ?: EmulatorSettings.SPEEDS.first()
            EmulatorSettings.setSpeed(this, next)
            render()
        }
        findViewById<Button>(R.id.btnFpsToggle).setOnClickListener {
            EmulatorSettings.setShowFps(this, !EmulatorSettings.showFps(this))
            render()
        }
        findViewById<Button>(R.id.btnSmoothToggle).setOnClickListener {
            val next = (EmulatorSettings.smoothMode(this) + 1) % 3
            EmulatorSettings.setSmoothMode(this, next)
            render()
        }
        findViewById<Button>(R.id.btnScanThreadsDown).setOnClickListener {
            EmulatorSettings.setScanThreads(this, EmulatorSettings.scanThreads(this) - 1)
            render()
        }
        findViewById<Button>(R.id.btnScanThreadsUp).setOnClickListener {
            EmulatorSettings.setScanThreads(this, EmulatorSettings.scanThreads(this) + 1)
            render()
        }
        findViewById<Button>(R.id.btnRemap).setOnClickListener {
            startActivity(Intent(this, RemapActivity::class.java))
        }
        findViewById<Button>(R.id.btnSaveCache).setOnClickListener {
            val value = etCacheLimit.text.toString().trim().toIntOrNull()
            if (value == null || value !in 1..200) {
                Toast.makeText(this, "请输入 1-200 之间的数字", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            GameStore.setCacheLimit(this, value)
            val evicted = GameStore.enforceCacheLimit(this, GameStore.cacheLimit(this))
            Toast.makeText(
                this,
                "已保存：最多保留 ${GameStore.cacheLimit(this)} 个游戏" +
                    if (evicted > 0) "，清理了 $evicted 个旧缓存" else "",
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        render()
    }

    override fun onResume() {
        super.onResume()
        etCacheLimit.setText(GameStore.cacheLimit(this).toString())
        render()
    }

    private fun render() {
        findViewById<Button>(R.id.btnSpeedToggle).text =
            "加速：${if (EmulatorSettings.fastForward(this)) "开" else "关"}"
        findViewById<Button>(R.id.btnSpeedRate).text =
            "加速倍率：${EmulatorSettings.formatSpeed(EmulatorSettings.speed(this))}"
        findViewById<Button>(R.id.btnFpsToggle).text =
            "FPS 显示：${if (EmulatorSettings.showFps(this)) "开" else "关"}"
        findViewById<Button>(R.id.btnSmoothToggle).text =
            "画面平滑：${EmulatorSettings.smoothLabel(EmulatorSettings.smoothMode(this))}"
        tvScanThreads.text = EmulatorSettings.scanThreads(this).toString()
    }
}
