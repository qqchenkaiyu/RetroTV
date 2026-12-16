package com.retrotv.gamebox

import android.content.pm.ActivityInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.emu.InputMapper
import com.retrotv.gamebox.emu.RetroCore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class EmulatorActivity : AppCompatActivity(), GLSurfaceView.Renderer {

    companion object {
        const val EXTRA_ROM = "rom"
        const val EXTRA_SYSTEM = "system"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KEY = "key"
        private const val MAX_W = 1024
        private const val MAX_H = 1024
        private const val VS = "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv;" +
            "void main(){ vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }"
        private const val FS = "precision mediump float; varying vec2 vUv; uniform sampler2D uTex;" +
            "void main(){ gl_FragColor = texture2D(uTex, vUv); }"
    }

    private lateinit var glView: GLSurfaceView
    private lateinit var statusText: TextView
    private var frameBuf: ByteBuffer? = null

    @Volatile private var core: Long = 0L
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var sampleRate = 44100
    private var audioThread: Thread? = null

    private var keyName = "game"
    private var gameTitle = "游戏"
    private var menuShowing = false

    // GL state (GL thread only)
    private var prog = 0
    private var aPos = 0
    private var aUv = 0
    private var uTex = 0
    private var texId = 0
    private var texW = 0
    private var texH = 0
    private var glReady = false
    private var frameCount = 0
    private val verts = FloatArray(16)
    private val vertBuf: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Input state
    private val pressedKeys = HashSet<Int>()
    private var axisMask = 0
    private var lastMask = 0

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        InputMapper.load(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        val rom = intent.getStringExtra(EXTRA_ROM)
        val system = intent.getStringExtra(EXTRA_SYSTEM) ?: "gba"
        gameTitle = intent.getStringExtra(EXTRA_TITLE) ?: "游戏"
        keyName = intent.getStringExtra(EXTRA_KEY) ?: "game"
        if (rom == null) {
            finish()
            return
        }

        frameBuf = ByteBuffer.allocateDirect(MAX_W * MAX_H * 4).order(ByteOrder.nativeOrder())

        val root = FrameLayout(this)
        glView = GLSurfaceView(this)
        glView.setEGLContextClientVersion(2)
        glView.setRenderer(this)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        root.addView(glView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        statusText = TextView(this).apply {
            text = "正在加载 $gameTitle …"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        root.addView(statusText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        setContentView(root)
        startCore(rom, system)
    }

    private fun startCore(rom: String, system: String) {
        val coreFile = RetroCore.coreForSystem(system)
        Thread {
            try {
                val libPath = File(applicationInfo.nativeLibraryDir, coreFile).absolutePath
                val systemDir = GameStore.systemDir(this).absolutePath
                val saveDir = GameStore.savesDir(this).absolutePath
                val h = RetroCore.nativeLoad(libPath)
                if (h == 0L) {
                    fail("核心加载失败：$coreFile")
                    return@Thread
                }
                RetroCore.nativeSetDirs(h, systemDir, saveDir)
                RetroCore.nativeInit(h)
                val ok = RetroCore.nativeLoadGame(h, rom)
                if (!ok) {
                    RetroCore.nativeUnload(h)
                    fail("ROM 加载失败（街机游戏需要完整 romset，NeoGeo 还需要 neogeo.zip BIOS 放到 system 目录）")
                    return@Thread
                }
                val av = IntArray(4)
                RetroCore.nativeAvInfo(h, av)
                val sr = av[3]
                if (sr in 8000..192000) sampleRate = sr
                val sram = File(saveDir, "$keyName.srm")
                if (sram.exists()) {
                    try {
                        RetroCore.nativeSetSaveRam(h, sram.readBytes())
                    } catch (_: Throwable) {
                    }
                }
                core = h
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    statusText.visibility = View.GONE
                    running = true
                    startAudio()
                }
            } catch (t: Throwable) {
                fail("加载异常：${t.message}")
            }
        }.start()
    }

    private fun fail(msg: String) {
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            statusText.visibility = View.VISIBLE
            statusText.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            handler.postDelayed({ if (!isFinishing) finish() }, 2500)
        }
    }

    // ---------------- audio ----------------

    private fun startAudio() {
        val sr = sampleRate
        val ch = AudioFormat.CHANNEL_OUT_STEREO
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sr, ch, enc)
        val bufSize = maxOf(minBuf * 4, 16384)
        val track = AudioTrack(AudioManager.STREAM_MUSIC, sr, ch, enc, bufSize, AudioTrack.MODE_STREAM)
        track.play()
        val buf = ShortArray(2048)
        audioThread = Thread {
            try {
                while (running) {
                    val h = core
                    if (h == 0L) break
                    val n = RetroCore.nativeReadAudio(h, buf, 1024)
                    if (n > 0) track.write(buf, 0, n * 2)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                    track.release()
                } catch (_: Throwable) {
                }
            }
        }.also { it.start() }
    }

    // ---------------- GL renderer ----------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        prog = buildProgram()
        aPos = GLES20.glGetAttribLocation(prog, "aPos")
        aUv = GLES20.glGetAttribLocation(prog, "aUv")
        uTex = GLES20.glGetUniformLocation(prog, "uTex")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        texW = 0
        texH = 0
        glReady = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val h = core
        if (h == 0L || !running || !glReady) return

        if (!paused) {
            RetroCore.nativeRunFrame(h)
            frameCount++
            if (frameCount % 600 == 0) saveSram(h)
        }

        val buf = frameBuf ?: return
        val packed = RetroCore.nativeCopyFrame(h, buf)
        if (packed == 0) return
        val w = packed and 0xFFFF
        val hh = packed ushr 16
        if (w <= 0 || hh <= 0) return

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        buf.position(0)
        if (w != texW || hh != texH) {
            texW = w
            texH = hh
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, hh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        } else {
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, hh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        }

        val vw = glView.width
        val vh = glView.height
        if (vw == 0 || vh == 0) return
        val videoAspect = w.toFloat() / hh.toFloat()
        val viewAspect = vw.toFloat() / vh.toFloat()
        var sx = 1f
        var sy = 1f
        if (viewAspect > videoAspect) sx = videoAspect / viewAspect else sy = viewAspect / videoAspect

        verts[0] = -sx; verts[1] = -sy; verts[2] = 0f; verts[3] = 1f
        verts[4] = sx; verts[5] = -sy; verts[6] = 1f; verts[7] = 1f
        verts[8] = -sx; verts[9] = sy; verts[10] = 0f; verts[11] = 0f
        verts[12] = sx; verts[13] = sy; verts[14] = 1f; verts[15] = 0f
        vertBuf.position(0)
        vertBuf.put(verts)
        vertBuf.position(0)

        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(uTex, 0)

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        vertBuf.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertBuf)
        vertBuf.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, vertBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    private fun buildProgram(): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VS)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FS)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            throw RuntimeException("GL link failed: " + GLES20.glGetProgramInfoLog(p))
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            throw RuntimeException("GL compile failed: " + GLES20.glGetShaderInfoLog(s))
        }
        return s
    }

    // ---------------- input ----------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN) showPauseMenu()
            return true
        }
        val bit = InputMapper.mapKey(code)
        if (bit >= 0) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (pressedKeys.add(code)) updateMask()
                KeyEvent.ACTION_UP -> if (pressedKeys.remove(code)) updateMask()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_MOVE) {
            val src = event.source
            if ((src and InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK) {
                val m = InputMapper.axisMask(event)
                if (m != axisMask) {
                    axisMask = m
                    updateMask()
                }
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun updateMask() {
        var mask = axisMask
        for (code in pressedKeys) {
            val bit = InputMapper.mapKey(code)
            if (bit >= 0) mask = mask or (1 shl bit)
        }
        if (mask != lastMask) {
            lastMask = mask
            android.util.Log.d("RetroTV", "input mask=$mask")
            val h = core
            if (h != 0L) RetroCore.nativeSetButtons(h, mask)
        }
    }

    // ---------------- pause menu / saves ----------------

    private fun showPauseMenu() {
        if (menuShowing) return
        val h = core
        if (h == 0L) {
            finish()
            return
        }
        menuShowing = true
        paused = true
        val items = arrayOf("继续游戏", "保存即时存档", "读取即时存档", "删除即时存档", "保存 SRAM 存档", "退出游戏")
        AlertDialog.Builder(this, R.style.DarkDialog)
            .setTitle("$gameTitle — 暂停")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> Unit
                    1 -> showSlotDialog("保存到哪个槽位") { saveState(it) }
                    2 -> showSlotDialog("读取哪个槽位") { loadState(it) }
                    3 -> showSlotDialog("删除哪个槽位") { deleteState(it) }
                    4 -> {
                        saveSram(h)
                        toast("SRAM 已保存")
                    }
                    5 -> finish()
                }
            }
            .setOnDismissListener {
                paused = false
                menuShowing = false
            }
            .show()
    }

    private fun stateFile(slot: Int): File = File(GameStore.statesDir(this), "${keyName}_s$slot.state")
    private fun legacyStateFile(): File = File(GameStore.statesDir(this), "$keyName.state")

    private fun stateLabel(slot: Int): String {
        val f = stateFile(slot).takeIf { it.exists() } ?: legacyStateFile().takeIf { slot == 1 && it.exists() }
        return if (f == null) "槽位 $slot（空）" else {
            val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
            "槽位 $slot（$t · ${f.length() / 1024}KB）"
        }
    }

    private fun showSlotDialog(title: String, action: (Int) -> Unit) {
        val labels = (1..3).map { stateLabel(it) }.toTypedArray()
        AlertDialog.Builder(this, R.style.DarkDialog)
            .setTitle(title)
            .setItems(labels) { _, which -> action(which + 1) }
            .show()
    }

    private fun saveState(slot: Int) {
        val h = core
        if (h == 0L) return
        val size = RetroCore.nativeSerializeSize(h)
        if (size <= 0) {
            toast("该核心不支持即时存档")
            return
        }
        val data = ByteArray(size)
        if (RetroCore.nativeSerialize(h, data)) {
            try {
                stateFile(slot).writeBytes(data)
                if (slot == 1) legacyStateFile().writeBytes(data)
                toast("已保存到槽位 $slot")
            } catch (t: Throwable) {
                toast("写入失败：${t.message}")
            }
        } else {
            toast("保存失败")
        }
    }

    private fun loadState(slot: Int) {
        val h = core
        if (h == 0L) return
        val f = stateFile(slot).takeIf { it.exists() } ?: legacyStateFile().takeIf { slot == 1 && it.exists() }
        if (f == null) {
            toast("槽位 $slot 还没有存档")
            return
        }
        try {
            val ok = RetroCore.nativeUnserialize(h, f.readBytes())
            toast(if (ok) "已读取槽位 $slot" else "读取失败（存档与当前游戏不匹配）")
        } catch (t: Throwable) {
            toast("读取失败：${t.message}")
        }
    }

    private fun deleteState(slot: Int) {
        val a = stateFile(slot)
        val b = legacyStateFile().takeIf { slot == 1 }
        if ((!a.exists()) && (b == null || !b.exists())) {
            toast("槽位 $slot 本来就是空的")
            return
        }
        a.delete()
        b?.delete()
        toast("已删除槽位 $slot")
    }

    private fun saveSram(h: Long) {
        try {
            val buf = ByteArray(262144)
            val n = RetroCore.nativeGetSaveRam(h, buf)
            if (n > 0) File(GameStore.savesDir(this), "$keyName.srm").writeBytes(buf.copyOf(n))
        } catch (_: Throwable) {
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        glView.onResume()
        paused = false
    }

    override fun onPause() {
        paused = true
        glView.onPause()
        val h = core
        if (h != 0L) saveSram(h)
        super.onPause()
    }

    override fun onDestroy() {
        running = false
        paused = true
        try {
            glView.onPause()
        } catch (_: Throwable) {
        }
        audioThread?.let { t ->
            try {
                t.join(1500)
            } catch (_: InterruptedException) {
            }
        }
        val h = core
        core = 0L
        if (h != 0L) {
            saveSram(h)
            RetroCore.nativeUnload(h)
        }
        super.onDestroy()
    }
}
