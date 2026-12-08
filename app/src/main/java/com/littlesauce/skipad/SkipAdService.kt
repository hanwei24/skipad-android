package com.littlesauce.skipad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 核心服务：监听前台窗口变化，在应用冷/热启动的头 N 秒内持续扫描无障碍树，
 * 命中开屏广告的「跳过」控件后立刻点击。
 */
class SkipAdService : AccessibilityService() {

    /** 服务三态：设置里没开 / 开了但没绑定 / 真正在跑。 */
    enum class State { OFF, ENABLED_NOT_RUNNING, RUNNING }

    /** 看门狗的健康状态（v1.23.3），见 [companion object] 里的 health()。 */
    enum class Health { OK, OFF, DEAD, STALE }

    companion object {
        /** 无障碍服务当前是否已连接（UI 用来显示状态）。 */
        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        private var instance: SkipAdService? = null

        private const val SCAN_INTERVAL_MS = 160L
        /** 开屏前 1.2 秒用更密的节拍，尽量在广告出现的第一时间点掉。 */
        private const val SCAN_INTERVAL_FAST_MS = 110L
        private const val FAST_PHASE_MS = 1200L
        /** 窗口切换后第一拍扫描的延迟：避开系统入场动画（动画期间节点坐标不可靠）。 */
        private const val FIRST_TICK_DELAY_MS = 100L
        /** 窗口进入后多久算「动画结束、bounds 可信」。 */
        private const val STABLE_WINDOW_MS = 450L

        /**
         * 开屏树整棵读不到、跳过键只在自绘/WebView 里的应用。
         * 对这些包，adPage / 广告容器 / 壳信号一个都不会成立，
         * 只能靠「窗口刚起 + 主界面还没铺开」这个时机打一发机型锚点。
         */
        private val SPLASH_BLIND_PKGS = setOf("com.baidu.netdisk")

        /**
         * 开屏广告的「自动拉起第三方」变种宿主（穿山甲 / 百度联盟 deeplink）。
         *
         * 这类开屏根本没有「跳过」按钮可点：广告载入后自己把用户送进抖音、淘宝，
         * 用户看到的是「广告出现了、跳走了」，我们却连候选都没有。
         * 真正的处理不是找跳过键，而是把这次跳转拦下来。
         */
        private val DEEPLINK_HOSTS = setOf(
            "com.baidu.netdisk",
            "com.xunlei.downloadprovider",
            "com.taobao.taobao",
            "com.jingdong.app.mall",
            "com.xingin.xhs",
            "com.sina.weibo",
            "com.zhihu.android"
        )
        /**
         * 自家的四个包名（v1.24.13 R10）。
         *
         * handleDeeplink 原来的排除表只挡 `com.littlesauce.` 前缀，漏了跳跳自己的
         * `com.qingkong.*`：从宿主应用跳回跳跳的设置页 / 靶子页 / 规则页时，
         * 会被当成「开屏广告把用户拉去第三方」，白按一次返回把人顶回去 ——
         * 靶子页最明显，点「测试页」当场被弹走，夹具回归直接判失败。
         */
        private val OWN_PKGS = setOf(
            "com.qingkong.sky",
            "com.qingkong.sky.dev",
            "com.qingkong.flash",
            "com.littlesauce.quiet"
        )
        /** 用户刚点过（600ms 内）的跨应用跳转算用户自己的意思，不拦。 */
        private const val USER_TAP_GRACE_MS = 600L
        /** 进入宿主后多少毫秒内发生的跨应用跳转，算作开屏广告的跳转。 */
        private const val DEEPLINK_WINDOW_MS = 6000L
        /** 超过这个时间还没见到任何广告信号、且页面很"满"，就认定是应用主界面，停止扫描。 */
        private const val MAIN_PAGE_GUARD_MS = 2200L
        /**
         * 冷启动（从桌面点图标进来）时，主界面收工要往后推。
         *
         * 百度网盘这类应用是「先把首页画出来，1~3 秒后首页之上再盖一层广告浮层」，
         * 首页一出来就 1.2 秒收工，等于在广告出现之前就放弃了。
         */
        private const val COLD_START_GUARD_MS = 3200L
        /** 页面上带着整屏广告壳（哪怕暂时没内容）时，收工再往后推一点。 */
        private const val SHELL_GUARD_MS = 4500L
        /**
         * 冷启动链的有效期。
         *
         * 真机实测（百度网盘 13.38.5 / 08:26:53）：
         *   桌面 → `SplashAdActivity`（225ms 就关）→ `MainActivity` → **约 3 秒后**
         *   广告才把「跳过 5」渲染进无障碍树（[1150,182 → 1374,280]）。
         *
         * 交棒这一次窗口切换以前被算成「应用内换页」，窗口预算从 10 秒砍到 2.5 秒，
         * 于是我们 2.5 秒就收工，等不到 3 秒才出现的跳过键 —— 日志里就是
         * 「窗口 2500ms … 扫描30次 命中=false 最高分=0」。
         * 所以冷启动链上的同包换窗，必须继续按冷启动的预算走。
         */
        private const val COLD_CHAIN_MS = 5000L
        /**
         * 「广告壳里已经有内容」时，本轮扫描窗口至少要撑到这里。
         *
         * 浮层广告（百度网盘那种）出现得比跳过键早得多：实测 1.7 秒壳里有内容、
         * 约 3 秒才把「跳过 5」渲染进树、兜底盲点要到 3.5 秒才该打。
         * 应用内换页的默认窗口只有 2.5 秒，到点就停，后面两步全等不到。
         */
        private const val SHELL_BLIND_DEADLINE_MS = 7000L
        /** 刚跳完广告后，紧接着的那个窗口只扫这么久（防止在应用内部误点）。 */
        private const val POST_AD_WINDOW_MS = 1200L
        /** 同一应用内部换页面时只扫这么久（开屏广告只在启动/刻意跳转时出现，没必要扫 10 秒）。 */
        private const val IN_APP_WINDOW_MS = 2500L
        /**
         * 哨兵模式（v1.24.13 R10）。
         *
         * 后置插屏是「主界面已经铺开、3.5 秒后才挂上来的全屏浮层」。
         * 原来 tick() 判成「已是应用主界面」就 scanning=false + windowGaveUp=true 彻底熄火，
         * 而 :807 的 CONTENT_CHANGED 唤醒又被 windowGaveUp 挡死 —— 浮层进树了也没人看。
         * 现在改成「降频不熄火」：收工后每 1200ms 低频看一眼，撑 30 秒；
         * 一看到广告特征立刻回 160ms 的正常节奏。
         */
        private const val SENTINEL_INTERVAL_MS = 1200L
        /** 哨兵期最长撑多久：进应用 30 秒内的后置插屏都要能抓到。 */
        private const val SENTINEL_SPAN_MS = 30_000L
        /** 哨兵命中后给正常扫描续的窗口：够跳过键渲染出来并被点掉。 */
        private const val SENTINEL_RESUME_MS = 4000L
        /** 收工后被内容变化事件唤醒的最小间隔（限频，防止刷事件的页面把主线程打满）。 */
        private const val WAKE_MIN_GAP_MS = 2000L
        /** 一轮窗口内被唤醒的累计上限。 */
        private const val WAKE_MAX = 20
        private const val CLICK_COOLDOWN_MS = 1200L
        /**
         * 两次「动手」之间的最小间隔（点击、手势、盲点共用一把锁）。
         *
         * 真机日志里出现过：18:07:03.866 语义点击「跳过」成功，50ms 后
         * 又补发了一次同坐标手势，正好落在刚露出来的主界面右上角；
         * 也出现过盲点打完 0.7 秒后语义点击又命中同一个「跳过」按钮。
         * 两次都算一次广告，第二下就是纯粹的误点。
         */
        private const val ACTION_MUTEX_MS = 500L
        /**
         * 盲点（坐标兜底）打完之后的静默期。
         *
         * 为什么单独一条：盲点没有「点击是否生效」的回执，只能靠事后看广告有没有消失。
         * 而广告关闭 → 应用主界面露出来，这个切换在无障碍树里往往晚半拍。
         * 这期间如果按 0.9s 的节拍补下一发，就会打在**刚露出来的应用界面**上
         * （用户反馈：跳过在右上角，跳完之后紧接着点开了同位置的「我的」）。
         *
         * 900ms 刚好覆盖「点击生效 + 界面切换 + 树刷新」这一段，同时不耽误
         * 「第一发打空、还要补发」的正常情况（打空时广告特征还在，结算会放行下一发）。
         */
        private const val BLIND_SILENCE_MS = 900L
        /**
         * 「刚跳过这个应用」之后禁止盲点的时长。
         *
         * 比 [POST_AD_WINDOW_MS] 短：那个管的是「新窗口只扫 1.2 秒」，
         * 这里只负责挡住穿透的那一下（实测穿透发生在命中后 ~470ms）。
         * 取 800ms 既覆盖穿透，又不会把「同一应用内相隔一秒的下一支广告」也一起挡掉
         * （压力测试里 sandwich 靶子就是这么被前一个靶子挡住的）。
         *
         * v1.24.4 R2：挪到 [SkipTuning]，[InjectGate] 判定穿透时也要读同一个值。
         */
        private const val POST_AD_BLIND_GUARD_MS = SkipTuning.POST_AD_BLIND_GUARD_MS

        /**
         * 「刚跳过广告」之后的前台身份保护期（v1.24.11 R8）。
         *
         * 用户实测：跳过成功的那一瞬间上滑回桌面，之后还是被点了一下 —— 落在桌面的图标上。
         * 原因是这条链上的三个空档：
         *   ① 桌面窗口事件要过一两百毫秒才送到，这段时间 [activePkg] 还停在旧应用；
         *   ② [frontVeto] 读不到 `rootInActiveWindow` 时是**放行**的，回桌面那一瞬正好读不到；
         *   ③ [onLeftApp] 只在「有待结算的点击」时才进静默期，跳完就走时 pending 已经清空。
         * 这个常量把「跳过成功后的两秒半」整体划成敏感期：前台一旦不是那个应用，
         * 或者干脆读不到前台，任何坐标点击都不发。误点的代价远大于晚跳一次。
         */
        private const val POST_AD_LEAVE_GUARD_MS = 2500L

        /**
         * 「这次好像没跳过去」提示的兜底时长。
         *
         * 注意：这不是主要判据（3~5 秒的广告根本到不了这里）。
         * 主要用于「广告页一直不消失、窗口自己结束了」这种卡死情况。
         */
        private const val FEEDBACK_HINT_MIN_MS = 4500L
        private const val HINT_SHOW_MS = 8000L
        /** 同一个应用 6 小时内只提示一次，免得天天骚扰。 */
        private const val HINT_SAME_PKG_MS = 6 * 60 * 60 * 1000L
        /** 全局 24 小时最多 3 次。 */
        private const val HINT_GLOBAL_MS = 24 * 60 * 60 * 1000L
        private const val HINT_MAX_PER_DAY = 3
        private const val SAME_TARGET_GUARD_MS = 3000L
        /** 点完之后多久回头确认「按钮真的没了」，确认过了才写进记忆。 */
        private const val LEARN_VERIFY_MS = 1200L
        /**
         * 单次扫描的时间预算。
         *
         * 90ms 时真机上一个稍大的界面（百度网盘首页 1000+ 节点）根本走不完，
         * 日志里是「节点=42 超时=true」，跳过键排在树的后半段就永远看不到。
         */
        private const val SCAN_BUDGET_MS = 280L

        // ------------------------------------------------------------ 视觉定位（v1.24.0）
        //
        // 用户实测反馈的两件事：
        //   ① 跳过成功了、立刻上滑回桌面，过一会儿还是被点了一下（落点正好是
        //      原来跳过键的位置，也就是桌面上一片图标 / 广告位）；
        //   ② 同一个应用换素材时跳过键位置会变，固定锚点第一发经常打空。
        //
        // ① 是「补发/延迟的那一下没有确认前台还是不是那个广告」——见 [injectVeto]；
        // ② 是「位置靠猜」——见 [VisualSkip]：抓一帧截图，把跳过键真正找出来再点。

        /** 一支广告最多抓几帧截图（单帧 30~80ms，太勤会拖慢扫描节拍）。 */
        private const val VIS_SHOT_MAX = 4
        /** 两帧之间的最小间隔。 */
        private const val VIS_SHOT_GAP_MS = 450L

        /** v1.24.6：同一落点的冷却时长 —— 广告刚关掉、树还没刷新时最容易重复点。 */
        private const val SAME_SPOT_MS = 1200L
        /** v1.24.6：「同一落点」的判定半径，按屏宽的百分比算（1440 屏约 86px）。 */
        private const val SAME_SPOT_RATIO = 0.06f
        /** 视觉候选点还能用多久：素材可能会换，超过这个时间就重新抓。 */
        private const val VIS_SPOT_TTL_MS = 1200L
        /** 抓图连续失败几次就彻底关掉视觉（有的 ROM 直接拒），回落到锚点。 */
        private const val VIS_FAIL_MAX = 2
        /** 第一次抓图最早从窗口开始多久起（等入场动画结束，否则抓到的是缩放中的画面）。 */
        private const val VIS_FIRST_SHOT_MS = 380L

        // 注入静默期 / 硬间隔 / 用户接管判定：v1.24.4 R2 起全部搬进 [InjectGate]，
        // 常量见 InjectGate.LEAVE_GRACE_MS、MIN_INJECT_GAP_MS、TAKEOVER_STREAK_MAX，
        // 时长见 SkipTuning.LEAVE_SILENCE_MS、TAKEOVER_YIELD_MS。
        /** 手势被系统连续取消几次才认定这台机器不能用手势。 */
        private const val GESTURE_CANCEL_MAX = 3
        /** 手势停用后多久自动恢复：用户自己上滑会取消我们的手势，不能因此永久废掉。 */
        private const val GESTURE_REVIVE_MS = 60_000L

        /**
         * 防失控（v1.24.1）：一段时间内最多允许几次自动点击。
         *
         * 用户反馈「跳过失败了，我想自己退出去，它还在抢操作」。单窗口只有两发，
         * 但一个应用如果每次启动都失败、还带一串窗口事件，加起来仍然像「一直在点」。
         *
         * v1.24.3 修：原来是「全局 60 秒 8 次」，压测（7 项连跑）和「一分钟里连开 6~8 个
         * 应用」都会打满，然后接下来 30 秒整机不点——那是误伤，不是防失控。
         * 现在按应用算：同一个应用 60 秒内超过 6 次才算它失控；
         * 全局 20 次只是兜底保险丝（正常使用几乎碰不到）。
         */




        /** 用户「刚离开又马上回来」连着几次就主动让开 —— 见 [InjectGate.TAKEOVER_STREAK_MAX]。 */
        // 让开时长见 SkipTuning.TAKEOVER_YIELD_MS

        /** 现场录制的采样时间点（毫秒）。广告一般 1~3 秒内出现，所以前密后疏。 */
        private val DIAG_DELAYS = longArrayOf(250, 600, 1000, 1500, 2200, 3000, 4200)

        /** 永远不处理的目标：桌面、负一屏、系统安装器、浏览器。 */
        private val IGNORED_PKGS = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.miui.personalassistant",
            "com.miui.home",            // v1.24.0：底部上滑太长会调起「超级小爱」，它是半透明浮层，
            // 无障碍树里看着像「空白启动页」，旧逻辑会把它当广告页点一下。
            "com.miui.voiceassist",
            "com.miui.voiceassist.xiaomi",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.bbk.launcher2",
            "com.oppo.launcher",
            "com.sec.android.app.launcher",
            "com.miui.securitycenter",
            "com.miui.packageinstaller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.tencent.mtt",
            "com.UCMobile",
            "com.quark.browser"
        )

        /** 系统壳包名：这些窗口里的数字/图标不是广告跳过键。 */
        private val SYSTEM_PKGS = setOf(
            "android",
            "com.android.systemui",
            "miui.systemui.plugin"
        )

        fun isServiceEnabled(ctx: Context): Boolean {
            val expected = ComponentName(ctx, SkipAdService::class.java)
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { part ->
                val cn = ComponentName.unflattenFromString(part)
                cn != null && cn == expected
            }
        }

        /** 系统设置里打开了，但服务进程并没有真正被绑定（覆盖安装后最常见）。 */
        fun isRunning(): Boolean = instance != null

        /**
         * 模拟模式：跑「全面模拟」时短暂打开。
         *
         * 六个模拟靶子都在同一个包名下，而记忆规则是按包名存的 —— 第一个靶子跳成功后
         * 记下的坐标，会被后面的靶子当成「这个应用的历史经验」，导致盲点一开始就从错的
         * 位置打。真实场景里不同应用各有各的规则不会串，所以模拟时把记忆整体忽略掉，
         * 测的才是「没有历史积累时它能不能跳」。
         */
        @Volatile
        var simulateMode = false

        /** 到期拦截日志的上次打印时间，用于 10 秒限流（见 onAccessibilityEvent）。 */
        @Volatile
        private var licBlockLogAt = 0L

        /** 临时诊断用（LICENSE_TWEAK 包才有），定稿后删。 */
        @Volatile
        private var licDbgAt = 0L

        /**
         * 最近一个「不是本应用」的前台包名（v1.21.18）。
         *
         * 只有一个用途：打开「自定义规则」时提前把包名填好。
         * 用户点进设置，多半就是刚在某个应用里跳不过广告 —— 让他手打包名是不现实的。
         * 只存包名，不存任何页面内容。
         */
        @Volatile
        var lastOtherPkg: String? = null

        fun state(ctx: Context): State = when {
            !isServiceEnabled(ctx) -> State.OFF
            !isRunning() -> State.ENABLED_NOT_RUNNING
            else -> State.RUNNING
        }

        // ---------------------------------------------------------------- 看门狗
        //
        // v1.23.3：系统会在「装包 / 清后台 / 省电策略 / 权限回收」之后把无障碍服务
        // 悄悄掐掉，而设置里那个开关**还是开着的**。用户看到的现象只有一句「突然不跳了」，
        // 无从判断是软件坏了还是权限掉了。这里给首页一个能自证的信号：
        //
        //   OFF    设置里没开         → 走原来的「去开启」
        //   DEAD   设置里开着、服务没连上（进程被杀 / 连接被回收）
        //   STALE  服务连着、但两分钟没收到任何窗口事件，且屏幕亮着 → 连接僵死
        //   OK     正常

        /** 最近一次收到无障碍事件的时刻（uptimeMillis）。 */
        @Volatile
        var lastEventAt = 0L
            private set

        /** 服务连上的时刻，用来避免「刚连上还没事件」被误判成 STALE。 */
        @Volatile
        var connectedAt = 0L
            private set

        private const val STALE_MS = 120_000L

        internal fun noteEvent() {
            lastEventAt = SystemClock.uptimeMillis()
        }

        internal fun noteConnected() {
            connectedAt = SystemClock.uptimeMillis()
            lastEventAt = connectedAt
        }

        /**
         * 现在的健康状况。**只读设置与内存状态**，不触发任何跳转、不写任何东西，
         * 首页每次 onResume 调都无所谓。
         */
        fun health(ctx: Context): Health {
            val st = state(ctx)
            if (st == State.OFF) return Health.OFF
            if (st != State.RUNNING) return Health.DEAD
            val now = SystemClock.uptimeMillis()
            val last = lastEventAt
            val upFor = if (connectedAt > 0) now - connectedAt else 0L
            // 刚连上两分钟内不下结论；屏幕黑着不收事件是正常的，也不算
            if (last > 0 && upFor > STALE_MS && now - last > STALE_MS &&
                isScreenOn(ctx)
            ) {
                return Health.STALE
            }
            return Health.OK
        }

