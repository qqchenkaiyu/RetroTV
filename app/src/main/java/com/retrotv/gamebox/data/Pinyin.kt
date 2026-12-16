package com.retrotv.gamebox.data

import android.content.Context

/**
 * 中文 → 拼音首字母。
 *
 * 表来自 assets/pinyin_initials.txt：每行 `字 首字母 拼音(可多个读音)`，由
 * tools/gen_pinyin_initials.py 根据 GB2312 一级汉字 + pypinyin 生成。
 * 查不到的字（生僻字、繁体）返回它自身（转大写），非中文原样返回。
 * 多音字返回多个首字母（如 长 → ZC），搜索时命中任意一个即可。
 */
object Pinyin {

    /** 字 → 首字母串（大写）。 */
    private val table = HashMap<Char, String>()

    /** 每段连续字母的首字母序列缓存：小写字母串（已去掉符号） → 首字母串（大写）。 */
    private val cache = HashMap<String, String>()

    @Volatile
    private var loaded = false

    fun ensureLoaded(c: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                c.applicationContext.assets.open("pinyin_initials.txt").bufferedReader(Charsets.UTF_8).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.length < 3 || line[1] != ' ') continue
                        val ch = line[0]
                        val end = line.indexOf(' ', 2).let { if (it < 0) line.length else it }
                        table[ch] = line.substring(2, end).uppercase()
                    }
                }
            } catch (_: Throwable) {
            }
            loaded = true
        }
    }

    /** 单字首字母：'口' → "K"，'长' → "ZC"；非中文返回大写字符本身（或空串）。 */
    fun initial(ch: Char): String {
        if (ch in 'a'..'z' || ch in 'A'..'Z') return ch.uppercase()
        table[ch]?.let { return it }
        if (ch.code < 128) return ""
        // 查不到的中文：只让 GB2312 范围之外的「真汉字」参与，避免把括号/全角符号当首字母
        if (ch in '\u4E00'..'\u9FFF') return ch.toString()
        return ""
    }

    /**
     * 提取一个标题中「可打首字母」的字符序列：
     * 中文汉字和英文字母保留，数字、空格、括号等符号去掉（GB 游戏名里的「逆转裁判3」
     * 这类数字不参与首字母，所以打「NZCP」能命中）；
     * 标题开头的「字母 + 空格」前缀（如 GBC 合集里的 "K 口袋妖怪-银"）去掉，
     * 因为那只是拼音排序用的分组字母，会让首字母序列多出一个 K。
     * 返回去掉非字母后的序列（原字符），用于按位置高亮和判断子序列。
     */
    fun stripTitle(title: String): String {
        val t = title.trim()
        // 去掉 "K 口袋妖怪" 这种单字母前缀
        if (t.length > 2 && t[0].isLetter() && t[0].code < 128 && t[1] == ' ') {
            return t.substring(2)
        }
        return t
    }

    /** 整串的首字母序列（大写，已过滤符号；多音字取第一个读音）。 */
    fun initialsOf(title: String): String {
        val key = stripTitle(title)
        cache[key]?.let { return it }
        val sb = StringBuilder()
        for (ch in key) {
            val s = initial(ch)
            if (s.isEmpty()) continue
            sb.append(s[0])
        }
        val res = sb.toString()
        if (cache.size < 4096) cache[key] = res
        return res
    }

    /**
     * 按位置展开的「每字可选首字母」，如 长 → ['Z','C']，符号/数字 → 空。
     * 用于匹配时处理多音字（每个字选一个读音，按顺序与输入逐字对应）。
     */
    fun optionsOf(title: String): List<CharArray> {
        val key = stripTitle(title)
        val out = ArrayList<CharArray>(key.length)
        for (ch in key) {
            val s = initial(ch)
            if (s.isNotEmpty()) out.add(s.toCharArray())
        }
        return out
    }

    /**
     * 输入的每个字母是否依次对应标题首字母序列的某个子序列（多音字任选读音）。
     * "KD" 命中「口袋妖怪」；"YH" 命中「火焰纹章」。
     */
    fun matchesSubsequence(title: String, query: String): Boolean {
        if (query.isEmpty()) return true
        val q = query.uppercase()
        val opts = optionsOf(title)
        if (opts.isEmpty()) return false
        var qi = 0
        for (o in opts) {
            if (qi >= q.length) break
            for (c in o) {
                if (c == q[qi]) {
                    qi++
                    break
                }
            }
        }
        return qi == q.length
    }

    /**
     * 紧凑匹配：把输入当作连续首字母，标题的首字母序列里包含这段子串。
     * 用于「字母越多选项越少」——打 K 出所有 K 开头的，打 KD 只剩「口袋…」。
     */
    fun matchesCompact(title: String, query: String): Boolean {
        if (query.isEmpty()) return true
        val q = query.uppercase()
        return initialsOf(title).contains(q)
    }

    /** 中文关键字匹配（用户直接打中文时用）。 */
    fun matchesChinese(title: String, query: String): Boolean {
        if (query.isEmpty()) return true
        return title.contains(query)
    }
}
