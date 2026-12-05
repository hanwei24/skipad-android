package com.littlesauce.skipad

import android.content.Context
import android.content.SharedPreferences
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 按应用记忆的「跳过按钮」规则（v1.10.0）。
 *
 * 为什么需要它：
 *
 *  Detector 的判定完全基于「这一次」的无障碍树。开屏广告的形态千奇百怪，
 *  总有几个应用永远卡在弱证据上（裸倒计时、自绘按钮、没有广告字样），
 *  每次都靠三档放宽 + 坐标兜底去赌，命中率和耗时都不稳定。
 *
 *  但只要在一台机器上成功点过一次，那个控件的 viewId / 文案下次大概率还在。
 *  于是「按包名记住成功过的规则」，下一轮窗口里直接给它 STRONG 待遇：
 *  不看位置、不等广告页判定，第一拍就能点。
 *
 * 学习是有门槛的：
 *
 *  - 只记「点完 1.2 秒后按钮真的消失了」的规则（见 SkipAdService.scheduleLearn），
 *    点了没反应的不记，避免把误点学成永久规则；
 *  - 同一应用最多留 4 条，命中次数多的优先，长期不用的自然被挤掉；
 *  - 全局最多 60 个应用，超出按最后使用时间淘汰；
 *  - 用户可以在界面里一键清空。
 *
 * 存的是「控件指纹」，不涉及任何页面内容：
 *  id / 文案 / 相对坐标 / 命中次数 / 最后时间。
 */
object Learned {

    data class Rule(
        val pkg: String,
        val idName: String,
        val label: String,
        val hits: Int,
        val at: Long,
        val relX: Float,
        val relY: Float
    ) {
        /** 同一应用内去重的键：优先用 viewId，没有 id 才退回文案。 */
        val key: String
            get() = if (idName.isNotEmpty()) "id:$idName" else "txt:$label"

        fun title(): String = when {
            idName.isNotEmpty() && label.isNotEmpty() -> "「$label」  id=$idName"
            idName.isNotEmpty() -> "id=$idName"
            else -> "「$label」"
        }

        fun timeText(): String =
            SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(at))
    }

    private const val NAME = "skipad_learned"
    private const val KEY = "rules"

    private const val MAX_PER_PKG = 4
    private const val MAX_TOTAL = 60

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ 读

    fun all(c: Context): List<Rule> =
        // 顺带滤掉历史版本可能已经记进去的「自身规则」（只影响展示，不动用户数据）
        parse(sp(c).getString(KEY, "") ?: "").filterNot { isSelfPackage(c, it.pkg) }

    fun forPkg(c: Context, pkg: String): List<Rule> =
        all(c).filter { it.pkg == pkg }.sortedWith(compareByDescending<Rule> { it.hits }.thenByDescending { it.at })

    /** 该应用当前最可信的一条规则；没有就返回 null。 */
    fun get(c: Context, pkg: String): Rule? = forPkg(c, pkg).firstOrNull()

    // ------------------------------------------------------------------ 写

    /** 记录一次「确认成功」的命中：同一指纹累加次数，否则新增一条。 */
    fun record(c: Context, pkg: String, idName: String, label: String, relX: Float, relY: Float) {
        if (pkg.isEmpty()) return
        // 自己的模拟靶子不记：那不是真实广告，记下来只会污染后来的判定
        if (isSelfPackage(c, pkg)) return
        if (idName.isEmpty() && label.isEmpty()) return

        val now = System.currentTimeMillis()
        val list = all(c).toMutableList()
        val key = if (idName.isNotEmpty()) "id:$idName" else "txt:$label"
        val old = list.firstOrNull { it.pkg == pkg && it.key == key }

        list.removeAll { it.pkg == pkg && it.key == key }
        list.add(
            0,
            Rule(
                pkg = pkg,
                idName = idName.take(80),
                label = label.take(40),
                hits = (old?.hits ?: 0) + 1,
                at = now,
                relX = relX,
                relY = relY
            )
        )

        // 同一应用只留最可靠的几条
        val mine = list.filter { it.pkg == pkg }
        if (mine.size > MAX_PER_PKG) {
            val drop = mine.sortedWith(compareBy<Rule> { it.hits }.thenBy { it.at })
                .take(mine.size - MAX_PER_PKG)
                .map { it.key }
                .toSet()
            list.removeAll { it.pkg == pkg && it.key in drop }
        }

        // 全局上限：按最后使用时间淘汰
        val trimmed = if (list.size > MAX_TOTAL) {
            list.sortedByDescending { it.at }.take(MAX_TOTAL)
        } else {
            list
        }

        save(c, trimmed)
    }

    fun clear(c: Context) = sp(c).edit().remove(KEY).apply()

    // ------------------------------------------------------------------ 序列化

    private fun save(c: Context, list: List<Rule>) {
        val text = list.joinToString("\n") { r ->
            listOf(
                enc(r.pkg),
                enc(r.idName),
                enc(r.label),
                r.hits.toString(),
                r.at.toString(),
                r.relX.toString(),
                r.relY.toString()
            ).joinToString("|")
        }
        sp(c).edit().putString(KEY, text).apply()
    }

    private fun parse(text: String): List<Rule> {
        if (text.isBlank()) return emptyList()
        return text.split('\n').mapNotNull { line ->
            val p = line.split('|')
            if (p.size < 7) return@mapNotNull null
            runCatching {
                Rule(
                    pkg = dec(p[0]),
                    idName = dec(p[1]),
                    label = dec(p[2]),
                    hits = p[3].toIntOrNull() ?: 1,
                    at = p[4].toLongOrNull() ?: 0L,
                    relX = p[5].toFloatOrNull() ?: -1f,
                    relY = p[6].toFloatOrNull() ?: -1f
                )
            }.getOrNull()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
