package com.retrotv.gamebox.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.retrotv.gamebox.R
import com.retrotv.gamebox.data.Game
import com.retrotv.gamebox.data.GameStore
import java.io.File

class GameAdapter(
    private val items: MutableList<Game>,
    private val onClick: (Game) -> Unit
) : RecyclerView.Adapter<GameAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.ivCover)
        val placeholder: TextView = v.findViewById(R.id.tvPlaceholder)
        val title: TextView = v.findViewById(R.id.tvTitle)
        val sub: TextView = v.findViewById(R.id.tvSub)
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
        holder.placeholder.text = label
        holder.placeholder.setTextColor(
            when (g.system) {
                "gba" -> 0xFF7C4DFF.toInt()
                "gbc" -> 0xFF26C6DA.toInt()
                "arcade" -> 0xFFFF8A65.toInt()
                "nes", "fc" -> 0xFFFF5252.toInt()
                "snes", "sfc" -> 0xFFFFB300.toInt()
                "md", "genesis", "megadrive" -> 0xFF4FC3F7.toInt()
                else -> 0xFF9FB0D0.toInt()
            }
        )
        val cf = g.cover?.let { File(it) }
        if (cf != null && cf.exists()) {
            val bmp = BitmapFactory.decodeFile(cf.absolutePath)
            if (bmp != null) {
                holder.cover.setImageBitmap(bmp)
                holder.cover.visibility = View.VISIBLE
                holder.placeholder.visibility = View.GONE
            } else {
                holder.cover.visibility = View.GONE
                holder.placeholder.visibility = View.VISIBLE
            }
        } else {
            holder.cover.setImageDrawable(null)
            holder.cover.visibility = View.GONE
            holder.placeholder.visibility = View.VISIBLE
        }
        holder.itemView.setOnClickListener { onClick(g) }
    }
}
