package com.littlesauce.skipad

import android.content.Context
import java.util.Locale
import kotlin.math.abs

/**
 * 盲点锚点自学习（v1.13.0 → v1.20.0 → v1.24.0）。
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
 * v1.24.0：一个应用记**多个**落点。
 *
 * 用户实测：「同样的应用，有好几个广告素材来回换，跳过键的位置也会变」。
 * 只记一个点时，学到的必然是最近一次命中的那个位置，换素材就把它顶掉，
 * 下次第一发又打在旧位置上 —— 来回学、来回偏。
 *
 * 现在每个应用最多留 3 个落点，按命中次数排序：
 *
 *   · 第一发用最可信的那个；
 *   · 第一发没反应时，第二发换下一个（见 `maybeSmartBlind`）；
 *   · 只有位置接近（< 3.5% 屏宽高）的才算同一个点、累加次数，
 *     否则当成「另一种素材的跳过键」单独记一条。
 *
 * 只记坐标与序号，不含任何页面内容。
 */
object BlindMemory {

    private const val NAME = "skipad_blind"
    private const val KEY = "preferred"
    private const val MAX_APPS = 80
    /** 每个应用最多记几个落点。 */
    private const val MAX_POINTS_PER_APP = 3
    /** 两个落点算「同一个点」的阈值（相对屏宽高）。 */
    private const val SAME_POINT_EPS = 0.035f

    data class Hit(val index: Int, val relX: Float, val relY: Float, val hits: Int)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun parse(line: String): Hit? {
        val p = line.split('|')
        if (p.size < 5) return null
        val idx = p[1].toIntOrNull() ?: return null
        val rx = p[2].toFloatOrNull() ?: return null
        val ry = p[3].toFloatOrNull() ?: return null
        if (rx !in 0f..1f || ry !in 0f..1f) return null
        return Hit(idx, rx, ry, p[4].toIntOrNull() ?: 1)
    }

    private fun readAll(c: Context): List<Pair<String, MutableList<Hit>>> {
        val raw = sp(c).getString(KEY, "") ?: ""
        val map = LinkedHashMap<String, MutableList<Hit>>()
        raw.split('\n').forEach { line ->
            if (line.isEmpty()) return@forEach
            val pkg = line.substringBefore('|')
            if (pkg.isEmpty()) return@forEach
            val hit = parse(line) ?: return@forEach
            map.getOrPut(pkg) { ArrayList(2) }.add(hit)
        }
        return map.map { it.key to it.value }
    }

    private fun writeAll(c: Context, all: List<Pair<String, MutableList<Hit>>>) {
        val sb = StringBuilder()
        for ((pkg, hits) in all) {
            for (h in hits) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(pkg).append('|').append(h.index)
                    .append('|').append(String.format(Locale.US, "%.4f", h.relX))
                    .append('|').append(String.format(Locale.US, "%.4f", h.relY))
                    .append('|').append(h.hits)
            }
        }
        sp(c).edit().putString(KEY, sb.toString()).apply()
    }

    /** 这个应用的所有落点，命中次数多的在前。 */
    fun preferredPoints(c: Context, pkg: String): List<Hit> {
        if (pkg.isEmpty()) return emptyList()
        val hits = readAll(c).firstOrNull { it.first == pkg }?.second ?: return emptyList()
        return hits.sortedByDescending { it.hits }
    }

    /** 这个应用最可信的那个落点；没有记录返回 null。 */
    fun preferredPoint(c: Context, pkg: String): Hit? = preferredPoints(c, pkg).firstOrNull()

    /** 兼容旧接口：只要序号。 */
    fun preferred(c: Context, pkg: String): Int = preferredPoint(c, pkg)?.index ?: 0

    fun record(c: Context, pkg: String, index: Int, relX: Float, relY: Float) {
        if (pkg.isEmpty()) return
        // 自己的模拟靶子不记（理由同 Learned）
        if (isSelfPackage(c, pkg)) return
        if (index !in 0..8) return
        if (relX !in 0f..1f || relY !in 0f..1f) return
        val all = readAll(c).toMutableList()
        val slot = all.indexOfFirst { it.first == pkg }
        val hits = if (slot >= 0) all[slot].second else ArrayList<Hit>(2)
        val same = hits.indexOfFirst {
            abs(it.relX - relX) < SAME_POINT_EPS && abs(it.relY - relY) < SAME_POINT_EPS
        }
        if (same >= 0) {
            val old = hits[same]
            hits[same] = Hit(index, relX, relY, old.hits + 1)
        } else {
            hits.add(Hit(index, relX, relY, 1))
            // 只留最可信的 3 个：素材再多也不至于把存储撑爆
            hits.sortByDescending { it.hits }
            while (hits.size > MAX_POINTS_PER_APP) hits.removeAt(hits.size - 1)
        }
        if (slot >= 0) all[slot] = pkg to hits else all.add(pkg to hits)
        while (all.size > MAX_APPS) all.removeAt(0)
        writeAll(c, all)
    }

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()

    fun dump(c: Context): String = readAll(c).joinToString("\n") { (pkg, hits) ->
        hits.sortedByDescending { it.hits }.joinToString("\n") { h ->
            "$pkg|${h.index}|" + String.format(Locale.US, "%.4f|%.4f|", h.relX, h.relY) + h.hits
        }
    }
}