        private fun isScreenOn(ctx: Context): Boolean = runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.isInteractive
        }.getOrDefault(true)


        fun openAccessibilitySettings(ctx: Context) {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(i) }
        }

        /** 供 UI 调用：对当前屏幕做一次检测并返回可读报告。必须在主线程调用。 */
        fun reportNow(): String {
            val svc = instance ?: return "无障碍服务未连接。\n\n请先在 系统设置 → 无障碍 → 已下载的服务 里打开「跳跳」。"
            val body = runCatching { svc.buildReport() }
                .getOrElse { "诊断失败: ${it.message}" }
            // v1.24.6：报告第一行给本机成功率，方便用户自己判断「到底有没有用」。
            val head = runCatching { Stats.summary(svc) }.getOrNull()
            return if (head.isNullOrBlank()) body else "$head\n\n$body"
        }

        /** 供 UI 调用：跨设备自检，检查分辨率、能力位、坐标系等是否会让识别失效。 */
        fun deviceReport(): String {
            val svc = instance ?: return "无障碍服务未运行，无法自检。\n\n请先在 系统设置 → 无障碍 → 已下载的服务 里打开「跳跳」。"
            return runCatching { svc.buildSelfCheck() }
                .getOrElse { "自检失败: ${it.message}" }
        }

        /**
         * 供调试版「手势自测」调用：往屏幕中心派发一次坐标点击。
         * 返回值只是派发结果，是否真的落到应用上要看探针页有没有收到触摸。
         */
        fun probeGestureTap(): String {
            val svc = instance ?: return "无障碍服务未运行，无法派发点击"
            if (svc.screenW <= 0 || svc.screenH <= 0) svc.refreshScreenSize()
            val x = svc.screenW / 2f
            val y = svc.screenH / 2f
            val ok = svc.gestureTap(x, y, checked = false)
            return if (ok) {
                "已派发点击 (${x.toInt()}, ${y.toInt()})"
            } else {
                "dispatchGesture 直接返回 false，本机不支持坐标点击"
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private var launchers: Set<String> = emptySet()

    private var activePkg: String? = null
    private var activeClass: String? = null
    private var deadline = 0L
    private var windowStartAt = 0L
    private var scanning = false

    private var clickCooldownUntil = 0L
    private var lastRawLogAt = 0L
    private var nullPkgCount = 0

    // 开屏 deeplink 拦截（v1.23.2）
    private var hostPkgAt = 0L
    private var hostPkgName: String? = null
    private var deeplinkHandledAt = 0L
    /** 最近一次「用户真的点了一下」的时刻（v1.24.13 R10，见 handleDeeplink 的 600ms 保护）。 */
    private var lastUserTapAt = 0L

    // 自动化重试相关
    private var autoTier = -1
    /** 低分命中的「延后确认」时刻：等 600ms 看广告到底走没走，再决定弹不弹成功提示。 */
    private var deferredBubbleAt = 0L
    private var forceGesture = false
    private var verifyTried = false

    /** 一屏内的识别 / 注入状态（v1.24.7 R3 从本类抽到 [PageState]）。 */
    private val page = PageState()

    // ---- 性能观测（v1.23.2）----
    // 每拍把「树遍历真正花掉的时间」累计起来，每 20 拍打一行 [PERF]。
    // 之前只能靠窗口长度和扫描次数猜，测不出单拍成本，优化就没依据。
    private var scanCostTotal = 0L
    private var scanPassTotal = 0
    private var scanVisitedTotal = 0
    /**
     * v1.24.12 R9：上一拍遍历真花了多少毫秒。
     *
     * 真机实测（知乎首页 1077 个节点）：单拍 69~72ms，而扫描间隔只有 110~160ms，
     * 也就是说主线程将近一半时间在做无障碍树遍历 —— 用户能直接感觉到「进应用发涩」。
     * 树遍历跑在主线程（无障碍回调线程就是主线程），搬不走，只能按成本自动降频。
     */
    private var lastScanCostMs = 0L
    // 盲点锚点缓存：anchors() 每次都会新建 List + 几个 FloatArray，
    // 而一串连发里可能调好几次。按屏幕尺寸缓存，尺寸一变就作废。
    private var anchorCache: List<FloatArray>? = null
    private var anchorCacheW = -1
    private var anchorCacheH = -1
    /** 上一次「动手」的时刻（点击/手势/盲点共用），用于防止同一支广告被点两下。 */
    private var lastActionAt = 0L
    /** 最近一拍是否已经判定成「应用主界面」（可交互控件一堆、没有任何广告特征）。 */
    private var denseAppNow = false
    /** 上一拍扫到的节点数，用来判断这一屏是不是「稀疏」（开屏壳/空白）还是已铺开的首页。 */
    private var lastScanVisited = 0    /** 「主界面已露出，停止盲点」只记一次日志。 */
    private var blindStoppedLogged = false
    /** 语义点击发生时的窗口身份，回头确认时用来判断「是不是已经换页了」。 */
    private var clickPkgAt = ""
    private var clickClassAt = ""
    /** 本轮是否见到过开屏广告容器特征。 */
    private var sawAdContainer = false
    /** 本轮是否见到过「空白启动页」（知乎那种纯图片开屏）。 */
    private var sawBlankPage = false
    /** 空白页只点一发，避免在真正的加载页上乱点。 */
    private var blankBlindDone = false
    /** 最近一拍是否仍有广告容器（用来判断盲点后广告有没有消失，避免继续乱点）。 */
    private var adContainerNow = false
    /** 最近一拍是否仍是空白启动页。 */
    private var blankPageNow = false


    // 一轮窗口内的统计
    private var tickCount = 0
    private var nullRootCount = 0
    private var sawRoot = false
    private var maxScoreSeen = 0
    private var maxLabelSeen = ""
    private var maxIdSeen = ""
    private var maxTierSeen = ""
    /** 本轮窗口已确认是应用主界面，不再被内容变化事件重新拉起扫描。 */
    private var windowGaveUp = false
    // ---- 哨兵模式（v1.24.13 R10）----
    /** 收工后哨兵期的到期时刻；0 = 不在哨兵期。 */
    private var sentinelUntil = 0L
    /** 哨兵已经跑了多少拍（诊断用）。 */
    private var sentinelTicks = 0
    /** 哨兵期内看到的「热信号」：下一拍立刻恢复正常扫描节奏。 */
    private var sentinelHot = false
    /** 本轮窗口内被内容变化事件唤醒的次数 / 上一次唤醒时刻（限频与上限）。 */
    private var sentinelWakes = 0
    private var lastWakeAt = 0L
    /** 「放弃了又重新开」的次数：限 2 次，防止持续刷窗口事件的页面变成死循环。 */
    private var gaveUpRestarts = 0
    /** 「这是浮层、别看它」只记一次，避免系统浮层刷日志。 */
    private var overlayLogged = false
    /** 「页面不像广告，跳过点击」只记一次，避免刷日志。 */
    private var clickBlockedLogged = false
    /** 本轮是不是「从桌面点图标冷启动」进来的（决定主界面收工要不要往后推）。 */
    private var coldStartWindow = false
    /** 冷启动链的有效期：同包换窗时，只要还在这个时间点之前就继续算冷启动。 */
    private var coldChainUntil = 0L
    /** 最近一拍：页面上有整屏广告壳 / 壳里已经出现跳过类候选。 */
    private var adShellNow = false
    private var adOverlayNow = false
    /** 整屏广告壳里是否有内容（广告是否真的在显示）。 */
    private var adShellContentNow = false
    /** 本轮是否见过广告壳（累积），用来判断「这个应用的开屏是浮层形式」。 */
    private var sawAdShell = false
    private var sawAdOverlay = false

    /** 上一次成功跳过的时间与包名：刚跳完紧接着切换的窗口只扫一小会儿，避免在应用内部继续点。 */
    private var lastSkipPkg: String? = null
    private var lastSkipAt = 0L
    /** 「刚跳过、本窗口不许盲点」只记一次日志，避免刷屏。 */
    private var postAdSkipLogged = false

    /** 这个应用的广告刚刚被我们跳过（跨窗口有效）→ 现在不许再盲点。 */
    private fun justSkippedRecently(now: Long): Boolean =
        lastSkipPkg != null && lastSkipPkg == activePkg && now - lastSkipAt < POST_AD_BLIND_GUARD_MS

    // 最近一次目标应用的识别快照（用户切回跳跳后仍可查看）
    private var snapshotPkg: String? = null
    private var snapshotText: String? = null
    private var snapshotAt = 0L

    // 按应用记忆（v1.10.0）：当前应用上次成功跳过的控件
    private var learnedRule: Learned.Rule? = null
    private var learnToken = 0

    // 识别现场录制（排查用）
    private val diagSamples = ArrayList<String>(8)
    private var diagPkg: String? = null
    private var diagClass: String? = null
    private var diagToken = 0
    /** 最近一次扫描的判定摘要，写进现场文件当上下文。 */
    private var lastScanNote = ""

    /** 系统把我们的手势取消了（能力位缺失 / ROM 限制）→ 暂时不再浪费动作。 */
    private var gestureBroken = false
    /** 连续被取消的次数（用户自己上滑也会取消我们的手势，不能一次就判死）。 */
    private var gestureCancelCount = 0
    private var lastGestureCancelAt = 0L
    /** 服务连上的时刻：刚连上那几秒系统有时还收不了注入手势，要允许重试一次。 */
    private var boundAt = 0L

    // ---- 注入闸门（v1.24.0 起，v1.24.4 R2 抽到 [InjectGate]）----
    /**
     * 静默期 / 节流 / 用户接管 / 竞态判定全部在这个对象里，服务只负责把当前值喂进去、
     * 把拒绝原因写进日志。字段与逻辑的原注释一并搬到了 [InjectGate.kt]。
     */
    private val gate = InjectGate()

    // ---- 视觉定位（v1.24.0）：单帧候选缓存与抓图计数已搬进 [PageState] ----
    /** 抓图连续失败次数 / 是否已彻底放弃视觉。 */
    private var visualFailCount = 0
    private var visualDisabled = false
    private var visualDisabledAt = 0L
    /** 是不是「抓图能力本身不可用」（这种才永久关；偶发失败只降级 30 秒）。 */
    private var visualDisabledInThisRun = false

    // ---------------------------------------------------------------- 防失控（v1.24.1）
    /** 本窗口真正派发出去的自动点击次数：用来判断「点了但没跳过去」。 */
    private var autoClicksThisWindow = 0
    /** 这个窗口是不是自家测试靶子（只有它允许把「失败」记在自己包名上）。 */
    private var windowIsSelfFixture = false
    /** 上一次为哪个应用播过「冷静中」气泡，避免每进一次都弹。 */
    private var calmNotifiedPkg: String? = null
    private var calmNotifiedUntil = 0L

    /**
     * 签名校验是否通过。
     *
     * 这是「改包就别想用」的开关：false 时整个服务不扫描、不点击。
     * 不是提示，是硬闸门 —— 二次打包的人改代码也没用，改完要重签，重签指纹又变。
     */
    private var trusted = false

    private var screenW = 0
    private var screenH = 0

    /** 首次使用时实测的本机显示配置（机型 / 状态栏 / 挖孔 / 导航方式）。 */
    private var deviceProfile: DeviceProfile.Profile? = null

    // 中下方气泡提示（v1.24.4：状态与渲染都搬进 BubbleUi，这里只留一个门面）
    private val bubble by lazy { BubbleUi(this, main) { screenW to screenH } }

    // ------------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        instance = this
        boundAt = SystemClock.uptimeMillis()
        noteConnected()

        // 防二次打包的第一道闸：签名不是官方的，这个服务什么也不做。
        //
        // 无障碍服务能读屏 + 模拟点击，被改包加料之后危害极大（能点转账、能读密码框）。
        // 所以非官方包不是「提示一下」，而是**彻底不工作** —— 这样改包就没有意义了。
        val verdict = Integrity.check(this, deep = true)
        trusted = verdict.trusted
        if (!trusted) {
            DebugLog.add("SEC", "签名校验未通过（指纹 ${verdict.fingerprint}）：${verdict.reason}")
            removeBubble()
            return
        }
        if (verdict.suspicious) {
            DebugLog.add("SEC", "环境异常（疑似调试器/注入框架），功能照常但已记录")
        }

        // 注意：这里刻意不再 setServiceInfo。
        // 之前在这里覆盖 serviceInfo 会把 XML 里声明的 capabilities
        // （CAN_PERFORM_GESTURES 0x10）和事件订阅搞坏，导致服务绑定成功
        // 但收不到任何 accessibilityEvent。全部依赖 accessibility_service_config.xml。

        launchers = resolveLaunchers()
        refreshScreenSize()
        Prefs.initDefaults(this)
        Prefs.migrateForFlavor(this)
        // 自定义规则读进内存：判定路径每帧都会问一次，不能每帧都碰 SharedPreferences
        CustomRules.init(this)
        // online 版才有的增量词条；离线版这里读到的永远是空集合
        if (BuildConfig.ONLINE) OnlineRules.init(this)
        // 记下「曾经成功连接过」：覆盖安装 / 被强停之后系统会把本包从
        // enabled_accessibility_services 里删掉，界面要靠这个标记把
        // 「从没开过」和「被系统关掉了」区分开。
        Prefs.setEverBound(this)
        // v1.23.0：售卖版的试用期/授权状态。init 里做三件事：首次写入试用起点、
        // 记下见过的最新时间、识别「把系统时间往回拨」的尝试。
        License.init(this)
        // v1.22.1：运行期随机安全巡检（调试器 / ptrace / hook 模块 / 签名）。
        // 只记录与提示，不阻止工作 —— 误伤正常环境比漏报更糟。
        Guard.watch(this)
        // 记忆规则换过一次判定口径：老规则里有「只有 viewId 没有文案」的猜测，清一次
        if (Prefs.learnedSchema(this) < 2) {
            Learned.clear(this)
            Prefs.setLearnedSchema(this, 2)
            DebugLog.add("LEARN", "记忆规则已按新口径重置")
        }
        deviceProfile = DeviceProfile.ensure(this)
        deviceProfile?.let { p ->
            DebugLog.add(
                "DEV",
                "${p.displayName()} ${p.screenW}x${p.screenH} ${p.densityDpi}dpi " +
                        "状态栏${p.topInset} 导航${p.bottomInset} ${p.navText} " +
                        "内容区${p.contentRect().height()}"
            )
        }
        // 持续记录：把日志与广告页完整树写到外部目录，换电脑后直接 adb pull
        if (Prefs.capture(this)) {
            val p = deviceProfile
            val path = Capture.start(
                this,
                buildString {
                    append("===== 跳跳持续记录 =====\n")
                    append("版本 ").append(BuildConfigCompat.versionName(this@SkipAdService))
                    append("  ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
                    append('\n')
                    if (p != null) {
                        append("机型 ").append(p.displayName()).append("（").append(p.model).append("）")
                        append("  ").append(p.screenW).append('x').append(p.screenH)
                        append("  ").append(p.densityDpi).append("dpi")
                        append("  状态栏").append(p.topInset).append(" 导航").append(p.bottomInset)
                        append("  ").append(p.navText).append('\n')
                    }
                    append("链式触发：广告页/广告容器窗口会额外落完整无障碍树\n")
                }
            )
            DebugLog.add("CAP", "持续记录已开启：$path")
        }
        // 连接后自动跑一次轻量自检并留痕，方便换机 / 换分辨率后排查
        runCatching {
            val roots = collectRoots()
            val r = Rect()
            roots.firstOrNull()?.let { calibrateFromRoot(it); it.getBoundsInScreen(r) }
            val caps = serviceInfo?.capabilities ?: 0
            DebugLog.add(
                "CHECK",
                "屏幕=${screenW}x$screenH 能力=$caps 窗口=${roots.size} " +
                        "rootBounds=${r.width()}x${r.height()} " +
                        "读取=${if (caps and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0) "OK" else "NO"}"
            )
        }

        DebugLog.add(
            "SVC",
            "已连接，屏幕 ${screenW}x$screenH，桌面=${launchers.size} 个，能力=${serviceInfo?.capabilities}"
        )
    }

    override fun onInterrupt() {
        stopScan()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        instance = null
        stopScan()
        DebugLog.add("SVC", "已断开")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        instance = null
        stopScan()
        removeBubble()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 折叠屏展开/合上、旋转、分屏都会走到这里，必须重新量屏幕并校准坐标系。 */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenSize()
        deviceProfile = DeviceProfile.ensure(this)
        DebugLog.add("CFG", "屏幕变化 -> ${screenW}x$screenH，重新实测系统栏并校准")
    }

    // ------------------------------------------------------------------ 事件入口

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 看门狗的心跳：任何一次事件都算「连接还活着」
        noteEvent()

        // 原始事件打点：用来确认服务到底有没有收到系统事件（400ms 限流）
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRawLogAt > 400) {
                lastRawLogAt = now
                DebugLog.add(
                    "RAW",
                    "窗口事件 pkg=${event.packageName} cls=${event.className} enabled=${Prefs.enabled(this)}"
                )
            }
        }

        if (!Prefs.enabled(this)) return

        // 临时诊断（定稿前删）：把到期判定用到的每个量都打出来。
        // 「到点了却还在点」和「没到点却不动手」在日志里必须能一眼分开。
        if (BuildConfig.LICENSE_TWEAK) {
            val dn = System.currentTimeMillis()
            if (dn - licDbgAt > 30_000L) {
                licDbgAt = dn
                val li = License.info(this)
                DebugLog.add(
                    "LIC2",
                    "state=${li.state} left=${li.daysLeft} canWork=${License.canWork(this)} " +
                        "SELL=${BuildConfig.SELL} pkg=${event.packageName}"
                )
            }
        }

        // v1.23.0：售卖版试用到期后真的不干活。放在这里而不是只在界面上灰掉，
        // 是因为「界面说不能用、后台还在点」比不给用更糟。
        if (!License.canWork(this)) {
            // 留一条痕迹。不然「到期后零点击」和「服务压根没收到事件」在日志里长得一模一样，
            // 将来排查时没法区分「它守规矩」和「它没在跑」。
            // 限流成 10 秒一条：无障碍事件一秒能来十几次，逐条打会淹掉别的日志。
            val now = System.currentTimeMillis()
            if (now - licBlockLogAt > 10_000L) {
                licBlockLogAt = now
                DebugLog.add(
                    "LIC",
                    "到期拦截 state=${License.info(this).state} SELL=${BuildConfig.SELL} pkg=${event.packageName}"
                )
            }
            return
        }

        // 记下「最近一个不是自己的前台包名」，只给自定义规则页预填用。
        // 放在 enabled 判定之后：总开关关掉时不必留任何痕迹。
        event.packageName?.toString()?.let { p ->
            if (p != packageName) lastOtherPkg = p
        }

        // v1.24.13 R10：记下「用户真的点了一下」。
        // 用户自己点走（点广告、点页面里的外链）和广告自动拉起，在窗口事件上长得一模一样，
        // 唯一可靠的区分是「这 600ms 内有人点过」。所以这里订阅 TYPE_VIEW_CLICKED（见
        // accessibility_service_config.xml），只留一个时间戳，不参与任何识别判定。
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val cp = event.packageName?.toString()
            if (cp != null && cp != packageName) lastUserTapAt = SystemClock.uptimeMillis()
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> onWindowChanged(event)

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                if (pkg != activePkg || scanning) return
                val now = SystemClock.uptimeMillis()
                if (!windowGaveUp) {
                    if (now < deadline) startScanLoop()
                    return
                }
                // v1.24.13 R10：windowGaveUp 不再永久挡死唤醒。
                // 后置插屏正是「主界面已铺好、广告几秒后才挂上来」，原来只要收工过就
                // 再也不响应内容变化，等于把这类广告整体放弃。现在允许唤醒，但限频
                // 2000ms、一轮窗口最多 20 次 —— 内容狂刷的页面也不会把主线程打满。
                if (now - lastWakeAt < WAKE_MIN_GAP_MS) return
                if (sentinelWakes >= WAKE_MAX) return
                lastWakeAt = now
                sentinelWakes++
                resumeAfterGiveUp("收工后内容变化唤醒（第 ${sentinelWakes}/$WAKE_MAX 次）")
            }
        }
    }

    /**
     * 开屏广告的「自动拉起第三方」变种：网盘、迅雷这类应用会把开屏做成 deeplink 广告，
     * 载入后自己跳抖音 / 淘宝，屏幕上根本没有「跳过」按钮可点。
     *
     * 对这类广告，找跳过键是白费力气，正确的动作是拦住这次跳转：
     *  - MIUI 安全中心先弹「A 想要打开 B，是否允许」→ 直接把「拒绝」点掉；
     *  - 系统没问、直接跳过去 → 立刻按一次返回，把人送回原应用。
     *
     * @return true 表示这条窗口事件已经被消费，不再进入后续扫描逻辑。
     */
    private fun handleDeeplink(pkg: String, cls: String?): Boolean {
        val now = SystemClock.uptimeMillis()

        if (pkg in DEEPLINK_HOSTS) {
            hostPkgAt = now
            hostPkgName = pkg
            return false
        }
        if (now - hostPkgAt > DEEPLINK_WINDOW_MS) return false
        if (now - deeplinkHandledAt < 4000L) return false
        val host = hostPkgName ?: return false

        if (pkg == "com.miui.securitycenter" && cls?.contains("ConfirmStartActivity") == true) {
            val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
            val deny = findTextByLabel(root, "拒绝") ?: findTextByLabel(root, "不允许")
            if (deny != null) {
                deeplinkHandledAt = now
                val ok = runCatching { deny.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    .getOrDefault(false)
                DebugLog.add("DL", "$host 的开屏要拉起别的应用，安全中心弹窗已点「拒绝」ok=$ok")
                return true
            }
            return false
        }

        // v1.24.13 R10：
        //   1) 排除表补上自家包 —— 原来只挡 com.littlesauce. 前缀，漏了 com.qingkong.* 四个
        //      自家包，从宿主跳回跳跳自己的设置页 / 靶子页会被当成广告跳转按返回。
        //   2) 用户刚点过（600ms 内）就不拦：点广告跳过去是用户自己的意思，
        //      这时候按返回等于把人从目标页拽回来，比广告本身更烦。
        if (pkg == packageName || pkg in OWN_PKGS ||
            pkg in SYSTEM_PKGS || pkg in launchers || pkg.startsWith("com.littlesauce.")
        ) return false
        if (now - lastUserTapAt < USER_TAP_GRACE_MS) {
            DebugLog.add("DL", "$host 的开屏跳到 $pkg，但 ${now - lastUserTapAt}ms 前刚有用户点击，放行")
            return false
        }

        deeplinkHandledAt = now
        performGlobalAction(GLOBAL_ACTION_BACK)
        DebugLog.add("DL", "$host 的开屏跳到 $pkg，已按返回拦下")
        return true
    }

    private fun findTextByLabel(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        val t = node.text?.toString()
        if (t != null && t.contains(label)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = findTextByLabel(child, label)
            if (hit != null) return hit
        }
        return null
    }

    private fun onWindowChanged(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: run {
            if (nullPkgCount++ == 0) {
                DebugLog.add("EVT", "窗口事件 packageName=null（同类后续不再记录）")
            }
            return
        }

        val cls = event.className?.toString()

        // 先处理「开屏广告自动拉起第三方」这一类：它不是点跳过，而是拦住跳转。
        if (handleDeeplink(pkg, cls)) return
        // v1.23.1：这里原先只认「当前这个变体自己的包名」，于是调试版会把正式版
        // 的界面当成别人的应用去扫 —— 真机日志里 `com.littlesauce.skipad.sell`
        // 被反复「进入」24 次，既费电又可能点掉我们自己界面上的按钮。
        // 现在八个变体（.sell / .dev / .online / .selldev …）一律当自己人。
        // v1.24.9：真实广告回放靶子也算自测页 —— 它铺的就是真机抓到的广告树，
        // 不豁免的话「自己人」判定会直接停扫，回放等于白铺。
        val isSelfTest = cls?.contains("AdTestActivity") == true ||
                cls?.contains("ReplayActivity") == true
        val selfPkg = pkg == packageName || pkg.startsWith("com.littlesauce.")
        if (selfPkg && !isSelfTest) {
            // 正在扫自己的靶子页时，HyperOS 会再抛一个 FrameLayout 窗口事件；
            // 正在扫自己的靶子页时，HyperOS 会再抛一个 FrameLayout 窗口事件；
            // 这时候不能 stopScan，否则靶子页的扫描会被自己打断。
            //
            // v1.20.1：这个豁免必须收窄到「靶子页刚开、同一轮扫描的头 600ms」。
            // 原来写成 `activePkg == packageName && scanning` 就 return，
            // 结果靶子页结束、回到跳跳主页时也被当成「同一类包装层事件」放过去了：
            // 扫描不停、sawBlankPage 不重置，最后在**跳跳自己的主页**上打盲点
            // （实测 BLIND (1339,395) 落在主页右上角，是真误点）。
            val selfTestBoot = activeClass?.contains("AdTestActivity") == true && scanning &&
                    SystemClock.uptimeMillis() - windowStartAt < 600L
            if (selfTestBoot) return
            flushDiag("切到跳跳自身")
            stopScan()
            activePkg = null
            activeClass = null
            deadline = 0L
            return
        }

        // 现场录制和扫描解耦：浏览器、黑名单应用也录，方便排查「为什么这个应用跳不过」
        maybeStartDiag(pkg, cls)

        // 系统壳窗口（状态栏下拉、音量条、通知横幅、MIUI 自己的浮层）随时会插进来。
        // 它们不是「用户离开了当前应用」，绝对不能在这里 stopScan —— 否则开屏广告
        // 跳到一半就被自己的扫描中断了（知乎就是这么漏的：3 秒时冒出个 systemui 窗口）。
        if (pkg in SYSTEM_PKGS) return

        // v1.24.0：输入法窗口也是「系统插进来的浮层」。
        // 真机日志里 `com.xiaomi.type / android.inputmethodservice.SoftInputWindow`
        // 会被当成一个新应用「进入」，从而把本轮扫描状态整体重置；
        // 更糟的是它常常是一片空白树，会命中「空白启动页」去盲点。
        if (cls?.contains("SoftInputWindow", true) == true ||
            cls?.contains("InputMethod", true) == true
        ) {
            return
        }

        if (pkg in IGNORED_PKGS || pkg in launchers) {
            // v1.21.2 真机踩到：MIUI 安全中心的**悬浮窗**（`securitycenter/.FloatingWindow`，
            // TYPE_SYSTEM_ALERT 那一类）会发一个 pkg=com.miui.securitycenter 的窗口事件。
            // 它盖在应用上面，但真正的前台窗口还是那个应用 —— 旧代码把它当成
            // 「用户离开了应用」，于是 stopScan() + activePkg=null，底下的开屏广告
            // 从此不再被扫，表现就是「这个应用偶尔跳不过」。
            // 判断依据不能只看事件包名，要看 active window 到底是谁。
            val realActive = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (realActive != null && activePkg != null && realActive == activePkg) {
                if (!overlayLogged) {
                    overlayLogged = true
                    DebugLog.add("EVT", "$pkg 是浮层（前台仍是 $realActive），继续扫")
                }
                return
            }
            // v1.23.1：realActive 为 null 说明系统正在切窗口（开屏刚起、Activity 还没挂上），
            // 这时候报上来的 personalassistant / 桌面事件并不代表用户真的走了。
            // 旧代码在这里直接 stopScan，结果刚进的广告页被永久放弃 —— 表现为「偶尔跳不过」。
            if (realActive == null) {
                // v1.24.11 R8：系统正在切窗口时读不到前台。以前这里只是安静 return，
                // 连「离开应用」都不记账 —— 用户「跳过成功那一瞬划回桌面」正好落在这个空档：
                // 桌面窗口事件到了、前台读不到，静默期没设，队列里那一下还能发出去。
                // 现在只要刚跳过广告，就按「可能已经离开」保守关一次闸（只设静默，不乱标命中）。
                val justSkipped = lastSkipAt > 0L &&
                        SystemClock.uptimeMillis() - lastSkipAt < POST_AD_LEAVE_GUARD_MS
                if (justSkipped && (page.pendingBlindAt > 0L || page.smartBlindNextAt > 0L)) {
                    DebugLog.add(
                        "GUARD",
                        "$pkg 是桌面/负一屏且读不到前台：按「可能离开」作废待发点击"
                    )
                    onLeftApp(SystemClock.uptimeMillis(), pkg)
                }
                return
            }
            if (activePkg != null) DebugLog.add("EVT", "离开应用到 $pkg")
            // v1.24.0：用户从广告页上滑回桌面时，我们那条「0.9 秒后补发」的盲点
            // 可能还挂在队列里 —— 一旦打出去，落点就是桌面图标 / 广告位原来的位置。
            // 用户实测的原话：「跳过成功时快速上滑回桌面，模拟点击直接点到了原本
            // 跳过按钮的位置」。所以「离开应用」不能只是安静地停扫，而是**立刻关闸**。
            onLeftApp(SystemClock.uptimeMillis(), pkg)
            stopScan()
            activePkg = null
            return
        }
        if (!isPkgEnabledChecked(pkg)) {
            DebugLog.add("EVT", "$pkg 在用户黑名单中，跳过")
            stopScan()
            return
        }

        // v1.21.2：`windowGaveUp` 也要能触发新一轮。
        // 真机压测抓到：同一个 Activity 里第二次出现广告（或者从后台切回来），
        // 包名和类名都没变，于是被当成「还是同一个窗口」，沿用上一轮的
        // 「已判定是应用主界面」状态 —— 新事件一到就立刻收工，
        // 广告 1 秒后才盖上来，永远等不到（日志：窗口事件后 115ms 就「停止扫描」）。
        // 重开次数限一下，避免某个持续刷窗口事件的页面把它变成死循环。
        val sameWindow = pkg == activePkg && (cls == null || cls == activeClass)
        // 以下两种情况都要重开一轮：
        //   ① 上一轮已经判定「这是应用主界面」放弃了 → 页面可能换了内容
        //   ② 上一轮的窗口时间已经用完（deadline 过了）→ 这其实是一个新窗口，
        //      只是包名和类名碰巧和上一个一样。不重开的话 windowStartAt 还是旧的，
        //      第一拍 `now - windowStartAt > guardMs` 立刻成立，114ms 就收工了
        //      （压测 revoke 段实测：窗口事件后 114ms「已是应用主界面，停止扫描」）。
        val now0 = SystemClock.uptimeMillis()
        val staleWindow = sameWindow && deadline > 0L && now0 > deadline
        // v1.21.18：模拟压测会把 7 个靶子（同一个 AdTestActivity 类名）连着跑一遍，
        // 真实使用里 `gaveUpRestarts < 2` 是防死循环的闸，但这条闸会让第 3 项之后就
        // 再也开不出新窗口（历史上「串行跑到第五项卡死」就是这么来的）。
        // 模拟模式下把上限放宽，正常识别路径完全不受影响。
        val restartCap = if (simulateMode) 64 else 2
        val reviveByGiveUp = sameWindow && (windowGaveUp || staleWindow) && gaveUpRestarts < restartCap
        val windowChanged = !sameWindow || reviveByGiveUp

        val prevPkg = activePkg

        if (windowChanged) {
            // 新的应用或同一应用里换了一个页面 → 重新开一轮扫描窗口。
            // 只按包名判断会漏掉「应用内二次跳转看到的插屏/开屏广告」。
            // 上一拍在桌面/系统界面 → 这次是「点图标冷启动」，开屏广告可能会晚到。
            //
            // v1.21.1：冷启动链延续。百度网盘真机是
            //   SplashAdActivity（225ms 就关）→ MainActivity → 约 3 秒后广告才渲染出「跳过 N」。
            // 原来这个交棒被当成「同应用换页」，窗口从 10 秒砍到 2.5 秒，
            // 跳过键还没出现就已经收工了（08:26 实测：命中=false 最高分=0）。
            // 现在：上一窗是冷启动来的、还没跳成功、且离冷启动不到 COLD_CHAIN_MS，
            // 就继续按冷启动的预算扫。
            val nowMs = SystemClock.uptimeMillis()
            val prevHit = page.hitOnce
            val prevClass = activeClass
            if (reviveByGiveUp) {
                gaveUpRestarts++
                DebugLog.add(
                    "SCAN",
                    "$pkg 同一窗口再次出现（第 ${gaveUpRestarts} 次，" +
                            if (staleWindow && !windowGaveUp) "上一轮窗口已过期）重开一轮"
                            else "上一轮已放弃）重开一轮"
                )
            } else {
                gaveUpRestarts = 0
            }
            val freshCold = pkg != prevPkg &&
                    (prevPkg == null || prevPkg in launchers || prevPkg in IGNORED_PKGS)
            val coldChain = pkg == prevPkg && coldStartWindow && !prevHit &&
                    coldChainUntil > 0L && nowMs <= coldChainUntil
            coldStartWindow = freshCold || coldChain
            // 链上后续窗口**不延长**截止时间：冷启动链总共只给 COLD_CHAIN_MS，
            // 否则一个不停换 Activity 的应用能被无限续期成一直扫 10 秒。
            coldChainUntil = when {
                freshCold -> nowMs + COLD_CHAIN_MS
                coldChain -> coldChainUntil
                else -> 0L
            }
            activePkg = pkg
            activeClass = cls
            // 刚跳过广告后的第一个窗口（通常是广告页 → 应用主页）：只扫 1.2 秒，
            // 否则会在已经进入的应用界面里继续按广告逻辑找「跳过」并误点。
            val justSkipped = pkg == lastSkipPkg && SystemClock.uptimeMillis() - lastSkipAt < 3000L
            // 同一应用内部换页面：只扫 2.5 秒。开屏广告只在「启动」或「刻意跳转」时出现，
            // 应用内翻页扫满 10 秒既费电又容易误点。
            // 注意这里要用「切换前的包名」：activePkg 上面刚被赋成 pkg，拿它比较永远相等，
            // 结果所有冷启动都只扫 2.5 秒（日志里一直是「窗口 2500ms」），晚到的广告等不到。
            val inApp = pkg == prevPkg
            val windowMs = when {
                // v1.23.2：刚跳完广告后收短窗口，是为了「点完就走、别在首页上乱扫」。
                // 但冷启动链上的第二个广告（压测里连续七项、真实场景里连开两个应用）
                // 会被这条规则压成 1.2 秒 —— 广告 3.5 秒才出，窗口 2.4 秒就关了，
                // 表现就是「第一下跳了，紧跟着那个跳不过」。
                justSkipped && !coldStartWindow -> POST_AD_WINDOW_MS
                // 冷启动链上的窗口一律不缩窗（包含最初的冷启动和随后的交棒）
                coldStartWindow -> Prefs.windowMs(this)
                inApp -> IN_APP_WINDOW_MS
                else -> Prefs.windowMs(this)
            }
            windowStartAt = SystemClock.uptimeMillis()
            deadline = windowStartAt + windowMs
            windowIsSelfFixture = pkg == packageName && cls?.contains("AdTest", true) == true
            // v1.24.1 防失控：这个应用最近连续跳过失败，正在冷静期 —— 整个窗口一次都不点，
            // 也不弹提示。用户此刻想要的是「自己操作」，不是再被我们抢一下。
            val guardRemain =
                if (simulateMode) 0L
                else maxOf(
                    RunawayGuard.blockedRemainMs(this, pkg, windowStartAt),
                    gate.yieldRemainMs(windowStartAt)
                )
            if (guardRemain > 0L) {
                page.hitOnce = true
                stopScan()
                val why = if (gate.isYielding(windowStartAt)) "用户正在自己操作" else "连续跳过失败"
                DebugLog.add(
                    "GUARD",
                    "$pkg $why，本轮一次都不点（还剩 ${guardRemain / 1000}s）"
                )
                // v1.24.3：冷静期原来是「完全静默」，用户只会觉得「怎么不跳了」。
                // 现在每个冷静期只播一次「还剩多少秒」，同一个应用不会反复弹。
                if (!gate.isYielding(windowStartAt)) {
                    val until = windowStartAt + guardRemain
                    if (calmNotifiedPkg != pkg || calmNotifiedUntil != until) {
                        calmNotifiedPkg = pkg
                        calmNotifiedUntil = until
                        showBubble(
                            getString(R.string.bubble_calm_short, (guardRemain / 1000L).toInt()),
                            R.drawable.ic_pause,
                            SkipTuning.BUBBLE_MS_CALM_REMAIN
                        )
                    }
                }
                return
            }
            if (coldChain) {
                DebugLog.add("SCAN", "$pkg 冷启动链延续（$prevClass → $cls），本轮仍扫 ${windowMs}ms")
            }
            if (justSkipped) DebugLog.add("SCAN", "$pkg 刚跳完广告，本轮只扫 ${windowMs}ms")
            // 换窗口 = 换了一屏：本屏的命中 / 盲点 / 视觉缓存结论全部作废。
            // 重置集合只在 [PageState.reset] 里维护一处，别再往这里加逐行赋值。
            page.reset()
            // v1.23.2：换窗口（换应用 / 新的广告 Activity）就是新的机会，
            // 不能带着上一个应用的动作冷却进来 —— 否则「刚跳完 A，B 的广告就点不动」。
            lastActionAt = 0L
            clickCooldownUntil = 0L
            deferredBubbleAt = 0L
            denseAppNow = false
            blindStoppedLogged = false
            sawAdContainer = false
            sawBlankPage = false
            blankBlindDone = false
            tickCount = 0
            nullRootCount = 0
            sawRoot = false
            maxScoreSeen = 0
            maxLabelSeen = ""
            maxIdSeen = ""
            maxTierSeen = ""
            windowGaveUp = false
            // v1.24.13 R10：换窗口 = 换了一屏，哨兵与唤醒配额一起作废。
            clearSentinelForNewWindow()
            clickBlockedLogged = false
            overlayLogged = false
            postAdSkipLogged = false
            hintShownThisWindow = false
            autoClicksThisWindow = 0
            autoTier = -1
            forceGesture = false
            verifyTried = false
            adShellNow = false
            adOverlayNow = false
            sawAdShell = false
            sawAdOverlay = false
            adShellContentNow = false
            scanning = false
            refreshScreenSize()
            learnedRule = if (!simulateMode && Prefs.learn(this)) Learned.get(this, pkg) else null
            startScanLoop(FIRST_TICK_DELAY_MS)
            scheduleSnapshots(pkg)
            learnedRule?.let {
                DebugLog.add("LEARN", "$pkg 有记忆规则 ${it.title()}，累计 ${it.hits} 次")
            }
            DebugLog.add(
                "EVT",
                "进入 $pkg（${appLabel(pkg)}）cls=$cls，窗口 ${windowMs}ms，阈值 ${Prefs.effectiveMinScore(this)}"
            )
        } else if (!scanning && SystemClock.uptimeMillis() < deadline) {
            startScanLoop(FIRST_TICK_DELAY_MS)
        } else if (now0 - windowStartAt > MAIN_PAGE_GUARD_MS) {
            // 同一个 Activity 又来了一次窗口事件，但上一轮的时间基准已经用完了。
            //
            // 压测 revoke 段必现：`am start` 拉起的是同一个 AdTestActivity，
            // 包名和类名都没变 → sameWindow=true，而上一轮既没「放弃」也没到 deadline，
            // 于是 windowChanged=false，windowStartAt 保持旧值。下一拍
            // `now - windowStartAt > guardMs` 立刻成立，30 毫秒就打出
            // 「已是应用主界面，停止扫描」——这一轮的广告根本没被扫到。
            //
            // 真实场景同理：应用内二次跳转（同一 Activity 换内容）也会踩到。
            // 所以时间基准已经过期时，把这一轮重新计时，而不是接着用旧的。
            windowStartAt = now0
            deadline = now0 + MAIN_PAGE_GUARD_MS
            windowGaveUp = false
            clearSentinelForNewWindow()
            tickCount = 0
            maxScoreSeen = 0
            // 同一个 Activity 换内容 = 新的一屏广告（应用内二次跳转、换素材都属于这种）。
            // 以前这里只重排了时间，`hitOnce` / 盲点计数还留着上一屏的结论，
            // 于是「上一屏用节点点中过 → 这一屏的盲点全部不发射」——
            // 压测里「浮层+读不到跳过键 / 空白启动页 / 点击穿透」三项连挂就是它。
            // 只要不是刚刚才跳成功（800ms 内），就把这一屏当成全新的来扫。
            if (!justSkippedRecently(now0)) {
                page.resetForNewPage()
                clickCooldownUntil = 0L
                DebugLog.add("SCAN", "$pkg 同页又收到窗口事件，窗口重新计时（当作新的一屏，盲点重新计数）")
            } else {
                DebugLog.add("SCAN", "$pkg 同页又收到窗口事件，窗口重新计时")
            }
            if (!scanning) startScanLoop(FIRST_TICK_DELAY_MS)
        }
    }

    private fun isPkgEnabledChecked(pkg: String): Boolean = Prefs.isPkgEnabled(this, pkg)

    /**
     * 窗口类名像不像广告页。
     *
     * 百度网盘：`com.baidu.netdisk.advertise.ui.SplashAdActivity`
     * 其它常见：`.splash.SplashActivity` / `xxx.InterstitialAdActivity`
     * 只认这几种强特征词，避免把 `MainActivity` 之类误判。
     */
    private fun classLooksLikeAd(cls: String?): Boolean {
        val c = cls?.lowercase(Locale.ROOT) ?: return false
        return c.contains("splashad") || c.contains("splash_ad") ||
                c.contains("advertise") || c.contains("interstitial") ||
                (c.contains("splash") && !c.contains("launcher"))
    }

    // ------------------------------------------------------------------ 扫描循环

    private fun startScanLoop(initialDelayMs: Long = 0L) {
        if (scanning) return
        scanning = true
        main.removeCallbacks(scanLoop)
        // 窗口刚切过来时先让过渡动画跑完：MIUI/HyperOS 的入场动画会把无障碍
        // 报出来的节点坐标整体缩放/平移，这一拍扫到的坐标点击必然落空。
        main.postDelayed(scanLoop, initialDelayMs)
    }

    private fun stopScan() {
        scanning = false
        main.removeCallbacks(scanLoop)
        // v1.24.13 R10：真停（离开应用 / 关闭服务 / 命中之后）连哨兵一起停。
        // 只有 :1577「判成主界面」那条路是「降频不熄火」，走的是 startSentinel()。
        clearSentinel()
    }

    // ---------------------------------------------------------------- 哨兵模式（v1.24.13 R10）

    /**
     * 收工后进入哨兵期：每 1200ms 低频看一眼，撑 30 秒。
     *
     * 为什么需要（R10 诊断 B）：后置插屏是「主界面铺开 3.5 秒后才挂上来的全屏浮层」。
     * tick() 判成应用主界面就 scanning=false + windowGaveUp=true，而 :807 的
     * CONTENT_CHANGED 唤醒又被 windowGaveUp 挡死 —— 浮层进树了也没人看，永远不点。
     * 这里改成降频而不是熄火：哨兵用同一个 tick() 做一次完整判定（含自定义规则），
     * 只是频率从 160ms 降到 1200ms，代价可以忽略。
     */
    private fun startSentinel(pkg: String?) {
        if (pkg == null) return
        val now = SystemClock.uptimeMillis()
        // 已经在哨兵期里就不重新计时：否则每一拍收工都把 30 秒续一遍，等于永不退出。
        if (sentinelUntil <= now) {
            sentinelUntil = now + SENTINEL_SPAN_MS
            sentinelTicks = 0
        }
        sentinelHot = false
        main.removeCallbacks(sentinelLoop)
        main.postDelayed(sentinelLoop, SENTINEL_INTERVAL_MS)
    }

    /** 结束哨兵期（换窗口 / 真停扫 / 命中后恢复扫描时调用）。 */
    private fun clearSentinel() {
        sentinelUntil = 0L
        sentinelHot = false
        sentinelTicks = 0
        main.removeCallbacks(sentinelLoop)
    }

    /** 换一屏 = 哨兵与唤醒配额全部作废。 */
    private fun clearSentinelForNewWindow() {
        clearSentinel()
        sentinelWakes = 0
        lastWakeAt = 0L
    }

    /**
     * 收工后重新开一轮扫描（:807 唤醒与哨兵命中共用）。
     *
     * 收工时 deadline 往往已经过去或即将过去，直接 startScanLoop() 会被
     * `started > deadline` 立刻结束，所以先续一段窗口预算。
     */
    private fun resumeAfterGiveUp(why: String) {
        val now = SystemClock.uptimeMillis()
        val p = activePkg ?: return
        clearSentinel()
        windowGaveUp = false
        scanning = false
        main.removeCallbacks(scanLoop)
        val need = now + SENTINEL_RESUME_MS
        if (deadline < need) deadline = need
        DebugLog.add("SCAN", "$p $why，重开扫描 ${SENTINEL_RESUME_MS}ms")
        startScanLoop(FIRST_TICK_DELAY_MS)
    }

    /**
     * 哨兵拍：低频看一眼，命中广告特征立刻回正常节奏。
     *
     * 注意这里**不碰 scanning**，也不跑 maybeAggressive / maybeSmartBlind ——
     * 那些是「确认在广告页上才动手」的兜底点击，在主界面上跑就是误点。
     * 哨兵只做一次判定：真出现跳过键，tick 内部的口径就会点掉它。
     */
    private val sentinelLoop = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val p = activePkg
            if (p == null || !windowGaveUp || now > sentinelUntil) {
                sentinelUntil = 0L
                return
            }
            if (!Prefs.enabled(this@SkipAdService) || !License.canWork(this@SkipAdService)) {
                sentinelUntil = 0L
                return
            }
            if (p != packageName && !Prefs.isPkgEnabled(this@SkipAdService, p)) {
                sentinelUntil = 0L
                return
            }
            sentinelTicks++
            sentinelHot = false
            runCatching { tick(now) }
                .onFailure { DebugLog.add("ERR", "sentinel tick: ${it.message}") }
            if (sentinelHot || page.hitOnce) {
                // 看到后置插屏（广告页 / 浮层 / 壳里有内容 / 跳过字样）→ 立刻回 160ms。
                DebugLog.add(
                    "SCAN",
                    "$p 哨兵第 ${sentinelTicks} 拍看到广告特征" +
                            if (page.hitOnce) "（已命中）" else "（回正常节奏）"
                )
                resumeAfterGiveUp("哨兵命中广告特征")
                return
            }
            if (now + SENTINEL_INTERVAL_MS > sentinelUntil) {
                DebugLog.add("SCAN", "$p 哨兵期结束（${sentinelTicks} 拍没等到后置广告）")
                sentinelUntil = 0L
                return
            }
            main.postDelayed(this, SENTINEL_INTERVAL_MS)
        }
    }

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!scanning) return
            val started = SystemClock.uptimeMillis()
            if (started > deadline) {
                scanning = false
                val p = activePkg
                if (p != null && !page.hitOnce && tickCount > 8 && page.sawAdPage) {
                    FailLog.record(
                        this@SkipAdService, p,
                        "判定为广告页但没命中（最高分 $maxScoreSeen「${maxLabelSeen.ifEmpty { "无候选" }}」）"
                    )
                    DebugLog.add("FAIL", "$p 判定为广告页仍未命中，已记录")
                    // 兜底：广告页一直没消失、窗口自己结束了（卡死的情况）。
                    // 正常 3~5 秒的广告走不到这里，它在广告消失那一刻就已经提示过了。
                    if (!page.hitOnce && !hintShownThisWindow &&
                        started - windowStartAt >= FEEDBACK_HINT_MIN_MS
                    ) {
                        hintShownThisWindow = true
                        runCatching { maybeHintFeedback(p) }
                            .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                    }
                }

                DebugLog.add(
                    "SCAN",
                    "窗口结束 pkg=$p 扫描${tickCount}次 命中=${page.hitOnce} 空root=$nullRootCount " +
                            "最高分=$maxScoreSeen「$maxLabelSeen」"
                )
                // v1.24.1 防失控：这一轮我们动过手、却全程没命中 → 记一次失败。
                // 攒到 3 次就让这个应用冷静 2 分钟（6 次 10 分钟、9 次 1 小时），
                // 期间一次都不点，免得用户在「跳过失败」的页面上被我们反复抢操作。
                if (p != null && !page.hitOnce && autoClicksThisWindow > 0 && !simulateMode &&
                    (p != packageName || windowIsSelfFixture)
                ) {
                    val (fails, cool) = RunawayGuard.recordFail(this@SkipAdService, p, started)
                    DebugLog.add(
                        "GUARD",
                        "$p 这一轮点了 ${autoClicksThisWindow} 次仍没跳过（第 ${fails} 次失败）" +
                                if (cool > 0L) "，冷静 ${cool / 1000}s" else ""
                    )
                    if (cool > 0L) {
                        // v1.24.3：状态一律走底部气泡（位置、样式与「成功跳过」完全一致），
                        // 不再用系统 Toast —— 系统 Toast 会贴在屏幕下方另一个高度上，
                        // 和气泡同时出现时看着像两条不一样的东西。
                        showBubble(
                            getString(R.string.bubble_calm, (cool / 60_000L).toInt()),
                            R.drawable.ic_pause,
                            SkipTuning.BUBBLE_MS_CALM
                        )
                    } else {
                        showBubble(
                            getString(R.string.bubble_fail, fails),
                            R.drawable.ic_pause,
                            SkipTuning.BUBBLE_MS_FAIL
                        )
                    }
                }
                flushDiag("窗口结束，命中=${page.hitOnce} 扫描${tickCount}次")
                return
            }
            runCatching { tick(started) }
                .onFailure { DebugLog.add("ERR", "tick: ${it.message}") }

            runCatching { maybeAggressive(started) }
            runCatching { maybeSmartBlind(started) }

            // 「这次没跳过去」的判定。
            //
            // 一开始我按「广告页停留超过 6 秒」来判 —— 那是错的：
            // 大部分开屏广告只有 3~5 秒，6 秒还没到，广告自己就播完消失了，
            // 提示永远等不来。
            //
            // 正确的信号是**广告在我们眼皮底下消失了，而我们一次都没点中**：
            //   · 本轮确实见过广告页 / 广告容器 / 广告壳内容
            //   · 这一拍广告特征已经没了（广告播完、或被关掉）
            //   · 全程 page.hitOnce 一直是 false（没点到跳过键）
            // 广告是 3 秒还是 10 秒都不影响这个判断。
            //
            // 另外要求扫过至少 6 拍（约 0.6 秒），避免页面刚切过来的抖动凑出假信号。
            // 注意：这里只能用 tick() 更新过的公开字段（adPageNow 是它内部的局部变量）
            val adGoneNow = !adContainerNow && !blankPageNow && !adShellContentNow &&
                    !adShellNow && !classLooksLikeAd(activeClass)
            if (!page.hitOnce && !hintShownThisWindow && page.sawAdPage && adGoneNow &&
                tickCount > 6 && (sawAdContainer || sawBlankPage || page.sawAdShellContent || sawAdShell)
            ) {
                hintShownThisWindow = true
                activePkg?.let { pkg ->
                    runCatching { maybeHintFeedback(pkg) }
                        .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                }
            }

            val spent = SystemClock.uptimeMillis() - started
            val interval = when {
                // 已经点过一下：剩下的时间只是等广告关掉，不必每 100ms 走一遍大树，
                // 树遍历本身就跑在主线程上，扫太密就是卡顿的直接来源。
                page.hitOnce -> 400L
                started - windowStartAt < FAST_PHASE_MS -> SCAN_INTERVAL_FAST_MS
                else -> SCAN_INTERVAL_MS
            }
            // v1.24.12 R9：按实测成本自动降频。
            // 固定 110/160ms 的间隔在「几百个节点」的开屏页上没问题（3~16ms），
            // 但知乎/淘宝首页这种一千多个节点的页面单拍要 70ms，主线程会被吃掉一半。
            // 这里保证「每拍至少歇够自己耗时的两倍」，占空比压到 1/3 以内；
            // 树小的时候这个下限远小于正常间隔，等于不生效。
            val costFloor = if (lastScanCostMs > 24L) lastScanCostMs * 3 else 0L
            main.postDelayed(this, maxOf(40L, interval - spent, costFloor))
        }
    }

    /** 带缓存的锚点表：屏幕尺寸不变就不重算。 */
    private fun anchorsCached(): List<FloatArray>? {
        val p = deviceProfile ?: return null
        if (anchorCache == null || anchorCacheW != p.screenW || anchorCacheH != p.screenH) {
            anchorCache = p.anchors()
            anchorCacheW = p.screenW
            anchorCacheH = p.screenH
        }
        return anchorCache
    }

    private fun tick(now: Long) {
        if (!Prefs.enabled(this)) {
            scanning = false
            return
        }
        // 第二道闸：每拍都要求「仍是可信安装」。签名缓存在 Integrity 里，这里只是读布尔，
        // 开销可以忽略；但足够挡住「连上之后再 patch 状态」这类操作。
        if (!trusted) {
            scanning = false
            return
        }
        tickCount++
        // 冷却期只封住「点击」，不再整拍跳过扫描。
        //
        // v1.21.4：原来是 `if (now < clickCooldownUntil) return`，整拍都不跑 ——
        // 于是冷却期内 adContainerNow / blankPageNow / adShellContentNow 全部停在
        // 点击前那一拍的值。盲点结算正是靠这几个标志判断「广告是不是已经没了」，
        // 拿到旧值就会以为广告还在，接着补第二发 —— 而那时应用主界面已经露出来了，
        // 第二发就点在主界面右上角（用户反馈：跳过之后紧接着点开了「我的」）。
        // 现在冷却期照样扫、照样更新状态，只是不派发点击。
        val cooling = now < clickCooldownUntil

        // 开屏广告不一定是活动窗口：摇一摇 / 插屏 / 开屏悬浮层都在独立窗口里。
        // 所以要把所有可交互窗口的根节点都扫一遍。
        val roots = collectRoots()
        if (roots.isEmpty()) {
            nullRootCount++
            if (nullRootCount == 5) {
                DebugLog.add("SCAN", "连续 5 次拿不到任何窗口根节点（系统拒绝提供内容）")
            }
            return
        }
        if (!sawRoot) {
            sawRoot = true
            DebugLog.add(
                "SCAN",
                "首次拿到窗口树：${roots.size} 个窗口，active=${roots[0].packageName}"
            )
        }

        val pkg = activePkg ?: return
        // 每拍都量一次屏幕尺寸。
        //
        // v1.21.2 真机踩到：原来只在 onConfigurationChanged 里刷新，
        // 而旋转/改分辨率时并不保证有配置事件送到无障碍服务 —— 结果 screenW/H
        // 一直是上一次的旧值（屏幕已经回到 1440×3200，服务还算着 3200×1440），
        // 整组盲点坐标和角落判定全部建在过期尺寸上。
        // getRealSize 一次调用很便宜，按 110ms 的节拍做完全无压力。
        refreshScreenSize()
        roots.firstOrNull()?.let { calibrateFromRoot(it) }

        // 机型配置必须跟着实时屏幕尺寸走。
        //
        // v1.21.2 真机踩到：`DeviceProfile` 只在 onServiceConnected / onConfigurationChanged
        // 时更新，而配置变化事件可能比尺寸真正生效更早到达 —— 于是 profile 里还是旧屏高，
        // 而 `anchors()` 是按 profile 算的：改分辨率 / 旋转之后整组盲点位置全错
        // （压力测试：改分辨率那一轮 3 发全打在广告本体上）。
        // 这里每拍对一次，不一致就重新实测。
        deviceProfile?.let { p ->
            if (p.screenW != screenW || p.screenH != screenH) {
                deviceProfile = DeviceProfile.ensure(this)
                DebugLog.add(
                    "CFG",
                    "机型配置跟随屏幕更新 -> ${screenW}x$screenH" +
                            " 内容区${deviceProfile?.contentRect()?.height() ?: 0}"
                )
            }
        }

        val minScore = autoThreshold(now)

        var best: Detector.Candidate? = null
        var bestResult: Detector.ScanResult? = null
        var totalVisited = 0
        var adContainerSeen = false
        var blankSeen = false
        var adLabelSeen = false
        var skipWordSeen = false
        var anyTimeout = false
        var dupSeen = 0
        var shellSeen = false
        var overlaySeen = false
        var shellContentSeen = false
        var shellEmptySeen = false
        var maxInteractive = 0

        val looseGeo = autoTier >= 2
        val lId = learnedRule?.idName
        val lLabel = learnedRule?.label
        val topInset = deviceProfile?.topInset ?: 0
        val bottomInset = deviceProfile?.bottomInset ?: 0
        val scanT0 = SystemClock.uptimeMillis()
        for (root in roots) {
            val res = runCatching {
                Detector.scan(
                    root, screenW, screenH, minScore, SCAN_BUDGET_MS, pkg, looseGeo, lId, lLabel,
                    topInset, bottomInset
                )
            }.getOrElse {
                Detector.ScanResult(null, emptyList(), 0, 0L, false, false, "")
            }
            scanVisitedTotal += res.visited
            totalVisited += res.visited
            if (res.adContainer) adContainerSeen = true
            if (res.blankPage) blankSeen = true
            if (res.adLabel) adLabelSeen = true
            if (res.skipWord) skipWordSeen = true
            if (res.timedOut) anyTimeout = true
            dupSeen += res.duplicated
            if (res.adShell) shellSeen = true
            if (res.adOverlay) overlaySeen = true
            if (res.adShellContent) shellContentSeen = true
            if (res.adShellEmpty) shellEmptySeen = true
            if (res.interactive > maxInteractive) maxInteractive = res.interactive
            if (res.top.isNotEmpty()) {
                val curBest = bestResult?.top?.firstOrNull()?.score ?: -1
                if (res.top[0].score > curBest) bestResult = res
            }
            val b = res.best
            if (b != null && (best == null || b.score > best.score)) best = b
            // 已经拿到文本级强命中就别再扫其它窗口了，省下的时间用来点
            if (b != null && b.tier == Detector.Tier.STRONG && !b.learned && b.score >= 100) break
        }

        val scanCost = SystemClock.uptimeMillis() - scanT0
        scanCostTotal += scanCost
        lastScanCostMs = scanCost
        scanPassTotal++
        if (tickCount % 20 == 0 && scanPassTotal > 0) {
            val avg = scanCostTotal.toFloat() / scanPassTotal
            DebugLog.add(
                "PERF",
                "单拍遍历 ${"%.1f".format(avg)}ms｜累计${scanPassTotal}拍｜节点均值${
                    if (scanPassTotal > 0) scanVisitedTotal / scanPassTotal else 0
                }｜窗口${roots.size}｜本拍节点$totalVisited"
            )
            scanCostTotal = 0L
            scanPassTotal = 0
            scanVisitedTotal = 0
        }

        // 排查用：一拍都没找到候选时，把这一拍的规模打出来（判断是「没节点」还是「节点没被认」）
        if (bestResult == null && tickCount % 12 == 0) {
            DebugLog.add(
                "DBG",
                "第${tickCount}拍：窗口=${roots.size} 节点=$totalVisited 超时=$anyTimeout 折叠=$dupSeen " +
                        "壳=$adContainerSeen 壳内容=$shellContentSeen 壳空这次=$shellEmptySeen " +
                        "壳空累计=${page.sawAdShellEmpty} 冷启=$coldStartWindow 盲点=${page.smartBlindCount} " +
                        "空页=$blankSeen 广告字样=$adLabelSeen " +
                        "跳过字样=$skipWordSeen 可交互=$maxInteractive"
            )
        }

        if (bestResult != null) {
            val t = bestResult.top[0]
            if (t.score > maxScoreSeen) {
                maxScoreSeen = t.score
                maxLabelSeen = t.label
                maxIdSeen = t.idName
                maxTierSeen = t.tier.name
            }
            if (tickCount <= 2 || tickCount % 15 == 1) {
                DebugLog.add(
                    "HIT",
                    "最高分 ${t.score}/$minScore 「${t.label}」 id=${t.idName.ifEmpty { "—" }}" +
                            if (t.learned) "（记忆规则）" else ""
                )
            }
        }

        if (bestResult?.adPage == true) page.sawAdPage = true
        lastScanVisited = bestResult?.visited ?: 0
        if (adContainerSeen) sawAdContainer = true
        if (blankSeen) sawBlankPage = true
        adContainerNow = adContainerSeen
        blankPageNow = blankSeen
        page.adLabelNow = adLabelSeen
        page.skipWordNow = skipWordSeen
        adShellNow = shellSeen
        adOverlayNow = overlaySeen
        adShellContentNow = shellContentSeen
        if (shellContentSeen) page.sawAdShellContent = true
        if (shellEmptySeen) page.sawAdShellEmpty = true
        if (shellSeen) sawAdShell = true
        if (overlaySeen) sawAdOverlay = true
        // 广告真的在加载：同一轮里先见到壳是空的、之后壳里才有内容。
        // 只有这种「先空后有内容」才敢当作广告在显示；常驻/preload 的空壳不算。
        val shellLoadingNow = shellContentSeen && page.sawAdShellEmpty

        // 广告壳在加载 → 把本轮扫描窗口兜到至少 7 秒。
        //
        // v1.21.2 真机压测抓到：应用内换页的窗口预算只有 2.5 秒，
        // 而浮层广告可能 1.7 秒才盖上来、跳过键 3.5 秒才需要兜底 ——
        // 窗口到点先停了，兜底那一发永远等不到（日志里广告 1.75s 出现、扫描已经收工）。
        // 只在「确认广告壳在加载」时才延长，不会让普通页面多扫。
        if (shellLoadingNow || shellContentSeen) {
            val need = windowStartAt + SHELL_BLIND_DEADLINE_MS
            if (deadline < need) deadline = need
        }

        // 「这一拍照样像不像广告页」——注意全部用**本拍**信号，不能用累积的 page.sawAdPage，
        // 否则广告页关掉、同窗口里换成应用主界面之后，仍然会按广告逻辑点。
        // 广告活动窗口（SplashAdActivity / xxx.advertise.xxx）：类名本身就是硬证据。
        val classAd = classLooksLikeAd(activeClass)
        val adPageNow = bestResult?.adPage == true
        // 应用主界面：一堆可点控件，且没有任何广告特征。
        // 注意要把「浮层广告壳」和「广告活动窗口」排除掉：百度网盘的开屏浮层
        // 就盖在首页之上，整棵树里照样有首页那十几个可点控件。
        // 「页面上明确写着广告，而且这一拍确实找到跳过类候选 / 跳过字样」——
        // 这是强证据，不该再被"可交互数多"挡死。
        // 百度网盘就是被这条挡死的：浮层广告盖在首页上，可交互 13~17 个，
        // 即使看到「广告」+「跳过 5」也判成"应用主界面"。
        val adEvidence = page.adLabelNow && (page.skipWordNow || best != null)
        val denseAppUi = maxInteractive >= 10 &&
                !adContainerNow && !adOverlayNow && !classAd && !adEvidence && !shellLoadingNow
        denseAppNow = denseAppUi

        // 哨兵期的热信号（v1.24.13 R10）：后置插屏只要露出任何一条特征，
        // 下一拍立刻回正常节奏。这里刻意把「跳过字样」也算进来 ——
        // 有些插屏没有广告标识、也没有广告壳，只有一个「跳过 3」。
        if (sentinelUntil > 0L &&
            (adPageNow || adOverlayNow || adShellContentNow || adContainerNow ||
                    page.skipWordNow || classAd)
        ) {
            sentinelHot = true
        }

        if (page.sawAdPage || adContainerNow || adOverlayNow) {
            captureAdTree(
                roots,
                "pkg=$pkg adPage=${page.sawAdPage} container=$adContainerNow " +
                        "best=${best?.let { "${it.tier} ${it.score}「${it.label}」" } ?: "无"} " +
                        "盲点=${page.smartBlindCount}"
            )
        }

        // 已经确定进的是应用主界面（一堆可点控件、没有任何广告特征）→ 立刻收工，
        // 别再扫、更别再点。几乎所有「已经进应用了还在跳广告」都是这里漏掉的。
        //
        // v1.19.0：收工时间按场景分档。冷启动后 1~3 秒才盖广告浮层的应用
        // （百度网盘）如果按 1.2 秒收工，等于在广告出现之前就放弃了。
        val guardMs = when {
            classAd -> Long.MAX_VALUE                 // 广告 Activity 里不收工
            adOverlayNow -> Long.MAX_VALUE            // 已经看到浮层广告，等跳过键
            adShellContentNow -> Long.MAX_VALUE       // 广告壳里有内容 = 广告在显示，等跳过键
            adShellNow -> SHELL_GUARD_MS
            coldStartWindow -> COLD_START_GUARD_MS
            else -> MAIN_PAGE_GUARD_MS
        }
        // R7：冷启动链窗口内**绝不**因为「像主界面」收工。
        // 真机与夹具都证实：开屏首页先铺开（网盘 52 可点、抖音 21 可点），
        // 浮层广告和跳过键 3~4 秒后才进树；原来 3.2 秒就收工，跳过键出现时已经没人扫了。
        // 冷启动窗（COLD_CHAIN_MS=5000）内继续扫，窗过了再按主界面收工。
        if (!page.hitOnce && denseAppUi && !coldStartWindow && now - windowStartAt > guardMs) {
            // 哨兵期内每拍都会走到这里（哨兵本身就是在调 tick）。已经在哨兵期就别再打一遍
            // 日志、也别重新 arm —— 否则真机日志变成每 1.2 秒一条「进入哨兵期」的噪声，
            // 而且每次 removeCallbacks+postDelayed 会把哨兵节拍重置，掩盖真实间隔。
            if (sentinelUntil <= now) {
                DebugLog.add("SCAN", "$pkg 已是应用主界面（可交互 $maxInteractive），停止扫描，进入哨兵期")
                scanning = false
                main.removeCallbacks(scanLoop)
                windowGaveUp = true
                // v1.24.13 R10：不再彻底熄火。后置插屏（主界面 3.5 秒后挂上来的全屏浮层）
                // 就靠这段低频哨兵抓；看到广告特征会立刻回 160ms。
                startSentinel(pkg)
            }
            return
        }

        // 盲点后「真的换页了」才算这一发有效。
        //
        // v1.20.0 收紧：旧逻辑只要容器/空白页消失就记一条「第 N 发有效」。
        // 真机踩过：迅雷的广告浮层到点自己消失（窗口没换），我们把自己点的
        // 那一下记成了有效 —— 而实际落点 y=390 在跳过键（196~315）下面，
        // 于是下次永远从这个**错**的锚点开始，四发全打在空气上。
        // 现在只认「activity/类名真的换了」这一个信号，并记住那一下的具体坐标。
        //
        // v1.21.1：还要求「换页发生在同一个应用里」。
        // 实测（08:39 splashblind 靶子）：靶子页自己关掉、回落到上一个应用，
        // 类名也变了，于是把一发盲点记到了**上一个应用**头上
        // （日志「com.baidu.netdisk 盲点起效 … 已记住这个点」）。
        // 那是我们自己的靶子页退出，跟刚才那一下点击没关系，记进去就是脏数据。
        if (page.pendingBlindAt > 0 && now - page.pendingBlindAt < 3200) {
            val p = activePkg
            val sameApp = p != null && p == page.blindPkgAtFire
            val pageChanged = sameApp && activeClass != page.blindClassAtFire
            // 「广告特征整个没了」也算这一发起效 —— 而且它比 pageChanged 出现得更早。
            //
            // 真机反馈的场景：跳过键在右上角，第一发点中了，广告关掉、应用主界面露出来，
            // 但那一拍的无障碍树还没刷新（或者应用首页常驻 fl_splash_container 这类壳，
            // 整页判定仍然是「广告容器」），于是第二发又打出去，正好点在主界面右上角的
            // 「我的 / 消息 / 扫一扫」上 —— 用户看到的就是「跳过了，但紧接着又点开了个页面」。
            // 三条广告特征同时消失，说明广告确实已经关掉了，立刻收手。
            val adGone = !adContainerNow && !blankPageNow && !adShellContentNow

            if (pageChanged || (adGone && now - page.pendingBlindAt > 150)) {
                // 「页面真的换了」= 我们这一发确实打中了 → 才敢记学习。
                //
                // 「广告特征消失」不能当命中证据：广告自己播完（3~5 秒）时特征也会消失，
                // 而我们那一发可能压根没点中跳过键。以前两种情况都记进 BlindMemory，
                // 结果就是记下一个**错**的位置，下次从错的地方开始打。
                // 现在只在 pageChanged 时记，adGone 只用来停手和给用户一句提示。
                val certainHit = pageChanged
                // v1.23.1：广告在点击后 1.6 秒内整块消失，就算「大概率命中」。
                // 以前只认 pageChanged，于是「跳过键点中了，但这个应用的开屏页是同一个
                // Activity 里换的布局」全被判成没跳过 —— 用户看到的是「已经跳过了，
                // 还提示跳过失败」。这种一律给成功提示，但不记学习（位置未必对）。
                val probableHit = !certainHit && adGone && now - page.pendingBlindAt <= 1600
                if (certainHit && page.blindFireX >= 0f && screenW > 0 && screenH > 0) {
                    p?.let {
                        BlindMemory.record(
                            this, it, page.blindFireIdx,
                            page.blindFireX / screenW, page.blindFireY / screenH
                        )
                    }
                }
                DebugLog.add(
                    "BLIND",
                    "${p ?: "?"} 盲点结束（第${page.blindFireIdx + 1}发 ${page.blindFireX.toInt()},${page.blindFireY.toInt()}）" +
                            if (certainHit) "，页面已切换（记为命中）"
                            else if (probableHit) "，广告已消失（按命中处理，不记位置）"
                            else "，广告已消失（不确定是否点中）"
                )
                diagEvent("盲点第${page.blindFireIdx + 1}发结束，停止补发")
                page.pendingBlindAt = 0L
                // 不管中没中都要收工：这是「跳过之后又误点」最关键的一道闸。
                // 不置 page.hitOnce 的话，盲点还会按 0.9/1.1s 的节拍继续补发。
                page.hitOnce = true
                if (certainHit || probableHit) {
                    // v1.24.6：本机成功率统计（写进 SharedPreferences，不联网）。
                    Stats.noteHit(this, now)
                    // 明确命中弹「成功跳过」；广告整块消失但页面类名没变的，
                    // 也按成功处理（v1.23.1），只是不记学习。
                    if (Prefs.toast(this)) showSkipBubble()
                    // 跳成功一次，就把这个应用的失败账清零（防失控的重置条件）。
                    p?.let { RunawayGuard.recordHit(this, it) }
                } else if (!hintShownThisWindow) {
                    // 广告消失了、也没有任何点击落在广告上 —— 大概率是广告自己播完。
                    // 这正好是用户想反馈的时刻，轻提一句。
                    hintShownThisWindow = true
                    p?.let { pkg ->
                        runCatching { maybeHintFeedback(pkg) }
                            .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                    }
                }
                // 还要跨窗口生效：广告若是独立 Activity，关掉时会来一个窗口事件，
                // 而 onWindowChanged 里会把 page.hitOnce / page.smartBlindCount 全部重置 ——
                // 那一重置就会原地再打一发，正好落在刚露出来的应用界面上。
                // 记下「刚跳过」，让接下来这个窗口彻底不许盲点（见 maybeSmartBlind 开头）。
                if (p != null) {
                    lastSkipPkg = p
                    lastSkipAt = now
                }
                val tail = now + 400L
                if (tail < deadline) deadline = tail
            } else if (!adContainerNow && !blankPageNow && now - page.pendingBlindAt > 900) {
                // 广告没了但页面没换：可能只是广告放完了，不记学习，也不继续打点
                page.pendingBlindAt = 0L
            }
        }

        lastScanNote = buildString {
            append(if (bestResult?.adPage == true) "广告页" else "非广告页")
            append(" 阈值=").append(minScore)
            append(" 候选=").append(bestResult?.top?.size ?: 0)
            append(" 越界=").append(bestResult?.offscreen ?: 0)
            best?.let { b ->
                append(" 最佳=").append(b.tier).append(' ').append(b.score)
                append("「").append(b.label).append("」")
                if (b.idName.isNotEmpty()) append(" id=").append(b.idName)
            }
        }

        if (bestResult != null || tickCount == 10) {
            snapshotPkg = pkg
            snapshotAt = now
            snapshotText = buildSnapshotText(
                pkg,
                bestResult ?: Detector.ScanResult(null, emptyList(), totalVisited, 0L, false, false, "")
            )
        }

        // 低分命中的延后确认：广告在这一拍已经不在（或窗口已换），才补弹提示。
        if (deferredBubbleAt > 0L && now >= deferredBubbleAt) {
            deferredBubbleAt = 0L
            val adStillHere = adContainerNow || (activePkg == clickPkgAt && activeClass == clickClassAt)
            if (!adStillHere) {
                if (Prefs.toast(this)) showSkipBubble()
            } else {
                DebugLog.add("BUBBLE", "确认失败：广告仍在，不提示")
            }
        }

        // 自动化验证：点完 900ms 后如果同样的按钮还在，说明无障碍点击没生效，
        // 自动改走坐标手势再试一次，不需要用户手动开关。
        if (page.pendingVerifyAt > 0 && now >= page.pendingVerifyAt) {
            page.pendingVerifyAt = 0L
            // 页面已经换了就别再补第二下：日志里那记 50ms 后的补发手势，
            // 落点正好是刚露出来的应用主界面右上角。
            val sameWindow = activePkg == clickPkgAt && activeClass == clickClassAt
            val stillThere = sameWindow && best != null && page.lastLabel != null && best.label == page.lastLabel
            if (stillThere && !verifyTried) {
                verifyTried = true
                forceGesture = true
                clickCooldownUntil = 0L
                page.lastHitSig = null
                DebugLog.add("VERIFY", "「${page.lastLabel}」点击后仍在，自动改用手势重试")
            }
        }

        val hit = best ?: return

        // 冷却期内不点：刚点完的那一下可能正在把界面切走，
        // 这时候再点同一个位置，落到的往往是新露出来的应用控件。
        if (cooling) return

        // 同一支广告只允许「动一次手」：盲点打完 0.9 秒内、或刚点完一下，
        // 都不许再补语义点击（真机日志里盲点后 0.7 秒又点了一次「跳过」）。
        if (now - lastActionAt < ACTION_MUTEX_MS) return

        // 最后一道闸：只允许在「真的像广告页」的界面上点击。
        //   - 广告页判定 / 广告容器 / 空白启动页 → 放行
        //   - 广告壳里「先空后有内容」= 广告正在加载 → 放行（v1.21.1：
        //     百度网盘的跳过键挂在广告壳**外面**，insideAdShell 认不出来，
        //     整页又因为首页那堆控件被判成应用主界面，于是永远点不下去）
        //   - 只有「广告字样 / 跳过字样」时，还要求页面不是那种一堆控件的应用主界面
        val allowClick = adPageNow || adContainerNow || blankPageNow ||
                adOverlayNow || classAd || shellLoadingNow ||
                ((page.adLabelNow || page.skipWordNow) && !denseAppUi)
        if (!allowClick) {
            if (!clickBlockedLogged) {
                clickBlockedLogged = true
                DebugLog.add(
                    "SCAN",
                    "$pkg 页面不像广告（可交互 $maxInteractive 广告字样=${page.adLabelNow} 跳过字样=${page.skipWordNow}），跳过点击"
                )
            }
            return
        }

        // 窗口入场动画期间节点 bounds 会整体缩放（实测 1440 宽报成 753~776），
        // 语义点击不受影响，但坐标兜底会点到空气。非可点击控件先等窗口稳定再点。
        if (now - windowStartAt < STABLE_WINDOW_MS && !canClickNode(hit.node)) {
            return
        }

        val sig = "$pkg|${hit.rect.left},${hit.rect.top},${hit.rect.right},${hit.rect.bottom}|${hit.label}"
        if (sig == page.lastHitSig && now - page.lastHitAt < SAME_TARGET_GUARD_MS) return

        // 记忆规则是「这个包里有个叫跳过的按钮」，可它可能出现在设置页、弹窗、
        // 甚至底栏（真机日志 19:00 那次就点在 y=3064 的「skip」上）。
        // 开屏跳过键永远在屏幕上半部，所以：记忆规则 + 命中点在下半屏 + 这一页不是广告页 → 不点。
        if (hit.learned && hit.rect.top > screenH * 0.45f && !adPageNow) {
            DebugLog.add(
                "SKIP",
                "记忆规则命中在屏幕下半部（y=${hit.rect.top}），不像开屏跳过键，放弃"
            )
            return
        }

        // 同一落点冷却（v1.24.6，树点路径）。
        //
        // 真机（迅雷 09:08）：盲点在 (1258,280) 把广告打掉之后 0.9 秒，树里那条「跳过 5」还没随窗口回收，
        // 记忆规则照着同一块区域又点了一次 —— 这一下落在刚露出来的主界面右上角上，弹出「退出迅雷？」。
        // 树点是 performAction 走的，不经坐标手势，所以这里按 rect 中心再拦一道。
        val hx = (hit.rect.left + hit.rect.right) / 2f
        val hy = (hit.rect.top + hit.rect.bottom) / 2f
        if (page.lastTapAt > 0L && SystemClock.uptimeMillis() - page.lastTapAt < SAME_SPOT_MS &&
            abs(hx - page.lastTapX) < screenW * SAME_SPOT_RATIO &&
            abs(hy - page.lastTapY) < screenW * SAME_SPOT_RATIO
        ) {
            DebugLog.add(
                "SKIP",
                "同一落点 ${SystemClock.uptimeMillis() - page.lastTapAt}ms 内（上一次 (${page.lastTapX.toInt()}, ${page.lastTapY.toInt()})），" +
                        "这次「${hit.label}」在 (${hx.toInt()}, ${hy.toInt()}) 不再点"
            )
            return
        }

        val ok = clickCandidate(hit)
        if (ok) {
            page.lastTapX = hx
            page.lastTapY = hy
            page.lastTapAt = now
            lastSkipPkg = pkg
            lastSkipAt = now
            diagEvent(
                "点击「${hit.label}」score=${hit.score} tier=${hit.tier} " +
                        "rect=[${hit.rect.left},${hit.rect.top},${hit.rect.right},${hit.rect.bottom}]"
            )
            page.hitOnce = true
            page.lastHitSig = sig
            page.lastHitAt = now
            page.lastLabel = hit.label
            lastActionAt = now
            clickPkgAt = activePkg ?: ""
            clickClassAt = activeClass ?: ""
            page.pendingVerifyAt = now + 900L
            clickCooldownUntil = SystemClock.uptimeMillis() + CLICK_COOLDOWN_MS
            // 命中后 1 秒内收工：避免广告跳过后继续在主界面上扫，误点角落按钮
            val tail = now + 1000L
            if (tail < deadline) deadline = tail
            DebugLog.add(
                "CLICK",
                "已点击 pkg=$pkg 分数=${hit.score} 文案=「${hit.label}」 " +
                        (if (hit.learned) "记忆规则 " else "") +
                        "rect=[${hit.rect.left},${hit.rect.top},${hit.rect.right},${hit.rect.bottom}] 屏幕=${screenW}x$screenH"
            )
            if (Prefs.learn(this)) scheduleLearn(pkg, hit)
            if (Prefs.toast(this)) {
                // 高置信命中（强证据 / 记忆规则）立刻弹；低分命中先压 600ms，
                // 等 tick 里确认「广告真的走了」再弹 —— 否则会出现
                // 「提示成功，但广告还在」这种最伤信任的错位。
                val confident = hit.learned || hit.score >= 80
                if (confident) {
                    showSkipBubble()
                } else {
                    deferredBubbleAt = now + 600L
                    DebugLog.add("BUBBLE", "低分命中（${hit.score}），等确认后再提示")
                }
            }
        } else {
            diagEvent("点击失败「${hit.label}」score=${hit.score}")
            FailLog.record(this, pkg, "跳过按钮点不动")
            DebugLog.add("CLICK", "点击失败（既不可无障碍点击，也没有手势权限）")
        }
    }

    /**
     * 点击之后 1.2 秒回头看：按钮真的消失了才算「这条规则有效」。
     *
     * 不校验就会把误点、点不动、点了没反应的情况一起学成永久规则，
     * 以后每次进这个应用都第一时间去点那个错误的位置——比不学习更糟。
     */
    private fun scheduleLearn(pkg: String, cand: Detector.Candidate) {
        if (cand.idName.isEmpty() && cand.label.isEmpty()) return
        // 只学「本来就有语义证据」的命中：弱证据（裸数字 / ×）本来就要靠广告页判定兜着，
        // 学成规则之后会在主界面上乱点（自测页 bare 用例踩过这个坑）。
        // 另外，label 等于 id 说明这个候选只有 viewId、没有任何文案，
        // 这种纯猜测学进去最危险（真机踩到：银行类应用的 tv_skip 被学成规则反复点）。
        if (cand.label == cand.idName) {
            DebugLog.add("LEARN", "只有 viewId 没有文案，不记入记忆（id=${cand.idName}）")
            return
        }
        if (cand.tier == Detector.Tier.WEAK) {
            DebugLog.add("LEARN", "弱证据命中不记入记忆")
            return
        }
        if (cand.idName.isEmpty() && !looksLikeSkipLabel(cand.label)) {
            DebugLog.add("LEARN", "文案「${cand.label}」不像跳过键，不记入记忆")
            return
        }
        val relX = if (screenW > 0) cand.rect.centerX().toFloat() / screenW else -1f
        val relY = if (screenH > 0) cand.rect.centerY().toFloat() / screenH else -1f
        val idName = cand.idName
        val label = cand.label
        val node = cand.node
        // 判断「广告页真的走了没有」不能只看节点：升级版的窗口里，已经 detach 的
        // 节点 refresh() 之后照样可能报 visible=true。所以同时看窗口有没有换。
        val pkgAtClick = pkg
        val classAtClick = activeClass
        val token = ++learnToken

        main.postDelayed({
            if (token != learnToken) return@postDelayed
            val stillThere = runCatching {
                node.refresh() && node.isVisibleToUser
            }.getOrDefault(false)
            val pageChanged = activePkg != pkgAtClick || activeClass != classAtClick
            if (stillThere && !pageChanged) {
                DebugLog.add("LEARN", "「$label」点击后仍在，本次不记入记忆")
                // v1.21.18：已经学到过的规则这次没点动 —— 扣一次分。
                // 累计 3 次就删掉，别让一条被证明不可靠的规则继续享受
                // 「不看位置、不等广告页、第一拍直接点」的待遇。
                val dropped = Learned.penalize(this, pkg, idName, label)
                if (dropped) {
                    learnedRule = if (simulateMode) null else Learned.get(this, pkg)
                    DebugLog.add("LEARN", "「$label」连续没点动，这条记忆已删除")
                    diagEvent("复查 1.2s：按钮仍在，这条记忆已删除（累计失败 3 次）")
                } else {
                    diagEvent("复查 1.2s：按钮仍在（点击可能没生效），已扣分")
                }
                return@postDelayed
            }
            // 自己的模拟靶子不记：靶子长得和真广告一样，但记下来毫无意义，
            // 还会污染后面的判定（盲点从靶子记下的位置开始打）。
            // 这里在开会话前就拦掉，连"已记住"的日志都不该出现。
            if (isSelfPackage(this, pkg)) {
                diagEvent("复查 1.2s：自身模拟页，不记入记忆")
                return@postDelayed
            }
            Learned.record(this, pkg, idName, label, relX, relY)
            learnedRule = if (simulateMode) null else Learned.get(this, pkg)
            diagEvent("复查 1.2s：按钮已消失，记入记忆（累计 ${learnedRule?.hits ?: 1} 次）")
            DebugLog.add(
                "LEARN",
                "已记住 $pkg 的 ${learnedRule?.title() ?: label}，累计 ${learnedRule?.hits ?: 1} 次"
            )
        }, LEARN_VERIFY_MS)
    }

    /** 收集活动窗口 + 所有可交互窗口的根节点，跳过系统壳窗口。 */
    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(4)
        val active = try {
            rootInActiveWindow
        } catch (t: Throwable) {
            null
        }
        val activeWindowId = try {
            active?.windowId ?: -1
        } catch (t: Throwable) {
            -1
        }
        if (active != null && isUsableRoot(active)) out.add(active)

        runCatching {
            windows?.forEach { win ->
                if (win == null) return@forEach
                if (win.id == activeWindowId) return@forEach
                val r = try {
                    win.root
                } catch (t: Throwable) {
                    null
                } ?: return@forEach
                if (!isUsableRoot(r)) return@forEach
                if (out.none { it == r }) out.add(r)
            }
        }
        return out
    }

    /** 状态栏 / 系统 UI 的窗口里全是电量、信号格这类数字，绝不能当成跳过按钮。 */
    private fun isUsableRoot(node: AccessibilityNodeInfo): Boolean {
        val pkg = runCatching { node.packageName?.toString() }.getOrNull() ?: return true
        return pkg !in SYSTEM_PKGS
    }

    /**
     * 自动分级：同一轮扫描窗口内越往后阈值越松。
     * 用户不用手开「宽松识别」，服务自己 55 → 45 → 32 逐档试探，命中即停。
     */
    private fun autoThreshold(now: Long): Int {
        val base = Prefs.effectiveMinScore(this)
        val elapsed = now - windowStartAt
        val tier = when {
            elapsed < 1200L -> 0
            elapsed < 2500L -> 1
            else -> 2
        }
        if (tier != autoTier) {
            autoTier = tier
            if (tier > 0) {
                val t = minOf(base, if (tier == 1) 45 else 32)
                DebugLog.add("AUTO", "第 ${tier + 1} 档：自动放宽阈值到 $t")
            }
        }
        return when (tier) {
            0 -> base
            1 -> minOf(base, 45)
            else -> minOf(base, 32)
        }
    }

    /**
     * 激进兜底：识别不到时按实测配置算出的锚点盲点。
     *
     * 落点不再写死「屏幕 90%/6.2%」，而是取本机实测的内容区（已扣掉状态栏/挖孔和导航栏），
     * 第一发在「挖孔下方一点点」的右上角，第二发再往下让一个按钮，第三发在右下角。
     */
    private fun maybeAggressive(now: Long) {
        if (!Prefs.aggressive(this) || page.hitOnce) return
        // 冷却期内不补发：上一发可能正在把广告关掉，这时候再点会落到新露出来的应用界面。
        if (now < clickCooldownUntil) return
        // 刚跳过这个应用的广告：不许再盲点（跨窗口生效，理由见 maybeSmartBlind）
        if (justSkippedRecently(now)) return
        // 只有这一轮确实出现过广告页/广告容器才盲点，否则就是在正常应用界面上乱点
        if (!page.sawAdPage && !adContainerNow) return
        val elapsed = now - windowStartAt
        val schedule = longArrayOf(1500L, 2600L, 3800L)
        val anchors = anchorsCached() ?: return
        for (i in schedule.indices) {
            if (elapsed >= schedule[i] && !page.blindFired[i]) {
                val a = anchors[i % anchors.size]
                // 判断在前、记账在后：被闸门拦下的那一发留在原地，下一拍还能再来。
                if (gestureTap(a[0], a[1])) {
                    page.blindFired[i] = true
                    // 打完就进静默期，等「广告是不是真的没了」这个结论出来（见 tick 里的结算）
                    clickCooldownUntil = now + BLIND_SILENCE_MS
                    // 和智能盲点走同一套结算：这样命中后能弹提示、能记学习，
                    // 也才能在确认打中之后立刻收手（以前这里什么都不记，
                    // 于是激进兜底命中了照样没有「成功跳过」的气泡）。
                    page.smartBlindCount++
                    page.pendingBlindIdx = i
                    page.pendingBlindAt = now
                    page.blindClassAtFire = activeClass
                    page.blindPkgAtFire = activePkg
                    page.blindFireIdx = i
                    page.blindFireX = a[0]
                    page.blindFireY = a[1]
                    DebugLog.add(
                        "BLIND",
                        "盲点第${i + 1}发 (${a[0].toInt()}, ${a[1].toInt()})" +
                                (deviceProfile?.let { " · ${it.displayName()} 内容区" } ?: "")
                    )
                }
                return
            }
        }
    }

    /**
     * 智能盲点：只对「确认是开屏广告容器、但整棵树里一个按钮都没有」的页面生效。
     *
     * 迅雷这类广告 SDK 把跳过键画在自绘层/WebView 里，无障碍读不到节点；
     * 此时按实测机型的内容区锚点轻点，是唯一能点到的办法。命中后 page.hitOnce 会停手。
     */
    private fun maybeSmartBlind(now: Long) {
        if (!Prefs.smartBlind(this)) return
        if (page.hitOnce) return
        // 冷却期内不补发（见 maybeAggressive 里同样的理由）
        if (now < clickCooldownUntil) return
        // 刚跳完这个应用的广告 → 这一整个窗口都不许盲点。
        //
        // 真机复现（v1.21.4 的 sandwich 靶子）：右上角「跳过」点中后广告壳被移除，
        // 主界面露出来，同时来了一个窗口事件 —— 而 onWindowChanged 会把
        // page.hitOnce / page.smartBlindCount / 各广告标志全部重置，于是又从第一发打起，
        // 正好落在主界面同一个位置的「我的」上，把它点开了。
        // 所以「刚跳过」这个状态必须能跨窗口生效。
        if (justSkippedRecently(now)) {
            if (!postAdSkipLogged) {
                postAdSkipLogged = true
                DebugLog.add("BLIND", "刚跳过广告，本窗口不再盲点（防点击穿透）")
            }
            return
        }
        val elapsed = now - windowStartAt
        // 三种可以盲点的页面：
        //   1) 广告容器（整页 0 可点的空壳）—— 迅雷就是这种，跳过键是自绘的；
        //   2) 刚启动时的空白页（知乎那种纯图片开屏）；
        //   3) 类名像广告 Activity 的窗口。
        val containerNow = adContainerNow
        // v1.20.1：空白页用**本拍**信号，不能拿上一轮累积的 sawBlankPage。
        // 真机踩到：靶子页/开屏页是空的，切回应用主页后累积标志还没清，
        // 于是在主页上按「空白启动页」又补了一发盲点。
        // v1.21.1：空白页盲点限定在冷启动链上——窗口预算现在可能长达 10 秒，
        // 不加这条就会在应用内翻页的加载页上也补点。
        // 类名像开屏 / 空白启动页这两种「猜」出来的信号，默认不开：
        // 真机踩坑（航旅纵横 18:10:58）——它的 SplashActivity 里根本没有广告，
        // 我们按「类名像开屏」在右上角 (1300,220) 打了两发，等同于乱点应用自己的按钮。
        // 只有用户在高级里显式打开「激进兜底」才允许这两类。
        // v1.23.2 召回修复：这两类「推断信号」以前被整体收进「激进兜底」，
        // 结果 precision 上去了、recall 掉下来 —— 用户感知就是「以前能跳，现在不跳了」。
        //
        // 现在改成看证据：这一轮只要见过任何广告痕迹（广告页 / 广告字样 / 广告容器 /
        // 广告壳 / 浮层），或者这个应用以前真的被跳成功过（BlindMemory 有命中记录），
        // 就允许「类名像开屏」「空白启动页」出手；只有整页一点广告痕迹都没有、
        // 纯靠猜的场合，才要求用户在高级里显式打开「激进兜底」。
        val adEvidence = page.sawAdPage || page.adLabelNow || adContainerNow || adShellNow ||
                adOverlayNow || page.sawAdShellContent
        val learnedPkg = !simulateMode &&
                (BlindMemory.preferredPoint(this, activePkg ?: "")?.hits ?: 0) > 0
        val guessAllowed = Prefs.aggressive(this) || adEvidence || learnedPkg
        val blankNow = blankPageNow && coldStartWindow && elapsed in 3000L..6500L && !blankBlindDone &&
                guessAllowed
        val classNow = classLooksLikeAd(activeClass) && guessAllowed
        // 浮层广告（网盘那种）：壳里已经有内容，但跳过键画在 WebView 里读不到。
        //
        // v1.21.1 真机实测（百度网盘 13.38.5 / 08:30:10）修正了两件事：
        //   1) **别急着点**。壳里一有内容就补盲点（1.35 秒）时，「跳过 N」还没渲染进树，
        //      (1296,258) 落在广告本体上 —— 点下去直接打开了广告主的淘宝 deeplink。
        //      真机上跳过键大约在 3 秒才出现，所以第一发推迟到 3.5 秒，
        //      把 3 ~ 3.5 秒这段完整让给「跳过 N」的文本命中。
        //   2) **壳要先空过**。`fl_ad_container` 是常驻容器，可能预载空 View；
        //      只有「本轮见过它空、之后才出现内容」才说明广告真的在加载，
        //      否则在没广告的首页上也会补一发。
        //
        // v1.21.2：不再要求「冷启动」。压力测试里这条约束把兜底整个关掉了：
        //   同包换窗（SplashAd → MainActivity 超过 5 秒）、从最近任务恢复、
        //   或者中途来过一个系统窗口把 activePkg 置空，coldStartWindow 都是 false，
        //   于是「壳由空变有内容」这种很硬的信号也被无视 —— 实测 10 轮里漏 8 轮。
        //   「先空后有内容」本身就足够具体了，冷启动这个前提是多余的；
        //   误点的防线交给「3.5 秒后才补 + 只补一发」。
        val shellContentNow = page.sawAdShellContent && page.sawAdShellEmpty &&
                elapsed in 3500L..6500L && page.smartBlindCount < 1
        // 已知「整棵树读不到、跳过键只在自绘层」的包：给一发按机型校准的盲点。
        //
        // 百度网盘就是这一类：穿山甲的开屏有时整个 a11y 树是空的（连「广告」两个字
        // 都没有），adPage / adContainer / 壳信号全不成立，于是之前一直什么都不做，
        // 用户就卡在开屏广告上。实测跳过键在 (1300, 272) 附近，且 1.2 秒内就该点。
        // 只在「窗口刚起、主界面还没铺开」时打一发，主界面之上不会误触。
        val knownSplashPkg = activePkg != null && activePkg in SPLASH_BLIND_PKGS
        // 只在「这一屏不像应用主界面」时才敢打：稀疏树 / 类名像开屏 / 见过广告壳。
        // 百度网盘首页铺满文本（上百个节点），一旦它已经铺开就绝不盲点，
        // 否则 (1300,272) 会点到右上角的「上传」。
        val sparseTree = lastScanVisited in 1..60
        val splashClass = activeClass?.let {
            it.contains("Splash", true) || it.contains("Launch", true) || it.contains("Ad", true)
        } == true
        val knownSplashNow = knownSplashPkg && elapsed in 2000L..9000L && page.smartBlindCount < 2 &&
                !justSkippedRecently(now)
        // 四种「广告信号」全不成立、只是靠包名兜底的那种情形：落点要单独挑一个
        // 在首页上也点不到东西的空隙，否则宁可不点。
        // v1.24.2：这两个判据以前只算了没用（注释写了「稀疏树 / 类名像开屏才敢打」，
        // 代码里却没接上），结果网盘首页已经铺开、可交互控件上百个时照样打一发，
        // 会点到右上角的「上传」。现在真的接进条件里。
        val knownSplashFallback = knownSplashNow &&
                !containerNow && !blankNow && !classNow && !shellContentNow &&
                (sparseTree || splashClass)
        if (!containerNow && !blankNow && !classNow && !shellContentNow && !knownSplashNow) return
        if (now < page.smartBlindNextAt) return
        if (elapsed < STABLE_WINDOW_MS) return
        // 主界面已经露出来了就收手：再点就是点在应用的按钮上。
        // v1.23.1：真机日志里盲点打完一发，广告关了、首页出来了，
        // 下一拍还按「第 2 发」继续打，落在首页右上角。
        if (denseAppNow && !knownSplashFallback) {
            if (!blindStoppedLogged) {
                blindStoppedLogged = true
                DebugLog.add("BLIND", "主界面已露出，停止盲点")
            }
            return
        }
        // 最多两发。原来是五发，真机上等于在同一个位置连点五下，
        // 每一下都可能落在刚切换出来的界面上。
        if (page.smartBlindCount >= 2) return

        // v1.24.0：补发前的「同一屏」确认。
        //
        // 用户实测：跳过成功后立刻上滑回桌面，过一会儿还是被点了一下。
        // 那条点击就是这里补发的第二发 —— 它按 0.9 秒前的坐标打出去，
        // 而这一屏早就不是那一屏了。所以补发必须同时满足：
        //   · 还是同一支广告所在的那个应用、那个 Activity；
        //   · 屏幕上仍然有广告痕迹（容器/壳/空白页/广告字样）。
        // 任何一条不成立就彻底收手，宁可这一发不打。
        if (page.smartBlindCount > 0) {
            val samePkg = activePkg != null && activePkg == page.blindPkgAtFire
            val sameCls = activeClass == page.blindClassAtFire
            val adStill = containerNow || blankNow || shellContentNow || classNow ||
                    adContainerNow || blankPageNow || adShellContentNow || page.adLabelNow || page.skipWordNow
            if (!samePkg || !sameCls || !adStill) {
                if (!blindStoppedLogged) {
                    blindStoppedLogged = true
                    DebugLog.add(
                        "BLIND",
                        "补发前确认：已不是刚才那一屏" +
                                "（pkg=${activePkg ?: "-"} cls=${activeClass ?: "-"}" +
                                " 同包=$samePkg 同类=$sameCls 广告还在=$adStill），不再补发"
                    )
                }
                return
            }
        }

        // ---- 视觉定位优先（v1.24.0）----
        //
        // 走到这里说明「树里读不到跳过键」（自绘 / WebView / 空树），以前只能照着
        // 锚点猜。现在先看一眼屏幕：抓到「跳过」字样或胶囊按钮就点它的真实中心；
        // 连抓两帧都没有，才退回锚点 —— 也就是老行为，不会比原来差。
        if (!simulateMode && !visualDisabled) {
            val spot = freshVisualSpot(now)
            if (spot != null) {
                fireVisual(now, spot)
                return
            }
            if (page.visualEmptyCount < 2 && page.visualShots < VIS_SHOT_MAX) {
                requestVisualScan(now)
                // 等这一帧回来（通常 60~150ms）：本拍先别用猜的坐标打出去。
                if (page.visualShotAt > 0L && now - page.visualShotAt < 260L) return
                if (page.visualSpots.isEmpty() && page.visualEmptyCount < 2) return
            }
        }

        val anchors = anchorsCached() ?: return
        val pkg = activePkg ?: ""

        // 这个应用记过的落点（v1.24.0 起每个应用最多 3 个，命中多的在前）。
        // 换素材时跳过键会挪位置，所以第 N 发就用第 N 个记过的点，而不是永远用同一个。
        val learnedList = if (simulateMode) emptyList() else BlindMemory.preferredPoints(this, pkg)
        val learned = learnedList.firstOrNull()
        val learnedShot = learnedList.getOrNull(page.smartBlindCount)

        val idx: Int
        val x: Float
        val y: Float
        if (learnedShot != null && learnedShot.hits >= 1 && !knownSplashFallback) {
            idx = learnedShot.index
            x = learnedShot.relX * screenW
            y = learnedShot.relY * screenH
            DebugLog.add(
                "BLIND",
                "用记住的第${page.smartBlindCount + 1}个落点 (${x.toInt()}, ${y.toInt()})" +
                        "（命中 ${learnedShot.hits} 次）"
            )
        } else if (knownSplashFallback) {
            // 网盘实测两种开屏形态：
            //  ① 滴滴这类投放：右上角白色圆形「跳过」，圆心 (1323, 310) = (0.918W, 0.097H)；
            //  ② 无按钮的品牌页 / 自绘广告：右上角一块空白 (1244, 230) = (0.864W, 0.072H)。
            // 第一发打①，2.5 秒后第二发打②；两个点落在首页上都点不到东西。
            idx = page.smartBlindCount
            if (page.smartBlindCount == 0) {
                x = screenW * 0.918f
                y = screenH * 0.097f
            } else {
                x = screenW * 0.864f
                y = screenH * 0.072f
            }
            DebugLog.add("BLIND", "开屏树不可读，按网盘专用落点 ($x, $y) 第${page.smartBlindCount + 1}发")
        } else {
            val startIdx = learned?.index ?: 0
            idx = (startIdx + page.smartBlindCount) % anchors.size
            val a = anchors[idx]
            x = a[0]
            y = a[1]
        }

        val learnedNow = learnedShot != null && learnedShot.hits >= 1 && !knownSplashFallback
        // v1.24.5：落点自检 —— 这一点下面如果是应用自己的按钮（可点击、带文字、
        // 又不是「跳过」类文案），这一发就不打。
        //
        // 真机踩到两次（迅雷 06:13 冷启动链交棒后、网易云 06:15 首页）：
        // 树还很稀（9 / 175 个节点），「广告容器无按钮」「广告壳有内容」的信号仍然成立，
        // 盲点按右上角落出去，正好压住应用自己的关闭/头像按钮 —— 用户看到的是
        // 「退出迅雷？」这种莫名其妙的对话框。宁可少打一发，也不乱点别人的按钮。
        // 只在真正发出前查一次：一个窗口最多两发，这点遍历开销可以忽略。
        if (!simulateMode && !knownSplashFallback) {
            val own = pointHitsOwnButton(x, y)
            if (own != null) {
                DebugLog.add("BLIND", "落点是应用自己的按钮「$own」，这一发不打")
                page.smartBlindNextAt = now + 900L
                return
            }
        }
        // 先过闸门再记账：被拦下的那一发不消耗发数，也不该罚我们等一轮冷却，
        // 否则一次无害的过渡窗口事件就会把「两发预算」白吃掉一发。
        if (!gestureTap(x, y)) {
            DebugLog.add("BLIND", "盲点被闸门拦下，未发出 (${x.toInt()}, ${y.toInt()})")
            return
        }
        page.smartBlindCount++
        if (blankNow && !containerNow) blankBlindDone = true
        // 第一发 0.9s 后看反应，之后 1.1s 补一发；五发覆盖到约 5.3s
        // 网盘这类：第一发打在「跳过」上，2.5 秒还没关就补第二发（换落点）。
        // 其它应用维持 0.9s / 1.1s 的快节奏。
        page.smartBlindNextAt = now + when {
            knownSplashFallback -> 2500L
            page.smartBlindCount == 1 -> 900L
            else -> 1100L
        }
        // 打完立刻进静默期：既挡住别处再点，也挡住自己补下一发，
        // 直到 tick 里结算出「这一发到底有没有把广告打掉」。
        clickCooldownUntil = now + BLIND_SILENCE_MS
        page.pendingBlindIdx = idx
        page.pendingBlindAt = now
        page.blindClassAtFire = activeClass
        page.blindPkgAtFire = activePkg
        page.blindFireIdx = idx
        page.blindFireX = x
        page.blindFireY = y
        DebugLog.add(
            "BLIND",
            when {
                learnedNow -> "用记住的点，"
                blankNow && !containerNow -> "空白启动页，"
                containerNow -> "广告容器无按钮，"
                shellContentNow -> "广告壳有内容但读不到跳过键，"
                else -> "广告 Activity，"
            } + (if (learnedNow) "" else "第${page.smartBlindCount}发 ") +
                    "(${x.toInt()}, ${y.toInt()})" +
                    " [count=${page.smartBlindCount} cool=${clickCooldownUntil - now}ms " +
                    "skip=${justSkippedRecently(now)}]"
        )
        diagEvent("盲点第${page.smartBlindCount}发 (${x.toInt()}, ${y.toInt()})")
    }


    // ------------------------------------------------------------------ 点击

    // ------------------------------------------------------------------ 注入闸门 / 视觉定位（v1.24.0）

    /**
     * 「当前应用被别的窗口接管了」的统一处理。
     *
     * 用户实测：**跳过成功的一瞬间快速上滑回桌面**，我们那条还没结算的补发点击
     * 随后打出去，就落在桌面图标（或者桌面广告位）上 —— 表现成「跳完又点了一下」。
     *
     * 这里做三件事，缺一不可：
     *   ① 记下离开时刻：之后 [InjectGate.LEAVE_SILENCE_MS] 内任何坐标点击都不发（见 [injectVeto]）；
     *   ② 把所有「待补发 / 待确认」的调度作废，不留延迟动作；
     *   ③ 本轮标记为已收工，防止回来又打一发。
     *
     * 只处理状态，不碰任何页面内容。
     */
    private fun onLeftApp(now: Long, toPkg: String) {
        val hadPending = page.pendingBlindAt > 0L || page.pendingVerifyAt > 0L || page.smartBlindNextAt > now
        // v1.24.11 R8：刚跳成功就走，也要进静默期。
        //
        // 用户实测「跳完立刻上滑回桌面，紧接着又被点了一下」。那种情况下 pending 已被结算清空，
        // 旧逻辑 [hadPending] 为 false → 不进静默期，之后任何一拍补发/视觉点都还能发出去。
        // 所以把「跳过成功后的 [POST_AD_LEAVE_GUARD_MS]」也算进待结算：只是要静默，
        // 不要重复弹「按命中处理」的气泡（那一下已经结算过了）。
        val afterSkip = lastSkipAt > 0L && now - lastSkipAt < POST_AD_LEAVE_GUARD_MS &&
                (lastSkipPkg == null || lastSkipPkg == activePkg)
        // 「刚离开又马上回来」才算在抢：只看包名与时间，不看页面内容。
        val quickReturn = toPkg in launchers || toPkg in IGNORED_PKGS
        // 静默期与竞态计数都在闸门里（v1.24.4 R2），这里只做「作废调度」和提示。
        val left = gate.onLeftApp(now, hadPending || afterSkip, activePkg, quickReturn)

        if (afterSkip && !hadPending) {
            DebugLog.add(
                "GUARD",
                "刚跳过 ${now - lastSkipAt}ms 就切到 $toPkg：静默 ${left.silencedMs}ms，待发点击一律作废"
            )
        }

        if (hadPending) {
            page.hitOnce = true
            // 「刚点完就退回桌面」是最常见的一种「跳过成功」：用户看到广告没了，
            // 手一划就走了。这时候那一发已经结算不了（前台包名都没了），
            // 按命中处理给一句提示，但绝不记学习（位置对不对无从验证）。
            if (page.pendingBlindAt > 0L && now - page.pendingBlindAt <= 1600L) {
                lastSkipPkg = page.blindPkgAtFire
                lastSkipAt = now
                // v1.24.1：这条分支也算「跳成功」，失败账要一起清零 ——
                // 否则「点完就走」的正常用法（开屏一关就退出）永远不清账，
                // 攒够 3 次就无故进冷静期。
                page.blindPkgAtFire?.let { RunawayGuard.recordHit(this, it) }
                if (Prefs.toast(this)) showSkipBubble()
                DebugLog.add("BLIND", "离开应用到 $toPkg：刚才那一发按命中处理（不记位置）")
            }
        }
        page.pendingBlindAt = 0L
        page.pendingBlindIdx = -1
        page.blindFireX = -1f
        page.blindFireY = -1f
        page.pendingVerifyAt = 0L
        page.smartBlindNextAt = 0L
        page.visualSpots = emptyList()
        if (left.silenced) {
            DebugLog.add(
                "GUARD",
                "离开应用到 $toPkg：作废未结算的点击，${left.silencedMs}ms 内不再注入"
            )
        }

        // 诊断用：手一划就走的时候，这一行能看出「我们跟用户的手势撞多近」。
        if (quickReturn && left.gapSinceInjectMs >= 0L) {
            DebugLog.add("GUARD", "离开应用：距上次注入 ${left.gapSinceInjectMs}ms，算抢手=${left.racing}")
        }
        // 连续几次「刚点完就离开」：手机让给用户 60 秒。
        if (left.takeoverFired) {
            DebugLog.add(
                "GUARD",
                "连续 ${InjectGate.TAKEOVER_STREAK_MAX} 次刚点完就离开应用：判断为用户正在自己操作，" +
                        "${SkipTuning.TAKEOVER_YIELD_MS / 1000}s 内完全让开"
            )
            // v1.24.3：让开也要说一声，否则用户只会觉得「突然不跳了」
            showBubble(getString(R.string.bubble_yield), R.drawable.ic_pause, SkipTuning.BUBBLE_MS_YIELD)
        }
    }

    /**
     * 注入闸门：坐标点击真正派发之前，最后确认一遍「还该不该点、点在谁身上」。
     *
     * 返回 null 表示放行，否则是拒绝原因（会写进日志，方便用户回传排查）。
     *
     * 这一层挡的正是用户实测的那两条：
     *   · 已经退回桌面 / 切到别的应用 → 前台包名一票否决；
     *   · 广告关了、页面换了 → 期望的包名/类名对不上，一票否决。
     */
    private fun injectVeto(
        now: Long,
        expectPkg: String?,
        expectClass: String?
    ): String? = gate.veto(
        now = now,
        expectPkg = expectPkg,
        trusted = trusted,
        // 冷静期要靠 Context + 包名，服务侧算好再喂进去；没有期望包名时不会命中。
        calmRemainMs = if (expectPkg != null) RunawayGuard.blockedRemainMs(this, expectPkg, now) else 0L,
        sinceSkipMs = if (lastSkipAt > 0L) now - lastSkipAt else -1L,
        // 前台身份检查是惰性的：只有前面的时间/计数闸门都过了才去读无障碍树。
        frontCheck = { frontVeto(expectPkg, expectClass) }
    )

    /**
     * 「前台还是不是那个广告页」。
     *
     * 依赖无障碍树 + 包名集合，属于页面状态，所以没跟着 [InjectGate] 一起搬（留给 R3）。
     * 拿不到根节点时不敢断言，放行。
     */
    private fun frontVeto(expectPkg: String?, expectClass: String?): String? {
        // v1.24.11 R8：这里原来是「拿不到根节点就放行」，正好被用户实测的那个场景打穿 ——
        // 跳过成功后上滑回桌面，桌面窗口事件还没送到、`rootInActiveWindow` 已经读不到，
        // 于是补发的那一下照样发出去，落在桌面图标上。
        // 现在改成：读不到前台就不发。这条路径本来就是「补发 / 兜底」，
        // 少跳一次的代价远小于点错一次。
        val front = frontPkgNow() ?: return "读不到前台窗口，不敢点"
        if (front in SYSTEM_PKGS) return "前台是系统界面 $front"
        if (front in launchers || front in IGNORED_PKGS) return "前台已是 $front"
        if (expectPkg != null && front != expectPkg) {
            return "前台已换成 $front（预期 $expectPkg）"
        }
        if (expectPkg != null && expectClass != null &&
            activePkg == expectPkg && activeClass != null && activeClass != expectClass
        ) {
            return "页面已换成 $activeClass（预期 $expectClass）"
        }
        // 刚跳过广告的这几秒：前台必须是刚才那个应用。窗口事件会滞后，但这一条直接看实时前台。
        val now = SystemClock.uptimeMillis()
        if (lastSkipPkg != null && lastSkipAt > 0L && now - lastSkipAt < POST_AD_LEAVE_GUARD_MS &&
            front != lastSkipPkg
        ) {
            return "刚跳过广告 ${now - lastSkipAt}ms，前台已换成 $front"
        }
        return null
    }

    /**
     * 当前真正在前台的应用包名（v1.24.11 R8）。
     *
     * 先问 `rootInActiveWindow`，读不到再在 [windows] 里找 `isActive` 的那个 ——
     * 两个来源都拿不到就返回 null，由调用方按「不敢点」处理。
     * 比只信 [activePkg] 靠谱：那个字段靠窗口事件更新，用户一划就走时会晚一两百毫秒。
     */
    private fun frontPkgNow(): String? {
        runCatching { rootInActiveWindow?.packageName?.toString() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return runCatching {
            windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun densityNow(): Float =
        runCatching { resources.displayMetrics.density }.getOrDefault(3f)

    /**
     * 取一个「还管用」的视觉候选点。
     *
     * 三条要求：同一个应用、同一个页面、够新（素材可能在几帧之间就换了）。
     * 刚点过的那个点不再返回 —— 否则同一发会被反复打出去。
     */
    private fun freshVisualSpot(now: Long): VisualSkip.Spot? {
        if (page.visualSpots.isEmpty()) return null
        if (activePkg == null || activePkg != page.visualSpotPkg) return null
        if (activeClass != page.visualSpotClass) return null
        if (page.visualSpotAt == 0L || now - page.visualSpotAt > VIS_SPOT_TTL_MS) return null
        val s = page.visualSpots.first()
        val d = densityNow()
        if (page.visualTappedAt > 0L && now - page.visualTappedAt < 1500L &&
            abs(s.x - page.visualTappedX) < 8f * d && abs(s.y - page.visualTappedY) < 8f * d
        ) {
            return null
        }
        return s
    }

    /**
     * 抓一帧截图并分析（异步）。结果落在 `page.visualSpots`，下一拍用。
     *
     * 限 4 帧/窗口、两帧间隔 ≥ 450ms：单帧 30~80ms，抓太勤会拖慢扫描节拍。
     */
    private fun requestVisualScan(now: Long) {
        if (visualDisabled) {
            // 抓图能力不是永久坏的：置灰 30 秒后再试一次，别因为一次异常就整场退回猜坐标。
            if (visualDisabledInThisRun && now - visualDisabledAt > 30_000L) {
                visualDisabled = false
                visualFailCount = 0
                DebugLog.add("VIS", "重试视觉定位")
            } else {
                return
            }
        }
        if (page.visualBusy) {
            // 抓图回调丢了（系统偶尔不回调）也要能自己爬起来，否则这一整场都只能猜坐标。
            if (now - page.visualShotAt > 1500L) {
                page.visualBusy = false
                visualFailCount++
                DebugLog.add("VIS", "上一帧抓图超时未回，放弃这一帧")
            } else {
                return
            }
        }
        if (!VisualSkip.supported) {
            visualDisabled = true
            visualDisabledInThisRun = true
            DebugLog.add("VIS", "系统版本不支持无障碍截图，视觉定位关闭")
            return
        }
        if (page.visualShots >= VIS_SHOT_MAX) return
        // 刚切窗口时抓到的多半是入场动画的缩放帧，等一会儿再抓。
        if (now - windowStartAt < VIS_FIRST_SHOT_MS) return
        if (page.visualShotAt > 0L && now - page.visualShotAt < VIS_SHOT_GAP_MS) return
        page.visualShots++
        page.visualShotAt = now
        page.visualBusy = true
        val pkgAt = activePkg
        val clsAt = activeClass
        val w = screenW
        val h = screenH
        val top = deviceProfile?.topInset ?: 0
        val den = densityNow()
        val t0 = SystemClock.uptimeMillis()
        VisualSkip.grab(this) { bmp ->
            page.visualBusy = false
            if (bmp == null) {
                visualFailCount++
                page.visualEmptyCount++
                if (visualFailCount >= VIS_FAIL_MAX) {
                    visualDisabled = true
                    visualDisabledAt = SystemClock.uptimeMillis()
                    DebugLog.add("VIS", "抓图连续失败 ${visualFailCount} 次，先用锚点，30 秒后再试")
                }
                return@grab
            }
            // 分析放后台线程：主线程正在跑扫描循环，别挤在一起。
            Thread {
                val spots = runCatching { VisualSkip.locate(bmp, w, h, top, den) }
                    .getOrDefault(emptyList())
                val cost = SystemClock.uptimeMillis() - t0
                runCatching { bmp.recycle() }
                main.post {
                    // 抓图是几十毫秒前的事：期间窗口可能已经换了（广告关了 / 回桌面了）。
                    // 换过就丢掉这一帧，绝不把上一屏的坐标用到下一屏上。
                    if (activePkg == null || activePkg != pkgAt) {
                        DebugLog.add("VIS", "抓图期间前台已变（$pkgAt -> ${activePkg ?: "-"}），丢弃这一帧")
                        return@post
                    }
                    page.visualSpots = spots
                    page.visualSpotPkg = pkgAt
                    page.visualSpotClass = clsAt
                    page.visualSpotAt = SystemClock.uptimeMillis()
                    if (spots.isEmpty()) {
                        page.visualEmptyCount++
                    } else {
                        page.visualEmptyCount = 0
                        val s = spots.first()
                        DebugLog.add(
                            "VIS",
                            "候选 ${spots.size} 个，最可信 ${s.kind}" +
                                    "(${s.x.toInt()},${s.y.toInt()}) " +
                                    "conf=${String.format(Locale.US, "%.2f", s.conf)} " +
                                    "尺寸=${s.w.toInt()}x${s.h.toInt()} 耗时 ${cost}ms"
                        )
                    }
                }
            }.start()
        }
    }

    /**
     * 用视觉找到的位置点一下（替代「照着锚点猜」）。
     *
     * 记账方式与盲点完全一致（page.pendingBlindAt 等），这样「点完看广告有没有消失」
     * 那套结算逻辑照旧生效 —— 区别只是落点从猜的变成了量出来的。
     */
    private fun fireVisual(now: Long, spot: VisualSkip.Spot) {
        val pkg = activePkg ?: return
        val cls = activeClass
        // 先过闸门再记账：被拦下的那一发不该消耗发数、也不该罚我们等冷却。
        if (!gestureTap(spot.x, spot.y, pkg, cls)) {
            return
        }
        page.smartBlindCount++
        page.smartBlindNextAt = now + 800L
        clickCooldownUntil = now + BLIND_SILENCE_MS
        page.pendingBlindIdx = -1
        page.pendingBlindAt = now
        page.blindClassAtFire = cls
        page.blindPkgAtFire = pkg
        page.blindFireIdx = -1
        page.blindFireX = spot.x
        page.blindFireY = spot.y
        page.visualTappedAt = now
        page.visualTappedX = spot.x
        page.visualTappedY = spot.y
        DebugLog.add(
            "VIS",
            "按视觉落点点一下 ${spot.kind}(${spot.x.toInt()}, ${spot.y.toInt()})" +
                    " conf=${String.format(Locale.US, "%.2f", spot.conf)}" +
                    " [count=${page.smartBlindCount}]"
        )
        diagEvent("视觉定位跳过键 (${spot.x.toInt()}, ${spot.y.toInt()})")
    }

    /** 节点自身或 6 层以内的祖先里有没有可点的：有就走 performAction，没有就只能坐标兜底。 */
    private fun canClickNode(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth <= 6) {
            if (runCatching { cur!!.isClickable && cur!!.isEnabled }.getOrDefault(false)) return true
            cur = runCatching { cur!!.parent }.getOrNull()
            depth++
        }
        return false
    }

    private fun clickCandidate(hit: Detector.Candidate): Boolean {
        // 第三道闸：真正动手之前再确认一次。放在这里而不是只在 onServiceConnected 里，
        // 是因为「连上时是官方包」和「点下去那一刻还是官方包」需要分别成立。
        if (!trusted) return false

        // 上一次无障碍点击没生效 → 这次直接走坐标手势
        if (forceGesture) {
            return gestureFallback(hit)
        }

        var cur: AccessibilityNodeInfo? = hit.node
        var depth = 0
        val screenArea = screenW.toLong() * screenH.toLong()
        // 不再要求 isClickable：不少广告 SDK 的跳过控件用 onTouch 处理，
        // 但 WebView / 自定义 View 覆盖了 performAccessibilityAction，直接试一次往往就成。
        while (cur != null && depth <= 6) {
            // 整屏容器（广告壳）绝对不点：百度网盘的 fl_ad_container 是可点的，
            // 点了就是「打开广告」而不是「跳过广告」。宁可退回坐标点跳过键本身。
            val r = Rect()
            runCatching { cur!!.getBoundsInScreen(r) }
            val huge = screenArea > 0 && r.width().toLong() * r.height().toLong() >= screenArea * 0.30
            if (!huge) {
                val done = runCatching {
                    cur!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (done) return true
            } else if (depth > 0) {
                break
            }
            if (depth > 0 && cur!!.isClickable) break
            cur = runCatching { cur!!.parent }.getOrNull()
            depth++
        }
        return gestureFallback(hit)
    }

    /**
     * 坐标兜底。能力位缺失的机器上 dispatchGesture 会返回 true 但手势被系统吞掉，
     * 所以不靠能力位判断，而是靠回调：一旦收到 onCancelled 就把兜底标记为不可用。
     */
    private fun gestureFallback(hit: Detector.Candidate): Boolean {
        if (!Prefs.gesture(this)) return false
        if (gestureBroken) {
            // v1.24.0：被取消不等于这台机器不能用手势（用户自己上滑也会取消）。
            // 停用一段时间后自动恢复，避免「用了一阵就再也不走坐标兜底了」。
            val now = SystemClock.uptimeMillis()
            if (lastGestureCancelAt > 0L && now - lastGestureCancelAt > GESTURE_REVIVE_MS) {
                gestureBroken = false
                gestureCancelCount = 0
                DebugLog.add("GEST", "坐标兜底自动恢复（距上次被取消 ${now - lastGestureCancelAt}ms）")
            } else {
                return false
            }
        }
        return gestureTap(freshCenterX(hit), freshCenterY(hit))
    }

    /**
     * 坐标点击前重新取一次边界。
     *
     * 判定那一步可能发生在窗口入场动画中间（MIUI 的缩放动画会把整棵树的 bounds
     * 缩到屏幕中央），用那一刻存下来的 rect 去点必然点偏。这里现取现用，
     * 拿不到就退回候选自己记的坐标。
     */
    private fun freshCenterX(hit: Detector.Candidate): Float {
        val r = Rect()
        return runCatching {
            hit.node.getBoundsInScreen(r)
            if (r.width() > 0) r.exactCenterX() else hit.rect.exactCenterX()
        }.getOrDefault(hit.rect.exactCenterX())
    }

    private fun freshCenterY(hit: Detector.Candidate): Float {
        val r = Rect()
        return runCatching {
            hit.node.getBoundsInScreen(r)
            if (r.height() > 0) r.exactCenterY() else hit.rect.exactCenterY()
        }.getOrDefault(hit.rect.exactCenterY())
    }

    private fun gestureTap(
        x: Float,
        y: Float,
        expectPkg: String? = activePkg,
        expectClass: String? = activeClass,
        checked: Boolean = true
    ): Boolean {
        // 第四道闸：坐标点击是最后一条路径，也必须是可信安装才发。
        if (!trusted) return false
        // 第五道闸（v1.24.0）：发出去之前确认「前台还是不是那个广告页」。
        // 这一条专治「跳完之后又点在桌面 / 应用首页上」。判定链在 [InjectGate]。
        if (checked) {
            val veto = injectVeto(SystemClock.uptimeMillis(), expectPkg, expectClass)
            if (veto != null) {
                DebugLog.add("GUARD", "拒绝注入 (${x.toInt()}, ${y.toInt()})：$veto")
                return false
            }
        }
        // 同一落点冷却（v1.24.6）。
        //
        // 真机（迅雷 09:05）：盲点在 (1258,280) 打掉广告之后，树里那条「跳过 5」还没随窗口销毁，
        // 记忆规则又照着它点了一次 (1268,255) —— 两下压在同一块区域，第二下落到了刚露出来的
        // 主界面右上角关闭位上，弹出「退出迅雷？」。这一闸不区分路径（树点/盲点/视觉点/补发），
        // 因为它只看几何：同一块区域 1.2 秒内不点第二下。
        if (page.lastTapAt > 0L && SystemClock.uptimeMillis() - page.lastTapAt < SAME_SPOT_MS &&
            abs(x - page.lastTapX) < screenW * SAME_SPOT_RATIO &&
            abs(y - page.lastTapY) < screenW * SAME_SPOT_RATIO
        ) {
            DebugLog.add(
                "GUARD",
                "同一落点 ${SystemClock.uptimeMillis() - page.lastTapAt}ms 内不重复点击 (${x.toInt()}, ${y.toInt()})，拒绝"
            )
            return false
        }
        // 兜底路径最后一道保险：抓到什么坐标都先夹进屏幕，
        // 免得某一拍坐标越界直接把点击甩到屏幕外面去。
        val cx = x.coerceIn(1f, maxOf(1f, screenW - 1f))
        val cy = y.coerceIn(1f, maxOf(1f, screenH - 1f))
        if (cx != x || cy != y) {
            DebugLog.add("CLICK", "坐标越界已夹紧 ($x,$y) -> ($cx,$cy)")
        }
        // 手势也算一次「动手」：后面 0.9 秒内不许再点。
        lastActionAt = SystemClock.uptimeMillis()
        // 记下落点：下一个 1.2 秒内同一块区域不再重复点（见上面的「同一落点冷却」）。
        page.lastTapX = cx
        page.lastTapY = cy
        page.lastTapAt = lastActionAt
        if (checked) {
            autoClicksThisWindow++
            // 硬间隔与限流窗口都记在闸门里（v1.24.4 R2）。
            gate.noteInject(lastActionAt, expectPkg ?: activePkg ?: "")
        }
        if (clickPkgAt.isEmpty()) {
            clickPkgAt = activePkg ?: ""
            clickClassAt = activeClass ?: ""
        }
        return runCatching {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val caps = serviceInfo?.capabilities ?: 0
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    gestureCancelCount = 0
                    // v1.24.6：只有真的送达系统的点击才计入「尝试」，被取消的不算。
                    Stats.noteAttempt(this@SkipAdService)
                    DebugLog.add("GEST", "手势已送达 ($cx,$cy)")
                }

                override fun onCancelled(g: GestureDescription?) {
                    // v1.24.0：用户自己上滑 / 系统动画都会取消我们的手势。
                    // 以前一次就永久停用坐标兜底，等于「用了一阵就不跳了」。
                    // 现在连续取消 [GESTURE_CANCEL_MAX] 次才停，并且 60 秒后自动恢复。
                    val nowMs = SystemClock.uptimeMillis()
                    lastGestureCancelAt = nowMs
                    // 刚从应用里退出来时被取消，是用户手势赢了竞争，不算我们的错。
                    if (gate.recentlyLeft(nowMs)) {
                        gestureCancelCount = 0
                        DebugLog.add("GEST", "手势被取消（正在离开应用，不计入停用）")
                        return
                    }
                    // 服务刚连上的头几秒，系统偶尔还收不了注入手势（返回取消而不是送达）。
                    // 这时候别判成「这台机器不能坐标点击」——退避 180ms 重试同一发，不计入停用次数。
                    //
                    // v1.24.11 R8：重试仍然要过一次「前台还是不是它」。这一发跳过的是时间闸门
                    //（180ms 比 MIN_INJECT_GAP_MS 短，硬间隔一定拒绝），但**不能**跳过身份闸门：
                    // 用户「跳完立刻划回桌面」时手势会被取消，正好走到这条重试分支，
                    // 以前就原样补发到桌面上。现在前台不对就彻底放弃这一发。
                    if (boundAt > 0L && nowMs - boundAt < 5000L) {
                        DebugLog.add("GEST", "手势被取消（服务刚连上，180ms 后重试一次）")
                        main.postDelayed({
                            val bad = frontVeto(expectPkg, expectClass)
                            if (bad != null) {
                                DebugLog.add("GUARD", "重试补点放弃（$cx, $cy）：$bad")
                            } else {
                                gestureTap(cx, cy, expectPkg, expectClass, checked = false)
                            }
                        }, 180L)
                        return
                    }
                    gestureCancelCount++
                    if (gestureCancelCount >= GESTURE_CANCEL_MAX) {
                        gestureBroken = true
                        DebugLog.add(
                            "GEST",
                            "手势连续 ${gestureCancelCount} 次被系统取消（能力位 $caps），" +
                                    "坐标兜底暂停 ${GESTURE_REVIVE_MS / 1000} 秒"
                        )
                    } else {
                        DebugLog.add("GEST", "手势被系统取消第 ${gestureCancelCount} 次（能力位 $caps）")
                    }
                }
            }, null)
            if (!ok) DebugLog.add("GEST", "dispatchGesture 直接返回 false")
            ok
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ 识别现场录制

    private var lastCaptureAt = 0L
    private var snapToken = 0

    /**
     * 持续记录开启时，**每个目标应用的窗口**都按固定时间点落快照，
     * 不管当时有没有判定成广告页。
     *
     * 之所以要这样：百度地图 / 知乎 / 百度网盘的开屏往往只存在 1~3 秒，
     * 而且经常判不出来（adPage=false、无候选），只落「广告页」会完全抓不到现场。
     */
    private fun scheduleSnapshots(pkg: String) {
        if (!Capture.isActive()) return
        val token = ++snapToken
        val times = longArrayOf(350, 900, 1800, 3000, 4500, 6000)
        for (d in times) {
            main.postDelayed({
                if (token != snapToken) return@postDelayed
                val roots = try {
                    collectRoots()
                } catch (t: Throwable) {
                    return@postDelayed
                }
                if (roots.isEmpty()) return@postDelayed
                // v1.24.13 R10：主线程只 snapshot（拿到 roots、交闭包），拼串在 writer 线程。
                val w = screenW
                val h = screenH
                val n = roots.size
                Capture.task {
                    Capture.line("TREE", "════ $pkg 第 ${d}ms 快照（$n 个窗口） ════")
                    roots.forEachIndexed { i, root ->
                        runCatching {
                            Capture.line("TREE", "窗口 ${i + 1}/$n\n" + DiagDump.describe(root, w, h))
                        }
                    }
                }
            }, d)
        }
    }

    /**
     * 开了「持续记录」时，把广告页/广告容器窗口的**完整树**写进日志文件。
     *
     * 这是排查「偶尔跳不过」的核心证据：既能看到那一刻所有窗口的控件，
     * 也能对上同一时刻的 CLICK / FAIL / BLIND 日志行。
     */
    private fun captureAdTree(roots: List<AccessibilityNodeInfo>, note: String) {
        if (!Capture.isActive()) return
        val now = SystemClock.uptimeMillis()
        // v1.24.13 R10：节流 2500ms → 4000ms（广告页最多也就 5 秒，够留两份现场）。
        if (now - lastCaptureAt < 4000L) return
        lastCaptureAt = now
        // v1.24.13 R10：主线程只交闭包，describe 的拼串挪到 capture writer 线程。
        // 原来这里主线程直接跑 DiagDump.describe：一趟几百节点的跨进程取值 + 拼串，
        // 十几毫秒恰好压在同一拍扫描上，测出来的「单拍 69ms」里有它一份。
        val w = screenW
        val h = screenH
        Capture.task {
            Capture.line("TREE", "──────── $note ────────")
            roots.forEachIndexed { i, root ->
                val text = runCatching { DiagDump.describe(root, w, h) }.getOrNull() ?: return@forEachIndexed
                Capture.line("TREE", "窗口 ${i + 1}/${roots.size}\n$text")
            }
        }
    }

    /**
     * 手动复现时用：只要前台换到别的应用（含浏览器 / 黑名单应用），就定时采几帧。
     *
     * 和扫描循环解耦的原因：adb 冷启动常常压根没有广告，真正有广告的是用户手点的那一刻；
     * 而且广告页可能只存在 1~2 秒，扫描循环未必来得及。这里固定按时间点采样，
     * 不看扫描状态。
     */
    private fun maybeStartDiag(pkg: String, cls: String?) {
        if (pkg == packageName) return
        if (pkg in launchers) return
        if (!Prefs.diag(this)) return
        if (pkg == diagPkg && cls == diagClass) return

        flushDiag("切换到 $pkg")
        diagPkg = pkg
        diagClass = cls
        diagSamples.clear()
        val token = ++diagToken
        DIAG_DELAYS.forEachIndexed { i, d ->
            main.postDelayed({
                if (token != diagToken) return@postDelayed
                sampleOnce(i + 1)
                if (i == DIAG_DELAYS.size - 1) flushDiag("采样结束")
            }, d)
        }
    }

    private fun sampleOnce(index: Int) {
        if (screenW == 0 || screenH == 0) refreshScreenSize()
        val roots = collectRoots()
        if (roots.isEmpty()) return
        val head = buildString {
            append("#").append(index)
            append("  ").append(DIAG_DELAYS.getOrNull(index - 1) ?: 0).append("ms")
            append("  上次判定=").append(lastScanNote.ifEmpty { "未扫描" })
            append("  窗口数=").append(roots.size)
            append('\n')
        }
        val sb = StringBuilder(head)
        roots.forEachIndexed { i, root ->
            sb.append("── 窗口 ").append(i + 1).append(" ──")
            sb.append('\n')
            sb.append(DiagDump.describe(root, screenW, screenH))
        }
        diagSamples.add(sb.toString())
    }

    /** 把关键动作（点击 / 复查结果）写进现场文件，事后能对着时间线看。 */
    private fun diagEvent(line: String) {
        if (diagPkg == null) return
        diagSamples.add("!! " + line + "\n")
    }

    private fun flushDiag(note: String) {
        val pkg = diagPkg ?: return
        diagPkg = null
        diagClass = null
        diagToken++          // 取消还没跑完的采样任务
        if (diagSamples.isEmpty()) return
        val name = DiagDump.save(this, pkg, diagSamples, note)
        diagSamples.clear()
        if (name != null) DebugLog.add("DIAG", "现场已保存 $name")
    }

    // ------------------------------------------------------------------ 诊断报告

    private fun buildReport(): String {
        refreshScreenSize()

        val root = try {
            rootInActiveWindow
        } catch (t: Throwable) {
            null
        }
        val curPkg = root?.packageName?.toString()

        // 当前就在跳跳自己的界面（或读不到窗口）→ 回放最近一次目标应用的快照
        if (root == null || curPkg == packageName) {
            val sb = StringBuilder()
            sb.append("当前前台：").append(curPkg ?: "（跳跳自身 / 无窗口）").append("\n\n")
            val snap = snapshotText
            if (snap == null) {
                sb.append("还没有任何快照。\n\n")
                sb.append("正确用法：打开一个带开屏广告的应用 → 等广告出现 → 切回跳跳 → 再点这个按钮。\n\n")
                sb.append("如果连快照都没有，说明打开那个应用时服务根本没被触发，请去看「运行日志」。")
            } else {
                val ago = (SystemClock.uptimeMillis() - snapshotAt) / 1000
                sb.append("你最近一次打开目标应用时的识别结果（${ago} 秒前采样）：\n\n")
                sb.append(snap)
            }
            return sb.toString()
        }

        // 当前前台是别的应用 → 实时扫描
        val result = Detector.scan(
            root, screenW, screenH, Prefs.effectiveMinScore(this), 130L, curPkg
        )
        val text = buildSnapshotText(curPkg ?: "?", result)
        snapshotPkg = curPkg
        snapshotAt = SystemClock.uptimeMillis()
        snapshotText = text
        return text
    }

    /**
     * 跨设备自检：换一台手机、换一个分辨率、开分屏或显示缩放时，
     * 最容易出问题的就是「坐标系」和「能力位」。这里逐项检查并给出结论。
     */
    private fun buildSelfCheck(): String {
        refreshScreenSize()

        val sb = StringBuilder()
        val problems = ArrayList<String>()

        deviceProfile?.let {
            sb.append(it.summary()).append("\n\n")
        }

        sb.append("系统    Android ").append(Build.VERSION.RELEASE)
            .append("（API ").append(Build.VERSION.SDK_INT).append("）\n")

        val dm = resources.displayMetrics
        sb.append("屏幕    ").append(screenW).append(" x ").append(screenH)
            .append("，").append(dm.densityDpi).append("dpi（")
            .append(String.format(Locale.US, "%.2f", dm.density)).append("x）\n")

        sb.append("服务    ").append(if (instance != null) "运行中 ✓" else "未运行 ✗").append("\n")

        // 能力位
        val caps = runCatching { serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
        val canRead = caps and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0
        val canGesture = caps and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0
        sb.append("能力    读取窗口 ")
            .append(if (canRead) "✓" else "✗")
            .append("    手势点击 ")
            .append(if (canGesture) "✓" else "✗（仅影响兜底，主路径不受影响）")
            .append("\n")
        if (!canRead) problems.add("系统没授予「读取窗口内容」，任何应用都跳不过")

        // 窗口
        val roots = collectRoots()
        sb.append("窗口    ").append(roots.size).append(" 个可访问\n")
        if (roots.isEmpty()) problems.add("读不到任何窗口：可能处于锁屏，或系统限制了无障碍读取")

        // 坐标系一致性
        val root = roots.firstOrNull()
        if (root != null) {
            val r = Rect()
            runCatching { root.getBoundsInScreen(r) }
            val near = abs(r.width() - screenW) <= screenW * 0.08f &&
                    abs(r.height() - screenH) <= screenH * 0.08f
            sb.append("坐标    窗口 ").append(r.width()).append(" x ").append(r.height())
                .append("    屏幕 ").append(screenW).append(" x ").append(screenH)
            sb.append(if (near) "    ✓ 一致\n" else "    ⚠ 不一致\n")
            if (!near) {
                if (r.width() > 0) screenW = maxOf(screenW, r.width())
                if (r.height() > 0) screenH = maxOf(screenH, r.height())
                sb.append("        已自动校准为 ").append(screenW).append(" x ").append(screenH)
                    .append("（角上判断按新尺寸计算）\n")
            }
        }

        // 结论
        sb.append("\n")
        if (problems.isEmpty()) {
            sb.append("结论    全部通过，可以在本机正常跳过广告。\n\n")
            sb.append("提示：想实机确认，回到主界面点「跑一次自测」，")
            sb.append("弹出模拟广告页后应在 1 秒内自动关闭，并出现「成功跳过广告！」气泡。")
        } else {
            sb.append("结论    发现 ").append(problems.size).append(" 个问题：\n")
            problems.forEach { sb.append("  · ").append(it).append("\n") }
            sb.append("\n先看「运行日志」里最后几条 [SVC]/[SCAN] 记录。")
        }
        return sb.toString()
    }

    /** 把一次扫描结果渲染成可读文本，同时用于快照和实时报告。 */
    private fun buildSnapshotText(pkg: String, r: Detector.ScanResult): String {
        val sb = StringBuilder()
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        sb.append("目标应用：").append(pkg).append("（").append(appLabel(pkg)).append("）\n")
        sb.append("采样时间：").append(time).append("\n")
        sb.append("屏幕：").append(screenW).append("x").append(screenH)
        sb.append("   阈值：").append(Prefs.effectiveMinScore(this))
        if (Prefs.loose(this)) sb.append("（宽松）")
        sb.append("\n")
        learnedRule?.let {
            sb.append("记忆规则：").append(it.title()).append("（累计 ").append(it.hits).append(" 次）\n")
        }
        sb.append(r.summary()).append("\n\n")

        if (r.top.isEmpty()) {
            sb.append("没有找到任何可疑控件。\n")
            sb.append("如果屏幕上确实有「跳过」，说明它是自绘 / 视频层，无障碍读不到节点，只能靠「激进兜底」。\n")
            return sb.toString()
        }

        r.top.forEachIndexed { i, c ->
            val clickable = runCatching { c.node.isClickable }.getOrDefault(false)
            val visible = runCatching { c.node.isVisibleToUser }.getOrDefault(false)
            sb.append("#").append(i + 1)
                .append("  [").append(c.tier).append("] ")
                .append(c.score).append(" 分  「").append(c.label).append("」\n")
            sb.append("    依据 = ").append(c.reason)
                .append("   id = ").append(c.idName.ifEmpty { "—" }).append("\n")
            sb.append("    区域 = [").append(c.rect.left).append(",").append(c.rect.top)
                .append(" → ").append(c.rect.right).append(",").append(c.rect.bottom).append("]")
            sb.append("  clickable=").append(clickable).append(" visible=").append(visible).append("\n")
        }
        sb.append("\n规则：STRONG 文本精确命中直接认；HINT 需 ≥55 分；")
        sb.append("WEAK（裸数字/×）还必须同时满足「在四角 + 有 id/描述佐证 + 整页判定为广告页」。")
        return sb.toString()
    }

    // ------------------------------------------------------------------ 中下方气泡提示

    /**
     * 用 TYPE_ACCESSIBILITY_OVERLAY 直接挂一个悬浮层，不需要悬浮窗权限，
     * 位置固定在屏幕水平居中、垂直靠下（约 70% 处），2 秒后淡出。
     */
    // ------------------------------------------------------------------
    // 「这次好像没跳过去」轻提示（v1.21.10）
    //
    // 应用不联网，反馈只能靠用户主动发。但绝大多数人不会自己去翻那个入口，
    // 所以在他真正遇到失败的那次顺手提一句 —— 只提一次，不劝、不弹窗。
    //
    // 触发时机：扫描窗口结束、判定为广告页、却没命中。此刻用户刚看完一个
    // 没被跳过的广告，正是最想反馈的时候。
    // ------------------------------------------------------------------

    /** 本轮窗口是否已经提示过，避免一秒一条。 */
    private var hintShownThisWindow = false
    private var lastHintPkg: String? = null
    private var lastHintAt = 0L
    private var hintView: android.view.View? = null
    /** 气泡占着位置时，提示条往后挪一次；挪过一次就不再折腾（气泡最长 2.6 秒）。 */
    private var hintDeferred = false
    private var hintToken = 0

    /** 同一次失败只提示一次；同一应用 6 小时内、全局 24 小时内都有上限。 */
    private fun maybeHintFeedback(pkg: String) {
        if (!Prefs.feedbackHint(this)) return
        val now = System.currentTimeMillis()
        if (pkg == lastHintPkg && now - lastHintAt < HINT_SAME_PKG_MS) return
        if (now - Prefs.lastHintAt(this) < HINT_GLOBAL_MS) return
        if (Prefs.hintCountToday(this) >= HINT_MAX_PER_DAY) return
        if (hintView != null) return          // 已经有一条挂着，别叠

        // v1.24.4：状态气泡也在这块区域，两条同时出现就是「叠在一起」。
        // 让提示条等气泡走完再来（2.8 秒够气泡淡出）；等一次还撞上就这一轮不弹，下次失败还有机会。
        if (bubble.isShowing) {
            if (!hintDeferred) {
                hintDeferred = true
                main.postDelayed({ hintDeferred = false; maybeHintFeedback(pkg) }, 2_800L)
            }
            return
        }

        lastHintPkg = pkg
        lastHintAt = now
        Prefs.markHint(this)
        showFeedbackHint(pkg)
    }

    private fun showFeedbackHint(pkg: String) {
        removeFeedbackHint()
        val wm = getSystemService(WindowManager::class.java) ?: return
        if (screenW == 0 || screenH == 0) refreshScreenSize()

        val view = runCatching {
            LayoutInflater.from(this).inflate(R.layout.view_feedback_hint, null)
        }.getOrNull() ?: return

        view.findViewById<android.view.View>(R.id.btnHintClose)?.setOnClickListener {
            removeFeedbackHint()
        }
        view.findViewById<android.view.View>(R.id.btnHintFeedback)?.setOnClickListener {
            removeFeedbackHint()
            // 拉起主界面并直接打开反馈对话框。用 NEW_TASK，服务里没有 Activity 栈。
            runCatching {
                val i = android.content.Intent(this, MainActivity::class.java).apply {
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(MainActivity.EXTRA_OPEN_FEEDBACK, true)
                }
                startActivity(i)
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // 比「成功跳过」气泡再高一点，避免和它抢同一个位置
            y = maxOf((screenH * 0.135f).toInt(), dp(104))
        }

        val added = runCatching {
            wm.addView(view, lp)
            true
        }.getOrDefault(false)
        if (!added) {
            DebugLog.add("HINT", "提示条挂载失败")
            return
        }
        hintView = view
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(180L).start()
        DebugLog.add("HINT", "$pkg 没跳过，已提示可生成反馈")

        val token = ++hintToken
        main.postDelayed({
            if (token != hintToken) return@postDelayed
            removeFeedbackHint()
        }, HINT_SHOW_MS)
    }

    private fun removeFeedbackHint() {
        val v = hintView ?: return
        hintView = null
        hintToken++
        runCatching { getSystemService(WindowManager::class.java)?.removeView(v) }
    }

    // ------------------------------------------------------------------ 底部气泡

    private fun showSkipBubble() {
        // 成功跳过：绿色对勾 + 「成功跳过广告！」
        bubble.show(getString(R.string.toast_skipped), R.drawable.ic_check, SkipTuning.BUBBLE_MS_SKIP)
    }

    /**
     * 底部气泡的统一入口（v1.24.4 起渲染逻辑在 [BubbleUi]）。
     *
     * 位置、圆角、字号、进出动画和「成功跳过」那条完全一致 —— 用户看到的永远是
     * 「同一条提示在换字」，而不是屏幕上又多出来一行东西；连着来时后一条直接替换前一条。
     */
    private fun showBubble(
        text: String,
        iconRes: Int = R.drawable.ic_check,
        holdMs: Long = SkipTuning.BUBBLE_MS_SKIP
    ) {
        bubble.show(text, iconRes, holdMs)
    }

    private fun removeBubble() {
        bubble.hide()
    }

    // ------------------------------------------------------------------ 工具

    private fun refreshScreenSize() {
        val wm = getSystemService(WindowManager::class.java) ?: return
        var w = 0
        var h = 0

        // 以 Display.getRealSize() 为准。
        //
        // v1.21.2 真机踩到：无障碍服务没有界面，它的 resources.configuration 和
        // WindowMetrics 可能是**上一次旋转留下的旧值**。实测显示已经回到 1440x3200，
        // 服务仍然认为自己是 3200x1440（方向 2），于是盲点算出 (2880, 204)，
        // x 直接跑到屏幕外，被夹到边缘 → 点在广告本体上（连 10 轮 MISCLICK）。
        // getRealSize 反映的是「这块屏现在多大」，不受服务自身配置缓存影响。
        @Suppress("DEPRECATION")
        runCatching {
            val p = Point()
            wm.defaultDisplay.getRealSize(p)
            if (p.x > 0 && p.y > 0) {
                w = p.x
                h = p.y
            }
        }

        if (w <= 0 || h <= 0) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val b = wm.maximumWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        w = b.width()
                        h = b.height()
                    }
                }
                if (w <= 0) {
                    runCatching {
                        val b = wm.currentWindowMetrics.bounds
                        if (b.width() > 0 && b.height() > 0) {
                            w = b.width()
                            h = b.height()
                        }
                    }
                }
            }
        }
        if (w <= 0 || h <= 0) return

        if (w != screenW || h != screenH) {
            DebugLog.add("CFG", "屏幕尺寸 ${screenW}x$screenH -> ${w}x$h")
        }
        screenW = w
        screenH = h
    }

    /**
     * 跨设备自适应：用当前窗口根节点的实际 bounds 校准屏幕坐标系。
     *
     * 某些 ROM / 分屏 / 折叠屏 / 显示缩放下，WindowMetrics 给出的尺寸和
     * getBoundsInScreen 的坐标系并不一致，会导致「右上角判断偏到屏幕外」，
     * 表现为明明在角上却识别不到。这里以实际窗口尺寸为准修正。
     *
     * v1.21.2：必须**两个方向都**明显更大才校准，并且只增不减。
     * 原来用 `||`（任一轴超过 8% 就整体替换），真机上出现了来回横跳：
     * 3200x1440 → 1449x3198 → 3200x1440，屏幕尺寸一直在抖，
     * 每一拍的角落判定和盲点坐标都建在一个随机尺寸上。
     */
    private fun calibrateFromRoot(root: AccessibilityNodeInfo) {
        val r = Rect()
        runCatching { root.getBoundsInScreen(r) }
        if (r.width() <= 0 || r.height() <= 0) return
        if (screenW <= 0 || screenH <= 0) return
        val wider = r.width() > screenW * 1.08f
        val taller = r.height() > screenH * 1.08f
        if (!wider || !taller) return
        DebugLog.add(
            "CALIB",
            "坐标系校准 ${screenW}x$screenH -> ${r.width()}x${r.height()}"
        )
        screenW = r.width()
        screenH = r.height()
    }

    @Suppress("DEPRECATION")
    private fun resolveLaunchers(): Set<String> {
        val out = HashSet<String>()
        val pm = packageManager
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        runCatching {
            pm.queryIntentActivities(home, PackageManager.MATCH_ALL)
                .forEach { out.add(it.activityInfo.packageName) }
        }
        out.add("android")
        out.add("com.android.systemui")
        return out
    }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /**
     * 盲点落点自检（v1.24.5）：这一点下面是不是应用自己的按钮。
     *
     * 命中「可点击 + 带文字 + 文字不像跳过」的节点就返回那段文字，否则 null。
     * 取面积最小的那个命中节点，因为广告里的跳过键常常盖在更大的容器上面。
     */
    private fun pointHitsOwnButton(x: Float, y: Float): String? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        var best: String? = null
        var bestArea = Long.MAX_VALUE
        // 复用一个 Rect：这个函数在一次点击前会走几百个节点，逐节点 new 是白给的 GC。
        val b = Rect()
        while (stack.isNotEmpty() && visited < 600) {
            val n = stack.removeLast()
            visited++
            if (n.isClickable) {
                n.getBoundsInScreen(b)
                if (x >= b.left && x < b.right && y >= b.top && y < b.bottom) {
                    val t = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()
                    val area = b.width().toLong() * b.height().toLong()
                    if (t.isNotEmpty() && !looksLikeSkipLabel(t) && area in 0 until bestArea) {
                        best = t
                        bestArea = area
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
        }
        return best
    }

    private fun looksLikeSkipLabel(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        if (t.contains("跳过") || t.contains("跳過") || t.contains("关闭") || t.contains("關閉")) return true
        if (t.lowercase(Locale.ROOT).contains("skip")) return true
        return t == "×" || t == "✕"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }
}



