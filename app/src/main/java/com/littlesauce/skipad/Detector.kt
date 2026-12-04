package com.littlesauce.skipad

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * 开屏广告「跳过」控件识别引擎（v2：证据分层 + 页面判定）。
 *
 * 设计原则（这是 v1 最大的问题所在）：
 *
 *   **文字/语义证据是必要条件，位置永远只是辅助。**
 *
 * v1 用加权求和，位置分（角落 +26~30）足以把「裸数字」「×」这类弱证据
 * 单独推过阈值，结果就是：应用主界面角落里任何一个数字/图标都可能被点。
 *
 * v2 改成三级证据 + 页面判定：
 *
 *   STRONG  文本精确命中「跳过 / 跳过 5s / Skip」—— 不看位置，命中即认
 *   HINT    描述或 viewId 命中，或文本部分含「跳过」—— 需要达到分数线
 *   WEAK    裸数字倒计时 / × / 关闭 —— 必须同时满足：
 *             ① 位于四角  ② 有额外佐证（id/desc 暗示 skip）  ③ 页面被判定为广告页
 *
 * 页面判定同样是有据可依的：页面上出现「广告」字样、出现「跳过」字样、
 * 或者「一张接近全屏的大图 + 极少量可交互元素」。
 */
object Detector {

    /** 证据等级，高等级直接压过低等级。 */
    enum class Tier { STRONG, HINT, WEAK }

    data class Candidate(
        val node: AccessibilityNodeInfo,
        val tier: Tier,
        val score: Int,
        val rect: Rect,
        val label: String,
        val idName: String,
        val reason: String,
        /** 仅凭 viewId 猜出来的候选，必须额外要求整页是广告页才可信。 */
        val needsAdPage: Boolean = false
    )

    class ScanResult(
        val best: Candidate?,
        val top: List<Candidate>,
        val visited: Int,
        val elapsedMs: Long,
        val timedOut: Boolean,
        val adPage: Boolean,
        val adSignals: String
    ) {
        fun summary(): String {
            val sb = StringBuilder()
            sb.append("遍历 ").append(visited).append(" 节点 / ").append(elapsedMs).append("ms")
            if (timedOut) sb.append("（预算耗尽）")
            sb.append(if (adPage) " / 判定为广告页" else " / 非广告页")
            if (adSignals.isNotEmpty()) sb.append("（").append(adSignals).append("）")
            return sb.toString()
        }
    }

    // ------------------------------------------------------------------ 阈值

    private const val MAX_NODES = 12000
    private const val MAX_DEPTH = 60
    private const val BUDGET_MS = 130L

    /** HINT 级的最低分。 */
    private const val HINT_PASS = 55

    /** WEAK 级的最低分（比 HINT 更高，因为它天然更不可靠）。 */
    private const val WEAK_PASS = 70

    // ------------------------------------------------------------------ 文本规则

    /** 精确的跳过文案：命中即认，与位置无关。 */
    private val STRONG_CN = listOf(
        Regex("^跳过$"),
        Regex("^跳过广告$"),
        Regex("^关闭广告$"),
        Regex("^点击跳过$"),
        Regex("^跳过\\s*\\d+\\s*[sS秒]?$"),
        Regex("^跳过\\s*广告\\s*\\d*\\s*[sS秒]?$"),
        Regex("^跳过\\s*[|｜].*$"),
        Regex("^\\d+\\s*[sS秒]?\\s*[|｜]\\s*跳过.*$")
    )

