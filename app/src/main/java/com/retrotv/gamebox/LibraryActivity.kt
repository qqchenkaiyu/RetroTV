package com.retrotv.gamebox

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.RepoClient
import java.io.File

class LibraryActivity : AppCompatActivity() {

    private lateinit var etRepoUrl: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvRepoName: TextView
    private lateinit var llRemote: LinearLayout

    private var downloading = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) importFromTree(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)

        etRepoUrl = findViewById(R.id.etRepoUrl)
        tvStatus = findViewById(R.id.tvStatus)
        tvRepoName = findViewById(R.id.tvRepoName)
        llRemote = findViewById(R.id.llRemote)
        val btnFetch = findViewById<Button>(R.id.btnFetch)
        val btnImport = findViewById<Button>(R.id.btnImport)
        val btnRescan = findViewById<Button>(R.id.btnRescan)

        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        etRepoUrl.setText(prefs.getString("repo_url", ""))
        tvStatus.text = "应用 ROM 目录：${GameStore.romsDir(this).absolutePath}"

        btnFetch.setOnClickListener { fetchRepo() }
        btnImport.setOnClickListener { pickFolder.launch(null) }
        btnRescan.setOnClickListener {
            val added = GameStore.scanRomsDir(this)
            tvStatus.text = "扫描完成：新增 $added 个游戏（目录：${GameStore.romsDir(this).absolutePath}）"
        }
    }

    private fun fetchRepo() {
        val url = etRepoUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "请先填写资源库 JSON 地址（http://…/index.json 或本机文件路径）"
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("repo_url", url).apply()
        tvStatus.text = "正在拉取列表…"
        llRemote.removeAllViews()
        tvRepoName.text = ""
        Thread {
            try {
                val repo = RepoClient.fetchIndex(url)
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    tvStatus.text = "拉取成功"
                    tvRepoName.text = "资源库：${repo.name}（${repo.games.size} 个游戏）· 点击条目下载"
                    llRemote.removeAllViews()
                    if (repo.games.isEmpty()) {
                        tvRepoName.text = "资源库：${repo.name}（没有游戏条目）"
                    }
                    for (g in repo.games) addRemoteRow(g, repo.name)
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing) tvStatus.text = "拉取失败：${t.message}"
                }
            }
        }.start()
    }

    private fun addRemoteRow(g: RepoClient.RemoteGame, repoName: String) {
        val ctx = this
        val dest = File(GameStore.romsDir(ctx), safeFileName(g))
        val exists = dest.exists()
        val row = TextView(ctx).apply {
            isFocusable = true
            isClickable = true
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = getDrawable(R.drawable.selector_tile)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            text = rowText(g, exists, repoName)
        }
        row.setOnClickListener { startDownload(g, row, repoName) }
        llRemote.addView(row)
    }

    private fun rowText(g: RepoClient.RemoteGame, exists: Boolean, repoName: String): String {
        val size = if (g.size > 0) " · ${fmtSize(g.size)}" else ""
        val prefix = if (exists) "✓ 已下载  " else "⬇ 下载  "
        return "$prefix${g.title}  [${GameStore.systemLabel(g.system)}]$size"
    }

    private fun startDownload(g: RepoClient.RemoteGame, row: TextView, repoName: String) {
        if (downloading) {
            tvStatus.text = "已有下载任务进行中，请稍候…"
            return
        }
        downloading = true
        val ctx = this
        val dest = File(GameStore.romsDir(ctx), safeFileName(g))
        Thread {
            try {
                runOnUiThread { if (!isFinishing) row.text = "⏳ 0%  ${g.title}" }
                RepoClient.download(g.url, dest, g.size, g.sha1) { pct ->
                    runOnUiThread { if (!isFinishing) row.text = "⏳ $pct%  ${g.title}" }
                }
                var coverFile: File? = null
                if (!g.cover.isNullOrBlank()) {
                    val cf = File(GameStore.coversDir(ctx), g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".img")
                    if (RepoClient.downloadCover(g.cover, cf)) coverFile = cf
                }
                val added = GameStore.add(
                    ctx,
                    Game(
                        id = g.id, title = g.title, system = g.system,
                        file = dest.absolutePath, source = repoName,
                        cover = coverFile?.absolutePath
                    )
                )
                runOnUiThread {
                    if (!isFinishing) {
                        row.text = rowText(g, true, repoName)
                        tvStatus.text = if (added) "已添加到游戏库：${g.title}" else "文件已存在：${g.title}"
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing) {
                        row.text = "✗ 下载失败  ${g.title}（${t.message}）"
                        tvStatus.text = "下载失败：${t.message}"
                    }
                }
            } finally {
                downloading = false
            }
        }.start()
    }

    private fun safeFileName(g: RepoClient.RemoteGame): String {
        val ext = g.url.substringBefore('?').substringAfterLast('.', "").lowercase()
            .takeIf { it in listOf("gba", "gbc", "gb", "zip", "nes", "sfc", "smc") }
            ?: when (g.system) {
                "gba" -> "gba"
                "gbc", "gb" -> "gbc"
                "nes", "fc" -> "nes"
                "snes", "sfc" -> "sfc"
                else -> "zip"
            }
        val base = g.id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "game_${System.currentTimeMillis()}" }
        return if (base.lowercase().endsWith(".$ext")) base else "$base.$ext"
    }

    // ---------------- local import (SAF) ----------------

    private fun importFromTree(uri: Uri) {
        tvStatus.text = "正在从所选文件夹导入…"
        Thread {
            var copied = 0
            var failed = 0
            try {
                val root = DocumentFile.fromTreeUri(this, uri)
                if (root == null) {
                    runOnUiThread { tvStatus.text = "无法读取所选文件夹" }
                    return@Thread
                }
                val destDir = GameStore.romsDir(this)
                val queue = ArrayDeque<Pair<DocumentFile, Int>>()
                queue.add(root to 0)
                var visited = 0
                while (queue.isNotEmpty() && visited < 500) {
                    val (doc, depth) = queue.removeFirst()
                    visited++
                    if (doc.isDirectory) {
                        if (depth < 4) {
                            for (child in doc.listFiles()) queue.add(child to depth + 1)
                        }
                    } else if (doc.isFile) {
                        val name = doc.name ?: continue
                        if (GameStore.systemForFile(name) == null) continue
                        try {
                            val out = File(destDir, name.replace(Regex("[\\\\/:*?\"<>|]"), "_"))
                            contentResolver.openInputStream(doc.uri)?.use { input ->
                                out.outputStream().use { input.copyTo(it) }
                            } ?: throw java.io.IOException("无法打开文件")
                            copied++
                        } catch (_: Throwable) {
                            failed++
                        }
                    }
                }
                val added = GameStore.scanRomsDir(this)
                runOnUiThread {
                    if (!isFinishing) {
                        tvStatus.text = "导入完成：复制 $copied 个文件，新增 $added 个游戏" +
                            if (failed > 0) "，失败 $failed 个" else ""
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { if (!isFinishing) tvStatus.text = "导入失败：${t.message}" }
            }
        }.start()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmtSize(b: Long): String = when {
        b >= 1024 * 1024 -> String.format("%.1f MB", b / 1024.0 / 1024.0)
        b >= 1024 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }
}
