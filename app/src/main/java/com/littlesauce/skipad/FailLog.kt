package com.littlesauce.skipad

import android.content.Context

/**
 * 跳过失败记录。只在窗口期结束仍未命中时写入，最多留 20 条。
 * 用来告诉用户「哪几个应用最近跳不过」，而不是让他自己翻日志。
 */
object FailLog {

    private const val NAME = "skipad_fails"
    private const val KEY = "entries"
    private const val MAX = 20

    data class Entry(val pkg: String, val at: Long, val reason: String)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun record(c: Context, pkg: String, reason: String) {
        // 自己的模拟靶子失败不算「跳不过的应用」，不该占着失败记录
        if (isSelfPackage(c, pkg)) return
        val p = sp(c)
        val list = (p.getString(KEY, "") ?: "")
            .split('\n')
            .filter { it.isNotBlank() }
            .toMutableList()
        // 同一个包只保留最新一条
        list.removeAll { it.substringBefore('|') == pkg }
        list.add(0, "$pkg|${System.currentTimeMillis()}|$reason")
        while (list.size > MAX) list.removeAt(list.size - 1)
        p.edit().putString(KEY, list.joinToString("\n")).apply()
    }

    fun recent(c: Context): List<Entry> =
        (sp(c).getString(KEY, "") ?: "")
            .split('\n')
            .filter { it.isNotBlank() }
            .mapNotNull {
                val parts = it.split('|')
                if (parts.size < 3) null
                else Entry(parts[0], parts[1].toLongOrNull() ?: 0L, parts.drop(2).joinToString("|"))
            }
            // 自身包名不进失败记录：模拟靶子的失败不是「哪个应用跳不过」
            .filterNot { isSelfPackage(c, it.pkg) }

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()

}