    private val STRONG_EN = listOf(
        Regex("^skip$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE)
    )

    /** 弱证据：裸倒计时、纯关闭符号。 */
    private val RE_COUNTDOWN = Regex("^\\d{1,2}\\s*[sS秒]?$")
    private val RE_COUNTDOWN_UNIT = Regex("^\\d{1,2}\\s*[sS秒]$")

    // ------------------------------------------------------------------ 常量表

    private val NEGATIVE_WORDS = arrayOf(
        "设置", "登录", "注册", "权限", "隐私", "同意", "用户协议", "下载", "安装",
        "打开", "了解", "详情", "立即", "领取", "我知道了", "允许", "取消", "以后再说",
        "立即开通", "购买", "支付", "分享", "收藏", "客服",
        "login", "sign in", "sign up", "privacy", "download", "install", "allow", "deny"
    )

    private val ID_HINTS = arrayOf(
        "skip", "splash_close", "ad_skip", "skip_ad", "close_ad", "ad_close", "tt_splash"
    )

    /** 弱证据的佐证 id。 */
    private val WEAK_ID_HINTS = arrayOf(
        "skip", "countdown", "count_down", "timer", "splash", "close_ad", "ad_close"
    )

    // ------------------------------------------------------------------ 对外入口

    fun find(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        minScore: Int = HINT_PASS,
        targetPkg: String? = null,
        looseGeometry: Boolean = false
    ): Candidate? = scan(root, screenW, screenH, minScore, BUDGET_MS, targetPkg, looseGeometry).best

    fun scan(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        minScore: Int = HINT_PASS,
        budgetMs: Long = BUDGET_MS,
        targetPkg: String? = null,
        looseGeometry: Boolean = false
    ): ScanResult {
        if (screenW <= 0 || screenH <= 0) {
            return ScanResult(null, emptyList(), 0, 0L, false, false, "")
        }
        val ctx = Ctx(screenW, screenH, budgetMs, looseGeometry)
        ctx.targetPkg = targetPkg
        ctx.rootPkg = try {
            root.packageName?.toString()
        } catch (t: Throwable) {
            null
        }
        walk(root, 0, ctx)

        val adPage = ctx.likelyAdPage()
        val best = decide(ctx, adPage, minScore)

        val all = ArrayList<Candidate>(8)
        all.addAll(ctx.strong)
        all.addAll(ctx.hints)
        all.addAll(ctx.weak)
        all.sortByDescending { it.score }

        return ScanResult(
            best = best,
            top = all.take(5),
            visited = ctx.visited,
            elapsedMs = SystemClock.uptimeMillis() - ctx.startAt,
            timedOut = ctx.timedOut,
            adPage = adPage,
            adSignals = ctx.adSignals()
        )
    }

    // ------------------------------------------------------------------ 上下文

    private class Ctx(
        val w: Int,
        val h: Int,
        val budgetMs: Long,
        val looseGeometry: Boolean
    ) {
        val strong = ArrayList<Candidate>(4)
        val hints = ArrayList<Candidate>(4)
        val weak = ArrayList<Candidate>(4)

        var visited = 0
        val startAt = SystemClock.uptimeMillis()
        var timedOut = false

        // 页面级特征
        var hasAdLabel = false
        var hasSkipWord = false
        var interactiveCount = 0
        var maxImageArea = 0L
        var textNodeCount = 0

        var rootPkg: String? = null
        var targetPkg: String? = null

        fun fromTargetWindow(): Boolean =
            targetPkg == null || rootPkg == null || rootPkg == targetPkg

        fun withinBudget(): Boolean {
            if (SystemClock.uptimeMillis() - startAt > budgetMs) {
                timedOut = true
                return false
            }
            return true
        }

        /** 整页判定：这到底是不是一个广告页？ */
        fun likelyAdPage(): Boolean {
            if (hasAdLabel) return true
            if (hasSkipWord) return true
            val screenArea = w.toLong() * h
            if (maxImageArea > screenArea * 0.45 && interactiveCount <= 8) return true
            if (interactiveCount <= 3 && textNodeCount <= 8 && maxImageArea > screenArea * 0.25) return true
            return false
        }

        fun adSignals(): String {
            val s = ArrayList<String>(4)
            if (hasAdLabel) s.add("有广告字样")
            if (hasSkipWord) s.add("有跳过字样")
            if (maxImageArea > w.toLong() * h * 0.45) s.add("全屏大图")
            s.add("可交互${interactiveCount}")
            return s.joinToString("+")
        }
    }

    // ------------------------------------------------------------------ 遍历

    private fun walk(node: AccessibilityNodeInfo?, depth: Int, ctx: Ctx) {
        if (node == null) return
        if (depth > MAX_DEPTH) return
        if (ctx.visited >= MAX_NODES) return
        if (!ctx.withinBudget()) return

        ctx.visited++
        inspect(node, ctx)

        val count = try {
            node.childCount
        } catch (t: Throwable) {
            0
        }
        for (i in 0 until count) {
            val child = try {
                node.getChild(i)
            } catch (t: Throwable) {
                null
            }
            if (child != null) {
                walk(child, depth + 1, ctx)
                if (ctx.timedOut || ctx.visited >= MAX_NODES) return
            }
        }
    }

    private fun inspect(node: AccessibilityNodeInfo, ctx: Ctx) {
        try {
            inspectUnsafe(node, ctx)
        } catch (t: Throwable) {
            // 节点失效，跳过
        }
    }

    private fun inspectUnsafe(node: AccessibilityNodeInfo, ctx: Ctx) {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val fullId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        // 只保留资源名部分：com.foo.bar:id/splash_skip -> splash_skip
        // 否则包名里带 skip（比如本应用 com.littlesauce.skipad）会把每个控件都判成跳过按钮
        val id = if (fullId.contains(":id/")) fullId.substringAfter(":id/") else fullId
        val cls = node.className?.toString().orEmpty()

        if (text.isEmpty() && desc.isEmpty() && id.isEmpty()) {
            // 仍然统计图片面积，用于页面判定
            if (cls.contains("ImageView") || cls.contains("VideoView") || cls.contains("SurfaceView")) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val a = r.width().toLong() * r.height().toLong()
                if (a > ctx.maxImageArea) ctx.maxImageArea = a
            }
            return
        }

        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return

        val area = r.width().toLong() * r.height().toLong()
        val screenArea = ctx.w.toLong() * ctx.h.toLong()
        if (area > screenArea * 0.40) return          // 整屏容器

        // ---------- 页面特征 ----------
        if (node.isClickable) ctx.interactiveCount++
        if (text.isNotEmpty()) ctx.textNodeCount++
        if (cls.contains("ImageView") || cls.contains("VideoView") || cls.contains("SurfaceView")) {
            if (area > ctx.maxImageArea) ctx.maxImageArea = area
        }
        val lowerText = text.lowercase(Locale.ROOT)
        val lowerDesc = desc.lowercase(Locale.ROOT)
        if (text.contains("广告") || desc.contains("广告") ||
            lowerText == "ad" || lowerDesc == "ad" ||
            lowerText.contains("advertisement") || lowerDesc.contains("advertisement") ||
            text.contains("推广") || text.contains("赞助")
        ) {
            ctx.hasAdLabel = true
        }
        if (text.contains("跳过") || desc.contains("跳过")) ctx.hasSkipWord = true

        // ---------- 位置：仅用于排序与弱证据门槛 ----------
        // looseGeometry（自动降级到第三档时启用）：平板上元素通常更靠内，
        // 把「角落」范围整体放大，避免因屏幕比例不同而永远落在判定区外。
        val cx = r.centerX().toFloat()
        val cy = r.centerY().toFloat()
        val w = ctx.w.toFloat()
        val h = ctx.h.toFloat()
        val rightLine = if (ctx.looseGeometry) 0.48f else 0.58f
        val leftLine = if (ctx.looseGeometry) 0.36f else 0.42f
        val topLine = if (ctx.looseGeometry) 0.42f else 0.30f
        val bottomLine = if (ctx.looseGeometry) 0.66f else 0.70f
        val nearRight = cx > w * rightLine
        val nearLeft = cx < w * leftLine
        val nearTop = cy < h * topLine
        val nearBottom = cy > h * bottomLine
        val inCorner = (nearRight || nearLeft) && (nearTop || nearBottom)
        val smallControl = r.width() < w * 0.34f && r.height() < h * 0.12f

        val label = when {
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            else -> id
        }
        val lower = label.lowercase(Locale.ROOT)
        if (NEGATIVE_WORDS.any { lower.contains(it) }) return

        // ---------- 分级 ----------

        // Tier STRONG：文本精确命中，不看位置
        if (text.isNotEmpty() && isStrongText(text)) {
            var s = 100
            if (node.isClickable) s += 8
            if (inCorner) s += 4
            ctx.strong.add(Candidate(node, Tier.STRONG, s, Rect(r), label, id, "文本精确命中"))
            return
        }

        // Tier HINT：描述 / id / 部分文本
        var hintScore = 0
        var hintReason = ""
        var semanticEvidence = false   // 文本或描述给了直接证据
        var idEvidence = false

        if (desc.isNotEmpty()) {
            if (isStrongText(desc)) {
                hintScore += 50; hintReason = "描述精确命中"; semanticEvidence = true
            } else if (lowerDesc.contains("跳过") || lowerDesc.contains("skip")) {
                hintScore += 34; hintReason = "描述含跳过"; semanticEvidence = true
            }
            if (lowerDesc.contains("倒计时") || lowerDesc.contains("还剩") ||
                lowerDesc.contains("秒") || lowerDesc.contains("second")
            ) {
                hintScore += 10
                semanticEvidence = true
                if (hintReason.isEmpty()) hintReason = "描述含倒计时"
            }
        }
        if (id.isNotEmpty() && ID_HINTS.any { id.contains(it) }) {
            hintScore += 36
            idEvidence = true
            if (hintReason.isEmpty()) hintReason = "id 含 ${ID_HINTS.first { id.contains(it) }}"
        }
        if (text.isNotEmpty() && text.contains("跳过") && text.length <= 10) {
            hintScore += 30
            semanticEvidence = true
            if (hintReason.isEmpty()) hintReason = "文本含跳过"
        }

        if (hintScore > 0) {
            var s = hintScore
            if (node.isClickable) s += 8
            if (inCorner) s += 8
            if (smallControl) s += 4
            if (s >= HINT_PASS) {
                // 光看 viewId 猜出来的，必须整页是广告页才可信；
                // 有文本/描述证据的才允许脱离页面判定。
                val needsAdPage = !semanticEvidence && idEvidence
                ctx.hints.add(
                    Candidate(node, Tier.HINT, s, Rect(r), label, id, hintReason, needsAdPage)
                )
            }
            return
        }

        // Tier WEAK：裸数字 / × / 关闭 —— 三重条件缺一不可
        val isCountdown = text.isNotEmpty() && RE_COUNTDOWN.matches(text)
        val isCloseSymbol = text == "×" || text == "✕" || text == "X" || text == "x" ||
                lower == "close"
        if (!isCountdown && !isCloseSymbol) return

        if (!inCorner) return                                  // 条件①：必须在四角
        if (!ctx.fromTargetWindow()) return                    // 不能来自系统窗口
        if (node.childCount > 0) return                        // 容器不算
        if (isCountdown && !smallControl) return

        // 条件②：必须有额外佐证
        val idHit = id.isNotEmpty() && WEAK_ID_HINTS.any { id.contains(it) }
        val descHit = lowerDesc.contains("跳过") || lowerDesc.contains("skip") ||
                lowerDesc.contains("秒") || lowerDesc.contains("广告") ||
                lowerDesc.contains("countdown") || lowerDesc.contains("timer")
        val hasUnit = RE_COUNTDOWN_UNIT.matches(text)
        if (!idHit && !descHit && !hasUnit) return

        var ws = 40
        if (idHit) ws += 22
        if (descHit) ws += 18
        if (hasUnit) ws += 10
        if (node.isClickable) ws += 8
        if (smallControl) ws += 6

        // 条件③：页面必须是广告页 —— 由 decide() 统一把关
        ctx.weak.add(
            Candidate(
                node, Tier.WEAK, ws, Rect(r), label, id,
                when {
                    idHit -> "id 佐证"
                    descHit -> "描述佐证"
                    else -> "带单位倒计时"
                }
            )
        )
    }

    // ------------------------------------------------------------------ 决策

    private fun decide(ctx: Ctx, adPage: Boolean, minScore: Int): Candidate? {
        // 1) 文本精确命中：最高优先级，连阈值都不需要
        ctx.strong.sortByDescending { it.score }
        if (ctx.strong.isNotEmpty()) return ctx.strong[0]

        // 2) 描述 / id 级证据
        ctx.hints.sortByDescending { it.score }
        val hintPass = minOf(minScore, HINT_PASS)
        ctx.hints.firstOrNull { it.score >= hintPass && (!it.needsAdPage || adPage) }
            ?.let { return it }

        // 3) 弱证据：页面必须被判定为广告页，否则一律不点
        if (!adPage) return null
        ctx.weak.sortByDescending { it.score }
        return ctx.weak.firstOrNull { it.score >= WEAK_PASS }
    }

    // ------------------------------------------------------------------ 文本判定

    private fun isStrongText(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty() || t.length > 18) return false
        if (STRONG_CN.any { it.matches(t) }) return true
        if (STRONG_EN.any { it.matches(t) }) return true
        return false
    }
}
