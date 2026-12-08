package com.littlesauce.skipad

import android.content.Context

/**
 * 用户自定义规则（v1.21.18 新增）。
 *
 * 为什么需要它：编译进 APK 的 402 条词 + 36 个应用的专属特征，是从 GKD 语料里挖出来的，
 * 覆盖不到剩下的几百个应用。而那些应用里用的跳过键千奇百怪，
 * 与其等作者一个个补，不如让用户自己加一条 —— 他知道那个按钮叫什么。
 *
 * 存储：SharedPreferences 里一个字符串集合，每条是 "kind|pkg|value"。
 *   kind = t 表示按文案匹配（整句相等，忽略大小写）
 *   kind = i 表示按 id 匹配（取 :id/ 之后的资源名，忽略大小写）
 *   pkg  = "*" 表示对所有应用生效；否则只在这个包名下生效
 *
 * 命中后的权重等同 AppTraits（52 分），但**仍然要过位置和体量闸**，
 * 也就是说自定义规则不会让它在屏幕正中间乱点。这一点是刻意的：
 * 用户加规则是为了解决「按钮认识但没点」，不是为了放开安全边界。
 */
object CustomRules {

    private const val SP = "custom_rules"
    private const val KEY = "rules_v1"
    const val KIND_TEXT = 0
    const val KIND_ID = 1
    const val WILDCARD = "*"

    data class Rule(val kind: Int, val pkg: String, val value: String) {
        // 分隔符必须是 \u0001 而不是 "|"：
    // 1) load() 就是按 \u0001 切的，两边不一致会让所有规则在读取时被丢弃
    //    （add 当场成功、列表却一直是空，规则重启后消失）；
    // 2) 用户照抄按钮文案时很可能带竖线，比如「广告 | 跳过」，用 | 当分隔符会被切碎。
    fun encode(): String = "${if (kind == KIND_ID) "i" else "t"}\u0001$pkg\u0001$value"
        val kindText: String get() = if (kind == KIND_ID) "id" else "文案"
        val pkgText: String get() = if (pkg == WILDCARD) "全部应用" else pkg
    }

    // 进程内缓存。服务是长驻的，每帧都读一遍 SharedPreferences 太浪费，
    // 所以在 init / 增删时刷新，判定路径上只查内存。
    @Volatile
    private var cached: List<Rule> = emptyList()
    @Volatile private var dbgAt = 0L

    fun init(ctx: Context) {
        cached = load(ctx)
        if (BuildConfig.LICENSE_TWEAK) DebugLog.add("CUSTOM", "init 加载 ${cached.size} 条")
    }

    fun load(ctx: Context): List<Rule> {
        val raw = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .getStringSet(KEY, emptySet()) ?: emptySet()
        return raw.mapNotNull { s ->
            val p = s.split('\u0001')
            if (p.size != 3) return@mapNotNull null
            val kind = if (p[0] == "i") KIND_ID else KIND_TEXT
            Rule(kind, p[1], p[2])
        }.sortedWith(compareBy({ it.pkg }, { it.kind }, { it.value }))
    }

    fun all(ctx: Context): List<Rule> {
        if (cached.isEmpty()) init(ctx)
        return cached
    }

    fun count(ctx: Context): Int = all(ctx).size

    fun add(ctx: Context, kind: Int, pkg: String, value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return false
        val p = pkg.trim().ifEmpty { WILDCARD }
        val cur = load(ctx).toMutableList()
        val r = Rule(kind, p, v)
        if (cur.any { it.kind == kind && it.pkg == p && it.value.equals(v, ignoreCase = true) }) {
            return false
        }
        cur.add(r)
        save(ctx, cur)
        return true
    }

    fun remove(ctx: Context, rule: Rule) {
        val cur = load(ctx).toMutableList()
        cur.removeAll { it.kind == rule.kind && it.pkg == rule.pkg && it.value == rule.value }
        save(ctx, cur)
    }

    fun clear(ctx: Context) = save(ctx, emptyList())

    private fun save(ctx: Context, list: List<Rule>) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY, list.map { it.encode() }.toSet())
            .apply()
        cached = list.sortedWith(compareBy({ it.pkg }, { it.kind }, { it.value }))
    }

    /**
     * 判定：这条文案 / 这个 id 有没有被用户加过规则。
     * 与 AppTraits 一样，只在已经通过「小控件 + 四角」的节点上才会被调用。
     */
    fun hit(pkg: String?, text: String?, id: String?): Rule? {
        val p = pkg ?: return null
        val tail = if (id != null && id.contains(":id/")) id.substringAfter(":id/") else id
        val t = text?.trim()
        if (cached.isEmpty()) {
            if (BuildConfig.LICENSE_TWEAK) {
                val n = System.currentTimeMillis()
                if (n - dbgAt > 1500L) { dbgAt = n; DebugLog.add("CUSTOM", "未命中：规则表是空的（服务没加载到规则）") }
            }
            return null
        }
        // 临时诊断：只在调试包里打，1.5 秒最多一行，用来确认
        // 「规则到底加载了几条 / 包名对不对 / 文案对不对」
        if (BuildConfig.LICENSE_TWEAK) {
            val now = System.currentTimeMillis()
            if (now - dbgAt > 1500L) {
                dbgAt = now
                DebugLog.add("CUSTOM", "查询 pkg=$p text=$t id=$tail 已加载规则=${cached.size} " +
                        cached.joinToString(" ; ") { "${it.kindText}:${it.pkg}:${it.value}" })
            }
        }
        for (r in cached) {
            if (r.pkg != WILDCARD && r.pkg != p) continue
            if (r.kind == KIND_TEXT) {
                if (!t.isNullOrEmpty() && t.equals(r.value, ignoreCase = true)) return r
            } else {
                if (!tail.isNullOrEmpty() && tail.equals(r.value, ignoreCase = true)) return r
            }
        }
        return null
    }
}
