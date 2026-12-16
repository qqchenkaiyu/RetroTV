package com.retrotv.gamebox.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Remote game repository: a JSON index (HTTP or local file path) listing games
 * that can be downloaded into the local library.
 *
 * Format:
 * {
 *   "name": "My Repo",
 *   "games": [
 *     {"id":"g1","title":"Game","system":"gba","url":"http://host/game.gba","size":8388608,"sha1":"...","cover":"http://host/cover.png"}
 *   ]
 * }
 */
object RepoClient {

    data class RemoteGame(
        val id: String,
        val title: String,
        val system: String,
        val url: String,
        val size: Long,
        val sha1: String?,
        val cover: String?
    )

    /** skipped: 索引中被跳过的条目，Pair(标题/ID, 原因) */
    data class Repo(
        val name: String,
        val games: List<RemoteGame>,
        val skipped: List<Pair<String, String>> = emptyList()
    )

    private const val CONNECT_TIMEOUT = 10000
    private const val READ_TIMEOUT = 20000

    fun fetchIndex(indexUrl: String): Repo {
        val text = if (indexUrl.startsWith("http://", true) || indexUrl.startsWith("https://", true)) {
            httpGetText(indexUrl)
        } else {
            val p = indexUrl.removePrefix("file://")
            val f = File(p)
            if (!f.exists()) throw java.io.FileNotFoundException("找不到文件: $p")
            f.readText()
        }
        val repo = parseIndex(text)
        val base = baseOf(indexUrl)
        return repo.copy(
            games = repo.games.map { g ->
                g.copy(url = resolve(base, g.url), cover = g.cover?.let { resolve(base, it) })
            }
        )
    }

    /** Base URL/dir used to resolve relative entries inside an index. */
    private fun baseOf(indexUrl: String): String {
        val noQuery = indexUrl.substringBefore('?')
        return noQuery.substring(0, noQuery.lastIndexOf('/') + 1)
    }

    private fun resolve(base: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        if (ref.startsWith("/")) return if (base.startsWith("http")) {
            val schemeEnd = base.indexOf("://") + 3
            val slash = base.indexOf('/', schemeEnd)
            if (slash < 0) base.substring(0, base.length - 1) + ref else base.substring(0, slash) + ref
        } else ref
        return base + ref.removePrefix("./")
    }

    private fun parseIndex(text: String): Repo {
        val trimmed = text.trim()
        val root: Any = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
        val name: String
        val arr: JSONArray
        if (root is JSONObject) {
            name = root.optString("name", "资源库")
            arr = root.optJSONArray("games") ?: JSONArray()
        } else {
            name = "资源库"
            arr = root as JSONArray
        }
        val games = mutableListOf<RemoteGame>()
        val skipped = mutableListOf<Pair<String, String>>()
        val seenIds = HashSet<String>()
        val seenUrls = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o == null) {
                skipped.add("第 ${i + 1} 项" to "不是有效的 JSON 对象")
                continue
            }
            val url = o.optString("url").trim()
            val id = o.optString("id", "repo_$i").ifBlank { "repo_$i" }
            val title = o.optString("title", GameStore.titleForFile(url)).ifBlank { id }
            if (url.isEmpty()) {
                skipped.add(title to "索引项缺少 url")
                continue
            }
            if (!seenIds.add(id)) {
                skipped.add(title to "索引内 id 重复：$id")
                continue
            }
            if (!seenUrls.add(url)) {
                skipped.add(title to "索引内 url 重复")
                continue
            }
            val sys = o.optString("system", GameStore.systemForFile(url) ?: "gba").lowercase()
            games.add(
                RemoteGame(
                    id = id,
                    title = title,
                    system = sys,
                    url = url,
                    size = o.optLong("size", -1L),
                    sha1 = if (o.has("sha1")) o.optString("sha1") else null,
                    cover = if (o.has("cover")) o.optString("cover") else null
                )
            )
        }
        return Repo(name, games, skipped)
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection)
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = READ_TIMEOUT
        conn.instanceFollowRedirects = true
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun download(url: String, dest: File, expectedSize: Long, sha1: String?, onProgress: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.absolutePath + ".part")
        val conn = (URL(url).openConnection() as HttpURLConnection)
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = READ_TIMEOUT
        conn.instanceFollowRedirects = true
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            val total = if (conn.contentLength > 0) conn.contentLength.toLong() else expectedSize
            val md = MessageDigest.getInstance("SHA-1")
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (expectedSize > 0 && done != expectedSize) {
                tmp.delete()
                throw java.io.IOException("文件大小不符（期望 $expectedSize，实际 $done）")
            }
            if (!sha1.isNullOrBlank()) {
                val actual = md.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(sha1.trim(), ignoreCase = true)) {
                    tmp.delete()
                    throw java.io.IOException("SHA-1 校验失败")
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            // 落盘后再次确认最终文件大小，避免留下 0 字节文件被当成已下载。
            val finalSize = dest.length()
            if (expectedSize > 0 && finalSize != expectedSize) {
                dest.delete()
                throw java.io.IOException("下载后大小不符（期望 $expectedSize，实际 $finalSize）")
            }
            android.util.Log.i(
                "RetroTV",
                "downloaded ok: ${dest.name} $finalSize bytes from $url"
            )
            onProgress(100)
        } catch (t: Throwable) {
            android.util.Log.w(
                "RetroTV",
                "download failed: $url -> ${t.javaClass.simpleName}: ${t.message}"
            )
            throw t
        } finally {
            conn.disconnect()
        }
    }

    fun downloadCover(url: String, dest: File): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            val conn = (URL(url).openConnection() as HttpURLConnection)
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.instanceFollowRedirects = true
            try {
                if (conn.responseCode !in 200..299) return false
                conn.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
                true
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            false
        }
    }
}
