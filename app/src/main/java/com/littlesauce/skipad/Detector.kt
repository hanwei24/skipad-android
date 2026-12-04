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
 *
 * v1.10.0 补了两件事：
 *
 *  1) **按应用记忆**：同一个应用成功跳过一次之后，Learned 会记住那个控件的
 *     viewId / 文案。下次再进来，命中指纹的节点直接按 STRONG 处理，不用等
 *     三档放宽，也不用等页面判定。
 *
 *  2) **越界节点丢弃**：MIUI / HyperOS 的窗口入场动画期间（缩放 + 位移），
 *     无障碍报出来的 bounds 会整块落到屏幕外（实测 x 能报到 2700，屏幕才 1440）。
 *     这种坐标一旦拿去点击就是点空气，所以判定前先按屏幕边界过滤掉。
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
        val needsAdPage: Boolean = false,
        /** 来自「按应用记忆」的命中。 */
        val learned: Boolean = false
    )

    class ScanResult(
        val best: Candidate?,
        val top: List<Candidate>,
        val visited: Int,
        val elapsedMs: Long,
        val timedOut: Boolean,
        val adPage: Boolean,
        val adSignals: String,
        /** 本轮因为坐标落在屏幕外被丢弃的节点数（窗口动画期间常见）。 */
        val offscreen: Int = 0,
        /**
         * 页面里有「开屏广告容器」特征（id 含 splash / ad_container 且盖住大半屏）。
         * 这类广告的跳过按钮常常是自绘或 WebView 层，无障碍树里一个节点都没有，
         * 只能靠机型锚点盲点。
         */
        val adContainer: Boolean = false,
        /** 本轮扫到的可交互节点数，用来判断「这是应用主界面」还是「空壳广告页」。 */
        val interactive: Int = 0,
        /** 本轮扫到的文字节点数。 */
        val textNodes: Int = 0,
        /** 页面里出现了「广告 / 推广 / 赞助」之类字样。 */
        val adLabel: Boolean = false,
        /** 页面里出现了「跳过 / Skip」字样。 */
        val skipWord: Boolean = false,
        /**
         * 空白页：整棵树 0 个可点、文字 ≤2，且根节点铺满屏幕。
         * 知乎的开屏就是这样——纯图片/ Surface 绘制，一个跳过节点都没有。
         */
        val blankPage: Boolean = false
    ) {
        fun summary(): String {
            val sb = StringBuilder()
            sb.append("遍历 ").append(visited).append(" 节点 / ").append(elapsedMs).append("ms")
            if (timedOut) sb.append("（预算耗尽）")
            sb.append(if (adPage) " / 判定为广告页" else " / 非广告页")
            if (adSignals.isNotEmpty()) sb.append("（").append(adSignals).append("）")
            if (offscreen > 0) sb.append(" / 越界节点 ").append(offscreen).append(" 个已忽略")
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
        Regex("^\\d+\\s*[sS秒]?\\s*[|｜]\\s*跳过.*$"),
        // v1.10.0：各家 SDK 的花式写法
        Regex("^\\d+\\s*[sS秒]\\s*后?\\s*跳过.*$"),          // 3秒后跳过 / 3s后跳过
        Regex("^\\d+\\s*[sS秒]?\\s*跳过.*$"),                 // 3 跳过 / 3s跳过
        Regex("^跳过\\s*[·.、]?\\s*\\d+\\s*[sS秒]?.*$"),      // 跳过·3
        Regex("^点击\\s*跳过.*$"),
        Regex("^跳過$"),
        Regex("^跳過廣告$"),
        Regex("^跳過\\s*\\d+\\s*[sS秒]?$"),
        Regex("^\\d+\\s*[sS秒]\\s*後?\\s*跳過.*$")
    )

    private val STRONG_EN = listOf(
        Regex("^skip$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*advert(isement)?$", RegexOption.IGNORE_CASE),
        Regex("^\\d+\\s*s\\s*skip$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*in\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE)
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

    /** 弱证据的佐证 id。 */
    private val WEAK_ID_HINTS = arrayOf(
        "skip", "countdown", "count_down", "timer", "splash", "close_ad", "ad_close",
        "iv_close", "btn_close", "img_close", "close_btn", "ad_close_view"
    )

    /**
     * 「自证」id：这些命名本身就说明它是开屏广告的跳过/关闭控件，命中即算语义证据。
     *
     * 词表来自对真机 APK 资源表的挖掘（aapt2 dump resources），带 SDK 前缀的才放进来：
     *   Kuaishou  ksad_skip_view_skip / ksad_skip_icon
     *   Baidu     tobil_splash_skip_ll / sdm_myoffer_splash_skip
     *   Tencent   ms_skipView / nad_skip_view
     *   其他      ptgSkipLayout / welcome_advertise_close / skip_time / view_skip_button
     */
    private val CERTAIN_ID_HINTS = arrayOf(
        "ksad_skip", "tobil_splash_skip", "sdm_myoffer_splash_skip", "nad_skip", "ms_skip",
        "ptgskip", "splash_skip", "ad_skip", "skip_ad", "ad_skip_view", "tt_splash_skip",
        "view_skip_button", "welcome_advertise_close", "skip_time", "btskip", "msplashbtjump"
    )

    /**
     * 通用跳过 id：`tv_skip` / `btn_skip` / `jump` 这种每家都可能起名的，
     * 只算「佐证」，仍然要有整页广告判定撑腰——不然银行类应用的引导页
     * 右上角一个 tv_skip 也会被当成广告跳过键（真机踩到过）。
     */
    private val GENERIC_ID_HINTS = arrayOf(
        "skip", "jump"
    )

    // ------------------------------------------------------------------ 对外入口

    fun find(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        minScore: Int = HINT_PASS,
        targetPkg: String? = null,
        looseGeometry: Boolean = false,
        learnedId: String? = null,
        learnedLabel: String? = null,
        topInset: Int = 0,
        bottomInset: Int = 0
    ): Candidate? = scan(
        root, screenW, screenH, minScore, BUDGET_MS, targetPkg, looseGeometry,
        learnedId, learnedLabel, topInset, bottomInset
    ).best

    fun scan(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        minScore: Int = HINT_PASS,
        budgetMs: Long = BUDGET_MS,
        targetPkg: String? = null,
        looseGeometry: Boolean = false,
        learnedId: String? = null,
        learnedLabel: String? = null,
        topInset: Int = 0,
        bottomInset: Int = 0
    ): ScanResult {
        if (screenW <= 0 || screenH <= 0) {
            return ScanResult(null, emptyList(), 0, 0L, false, false, "")
        }
        val ctx = Ctx(screenW, screenH, budgetMs, looseGeometry)
        ctx.targetPkg = targetPkg
        ctx.topInset = topInset.coerceIn(0, screenH - 1)
        ctx.bottomInset = bottomInset.coerceIn(0, screenH - 1 - ctx.topInset)
        ctx.learnedId = learnedId?.lowercase(Locale.ROOT)
        ctx.learnedLabel = learnedLabel
        ctx.rootPkg = try {
            root.packageName?.toString()
        } catch (t: Throwable) {
            null
        }
        walk(root, 0, ctx)

        // 广告容器只有在「整页几乎什么都没有」时才算数——注意是 0 个可交互节点。
        // 高德首页常驻 fl_splash_container、百度网盘首页常驻可点的 fl_ad_container，
        // 但它们上面都有可点组件；只有真正开屏广告那种空壳页才是 0 可点。
        if (ctx.adContainerRaw && ctx.interactiveCount == 0 && ctx.textNodeCount <= 3) {
            ctx.adContainer = true
        }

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
            adSignals = ctx.adSignals(),
            offscreen = ctx.offscreen,
            adContainer = ctx.adContainer,
            interactive = ctx.interactiveCount,
            textNodes = ctx.textNodeCount,
            adLabel = ctx.hasAdLabel,
            skipWord = ctx.hasSkipWord,
            blankPage = ctx.blankPage(root)
        )
    }

    // ------------------------------------------------------------------ 上下文

    private class Ctx(
        val w: Int,
        val h: Int,
        val budgetMs: Long,
        val looseGeometry: Boolean
    ) {
        /** 状态栏（含挖孔）与导航栏高度：角落判定只在应用内容区里算。 */
        var topInset = 0
        var bottomInset = 0

        val strong = ArrayList<Candidate>(4)
        val hints = ArrayList<Candidate>(4)
        val weak = ArrayList<Candidate>(4)

        var visited = 0
        val startAt = SystemClock.uptimeMillis()
        var timedOut = false

        // 页面级特征
        var hasAdLabel = false
        var hasSkipWord = false
        var hasCountdownText = false
        var interactiveCount = 0
        var maxImageArea = 0L
        var textNodeCount = 0

        var rootPkg: String? = null
        var targetPkg: String? = null

        // 按应用记忆：本应用上次成功跳过的控件的 viewId / 文案
        var learnedId: String? = null
        var learnedLabel: String? = null
        var offscreen = 0
        /** 见到过「像开屏广告容器」的 id，最终是否算数由整页稀疏度决定。 */
        var adContainerRaw = false
        var adContainer = false

        fun fromTargetWindow(): Boolean =
            targetPkg == null || rootPkg == null || rootPkg == targetPkg

        /**
         * 空白页判定：可交互 ≤1、文字 ≤2，且根节点几乎铺满屏幕。
         *
         * 知乎的启动页就是 `launch_layout`（可点，整页）+ 一个空 show_layout，
         * 广告画在里面但没有节点，所以这里允许 1 个可点（就是广告本身那块）。
         */
        fun blankPage(root: AccessibilityNodeInfo): Boolean {
            if (interactiveCount > 1) return false
            if (textNodeCount > 2) return false
            val r = Rect()
            runCatching { root.getBoundsInScreen(r) }.getOrNull()
            if (r.width() <= 0 || r.height() <= 0) return false
            val fillW = r.width().toFloat() / w
            val fillH = r.height().toFloat() / h
            return fillW > 0.9f && fillH > 0.75f
        }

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
            // v1.10.0：纯图片广告经常读不到大图（自绘 / 贴图），但角落会留一个倒计时数字。
            // 「页面极简 + 角落有倒计时 + 仍有大图元素」才当广告页；少了大图这一条，
            // 普通应用的角落数字就会被误判成广告倒计时（自测页 bare 用例就是这样）。
            if (hasCountdownText && maxImageArea > screenArea * 0.25 &&
                textNodeCount <= 10 && interactiveCount <= 10
            ) {
                return true
            }
            return false
        }

        fun adSignals(): String {
            val s = ArrayList<String>(4)
            if (hasAdLabel) s.add("有广告字样")
            if (hasSkipWord) s.add("有跳过字样")
            if (hasCountdownText) s.add("有倒计时")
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

        // 可交互计数放在最前面：没有文字/id 的按钮也要算，否则"页面很空"会被高估。
        if (node.isClickable) ctx.interactiveCount++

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

        // 窗口入场动画期间，节点坐标可能整块跑到屏幕外（实测 x 报到 2700，屏幕才 1440）。
        // 这种坐标拿去点就是点空气，直接丢弃、等下一拍重扫。
        if (isOffscreen(r, ctx.w, ctx.h)) {
            ctx.offscreen++
            return
        }

        val area = r.width().toLong() * r.height().toLong()
        val screenArea = ctx.w.toLong() * ctx.h.toLong()

        // 开屏广告容器特征：这类容器里的跳过键常常压根不在无障碍树里（迅雷的
        // hermes2_ad_container / splash_ad_container 就是这样），只能落点到机型锚点。
        if (id.contains("splash") || id.contains("ad_container") ||
            id.contains("adcontainer") || id.contains("ad_splash")
        ) {
            if (area > screenArea * 0.30) ctx.adContainerRaw = true
        }

        if (area > screenArea * 0.40) return          // 整屏容器

        // ---------- 页面特征 ----------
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
        if (text.isNotEmpty() && RE_COUNTDOWN.matches(text)) ctx.hasCountdownText = true

        // ---------- 位置：仅用于排序与弱证据门槛 ----------
        // looseGeometry（自动降级到第三档时启用）：平板上元素通常更靠内，
        // 把「角落」范围整体放大，避免因屏幕比例不同而永远落在判定区外。
        // v1.11.0：上下边界改成「应用内容区」，把状态栏/挖孔和导航栏剔出去，
        // 否则 168px 的挖孔会让顶部判断多吃掉一整块区域。
        val cx = r.centerX().toFloat()
        val cy = r.centerY().toFloat()
        val w = ctx.w.toFloat()
        val h = ctx.h.toFloat()
        val contentTop = ctx.topInset.toFloat()
        val contentBottom = (ctx.h - ctx.bottomInset).toFloat()
        val usableH = (contentBottom - contentTop).coerceAtLeast(1f)
        val rightLine = if (ctx.looseGeometry) 0.48f else 0.58f
        val leftLine = if (ctx.looseGeometry) 0.36f else 0.42f
        val topLine = if (ctx.looseGeometry) 0.42f else 0.30f
        val bottomLine = if (ctx.looseGeometry) 0.66f else 0.70f
        val nearRight = cx > w * rightLine
        val nearLeft = cx < w * leftLine
        val nearTop = cy < contentTop + usableH * topLine
        val nearBottom = cy > contentTop + usableH * bottomLine
        val inCorner = (nearRight || nearLeft) && (nearTop || nearBottom)
        val smallControl = r.width() < w * 0.34f && r.height() < usableH * 0.12f

        val label = when {
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            else -> id
        }
        val lower = label.lowercase(Locale.ROOT)
        if (NEGATIVE_WORDS.any { lower.contains(it) }) return

        // ---------- 按应用记忆：直接给 STRONG ----------
        // 同一个应用上次成功跳过的那个控件，这次还是它——不需要等广告页判定。
        // 但仍然要求「小控件 + 在四角 + 不是容器」：应用主界面上复用同一个 id 时，
        // 位置和体量通常对不上，这道门槛能挡掉大部分误点。
        if (matchesLearned(text, id, ctx) && smallControl && inCorner && node.childCount <= 1) {
            var s = 95
            if (node.isClickable) s += 5
            if (inCorner) s += 3
            ctx.strong.add(
                Candidate(node, Tier.STRONG, s, Rect(r), label, id, "按应用记忆命中", learned = true)
            )
            return
        }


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
        if (id.isNotEmpty() && CERTAIN_ID_HINTS.any { id.contains(it) }) {
            hintScore += 46
            semanticEvidence = true
            idEvidence = true
            hintReason = "id 自证 ${CERTAIN_ID_HINTS.first { id.contains(it) }}"
        } else if (id.isNotEmpty() && GENERIC_ID_HINTS.any { id.contains(it) }) {
            hintScore += 36
            idEvidence = true
            if (hintReason.isEmpty()) hintReason = "id 含 ${GENERIC_ID_HINTS.first { id.contains(it) }}"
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
                lower == "close" || text == "关闭"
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

    /** 节点几乎整块落在屏幕外：只可能是动画中间态或坐标系错位，不能点。 */
    private fun isOffscreen(r: Rect, w: Int, h: Int): Boolean {
        val mx = w * 0.02f
        val my = h * 0.02f
        return r.right > w + mx || r.bottom > h + my || r.left < -mx || r.top < -my
    }

    /**
     * 是否命中该应用的历史规则。
     *
     * 规则里带了 viewId 就只认 viewId —— 退回文案比对会把主界面上的同文案控件
     * 也当成跳过键（实测：自测页记住的「5」把普通页面右上角的「5」点了）。
     * 只有「当初就是靠文案学到的」规则才比文案，而且文案本身必须像跳过键。
     */
    private fun matchesLearned(text: String, id: String, ctx: Ctx): Boolean {
        val lid = ctx.learnedId
        if (!lid.isNullOrEmpty()) return id.isNotEmpty() && id == lid
        val ll = ctx.learnedLabel
        if (ll.isNullOrEmpty() || text.isEmpty() || text != ll) return false
        return looksLikeSkipLabel(text)
    }

    /** 文案本身是否像「跳过 / 关闭」这类可学的目标（裸数字只在有 id 时才会被记住）。 */
    private fun looksLikeSkipLabel(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        if (t.contains("跳过") || t.contains("跳過") || t.contains("关闭") || t.contains("關閉")) return true
        if (t.lowercase(Locale.ROOT).contains("skip")) return true
        if (t == "×" || t == "✕") return true
        return false
    }

    private fun isStrongText(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty() || t.length > 18) return false
        if (STRONG_CN.any { it.matches(t) }) return true
        if (STRONG_EN.any { it.matches(t) }) return true
        return false
    }
}

