package com.retrotv.gamebox.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Game(
    val id: String,
    val title: String,
    val system: String,
    val file: String,
    val source: String,
    val size: Long = -1L,
    val cover: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
    val url: String? = null,
    val lastUsed: Long = 0L,
    /** 封面远程地址：扫描时只记录，海报墙显示时实时拉取并重试，落盘后直接复用。 */
    val coverUrl: String? = null
)

object GameStore {

    fun romsDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "roms").apply { mkdirs() }

    fun coversDir(c: Context): File = File(c.filesDir, "covers").apply { mkdirs() }
    fun savesDir(c: Context): File = File(c.filesDir, "saves").apply { mkdirs() }
    fun statesDir(c: Context): File = File(c.filesDir, "states").apply { mkdirs() }
    fun systemDir(c: Context): File = File(c.filesDir, "system").apply { mkdirs() }
    fun cacheDir(c: Context): File = File(c.filesDir, "roms/cache").apply { mkdirs() }
    private fun indexFile(c: Context): File = File(c.filesDir, "games.json")

    /** Deterministic local cache path for a remote game, based on its repository id. */
    fun cachePathFor(c: Context, id: String, url: String, system: String = "gba"): File {
        val cleanId = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("gba", "gbc", "gb", "zip", "nes", "sfc", "smc", "md", "gen") }
            ?: system.lowercase()
        return File(cacheDir(c), "$cleanId.$ext")
    }

    fun systemForFile(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "gba" -> "gba"
        "gbc", "gb" -> "gbc"
        "zip" -> "arcade"
        "nes" -> "nes"
        "sfc", "smc" -> "snes"
        "md", "gen" -> "md"
        else -> null
    }

    fun systemLabel(system: String): String = when (system) {
        "gba" -> "GBA"
        "gbc", "gb" -> "GBC"
        "arcade" -> "街机"
        "nes", "fc" -> "FC"
        "snes", "sfc" -> "SFC"
        "md", "genesis", "megadrive" -> "MD"
        else -> system.uppercase()
    }

    fun titleForFile(name: String): String =
        name.substringBeforeLast('.').replace('_', ' ').trim().ifEmpty { name }

    @Synchronized fun load(c: Context): MutableList<Game> {
        val out = mutableListOf<Game>()
        val f = indexFile(c)
        if (!f.exists()) return out
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Game(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        system = o.optString("system", "gba"),
                        file = o.optString("file"),
                        source = o.optString("source", "local"),
                        size = o.optLong("size", -1L),
                        cover = if (o.has("cover") && !o.isNull("cover")) o.optString("cover") else null,
                        addedAt = o.optLong("addedAt"),
                        url = if (o.has("url") && !o.isNull("url")) o.optString("url") else null,
                        lastUsed = o.optLong("lastUsed"),
                        coverUrl = if (o.has("coverUrl") && !o.isNull("coverUrl")) o.optString("coverUrl") else null
                    )
                )
            }
        } catch (_: Throwable) {
        }
        // 老版本扫描记录可能没有 cover 字段，这里按 id 找回已下载的封面文件。
        for (i in out.indices) {
            val g = out[i]
            val current = g.cover
            if (!current.isNullOrBlank() && File(current).exists()) continue
            val local = File(coversDir(c), g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png")
            if (local.exists()) out[i] = g.copy(cover = local.absolutePath)
        }
        return out
    }

    @Synchronized fun save(c: Context, list: List<Game>) {
        val arr = JSONArray()
        for (g in list) {
            arr.put(
                JSONObject()
                    .put("id", g.id).put("title", g.title).put("system", g.system)
                    .put("file", g.file).put("source", g.source).put("size", g.size)
                    .put("cover", g.cover ?: JSONObject.NULL).put("addedAt", g.addedAt)
                    .put("url", g.url ?: JSONObject.NULL).put("lastUsed", g.lastUsed)
                    .put("coverUrl", g.coverUrl ?: JSONObject.NULL)
            )
        }
        val target = indexFile(c)
        val tmp = File(target.absolutePath + ".tmp")
        tmp.writeText(arr.toString())
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    /**
     * 添加或更新游戏。重新扫描资源库时，用新元数据（尤其是封面）更新已有记录，
     * 同时保留玩家的 lastUsed / addedAt，避免重新扫描后封面一直为空。
     * 返回 true 表示新增，false 表示更新了已有记录。
     */
    @Synchronized fun add(c: Context, g: Game): Boolean {
        val list = load(c)
        val idx = list.indexOfFirst {
            it.id == g.id || File(it.file).absolutePath == File(g.file).absolutePath
        }
        if (idx >= 0) {
            val old = list[idx]
            list[idx] = old.copy(
                title = g.title,
                system = g.system,
                source = g.source,
                size = g.size,
                file = g.file,
                url = g.url ?: old.url,
                cover = g.cover ?: old.cover,
                coverUrl = g.coverUrl ?: old.coverUrl
            )
            save(c, list)
            return false
        }
        list.add(0, g)
        save(c, list)
        return true
    }

    /**
     * 批量写入资源库扫描结果：一次性加载 → 合并 → 一次性落盘。
     * 逐条 add() 会对上千条记录反复读写整个 games.json，在低配电视上非常慢，
     * 也是扫描期间界面卡顿、焦点被抢的主因。
     * 返回 Pair(新增数, 更新数)。
     */
    @Synchronized fun addAll(c: Context, games: List<Game>): Pair<Int, Int> {
        if (games.isEmpty()) return 0 to 0
        val list = load(c)
        val byId = HashMap<String, Int>()
        val byPath = HashMap<String, Int>()
        list.forEachIndexed { i, g ->
            byId[g.id] = i
            byPath[File(g.file).absolutePath] = i
        }
        var added = 0
        var updated = 0
        for (g in games) {
            val path = File(g.file).absolutePath
            val idx = byId[g.id] ?: byPath[path]
            if (idx != null) {
                val old = list[idx]
                list[idx] = old.copy(
                    title = g.title,
                    system = g.system,
                    source = g.source,
                    size = g.size,
                    file = g.file,
                    url = g.url ?: old.url,
                    cover = g.cover ?: old.cover,
                    coverUrl = g.coverUrl ?: old.coverUrl
                )
                updated++
            } else {
                list.add(0, g)
                added++
                // 新的记录插到最前面，索引整体后移。
                for (k in byId.keys) byId[k] = (byId[k] ?: 0) + 1
                for (k in byPath.keys) byPath[k] = (byPath[k] ?: 0) + 1
                byId[g.id] = 0
                byPath[path] = 0
            }
        }
        save(c, list)
        return added to updated
    }

    /** Mark a game as recently played, used for cache eviction. */
    @Synchronized fun touch(c: Context, id: String) {
        val list = load(c)
        var changed = false
        for (i in list.indices) {
            if (list[i].id == id) {
                list[i] = list[i].copy(lastUsed = System.currentTimeMillis())
                changed = true
                break
            }
        }
        if (changed) save(c, list)
    }

    /** Keep at most [max] downloaded network games; evict least recently used. */
    @Synchronized fun enforceCacheLimit(c: Context, max: Int = 20): Int {
        val list = load(c)
        val cached = list.filter { !it.url.isNullOrBlank() && File(it.file).exists() }
            .sortedBy { it.lastUsed }
        if (cached.size <= max) return 0
        val evict = cached.take(cached.size - max)
        val evictPaths = evict.map { File(it.file).absolutePath }.toSet()
        evict.forEach { File(it.file).delete() }
        val updated = list.map { g ->
            if (File(g.file).absolutePath in evictPaths) g.copy(lastUsed = 0L) else g
        }
        save(c, updated)
        return evict.size
    }

    /** Configurable cache size, stored in SharedPreferences. */
    fun cacheLimit(c: Context): Int =
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getInt("cache_limit", 20).coerceIn(1, 200)

    fun setCacheLimit(c: Context, value: Int) {
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putInt("cache_limit", value.coerceIn(1, 200)).apply()
    }

    /** One-time cleanup: remove legacy local games that have no repository URL. */
    @Synchronized fun removeAllLocal(c: Context): Int {
        val list = load(c)
        val local = list.filter { it.url.isNullOrBlank() }
        if (local.isEmpty()) return 0
        try {
            indexFile(c).copyTo(File(c.filesDir, "games_before_delete.json"), overwrite = true)
        } catch (_: Throwable) {
        }
        local.forEach { File(it.file).delete() }
        save(c, list.filter { !it.url.isNullOrBlank() })
        return local.size
    }

    @Synchronized fun removeById(c: Context, id: String) {
        val list = load(c)
        list.removeAll { it.id == id }
        save(c, list)
    }

    /** Scans the app's roms directory and registers any unknown ROM files. */
    @Synchronized fun scanRomsDir(c: Context): Int {
        val dir = romsDir(c)
        val list = load(c)
        val known = list.map { File(it.file).absolutePath }.toSet()
        var added = 0
        val files = dir.listFiles() ?: return 0
        for (f in files) {
            if (!f.isFile) continue
            val sys = systemForFile(f.name) ?: continue
            if (f.absolutePath in known) continue
            list.add(
                Game(
                    id = "local_" + f.name.lowercase().replace(Regex("[^a-z0-9._-]"), "_"),
                    title = titleForFile(f.name),
                    system = sys,
                    file = f.absolutePath,
                    source = "本地"
                )
            )
            added++
        }
        if (added > 0) save(c, list)
        return added
    }
}
