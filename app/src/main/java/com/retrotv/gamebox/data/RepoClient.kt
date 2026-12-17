package com.retrotv.gamebox.data

import org.json.JSONArray
import org.json.JSONObject
import android.util.Log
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

    init {
        // 全局禁用 HttpURLConnection 的 keep-alive 连接池：
        // 服务端重启/换进程后，池里残留的死连接会被复用，报
        // "unexpected end of stream"（即使请求头带了 Connection: close 也拦不住池复用）。
        // 关掉后每次请求新建连接，局域网/模拟器 NAT 场景下开销可忽略。
        System.setProperty("http.keepAlive", "false")
    }

    fun fetchIndex(indexUrl: String): Repo {
        // 经模拟器 NAT / 不稳链路时，几百 KB 的索引偶发读流中途截断
        // （unexpected end of stream / JSON 不完整）。服务端日志显示请求都 200，
        // 纯粹是传输层抖动，多重试几次 + 逐次退避即可扛过坏窗口。
        var last: Throwable? = null
        for (attempt in 0 until 5) {
            try {
                return fetchIndexOnce(indexUrl)
            } catch (t: Throwable) {
                last = t
                try {
                    Thread.sleep(300L * (attempt + 1))
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        throw last ?: IllegalStateException("fetchIndex failed")
    }

    private fun fetchIndexOnce(indexUrl: String): Repo {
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
        // 优先用原始 Socket + HTTP/1.0 读到 EOF：实测(nc)本机服务 10/10 稳定，
        // 而 Android 内置的 OkHttp(HttpURLConnection) 对大 body 会随机报
        // "unexpected end of stream"（冷启动首次也复现），故绕开它。
        try {
            if (urlStr.startsWith("http://", true)) {
                return rawHttpGetText(urlStr)
            }
        } catch (_: Throwable) {
            // 原始方式失败则回退到 HttpURLConnection。
        }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection)
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = READ_TIMEOUT
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Connection", "close")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** 裸 Socket 发一个 HTTP/1.0 GET，读到连接关闭为止，返回响应体文本。 */
    private fun rawHttpGetText(urlStr: String): String {
        val text = String(rawHttpGet(urlStr), Charsets.UTF_8)
        if (text.isBlank()) throw java.io.IOException("响应体为空")
        return text
    }

    private fun rawHttpGet(urlStr: String): ByteArray = rawHttp("GET", urlStr, null, null)

    /**
     * 裸 Socket 发一个 HTTP/1.1 keep-alive 请求，按 Content-Length 精确读满 body 后
     * 由客户端自己关连接，返回响应体字节（GET 已处理 gzip）。
     *
     * 不能用 HTTP/1.0 读到 EOF：实测模拟器 NAT 在服务端发完立即关连接时会随机
     * 丢弃响应尾部 1~7 字节（nc 抓包得到 53999~54002 vs 完整 54003），PNG 末尾
     * IEND 丢失或 JSON 截断。改成客户端读完 Content-Length 再关后 10/10 稳定完整。
     * 同理也不走 HttpURLConnection：实测它对这服务的 body 读取必抛
     * ProtocolException: unexpected end of stream。
     */
    private fun rawHttp(
        method: String,
        urlStr: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int = READ_TIMEOUT
    ): ByteArray {
        val u = URL(urlStr)
        val host = u.host
        val port = if (u.port > 0) u.port else 80
        var path = u.file
        if (path.isEmpty()) path = "/"
        val sock = java.net.Socket()
        sock.connect(java.net.InetSocketAddress(host, port), CONNECT_TIMEOUT)
        sock.soTimeout = readTimeoutMs
        try {
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: $host")
                if (port != 80) append(":$port")
                append("\r\n")
                if (body != null) {
                    append("Content-Type: ").append(contentType ?: "application/json").append("\r\n")
                    append("Content-Length: ").append(body.size).append("\r\n")
                } else {
                    append("Accept-Encoding: gzip\r\n")
                }
                append("Connection: keep-alive\r\n\r\n")
            }
            val out = sock.getOutputStream()
            out.write(req.toByteArray(Charsets.UTF_8))
            if (body != null) out.write(body)
            out.flush()
            val input = sock.getInputStream()
            // 逐字节读到响应头结束标记 \r\n\r\n（只把头部当 ASCII 解码，body 直接走字节）。
            val headerOut = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) throw java.io.IOException("响应头不完整")
                headerOut.write(b)
                val hb = headerOut.toByteArray()
                val n = hb.size
                if (n >= 4 && hb[n - 4] == 13.toByte() && hb[n - 3] == 10.toByte() &&
                    hb[n - 2] == 13.toByte() && hb[n - 1] == 10.toByte()) break
            }
            val hb = headerOut.toByteArray()
            val head = String(hb, 0, hb.size - 4, Charsets.US_ASCII)
            if (!head.contains(" 200")) throw java.io.IOException("HTTP ${head.lineSequence().first()}")
            val cl = Regex("content-length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                .find(head)?.groupValues?.get(1)?.toLongOrNull()
            val bodyOut = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            if (cl != null) {
                var remaining = cl
                while (remaining > 0) {
                    val want = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, want)
                    if (n < 0) throw java.io.IOException("响应体截断（期望 $cl 实际 ${bodyOut.size()}）")
                    bodyOut.write(buf, 0, n)
                    remaining -= n
                }
            } else {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    bodyOut.write(buf, 0, n)
                }
            }
            var body = bodyOut.toByteArray()
            if (body.isEmpty()) throw java.io.IOException("响应体为空")
            if (head.lowercase().contains("content-encoding: gzip")) {
                body = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(body))
                    .use { it.readBytes() }
            }
            return body
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    fun download(url: String, dest: File, expectedSize: Long, sha1: String?, onProgress: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.absolutePath + ".part")
        val conn = (URL(url).openConnection() as HttpURLConnection)
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = READ_TIMEOUT
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Connection", "close")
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

    /** 错图上报接口：POST 到资源库服务根目录下的 report_cover。 */
    const val REPORT_PATH = "report_cover"

    /** 候选封面查询 / 选定候选封面接口。 */
    const val CANDIDATES_PATH = "cover_candidates"
    const val CHOOSE_PATH = "choose_cover"

    /** 候选封面：path 是相对服务根目录的路径，url 已拼好完整地址。 */
    data class CoverCandidate(val name: String, val path: String, val url: String)

    /** 资源库服务根地址：优先用索引地址，其次用封面 URL（老配置没填索引时）。 */
    private fun serviceBase(repoIndexUrl: String, g: Game): String? {
        val coverUrl = g.coverUrl.orEmpty()
        return when {
            repoIndexUrl.startsWith("http://", true) || repoIndexUrl.startsWith("https://", true) ->
                baseOf(repoIndexUrl)
            coverUrl.startsWith("http://", true) || coverUrl.startsWith("https://", true) ->
                baseOf(coverUrl)
            else -> null
        }
    }

    private fun endpointOf(base: String, path: String): String =
        if (base.endsWith("/")) base + path else "$base/$path"

    /** 统一发 JSON POST：http 走裸 Socket，其它走 HttpURLConnection。 */
    private fun postJson(endpoint: String, payload: String, timeoutMs: Int = READ_TIMEOUT): String? {
        if (endpoint.startsWith("http://", true)) {
            return String(
                rawHttp("POST", endpoint, payload.toByteArray(Charsets.UTF_8), "application/json", timeoutMs),
                Charsets.UTF_8
            )
        }
        val conn = (URL(endpoint).openConnection() as HttpURLConnection)
        conn.connectTimeout = CONNECT_TIMEOUT
        conn.readTimeout = timeoutMs
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Connection", "close")
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 上报封面配错（或缺失）。repoIndexUrl 传资源库 index 地址即可，取其所在目录作为服务根。
     * 服务端追加记录到 reports/cover_reports.jsonl；返回是否上报成功。
     */
    fun reportWrongCover(repoIndexUrl: String, g: Game, note: String = ""): Boolean {
        val base = serviceBase(repoIndexUrl, g) ?: return false
        val endpoint = endpointOf(base, REPORT_PATH)
        val payload = JSONObject().apply {
            put("id", g.id)
            put("title", g.title)
            put("system", g.system)
            put("cover", g.coverUrl.orEmpty())
            put("reason", "wrong_cover")
            put("note", note)
        }.toString()
        return try {
            val resp = postJson(endpoint, payload)
            resp != null && (resp.contains("\"ok\": true") || resp.contains("\"ok\":true"))
        } catch (t: Throwable) {
            Log.w("RetroTV", "report cover failed: ${g.id} -> ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * 立即选图：让服务端按标题/系统返回多张候选封面（最多 6 张）。
     * 服务端首次需要下载候选图，给 60 秒读超时；失败返回 null，无候选返回空列表。
     */
    fun fetchCoverCandidates(repoIndexUrl: String, g: Game): List<CoverCandidate>? {
        val base = serviceBase(repoIndexUrl, g) ?: return null
        val endpoint = endpointOf(base, CANDIDATES_PATH)
        val payload = JSONObject().apply {
            put("id", g.id)
            put("title", g.title)
            put("system", g.system)
            put("cover", g.coverUrl.orEmpty())
        }.toString()
        return try {
            val text = postJson(endpoint, payload, 60000) ?: return null
            val o = JSONObject(text)
            if (!o.optBoolean("ok", false)) return null
            val arr = o.optJSONArray("candidates") ?: JSONArray()
            val out = ArrayList<CoverCandidate>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val path = c.optString("url").trim().trimStart('/')
                if (path.isEmpty()) continue
                out.add(
                    CoverCandidate(
                        name = c.optString("name", "候选 ${i + 1}"),
                        path = path,
                        url = base + path
                    )
                )
            }
            out
        } catch (t: Throwable) {
            Log.w("RetroTV", "cover candidates failed: ${g.id} -> ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 把选中的候选封面提交给服务端，由服务端覆盖资源库里的封面文件。 */
    fun chooseCover(repoIndexUrl: String, g: Game, cand: CoverCandidate): Boolean {
        val base = serviceBase(repoIndexUrl, g) ?: return false
        val endpoint = endpointOf(base, CHOOSE_PATH)
        val payload = JSONObject().apply {
            put("id", g.id)
            put("title", g.title)
            put("system", g.system)
            put("cover", g.coverUrl.orEmpty())
            put("candidate", cand.path)
            put("name", cand.name)
        }.toString()
        return try {
            val resp = postJson(endpoint, payload) ?: return false
            resp.contains("\"ok\": true") || resp.contains("\"ok\":true")
        } catch (t: Throwable) {
            Log.w("RetroTV", "choose cover failed: ${g.id} -> ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** 下载候选封面缩略图到内存（供选择对话框预览）。 */
    fun fetchBytes(url: String): ByteArray? {
        return try {
            if (url.startsWith("http://", true)) {
                rawHttpGet(url)
            } else {
                val conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = CONNECT_TIMEOUT
                conn.readTimeout = READ_TIMEOUT
                conn.setRequestProperty("Connection", "close")
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { it.readBytes() }
                    } else null
                } finally {
                    conn.disconnect()
                }
            }
        } catch (t: Throwable) {
            Log.w("RetroTV", "fetch bytes failed: $url -> ${t.message}")
            null
        }
    }

    fun downloadCover(url: String, dest: File): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            if (url.startsWith("http://", true)) {
                // 封面同样绕开 OkHttp：实测 HttpURLConnection 对本服务响应 body 必抛
                // ProtocolException: unexpected end of stream，导致重试 3 次全部失败。
                val body = rawHttpGet(url)
                dest.outputStream().use { it.write(body) }
                return true
            }
            val conn = (URL(url).openConnection() as HttpURLConnection)
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Connection", "close")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    android.util.Log.w("RetroTV", "cover http $code: $url")
                    return false
                }
                conn.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
                true
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            android.util.Log.w("RetroTV", "cover failed: $url -> ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }
}
