package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * 模拟跳广告：逐项测试（v1.21.14，重写版）。
 *
 * 上一版是「自动串行跑六个靶子」，怎么都跑不稳：靶子都是同一个 Activity，
 * 类名一样，服务那边会判成「同一个窗口」而不重置扫描状态；栈里再堆上几个
 * 没关闭的实例，第五项之后就直接卡住。改过回主页、改过靶子自关、试过 CLEAR_TASK，
 * 都没根治——因为根子是「同一个 Activity 被连续拉起」这件事本身。
 *
 * 所以换成**一次只跑一项**：
 *   · 用户点某一项 → 拉起那个靶子 → 停留 5 秒 → 回到清单看结果
 *   · 下一次点另一项，是全新的一次启动，不存在堆积
 *   · 结果存在内存里，回到清单时逐项打勾
 *
 * 好处是每一步都由用户触发，节奏可控，也永远不会「跑到一半断掉」。
 */
object SimRunner {

    /** 一项测试。 */
    data class Case(val key: String, val name: String, val desc: String, val maker: (Intent) -> Unit)

    /** 一项结果。 */
    data class Result(val ok: Boolean, val note: String)

    /**
     * 单项等待上限（按项区分）。
     *
     * 多数靶子 0.5～1.2 秒就跳完了，死等 5 秒纯属浪费；但「浮层+读不到跳过键」要等
     * 盲点结算（实测第 4 秒才打到），「穿透陷阱」要先命中再等穿透判定，这两项必须给满。
     * 所以快项 3.4 秒、慢项 5.4 秒，靶子自关时间跟着走（+300ms），避免下一项读到旧窗口。
     */
    private const val FAST_CASE_MS = 3400L
    private const val SLOW_CASE_MS = 5400L
    private val SLOW_CASES = setOf("netdiskblind", "sandwich")

    private fun caseMs(key: String) = if (key in SLOW_CASES) SLOW_CASE_MS else FAST_CASE_MS

    /**
     * 早退轮询。
     *
     * 以前每项都是死等 5 秒再判，哪怕第 0.4 秒就跳成功了 —— 七项下来三十多秒，
     * 用户体感就是「每项之间都要干等」。现在每 150ms 看一眼日志，命中就走，
     * 但只对「成功 = 出现某条特定日志」的项生效。
     *
     * 阴性对照（plain）不能早退：它的「成功」就是「一直没动作」，早退等于没测。
     * 穿透陷阱（sandwich）也不能早退：先命中、后面才可能露出穿透，早退会漏判。
     */
    private const val EARLY_POLL_MS = 150L
    private const val EARLY_MIN_MS = 900L
    private val EARLY_SAFE = emptySet<String>()

    /** 本轮跑过的结果，key -> Result。跨 Activity 返回后仍保留。 */
    private val results = linkedMapOf<String, Result>()

    val cases: List<Case> = listOf(
        Case("skip", "标准开屏（按钮能读到）", "最常见：跳过键是个普通按钮，无障碍读得到文字") {
            it.putExtra("label", "跳过 3s")
        },
        Case("xunlei", "自绘开屏（读不到文字）", "迅雷那种：跳过键画在自绘层，只能按坐标兜底") {
            it.putExtra("xunlei", true)
        },
        Case("netdisk", "浮层广告（网盘形态）", "盖在首页之上，跳过键其实是个真实控件") {
            it.putExtra("netdisk", true)
        },
        Case("netdiskblind", "浮层 + 读不到跳过键", "最难的一种：浮层里读不到跳过键，全靠盲点") {
            it.putExtra("netdiskblind", true)
        },
        Case("splashblind", "空白启动页（纯图开屏）", "整页只有一张图，没有任何可读控件") {
            it.putExtra("splashblind", true)
        },
        Case("sandwich", "点击穿透陷阱", "广告关掉后同一位置是首页按钮，检验会不会多点一下") {
            it.putExtra("sandwich", true)
        },
        Case("plain", "阴性对照（不该点）", "普通页面，一个跳过键都没有 —— 这一项要求「什么都不做」") {
            it.putExtra("plain", true)
        }
    )

    fun reset() = results.clear()

    fun resultOf(key: String): Result? = results[key]

    fun doneCount(): Int = results.size

    fun failCount(): Int = results.count { !it.value.ok }

