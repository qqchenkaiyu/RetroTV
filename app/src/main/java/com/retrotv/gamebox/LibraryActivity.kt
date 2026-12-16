package com.retrotv.gamebox

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.RepoScanManager

class LibraryActivity : AppCompatActivity() {

    private lateinit var etRepoUrl: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvScanDetail: TextView
    private lateinit var tvRepoName: TextView
    private lateinit var llRemote: LinearLayout
    private lateinit var pbScan: ProgressBar
    private lateinit var btnFetch: Button

    private val scanListener: (RepoScanManager.State) -> Unit = { state ->
        runOnUiThread { renderScanState(state) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)

        etRepoUrl = findViewById(R.id.etRepoUrl)
        tvStatus = findViewById(R.id.tvStatus)
        tvScanDetail = findViewById(R.id.tvScanDetail)
        tvRepoName = findViewById(R.id.tvRepoName)
        llRemote = findViewById(R.id.llRemote)
        pbScan = findViewById(R.id.pbScan)
        btnFetch = findViewById(R.id.btnFetch)

        val prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val saved = prefs.getString("repo_url", "").orEmpty()
        etRepoUrl.setText(if (saved.isBlank()) DEFAULT_REPO_URL else saved)
        etRepoUrl.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI

        btnFetch.setOnClickListener { scanNetworkRepo() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        renderScanState(RepoScanManager.snapshot())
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
        renderScanState(RepoScanManager.snapshot())
    }

    private fun defaultStatus(): String =
        "应用 ROM 目录：${GameStore.romsDir(this).absolutePath}\n" +
            "网络扫描只加入游戏信息，不下载 ROM；启动游戏时按需下载，" +
            "当前最多缓存 ${GameStore.cacheLimit(this)} 个。"

    private fun renderScanState(s: RepoScanManager.State) {
        pbScan.visibility = if (s.running || (s.total > 0 && s.current > 0)) View.VISIBLE else View.GONE
        pbScan.max = if (s.total > 0) s.total else 100
        pbScan.progress = if (s.total > 0) s.current else 0
        btnFetch.isEnabled = !s.running
        tvStatus.text = s.message.ifBlank { defaultStatus() }
        tvScanDetail.text = s.detail
        tvScanDetail.visibility = if (s.detail.isBlank()) View.GONE else View.VISIBLE
    }

    private fun scanNetworkRepo() {
        val url = etRepoUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "请先填写资源库 JSON 地址"
            return
        }
        if (RepoScanManager.isRunning()) {
            tvStatus.text = "已有扫描任务在进行中"
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("repo_url", url).apply()
        tvRepoName.text = ""
        llRemote.removeAllViews()
        RepoScanManager.start(this, url)
    }

    companion object {
        const val DEFAULT_REPO_URL = "http://192.168.1.3:8000/index.json"
    }
}
