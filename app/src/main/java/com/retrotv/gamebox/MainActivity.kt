package com.retrotv.gamebox

import android.content.Intent
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.ui.GameAdapter
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var rv: RecyclerView
    private lateinit var emptyView: View
    private lateinit var tvCount: TextView
    private lateinit var tvPad: TextView
    private lateinit var btnLibrary: Button
    private val games = mutableListOf<Game>()
    private lateinit var adapter: GameAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rv = findViewById(R.id.rvGames)
        emptyView = findViewById(R.id.emptyView)
        tvCount = findViewById(R.id.tvCount)
        tvPad = findViewById(R.id.tvPad)
        btnLibrary = findViewById(R.id.btnLibrary)

        rv.layoutManager = GridLayoutManager(this, 5)
        rv.setHasFixedSize(true)
        adapter = GameAdapter(games) { startGame(it) }
        rv.adapter = adapter

        btnLibrary.setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        games.clear()
        games.addAll(GameStore.load(this).filter { File(it.file).exists() })
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
        tvCount.text = if (games.isEmpty()) "" else "共 ${games.size} 个游戏"
        updateGamepadStatus()
        if (games.isNotEmpty()) {
            rv.post { rv.layoutManager?.findViewByPosition(0)?.requestFocus() }
        } else {
            btnLibrary.requestFocus()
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