    /**
     * 跑一项。
     *
     * @param onFinish 5 秒后回调结果（已在主线程）。靶子自己会关，这里只用来看结果。
     */
    fun runOne(ctx: Context, key: String, onFinish: (Result) -> Unit) {
        val c = cases.firstOrNull { it.key == key }
        if (c == null) {
            onFinish(Result(false, "未知的测试项"))
            return
        }

        val cls = runCatching {
            Class.forName("com.littlesauce.skipad.AdTestActivity")
        }.getOrNull()
        if (cls == null) {
            onFinish(Result(false, "纯净版不含模拟页，请用调试版"))
            return
        }

        // 记下起点，只看这段时间之后新出现的日志
        val markSeq = DebugLog.mark()
        val startedAt = SystemClock.uptimeMillis()

        // 模拟期间忽略记忆规则：几个靶子同包名，第一个跳成功记下的坐标
        // 会被后面的靶子当成「这个应用的历史经验」，让本来能跳的项假失败。
        SkipAdService.simulateMode = true

        val budget = caseMs(c.key)
        val i = Intent(ctx, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 让靶子在判定窗口结束后自己关掉，别留着占栈
            putExtra("selfclose", budget + 300L)
            c.maker(this)
        }
        runCatching { ctx.startActivity(i) }.onFailure {
            SkipAdService.simulateMode = false
            onFinish(Result(false, "打不开模拟页：${it.message}"))
            return
        }

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var finished = false

        fun finishNow() {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            SkipAdService.simulateMode = false
            val fresh = DebugLog.since(markSeq)
            val r = judge(c, fresh, SystemClock.uptimeMillis() - startedAt)
            results[key] = r
            onFinish(r)
        }

        val poll = object : Runnable {
            override fun run() {
                if (finished) return
                val elapsed = SystemClock.uptimeMillis() - startedAt
                if (elapsed >= budget) {
                    finishNow()
                    return
                }
                if (c.key in EARLY_SAFE && elapsed >= EARLY_MIN_MS &&
                    judge(c, DebugLog.since(markSeq), elapsed).ok
                ) {
                    finishNow()
                    return
                }
                handler.postDelayed(this, EARLY_POLL_MS)
            }
        }
        handler.postDelayed(poll, EARLY_POLL_MS)
    }

    /** 靠靶子自己打的 [TEST] 日志判断这一类有没有跳成功。 */
    private fun judge(c: Case, lines: List<String>, elapsed: Long): Result {
        val text = lines.joinToString("\n")
        fun has(vararg words: String) = words.any { text.contains(it) }

        val ok = when (c.key) {
            "skip" -> has("靶子被点击", "靶子被手势点中")
            "xunlei" -> has("自绘开屏：跳过键命中")
            "netdisk" -> has("靶子浮层广告被跳过")
            "netdiskblind" -> has("浮层广告·盲点命中跳过键")
            "splashblind" -> has("盲点命中跳过区")
            // 穿透靶子反过来：命中「跳过」是对的，出现「穿透」说明多点了
            "sandwich" -> has("陷阱：跳过命中，广告已关闭") && !has("穿透")
            // 阴性对照反过来：什么都没点才算对
            "plain" -> !has("靶子被点击") && !has("靶子被手势点中") && !has("盲点命中")
            else -> false
        }

        val note = when {
            ok -> if (c.key == "plain") "全程零动作，符合预期" else "确认命中，这一类能跳掉"
            c.key == "plain" && (has("靶子被点击") || has("靶子被手势点中") || has("盲点命中")) ->
                "误点：普通页面上也动手了，这一项必须修"
            c.key == "sandwich" && has("穿透") ->
                "跳过了，但紧接着又点中首页同一位置的按钮 —— 这就是「跳过之后又打开页面」"
            !text.contains("TEST") && !text.contains("CLICK") && !text.contains("BLIND") ->
                "服务完全没有动作 —— 大概率无障碍被系统关掉了，先跑一次「全面自检」"
            has("FLAG") || has("FAIL") ->
                "服务有动作但没点中，看下面日志能定位"
            else -> "没看到跳过的迹象（靶子 5 秒内没被点掉）"
        }
        return Result(ok, note)
    }

    /** 把清单结果拼成文本，附在反馈包后面。 */
    fun asText(): String = buildString {
        appendLine()
        appendLine("=== 模拟跳广告结果 ===")
        appendLine("已测 ${results.size}/${cases.size}，通过 ${results.count { it.value.ok }} 项")
        cases.forEach { c ->
            val r = results[c.key]
            if (r == null) {
                appendLine("· ${c.name}：未测")
            } else {
                appendLine("${if (r.ok) "✓" else "✗"} ${c.name}：${r.note}")
            }
        }
    }
}
