package com.retrotv.gamebox.data

import android.content.Context

/**
 * 收藏夹：单独存 SharedPreferences（不写 games.json），重新扫描资源库不会覆盖。
 * 收藏里可以混合各个模拟器的游戏，页面按游戏 id 过滤。
 */
object Favorites {
    private const val PREF = "favorites"
    private const val KEY = "ids"

    fun ids(c: Context): Set<String> =
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getStringSet(KEY, emptySet())?.toSet() ?: emptySet()

    fun contains(c: Context, id: String): Boolean = id in ids(c)

    /** 切换收藏状态，返回切换后是否已收藏。 */
    fun toggle(c: Context, id: String): Boolean {
        val cur = ids(c).toMutableSet()
        val added = if (cur.remove(id)) {
            false
        } else {
            cur.add(id)
            true
        }
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY, HashSet(cur)).apply()
        return added
    }
}
