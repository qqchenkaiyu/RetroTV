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
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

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
        private val pending = HashSet<String>()
        @Volatile private var pool: java.util.concurrent.ExecutorService? = null

        /** 封面拉取线程池：大小沿用设置里的线程数，低优先级避免拖垮翻页。 */
        private fun coverPool(c: Context) = pool ?: synchronized(this) {
            pool ?: Executors.newFixedThreadPool(
                EmulatorSettings.scanThreads(c),
                ThreadFactory { r -> Thread(r, "retro-cover-lazy").apply { priority = Thread.MIN_PRIORITY } }
            ).also { pool = it }
        }

        /** 本地封面缓存文件，与旧版本扫描下载的文件名保持一致，已下过的直接复用。 */
        fun coverFileFor(c: Context, g: Game): File = File(
            GameStore.coversDir(c),
            g.id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png"
        )

        /** 封面被服务端替换后清掉本地缓存，下次绑定会重新拉取新封面。 */
        fun invalidateCoverCache(c: Context, g: Game) {
            synchronized(pending) { pending.remove(g.id) }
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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_game, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val g = items[position]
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

    private fun startCoverFetch(c: Context, g: Game, url: String) {
        val app = c.applicationContext
        synchronized(pending) {
            if (!pending.add(g.id)) return
        }
        coverPool(app).execute {
            val dest = coverFileFor(app, g)
            val tmp = File(dest.absolutePath + ".part")
            var ok = false
            try {
                // 瞬时网络抖动/线程饿死会让首拉失败，重试两次再放弃（失败仍有标题卡兜底）。
                for (attempt in 0 until 3) {
                    if (RepoClient.downloadCover(url, tmp) && tmp.length() > 0) {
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
            if (!ok) android.util.Log.w("RetroTV", "cover give up: ${g.id} $url")
            main.post {
                synchronized(pending) { pending.remove(g.id) }
                if (ok) {
                    val pos = items.indexOfFirst { it.id == g.id }
                    if (pos >= 0) notifyItemChanged(pos)
                }
            }
        }
    }
}
