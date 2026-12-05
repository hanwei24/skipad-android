package com.littlesauce.skipad

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全面自检（v1.21.11）。
 *
 * 用户在新设备上遇到「跳不过」时，原因可能有一堆：无障碍没真开、被系统限权、
 * 动画缩放异常、阈值调太高、智能盲点被关、坐标锚点算歪、记忆规则记错了点……
 * 让人一项项去猜不现实，所以这里一次性把所有可能的原因都过一遍。
 *
 * 每一项给出三个东西：
 *   · 结论（通过 / 注意 / 有问题）
 *   · 实测到的具体值（不是「正常」两个字，而是「1440×3200，锚点 (1300,220) 在屏内」）
 *   · 出问题时**该怎么办**（这是自检真正的价值，光说"失败"没用）
 *
 * 对话框底部直接把结果复制走或打成反馈包发给作者，用户不用描述半天。
 */
object Diagnose {

    const val OK = 0
    const val WARN = 1
    const val FAIL = 2

    data class Item(
        val level: Int,
        val title: String,
        val detail: String,
        /** 出问题时怎么办；正常时为 null。 */
        val fix: String? = null
    )

    data class Report(val items: List<Item>) {
        val fails: Int get() = items.count { it.level == FAIL }
        val warns: Int get() = items.count { it.level == WARN }
        val oks: Int get() = items.count { it.level == OK }

        /** 一句话结论，放在对话框顶部。 */
        fun headline(): String = when {
            fails > 0 -> "发现 $fails 个会导致完全不能工作的问题"
            warns > 0 -> "基本可用，但有 $warns 项需要注意"
            else -> "全部 $oks 项检查通过"
        }
    }

