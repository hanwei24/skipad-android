package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 全面模拟跳广告（v1.21.12）。
 *
 * 以前那个「跑一次自检」只是随手弹一个靶子页，看完就完事 —— 用户既不知道
 * 到底哪一类广告没跳掉，也没法把结果交给作者。现在改成按真实广告形态
 * 逐个跑一遍，每一项都给结论。
 *
 * 六种形态覆盖了目前遇到过的所有实现方式：
 *   1. 标准开屏（跳过键是普通按钮，无障碍读得到）
 *   2. 自绘开屏（迅雷那类，读不到文字，只能靠坐标）
 *   3. 浮层广告（网盘盖在首页上那种）
 *   4. 浮层 + 读不到跳过键（最难的组合）
 *   5. 空白启动页（知乎那种纯图开屏）
 *   6. 点击穿透陷阱（广告关掉后同一位置是首页按钮，检验会不会多点一下）
 *
 * 每项的做法：拉起对应靶子 → 等服务跳 → 看靶子有没有记录「命中」。
 * 靶子自己会记录 [TEST] 日志，这里靠它判断，不改动靶子代码。
 */
class SimRunner(private val ctx: Context) {

    data class Case(val key: String, val name: String, val maker: (Intent) -> Unit)

    data class Result(val name: String, val ok: Boolean, val note: String)

    private val handler = Handler(Looper.getMainLooper())
    private var cancelled = false
    private var index = 0
    private val results = mutableListOf<Result>()
    private var onProgress: ((Int, Int, String) -> Unit)? = null
    private var onDone: ((List<Result>) -> Unit)? = null

    /** 一项给 5 秒：靶子最长 9 秒自己关，但 5 秒足够服务扫完并点击。 */
    private val perCaseMs = 5000L

    private val cases = listOf(
        Case("skip", "标准开屏（按钮能读到）") { it.putExtra("label", "跳过 3s") },
        Case("xunlei", "自绘开屏（读不到文字）") { it.putExtra("xunlei", true) },
        Case("netdisk", "浮层广告（网盘形态）") { it.putExtra("netdisk", true) },
        Case("netdiskblind", "浮层 + 读不到跳过键") { it.putExtra("netdiskblind", true) },
        Case("splashblind", "空白启动页（纯图开屏）") { it.putExtra("splashblind", true) },
        Case("sandwich", "点击穿透陷阱") { it.putExtra("sandwich", true) }
    )

    val size: Int get() = cases.size

    fun start(
        onProgress: (done: Int, total: Int, label: String) -> Unit,
        onDone: (List<Result>) -> Unit
    ) {
        this.onProgress = onProgress
        this.onDone = onDone
        cancelled = false
        index = 0
        results.clear()
        // 模拟期间忽略记忆规则：六个靶子同包名，会把彼此的坐标认成「历史经验」
        SkipAdService.simulateMode = true
        runNext()
    }

    /** 强制退出：立刻停掉后续项。正在显示的那个靶子会自己 9 秒内关闭。 */
    fun stop() {
        cancelled = true
        handler.removeCallbacksAndMessages(null)
        SkipAdService.simulateMode = false
        onDone?.invoke(results.toList())
    }

    private fun runNext() {
        if (cancelled) return
        if (index >= cases.size) {
            SkipAdService.simulateMode = false
            onDone?.invoke(results.toList())
            return
        }
        val c = cases[index]
        onProgress?.invoke(index, cases.size, c.name)

        val cls = runCatching {
            Class.forName("com.littlesauce.skipad.AdTestActivity")
        }.getOrNull()
        if (cls == null) {
            results += Result(c.name, false, "纯净版没有测试页")
            index++
            handler.postDelayed({ runNext() }, 200L)
            return
        }

        // 记下起点：只看这段时间之后新出现的日志
        val markSize = DebugLog.dump().size
        val startedAt = SystemClock.uptimeMillis()

        val i = Intent(ctx, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            c.maker(this)
        }
        runCatching { ctx.startActivity(i) }
            .onFailure {
                results += Result(c.name, false, "打不开靶子：${it.message}")
                index++
                handler.postDelayed({ runNext() }, 200L)
                return
            }

        handler.postDelayed({
            if (cancelled) return@postDelayed
            val fresh = DebugLog.dump().drop(markSize)
            val hit = judge(c.key, fresh, SystemClock.uptimeMillis() - startedAt)
            results += hit
            index++
            // 直接进下一项，不再「跳回主页再跳靶子」。
            //
            // 之前每项结束都会 startActivity(MainActivity) 停 900ms 再拉下一个靶子，
            // 实测这个来回切换会让第 5 项之后卡住（靶子起得来，但后面的调度没再执行）。
            // 悬浮条是无障碍 overlay，本来就浮在所有页面之上，不需要靠回主页来展示进度。
            handler.postDelayed({ runNext() }, 1200L)
        }, perCaseMs)
    }

    /** 靠靶子自己打的 [TEST] 日志判断这一类有没有跳成功。 */
    private fun judge(key: String, lines: List<String>, elapsed: Long): Result {
        val text = lines.joinToString("\n")
        fun has(vararg words: String) = words.any { text.contains(it) }

        val ok = when (key) {
            "skip" -> has("靶子被点击", "靶子被手势点中")
            "xunlei" -> has("自绘开屏：跳过键命中")
            "netdisk" -> has("靶子浮层广告被跳过", "浮层广告已出现") && has("被跳过", "点中")
            "netdiskblind" -> has("浮层广告·盲点命中跳过键")
            "splashblind" -> has("盲点命中跳过区")
            // 穿透靶子反过来：命中"跳过"是对的，命中"我的"就说明多点了
            "sandwich" -> has("陷阱：跳过命中，广告已关闭") && !has("穿透")
            else -> false
        }

        // 不报耗时：这里是等满 5 秒才检查的，量到的时间恒等于等待时长，没有意义
        val note = when {
            ok -> "靶子确认命中，这一类能跳掉"
            key == "sandwich" && has("穿透") -> "跳过了，但紧接着又点中了首页同一位置的按钮"
            !text.contains("TEST") && !text.contains("CLICK") && !text.contains("BLIND") ->
                "服务完全没有动作 —— 大概率是无障碍被系统关掉了"
            else -> "服务有动作但没点中，看下面的日志能定位"
        }
        return Result(
            cases.first { it.key == key }.name, ok, note
        )
    }

    companion object {
        /** 把结果拼成文本，附在反馈包后面。 */
        fun asText(results: List<Result>): String = buildString {
            appendLine()
            appendLine("=== 全面模拟结果 ===")
            val pass = results.count { it.ok }
            appendLine("通过 $pass/${results.size}")
            results.forEach { appendLine("${if (it.ok) "✓" else "✗"} ${it.name}：${it.note}") }
        }
    }
}
