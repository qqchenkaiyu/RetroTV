package com.retrotv.gamebox.emu

import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Maps Android key / axis events to libretro joypad bit indices.
 * Libretro button order: B=0 Y=1 SELECT=2 START=3 UP=4 DOWN=5 LEFT=6 RIGHT=7
 *                        A=8 X=9 L=10 R=11 L2=12 R2=13 L3=14 R3=15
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

    fun mapKey(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_BUTTON_A -> A
        KeyEvent.KEYCODE_BUTTON_B -> B
        KeyEvent.KEYCODE_BUTTON_X -> X
        KeyEvent.KEYCODE_BUTTON_Y -> Y
        KeyEvent.KEYCODE_BUTTON_L1 -> L
        KeyEvent.KEYCODE_BUTTON_R1 -> R
        KeyEvent.KEYCODE_BUTTON_L2 -> L2
        KeyEvent.KEYCODE_BUTTON_R2 -> R2
        KeyEvent.KEYCODE_BUTTON_THUMBL -> L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> R3
        KeyEvent.KEYCODE_BUTTON_START -> START
        KeyEvent.KEYCODE_BUTTON_SELECT -> SELECT
        KeyEvent.KEYCODE_DPAD_UP -> UP
        KeyEvent.KEYCODE_DPAD_DOWN -> DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> RIGHT
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> A
        else -> -1
    }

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
