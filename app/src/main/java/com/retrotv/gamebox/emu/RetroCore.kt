package com.retrotv.gamebox.emu

import java.nio.ByteBuffer

/**
 * JNI wrapper around libretro_bridge.so (retro_bridge.c).
 * One core instance is active at a time.
 */
object RetroCore {

    init {
        System.loadLibrary("retro_bridge")
    }

    @JvmStatic external fun nativeLoad(path: String): Long
    @JvmStatic external fun nativeSetDirs(h: Long, systemDir: String, saveDir: String)
    @JvmStatic external fun nativeInit(h: Long)
    @JvmStatic external fun nativeLoadGame(h: Long, romPath: String): Boolean
    @JvmStatic external fun nativeRunFrame(h: Long)
    @JvmStatic external fun nativeCopyFrame(h: Long, out: ByteBuffer): Int
    @JvmStatic external fun nativeSetButtons(h: Long, mask: Int)
    @JvmStatic external fun nativeReset(h: Long)
    @JvmStatic external fun nativeAvInfo(h: Long, out: IntArray)
    @JvmStatic external fun nativeSerializeSize(h: Long): Int
    @JvmStatic external fun nativeSerialize(h: Long, out: ByteArray): Boolean
    @JvmStatic external fun nativeUnserialize(h: Long, data: ByteArray): Boolean
    @JvmStatic external fun nativeGetSaveRam(h: Long, out: ByteArray): Int
    @JvmStatic external fun nativeSetSaveRam(h: Long, data: ByteArray)
    @JvmStatic external fun nativeReadAudio(h: Long, out: ShortArray, frames: Int): Int
    @JvmStatic external fun nativeUnload(h: Long)

    fun coreForSystem(system: String): String = when (system) {
        "gba" -> "libretro_mgba.so"
        "gbc", "gb" -> "libretro_gambatte.so"
        "arcade" -> "libretro_fbneo.so"
        "nes", "fc" -> "libretro_fceumm.so"
        "snes", "sfc" -> "libretro_snes9x.so"
        "md", "genesis", "megadrive" -> "libretro_genesis_plus_gx.so"
        else -> "libretro_mgba.so"
    }
}
