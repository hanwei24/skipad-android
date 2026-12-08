package com.littlesauce.skipad

/**
 * 注入决策链（v1.24.4 R2：从 `SkipAdService` 原样抽出，行为不变）。
 *
 * 这里只放「这一下到底能不能点」的判断，不碰页面内容、不弹提示、不写 UI：
 *
 *  - **静默期**：离开应用后的 [LEAVE_GRACE_MS] / [LEAVE_SILENCE_MS]，且只对「刚离开的那个应用」生效；
 *  - **节流**：同一应用 [SkipTuning.RATE_WINDOW_MS] 内超过 [SkipTuning.RATE_LIMIT_PER_APP] 次、
 *    或全局超过 [SkipTuning.RATE_LIMIT_ALL] 次，就静默 [SkipTuning.RATE_COOLDOWN_MS]；
 *  - **竞态**：连续 [TAKEOVER_STREAK_MAX] 次「刚点完就离开应用」→ 判断用户在跟我们抢，
 *    [SkipTuning.TAKEOVER_YIELD_MS] 内完全让开。
 *
 * 抽出之前这些状态是 `SkipAdService` 里的 8 个字段 + 两个函数；抽出来以后
 * 调用方只剩「喂进去当前值 / 拿回拒绝原因」两件事，逻辑可以单独推演。
 */
class InjectGate {

    /** 一次「离开应用」的判定结果，UI 与日志都由调用方做。 */
    data class LeaveOutcome(
        /** 是否进入了离开静默期（只有「真有动作没落地」才进）。 */
        val silenced: Boolean,
        /** 静默时长，写日志用。 */
        val silencedMs: Long,
        /** 距上次真正注入多少毫秒；-1 = 这一轮还没注入过。 */
        val gapSinceInjectMs: Long,
        /** 这一下算不算「在跟我们抢手机」。 */
        val racing: Boolean,
        /** 本次是否刚刚触发「让开 N 秒」。 */
        val takeoverFired: Boolean
    )

    companion object {
        /**
         * 离开应用之后的「注入静默期」。
         *
         * 用户上滑回桌面的那一下，和我们补发的坐标点击可能只差几十毫秒。
         * 从收到「离开应用」的窗口事件那一刻起，[LEAVE_SILENCE_MS] 内一律不发点击；
         * 另外 [LEAVE_GRACE_MS] 内即使前台又变回应用也不发（动画期坐标不可信）。
         */
        const val LEAVE_GRACE_MS = 700L
        const val LEAVE_SILENCE_MS = SkipTuning.LEAVE_SILENCE_MS

        /** 两次注入之间的硬间隔：同一个动作被两条路径同时触发时兜底。 */
        const val MIN_INJECT_GAP_MS = 260L

        /** 用户「刚离开又马上回来」连着几次，就认为他在跟我们抢，主动让开。 */
        const val TAKEOVER_STREAK_MAX = 3
        const val TAKEOVER_WINDOW_MS = 20_000L
    }

    /** 最近一次「离开当前应用」的时刻（桌面/负一屏/别的应用接管前台）。 */
    private var leaveAt = 0L

    /**
     * 离开时前台是哪个应用。
     *
     * 静默期只对「我们刚从里面退出来的那个应用」生效。用户真实的高频动作是
     * 「打开 A → 马上退回桌面 → 点开 B」，如果静默期是全局的，B 的开屏就被
     * 上一个应用连累，白白漏跳一次。
     */
    private var leavePkg: String? = null

    /** 静默截止时刻：在此之前任何坐标点击都不发。 */
    private var blockedUntil = 0L

    /** [blockedUntil] 的原因，写日志时区分「刚离开应用」和「限流」。 */
    private var blockNote = ""

    /** 最近一次真正派发出去的手势时刻。 */
    private var lastInjectAt = 0L

    /** 最近 [SkipTuning.RATE_WINDOW_MS] 内的注入记录（时刻 + 落在哪个包上）。 */
    private val recentInjects = ArrayDeque<Pair<Long, String>>()

