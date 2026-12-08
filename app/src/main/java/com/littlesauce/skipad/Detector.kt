package com.littlesauce.skipad

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.littlesauce.skipad.rule.AppTraits
import com.littlesauce.skipad.rule.RuleTables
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

    /** 自定义规则的调试日志节流时间戳（R4 拆分时留在服务对象里，不属于「读节点」也不属于「词表」）。 */
    @Volatile private var custDbgAt = 0L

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


    internal fun inspect(node: AccessibilityNodeInfo, ctx: Ctx) {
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

        // 升级/更新弹窗的关闭键：id 里带 upgrade / update / version 的一律不认。
        // 开屏广告从不这么命名（起点 `upgrade_dialog_close_btn` 就是这一类）。
        if (id.contains("upgrade") || id.contains("update") || id.contains("version")) return

        // ---------- 页面特征 ----------
        if (text.isNotEmpty()) ctx.textNodeCount++
        if (text.isNotEmpty() && ctx.pageText.length < 512) {
            ctx.pageText.append(text).append('\u0001')
        }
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
        // 广告壳里的「取消 / 我知道了 / 以后再说 / 关闭 / 忽略」就是「关掉这屏广告」的按钮。
        // 这些词本来在 NEGATIVE_WORDS 里（普通弹窗里点它们确实危险），所以放行条件
        // 比普通候选严得多：必须**精确等于**软关闭词，且祖先链里真的挂着整屏广告壳。
        // 真机上绝大多数开屏广告的跳过键就是这么写的，不收会漏一大片。
        val softInShell = label.trim().takeIf { it.isNotEmpty() }?.let { t ->
            (com.littlesauce.skipad.rule.RuleTables.SOFT_CLOSE_WORDS.any { it == t } ||
                    com.littlesauce.skipad.rule.RuleTables.ACTION_WORDS.any { it == t }) &&
                    insideAdShell(node, ctx)
        } ?: false
        // 强跳过文本要先算出来：它要越过下面的 NEGATIVE_WORDS 拦截
        // （「立即跳过」里有「立即」，而「立即」在 NEGATIVE_WORDS 里）。
        // v1.24.9：但「跳过介绍」「跳过引导」这类新手引导按钮不算 —— 它同样以
        // 「跳过」开头、同样会判成 STRONG，真机上把自家引导页整条按钮点掉过。
        val strongText = text.isNotEmpty() && isStrongText(text) && !isTutorialSkip(text)
        if (isTutorialSkip(text)) return
        if (!softInShell && !strongText && NEGATIVE_WORDS.any { lower.contains(it) }) return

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
        if (strongText) {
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
        if (softInShell) {
            // 整屏广告壳里的「取消 / 我知道了」：证据等级等同于「描述含跳过」。
            // 之所以不给满分：这类词在非广告场景下确实是危险按钮，留一手。
            hintScore += 40
            semanticEvidence = true
            idEvidence = true
            if (hintReason.isEmpty()) hintReason = "广告壳内软关闭词『$label』"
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
        if (text.isNotEmpty() && isGenericSkipText(text) && !hasDangerWord(text)) {
            // 泛跳过（跳过引导 / 跳过教程 / 跳过登录）：文本本身不足以证明这是广告，
            // 所以 semanticEvidence 故意不置位 —— 必须整页被判成广告页才允许点。
            hintScore += 46
            idEvidence = true
            if (hintReason.isEmpty()) hintReason = "泛跳过词『$label』"
        } else if (text.isNotEmpty() && text.contains("跳过") && text.length <= 10) {
            hintScore += 30
            semanticEvidence = true
            if (hintReason.isEmpty()) hintReason = "文本含跳过"
        } else if (text.isNotEmpty() && text.length <= 12 && !lowerText.contains("skip")) {
            // 词元包含匹配（关闭 / 取消 / 忽略 / dismiss / no thanks …）。
            // 单个词元太泛，所以只算 id 级证据：必须广告页 + 已经有位置或体量的加成。
            // 「暂不安装」「取消升级」这类也会撞上词元，所以命中后再过一道硬黑名单。
            val tok = RuleTables.SKIP_TOKENS.firstOrNull { text.contains(it) }
            if (tok != null && !hasDangerWord(text)) {
                hintScore += 46
                idEvidence = true
                if (hintReason.isEmpty()) hintReason = "文本含词元『$tok』"
            }
        }

        // 该应用自己的跳过键（AppTraits，数据来自 GKD 语料里维护者对着真机快照写的选择器）。
        // 这是唯一一条**不要求整页被判成广告页**的路径 —— 专治开屏广告页上没有「广告」
        // 两个字的应用。代价是要多交三样东西：位置在四角、体量小、整页不是升级/会员/授权
        // 那类弹窗（nonAdFlow）。
        //
        // v1.22.3 起**只认文案、不再认 id**，理由是实测：
        // 拿 8 个有真实帧的应用去核，AppTraits 记的 id 在它们真实页面里出现 0/4 次；
        // 三个真开屏帧摊开看 —— UC 与迅雷的「跳过」按钮**根本没有 resource-id**，
        // 网易云真实的 id 是 skipBtn，而 traits 里记的是 skipbannerad（GKD 写的是别的广告位）。
        // 原因不难理解：GKD 的匹配器支持后缀、vid、相对节点，一句 id="x" 在它那儿能命中，
        // 搬到我们「资源名必须精确等于」的判定里就基本落空。
        // 文案不一样：GKD 写的 text="关闭此广告" 就是字符串精确匹配，语义天然对齐。
        val traitPkg = ctx.targetPkg ?: ctx.rootPkg
        if (traitPkg != null && smallControl && inCorner && !ctx.nonAdFlow()) {
            if (AppTraits.textTrusted(traitPkg, text)) {
                hintScore += 52
                semanticEvidence = true
                idEvidence = true
                hintReason = "该应用已知跳过文案『$label』"
            } else if (AppTraits.idTrusted(traitPkg, id)) {
                // id 单独不足以定案：给 34 分，配上四角 + 小控件 + 可点（各 8~10 分）
                // 也只是刚够 55 的门槛，还必须整页不像升级/会员弹窗。留这条是为了
                // 「同一个按钮再次出现」时不至于完全失手，不是当成强证据。
                hintScore += 34
                idEvidence = true
                hintReason = "该应用已知跳过键 $id（弱证据）"
            }
        }

        // 用户自己在「自定义规则」里加的（v1.21.18）。
        // 与 AppTraits 同一档权重、同一道位置闸 —— 用户加规则是为了让认识的按钮被点到，
        // 不是为了放开边界，所以在屏幕正中间出现的同名词不会因此变成可点目标。
        //
        // v1.24.13 R10：nonAdFlow 页不再一刀切。
        // 用户写下的是**精确文案**（整句相等、忽略大小写），这种证据比「关闭 / 取消」那类
        // 词元强得多：他明确指认了「这个应用里这个按钮就是跳过」。所以允许单条放行，
        // 条件是「精确文案规则 + 节点本身可点」两条同时成立。id 规则在 nonAdFlow 页仍然不算数 ——
        // 升级弹窗的 img_close 和开屏广告的 close_btn 在 id 上完全撞车，放开就是灾难。
        if (traitPkg != null && smallControl && inCorner) {
            val hit = CustomRules.hit(traitPkg, text, id)
            val exactText = hit != null && hit.kind == CustomRules.KIND_TEXT && node.isClickable
            if (hit != null && (!ctx.nonAdFlow() || exactText)) {
                hintScore += 54
                semanticEvidence = true
                idEvidence = true
                hintReason = if (ctx.nonAdFlow()) {
                    "自定义规则精确文案命中（窗口在说升级/安装，按用户规则单条放行『${hit.value}』）"
                } else {
                    "自定义规则命中（${hit.kindText} ${hit.value}）"
                }
            }
        } else if (BuildConfig.LICENSE_TWEAK) {
            // 临时诊断：只回答一个问题 —— 这道闸到底是什么原因没放行。
            val n = System.currentTimeMillis()
            if (n - custDbgAt > 1500L) {
                custDbgAt = n
                DebugLog.add("CUSTOM3", "闸门未过 traitPkg=$traitPkg small=$smallControl corner=$inCorner " +
                        "nonAd=${ctx.nonAdFlow()} text=$text")
            }
        }

        // 在线同步来的规则（只有 online 版有数据；离线版 BuildConfig.ONLINE = false，
        // 这段直接是死代码，R8 会按常量折叠掉）。
        // 权重 50：比应用专属特征（52）和自定义规则（54）都低 —— 订阅里的词条没经过
        // 本项目的负样本测试，不该跟人工验证过的数据同权。
        if (BuildConfig.ONLINE && traitPkg != null && smallControl && inCorner && !ctx.nonAdFlow()) {
            val hit = OnlineRules.hit(text, id)
            if (hit != null) {
                hintScore += 50
                semanticEvidence = true
                idEvidence = true
                hintReason = "在线规则命中（$hit）"
            }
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
                // 再叠一层：整页在说「升级/会员/过期」时，纯 id 证据不算数
                if (needsAdPage && ctx.nonAdFlow()) return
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
        // CLOSE_IDS 是 300 多条通用关闭 id（iv_close / btn_close / ad_close …），
        // 用 endsWith 而不是 contains —— 这些片段已经是完整资源名，
        // contains 会把 div_close_hint 这种也放进来。
        val idHit = id.isNotEmpty() && (
                WEAK_ID_HINTS.any { id.contains(it) } ||
                        com.littlesauce.skipad.rule.RuleTables.CLOSE_IDS.any { id.endsWith(it) }
                )
        val descHit = lowerDesc.contains("跳过") || lowerDesc.contains("skip") ||
                lowerDesc.contains("秒") || lowerDesc.contains("广告") ||
                lowerDesc.contains("countdown") || lowerDesc.contains("timer")
        val hasUnit = RE_COUNTDOWN_UNIT.matches(text)
        if (!idHit && !descHit && !hasUnit) return
        // 只有 id 佐证、且整页在说「升级/会员/过期」→ 这不是广告关闭键
        if (idHit && !descHit && !hasUnit && ctx.nonAdFlow()) return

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
        // 0) 文字太密的页面不是开屏广告。
        //    实测（云闪付首页一屏 24 条文案）：「小控件 + 四角 + close id」这套几何条件
        //    在真实主界面上照样成立，只靠 id 的候选会在用户刷首页时把推荐卡片的关闭键点掉。
        //    开屏广告页的文字极少（网易云 4 条、迅雷 5 条），所以拿文字密度当最后一道裁决。
        val crowded = ctx.textNodeCount > CROWDED_TEXT_NODES

        // 1) 文本精确命中：最高优先级，连阈值都不需要
        ctx.strong.sortByDescending { it.score }
        if (ctx.strong.isNotEmpty()) return ctx.strong[0]

        // 2) 描述 / id 级证据
        ctx.hints.sortByDescending { it.score }
        val hintPass = minOf(minScore, HINT_PASS)
        ctx.hints.firstOrNull {
            it.score >= hintPass && (!it.needsAdPage || adPage) &&
                !(crowded && it.needsAdPage && !it.inAdShell)
        }?.let { return it }

        // 3) 弱证据：页面必须被判定为广告页，否则一律不点
        if (!adPage) return null
        ctx.weak.sortByDescending { it.score }
        return ctx.weak.firstOrNull { it.score >= WEAK_PASS }
    }

    // ------------------------------------------------------------------ 文本判定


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
        // 编译进来的跳过族词表（GKD 规则库 + 人工词库，编译期已剔除支付/领取/升级类）
        if (STRONG_LOWER.contains(t.lowercase(Locale.ROOT))) return true
        return false
    }

    /** 泛跳过词：跳过引导 / 跳过教程 / 跳过登录 …，只在广告页内才算数。 */
    private fun isGenericSkipText(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty() || t.length > 12) return false
        return com.littlesauce.skipad.rule.RuleTables.SKIP_GENERIC.any { it.equals(t, ignoreCase = true) }
    }
}

