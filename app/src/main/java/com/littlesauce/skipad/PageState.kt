package com.littlesauce.skipad

/**
 * 一屏（一个窗口生命周期内）的识别 / 注入状态（v1.24.7，R3）。
 *
 * 抽出来的原因：这些字段历史上是散在 [SkipAdService] 里的 30 多个 `private var`，
 * 「换窗口要重置哪些」全靠人工记 —— 漏掉一个就是「上一屏点中过 → 这一屏盲点全不发射」
 * 这类跨屏污染 bug（压测里 浮层 / 空白启动页 / 点击穿透 三项连挂就是它）。
 * 收进一个类以后，重置只有 [reset] / [resetForNewPage] 两个入口，读写点集中，
 * 以后加字段不会忘。
 *
 * 明确**不属于**本类的东西（留在 [SkipAdService]）：
 * - `activePkg` / `activeClass` / `windowStartAt` / `deadline`：窗口身份与计时基准，
 *   注入闸门、记忆规则、日志都要用，跨窗口有效，不是「一屏」的东西。
 * - `visualFailCount` / `visualDisabled*`：抓图**能力**是否可用，进程级，不随窗口重置。
 * - `lastActionAt` / `clickCooldownUntil`：动作冷却，和注入闸门共用一套时序。
 *
 * 时序等价原则：本类只做「字段搬家」，`reset()` 的重置集合与原 `onWindowChanged`
 * 里逐行赋值的集合**完全一致**（含顺序无关性），不多清一个字段、不少清一个字段。
 * 具体地，下面这些字段在原代码里换窗口时并**不**重置，这里也不能清：
 * `blindFireIdx` / `blindClassAtFire` / `blindPkgAtFire` /
 * `adLabelNow` / `skipWordNow` / `lastHitAt` / `lastTap*` / `visualBusy` /
 * `visualTappedX` / `visualTappedY`。
 *
 * v1.24.7 顺手删掉一个死字段：`blindFireAt` 原来只在三处盲点发射时赋值、全项目没有一处读取，
 * 删掉不影响任何判定（grep 全项目 0 次读取 → 编译 → 压测复验）。
 */
internal class PageState {

    // ---------------------------------------------------------------- 命中
    /** 本屏已经点过（或已判定放弃）：用来避免同一支广告被点两下。 */
    var hitOnce = false

    /** 最近一次命中的签名与时刻（同一候选不重复点）。 */
    var lastHitSig: String? = null
    var lastHitAt = 0L

    /** 最近一次命中候选的文案：延迟确认时拿来写日志 / 弹气泡。 */
    var lastLabel: String? = null

    /** 最近一次低分命中的「延后确认」时刻：等 600ms 看广告走没走。 */
    var pendingVerifyAt = 0L

    // ---------------------------------------------------------------- 盲点兜底
    /** 盲点三发锚点是否已打出（坐标来自实测机型配置，不是拍脑袋的百分比）。 */
    val blindFired = BooleanArray(3)

    /** 智能盲点的次数与下次允许时间（点完先等 1.1s 看广告有没有消失）。 */
    var smartBlindCount = 0
    var smartBlindNextAt = 0L

    /** 上一次盲点用的是第几发锚点、什么时候点的：广告消失就算这一发有效。 */
    var pendingBlindIdx = -1
    var pendingBlindAt = 0L

    /** 盲点真正点下去的那一下：事后判断「是哪一发、点在哪个点、在哪个应用」起效了。 */
    var blindClassAtFire: String? = null
    var blindPkgAtFire: String? = null
    var blindFireX = -1f
    var blindFireY = -1f
    var blindFireIdx = 0

    // ---------------------------------------------------------------- 落点去重（v1.24.6）
    /** 上一次真正发出去的点击落点（树点、盲点、视觉点共用这一份）。 */
    var lastTapX = -1f
    var lastTapY = -1f
    var lastTapAt = 0L

    // ---------------------------------------------------------------- 页面判定
    /** 本屏是否判定成「广告页」（窗口结束时决定要不要记失败）。 */
    var sawAdPage = false
    /** 最近一拍页面上的广告字样 / 跳过字样。 */
    var adLabelNow = false
    var skipWordNow = false
    /** 见过整屏广告壳里有没有内容 ——「先空后有内容」才是广告真的在加载。 */
    var sawAdShellContent = false
    var sawAdShellEmpty = false

    // ---------------------------------------------------------------- 视觉定位
    /** 最近一帧截图里找到的候选落点（按可信度降序）。 */
    var visualSpots: List<VisualSkip.Spot> = emptyList()
    var visualSpotPkg: String? = null
    var visualSpotClass: String? = null
    var visualSpotAt = 0L
    /** 本屏抓过几帧、上一次抓图的时刻。 */
    var visualShots = 0
    var visualShotAt = 0L
    /** 抓图是否正在进行。**故意不参与 reset()**：回调可能跨窗口返回，清了会并发截图。 */
    var visualBusy = false
    /** 连续几帧没找到候选：攒到 2 帧就认了，回落到锚点。 */
    var visualEmptyCount = 0
    /** 视觉点打出去的位置与时刻，用来判断「是不是同一下又补了一遍」。 */
    var visualTappedAt = 0L
    var visualTappedX = -1f
    var visualTappedY = -1f

    /**
     * 换窗口 = 换了一屏：把「只对这一屏成立」的结论全部作废。
     *
     * 集合必须与 v1.24.6 `onWindowChanged()` 里的逐行赋值一一对应。
     *
     * 其中 `pendingBlindAt` 那条是压测抓出来的真实事故，删了会复发：
     * 画面已经换到下一个靶子（甚至下一个应用），上一发盲点的结算才轮到 —— 此时新页面
     * 广告还没出现，`adGone` 成立，被误判成「这一发命中了」：置 `hitOnce`、收短窗口、
     * 还给用户弹了个「成功跳过」。结果新广告根本没扫，用户看到的就是「这次没跳过」。
     * 所以换窗口必须清掉，让结算只对「它自己那一发所在的那个窗口」负责。
     *
     * 视觉缓存同理：换页后上一帧的坐标已经不代表这一屏了。
     */
    fun reset() {
        hitOnce = false
        lastHitSig = null
        pendingVerifyAt = 0L
        lastLabel = null
        blindFired.fill(false)
        smartBlindCount = 0
        smartBlindNextAt = 0L
        pendingBlindAt = 0L
        pendingBlindIdx = -1
        blindFireX = -1f
        blindFireY = -1f
        sawAdPage = false
        sawAdShellContent = false
        sawAdShellEmpty = false
        visualSpots = emptyList()
        visualShots = 0
        visualShotAt = 0L
        visualEmptyCount = 0
        visualTappedAt = 0L
    }

    /**
     * 同一个 Activity 又收到窗口事件（应用内二次跳转 / 换素材）= 新的一屏，但窗口没换。
     *
     * 只清「会让这一屏点不动」的那几项：命中标记、盲点计数、盲点结算。
     * 不清 `blindFired`（三发锚点额度是按窗口给的）—— 这一点和原实现一致。
     */
    fun resetForNewPage() {
        hitOnce = false
        smartBlindCount = 0
        smartBlindNextAt = 0L
        pendingBlindAt = 0L
        pendingBlindIdx = -1
    }
}