    /** 用户「刚离开又马上回来」的连续次数：连着几次说明他在跟我们抢。 */
    private var takeoverStreak = 0
    private var takeoverAt = 0L

    /** 用户接管期间：这个时刻之前一次都不注入。 */
    private var yieldUntil = 0L

    /** 用户接管还剩多久（窗口入口判断「整轮一次都不点」用）。 */
    fun yieldRemainMs(now: Long): Long = maxOf(0L, yieldUntil - now)

    /** 现在是不是处在「让开」期间。 */
    fun isYielding(now: Long): Boolean = now < yieldUntil

    /** 刚刚离开应用（[LEAVE_SILENCE_MS] 内）：手势被系统取消不算我们的错。 */
    fun recentlyLeft(now: Long): Boolean = leaveAt > 0L && now - leaveAt < LEAVE_SILENCE_MS

    /**
     * 「当前应用被别的窗口接管了」的判定。
     *
     * 只算状态，不做副作用：调用方拿 [LeaveOutcome] 自己决定记不记命中、弹不弹气泡。
     */
    fun onLeftApp(
        now: Long,
        hadPending: Boolean,
        activePkg: String?,
        quickReturn: Boolean
    ): LeaveOutcome {
        // 只有「真的有动作还没落地」时才进入静默期。
        // 应用刚启动的一瞬间经常先冒出一个桌面的过渡窗口事件（launcher 浮层），
        // 那是过渡不是真离开；若无条件静默 1.5 秒，会把这一屏的首发白白拖后一秒多。
        if (hadPending) {
            leaveAt = now
            blockedUntil = now + LEAVE_SILENCE_MS
            blockNote = "离开应用后的静默期"
            leavePkg = activePkg ?: leavePkg
        }

        // 防失控：用户「刚离开又马上回来」说明他在跟我们一起抢这屏。
        // 连着几次就把手机让给他：60 秒内一次都不点。
        // 只看包名与时间，不看页面内容；连按返回键 / 反复切出去再切回来都会命中这条。
        //
        // 把手势证据收紧到「注入后 800ms 内就切走」——
        // 用户真实场景是「开应用看一眼 → 回桌面 → 开另一个」，那通常要 1 秒以上，
        // 属于正常操作，不该被记成「在跟我们抢手机」，否则连着切三次就白让 60 秒。
        // 800ms 是实测出来的分界：手一划就走的动作落在 600~900ms，
        // 而「开→看→退」普遍在 1.5 秒以上。
        val gap = if (lastInjectAt > 0L) now - lastInjectAt else -1L
        val racing = lastInjectAt > 0L && now - lastInjectAt <= SkipTuning.TAKEOVER_RACING_MS
        var takeoverFired = false
        if (quickReturn && racing) {
            if (now - takeoverAt <= TAKEOVER_WINDOW_MS) {
                takeoverStreak++
            } else {
                takeoverStreak = 1
            }
            takeoverAt = now
            if (takeoverStreak >= TAKEOVER_STREAK_MAX) {
                yieldUntil = now + SkipTuning.TAKEOVER_YIELD_MS
                takeoverStreak = 0
                takeoverFired = true
            }
        }
        return LeaveOutcome(
            silenced = hadPending,
            silencedMs = LEAVE_SILENCE_MS,
            gapSinceInjectMs = gap,
            racing = racing,
            takeoverFired = takeoverFired
        )
    }

