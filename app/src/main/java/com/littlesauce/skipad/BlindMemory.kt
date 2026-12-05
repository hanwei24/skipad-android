package com.littlesauce.skipad

import android.content.Context
import java.util.Locale

/**
 * 盲点锚点自学习（v1.13.0 → v1.20.0 升级）。
 *
 * 智能盲点按机型算出几组锚点，但每个广告 SDK 把「跳过」画在哪儿并不一样：
 * 迅雷的 `splash_ad_container` 是自绘的，无障碍树里**一个节点都没有**，
 * 只能靠坐标点。三组固定锚点覆盖不到「离右上角再往里一点点」的位置。
 *
 * v1.20.0 起不只记「第几发有效」，还记住**那一下实际点在画面上的相对位置**，
 * 下次直接用这个点（比第几发准得多），并把命中次数带上：
 *
 *   pkg|index|relX|relY|hits
 *
 * 只记坐标与序号，不含任何页面内容。
 */
object BlindMemory {

    private const val NAME = "skipad_blind"
    private const val KEY = "preferred"
    private const val MAX_APPS = 80

    data class Hit(val index: Int, val relX: Float, val relY: Float, val hits: Int)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun read(c: Context): LinkedHashMap<String, String> {
        val raw = sp(c).getString(KEY, "") ?: ""
        val map = LinkedHashMap<String, String>()
        raw.split('\n').forEach { line ->
            val p = line.split('|')
            if (p.size >= 2 && p[0].isNotEmpty()) map[p[0]] = line
        }
        return map
    }

    /** 这个应用上次是「第几发 / 具体哪一点」起效的；没有记录返回 null。 */
    fun preferredPoint(c: Context, pkg: String): Hit? {
        if (pkg.isEmpty()) return null
        val line = read(c)[pkg] ?: return null
        val p = line.split('|')
        val idx = p.getOrNull(1)?.toIntOrNull() ?: return null
        val rx = p.getOrNull(2)?.toFloatOrNull() ?: return null
        val ry = p.getOrNull(3)?.toFloatOrNull() ?: return null
        if (rx !in 0f..1f || ry !in 0f..1f) return null
        return Hit(idx, rx, ry, p.getOrNull(4)?.toIntOrNull() ?: 1)
    }

    /** 兼容旧接口：只要序号。 */
    fun preferred(c: Context, pkg: String): Int = preferredPoint(c, pkg)?.index ?: 0

    fun record(c: Context, pkg: String, index: Int, relX: Float, relY: Float) {
        if (pkg.isEmpty()) return
        // 自己的模拟靶子不记（理由同 Learned）
        if (isSelfPackage(c, pkg)) return
        if (index !in 0..8) return
        if (relX !in 0f..1f || relY !in 0f..1f) return
        val map = read(c)
        val hits = preferredPoint(c, pkg)?.hits ?: 0
        map[pkg] = "$pkg|$index|" + String.format(Locale.US, "%.4f|%.4f|", relX, relY) + (hits + 1)
        while (map.size > MAX_APPS) {
            val first = map.keys.firstOrNull() ?: break
            map.remove(first)
        }
        sp(c).edit().putString(KEY, map.values.joinToString("\n")).apply()
    }

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()

    fun dump(c: Context): String = read(c).values.joinToString("\n")
}
