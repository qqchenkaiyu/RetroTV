package com.retrotv.gamebox.emu

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import org.json.JSONObject

/**
 * Maps Android key / axis events to libretro joypad bit indices.
 * Libretro button order: B=0 Y=1 SELECT=2 START=3 UP=4 DOWN=5 LEFT=6 RIGHT=7
 *                        A=8 X=9 L=10 R=11 L2=12 R2=13 L3=14 R3=15
 * Mappings are user-configurable and persisted in SharedPreferences.
 */
object InputMapper {
    const val B = 0
    const val Y = 1
    const val SELECT = 2
    const val START = 3
    const val UP = 4
    const val DOWN = 5
    const val LEFT = 6
    const val RIGHT = 7
    const val A = 8
    const val X = 9
    const val L = 10
    const val R = 11
    const val L2 = 12
    const val R2 = 13
    const val L3 = 14
    const val R3 = 15

    private val defaults = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to A,
        KeyEvent.KEYCODE_BUTTON_B to B,
        KeyEvent.KEYCODE_BUTTON_X to X,
        KeyEvent.KEYCODE_BUTTON_Y to Y,
        KeyEvent.KEYCODE_BUTTON_L1 to L,
        KeyEvent.KEYCODE_BUTTON_R1 to R,
        KeyEvent.KEYCODE_BUTTON_L2 to L2,
        KeyEvent.KEYCODE_BUTTON_R2 to R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL to L3,
        KeyEvent.KEYCODE_BUTTON_THUMBR to R3,
        KeyEvent.KEYCODE_BUTTON_START to START,
        KeyEvent.KEYCODE_BUTTON_SELECT to SELECT,
        KeyEvent.KEYCODE_DPAD_UP to UP,
        KeyEvent.KEYCODE_DPAD_DOWN to DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT to RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER to A,
        KeyEvent.KEYCODE_ENTER to A,
        KeyEvent.KEYCODE_NUMPAD_ENTER to A
    )

    private val current = HashMap(defaults)

    fun load(c: Context) {
        current.clear()
        current.putAll(defaults)
        try {
            val raw = c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("input_map", null) ?: return
            val o = JSONObject(raw)
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                current[k.toInt()] = o.getInt(k)
            }
        } catch (_: Throwable) {
        }
    }

    fun save(c: Context) {
        val o = JSONObject()
        current.forEach { (k, v) -> o.put(k.toString(), v) }
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("input_map", o.toString()).apply()
    }

    fun reset() {
        current.clear()
        current.putAll(defaults)
    }

    fun mapping(): Map<Int, Int> = current.toMap()

    fun setMapping(keyCode: Int, bit: Int) {
        val it = current.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value == bit && e.key != keyCode) it.remove()
        }
        current[keyCode] = bit
    }

    fun mapKey(code: Int): Int = current[code] ?: -1

    fun labelForBit(bit: Int): String = when (bit) {
        A -> "A"; B -> "B"; X -> "X"; Y -> "Y"
        L -> "L"; R -> "R"; L2 -> "L2"; R2 -> "R2"
        L3 -> "L3"; R3 -> "R3"
        SELECT -> "SELECT"; START -> "START"
        UP -> "↑"; DOWN -> "↓"; LEFT -> "←"; RIGHT -> "→"
        else -> "未使用"
    }

    fun labelForKey(code: Int): String = try {
        KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
    } catch (_: Throwable) {
        code.toString()
    }

    fun isMappableKey(code: Int): Boolean = code in setOf(
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X,
        KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
        KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT
    )

    /** Computes a libretro joypad mask from joystick axes (left stick, hat, triggers). */
    fun axisMask(event: MotionEvent): Int {
        var mask = 0
        val x = event.getAxisValue(MotionEvent.AXIS_X)
        val y = event.getAxisValue(MotionEvent.AXIS_Y)
        if (x < -0.5f) mask = mask or (1 shl LEFT)
        if (x > 0.5f) mask = mask or (1 shl RIGHT)
        if (y < -0.5f) mask = mask or (1 shl UP)
        if (y > 0.5f) mask = mask or (1 shl DOWN)
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (hx < -0.5f) mask = mask or (1 shl LEFT)
        if (hx > 0.5f) mask = mask or (1 shl RIGHT)
        if (hy < -0.5f) mask = mask or (1 shl UP)
        if (hy > 0.5f) mask = mask or (1 shl DOWN)
        val lt = event.getAxisValue(MotionEvent.AXIS_LTRIGGER)
        val rt = event.getAxisValue(MotionEvent.AXIS_RTRIGGER)
        val brake = event.getAxisValue(MotionEvent.AXIS_BRAKE)
        val gas = event.getAxisValue(MotionEvent.AXIS_GAS)
        if (lt > 0.5f || brake > 0.5f) mask = mask or (1 shl L2)
        if (rt > 0.5f || gas > 0.5f) mask = mask or (1 shl R2)
        return mask
    }
}
