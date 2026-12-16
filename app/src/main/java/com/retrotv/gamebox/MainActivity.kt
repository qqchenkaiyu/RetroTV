package com.retrotv.gamebox

import android.content.Intent
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.RepoClient
import com.retrotv.gamebox.data.RepoScanManager
import com.retrotv.gamebox.emu.InputMapper
import com.retrotv.gamebox.ui.GameAdapter
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var rv: RecyclerView
    private lateinit var emptyView: View
    private lateinit var tvCount: TextView
    private lateinit var tvPad: TextView
    private lateinit var btnLibrary: Button
    private lateinit var btnSettings: Button
    private lateinit var categoryButtons: Map<String, Button>

    private val allGames = mutableListOf<Game>()
    private val games = mutableListOf<Game>()
    private var currentCategory = "all"
    private lateinit var adapter: GameAdapter

    /** 扫描期间的自动刷新不能抢走用户当前的焦点位置。 */
    private var lastGamepadCheckAt = 0L
    private var gamepadStatusCached: String? = null

    private val scanListener: (RepoScanManager.State) -> Unit = {
        runOnUiThread {
            // 扫描进行中不重读整个游戏库（上千条 JSON 会拖慢电视），
            // 只在扫描真正结束时刷新一次。
            if (!RepoScanManager.isRunning()) {
                reload(focus = false)
            } else {
                val suffix = "（扫描中）"
                tvCount.text = if (allGames.isEmpty()) "" else
                    "$currentCategory ${games.size} / ${allGames.size} 个游戏$suffix"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        InputMapper.load(this)

        rv = findViewById(R.id.rvGames)
        emptyView = findViewById(R.id.emptyView)
        tvCount = findViewById(R.id.tvCount)
        tvPad = findViewById(R.id.tvPad)
        btnLibrary = findViewById(R.id.btnLibrary)
        btnSettings = findViewById(R.id.btnSettings)

        categoryButtons = mapOf(
            "all" to findViewById(R.id.catAll),
            "gba" to findViewById(R.id.catGba),
            "gbc" to findViewById(R.id.catGbc),
            "fc" to findViewById(R.id.catFc),
            "sfc" to findViewById(R.id.catSfc),
            "md" to findViewById(R.id.catMd),
            "arcade" to findViewById(R.id.catArcade)
        )
        categoryButtons.forEach { (category, button) ->
            button.setOnClickListener {
                currentCategory = category
                applyCategory()
            }
        }

        rv.layoutManager = GridLayoutManager(this, 5)
        rv.setHasFixedSize(true)
        adapter = GameAdapter(games) { startGame(it) }
        rv.adapter = adapter

        btnLibrary.setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java))
        }
        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Only JSON repository games are supported now; remove legacy local imports.
        GameStore.removeAllLocal(this)
    }

    override fun onStart() {
        super.onStart()
        RepoScanManager.addListener(scanListener)
    }

    override fun onStop() {
        RepoScanManager.removeListener(scanListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload(focus: Boolean = true) {
        allGames.clear()
        // Network games stay in the library even when their local cache has been evicted.
        allGames.addAll(GameStore.load(this).filter {
            !it.url.isNullOrBlank() || File(it.file).exists()
        })
        applyCategory(focus)
    }

    private fun applyCategory(focus: Boolean = true) {
        games.clear()
        games.addAll(when (currentCategory) {
            "gba" -> allGames.filter { it.system == "gba" }
            "gbc" -> allGames.filter { it.system == "gbc" || it.system == "gb" }
            "fc" -> allGames.filter { it.system == "nes" || it.system == "fc" }
            "sfc" -> allGames.filter { it.system == "sfc" || it.system == "snes" }
            "md" -> allGames.filter { it.system == "md" || it.system == "genesis" || it.system == "megadrive" }
            "arcade" -> allGames.filter { it.system == "arcade" }
            else -> allGames
        })
        categoryButtons.forEach { (category, button) ->
            button.isSelected = category == currentCategory
            button.alpha = if (category == currentCategory) 1f else 0.62f
        }
        // 记住当前焦点所在的游戏位置，刷新后恢复，避免焦点被拉回顶部。
        val focusedPosition = if (focus) -1 else currentFocusedPosition()
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
        val suffix = if (RepoScanManager.isRunning()) "（扫描中）" else ""
        tvCount.text = if (allGames.isEmpty()) "" else "$currentCategory ${games.size} / ${allGames.size} 个游戏$suffix"
        updateGamepadStatus()
        if (focus) {
            if (games.isNotEmpty()) {
                rv.post { rv.layoutManager?.findViewByPosition(0)?.requestFocus() }
            } else {
                btnLibrary.requestFocus()
            }
        } else if (focusedPosition >= 0) {
            // 扫描期间列表会不断增长，恢复到用户原来停留的那一项。
            rv.post {
                val pos = focusedPosition.coerceAtMost(games.size - 1)
                if (pos >= 0) rv.layoutManager?.findViewByPosition(pos)?.requestFocus()
            }
        }
    }

    /** 当前获得焦点的游戏在列表中的位置，没有焦点时返回 -1。 */
    private fun currentFocusedPosition(): Int {
        val focused = rv.findFocus() ?: return -1
        val holder = rv.getChildViewHolder(focused)
        return holder?.adapterPosition ?: -1
    }

    private fun updateGamepadStatus() {
        // 手柄连接状态变化不频繁，缓存 5 秒，避免每次刷新都枚举输入设备。
        val now = System.currentTimeMillis()
        if (now - lastGamepadCheckAt < 5000L && gamepadStatusCached != null) {
            tvPad.text = gamepadStatusCached
            return
        }
        lastGamepadCheckAt = now
        val im = getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager
        val names = mutableListOf<String>()
        for (id in im.inputDeviceIds) {
            val d = im.getInputDevice(id) ?: continue
            val sources = d.sources
            val isPad = (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (isPad && !d.isVirtual) names.add(d.name)
        }
        gamepadStatusCached = if (names.isEmpty()) "未检测到手柄（可用遥控器）" else "手柄: " + names.joinToString(" / ")
        tvPad.text = gamepadStatusCached
    }

    private fun startGame(g: Game) {
        val local = File(g.file)
        // 只有「文件存在且非空」才算已下载。上次下载被中断会留下 0 字节文件，
        // 若只判断 exists() 就会跳过下载直接进模拟器，然后被核心报
        // "ROM is missing or too small"。
        val cached = local.exists() && local.length() > 0
        if (!cached && !g.url.isNullOrBlank()) {
            downloadAndStart(g, local)
        } else {
            GameStore.touch(this, g.id)
            launchEmulator(g)
        }
    }

    /** Download only the selected ROM, then launch. Old downloads are evicted at 20. */
    private fun downloadAndStart(g: Game, local: File) {
        val url = g.url ?: return
        Toast.makeText(this, "正在下载：${g.title}", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                RepoClient.download(url, local, g.size, null) { pct ->
                    runOnUiThread { tvCount.text = "正在下载 ${g.title} $pct%" }
                }
                GameStore.touch(this@MainActivity, g.id)
                val evicted = GameStore.enforceCacheLimit(this@MainActivity, GameStore.cacheLimit(this@MainActivity))
                runOnUiThread {
                    if (evicted > 0) {
                        Toast.makeText(this@MainActivity, "已清理 $evicted 个旧缓存游戏", Toast.LENGTH_SHORT).show()
                    }
                    launchEmulator(g)
                }
            } catch (t: Throwable) {
                // 失败时清掉半成品，避免下次被当成「已下载」而跳过下载。
                try {
                    local.delete()
                    File(local.absolutePath + ".part").delete()
                } catch (_: Throwable) {
                }
                android.util.Log.w("RetroTV", "download failed for ${g.id}: ${t.message}")
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "下载失败：${t.message}", Toast.LENGTH_LONG).show()
                    reload()
                }
            }
        }.start()
    }

    private fun launchEmulator(g: Game) {
        val i = Intent(this, EmulatorActivity::class.java)
        i.putExtra(EmulatorActivity.EXTRA_ROM, g.file)
        i.putExtra(EmulatorActivity.EXTRA_SYSTEM, g.system)
        i.putExtra(EmulatorActivity.EXTRA_TITLE, g.title)
        i.putExtra(EmulatorActivity.EXTRA_KEY, g.id.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        startActivity(i)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            startActivity(Intent(this, LibraryActivity::class.java))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

}
