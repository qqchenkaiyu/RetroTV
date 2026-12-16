package com.retrotv.gamebox

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.Pinyin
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
    private lateinit var searchBox: View
    private lateinit var tvSearch: TextView
    private lateinit var tvSearchHint: TextView
    private lateinit var categoryButtons: Map<String, Button>

    /** 当前搜索词：拼音首字母（大写）或中文关键字。 */
    private var searchQuery = ""
    /** 若搜索词是中文，则匹配走中文包含逻辑（而非首字母）。 */
    private var chineseQuery = ""
    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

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
        searchBox = findViewById(R.id.searchBox)
        tvSearch = findViewById(R.id.tvSearch)
        tvSearchHint = findViewById(R.id.tvSearchHint)
        Pinyin.ensureLoaded(this)
        searchBox.setOnClickListener { showSearchDialog() }
        searchBox.setOnFocusChangeListener { _, focused ->
            tvSearchHint.text = if (focused) "OK 输入" else "OK 输入"
            searchBox.alpha = if (focused) 1f else 0.85f
        }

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
                if (searchQuery.isNotEmpty()) {
                    searchQuery = ""
                    chineseQuery = ""
                    renderSearchBox()
                }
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
        val byCategory = when (currentCategory) {
            "gba" -> allGames.filter { it.system == "gba" }
            "gbc" -> allGames.filter { it.system == "gbc" || it.system == "gb" }
            "fc" -> allGames.filter { it.system == "nes" || it.system == "fc" }
            "sfc" -> allGames.filter { it.system == "sfc" || it.system == "snes" }
            "md" -> allGames.filter { it.system == "md" || it.system == "genesis" || it.system == "megadrive" }
            "arcade" -> allGames.filter { it.system == "arcade" }
            else -> allGames
        }
        games.addAll(filterBySearch(byCategory, searchQuery))
        categoryButtons.forEach { (category, button) ->
            button.isSelected = category == currentCategory
            button.alpha = if (category == currentCategory) 1f else 0.62f
        }
        // 记住当前焦点所在的游戏位置，刷新后恢复，避免焦点被拉回顶部。
        val focusedPosition = if (focus) -1 else currentFocusedPosition()
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
        val suffix = if (RepoScanManager.isRunning()) "（扫描中）" else ""
        val catName = if (currentCategory == "all") "全部" else currentCategory.uppercase()
        tvCount.text = if (allGames.isEmpty()) "" else
            if (searchQuery.isEmpty()) "$catName ${games.size} / ${allGames.size} 个游戏$suffix"
            else "搜索「$searchQuery」命中 ${games.size} 个 · $catName 共 ${byCategory.size} 个$suffix"
        renderSearchBox()
        updateGamepadStatus()
        if (focus) {
            if (games.isNotEmpty()) {
                rv.post { rv.layoutManager?.findViewByPosition(0)?.requestFocus() }
            } else if (searchQuery.isNotEmpty()) {
                // 搜索没命中时把焦点留在搜索框上，方便继续退格改词。
                searchBox.requestFocus()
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

    /**
     * 首字母搜索。优先级：
     * 1) 连续首字母（KD → 口袋妖怪），字母越多结果越少；
     * 2) 首字母子序列（KY → 口…怪…，更宽松的兜底）；
     * 3) 中文关键字直接包含。
     */
    private fun filterBySearch(list: List<Game>, query: String): List<Game> {
        if (query.isEmpty()) return list
        if (chineseQuery.isNotEmpty()) {
            return list.filter { Pinyin.matchesChinese(it.title, chineseQuery) }
        }
        val q = query.uppercase()
        val compact = list.filter { Pinyin.matchesCompact(it.title, q) }
        if (compact.isNotEmpty()) return compact
        val sub = list.filter { Pinyin.matchesSubsequence(it.title, q) }
        if (sub.isNotEmpty()) return sub
        return list.filter { Pinyin.matchesChinese(it.title, query) }
    }

    private fun renderSearchBox() {
        if (searchQuery.isEmpty()) {
            tvSearch.text = "按首字母搜索（如 KD = 口袋妖怪）"
            tvSearch.setTextColor(0xFF8A98B8.toInt())
        } else {
            tvSearch.text = searchQuery
            tvSearch.setTextColor(0xFFFFC857.toInt())
        }
    }

    /** 输入变化时刷新列表（防抖 120ms，避免连打字母时每个键都重排一次网格）。 */
    private fun onSearchChanged(query: String) {
        searchQuery = query.uppercase()
        searchRunnable?.let { searchHandler.removeCallbacks(it) }
        val r = Runnable {
            searchRunnable = null
            applyCategory()
        }
        searchRunnable = r
        searchHandler.postDelayed(r, 120)
    }

    private fun clearSearch() {
        searchRunnable?.let { searchHandler.removeCallbacks(it) }
        searchRunnable = null
        if (searchQuery.isEmpty()) return
        searchQuery = ""
        chineseQuery = ""
        applyCategory()
    }

    /**
     * 自绘的搜索输入框（不依赖系统输入法）：电视/投影上没有软键盘，
     * 遥控器数字键 2~9 按手机 T9 映射成字母（2=ABC … 9=WXYZ），
     * 外接实体键盘/手柄的 A~Z 直接输入，返回键退格，长按返回清空。
     */
    private inner class SearchInputView : TextView(this@MainActivity) {
        init {
            setTextColor(0xFFFFC857.toInt())
            textSize = 34f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(40, 24, 40, 24)
            setBackgroundResource(R.drawable.bg_search_input)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            return object : BaseInputConnection(this@SearchInputView, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val t = text?.toString() ?: ""
                    val letters = t.filter { it in 'a'..'z' || it in 'A'..'Z' }.uppercase()
                    if (letters.isNotEmpty()) {
                        chineseQuery = ""
                        searchQuery += letters
                        refresh()
                        return true
                    }
                    // 直接输入中文（外接键盘或中文输入法）：按中文关键字搜。
                    val cn = t.filter { it in '\u4E00'..'\u9FFF' }
                    if (cn.isNotEmpty()) {
                        chineseQuery = cn
                        searchQuery = cn
                        refresh()
                        return true
                    }
                    if (t.isNotEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            "请输入拼音首字母（如 KD = 口袋妖怪），或直接输入中文",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    var n = beforeLength
                    while (n > 0 && searchQuery.isNotEmpty()) {
                        searchQuery = searchQuery.dropLast(1)
                        n--
                    }
                    refresh()
                    return true
                }
            }
        }

        private fun refresh() {
            text = searchQuery.ifEmpty { "输入拼音首字母（2=ABC … 9=WXYZ）" }
            onSearchChanged(searchQuery)
        }

        private fun keyLetter(keyCode: Int): String? {
            if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                return ('A' + (keyCode - KeyEvent.KEYCODE_A)).toString()
            }
            return t9Letter(keyCode)
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
            val letter = keyLetter(keyCode)
            if (letter != null) {
                if (event != null && event.isLongPress) {
                    // 长按数字键不重复输入，避免 "777" 变一串 P
                    return true
                }
                chineseQuery = ""
                searchQuery += letter
                refresh()
                return true
            }
            when (keyCode) {
                // 电视遥控器没有独立退格键，这里同时接管 DEL 和 BACK（对话框里 BACK 先退格，
                // 再按一次才关闭），符合"打错字母改一下"的直觉。
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> {
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = searchQuery.dropLast(1)
                        refresh()
                    }
                    return true
                }
                KeyEvent.KEYCODE_SPACE -> return true
                KeyEvent.KEYCODE_BACK -> {
                    if (event != null && event.isLongPress) {
                        // 长按返回：清空搜索词
                        if (searchQuery.isNotEmpty()) {
                            searchQuery = ""
                            refresh()
                        }
                        return true
                    }
                    // 短按返回：先退一个字母，字母用完才退出对话框
                    if (searchQuery.isNotEmpty()) {
                        searchQuery = searchQuery.dropLast(1)
                        refresh()
                        return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (searchQuery.isNotEmpty()) {
                    searchQuery = ""
                    refresh()
                }
                return true
            }
            return super.onKeyLongPress(keyCode, event)
        }
    }

    /** 遥控器数字键 → 字母（T9）。长按数字键返回空，交给系统处理（如长按 0 输入符号）。 */
    private fun t9Letter(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_2 -> "ABC"
        KeyEvent.KEYCODE_3 -> "DEF"
        KeyEvent.KEYCODE_4 -> "GHI"
        KeyEvent.KEYCODE_5 -> "JKL"
        KeyEvent.KEYCODE_6 -> "MNO"
        KeyEvent.KEYCODE_7 -> "PQRS"
        KeyEvent.KEYCODE_8 -> "TUV"
        KeyEvent.KEYCODE_9 -> "WXYZ"
        else -> null
    }

    private fun showSearchDialog() {
        val input = SearchInputView()
        input.text = searchQuery.ifEmpty { "输入拼音首字母（2=ABC … 9=WXYZ）" }
        input.setTextColor(if (searchQuery.isEmpty()) 0xFF8A98B8.toInt() else 0xFFFFC857.toInt())

        val tip = TextView(this).apply {
            text = "遥控器数字键：2=ABC 3=DEF 4=GHI 5=JKL 6=MNO 7=PQRS 8=TUV 9=WXYZ\n" +
                "例：KD = 口袋妖怪 · 每多打一个字母，结果越少\n" +
                "返回键 退格 · 长按返回 清空 · 外接键盘可直接打字母"
            textSize = 14f
            setTextColor(0xFF9FB0D0.toInt())
            setPadding(40, 8, 40, 0)
            setLineSpacing(4f, 1f)
        }

        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 40, 48, 40)
            addView(TextView(this@MainActivity).apply {
                text = "搜索游戏（中文首字母）"
                textSize = 22f
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 20)
            })
            addView(input)
            addView(tip)
        }

        val dialog = android.app.AlertDialog.Builder(this, R.style.DarkDialog)
            .setView(wrap)
            .setOnDismissListener {
                // 关闭对话框时把焦点还给列表（有结果）或搜索框
                if (games.isNotEmpty()) {
                    rv.post { rv.layoutManager?.findViewByPosition(0)?.requestFocus() }
                } else {
                    searchBox.requestFocus()
                }
            }
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            input.requestFocus()
            // 不弹系统输入法：电视/投影上没软键盘，弹了反而挡住列表
            try {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(input.windowToken, 0)
            } catch (_: Throwable) {
            }
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.62).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        dialog.show()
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
        // 搜索状态下长按返回键：一键清空搜索词
        if (keyCode == KeyEvent.KEYCODE_BACK && searchQuery.isNotEmpty() && event != null && event.isLongPress) {
            clearSearch()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && searchQuery.isNotEmpty()) {
            clearSearch()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

}
