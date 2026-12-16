package com.retrotv.gamebox.data

import android.content.Context
import com.retrotv.gamebox.EmulatorSettings
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** App-scoped background repository scan; keeps running when activities change. */
object RepoScanManager {

    data class State(
        val running: Boolean = false,
        val current: Int = 0,
        val total: Int = 0,
        val message: String = "",
        val detail: String = ""
    )

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()
    @Volatile private var state = State()

    /** 扫描期间最后一次通知 UI 的时间戳，用于节流，避免频繁刷新拖垮电视。 */
    private var lastPublishAt = 0L

    fun snapshot(): State = state

    fun addListener(listener: (State) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    fun isRunning(): Boolean = state.running

    fun start(context: Context, url: String) {
        if (state.running) return
        val app = context.applicationContext
        val threads = EmulatorSettings.scanThreads(app)
        publish(State(true, 0, 0, "正在连接资源库…"))
        Thread {
            // 每项格式为「标题 — 原因」，最终展示在资源库页的详情区。
            val failures = mutableListOf<Pair<String, String>>()
            val coverFailures = mutableListOf<String>()
            try {
                val repo = RepoClient.fetchIndex(url)
                failures.addAll(repo.skipped)
                publish(State(true, 0, repo.games.size, "正在并行下载封面（$threads 线程）…"))

                val covers = arrayOfNulls<File>(repo.games.size)
                val latch = CountDownLatch(repo.games.size)
                val pool = Executors.newFixedThreadPool(threads, ThreadFactory { r ->
                    Thread(r, "retro-cover").apply { priority = Thread.MIN_PRIORITY }
                })
                for (i in repo.games.indices) {
                    val game = repo.games[i]
                    pool.execute {
                        try {
                            game.cover?.let { coverUrl ->
                                val f = File(
                                    GameStore.coversDir(app),
                                    game.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png"
                                )
                                if (RepoClient.downloadCover(coverUrl, f)) covers[i] = f
                            }
                        } catch (t: Throwable) {
                            synchronized(coverFailures) {
                                coverFailures.add("${game.title}（${t.message ?: "下载异常"}）")
                            }
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await()
                pool.shutdown()

                var added = 0
                var updated = 0
                val writeStarted = System.currentTimeMillis()
                val batch = ArrayList<Game>(repo.games.size)
                for (i in repo.games.indices) {
                    val g = repo.games[i]
                    val cache = GameStore.cachePathFor(app, g.id, g.url, g.system)
                    val coverFile = File(
                        GameStore.coversDir(app),
                        g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png"
                    )
                    val coverPath = when {
                        covers[i]?.exists() == true -> covers[i]!!.absolutePath
                        coverFile.exists() -> coverFile.absolutePath
                        else -> {
                            if (!g.cover.isNullOrBlank()) {
                                synchronized(coverFailures) { coverFailures.add(g.title) }
                            }
                            null
                        }
                    }
                    batch.add(
                        Game(
                            id = g.id,
                            title = g.title,
                            system = g.system,
                            file = cache.absolutePath,
                            source = repo.name,
                            size = g.size,
                            cover = coverPath,
                            url = g.url
                        )
                    )
                    // 写库阶段节流：最多每 500ms 通知一次 UI，避免频繁刷新抢走焦点。
                    if (i == repo.games.lastIndex || System.currentTimeMillis() - lastPublishAt >= 500L) {
                        publish(
                            State(
                                true,
                                i + 1,
                                repo.games.size,
                                "正在写入游戏库 ${i + 1}/${repo.games.size}"
                            )
                        )
                    }
                }
                try {
                    val counts = GameStore.addAll(app, batch)
                    added = counts.first
                    updated = counts.second
                } catch (t: Throwable) {
                    failures.add("批量写入游戏库失败" to (t.message ?: "未知异常"))
                    // 批量失败时回退到逐条写入，尽量保住大部分条目。
                    for (g in batch) {
                        try {
                            if (GameStore.add(app, g)) added++ else updated++
                        } catch (t2: Throwable) {
                            failures.add(g.title to "写入游戏库失败：${t2.message ?: "未知异常"}")
                        }
                    }
                }
                val writeCost = System.currentTimeMillis() - writeStarted

                // 写完后逐条对照，找出没有真正进入游戏库的条目并给出原因。
                val stored = GameStore.load(app)
                val storedIds = stored.map { it.id }.toSet()
                val storedPaths = stored.map { File(it.file).absolutePath }.toSet()
                for (g in repo.games) {
                    if (g.id in storedIds) continue
                    val path = GameStore.cachePathFor(app, g.id, g.url, g.system).absolutePath
                    val reason = if (path in storedPaths) {
                        "缓存文件已属于另一条游戏记录（id 冲突）"
                    } else {
                        "未写入游戏库"
                    }
                    failures.add(g.title to reason)
                }

                GameStore.enforceCacheLimit(app, GameStore.cacheLimit(app))
                val coverOk = repo.games.size - coverFailures.distinct().size
                val message = "扫描完成：索引 ${repo.games.size + repo.skipped.size} 项，" +
                    "新增 $added / 更新 $updated / 失败 ${failures.size}；" +
                    "封面 $coverOk/${repo.games.size}；写库耗时 ${writeCost / 1000.0}s"
                publish(
                    State(
                        false,
                        repo.games.size,
                        repo.games.size,
                        message,
                        buildDetail(failures, coverFailures)
                    )
                )
            } catch (t: Throwable) {
                val s = state
                publish(
                    State(
                        false,
                        s.current,
                        s.total,
                        "扫描失败：${t.message}",
                        "失败原因：${t.javaClass.simpleName}: ${t.message}"
                    )
                )
            }
        }.start()
    }

    /** 只展示前 20 条，避免详情区域过长。 */
    private fun buildDetail(
        failures: List<Pair<String, String>>,
        coverFailures: List<String>
    ): String {
        val lines = mutableListOf<String>()
        if (failures.isNotEmpty()) {
            lines.add("未加入游戏库（${failures.size} 个）：")
            failures.take(18).forEach { (title, reason) -> lines.add("· $title — $reason") }
            if (failures.size > 18) lines.add("… 另有 ${failures.size - 18} 个")
        }
        if (coverFailures.isNotEmpty()) {
            lines.add("")
            lines.add("封面下载失败（${coverFailures.size} 个）：")
            lines.add("· " + coverFailures.distinct().take(8).joinToString("、"))
            if (coverFailures.size > 8) lines.add("… 另有 ${coverFailures.size - 8} 个")
        }
        return lines.joinToString("\n")
    }

    private fun publish(s: State) {
        state = s
        lastPublishAt = System.currentTimeMillis()
        listeners.forEach { it(s) }
    }
}
