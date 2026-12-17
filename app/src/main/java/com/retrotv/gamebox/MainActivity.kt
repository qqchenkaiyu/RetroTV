package com.retrotv.gamebox

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.data.Favorites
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
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySub: TextView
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
    /** 搜索对话框里的「进入结果列表」按钮，文案跟随命中的结果数量更新。 */
    private var searchConfirmButton: Button? = null

    private val allGames = mutableListOf<Game>()
    private val games = mutableListOf<Game>()
    private var currentCategory = "all"
    /** 收藏夹里的游戏 id（存 SharedPreferences，重新扫描不丢）。 */
    private var favoriteIds: Set<String> = emptySet()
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
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySub = findViewById(R.id.tvEmptySub)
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
            "fav" to findViewById(R.id.catFav),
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
        adapter = GameAdapter(
            games,
            onClick = { startGame(it) },
            onLongClick = { showGameMenuDialog(it) },
            isFavorite = { it in favoriteIds },
            onToggleFavorite = { toggleFavorite(it) }
        )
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
        favoriteIds = Favorites.ids(this)
        // Network games stay in the library even when their local cache has been evicted.
        allGames.addAll(GameStore.load(this).filter {
            !it.url.isNullOrBlank() || File(it.file).exists()
        })
        applyCategory(focus)
    }

    private fun applyCategory(focus: Boolean = true) {
        games.clear()
        val byCategory = when (currentCategory) {
            "fav" -> allGames.filter { it.id in favoriteIds }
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
        if (currentCategory == "fav" && searchQuery.isEmpty()) {
            tvEmptyTitle.text = "还没有收藏的游戏"
            tvEmptySub.text = "长按游戏磁贴选「加入收藏」，或点封面左上角 ☆ 直接收藏\n收藏分类可以混合显示各个模拟器的游戏"
        } else {
            tvEmptyTitle.text = "还没有游戏"
            tvEmptySub.text = "按「资源库」扫描网络资源库\n游戏只在启动时按需下载，缓存数量可在「设置」中修改"
        }
        val suffix = if (RepoScanManager.isRunning()) "（扫描中）" else ""
        val catName = when (currentCategory) {
            "all" -> "全部"
            "fav" -> "收藏"
            else -> currentCategory.uppercase()
        }
        tvCount.text = if (allGames.isEmpty()) "" else
            if (searchQuery.isEmpty()) "$catName ${games.size} / ${allGames.size} 个游戏$suffix"
            else "搜索「$searchQuery」命中 ${games.size} 个 · $catName 共 ${byCategory.size} 个$suffix"
        renderSearchBox()
        searchConfirmButton?.text = searchConfirmLabel()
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

    /** 搜索确认按钮文案：让用户看到当前命中了多少个结果。 */
    private fun searchConfirmLabel(): String =
        if (games.isEmpty()) "无匹配结果，请修改关键词" else "进入结果列表（${games.size} 个）"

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
     * 搜索输入框：用真正的 EditText 承接系统输入法（Gboard 等），同时保留遥控器
     * 数字键 2~9 的 T9 映射（2=ABC … 9=WXYZ）和外接键盘 A~Z 直输，
     * 返回键退格，长按返回清空。
     *
     * 不要再用「TextView + 自绘 BaseInputConnection」：实测 Gboard 会拒绝为非 EditText
     * 的自定义编辑器弹键盘（ImeTracker: onFailed at PHASE_IME_ON_SHOW_SOFT_INPUT_TRUE），
     * 改用 EditText 走原生输入连接才能正常弹出并支持中文组词上屏。
     */
    private inner class SearchInputView(private val onConfirm: () -> Unit) : android.widget.EditText(this@MainActivity) {
        private var syncing = false

        init {
            setTextColor(0xFFFFC857.toInt())
            setHintTextColor(0xFF8A98B8.toInt())
            hint = "输入拼音首字母或中文（如 KD）"
            textSize = 34f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(40, 24, 40, 24)
            setBackgroundResource(R.drawable.bg_search_input)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // 横屏下不关掉全屏候选页，Gboard 会把整个屏幕接管成全屏输入页（隐藏对话框）。
            // 保留 IME_ACTION_DONE，让软键盘右下角出现「完成」键，按它可直接进入结果列表。
            imeOptions = EditorInfo.IME_ACTION_DONE or
                EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isFocusable = true
            isFocusableInTouchMode = true
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (syncing) return
                    val raw = s?.toString() ?: ""
                    val cn = raw.filter { it in '\u4E00'..'\u9FFF' }
                    if (cn.isNotEmpty()) {
                        // 直接输入中文（中文输入法上屏或外接键盘）：按中文关键字搜。
                        chineseQuery = cn
                        searchQuery = cn
                    } else {
                        chineseQuery = ""
                        searchQuery = raw.filter { it in 'a'..'z' || it in 'A'..'Z' }.uppercase()
                    }
                    onSearchChanged(searchQuery)
                }
            })
            // 软键盘上的「完成 / 搜索」键：直接进入结果列表。
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    onConfirm()
                    true
                } else false
            }
        }

        /** 用代码改写框内文字（不经 TextWatcher 回灌，避免冲掉输入法组词状态）。 */
        fun setQuery(q: String) {
            syncing = true
            setText(q)
            setSelection(q.length)
            syncing = false
        }

        private fun appendLetter(letter: String) {
            chineseQuery = ""
            searchQuery += letter
            setQuery(searchQuery)
            onSearchChanged(searchQuery)
        }

        private fun backspace() {
            if (chineseQuery.isNotEmpty()) {
                chineseQuery = chineseQuery.dropLast(1)
                searchQuery = chineseQuery
            } else {
                searchQuery = searchQuery.dropLast(1)
            }
            setQuery(searchQuery)
            onSearchChanged(searchQuery)
        }

        private fun clearQuery() {
            chineseQuery = ""
            searchQuery = ""
            setQuery("")
            onSearchChanged("")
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
                appendLetter(letter)
                return true
            }
            when (keyCode) {
                KeyEvent.KEYCODE_SPACE -> return true
                // 遥控器确定键：把对话框收掉、焦点交给结果列表（再按一次 OK 才开始游戏）。
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                    if ((event?.repeatCount ?: 0) == 0) onConfirm()
                    return true
                }
                // 电视遥控器没有独立退格键，这里接管 BACK（对话框里 BACK 先退格，
                // 再按一次才关闭），符合"打错字母改一下"的直觉。
                // DEL/软键盘退格交给 EditText 原生处理，TextWatcher 会同步搜索词。
                KeyEvent.KEYCODE_BACK -> {
                    if (event != null && event.isLongPress) {
                        // 长按返回：清空搜索词
                        if (searchQuery.isNotEmpty()) clearQuery()
                        return true
                    }
                    // 短按返回：先退一个字母，字母用完才退出对话框
                    if (searchQuery.isNotEmpty()) {
                        backspace()
                        return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (searchQuery.isNotEmpty()) clearQuery()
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
        var dialogRef: android.app.AlertDialog? = null

        // 输入完成后的统一出口：结算防抖过滤 → 无结果提示，有结果则关闭对话框并聚焦第一项。
        val confirmSearch = {
            val d = dialogRef
            if (d != null && d.isShowing) {
                searchRunnable?.let {
                    searchHandler.removeCallbacks(it)
                    searchRunnable = null
                    applyCategory(focus = false)
                }
                if (games.isEmpty()) {
                    Toast.makeText(this, "没有匹配的游戏，改一下首字母试试", Toast.LENGTH_SHORT).show()
                } else {
                    d.dismiss()
                    Toast.makeText(this, "共 ${games.size} 个结果：方向键选择，按 OK 开始游戏", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val input = SearchInputView { confirmSearch() }
        input.setQuery(searchQuery)

        val confirmBtn = Button(this).apply {
            id = View.generateViewId()
            text = searchConfirmLabel()
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.selector_button)
            isFocusable = true
            setOnClickListener { confirmSearch() }
        }
        searchConfirmButton = confirmBtn

        val tip = TextView(this).apply {
            text = "弹出系统键盘输入拼音首字母或中文（如 KD = 口袋妖怪），每多打一个字母结果更少\n" +
                "遥控器没键盘时：数字键 2=ABC 3=DEF 4=GHI 5=JKL 6=MNO 7=PQRS 8=TUV 9=WXYZ\n" +
                "确定键 进入结果列表 · 返回键 退格 · 长按返回 清空；进列表后方向键选游戏、按 OK 开始"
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
            addView(confirmBtn, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 })
        }

        val dialog = android.app.AlertDialog.Builder(this, R.style.DarkDialog)
            .setView(wrap)
            .setOnDismissListener {
                // 关闭对话框时把焦点还给列表（先滚到顶部，保证第一项已布局、能拿到焦点）或搜索框
                searchConfirmButton = null
                if (games.isNotEmpty()) {
                    rv.scrollToPosition(0)
                    rv.post { rv.layoutManager?.findViewByPosition(0)?.requestFocus() }
                } else {
                    searchBox.requestFocus()
                }
            }
            .create()
        dialogRef = dialog
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            input.requestFocus()
            // D-pad 向下能走到「进入结果列表」按钮，向上回到输入框。
            input.nextFocusDownId = confirmBtn.id
            confirmBtn.nextFocusUpId = input.id
            // 调起系统键盘：遥控器上没有字母/数字键，靠软键盘输入。
            // 设备没安装任何输入法时弹不出来，下方 T9 逻辑仍可用作兜底。
            // 注意：onShow 回调时对话框窗口还没拿到焦点，InputMethodManager 会把
            // showSoftInput 当成 "view is not served" 直接忽略（logcat 可见），
            // 键盘因此永远不弹；必须等输入连接建立后再请求，并补一次兜底重试。
            try {
                dialog.window?.setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                )
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                input.postDelayed({
                    input.requestFocus()
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                    input.postDelayed({
                        if (!imm.isActive(input)) {
                            input.requestFocus()
                            imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }, 350)
                }, 250)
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
        // findFocus 可能返回 RecyclerView 自身（触摸后焦点落在列表容器）或子视图，
        // 必须沿着 parent 找到直接子项再取 ViewHolder，否则 getChildViewHolder 会抛异常。
        var child: View? = focused
        while (child != null && child.parent !== rv) {
            child = child.parent as? View
        }
        if (child == null) return -1
        val holder = rv.getChildViewHolder(child)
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

    /** 切换收藏并在当前分类下刷新；收藏分类下取消收藏会立即从列表消失。 */
    private fun toggleFavorite(g: Game) {
        val added = Favorites.toggle(this, g.id)
        favoriteIds = Favorites.ids(this)
        Toast.makeText(
            this,
            if (added) "已收藏：${g.title}" else "已取消收藏：${g.title}",
            Toast.LENGTH_SHORT
        ).show()
        applyCategory(focus = false)
        if (games.isEmpty() && currentCategory == "fav") {
            rv.post { categoryButtons["fav"]?.requestFocus() }
        }
    }

    private fun repoUrl(): String =
        getSharedPreferences("cfg", MODE_PRIVATE).getString("repo_url", "").orEmpty()

    private fun menuButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 19f
        setTextColor(0xFFFFFFFF.toInt())
        setBackgroundResource(R.drawable.selector_button)
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (7 * resources.displayMetrics.density).toInt() }
    }

    /** 长按游戏磁贴：收藏 / 立即选图换封面 / 上报错图。 */
    private fun showGameMenuDialog(g: Game) {
        val restorePos = currentFocusedPosition()
        var dialogRef: android.app.Dialog? = null
        val fav = g.id in favoriteIds
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val title = TextView(this).apply {
            text = g.title
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(this).apply {
            text = "系统：${GameStore.systemLabel(g.system)}"
            textSize = 14f
            setTextColor(0xFF9FB0D0.toInt())
            setPadding(0, dp(3), 0, dp(6))
        }
        val btnFav = menuButton(if (fav) "★ 取消收藏" else "☆ 加入收藏") {
            dialogRef?.dismiss()
            toggleFavorite(g)
        }
        val btnCover = menuButton("换一张封面（立即选图）") {
            dialogRef?.dismiss()
            requestCoverCandidates(g, restorePos)
        }
        val btnReport = menuButton("上报封面有误") {
            dialogRef?.dismiss()
            submitCoverReport(g)
        }
        val btnCancel = menuButton("取消") { dialogRef?.dismiss() }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // 消费卡片空白处点击，避免穿透到外层 scrim
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(title)
            addView(sub)
            addView(btnFav)
            addView(btnCover)
            addView(btnReport)
            addView(btnCancel)
        }
        // 用全屏 Dialog + 居中卡片：部分设备（如坚果投影 Android 9）会把普通 wrap 内容对话框
        // 的高度限制到半屏，导致「上报封面有误 / 取消」按钮被裁掉。
        val scrim = FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.48).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
        }
        val dialog = android.app.Dialog(this, R.style.DarkDialog)
        dialogRef = dialog
        dialog.setContentView(scrim)
        scrim.setOnClickListener { dialogRef?.dismiss() }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // 触摸长按打开时仍处于 touch mode，必须让按钮支持在 touch mode 下拿焦点，
            // 否则第一次按 OK 只会落焦、不触发点击。
            btnFav.isFocusableInTouchMode = true
            btnFav.requestFocus()
        }
        dialog.setOnDismissListener { restoreListFocus(restorePos) }
        dialog.show()
    }

    private fun restoreListFocus(position: Int) {
        if (games.isEmpty() || position < 0) return
        rv.post {
            val pos = position.coerceIn(0, games.size - 1)
            rv.layoutManager?.findViewByPosition(pos)?.requestFocus()
        }
    }

    /** 立即选图第一步：请求服务端返回多张候选封面，再弹出供选择。 */
    private fun requestCoverCandidates(g: Game, restorePos: Int) {
        Toast.makeText(this, "正在查找候选封面…", Toast.LENGTH_SHORT).show()
        Thread {
            val list = RepoClient.fetchCoverCandidates(repoUrl(), g)
            runOnUiThread {
                when {
                    list == null -> Toast.makeText(
                        this,
                        "获取候选失败，请确认资源库服务已更新并在线",
                        Toast.LENGTH_LONG
                    ).show()
                    list.isEmpty() -> Toast.makeText(
                        this,
                        "没有找到候选封面，可先上报错图后续人工修正",
                        Toast.LENGTH_LONG
                    ).show()
                    else -> showCandidateChooserDialog(g, list, restorePos)
                }
            }
        }.start()
    }

    /** 立即选图第二步：弹窗展示候选封面（网格，遥控器方向键选择、OK 确认）。 */
    private fun showCandidateChooserDialog(
        g: Game,
        candidates: List<RepoClient.CoverCandidate>,
        restorePos: Int
    ) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val dm = resources.displayMetrics
        var dialogRef: android.app.Dialog? = null

        val title = TextView(this).apply {
            text = "选择封面：${g.title}"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tip = TextView(this).apply {
            text = "共 ${candidates.size} 张候选 · 方向键移动，按 OK 设为该游戏封面 · 返回键取消"
            textSize = 14f
            setTextColor(0xFF9FB0D0.toInt())
            setPadding(0, dp(3), 0, dp(8))
        }

        val columns = 3
        val rows = (candidates.size + columns - 1) / columns
        // 卡片高度受限（屏幕 90%），图片高度按可用空间自适应，ScrollView 兑底防溢出。
        val maxCardH = (dm.heightPixels * 0.90).toInt()
        val cardH = if (rows <= 1) dp(166 + 58 + 110) else maxCardH
        val fixedDp = 166 + 10 * (rows - 1)
        val imgH = (((cardH - dp(fixedDp)) / rows) - dp(58)).coerceIn(dp(44), dp(150))

        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var firstCell: View? = null
        for (r in 0 until rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until columns) {
                val idx = r * columns + c
                if (idx >= candidates.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val cand = candidates[idx]
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusable = true
                    isClickable = true
                    setBackgroundResource(R.drawable.selector_tile)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(5)
                        marginEnd = dp(5)
                    }
                    setOnClickListener {
                        dialogRef?.dismiss()
                        applyCandidateChoice(g, cand, restorePos)
                    }
                }
                val iv = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        imgH
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFF0B0F1C.toInt())
                    contentDescription = cand.name
                }
                val name = TextView(this).apply {
                    text = cand.name
                    textSize = 13f
                    setTextColor(0xFFFFFFFF.toInt())
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                cell.addView(iv)
                cell.addView(name)
                row.addView(cell)
                if (firstCell == null) firstCell = cell
                // 缩略图后台拉取（服务端已缓存，单个仅十几 KB）。
                Thread {
                    val bytes = RepoClient.fetchBytes(cand.url)
                    val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (bmp != null) runOnUiThread { iv.setImageBitmap(bmp) }
                }.start()
            }
            grid.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = if (r == 0) 0 else dp(5) })
        }

        val scroll = android.widget.ScrollView(this).apply {
            addView(grid, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val cancel = Button(this).apply {
            text = "取消"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.selector_button)
            isFocusable = true
            setOnClickListener { dialogRef?.dismiss() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setBackgroundResource(R.drawable.bg_dialog)
            setPadding(dp(20), dp(16), dp(20), dp(16))
            addView(title)
            addView(tip)
            addView(scroll)
            addView(cancel)
        }
        // 与游戏菜单一致：全屏 Dialog + 居中卡片，避开部分设备对 wrap 对话框的半屏高度限制。
        val scrim = FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(
                (dm.widthPixels * 0.86).toInt(),
                cardH,
                Gravity.CENTER
            ))
        }
        val dialog = android.app.Dialog(this, R.style.DarkDialog)
        dialogRef = dialog
        dialog.setContentView(scrim)
        scrim.setOnClickListener { dialogRef?.dismiss() }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // 同上：触摸路径打开弹窗时先让首张候选可在 touch mode 下拿焦点。
            firstCell?.isFocusableInTouchMode = true
            firstCell?.requestFocus()
        }
        dialog.setOnDismissListener { restoreListFocus(restorePos) }
        dialog.show()
    }

    /** 选定候选封面：提交服务端覆盖封面文件，并清本地缓存重新拉取新封面。 */
    private fun applyCandidateChoice(g: Game, cand: RepoClient.CoverCandidate, restorePos: Int) {
        Toast.makeText(this, "正在更换封面…", Toast.LENGTH_SHORT).show()
        Thread {
            val ok = RepoClient.chooseCover(repoUrl(), g, cand)
            runOnUiThread {
                if (ok) {
                    GameAdapter.invalidateCoverCache(this, g)
                    applyCategory(focus = false)
                    restoreListFocus(restorePos)
                    Toast.makeText(this, "封面已更换：${g.title}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "更换失败，请检查资源库服务是否在线", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun submitCoverReport(g: Game) {
        val repoUrl = repoUrl()
        Toast.makeText(this, "正在上报…", Toast.LENGTH_SHORT).show()
        Thread {
            val ok = RepoClient.reportWrongCover(repoUrl, g)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "已上报，感谢反馈！" else "上报失败，请检查资源库服务是否在线",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }.start()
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