    /**
     * 跑一遍全部检查。
     *
     * @param onProgress 每项开始前回调 (已完成数, 总数, 这一项的名字)，用来驱动进度条。
     *                   自检里有读系统服务、遍历数据这些动作，点下去会愣一下，
     *                   给用户看到「正在查第几项」比转圈强。
     */
    fun run(ctx: Context, onProgress: ((Int, Int, String) -> Unit)? = null): Report {
        val items = mutableListOf<Item>()

        // 每项都是独立动作：执行时把结果追加进 items。
        // 顺序有意安排成「先确认装得对不对，再确认权限，最后看配置和数据」，
        // 因为用户最需要先知道的是「是不是包坏了」和「服务开没开」。
        val steps = mutableListOf<Pair<String, () -> Unit>>()

        steps += "安装包签名" to {
            val v = Integrity.check(ctx, deep = true)
            items += if (v.official) {
                Item(OK, "安装包签名", "官方原版 · ${Integrity.OFFICIAL_FINGERPRINT_DISPLAY}")
            } else {
                Item(
                    FAIL, "安装包签名", "和官方版本对不上（${v.fingerprint}）",
                    "这个包被人改过。为了账户安全请卸载，改用官方渠道的安装包。被改过的包会被强制停止工作"
                )
            }
        }

        steps += "版本信息" to {
            items += Item(OK, "版本", "v${BuildConfigCompat.versionName(ctx)}（${ctx.packageName}）")
        }

        steps += "无障碍服务" to {
            val enabled = isA11yEnabled(ctx, ctx.packageName)
            val state = SkipAdService.state(ctx)
            when {
                !enabled -> items += Item(
                    FAIL, "无障碍服务", "系统里没有开启",
                    "设置 → 无障碍 → 已下载的服务 → 跳跳 → 打开"
                )
                state == SkipAdService.State.RUNNING -> items += Item(
                    OK, "无障碍服务", "已开启，且正在运行"
                )
                else -> items += Item(
                    FAIL, "无障碍服务", "系统里是开启状态，但服务没在运行",
                    "通常是被系统清掉了。到设置里关一次再打开；HyperOS/MIUI 还要在 应用信息 → 右上角 ⋮ → " +
                            "允许受限制的设置，否则开关会被自动关回去"
                )
            }
        }

        steps += "服务能力" to {
            val cap = serviceCapabilities(ctx, ctx.packageName)
            if (cap != null) {
                val canRead = cap and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0
                val canGesture = cap and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0
                items += if (canRead) {
                    Item(
                        OK, "服务能力",
                        "读窗口内容=可以，手势点击=${if (canGesture) "可以" else "系统未授予"}"
                    )
                } else {
                    Item(
                        FAIL, "服务能力", "读不到窗口内容",
                        "系统没授予「读取屏幕内容」能力，读不到控件就无法判断广告。请重装应用或换一个系统版本"
                    )
                }
                if (!canGesture) {
                    items += Item(
                        WARN, "手势点击能力", "系统未授予（部分 ROM 会限制）",
                        "坐标兜底会失效，只能依赖无障碍点击。读得到「跳过」文字的广告不受影响"
                    )
                }
            }
        }

        steps += "系统动画速度" to {
            val anim = runCatching {
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f)
            items += if (anim > 1.5f) {
                Item(
                    WARN, "系统动画速度", "动画缩放 ${"%.1f".format(anim)}x（比正常慢）",
                    "动画慢会让「跳过」按钮出现得更晚，容易错过。开发者选项里把「动画程序时长缩放」调回 1x"
                )
            } else {
                Item(OK, "系统动画速度", "动画缩放 ${"%.1f".format(anim)}x")
            }
        }

        steps += "电池优化" to {
            val pm = ctx.getSystemService(PowerManager::class.java)
            val ignoring = runCatching {
                pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            }.getOrDefault(false)
            items += if (ignoring) {
                Item(OK, "电池优化", "已加入白名单，不会被限制")
            } else {
                Item(
                    WARN, "电池优化", "未加入白名单",
                    "部分系统会在后台冻结应用，导致跳过延迟。设置 → 电池 → 应用耗电管理 → 跳跳 → 允许后台运行"
                )
            }
        }

        steps += "屏幕与坐标" to {
            val dp = DeviceProfile.detect(ctx)
            items += Item(
                OK, "屏幕", "${dp.screenW}×${dp.screenH}，${dp.densityDpi}dpi，${dp.navText}"
            )
            val anchors = runCatching { dp.anchors() }.getOrDefault(emptyList())
            val inside = anchors.count {
                it.size >= 2 && it[0] > 0 && it[0] < dp.screenW && it[1] > 0 && it[1] < dp.screenH
            }
            items += if (anchors.isNotEmpty() && inside == anchors.size) {
                Item(
                    OK, "坐标兜底锚点",
                    "${anchors.size} 个点全部落在屏内（首点 ${anchors[0][0].toInt()},${anchors[0][1].toInt()}）"
                )
            } else {
                Item(
                    WARN, "坐标兜底锚点", "算出 $inside/${anchors.size} 个点有效",
                    "屏幕参数异常（可能是分屏/折叠状态）。退出分屏、把应用恢复全屏后再试"
                )
            }
        }

        steps += "开关与阈值" to {
            items += if (Prefs.enabled(ctx)) {
                Item(OK, "总开关", "已开启")
            } else {
                Item(FAIL, "总开关", "关着", "首页那个「自动跳过开屏广告」打开")
            }
            val threshold = Prefs.effectiveMinScore(ctx)
            items += if (threshold <= 32) {
                Item(WARN, "识别阈值", "$threshold 分（很宽松）", "宽松容易误点，确认没有误触后可以调回默认")
            } else {
                Item(OK, "识别阈值", "$threshold 分")
            }
            val smartBlind = Prefs.smartBlind(ctx)
            val gesture = Prefs.gesture(ctx)
            items += if (!smartBlind && !gesture) {
                Item(
                    WARN, "兜底手段", "智能盲点和手势点击都关着",
                    "读不到「跳过」文字的广告（迅雷、网盘那种）就完全没法处理。建议至少打开「广告容器智能盲点」"
                )
            } else {
                Item(
                    OK, "兜底手段",
                    "智能盲点=${if (smartBlind) "开" else "关"}，手势点击=${if (gesture) "开" else "关"}"
                )
            }
            items += Item(OK, "按应用记忆", if (Prefs.learn(ctx)) "已开启" else "关着")
        }

        steps += "记忆规则" to {
            val rules = runCatching { Learned.all(ctx) }.getOrDefault(emptyList())
            val pkgs = rules.map { it.pkg }.distinct()
            items += if (rules.isEmpty()) {
                Item(WARN, "记忆规则", "还是空的", "成功跳过一次就会开始记；一直空说明一次都没跳成功过")
            } else {
                Item(OK, "记忆规则", "${rules.size} 条，覆盖 ${pkgs.size} 个应用")
            }
        }

        steps += "失败记录" to {
            val fails = runCatching { FailLog.recent(ctx) }.getOrDefault(emptyList())
            if (fails.isEmpty()) {
                items += Item(OK, "失败记录", "没有失败记录")
            } else {
                val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                val latest = fails.first()
                items += Item(
                    WARN, "失败记录",
                    "最近 ${fails.size} 条，最新一条 ${fmt.format(Date(latest.at))} ${latest.pkg}",
                    latest.reason
                )
            }
        }

        steps += "日志占用" to {
            val capDir = runCatching { Capture.dir(ctx) }.getOrNull()
            val capSize = capDir?.listFiles()?.sumOf { it.length() } ?: 0L
            items += Item(
                OK, "日志占用",
                if (capSize == 0L) "0（没有记录日志）" else "${capSize / 1024} KB"
            )
        }

        steps += "设备与系统" to {
            items += Item(
                OK, "设备与系统",
                "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）"
            )
        }

        steps.forEachIndexed { index, (label, action) ->
            onProgress?.invoke(index, steps.size, label)
            runCatching { action() }
                .onFailure { items += Item(WARN, label, "检查出错：${it.message}") }
        }
        onProgress?.invoke(steps.size, steps.size, "完成")

        return Report(items)
    }

    /** 系统「已启用的无障碍服务」里有没有我们。 */
    private fun isA11yEnabled(ctx: Context, pkg: String): Boolean = runCatching {
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == pkg }
    }.getOrDefault(false)

    /** 拿到我们服务被授予的能力位；没启用过就是 null。 */
    private fun serviceCapabilities(ctx: Context, pkg: String): Int? = runCatching {
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .firstOrNull { it.resolveInfo.serviceInfo.packageName == pkg }
            ?.capabilities
    }.getOrNull()

    /** 把结果拼成可复制的纯文本（发给作者用）。 */
    fun asText(ctx: Context, r: Report): String = buildString {
        appendLine("=== 跳跳 自检报告 ===")
        appendLine(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        appendLine(r.headline())
        appendLine()
        r.items.forEach {
            val mark = when (it.level) {
                FAIL -> "✗"
                WARN -> "!"
                else -> "✓"
            }
            appendLine("$mark ${it.title}：${it.detail}")
            it.fix?.let { f -> appendLine("   → $f") }
        }
        appendLine()
        appendLine("——— 运行时诊断 ———")
        append(SkipAdService.deviceReport())
    }
}
