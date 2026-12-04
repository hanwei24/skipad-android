package com.littlesauce.skipad

import android.content.Context

/**
 * 盲点锚点自学习（v1.13.0）。
 *
 * 智能盲点按机型算出三组锚点，但每个广告 SDK 把「跳过」画在哪儿并不一样。
 * 一旦某一发锚点真的让广告消失了，就记住这个应用用的是第几发；
 * 下次直接从那一发开始试，既快又少点两下。
 *
 * 只记「包名 → 锚点序号」，不涉及任何页面内容。
 */
object BlindMemory {

    private const val NAME = "skipad_blind"
    private const val KEY = "preferred"

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun preferred(c: Context, pkg: String): Int {
        val raw = sp(c).getString(KEY, "") ?: ""
        raw.split('\n').forEach { line ->
            val p = line.split('|')
            if (p.size == 2 && p[0] == pkg) return p[1].toIntOrNull() ?: 0
        }
        return 0
    }

    fun record(c: Context, pkg: String, index: Int) {
        if (pkg.isEmpty() || index !in 0..2) return
        val raw = sp(c).getString(KEY, "") ?: ""
        val map = LinkedHashMap<String, Int>()
        raw.split('\n').forEach { line ->
            val p = line.split('|')
            if (p.size == 2) p[1].toIntOrNull()?.let { map[p[0]] = it }
        }
        map[pkg] = index
        // 最多记 60 个应用
        while (map.size > 60) {
            val first = map.keys.firstOrNull() ?: break
            map.remove(first)
        }
        sp(c).edit().putString(KEY, map.entries.joinToString("\n") { "${it.key}|${it.value}" }).apply()
    }

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()
}