    /**
     * 注入闸门：坐标点击真正派发之前，最后确认一遍「还该不该点、点在谁身上」。
     *
     * 返回 null 表示放行，否则是拒绝原因（会写进日志，方便用户回传排查）。
     *
     * 这一层挡的正是用户实测的那两条：
     *   · 已经退回桌面 / 切到别的应用 → 前台包名一票否决；
     *   · 广告关了、页面换了 → 期望的包名/类名对不上，一票否决。
     *
     * [frontCheck] 是**惰性**的：只有前面的时间/计数闸门都过了才去读无障碍树根节点，
     * 避免每次拒绝都多摸一次树。前台包名/页面类名的判定依赖无障碍树与包名集合，
     * 属于「页面状态」，仍留在调用方（下一步 R3 再抽）。
     */
    fun veto(
        now: Long,
        expectPkg: String?,
        trusted: Boolean,
        calmRemainMs: Long,
        sinceSkipMs: Long,
        frontCheck: () -> String?
    ): String? {
        // 第四道闸的延伸：非官方包连手势都不发。
        if (!trusted) return "非官方包"
        // 刚从应用里退出来的那几百毫秒：坐标一定不可信。
        // 只对「刚离开的那个应用」成立。用户「开 A → 退桌面 → 开 B」时，
        // B 的开屏不该被 A 的离开连累，否则白白漏跳一次。
        val sameAsLeft = leavePkg == null || expectPkg == null || expectPkg == leavePkg
        if (sameAsLeft && leaveAt > 0L && now - leaveAt < LEAVE_GRACE_MS) {
            return "刚离开应用 ${now - leaveAt}ms"
        }
        if (sameAsLeft && now < blockedUntil) {
            // 这段静默既可能来自「刚离开应用」，也可能来自限流，
            // 以前一律说成「离开应用后的静默期」，日志里看起来像互相矛盾。
            val why = if (blockNote.isNotEmpty()) blockNote else "离开应用后的静默期"
            return "$why，还剩 ${blockedUntil - now}ms"
        }
        // 防失控 ③：用户在跟我们抢手机，主动让开。
        if (now < yieldUntil) {
            return "用户正在自己操作，让开中（还剩 ${(yieldUntil - now) / 1000}s）"
        }
        if (lastInjectAt > 0L && now - lastInjectAt < MIN_INJECT_GAP_MS) {
            return "距上一次注入只有 ${now - lastInjectAt}ms"
        }
        // 防失控 ①：节流。按应用算 —— 「一分钟里连开好几个应用」
        // 是正常用法，不该被整机静默；只有同一个应用在 8 秒里被点了 4 次以上，
        // 才说明它是那种一直失败、一直触发窗口事件的页面。
        prune(now)
        val samePkgHits = recentInjects.count { it.second == expectPkg }
        if (samePkgHits >= SkipTuning.RATE_LIMIT_PER_APP) {
            blockedUntil = now + SkipTuning.RATE_COOLDOWN_MS
            blockNote = "$expectPkg 点击过多"
            return "$expectPkg 8 秒内已点 $samePkgHits 次，静默 ${SkipTuning.RATE_COOLDOWN_MS}ms"
        }
        if (recentInjects.size >= SkipTuning.RATE_LIMIT_ALL) {
            blockedUntil = now + SkipTuning.RATE_COOLDOWN_MS
            blockNote = "全局点击过多"
            return "8 秒内已自动点击 ${recentInjects.size} 次，静默 ${SkipTuning.RATE_COOLDOWN_MS}ms"
        }
        // 防失控 ②：这个应用连着跳过失败，正在冷静期 —— 一次都不点。
        if (calmRemainMs > 0L) {
            return "$expectPkg 连续跳过失败，冷静中（还剩 ${calmRemainMs / 1000}s）"
        }
        // 刚跳过广告的几百毫秒内绝不再动手：这是「跳完又点一下」最直接的防线。
        if (sinceSkipMs >= 0L && sinceSkipMs < SkipTuning.POST_AD_BLIND_GUARD_MS) {
            return "刚跳过广告 ${sinceSkipMs}ms"
        }
        // 前台到底还是不是那个广告页：拿不到根节点时不敢断言，放行但记一笔。
        return frontCheck()
    }

    /** 真正派发之后记账：硬间隔与限流窗口都靠这一条。 */
    fun noteInject(now: Long, pkg: String) {
        lastInjectAt = now
        recentInjects.addLast(now to pkg)
        prune(now)
    }

    private fun prune(now: Long) {
        while (recentInjects.isNotEmpty() && now - recentInjects.first().first > SkipTuning.RATE_WINDOW_MS) {
            recentInjects.removeFirst()
        }
    }
}
