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

    private val scanListener: (RepoScanManager.State) -> Unit = {
        runOnUiThread { reload(focus = false) }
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
            "arcade" -> allGames.filter { it.system == "arcade" }
            else -> allGames
        })
        categoryButtons.forEach { (category, button) ->
            button.isSelected = category == currentCategory
            button.alpha = if (category == currentCategory) 1f else 0.62f
        }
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
        }
    }

    private fun updateGamepadStatus() {
        val im = getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager
        val names = mutableListOf<String>()
        for (id in im.inputDeviceIds) {
            val d = im.getInputDevice(id) ?: continue
            val sources = d.sources
            val isPad = (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (isPad && !d.isVirtual) names.add(d.name)
        }
        tvPad.text = if (names.isEmpty()) "未检测到手柄（可用遥控器）" else "手柄: " + names.joinToString(" / ")
    }

    private fun startGame(g: Game) {
        val local = File(g.file)
        if (!local.exists() && !g.url.isNullOrBlank()) {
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
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "下载失败：${t.message}", Toast.LENGTH_SHORT).show()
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
