package com.littlesauce.skipad

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 「读节点」这一段（R4 从 Detector.kt 原样搬出）。
 *
 * 职责边界：只负责**把无障碍树读一遍**（遍历、折叠重复子树、节点指纹、越界过滤）
 * 以及遍历过程本身要攒的 Ctx 统计袋；**不做打分、不做取舍** ——
 * 打分在 Detector.inspect，选目标在 Detector.decide。
 *
 * 同包顶层 internal：Ctx / walk / 
odeSig / isOffscreen 在 Detector 里
 * 依旧按名字直接用，调用点不变。
 */
    internal class Ctx(
        val w: Int,
        val h: Int,
        val budgetMs: Long,
        val looseGeometry: Boolean
    ) {
        /** 状态栏（含挖孔）与导航栏高度：角落判定只在应用内容区里算。 */
        var topInset = 0
        var bottomInset = 0

        val strong = ArrayList<Detector.Candidate>(4)
        val hints = ArrayList<Detector.Candidate>(4)
        val weak = ArrayList<Detector.Candidate>(4)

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
        /** 整页文本（只留前 512 字符）：用来认出「这一屏其实是升级/会员弹窗」。 */
        val pageText = StringBuilder(512)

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
         * 这一屏是升级/会员/安装流程吗？
         *
         * 这类弹窗的关闭键（`img_close` / `dialog_close_button` / `btn_close`）和
         * 开屏广告的跳过键**在 id 上完全没法区分** —— 头条的升级弹窗用 `img_close`，
         * 迅雷的开屏广告用 `close_btn`。只能看整页文本在说什么：
         * 页面上出现「升级 / 新版本 / 会员 / 过期 / 续费 / 安装 / 下载」，
         * 并且**没有任何广告标记**，就不信纯 id 证据。
         *
         * 只削 id 证据，不动文本精确命中 —— 「跳过广告」这种文本出现在升级页的概率为零，
         * 而「跳过本次更新」这种文案本来就在 DANGER_SUBSTR 里。
         */
        fun nonAdFlow(): Boolean {
            if (hasAdLabel || adContainerRaw) return false
            if (pageText.isEmpty()) return false
            return PAGE_DANGER_WORDS.any { pageText.contains(it) }
        }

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

    internal fun walk(node: AccessibilityNodeInfo?, depth: Int, ctx: Ctx) {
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

        // v1.24.13 R10：不可见 / 完全在屏幕外的节点连子树一起跳过。
        //
        // 真机实测（知乎首页 1077 个节点、单拍 69~72ms）：树里一半以上是
        // isVisibleToUser=false 的离屏缓存行、预加载列表项、还没挂上来的占位容器，
        // 取它们的 text / id / bounds 全是跨进程调用 —— 纯浪费，而且直接把一拍扫描
        // 顶到 70ms，主线程被吃掉一半（用户感受就是「进应用发涩」）。
        // 深度 0 是根节点，永远看（某些 ROM 根节点在切换瞬间报不可见）。
        if (depth > 0 && !isReachable(node, ctx.w, ctx.h)) return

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
        Detector.inspect(node, ctx)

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
    internal fun nodeSig(node: AccessibilityNodeInfo): String? = runCatching {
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

    /** 节点几乎整块落在屏幕外：只可能是动画中间态或坐标系错位，不能点。 */
    internal fun isOffscreen(r: Rect, w: Int, h: Int): Boolean {
        val mx = w * 0.02f
        val my = h * 0.02f
        return r.right > w + mx || r.bottom > h + my || r.left < -mx || r.top < -my
    }

    /**
     * 这个节点值不值得花跨进程调用去看（v1.24.13 R10）。
     *
     * 三个条件全过才算「可达」：
     *   1) 拿得到 bounds（节点已经失效的，直接放掉）；
     *   2) bounds 有面积（尺寸为 0 的容器还没布局，子树里也不会有能点的东西）；
     *   3) 与屏幕有交集（完全在屏幕外的滚动缓存，点了也落空）；
     *   4) 系统说它可见（isVisibleToUser；读不到时按可见处理，宁可多走一层）。
     */
    internal fun isReachable(node: AccessibilityNodeInfo, w: Int, h: Int): Boolean {
        val r = Rect()
        if (!runCatching { node.getBoundsInScreen(r) }.isSuccess) return false
        if (r.width() <= 0 || r.height() <= 0) return false
        if (r.right <= 0 || r.bottom <= 0 || r.left >= w || r.top >= h) return false
        return runCatching { node.isVisibleToUser }.getOrDefault(true)
    }
