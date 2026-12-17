package com.retrotv.gamebox

import android.content.Context

/**
 * 模拟器设置的全局配置：加速（快进）与 FPS 显示。
 * 设置页与游戏内暂停菜单共用同一份配置。
 */
object EmulatorSettings {

    private const val PREF = "cfg"
    private const val KEY_FF = "fast_forward"
    private const val KEY_SPEED = "speed_mult"
    private const val KEY_FPS = "show_fps"
    private const val KEY_SCAN_THREADS = "scan_threads"
    private const val KEY_SMOOTH = "smooth_mode"

    /** 加速倍率可选项：1x / 1.5x / 2x / 3x / 4x */
    val SPEEDS = floatArrayOf(1f, 1.5f, 2f, 3f, 4f)

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun fastForward(c: Context): Boolean = prefs(c).getBoolean(KEY_FF, false)

    fun setFastForward(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_FF, enabled).apply()
    }

    fun speed(c: Context): Float = prefs(c).getFloat(KEY_SPEED, 2f).coerceIn(1f, 4f)

    fun setSpeed(c: Context, value: Float) {
        prefs(c).edit().putFloat(KEY_SPEED, value.coerceIn(1f, 4f)).apply()
    }

    fun showFps(c: Context): Boolean = prefs(c).getBoolean(KEY_FPS, false)

    fun setShowFps(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_FPS, enabled).apply()
    }

    fun formatSpeed(value: Float): String =
        if (value == value.toInt().toFloat()) "${value.toInt()}x" else "${value}x"

    /** 海报墙显示封面时的实时拉取线程数。低配电视可调小以避免卡顿。 */
    fun scanThreads(c: Context): Int =
        prefs(c).getInt(KEY_SCAN_THREADS, 3).coerceIn(1, 16)

    fun setScanThreads(c: Context, value: Int) {
        prefs(c).edit().putInt(KEY_SCAN_THREADS, value.coerceIn(1, 16)).apply()
    }

    /** 画面平滑：0=关（像素原样） 1=双线性平滑 2=高清增强（scale2x+平滑，默认） */
    fun smoothMode(c: Context): Int = prefs(c).getInt(KEY_SMOOTH, 2).coerceIn(0, 2)

    fun setSmoothMode(c: Context, value: Int) {
        prefs(c).edit().putInt(KEY_SMOOTH, value.coerceIn(0, 2)).apply()
    }

    fun smoothLabel(mode: Int): String = when (mode) {
        0 -> "关"
        1 -> "标准"
        else -> "高清"
    }
}
