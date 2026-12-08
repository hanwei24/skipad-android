package com.littlesauce.skipad

import android.content.Context

/**
 * 防失控（v1.24.1）。
 *
 * 用户反馈的那一幕：**跳过失败了，他想自己退出去，结果我们还在按节拍抢操作**。
 * 一个窗口里我们只打两发、每发之间隔 0.9/1.1 秒，单看每一发都「有礼貌」；
 * 但应用一直跳过失败时，用户每打开一次就被抢两下，感受就是「这软件在跟我抢手机」。
 *
 * 这里记的是「这个应用最近跳得怎么样」，不是页面内容：
 *
 *   pkg|连续失败次数|冷静期截止时刻|最后一次失败时刻
 *
 * 规则（都能在 [SkipAdService] 的常量里看到）：
 *   · 一个广告窗口里我们点过、但整场没命中 → 记一次失败；
 *   · 失败 3 次 → 该应用冷静 2 分钟，期间一次都不点，也不弹提示；
 *   · 失败 6 次 → 10 分钟；失败 9 次及以上 → 1 小时；
 *   · 中间只要成功跳过过一次，计数清零；
 *   · 半小时没再失败，旧账也清零（换了网络/换了版本，不该一直记仇）。
 *
 * 只记包名、次数和时间戳。
 */
object RunawayGuard {

    private const val NAME = "skipad_guard"
    private const val KEY = "fail"
    private const val MAX_APPS = 60
    /** 失败多少次后开始冷静。 */
    const val STRIKE_LIMIT = 3
    /** 两次失败间隔超过这个时间就重新计数（半小时）。 */
    const val DECAY_MS = 30 * 60_000L

    data class State(val fails: Int, val blockedUntil: Long, val lastFailAt: Long)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun parse(line: String): Pair<String, State>? {
        val p = line.split('|')
        if (p.size < 4) return null
        val fails = p[1].toIntOrNull() ?: return null
        val until = p[2].toLongOrNull() ?: 0L
        val last = p[3].toLongOrNull() ?: 0L
        return p[0] to State(fails, until, last)
    }

    private fun load(c: Context): LinkedHashMap<String, State> {
        val out = LinkedHashMap<String, State>()
        val raw = sp(c).getString(KEY, "") ?: ""
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val (pkg, st) = parse(line) ?: continue
            out[pkg] = st
        }
        return out
    }

    private fun save(c: Context, map: Map<String, State>) {
        var list = map.entries.toList()
        if (list.size > MAX_APPS) {
            list = list.sortedByDescending { it.value.lastFailAt }.take(MAX_APPS)
        }
        val text = list.joinToString("\n") { (pkg, st) ->
            "$pkg|${st.fails}|${st.blockedUntil}|${st.lastFailAt}"
        }
        sp(c).edit().putString(KEY, text).apply()
    }

    fun state(c: Context, pkg: String, now: Long): State {
        val st = load(c)[pkg] ?: return State(0, 0L, 0L)
        // 太久没失败：旧账不算
        if (st.lastFailAt > 0L && now - st.lastFailAt > DECAY_MS) return State(0, 0L, 0L)
        return st
    }

    /** 还在冷静期里的剩余毫秒数，0 表示没被拦。 */
    fun blockedRemainMs(c: Context, pkg: String, now: Long): Long {
        val st = state(c, pkg, now)
        return (st.blockedUntil - now).coerceAtLeast(0L)
    }

    /**
     * 记一次「点了但没跳过去」。返回最新的失败次数和这次给出的冷静时长（毫秒，0=不冷静）。
     */
    fun recordFail(c: Context, pkg: String, now: Long): Pair<Int, Long> {
        // 自己包名不记（正常手机上我们自己的页面里不会出现广告窗口）；
        // 是否调用由 SkipAdService 决定，测试靶子那种情况由它显式放行。
        if (pkg.isBlank()) return 0 to 0L
        val map = load(c)
        val old = state(c, pkg, now)
        val fails = old.fails + 1
        val cool = when {
            fails >= 9 -> 60 * 60_000L
            fails >= 6 -> 10 * 60_000L
            fails >= STRIKE_LIMIT -> 2 * 60_000L
            else -> 0L
        }
        val until = if (cool > 0L) now + cool else old.blockedUntil
        map[pkg] = State(fails, until, now)
        save(c, map)
        return fails to cool
    }

    /** 成功跳过一次：清零。 */
    fun recordHit(c: Context, pkg: String) {
        if (pkg.isBlank()) return
        val map = load(c)
        if (!map.containsKey(pkg)) return
        map.remove(pkg)
        save(c, map)
    }

    fun clearAll(c: Context) {
        sp(c).edit().clear().apply()
    }

    /**
     * 正在冷静期的应用（包名 → 剩余毫秒），按剩余时间从长到短。
     *
     * v1.24.3：首页「失败冷静」那一行要能一眼看到「现在有几个被拦着」，
     * 所以给了这个轻量查询 —— 只读一次 prefs，不做任何写操作。
     */
    fun blocked(c: Context, now: Long): List<Pair<String, Long>> =
        load(c).keys.mapNotNull { pkg ->
            val remain = blockedRemainMs(c, pkg, now)
            if (remain > 0L) pkg to remain else null
        }.sortedByDescending { it.second }

    /** 包名、失败次数、剩余冷静毫秒，给「解除冷静」弹窗用。 */
    fun active(c: Context, now: Long): List<Triple<String, Int, Long>> =
        load(c).keys.mapNotNull { pkg ->
            val st = state(c, pkg, now)
            val remain = (st.blockedUntil - now).coerceAtLeast(0L)
            if (remain > 0L) Triple(pkg, st.fails, remain) else null
        }.sortedByDescending { it.third }

    fun dump(c: Context): String {
        val map = load(c)
        if (map.isEmpty()) return "（没有记录）"
        return map.entries.joinToString("\n") { (pkg, st) ->
            "$pkg 失败${st.fails}次 冷静至${st.blockedUntil}"
        }
    }
}
