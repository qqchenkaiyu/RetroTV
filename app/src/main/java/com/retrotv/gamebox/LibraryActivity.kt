package com.retrotv.gamebox

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.RepoClient
import java.io.File

class LibraryActivity : AppCompatActivity() {

    private lateinit var etRepoUrl: EditText
    private lateinit var etCacheLimit: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvRepoName: TextView
    private lateinit var llRemote: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)

        etRepoUrl = findViewById(R.id.etRepoUrl)
        etCacheLimit = findViewById(R.id.etCacheLimit)
        tvStatus = findViewById(R.id.tvStatus)
        tvRepoName = findViewById(R.id.tvRepoName)
        llRemote = findViewById(R.id.llRemote)
        val btnFetch = findViewById<Button>(R.id.btnFetch)
        val btnSaveCache = findViewById<Button>(R.id.btnSaveCache)

        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val saved = prefs.getString("repo_url", "").orEmpty()
        etRepoUrl.setText(if (saved.isBlank()) DEFAULT_REPO_URL else saved)
        etRepoUrl.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        etCacheLimit.setText(GameStore.cacheLimit(this).toString())

        refreshStatus()

        btnFetch.setOnClickListener { scanNetworkRepo() }
        findViewById<Button>(R.id.btnRemap).setOnClickListener {
            startActivity(Intent(this, RemapActivity::class.java))
        }
        btnSaveCache.setOnClickListener {
            val value = etCacheLimit.text.toString().trim().toIntOrNull()
            if (value == null || value < 1) {
                Toast.makeText(this, "请输入 1-200 之间的数字", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            GameStore.setCacheLimit(this, value)
            val evicted = GameStore.enforceCacheLimit(this, GameStore.cacheLimit(this))
            refreshStatus()
            Toast.makeText(
                this,
                "已保存：最多保留 ${GameStore.cacheLimit(this)} 个游戏${if (evicted > 0) "，清理了 $evicted 个旧缓存" else ""}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        etCacheLimit.setText(GameStore.cacheLimit(this).toString())
        refreshStatus()
    }

    private fun refreshStatus() {
        tvStatus.text = "应用 ROM 目录：${GameStore.romsDir(this).absolutePath}\n" +
            "网络扫描只加入游戏信息，不下载 ROM；启动游戏时按需下载，" +
            "当前最多缓存 ${GameStore.cacheLimit(this)} 个。"
    }

    private fun scanNetworkRepo() {
        val url = etRepoUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "请先填写资源库 JSON 地址"
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("repo_url", url).apply()
        tvStatus.text = "正在扫描资源库（只读取游戏列表，不下载 ROM）…"
        tvRepoName.text = ""
        llRemote.removeAllViews()
        Thread {
            try {
                val repo = RepoClient.fetchIndex(url)
                var added = 0
                for (g in repo.games) {
                    val cache = GameStore.cachePathFor(this, g.id, g.url, g.system)
                    val coverFile = g.cover?.let { url ->
                        val f = File(GameStore.coversDir(this), g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png")
                        if (RepoClient.downloadCover(url, f)) f else null
                    }
                    val game = Game(
                        id = g.id,
                        title = g.title,
                        system = g.system,
                        file = cache.absolutePath,
                        source = repo.name,
                        size = g.size,
                        cover = coverFile?.absolutePath,
                        url = g.url
                    )
                    if (GameStore.add(this, game)) added++
                }
                GameStore.enforceCacheLimit(this, GameStore.cacheLimit(this))
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    tvStatus.text = "扫描完成：新增 $added 个游戏，资源库共 ${repo.games.size} 个。" +
                        "游戏只在启动时按需下载，本地最多缓存 ${GameStore.cacheLimit(this)} 个。"
                    tvRepoName.text = "资源库：${repo.name}"
                    val names = repo.games.take(12).joinToString("\n") { "· ${it.title}  [${GameStore.systemLabel(it.system)}]" }
                    val summary = TextView(this).apply {
                        text = names + if (repo.games.size > 12) "\n… 其余 ${repo.games.size - 12} 个见游戏厅" else ""
                        textSize = 15f
                        setTextColor(0xFF9FB0D0.toInt())
                        setPadding(0, dp(8), 0, 0)
                        gravity = Gravity.TOP or Gravity.START
                    }
                    llRemote.addView(summary)
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing) tvStatus.text = "扫描失败：${t.message}"
                }
            }
        }.start()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val DEFAULT_REPO_URL = "http://192.168.1.3:8000/index.json"
    }
}
