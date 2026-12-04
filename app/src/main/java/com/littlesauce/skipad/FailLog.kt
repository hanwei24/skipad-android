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

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()

    fun lastFor(c: Context, pkg: String): Entry? = recent(c).firstOrNull { it.pkg == pkg }
}
