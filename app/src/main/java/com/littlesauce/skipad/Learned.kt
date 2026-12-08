package com.littlesauce.skipad

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 按应用记忆的「跳过按钮」规则（v1.10.0，v1.21.18 加强）。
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
 * v1.21.18 加了两道「别学坏」的闸：
 *
 *  1. **版本指纹**：记下学习当时那个应用的 versionCode。应用一升级，控件树通常
 *     跟着改，旧指纹大概率失效 —— 直接不再采信，等下次重新学到。避免拿着上一版
 *     的 id 去点新版界面（那正是最容易误点支付按钮的情形）。
 *  2. **失败计数**：点了之后按钮还在（说明没点动 / 点错），记一次失败。失败累计到
 *     3 次的规则直接删掉，并且每次失败都扣一次命中数 —— 一条被证明不可靠的规则
 *     不该继续享受「不看位置直接点」的待遇。
 *
 * 存的是「控件指纹」，不涉及任何页面内容：
 *  id / 文案 / 相对坐标 / 命中次数 / 失败次数 / 学习时的版本号 / 最后时间。
 */
object Learned {

    data class Rule(
        val pkg: String,
        val idName: String,
        val label: String,
        val hits: Int,
        val at: Long,
        val relX: Float,
        val relY: Float,
        /** 学习当时该应用的 versionCode；0 表示旧数据或读不到。 */
        val ver: Int = 0,
        /** 这条规则点了没生效的次数。 */
        val fails: Int = 0
    ) {
        /** 同一应用内去重的键：优先用 viewId，没有 id 才退回文案。 */
        val key: String
            get() = if (idName.isNotEmpty()) "id:$idName" else "txt:$label"

        fun title(): String = when {
            idName.isNotEmpty() && label.isNotEmpty() -> "「$label」  id=$idName"
            idName.isNotEmpty() -> "id=$idName"
            else -> "「$label」"
        }

        /** 「3 次 · 失败 1 次」这种给人看的短句。 */
        fun statText(): String =
            if (fails > 0) "$hits 次 · 失败 $fails 次" else "$hits 次"
    }

    private const val NAME = "skipad_learned"
    private const val KEY = "rules"

    private const val MAX_PER_PKG = 4
    private const val MAX_TOTAL = 60

    /** 失败累计到这个次数就把规则删掉：宁可重新学，也不要留着一条老点不动的。 */
    private const val FAIL_DROP = 3

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 应用版本号缓存：Detector 每帧都可能问一次，别每帧去查 PackageManager。 */
    private val verCache = HashMap<String, Int>()

    /**
     * 当前安装版本的 versionCode；读不到返回 0（读不到就不做版本校验，
     * 免得因为一次 PackageManager 异常把用户已经学到的东西全废掉）。
     */
    @Suppress("DEPRECATION")
    fun verOf(c: Context, pkg: String): Int {
        verCache[pkg]?.let { return it }
        val v = runCatching {
            val pi = c.packageManager.getPackageInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
        }.getOrDefault(0)
        if (verCache.size > 96) verCache.clear()
        verCache[pkg] = v
        return v
    }

    // ------------------------------------------------------------------ 读

    fun all(c: Context): List<Rule> =
        // 顺带滤掉历史版本可能已经记进去的「自身规则」（只影响展示，不动用户数据）
        parse(sp(c).getString(KEY, "") ?: "").filterNot { isSelfPackage(c, it.pkg) }

    fun forPkg(c: Context, pkg: String): List<Rule> {
        val cur = verOf(c, pkg)
        return all(c)
            .filter { it.pkg == pkg }
            // 版本对不上就不再采信：应用升级过，控件树基本都变了
            .filter { it.ver == 0 || cur == 0 || it.ver == cur }
            .sortedWith(compareByDescending<Rule> { it.hits - it.fails }.thenByDescending { it.at })
    }

    /** 该应用当前最可信的一条规则；没有就返回 null。 */
    fun get(c: Context, pkg: String): Rule? = forPkg(c, pkg).firstOrNull()

    /** 某个应用学到几条、命中几次、失败几次。识别库的「按应用」页用它。 */
    fun stats(c: Context, pkg: String): Triple<Int, Int, Int> {
        val l = forPkg(c, pkg)
        return Triple(l.size, l.sumOf { it.hits }, l.sumOf { it.fails })
    }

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
                relY = relY,
                // 学习时顺手记下版本号：下次应用一升级，这条就不再采信
                ver = verOf(c, pkg),
                fails = 0
            )
        )

        // 同一应用只留最可靠的几条
        val mine = list.filter { it.pkg == pkg }
        if (mine.size > MAX_PER_PKG) {
            val drop = mine.sortedWith(compareBy<Rule> { it.hits - it.fails }.thenBy { it.at })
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

    /**
     * 记录一次「点了但没生效」。
     *
     * 调用点在 SkipAdService 的 1.2 秒复查里：按钮还在、页面也没换 —— 说明这一下
     * 要么点空了，要么点在了别的控件上。每次失败扣一次命中，累计 3 次直接丢弃。
     *
     * @return true 表示这条规则已经被删掉了（调用方可以据此更新界面/日志）
     */
    fun penalize(c: Context, pkg: String, idName: String, label: String): Boolean {
        if (pkg.isEmpty()) return false
        val key = when {
            idName.isNotEmpty() -> "id:$idName"
            label.isNotEmpty() -> "txt:$label"
            else -> return false
        }
        val list = all(c).toMutableList()
        val i = list.indexOfFirst { it.pkg == pkg && it.key == key }
        if (i < 0) return false

        val r = list[i]
        val nf = r.fails + 1
        if (nf >= FAIL_DROP) {
            list.removeAt(i)
            save(c, list)
            return true
        }
        list[i] = r.copy(fails = nf, hits = (r.hits - 1).coerceAtLeast(0))
        save(c, list)
        return false
    }

    fun clear(c: Context) {
        sp(c).edit().remove(KEY).apply()
        verCache.clear()
    }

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
                r.relY.toString(),
                r.ver.toString(),
                r.fails.toString()
            ).joinToString("|")
        }
        sp(c).edit().putString(KEY, text).apply()
    }

    private fun parse(text: String): List<Rule> {
        if (text.isBlank()) return emptyList()
        return text.split('\n').mapNotNull { line ->
            val p = line.split('|')
            // 兼容老版本写下的 7 列数据（没有 ver / fails）
            if (p.size < 7) return@mapNotNull null
            runCatching {
                Rule(
                    pkg = dec(p[0]),
                    idName = dec(p[1]),
                    label = dec(p[2]),
                    hits = p[3].toIntOrNull() ?: 1,
                    at = p[4].toLongOrNull() ?: 0L,
                    relX = p[5].toFloatOrNull() ?: -1f,
                    relY = p[6].toFloatOrNull() ?: -1f,
                    ver = p.getOrNull(7)?.toIntOrNull() ?: 0,
                    fails = p.getOrNull(8)?.toIntOrNull() ?: 0
                )
            }.getOrNull()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
