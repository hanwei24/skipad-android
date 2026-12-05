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
        val learned: Boolean = false,
        /**
         * 候选节点的祖先里有「整屏广告壳」（id 含 ad_container / advertise / splash，
         * 且面积盖过大半个屏幕）。百度网盘的开屏就是这种：广告壳浮在应用首页之上，
         * 整棵树里还带着首页那十几个可点控件，光看整页稀疏度永远判不成广告页。
         */
        val inAdShell: Boolean = false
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
        val blankPage: Boolean = false,
        /** 页面上存在「整屏广告壳」容器（不管里面有几个可点控件）。 */
        val adShell: Boolean = false,
        /**
         * 广告壳页：整屏广告壳 + 跳过类候选落在壳里面（v1.19.0）。
         * 百度网盘 / 部分信息流应用的开屏是「首页之上盖一层广告浮层」，
         * 整页稀疏度判定永远不成立，只有这条信号能认出来。
         */
        val adOverlay: Boolean = false,
        /** 整屏广告壳里有内容 → 广告正在显示（哪怕跳过键读不到）。 */
        val adShellContent: Boolean = false,
        /**
         * 见过整屏广告壳、但那一刻壳里是空的（v1.21.1）。
         *
         * 和 [adShellContent] 配对使用：「先空、后来才有内容」才是广告真的在加载。
         * 百度网盘的 `fl_ad_container` 是常驻的，也可能预载一个空 View，
         * 只看「有内容」会在真正的广告出现之前就误判。
         */
        val adShellEmpty: Boolean = false,
        /** 因为整棵子树重复（ROM 把同一层挂了两遍）被跳过的节点数。 */
        val duplicated: Int = 0,
        /** 扫描提前收工（已找到强命中 + 页面上有广告壳），整页统计不可信。 */
        val truncated: Boolean = false
    ) {
        fun summary(): String {
            val sb = StringBuilder()
            sb.append("遍历 ").append(visited).append(" 节点 / ").append(elapsedMs).append("ms")
            if (timedOut) sb.append("（预算耗尽）")
            sb.append(if (adPage) " / 判定为广告页" else " / 非广告页")
            if (adOverlay) sb.append("（浮层广告壳）")
            if (adSignals.isNotEmpty()) sb.append("（").append(adSignals).append("）")
            if (offscreen > 0) sb.append(" / 越界节点 ").append(offscreen).append(" 个已忽略")
            if (duplicated > 0) sb.append(" / 重复子树 ").append(duplicated).append(" 段已折叠")
            return sb.toString()
        }
    }

    // ------------------------------------------------------------------ 阈值

    private const val MAX_NODES = 12000
    private const val MAX_DEPTH = 60
    /**
     * 单次扫描的时间预算。
     *
     * 早期定成 130ms 是因为「无障碍节点访问是跨进程调用，别把主线程占太久」。
     * 真机实测（HyperOS / 1440×3200 / 百度网盘首页）一个节点大约 0.5~2ms，
     * 130ms 只够走 60~200 个节点 —— 树一大就一刀切在预算上，日志里表现为
     * 「节点=42 超时=true 最高分=0」，跳过键在树的后面，永远轮不到被看到。
     * 现在放宽到 320ms（仍远低于 ANR 阈值），并且加上「命中 STRONG 立刻停」。
     */
    private const val BUDGET_MS = 320L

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

    /** 「整屏广告壳」的 id 特征：广告浮层就挂在这种容器里。 */
    private val SHELL_IDS = arrayOf(
        "ad_container", "adcontainer", "ad_splash", "splash_container",
        "advertise", "ad_root", "splashad", "welcome_ad"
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
     * 广告 SDK 的 viewId 前缀（v1.21.4）。
     *
     * 补齐最常见的那几家。之所以按「前缀 + 语义」两条一起判、而不是硬编码一长串 id：
     * 各 SDK 每个版本都会改具体命名（`tt_splash_skip_loop` / `tt_splash_ad_skip_btn` …），
     * 但**前缀是稳定的**；而「skip / close / jump」这些语义词也是稳定的。
     * 两个条件同时满足，误判率极低，又不用跟着 SDK 升级改表。
     *
     * 前缀来源：各家 SDK 的资源命名习惯（穿山甲 tt_/csj_、优量汇 gdt_、
     * 快手 ksad_、百度 tobil_/sdm_、小米 miad_/mimo_、Mintegral、AppLovin 等）。
     */
    private val SDK_ID_PREFIXES = arrayOf(
        "tt_", "csj_", "pangle_",            // 穿山甲 / Pangle
        "gdt_",                              // 优量汇（腾讯）
        "ksad_", "ks_",                      // 快手
        "tobil_", "sdm_", "bd_",             // 百度
        "miad_", "mimo_", "mi_",             // 小米 / 米盟
        "nad_", "ms_", "ptg_", "btskip",     // 其他常见厂牌
        "mintegral_", "mtg_",                // Mintegral
        "applovin_", "al_",                  // AppLovin
        "ironsource_", "is_",                // ironSource
        "unityads_", "unity_",               // Unity Ads
        "vungle_", "bytedance_", "sigmob_", "kwad_"
    )

    /** 和 SDK 前缀搭配使用的语义词：id 里同时出现才算「自证」。 */
    private val SDK_SKIP_TOKENS = arrayOf(
        "skip", "close", "jump", "pass", "cancel"
    )

    /** 前缀 + 语义双重命中 → 这个 id 本身就说明它是跳过/关闭控件。 */
    private fun sdkSkipId(id: String): Boolean {
        if (id.isEmpty()) return false
        if (SDK_ID_PREFIXES.none { id.startsWith(it) }) return false
        return SDK_SKIP_TOKENS.any { id.contains(it) }
    }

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
        if (ctx.adContainerRaw && !ctx.truncated &&
            ctx.interactiveCount == 0 && ctx.textNodeCount <= 3
        ) {
            ctx.adContainer = true
        }

        // v1.19.0 浮层广告页：整屏广告壳里出现了跳过类候选。
        // 这条信号和「整页稀疏度」正交——广告壳浮在应用首页之上时，整棵树里仍然带着
        // 首页的十几个可点控件，稀疏度永远不成立；但壳里那个「跳过 5」是硬的。
        val shellCandidates =
            ctx.strong.count { it.inAdShell } + ctx.hints.count { it.inAdShell } + ctx.weak.count { it.inAdShell }
        val adOverlay = ctx.adContainerRaw && shellCandidates > 0

        val adPage = ctx.likelyAdPage() || adOverlay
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
            adSignals = ctx.adSignals() + if (adOverlay) "浮层广告壳" else "",
            offscreen = ctx.offscreen,
            adContainer = ctx.adContainer,
            interactive = ctx.interactiveCount,
            textNodes = ctx.textNodeCount,
            adLabel = ctx.hasAdLabel,
            skipWord = ctx.hasSkipWord,
            blankPage = if (ctx.truncated) false else ctx.blankPage(root),
            adShell = ctx.adContainerRaw,
            adShellContent = ctx.adShellHasContent,
            adShellEmpty = ctx.adShellWasEmpty,
            adOverlay = adOverlay,
            duplicated = ctx.duplicated,
            truncated = ctx.truncated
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
        /** 这个整屏广告壳里**有内容**（子节点）→ 广告正在显示（v1.20.3）。 */
        var adShellHasContent = false
        /** 见过整屏广告壳、但壳里是空的（v1.21.1）：「先空后有内容」才证明广告在加载。 */
        var adShellWasEmpty = false
        var adContainer = false
        /** 同一段子树被 ROM 重复挂载时折叠掉的节点数（HyperOS 实测会把整层挂 5~8 遍）。 */
        var duplicated = 0
        /**
         * 提前收工了（找到强命中就不再往下走）。
         * 一旦为 true，整页统计（可交互数、文字数）就不可信，不能拿来做
         * 「这是不是应用主界面」「这是不是空壳页」的判断。
         */
        var truncated = false
        /** 已遍历过的「节点指纹」：class + id + bounds 完全相同就是同一段子树。 */
        val seen = HashMap<String, Int>(256)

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
        // 已经拿到文本级强命中，而且页面上确实有整屏广告壳 → 不用再走完
        // （浮层广告那种树动辄上千个节点，走完纯属浪费预算）。
        // 没有广告壳时必须走完：可交互数要用来判断「这是不是应用主界面」，
        // 提前停会让统计变小，闸门就失效了。
        if (ctx.strong.isNotEmpty() && ctx.adContainerRaw) {
            ctx.truncated = true
            return
        }
        if (!ctx.withinBudget()) return

        val count = try {
            node.childCount
        } catch (t: Throwable) {
            0
        }

        // v1.19.0：折叠重复子树。
        // HyperOS / Android 17 把百度网盘首页那一层 FrameLayout 链重复挂载了 5~8 遍
        // （同一 class、同一 id、同一 bounds 层层套娃），一次扫描能撞到上万节点，
        // 预算直接耗尽，广告壳里的「跳过 5」永远等不到被读到。
        // 只对「有子节点」的容器做指纹，叶子节点不值这一次跨进程取 bounds。
        //
        // v1.20.1：**只折叠有 id 的容器**。真机踩到：一个没有 id 的全屏 FrameLayout
        // 和 DecorView 里同样没有 id、bounds 也一样的包装层撞了指纹，整棵子树被折掉，
        // 于是「一层套一层的广告壳」在树里彻底消失（靶子页就是这样被封的）。
        if (count > 0) {
            val sig = nodeSig(node)
            if (sig != null) {
                val seen = ctx.seen[sig] ?: 0
                if (seen >= 1) {
                    ctx.duplicated++
                    ctx.visited++
                    return
                }
                ctx.seen[sig] = seen + 1
            }
        }

        ctx.visited++
        inspect(node, ctx)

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

    /** 节点指纹：class + viewId + bounds。相同 = 同一段被重复挂载的子树。 */
    private fun nodeSig(node: AccessibilityNodeInfo): String? = runCatching {
        // 没有 id 的节点不参与折叠：匿名全屏容器太多（DecorView 的包装层、各家的
        // 根 FrameLayout），它们 class 与 bounds 天然相同，折掉会连子树一起消失。
        val vid = node.viewIdResourceName ?: return@runCatching null
        if (vid.isEmpty()) return@runCatching null
        val r = Rect()
        node.getBoundsInScreen(r)
        buildString(96) {
            append(node.className ?: "")
            append('|').append(vid)
            append('|').append(r.left).append(',').append(r.top)
            append(',').append(r.right).append(',').append(r.bottom)
        }
    }.getOrNull()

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
            if (area > screenArea * 0.30) {
                ctx.adContainerRaw = true
                // v1.20.3：壳里**有没有东西**才是"广告是不是正在显示"的判据。
                // 百度网盘的 fl_ad_container 一直常驻（没广告时是个空壳、0 子节点），
                // 广告一来里面就挂上 WebView / 广告 View。这个信号比"整页稀疏度"精确得多：
                // 壳底下压着首页那十几个可点控件时，稀疏度永远不成立，只能靠它。
                val children = runCatching { node.childCount }.getOrDefault(0)
                if (children > 0) ctx.adShellHasContent = true else ctx.adShellWasEmpty = true
            }
        }

        if (area > screenArea * 0.40) return          // 整屏容器

        // ---------- 页面特征 ----------
        if (text.isNotEmpty()) ctx.textNodeCount++
        if (cls.contains("ImageView") || cls.contains("VideoView") || cls.contains("SurfaceView")) {
            if (area > ctx.maxImageArea) ctx.maxImageArea = area
        }
        val lowerText = text.lowercase(Locale.ROOT)
        val lowerDesc = desc.lowercase(Locale.ROOT)
        // 只认短文案：长句里含"广告"（比如资讯标题「××广告投放」）不能当成开屏广告标记
        val adLabelText = text.trim().ifEmpty { desc.trim() }
        if (adLabelText.length in 1..12 &&
            (adLabelText.contains("广告") || adLabelText.contains("推广") ||
                    adLabelText.contains("赞助") || lowerText == "ad" || lowerDesc == "ad" ||
                    lowerText.contains("advertisement") || lowerDesc.contains("advertisement"))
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
                Candidate(
                    node, Tier.STRONG, s, Rect(r), label, id, "按应用记忆命中",
                    learned = true, inAdShell = insideAdShell(node, ctx)
                )
            )
            return
        }


        // ---------- 分级 ----------

        // Tier STRONG：文本精确命中，不看位置
        if (text.isNotEmpty() && isStrongText(text)) {
            // 见到的就是「跳过」，页面级信号在这里补上：walk 命中即停，后面的节点不会再置位
            ctx.hasSkipWord = true
            var s = 100
            if (node.isClickable) s += 8
            if (inCorner) s += 4
            ctx.strong.add(
                Candidate(
                    node, Tier.STRONG, s, Rect(r), label, id, "文本精确命中",
                    inAdShell = insideAdShell(node, ctx)
                )
            )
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
        } else if (sdkSkipId(id)) {
            // 「SDK 前缀 + skip/close 语义」双重命中，和上面那张精确表同等效力。
            // 这样穿山甲/优量汇/快手/百度每次改 id 命名都不用跟着改代码。
            hintScore += 46
            semanticEvidence = true
            idEvidence = true
            hintReason = "id 自证 $id"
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
                    Candidate(
                        node, Tier.HINT, s, Rect(r), label, id, hintReason, needsAdPage,
                        inAdShell = insideAdShell(node, ctx)
                    )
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
                },
                inAdShell = insideAdShell(node, ctx)
            )
        )
    }

    /**
     * 候选节点的祖先里有没有「整屏广告壳」。
     *
     * 百度网盘开屏：`fl_main_container` 下同时挂着首页内容和 `fl_ad_container`
     * （整屏、可点），广告内容画在壳里，壳上面才是「跳过 5」。只看整页的话，
     * 首页那十几个可点控件会把「这是一张广告页」的判定彻底淹没。
     */
    private fun insideAdShell(node: AccessibilityNodeInfo, ctx: Ctx): Boolean {
        var cur = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (cur != null && depth <= 5) {
            val id = runCatching { cur!!.viewIdResourceName?.lowercase(Locale.ROOT) }
                .getOrNull().orEmpty()
            if (SHELL_IDS.any { id.contains(it) }) {
                val r = Rect()
                runCatching { cur!!.getBoundsInScreen(r) }
                val area = r.width().toLong() * r.height().toLong()
                if (area >= ctx.w.toLong() * ctx.h * 0.30) return true
            }
            cur = runCatching { cur!!.parent }.getOrNull()
            depth++
        }
        return false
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

