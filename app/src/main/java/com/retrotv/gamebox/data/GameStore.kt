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
    val cover: String? = null,
    val addedAt: Long = System.currentTimeMillis()
)

object GameStore {

    fun romsDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "roms").apply { mkdirs() }

    fun coversDir(c: Context): File = File(c.filesDir, "covers").apply { mkdirs() }
    fun savesDir(c: Context): File = File(c.filesDir, "saves").apply { mkdirs() }
    fun statesDir(c: Context): File = File(c.filesDir, "states").apply { mkdirs() }
    fun systemDir(c: Context): File = File(c.filesDir, "system").apply { mkdirs() }
    private fun indexFile(c: Context): File = File(c.filesDir, "games.json")

    fun systemForFile(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "gba" -> "gba"
        "gbc", "gb" -> "gbc"
        "zip" -> "arcade"
        "nes" -> "nes"
        "sfc", "smc" -> "snes"
        else -> null
    }

    fun systemLabel(system: String): String = when (system) {
        "gba" -> "GBA"
        "gbc", "gb" -> "GBC"
        "arcade" -> "街机"
        "nes", "fc" -> "FC"
        "snes", "sfc" -> "SFC"
        else -> system.uppercase()
    }

    fun titleForFile(name: String): String =
        name.substringBeforeLast('.').replace('_', ' ').trim().ifEmpty { name }

    fun load(c: Context): MutableList<Game> {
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
                        cover = if (o.has("cover")) o.optString("cover") else null,
                        addedAt = o.optLong("addedAt")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun save(c: Context, list: List<Game>) {
        val arr = JSONArray()
        for (g in list) {
            arr.put(
                JSONObject()
                    .put("id", g.id).put("title", g.title).put("system", g.system)
                    .put("file", g.file).put("source", g.source)
                    .put("cover", g.cover ?: JSONObject.NULL).put("addedAt", g.addedAt)
            )
        }
        indexFile(c).writeText(arr.toString())
    }

    /** Adds a game, deduplicating by file path. Returns true if newly added. */
    fun add(c: Context, g: Game): Boolean {
        val list = load(c)
        if (list.any { File(it.file).absolutePath == File(g.file).absolutePath }) return false
        list.add(0, g)
        save(c, list)
        return true
    }

    fun removeById(c: Context, id: String) {
        val list = load(c)
        list.removeAll { it.id == id }
        save(c, list)
    }

    /** Scans the app's roms directory and registers any unknown ROM files. */
    fun scanRomsDir(c: Context): Int {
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
