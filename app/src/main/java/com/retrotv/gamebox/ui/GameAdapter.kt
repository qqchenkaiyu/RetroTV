package com.retrotv.gamebox.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.EmulatorSettings
import com.retrotv.gamebox.R
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import com.retrotv.gamebox.data.RepoClient
import java.io.File
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class GameAdapter(
    private val items: MutableList<Game>,
    private val onClick: (Game) -> Unit,
    private val onLongClick: ((Game) -> Unit)? = null,
    private val isFavorite: (String) -> Boolean = { false },
    private val onToggleFavorite: ((Game) -> Unit)? = null
) : RecyclerView.Adapter<GameAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.ivCover)
        val placeholder: TextView = v.findViewById(R.id.tvPlaceholder)
        val badge: TextView = v.findViewById(R.id.tvBadge)
        val fav: TextView = v.findViewById(R.id.tvFav)
        val title: TextView = v.findViewById(R.id.tvTitle)
        val sub: TextView = v.findViewById(R.id.tvSub)
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        /** 在途/排队中的封面任务：id -> task，同一游戏不重复拉取（静态，跨 Adapter 实例去重）。 */
        private val pending = HashMap<String, CoverTask>()
        private var seqCounter = 0L
        @Volatile private var pool: ThreadPoolExecutor? = null

        /**
         * 封面拉取线程池：大小沿用设置里的线程数，低优先级避免拖垮翻页。
         * 队列按入队序号倒序（PriorityBlockingQueue）：最近绑定到屏幕上的游戏先拉取，
         * 快速滑动时先填满当前可见项，而不会把线程耗在已滑出屏幕的旧条目上。
         */
        private fun coverPool(c: Context): ThreadPoolExecutor = pool ?: synchronized(this) {
            pool ?: ThreadPoolExecutor(
                EmulatorSettings.scanThreads(c),
                EmulatorSettings.scanThreads(c),
                30L,
                TimeUnit.SECONDS,
                PriorityBlockingQueue<Runnable>(),
                ThreadFactory { r -> Thread(r, "retro-cover-lazy").apply { priority = Thread.MIN_PRIORITY } }
            ).also {
                it.allowCoreThreadTimeOut(true)
                pool = it
            }
        }

        /** 本地封面缓存文件，与旧版本扫描下载的文件名保持一致，已下过的直接复用。 */
        fun coverFileFor(c: Context, g: Game): File = File(
            GameStore.coversDir(c),
            g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png"
        )

        /** 封面被服务端替换后清掉本地缓存与在途任务，下次绑定会重新拉取新封面。 */
        fun invalidateCoverCache(c: Context, g: Game) {
            synchronized(pending) {
                pending.remove(g.id)?.cancelled = true
            }
            try {
                coverFileFor(c, g).delete()
            } catch (_: Throwable) {
            }
            try {
                g.cover?.let { File(it).delete() }
            } catch (_: Throwable) {
            }
        }
    }

    private val lock = Any()
    /** 当前仍绑定在 ViewHolder 上的游戏 id 计数。 */
    private val holderIds = HashMap<String, Int>()
    /** 最近可见顺序（最旧在前），超过上限淘汰最旧并取消其未开始的任务。 */
    private val activeOrder = LinkedHashSet<String>()
    /** 最近绑定集合上限：够覆盖几屏磁贴，再多说明早已滑出视野。 */
    private val maxActive = 60


    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_game, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val g = items[position]
        attachHolder(holder, g.id)
        holder.title.text = g.title
        holder.sub.text = "${GameStore.systemLabel(g.system)} · ${g.source}"
        val label = when (g.system) {
            "gba" -> "GBA"
            "gbc", "gb" -> "GBC"
            "arcade" -> "ARC"
            "nes", "fc" -> "FC"
            "snes", "sfc" -> "SFC"
            "md", "genesis", "megadrive" -> "MD"
            else -> "ROM"
        }
        // 保底标题卡：清洗后的游戏名 + 系统配色渐变背景，右上角系统角标。
        holder.placeholder.text = cleanTitle(g.title)
        holder.placeholder.background = titleBg(g.system)
        holder.badge.text = label
        holder.badge.background = badgeBg(g.system)
        val fav = isFavorite(g.id)
        holder.fav.text = if (fav) "★" else "☆"
        holder.fav.setTextColor(if (fav) 0xFFFFC857.toInt() else 0xFFBAC6DF.toInt())
        holder.fav.contentDescription = if (fav) "取消收藏" else "收藏"
        holder.fav.setOnClickListener { onToggleFavorite?.invoke(g) }
        val cf = resolveCover(holder.itemView.context, g)
        if (cf != null && cf.exists()) {
            holder.cover.tag = g.id
            val bmp = BitmapFactory.decodeFile(cf.absolutePath)
            if (bmp != null) {
                holder.cover.setImageBitmap(bmp)
                holder.cover.visibility = View.VISIBLE
                holder.placeholder.visibility = View.GONE
                holder.badge.visibility = View.GONE
            } else {
                holder.cover.visibility = View.GONE
                holder.placeholder.visibility = View.VISIBLE
                holder.badge.visibility = View.VISIBLE
            }
        } else {
            holder.cover.setImageDrawable(null)
            holder.cover.tag = null
            holder.cover.visibility = View.GONE
            holder.placeholder.visibility = View.VISIBLE
            holder.badge.visibility = View.VISIBLE
            // 首次显示到才实时拉封面，落盘后下次翻页直接用本地缓存。
            val url = g.coverUrl
            if (!url.isNullOrBlank()) startCoverFetch(holder.itemView.context, g, url)
        }
        holder.itemView.setOnClickListener { onClick(g) }
        holder.itemView.setOnLongClickListener {
            val handler = onLongClick
            if (handler != null) {
                handler(g)
                true
            } else false
        }
    }

    /** 去掉标题里的汉化组/版本/容量等括号噪音，只留可读游戏名，用于保底标题卡。 */
    private fun cleanTitle(t: String): String {
        var s = Regex("[\\(\\[【][^\\)）\\]】]*[\\)）\\]】]").replace(t, " ")
        s = s.replace(Regex("\\b\\d+(\\.\\d+)?\\s*[Mm][Bb]\\b"), " ")
        s = s.replace(Regex("\\bv\\d+(\\.\\d+)*\\b"), " ")
        s = s.replace(Regex("\\s+"), " ").trim(' ', '-', '_', '·')
        return s.ifBlank { t }
    }

    /** 各系统的 (深色, 浅色, 强调色)，与服务端 gen_title_covers.py 配色一致。 */
    private fun palette(system: String): Triple<Int, Int, Int> = when (system) {
        "gba" -> Triple(0xFF1A1436.toInt(), 0xFF5C3CA0.toInt(), 0xFFA882FFFF.toInt())
        "gbc", "gb" -> Triple(0xFF0A262C.toInt(), 0xFF186A76.toInt(), 0xFF6EDCE6.toInt())
        "fc", "nes" -> Triple(0xFF300E0E.toInt(), 0xFF962C2C.toInt(), 0xFFFF8C78.toInt())
        "sfc", "snes" -> Triple(0xFF2E2008.toInt(), 0xFF966C14.toInt(), 0xFFFFC850.toInt())
        "md", "genesis", "megadrive" -> Triple(0xFF08222E.toInt(), 0xFF186E96.toInt(), 0xFF6EC8FF.toInt())
        "arcade" -> Triple(0xFF1E0C28.toInt(), 0xFF6E3C8C.toInt(), 0xFFF096C8.toInt())
        else -> Triple(0xFF181A22.toInt(), 0xFF464C5C.toInt(), 0xFFAAB4CD.toInt())
    }

    private fun titleBg(system: String): GradientDrawable {
        val (dark, mid, _) = palette(system)
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(dark, mid)
        )
    }

    private fun badgeBg(system: String): GradientDrawable {
        val (_, _, accent) = palette(system)
        return GradientDrawable().apply {
            setColor(accent)
            cornerRadius = 8f
        }
    }

    private fun resolveCover(c: Context, g: Game): File? {
        g.cover?.let { if (File(it).exists()) return File(it) }
        val local = coverFileFor(c, g)
        return if (local.exists() && local.length() > 0) local else null
    }

    override fun onViewRecycled(holder: VH) {
        detachHolder(holder)
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        synchronized(lock) {
            holderIds.clear()
            activeOrder.clear()
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    private fun attachHolder(holder: VH, id: String) {
        detachHolder(holder)
        holder.itemView.tag = id
        synchronized(lock) {
            holderIds[id] = (holderIds[id] ?: 0) + 1
            activeOrder.remove(id)
            activeOrder.add(id)
            while (activeOrder.size > maxActive) {
                val old = activeOrder.iterator().next()
                activeOrder.remove(old)
                synchronized(pending) { pending.remove(old)?.cancelled = true }
            }
        }
    }

    private fun detachHolder(holder: VH) {
        val old = holder.itemView.tag as? String ?: return
        holder.itemView.tag = null
        synchronized(lock) {
            val n = (holderIds[old] ?: 0) - 1
            if (n > 0) {
                holderIds[old] = n
                return
            }
            holderIds.remove(old)
            activeOrder.remove(old)
        }
        // 滑出视野：取消尚未开始的拉取；已在途的会在写盘前发现 cancelled 而放弃。
        synchronized(pending) { pending.remove(old)?.cancelled = true }
    }

    private fun isActive(id: String): Boolean = synchronized(lock) { holderIds.containsKey(id) }

    private fun startCoverFetch(c: Context, g: Game, url: String) {
        val app = c.applicationContext
        if (!isActive(g.id)) return
        val task: CoverTask
        synchronized(pending) {
            if (pending.containsKey(g.id)) return
            task = CoverTask(this, ++seqCounter, app, g.id, url, g)
            pending[g.id] = task
        }
        coverPool(app).execute(task)
    }

    private fun runCoverTask(task: CoverTask) {
        if (task.cancelled || !isActive(task.id)) {
            finishCoverTask(task, false)
            return
        }
        val dest = coverFileFor(task.app, task.game)
        val tmp = File(dest.absolutePath + ".part")
        var ok = false
        try {
            // 瞬时网络抖动/线程饿死会让首拉失败，重试两次再放弃（失败仍有标题卡兜底）。
            for (attempt in 0 until 3) {
                if (task.cancelled) break
                if (RepoClient.downloadCover(task.url, tmp) && tmp.length() > 0) {
                    dest.parentFile?.mkdirs()
                    ok = tmp.renameTo(dest)
                    if (!ok) {
                        try {
                            tmp.copyTo(dest, overwrite = true)
                            ok = true
                        } catch (_: Throwable) {
                        }
                    }
                }
                if (ok) break
                try {
                    Thread.sleep(400L * (attempt + 1))
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            tmp.delete()
        }
        // 任务被取消（滑出视野 / 封面刚被替换）时不再确认成功，避免旧图覆盖新缓存。
        if (task.cancelled) ok = false
        if (!ok) android.util.Log.w("RetroTV", "cover give up: ${task.id} ${task.url}")
        finishCoverTask(task, ok)
    }

    private fun finishCoverTask(task: CoverTask, ok: Boolean) {
        main.post {
            synchronized(pending) {
                if (pending[task.id] === task) pending.remove(task.id)
            }
            if (ok) {
                val pos = items.indexOfFirst { it.id == task.id }
                if (pos >= 0) notifyItemChanged(pos)
            }
        }
    }

    /** 封面拉取任务：seq 越大（越近绑定）优先级越高。 */
    class CoverTask(
        private val adapter: GameAdapter,
        val seq: Long,
        val app: Context,
        val id: String,
        val url: String,
        val game: Game
    ) : Runnable, Comparable<CoverTask> {
        @Volatile var cancelled = false

        override fun compareTo(other: CoverTask): Int = other.seq.compareTo(seq)

        override fun run() {
            adapter.runCoverTask(this)
        }
    }
}
