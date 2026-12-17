package com.retrotv.gamebox

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.emu.InputMapper
import com.retrotv.gamebox.emu.RetroCore
import com.retrotv.gamebox.ui.CardDialog
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

class EmulatorActivity : AppCompatActivity(), GLSurfaceView.Renderer {

    companion object {
        const val EXTRA_ROM = "rom"
        const val EXTRA_SYSTEM = "system"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KEY = "key"
        private const val MAX_W = 1024
        private const val MAX_H = 1024
        private const val THUMB_W = 160
        private const val VS = "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv;" +
            "void main(){ vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }"
        private const val FS = "precision mediump float; varying vec2 vUv; uniform sampler2D uTex;" +
            "void main(){ gl_FragColor = texture2D(uTex, vUv); }"
        /**
         * 高清增强：在片元着色器里做 scale2x（按像素画规律把斜线/边缘补齐），
         * 再在像素内部做双线性过渡，消除非整数倍拉伸的颗粒/毛刺感。
         * 纹理需为 GL_NEAREST，采样坐标全部手动对齐纹素中心。
         */
        private const val FS_SMOOTH =
            "precision mediump float;" +
            "varying vec2 vUv; uniform sampler2D uTex; uniform vec2 uTexel;" +
            "void main(){" +
            "  vec2 pix = vUv / uTexel;" +
            "  vec2 f = fract(pix);" +
            "  vec2 c = (floor(pix) + 0.5) * uTexel;" +
            "  vec4 E = texture2D(uTex, c);" +
            "  vec4 A = texture2D(uTex, c - vec2(0.0, uTexel.y));" +
            "  vec4 I = texture2D(uTex, c + vec2(0.0, uTexel.y));" +
            "  vec4 D = texture2D(uTex, c - vec2(uTexel.x, 0.0));" +
            "  vec4 F = texture2D(uTex, c + vec2(uTexel.x, 0.0));" +
            "  vec4 e0 = E; vec4 e1 = E; vec4 e2 = E; vec4 e3 = E;" +
            "  bool upDiff = distance(E, I) > 0.01;" +
            "  bool dnDiff = distance(E, A) > 0.01;" +
            "  if (distance(A, D) < 0.01 && upDiff) e0 = A;" +
            "  if (distance(A, F) < 0.01 && upDiff) e1 = A;" +
            "  if (distance(D, I) < 0.01 && dnDiff) e2 = I;" +
            "  if (distance(F, I) < 0.01 && dnDiff) e3 = I;" +
            "  vec4 top = mix(e0, e1, f.x);" +
            "  vec4 bot = mix(e2, e3, f.x);" +
            "  gl_FragColor = mix(top, bot, f.y);" +
            "}"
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
    /** 主线程设置 > 0 后，GL 线程下一帧把当前画面写成该槽位的缩略图。 */
    @Volatile private var pendingThumbSlot = 0

    // GL state (GL thread only)
    private var prog = 0
    private var progSmooth = 0
    private var uTexelLoc = 0
    private var aPos = 0
    private var aUv = 0
    private var uTex = 0
    private var uTexSmooth = 0
    private var texId = 0
    private var texW = 0
    private var texH = 0
    private var glReady = false
    private var frameCount = 0

    /** 画面平滑模式：0=关 1=双线性 2=高清（scale2x），volatile 供 GL 线程读取。 */
    @Volatile private var smoothMode = 2
    private val verts = FloatArray(16)
    private val vertBuf: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    // Input state
    private val pressedKeys = HashSet<Int>()
    private var axisMask = 0
    private var lastMask = 0

    // 加速 / FPS
    @Volatile private var fastForward = false
    @Volatile private var speedMultiplier = 2f
    @Volatile private var showFps = false
    private var speedCarry = 0f
    private var lastSramFrame = 0
    @Volatile private var audioTrack: AudioTrack? = null
    private lateinit var fpsText: TextView
    private var fpsFrames = 0
    private var fpsSince = 0L

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        InputMapper.load(this)
        fastForward = EmulatorSettings.fastForward(this)
        speedMultiplier = EmulatorSettings.speed(this)
        showFps = EmulatorSettings.showFps(this)
        smoothMode = EmulatorSettings.smoothMode(this)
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
            setPadding(60, 40, 60, 40)
            setBackgroundColor(0xCC000000.toInt())
        }
        root.addView(statusText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        fpsText = TextView(this).apply {
            text = ""
            textSize = 16f
            setTextColor(0xFFB2FF59.toInt())
            setBackgroundColor(0x99000000.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(
            fpsText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = 24
                rightMargin = 36
            }
        )

        setContentView(root)
        startCore(rom, system)
    }

    private fun startCore(rom: String, system: String) {
        val primary = RetroCore.coreForSystem(system)
        Thread {
            try {
                val systemDir = GameStore.systemDir(this).absolutePath
                val saveDir = GameStore.savesDir(this).absolutePath
                // ROM 缺失或为 0 字节时直接给出明确提示，
                // 而不是让核心报含糊的 "ROM is missing or too small"。
                val romFile = File(rom)
                if (!romFile.exists() || romFile.length() == 0L) {
                    fail(
                        "ROM 文件不可用：${romFile.name}\n" +
                            "存在：${romFile.exists()}，大小：${if (romFile.exists()) "${romFile.length()} 字节" else "无"}\n" +
                            "路径：$rom\n请删除该缓存后重新下载。"
                    )
                    return@Thread
                }
                // GBC/GB 先用 Gambatte，失败时回退到同样支持 GB/GBC 的 mGBA。
                val candidates = if (system == "gbc" || system == "gb") {
                    listOf("libretro_gambatte.so", "libretro_mgba.so")
                } else listOf(primary)

                var h = 0L
                var ok = false
                var tried = ""
                var coreMissing = false
                for (cf in candidates) {
                    tried = cf
                    val libPath = File(applicationInfo.nativeLibraryDir, cf).absolutePath
                    if (!File(libPath).exists()) {
                        coreMissing = true
                        continue
                    }
                    h = RetroCore.nativeLoad(libPath)
                    if (h == 0L) continue
                    RetroCore.nativeSetDirs(h, systemDir, saveDir)
                    RetroCore.nativeInit(h)
                    ok = RetroCore.nativeLoadGame(h, rom)
                    if (ok) break
                    RetroCore.nativeUnload(h)
                    h = 0L
                }
                if (h == 0L || !ok) {
                    val msg = if (coreMissing) {
                        "核心缺失：找不到 $tried\n请安装包含该核心的 APK 版本"
                    } else {
                        loadErrorMessage(system, tried, rom)
                    }
                    fail(msg)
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
                    applySpeedToAudio()
                    applyFpsVisibility()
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
            handler.postDelayed({ if (!isFinishing) finish() }, 3500)
        }
    }

    /**
     * 加载失败时给出可诊断的信息：核心名、文件大小、扩展名与路径，
     * 方便判断是 ROM 本身损坏、扩展名不匹配，还是核心缺失。
     */
    private fun loadErrorMessage(system: String, triedCore: String, rom: String): String {
        val f = File(rom)
        val sizeKb = if (f.exists()) "${f.length() / 1024} KB" else "文件不存在"
        val ext = f.extension.lowercase().ifEmpty { "无扩展名" }
        val coreName = when (system) {
            "gba" -> "mGBA"
            "gbc", "gb" -> "Gambatte"
            "arcade" -> "FBNeo"
            "nes", "fc" -> "FCEUmm"
            "snes", "sfc" -> "Snes9x"
            "md", "genesis", "megadrive" -> "Genesis Plus GX"
            else -> "mGBA"
        }
        val head = "加载失败：$coreName 无法载入该文件\n" +
            "文件：${f.name}（$ext，$sizeKb）\n" +
            "路径：$rom"
        return when (system) {
            "arcade" -> head + "\n街机需要完整 romset（.zip），NeoGeo 还需把 neogeo.zip 放到系统 files/system 目录"
            "gbc", "gb" -> head + "\nGBC 游戏需要 .gbc/.gb 文件；已尝试 Gambatte 与 mGBA 两个核心"
            "gba" -> head + "\nGBA 游戏需要 .gba 文件"
            "nes", "fc" -> head + "\nFC 游戏需要 .nes 文件"
            "snes", "sfc" -> head + "\nSFC 游戏需要 .sfc 或 .smc 文件"
            "md", "genesis", "megadrive" -> head + "\nMD 游戏需要 .md 或 .gen 文件"
            else -> head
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
        audioTrack = track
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
                if (audioTrack === track) audioTrack = null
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

    /**
     * 加速时核心每画面推进多帧，产生的音频样本也会变多。
     * 同步提高 AudioTrack 播放速率，避免音频堆积导致音画不同步（音调会升高，符合快进的常规表现）。
     */
    private fun applySpeedToAudio() {
        val track = audioTrack ?: return
        try {
            val rate = (sampleRate * (if (fastForward) speedMultiplier else 1f)).toInt()
                .coerceIn(8000, 192000)
            track.setPlaybackRate(rate)
        } catch (_: Throwable) {
        }
    }

    private fun applyFpsVisibility() {
        fpsText.visibility = if (showFps && running && !paused) View.VISIBLE else View.GONE
        if (fpsText.visibility == View.VISIBLE) {
            fpsFrames = 0
            fpsSince = android.os.SystemClock.elapsedRealtime()
            fpsText.text = "— FPS"
        }
    }

    /** 在 GL 线程统计每秒绘制帧数，主线程显示。 */
    private fun updateFps() {
        if (fpsText.visibility != View.VISIBLE) return
        fpsFrames++
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - fpsSince
        if (elapsed >= 1000L) {
            val fps = (fpsFrames * 1000L / elapsed).toInt()
            runOnUiThread { fpsText.text = "$fps FPS" }
            fpsFrames = 0
            fpsSince = now
        }
    }

    // ---------------- GL renderer ----------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        prog = buildProgram(FS)
        progSmooth = buildProgram(FS_SMOOTH)
        aPos = GLES20.glGetAttribLocation(prog, "aPos")
        aUv = GLES20.glGetAttribLocation(prog, "aUv")
        uTex = GLES20.glGetUniformLocation(prog, "uTex")
        uTexSmooth = GLES20.glGetUniformLocation(progSmooth, "uTex")
        uTexelLoc = GLES20.glGetUniformLocation(progSmooth, "uTexel")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        applySmoothFilter()
        texW = 0
        texH = 0
        glReady = true
    }

    /** 根据平滑模式切换纹理插值器（需在 GL 线程调用）。 */
    private fun applySmoothFilter() {
        if (texId == 0) return
        val filter = if (smoothMode == 1) GLES20.GL_LINEAR else GLES20.GL_NEAREST
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val h = core
        if (h == 0L || !running || !glReady) return

        if (!paused) {
            // 加速：每个显示帧推进多帧核心逻辑；小数倍率用累加器平滑处理。
            val effectiveSpeed = if (fastForward) speedMultiplier else 1f
            val total = effectiveSpeed + speedCarry
            val frames = total.toInt()
            speedCarry = total - frames
            repeat(frames.coerceAtLeast(1)) {
                RetroCore.nativeRunFrame(h)
                frameCount++
            }
            if (frameCount - lastSramFrame >= 600) {
                lastSramFrame = frameCount
                saveSram(h)
            }
        }

        val buf = frameBuf ?: return
        val packed = RetroCore.nativeCopyFrame(h, buf)
        if (packed == 0) return
        val w = packed and 0xFFFF
        val hh = packed ushr 16
        if (w <= 0 || hh <= 0) return
        // 存档缩略图：GL 线程持有 frameBuf 与尺寸，在纹理上传前把当前帧缩成小图落盘。
        val thumbSlot = pendingThumbSlot
        if (thumbSlot > 0) {
            pendingThumbSlot = 0
            saveStateThumb(thumbSlot, buf, w, hh)
        }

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

        GLES20.glUseProgram(if (smoothMode == 2) progSmooth else prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        if (smoothMode == 2) {
            GLES20.glUniform1i(uTexSmooth, 0)
            GLES20.glUniform2f(uTexelLoc, 1f / w.toFloat(), 1f / hh.toFloat())
        } else {
            GLES20.glUniform1i(uTex, 0)
        }

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        vertBuf.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertBuf)
        vertBuf.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, vertBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
        updateFps()
    }

    private fun buildProgram(fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VS)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        // 固定属性位置，两套程序共用同一份顶点/UV 缓冲。
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glBindAttribLocation(p, 1, "aUv")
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
        val items = arrayOf(
            "继续游戏",
            "${if (fastForward) "关闭" else "开启"}加速（当前 ${EmulatorSettings.formatSpeed(speedMultiplier)}）",
            "加速倍率：${EmulatorSettings.formatSpeed(speedMultiplier)}（点击切换）",
            "FPS 显示：${if (showFps) "开" else "关"}（点击切换）",
            "画面平滑：${EmulatorSettings.smoothLabel(smoothMode)}（点击切换）",
            "设置（缓存 / 手柄 / 加速 / FPS）",
            "保存即时存档",
            "读取即时存档",
            "删除即时存档",
            "保存 SRAM 存档",
            "退出游戏"
        )
        AlertDialog.Builder(this, R.style.DarkDialog)
            .setTitle("$gameTitle — 暂停")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> Unit
                    1 -> toggleFastForward()
                    2 -> cycleSpeed()
                    3 -> toggleFps()
                    4 -> cycleSmoothMode()
                    5 -> startActivity(Intent(this, SettingsActivity::class.java))
                    6 -> showSlotDialog("保存到哪个槽位") { saveState(it) }
                    7 -> showSlotDialog("读取哪个槽位") { loadState(it) }
                    8 -> showSlotDialog("删除哪个槽位") { deleteState(it) }
                    9 -> {
                        saveSram(h)
                        toast("SRAM 已保存")
                    }
                    10 -> finish()
                }
            }
            .setOnDismissListener {
                paused = false
                menuShowing = false
                applyFpsVisibility()
            }
            .show()
    }

    private fun toggleFastForward() {
        fastForward = !fastForward
        EmulatorSettings.setFastForward(this, fastForward)
        applySpeedToAudio()
        toast("加速已${if (fastForward) "开启" else "关闭"}（${EmulatorSettings.formatSpeed(speedMultiplier)}）")
    }

    private fun cycleSpeed() {
        speedMultiplier = EmulatorSettings.SPEEDS.firstOrNull { it > speedMultiplier + 0.001f }
            ?: EmulatorSettings.SPEEDS.first()
        EmulatorSettings.setSpeed(this, speedMultiplier)
        applySpeedToAudio()
        toast("加速倍率：${EmulatorSettings.formatSpeed(speedMultiplier)}")
    }

    private fun toggleFps() {
        showFps = !showFps
        EmulatorSettings.setShowFps(this, showFps)
        applyFpsVisibility()
        toast("FPS 显示已${if (showFps) "开启" else "关闭"}")
    }

    /** 循环切换画面平滑：关 → 标准 → 高清，立即生效并持久化。 */
    private fun cycleSmoothMode() {
        smoothMode = (smoothMode + 1) % 3
        EmulatorSettings.setSmoothMode(this, smoothMode)
        glView.queueEvent { applySmoothFilter() }
        toast("画面平滑：${EmulatorSettings.smoothLabel(smoothMode)}")
    }

    private fun stateFile(slot: Int): File = File(GameStore.statesDir(this), "${keyName}_s$slot.state")
    private fun stateThumbFile(slot: Int): File = File(GameStore.statesDir(this), "${keyName}_s$slot.png")
    private fun legacyStateFile(): File = File(GameStore.statesDir(this), "$keyName.state")

    /** GL 线程调用：把 frameBuf 里的 RGBA 帧转成 ARGB 并缩放成缩略图写入槽位 png。 */
    private fun saveStateThumb(slot: Int, buf: ByteBuffer, w: Int, hh: Int) {
        try {
            val count = w * hh
            if (count <= 0 || buf.capacity() < count * 4) return
            val bytes = ByteArray(count * 4)
            buf.position(0)
            buf.get(bytes)
            val px = IntArray(count)
            var o = 0
            for (i in 0 until count) {
                val r = bytes[o].toInt() and 0xFF
                val g = bytes[o + 1].toInt() and 0xFF
                val b = bytes[o + 2].toInt() and 0xFF
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                o += 4
            }
            val full = Bitmap.createBitmap(px, w, hh, Bitmap.Config.ARGB_8888)
            val th = (hh * THUMB_W.toFloat() / w).roundToInt().coerceAtLeast(1)
            val thumb = Bitmap.createScaledBitmap(full, THUMB_W, th, true)
            if (thumb !== full) full.recycle()
            val out = stateThumbFile(slot)
            out.parentFile?.mkdirs()
            val tmp = File(out.absolutePath + ".part")
            tmp.outputStream().use { thumb.compress(Bitmap.CompressFormat.PNG, 100, it) }
            thumb.recycle()
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun stateLabel(slot: Int): String {
        val f = stateFile(slot).takeIf { it.exists() } ?: legacyStateFile().takeIf { slot == 1 && it.exists() }
        return if (f == null) "槽位 $slot（空）" else {
            val t = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
            "槽位 $slot（$t · ${f.length() / 1024}KB）"
        }
    }

    private fun showSlotDialog(title: String, action: (Int) -> Unit) {
        lateinit var cd: CardDialog
        val rows = (1..3).map { slot ->
            slotRow(slot) {
                cd.dismiss()
                action(slot)
            }
        }
        cd = CardDialog(
            this,
            boardWidthRatio = 0.58f,
            onShow = { CardDialog.focusInTouchMode(rows.firstOrNull()) }
        )
        cd.card.setPadding(cd.dp(20), cd.dp(16), cd.dp(20), cd.dp(16))
        cd.card.addView(TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, cd.dp(8))
        })
        rows.forEach { row ->
            cd.card.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = cd.dp(6) })
        }
        cd.show()
    }

    /** 存档槽位行：左侧缩略图（无图时占位）+ 右侧槽位/时间/大小。 */
    private fun slotRow(slot: Int, onClick: () -> Unit): View {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setBackgroundResource(R.drawable.selector_tile)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(112), dp(80))
            setBackgroundColor(0xFF0B0F1C.toInt())
        }
        val iv = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "槽位 $slot 缩略图"
        }
        var loaded = false
        val tf = stateThumbFile(slot)
        if (tf.exists() && tf.length() > 0) {
            val bmp = BitmapFactory.decodeFile(tf.absolutePath)
            if (bmp != null) {
                iv.setImageBitmap(bmp)
                loaded = true
            }
        }
        box.addView(iv)
        if (!loaded) {
            box.addView(TextView(this).apply {
                text = "无缩略图"
                textSize = 12f
                setTextColor(0xFF6B7894.toInt())
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            })
        }
        val label = TextView(this).apply {
            text = stateLabel(slot)
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(14), 0, 0, 0)
        }
        row.addView(box)
        row.addView(label)
        row.setOnClickListener { onClick() }
        return row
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
                // 交给 GL 线程下一帧截当前画面存缩略图（主线程不碰 GL 用的 frameBuf）。
                pendingThumbSlot = slot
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
        stateThumbFile(slot).delete()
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
        // 从游戏内进入设置页返回后，立即应用最新配置
        fastForward = EmulatorSettings.fastForward(this)
        speedMultiplier = EmulatorSettings.speed(this)
        showFps = EmulatorSettings.showFps(this)
        smoothMode = EmulatorSettings.smoothMode(this)
        glView.queueEvent { applySmoothFilter() }
        InputMapper.load(this)
        glView.onResume()
        paused = false
        applySpeedToAudio()
        applyFpsVisibility()
    }

    override fun onPause() {
        paused = true
        pressedKeys.clear()
        updateMask()
        applyFpsVisibility()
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
