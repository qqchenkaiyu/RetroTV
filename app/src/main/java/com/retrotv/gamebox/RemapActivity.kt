package com.retrotv.gamebox

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.emu.InputMapper

class RemapActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var llRows: LinearLayout
    private var waitingBit: Int? = null

    private val targets = listOf(
        InputMapper.A, InputMapper.B, InputMapper.X, InputMapper.Y,
        InputMapper.L, InputMapper.R, InputMapper.L2, InputMapper.R2,
        InputMapper.L3, InputMapper.R3, InputMapper.SELECT, InputMapper.START,
        InputMapper.UP, InputMapper.DOWN, InputMapper.LEFT, InputMapper.RIGHT
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remap)
        InputMapper.load(this)

        tvStatus = findViewById(R.id.tvRemapStatus)
        llRows = findViewById(R.id.llRemapRows)
        findViewById<Button>(R.id.btnResetMap).setOnClickListener {
            InputMapper.reset()
            InputMapper.save(this)
            waitingBit = null
            render()
            Toast.makeText(this, "已恢复默认按键", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnRemapBack).setOnClickListener { finish() }
        render()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val bit = waitingBit
        if (bit != null && event.action == KeyEvent.ACTION_DOWN && InputMapper.isMappableKey(event.keyCode)) {
            InputMapper.setMapping(event.keyCode, bit)
            InputMapper.save(this)
            waitingBit = null
            render()
            Toast.makeText(
                this,
                "${InputMapper.labelForBit(bit)} ← ${InputMapper.labelForKey(event.keyCode)}",
                Toast.LENGTH_SHORT
            ).show()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun render() {
        llRows.removeAllViews()
        val map = InputMapper.mapping()
        for (bit in targets) {
            val code = map.entries.firstOrNull { it.value == bit }?.key
            val physical = code?.let { InputMapper.labelForKey(it) } ?: "未设置"
            val row = TextView(this).apply {
                text = "${InputMapper.labelForBit(bit).padEnd(6)} ← $physical"
                textSize = 17f
                setTextColor(if (waitingBit == bit) 0xFFFFC857.toInt() else 0xFFFFFFFF.toInt())
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = getDrawable(R.drawable.selector_tile)
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                setOnClickListener {
                    waitingBit = bit
                    render()
                }
            }
            llRows.addView(row)
        }
        tvStatus.text = waitingBit?.let {
            "请按手柄上的物理键，绑定到 ${InputMapper.labelForBit(it)}（返回键可取消）"
        } ?: "选择要重映射的按键，然后按手柄上的物理键。"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
