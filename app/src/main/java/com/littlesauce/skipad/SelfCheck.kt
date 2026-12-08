package com.littlesauce.skipad

import android.content.Context
import android.os.Build
import android.view.WindowManager

/**
 * 本机自动适配检测。
 *
 * 换设备跳不过，根因几乎都是屏幕比例 / 密度不同导致「角落」判定失灵。
 * 这里在首次启动时量一遍屏幕、判定设备形态、算出适配后的判定区域，
 * 让用户看得见「它已经针对这台机器调过了」。
 *
 * 不需要无障碍服务也能跑完前三项，只有「无障碍服务」那一项依赖它。
 */
object SelfCheck {

    data class Step(
        val title: String,
        val detail: String,
        val ok: Boolean
    )

    data class Report(
        val steps: List<Step>,
        val screenW: Int,
        val screenH: Int,
        val densityDpi: Int,
        val deviceClass: String,
        val serviceRunning: Boolean,
        val compat: List<Compat.Finding> = emptyList()
    ) {
        val pass: Boolean get() = steps.all { it.ok }

        fun summary(): String = when {
            !serviceRunning -> "屏幕已适配（$deviceClass），还差打开无障碍服务"
            else -> "已针对 ${screenW}×${screenH} 的$deviceClass 完成适配"
        }
    }

    fun run(ctx: Context): Report {
        val wm = ctx.getSystemService(WindowManager::class.java)
        var w = 0
        var h = 0

        // 与无障碍服务里完全一致的取尺寸逻辑：maximumWindowMetrics 优先
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val b = wm?.maximumWindowMetrics?.bounds
                if (b != null) {
                    w = b.width()
                    h = b.height()
                }
            }
        }
        if (w == 0 || h == 0) {
            val dm = ctx.resources.displayMetrics
            w = dm.widthPixels
            h = dm.heightPixels
        }

        val dpi = ctx.resources.displayMetrics.densityDpi
        val running = SkipAdService.state(ctx) == SkipAdService.State.RUNNING
        val cls = deviceClass(w, h, dpi)
        val profile = DeviceProfile.ensure(ctx)
        val compat = Compat.check(ctx)

        val steps = listOf(
            Step(
                "识别机型",
                "${profile.displayName()}（${profile.model}）· API ${profile.sdk}",
                true
            ),
            Step("测量屏幕", "$w × $h", w > 0 && h > 0),
            Step("读取显示密度", "$dpi dpi", dpi > 0),
            Step(
                "实测系统栏",
                "状态栏/挖孔 ${profile.topInset}px · 导航 ${profile.bottomInset}px · ${profile.navText}",
                profile.topInset > 0
            ),
            Step("无障碍服务", if (running) "运行中" else "未开启，稍后可在菜单里补", running),
            Step("校准判定区域", cornerHint(cls), true),
            // v1.21.18：兼容性单独成一步。有问题时 ok=false，标题直接写结论，
            // 用户不用去猜「到底哪里不兼容」。具体怎么修在点开的详情里。
            Step(
                "机型兼容性",
                if (compat.none { it.level == Compat.BLOCK }) {
                    "本机 ${Compat.deviceLine()}，没有阻断项"
                } else {
                    compat.filter { it.level == Compat.BLOCK }.joinToString("；") { it.text }
                },
                compat.none { it.level == Compat.BLOCK }
            )
        ) + Guard.fullCheck(ctx).map { g ->
            // v1.22.1：签名 / 注入 / root / 模拟器 / 网络权限五项安全体检
            // 并入首次启动自检 —— 用户在这一屏就能看到「这台机器的环境值不值得信任」
            Step("安全 · ${g.title}", g.detail, g.ok)
        }

        return Report(steps, w, h, dpi, cls, running, compat)
    }

    /** 按短边 dp 判定设备形态，和识别引擎的宽松档位对应。 */
    private fun deviceClass(w: Int, h: Int, dpi: Int): String {
        if (w <= 0 || h <= 0 || dpi <= 0) return "设备"
        val minDp = minOf(w, h) * 160f / dpi
        return when {
            minDp >= 840f -> "平板"
            minDp >= 600f -> "折叠屏/大屏"
            else -> "手机"
        }
    }

    private fun cornerHint(cls: String): String = when (cls) {
        "平板" -> "角落判定已放宽，按钮在偏内侧也能命中"
        "折叠屏/大屏" -> "角落判定已适配，展开合上都可用"
        else -> "四角判定就绪"
    }
}
