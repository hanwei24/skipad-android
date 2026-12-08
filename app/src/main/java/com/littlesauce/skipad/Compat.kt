package com.littlesauce.skipad

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process

/**
 * 机型 / 系统兼容性判定（v1.21.18 新增）。
 *
 * 起因：这个 App 全靠无障碍 + 位置判断吃饭，而各家的系统在这两块上的行为差别很大。
 * 在小米上跑得好，换到别的机器可能因为「受限设置」没允许、或者读不到系统栏高度而失效 ——
 * 用户看到的现象只是「跳不过广告」，根本不知道是自己手机没配对。
 *
 * 所以这里把「能不能跑」的判断集中到一个地方，首页警示区按级别标红/标橙，
 * 让用户在抱怨之前先看到自己缺哪一步。
 *
 * 分级沿用警示区：BLOCK = 不修完全不工作（红），RISK = 能用但可能出错（橙）。
 * 注意：**无障碍服务有没有在跑不在这里判**，那是 MainAdapter.bindWarnings 的 P0 项，
 * 重复列两遍只会让人以为有两个问题。
 */
object Compat {

    const val BLOCK = 0
    const val RISK = 1

    /**
     * 一条结论。
     *
     * @param level BLOCK / RISK
     * @param text  一句话结论（会显示在首页警示区，要短）
     * @param fix   怎么办（设备自检页展示，可长）
     */
    data class Finding(val level: Int, val text: String, val fix: String)

    /** 这个 App 用到的能力最低需要 Android 10（无障碍的窗口事件与 inset 行为在这之前不稳）。 */
    private const val MIN_SDK = 29

    fun check(ctx: Context): List<Finding> {
        val out = ArrayList<Finding>()

        // 1) 系统版本
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            out.add(
                Finding(
                    BLOCK,
                    "系统版本过低：Android ${Build.VERSION.RELEASE}",
                    "本应用需要 Android 10 及以上。低于这个版本的窗口事件与系统栏行为不稳定，" +
                        "识别会时灵时不灵，建议换一台 Android 10+ 的设备。"
                )
            )
        }

        // 2) 受限设置（Android 13+ 侧载应用最常踩的坑）
        if (restrictedSettingsBlocked(ctx)) {
            out.add(
                Finding(
                    BLOCK,
                    "系统锁住了无障碍权限（受限设置未允许）",
                    "路径：设置 → 应用 → 跳跳 → 右上角菜单/权限 → 「允许受限制的设置」，" +
                        "然后回无障碍里重新打开一次开关。不开这一项，无障碍开关会自己弹回去，或者开了一会儿被系统关掉。"
                )
            )
        }

        // 3) 读不到系统栏高度 —— 位置闸靠它算四角，取不到就退化成整屏
        val insetTop = runCatching {
            val res = ctx.resources
            val id = res.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) res.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        if (insetTop <= 0) {
            out.add(
                Finding(
                    RISK,
                    "读不到状态栏高度，四角判定会退化",
                    "这台机器没有暴露 status_bar_height。应用会自动退回「小控件 + 文字密度」判定，" +
                        "仍能跳大部分开屏广告，但右上角那种特别小的跳过键可能点不到。"
                )
            )
        }

        // 4) 已知需要额外设置的厂商 —— 只提示，不判失败
        val vendor = vendorName()
        if (vendor != null) {
            out.add(
                Finding(
                    RISK,
                    "$vendor 需要单独开后台权限",
                    "$vendor 的系统会限制后台应用，服务被清掉之后跳广告就停了。建议：" +
                        "① 应用信息里打开「自启动」；② 电池/省电策略设为「不限制」；" +
                        "③ 最近任务里给跳跳加锁。做完这三步再回来，首页状态卡会变回「运行中」。"
                )
            )
        }

        return out
    }

    /** 一行给 UI 用的机型描述，例如「Xiaomi 23116PN5BC · Android 17」。 */
    fun deviceLine(): String =
        "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"

    /**
     * Android 13 起，侧载应用默认拿不到「受限设置」权限，
     * 表现是无障碍开关能打开但会被系统反复关掉。
     */
    private fun restrictedSettingsBlocked(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return try {
            val am = ctx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = am.unsafeCheckOpNoThrow(
                "android:access_restricted_settings",
                Process.myUid(),
                ctx.packageName
            )
            mode == AppOpsManager.MODE_IGNORED
        } catch (t: Throwable) {
            // 有些 ROM 没有这个 op，查不到就当没被禁，不要因此误报
            false
        }
    }

    /** 已知会限制后台的厂商；匹配不到返回 null。 */
    private fun vendorName(): String? {
        val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> "小米 / Redmi"
            m.contains("huawei") || m.contains("honor") -> "华为 / 荣耀"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> "OPPO / 一加 / realme"
            m.contains("vivo") || m.contains("iqoo") -> "vivo / iQOO"
            m.contains("samsung") -> "三星"
            m.contains("meizu") -> "魅族"
            else -> null
        }
    }
}
