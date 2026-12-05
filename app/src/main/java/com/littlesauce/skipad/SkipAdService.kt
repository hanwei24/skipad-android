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

    companion object {
        private const val TAG = "SkipAd"

        /** 无障碍服务当前是否已连接（UI 用来显示状态）。 */
        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        private var instance: SkipAdService? = null

        private const val SCAN_INTERVAL_MS = 110L
        /** 开屏前 2.5 秒用更密的节拍，尽量在广告出现的第一时间点掉。 */
        private const val SCAN_INTERVAL_FAST_MS = 80L
        private const val FAST_PHASE_MS = 2500L
        /** 窗口切换后第一拍扫描的延迟：避开系统入场动画（动画期间节点坐标不可靠）。 */
        private const val FIRST_TICK_DELAY_MS = 100L
        /** 窗口进入后多久算「动画结束、bounds 可信」。 */
        private const val STABLE_WINDOW_MS = 450L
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
        private const val CLICK_COOLDOWN_MS = 1200L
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
         */
        private const val POST_AD_BLIND_GUARD_MS = 800L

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

        /** 现场录制的采样时间点（毫秒）。广告一般 1~3 秒内出现，所以前密后疏。 */
        private val DIAG_DELAYS = longArrayOf(250, 600, 1000, 1500, 2200, 3000, 4200)

        /** 永远不处理的目标：桌面、负一屏、系统安装器、浏览器。 */
        private val IGNORED_PKGS = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.miui.personalassistant",
            "com.miui.home",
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

        /** 模拟时挂进度条（无悬浮窗权限也能用，靠无障碍 overlay）。 */
        fun showSimBanner(text: String, onStop: () -> Unit) {
            instance?.showSimBannerInternal(text, onStop)
        }

        fun updateSimBanner(text: String) {
            instance?.updateSimBannerInternal(text)
        }

        /** 更新悬浮条里的进度条（已完成 / 总数）。 */
        fun updateSimProgress(done: Int, total: Int) {
            instance?.updateSimProgressInternal(done, total)
        }

        fun hideSimBanner() {
            instance?.hideSimBannerInternal()
        }

        fun state(ctx: Context): State = when {
            !isServiceEnabled(ctx) -> State.OFF
            !isRunning() -> State.ENABLED_NOT_RUNNING
            else -> State.RUNNING
        }

        fun openAccessibilitySettings(ctx: Context) {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(i) }
        }

        /** 供 UI 调用：对当前屏幕做一次检测并返回可读报告。必须在主线程调用。 */
        fun reportNow(): String {
            val svc = instance ?: return "无障碍服务未连接。\n\n请先在 系统设置 → 无障碍 → 已下载的服务 里打开「跳跳」。"
            return runCatching { svc.buildReport() }
                .getOrElse { "诊断失败: ${it.message}" }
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
            val ok = svc.gestureTap(x, y)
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

    private var lastHitSig: String? = null
    private var lastHitAt = 0L
    private var clickCooldownUntil = 0L
    private var lastRawLogAt = 0L
    private var nullPkgCount = 0

    // 自动化重试相关
    private var autoTier = -1
    private var pendingVerifyAt = 0L
    private var lastLabel: String? = null
    private var forceGesture = false
    private var verifyTried = false
    private var sawAdPage = false

    private var hitOnce = false
    /** 盲点兜底的三发是否已打出（坐标来自实测的机型配置，不是拍脑袋的百分比）。 */
    private val blindFired = BooleanArray(3)
    /** 智能盲点的次数与下次允许时间（点完先等 1.1s 看广告有没有消失，别连着乱点）。 */
    private var smartBlindCount = 0
    private var smartBlindNextAt = 0L
    /** 上一次盲点用的是第几发锚点、什么时候点的：广告消失就算这一发有效。 */
    private var pendingBlindIdx = -1
    private var pendingBlindAt = 0L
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
    /** 盲点真正点下去的那一下：用于事后判断「是哪一发、点在哪个点」起效了。 */
    private var blindClassAtFire: String? = null
    /** 盲点打出去时是哪个应用：跨应用切换不能算作「这一发有效」。 */
    private var blindPkgAtFire: String? = null
    private var blindFireX = -1f
    private var blindFireY = -1f
    private var blindFireIdx = 0
    private var blindFireAt = 0L

    /** 最近一拍页面上的广告字样 / 跳过字样（用于判断"这到底是不是广告页"）。 */
    private var adLabelNow = false
    private var skipWordNow = false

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
    private var sawAdShellContent = false
    /** 见过整屏广告壳但壳里是空的 —— 「先空后有内容」才是广告真的在加载。 */
    private var sawAdShellEmpty = false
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

    /** 系统把我们的手势取消了（能力位缺失 / ROM 限制）→ 之后不再浪费动作。 */
    private var gestureBroken = false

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

    // 中下方气泡提示
    private var bubbleView: View? = null
    private var bubbleToken = 0

    // ------------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        instance = this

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
        // 记下「曾经成功连接过」：覆盖安装 / 被强停之后系统会把本包从
        // enabled_accessibility_services 里删掉，界面要靠这个标记把
        // 「从没开过」和「被系统关掉了」区分开。
        Prefs.setEverBound(this)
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

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> onWindowChanged(event)

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                if (pkg == activePkg && !scanning && !windowGaveUp && SystemClock.uptimeMillis() < deadline) {
                    startScanLoop()
                }
            }
        }
    }

    private fun onWindowChanged(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: run {
            if (nullPkgCount++ == 0) {
                DebugLog.add("EVT", "窗口事件 packageName=null（同类后续不再记录）")
            }
            return
        }

        val cls = event.className?.toString()

        // 自己界面不处理，但自测靶子页面例外
        val isSelfTest = cls?.contains("AdTestActivity") == true
        if (pkg == packageName && !isSelfTest) {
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

        if (pkg in IGNORED_PKGS || pkg in launchers) {
            // v1.21.2 真机踩到：MIUI 安全中心的**悬浮窗**（`securitycenter/.FloatingWindow`，
            // TYPE_SYSTEM_ALERT 那一类）会发一个 pkg=com.miui.securitycenter 的窗口事件。
            // 它盖在应用上面，但真正的前台窗口还是那个应用 —— 旧代码把它当成
            // 「用户离开了应用」，于是 stopScan() + activePkg=null，底下的开屏广告
            // 从此不再被扫，表现就是「这个应用偶尔跳不过」。
            // 判断依据不能只看事件包名，要看 active window 到底是谁。
            val realActive = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (realActive != null && activePkg != null &&
                realActive == activePkg && realActive != pkg
            ) {
                if (!overlayLogged) {
                    overlayLogged = true
                    DebugLog.add("EVT", "$pkg 是浮层（前台仍是 $realActive），继续扫")
                }
                return
            }
            if (activePkg != null) DebugLog.add("EVT", "离开应用到 $pkg")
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
        val reviveByGiveUp = sameWindow && (windowGaveUp || staleWindow) && gaveUpRestarts < 2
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
            val prevHit = hitOnce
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
                justSkipped -> POST_AD_WINDOW_MS
                // 冷启动链上的窗口一律不缩窗（包含最初的冷启动和随后的交棒）
                coldStartWindow -> Prefs.windowMs(this)
                inApp -> IN_APP_WINDOW_MS
                else -> Prefs.windowMs(this)
            }
            windowStartAt = SystemClock.uptimeMillis()
            deadline = windowStartAt + windowMs
            if (coldChain) {
                DebugLog.add("SCAN", "$pkg 冷启动链延续（$prevClass → $cls），本轮仍扫 ${windowMs}ms")
            }
            if (justSkipped) DebugLog.add("SCAN", "$pkg 刚跳完广告，本轮只扫 ${windowMs}ms")
            lastHitSig = null
            hitOnce = false
            blindFired.fill(false)
            smartBlindCount = 0
            smartBlindNextAt = 0L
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
            clickBlockedLogged = false
            overlayLogged = false
            postAdSkipLogged = false
            hintShownThisWindow = false
            // 上一发的盲点结论必须作废。
            //
            // 真机压测抓到的跨轮污染：画面已经换到下一个靶子（甚至下一个应用），
            // 上一发盲点的 pendingBlindAt 才轮到最后结算 —— 此时新页面广告还没出现，
            // 于是 adGone 成立，被误判成「这一发命中了」：置 hitOnce、收短窗口、还给用户
            // 弹了个「成功跳过」。结果新广告根本没扫，用户看到的就是「这次没跳过」。
            // 换窗口就清掉，让结算只对「它自己那一发所在的那个窗口」负责。
            pendingBlindAt = 0L
            pendingBlindIdx = -1
            blindFireX = -1f
            blindFireY = -1f
            autoTier = -1
            pendingVerifyAt = 0L
            lastLabel = null
            forceGesture = false
            verifyTried = false
            sawAdPage = false
            adShellNow = false
            adOverlayNow = false
            sawAdShell = false
            sawAdOverlay = false
            adShellContentNow = false
            sawAdShellContent = false
            sawAdShellEmpty = false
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
            tickCount = 0
            maxScoreSeen = 0
            if (!scanning) startScanLoop(FIRST_TICK_DELAY_MS)
            DebugLog.add("SCAN", "$pkg 同页又收到窗口事件，窗口重新计时")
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
    }

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!scanning) return
            val started = SystemClock.uptimeMillis()
            if (started > deadline) {
                scanning = false
                val p = activePkg
                if (p != null && !hitOnce && tickCount > 8 && sawAdPage) {
                    FailLog.record(
                        this@SkipAdService, p,
                        "判定为广告页但没命中（最高分 $maxScoreSeen「${maxLabelSeen.ifEmpty { "无候选" }}」）"
                    )
                    DebugLog.add("FAIL", "$p 判定为广告页仍未命中，已记录")
                    // 兜底：广告页一直没消失、窗口自己结束了（卡死的情况）。
                    // 正常 3~5 秒的广告走不到这里，它在广告消失那一刻就已经提示过了。
                    if (!hitOnce && !hintShownThisWindow &&
                        started - windowStartAt >= FEEDBACK_HINT_MIN_MS
                    ) {
                        hintShownThisWindow = true
                        runCatching { maybeHintFeedback(p) }
                            .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                    }
                }

                DebugLog.add(
                    "SCAN",
                    "窗口结束 pkg=$p 扫描${tickCount}次 命中=$hitOnce 空root=$nullRootCount " +
                            "最高分=$maxScoreSeen「$maxLabelSeen」"
                )
                flushDiag("窗口结束，命中=$hitOnce 扫描${tickCount}次")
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
            //   · 全程 hitOnce 一直是 false（没点到跳过键）
            // 广告是 3 秒还是 10 秒都不影响这个判断。
            //
            // 另外要求扫过至少 6 拍（约 0.6 秒），避免页面刚切过来的抖动凑出假信号。
            // 注意：这里只能用 tick() 更新过的公开字段（adPageNow 是它内部的局部变量）
            val adGoneNow = !adContainerNow && !blankPageNow && !adShellContentNow &&
                    !adShellNow && !classLooksLikeAd(activeClass)
            if (!hitOnce && !hintShownThisWindow && sawAdPage && adGoneNow &&
                tickCount > 6 && (sawAdContainer || sawBlankPage || sawAdShellContent || sawAdShell)
            ) {
                hintShownThisWindow = true
                activePkg?.let { pkg ->
                    runCatching { maybeHintFeedback(pkg) }
                        .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                }
            }

            val spent = SystemClock.uptimeMillis() - started
            val interval = if (started - windowStartAt < FAST_PHASE_MS) {
                SCAN_INTERVAL_FAST_MS
            } else {
                SCAN_INTERVAL_MS
            }
            main.postDelayed(this, maxOf(40L, interval - spent))
        }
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
        for (root in roots) {
            val res = runCatching {
                Detector.scan(
                    root, screenW, screenH, minScore, SCAN_BUDGET_MS, pkg, looseGeo, lId, lLabel,
                    topInset, bottomInset
                )
            }.getOrElse {
                Detector.ScanResult(null, emptyList(), 0, 0L, false, false, "")
            }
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

        // 排查用：一拍都没找到候选时，把这一拍的规模打出来（判断是「没节点」还是「节点没被认」）
        if (bestResult == null && tickCount % 12 == 0) {
            DebugLog.add(
                "DBG",
                "第${tickCount}拍：窗口=${roots.size} 节点=$totalVisited 超时=$anyTimeout 折叠=$dupSeen " +
                        "壳=$adContainerSeen 壳内容=$shellContentSeen 壳空这次=$shellEmptySeen " +
                        "壳空累计=$sawAdShellEmpty 冷启=$coldStartWindow 盲点=$smartBlindCount " +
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

        if (bestResult?.adPage == true) sawAdPage = true
        if (adContainerSeen) sawAdContainer = true
        if (blankSeen) sawBlankPage = true
        adContainerNow = adContainerSeen
        blankPageNow = blankSeen
        adLabelNow = adLabelSeen
        skipWordNow = skipWordSeen
        adShellNow = shellSeen
        adOverlayNow = overlaySeen
        adShellContentNow = shellContentSeen
        if (shellContentSeen) sawAdShellContent = true
        if (shellEmptySeen) sawAdShellEmpty = true
        if (shellSeen) sawAdShell = true
        if (overlaySeen) sawAdOverlay = true
        // 广告真的在加载：同一轮里先见到壳是空的、之后壳里才有内容。
        // 只有这种「先空后有内容」才敢当作广告在显示；常驻/preload 的空壳不算。
        val shellLoadingNow = shellContentSeen && sawAdShellEmpty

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

        // 「这一拍照样像不像广告页」——注意全部用**本拍**信号，不能用累积的 sawAdPage，
        // 否则广告页关掉、同窗口里换成应用主界面之后，仍然会按广告逻辑点。
        // 广告活动窗口（SplashAdActivity / xxx.advertise.xxx）：类名本身就是硬证据。
        val classAd = classLooksLikeAd(activeClass)
        val adPageNow = bestResult?.adPage == true
        val pageAdLike = adPageNow || adContainerNow || blankPageNow ||
                adLabelNow || skipWordNow || adOverlayNow || classAd
        // 应用主界面：一堆可点控件，且没有任何广告特征。
        // 注意要把「浮层广告壳」和「广告活动窗口」排除掉：百度网盘的开屏浮层
        // 就盖在首页之上，整棵树里照样有首页那十几个可点控件。
        // 「页面上明确写着广告，而且这一拍确实找到跳过类候选 / 跳过字样」——
        // 这是强证据，不该再被"可交互数多"挡死。
        // 百度网盘就是被这条挡死的：浮层广告盖在首页上，可交互 13~17 个，
        // 即使看到「广告」+「跳过 5」也判成"应用主界面"。
        val adEvidence = adLabelNow && (skipWordNow || best != null)
        val denseAppUi = maxInteractive >= 10 &&
                !adContainerNow && !adOverlayNow && !classAd && !adEvidence && !shellLoadingNow

        if (sawAdPage || adContainerNow || adOverlayNow) {
            captureAdTree(
                roots,
                "pkg=$pkg adPage=$sawAdPage container=$adContainerNow " +
                        "best=${best?.let { "${it.tier} ${it.score}「${it.label}」" } ?: "无"} " +
                        "盲点=$smartBlindCount"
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
        if (!hitOnce && denseAppUi && now - windowStartAt > guardMs) {
            DebugLog.add("SCAN", "$pkg 已是应用主界面（可交互 $maxInteractive），停止扫描")
            scanning = false
            windowGaveUp = true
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
        if (pendingBlindAt > 0 && now - pendingBlindAt < 3200) {
            val p = activePkg
            val sameApp = p != null && p == blindPkgAtFire
            val pageChanged = sameApp && activeClass != blindClassAtFire
            // 「广告特征整个没了」也算这一发起效 —— 而且它比 pageChanged 出现得更早。
            //
            // 真机反馈的场景：跳过键在右上角，第一发点中了，广告关掉、应用主界面露出来，
            // 但那一拍的无障碍树还没刷新（或者应用首页常驻 fl_splash_container 这类壳，
            // 整页判定仍然是「广告容器」），于是第二发又打出去，正好点在主界面右上角的
            // 「我的 / 消息 / 扫一扫」上 —— 用户看到的就是「跳过了，但紧接着又点开了个页面」。
            // 三条广告特征同时消失，说明广告确实已经关掉了，立刻收手。
            val adGone = !adContainerNow && !blankPageNow && !adShellContentNow

            if (pageChanged || (adGone && now - pendingBlindAt > 400)) {
                // 「页面真的换了」= 我们这一发确实打中了 → 才敢记学习。
                //
                // 「广告特征消失」不能当命中证据：广告自己播完（3~5 秒）时特征也会消失，
                // 而我们那一发可能压根没点中跳过键。以前两种情况都记进 BlindMemory，
                // 结果就是记下一个**错**的位置，下次从错的地方开始打。
                // 现在只在 pageChanged 时记，adGone 只用来停手和给用户一句提示。
                val certainHit = pageChanged
                if (certainHit && blindFireX >= 0f && screenW > 0 && screenH > 0 && p != null) {
                    BlindMemory.record(
                        this, p, blindFireIdx,
                        blindFireX / screenW, blindFireY / screenH
                    )
                }
                DebugLog.add(
                    "BLIND",
                    "${p ?: "?"} 盲点结束（第${blindFireIdx + 1}发 ${blindFireX.toInt()},${blindFireY.toInt()}）" +
                            if (certainHit) "，页面已切换（记为命中）" else "，广告已消失（不确定是否点中）"
                )
                diagEvent("盲点第${blindFireIdx + 1}发结束，停止补发")
                pendingBlindAt = 0L
                // 不管中没中都要收工：这是「跳过之后又误点」最关键的一道闸。
                // 不置 hitOnce 的话，盲点还会按 0.9/1.1s 的节拍继续补发。
                hitOnce = true
                if (certainHit) {
                    // 明确命中才弹「成功跳过」。
                    if (Prefs.toast(this)) showSkipBubble()
                } else if (!hintShownThisWindow) {
                    // 广告消失了但我们没有「真的点中」的证据 —— 大概率是没跳过、
                    // 广告自己播完了。这正好是用户想反馈的时刻，轻提一句。
                    hintShownThisWindow = true
                    p?.let { pkg ->
                        runCatching { maybeHintFeedback(pkg) }
                            .onFailure { DebugLog.add("ERR", "hint: ${it.message}") }
                    }
                }
                // 还要跨窗口生效：广告若是独立 Activity，关掉时会来一个窗口事件，
                // 而 onWindowChanged 里会把 hitOnce / smartBlindCount 全部重置 ——
                // 那一重置就会原地再打一发，正好落在刚露出来的应用界面上。
                // 记下「刚跳过」，让接下来这个窗口彻底不许盲点（见 maybeSmartBlind 开头）。
                if (p != null) {
                    lastSkipPkg = p
                    lastSkipAt = now
                }
                val tail = now + 400L
                if (tail < deadline) deadline = tail
            } else if (!adContainerNow && !blankPageNow && now - pendingBlindAt > 900) {
                // 广告没了但页面没换：可能只是广告放完了，不记学习，也不继续打点
                pendingBlindAt = 0L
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

        // 自动化验证：点完 900ms 后如果同样的按钮还在，说明无障碍点击没生效，
        // 自动改走坐标手势再试一次，不需要用户手动开关。
        if (pendingVerifyAt > 0 && now >= pendingVerifyAt) {
            pendingVerifyAt = 0L
            val stillThere = best != null && lastLabel != null && best.label == lastLabel
            if (stillThere && !verifyTried) {
                verifyTried = true
                forceGesture = true
                clickCooldownUntil = 0L
                lastHitSig = null
                DebugLog.add("VERIFY", "「${lastLabel}」点击后仍在，自动改用手势重试")
            }
        }

        val hit = best ?: return

        // 冷却期内不点：刚点完的那一下可能正在把界面切走，
        // 这时候再点同一个位置，落到的往往是新露出来的应用控件。
        if (cooling) return

        // 最后一道闸：只允许在「真的像广告页」的界面上点击。
        //   - 广告页判定 / 广告容器 / 空白启动页 → 放行
        //   - 广告壳里「先空后有内容」= 广告正在加载 → 放行（v1.21.1：
        //     百度网盘的跳过键挂在广告壳**外面**，insideAdShell 认不出来，
        //     整页又因为首页那堆控件被判成应用主界面，于是永远点不下去）
        //   - 只有「广告字样 / 跳过字样」时，还要求页面不是那种一堆控件的应用主界面
        val allowClick = adPageNow || adContainerNow || blankPageNow ||
                adOverlayNow || classAd || shellLoadingNow ||
                ((adLabelNow || skipWordNow) && !denseAppUi)
        if (!allowClick) {
            if (!clickBlockedLogged) {
                clickBlockedLogged = true
                DebugLog.add(
                    "SCAN",
                    "$pkg 页面不像广告（可交互 $maxInteractive 广告字样=$adLabelNow 跳过字样=$skipWordNow），跳过点击"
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
        if (sig == lastHitSig && now - lastHitAt < SAME_TARGET_GUARD_MS) return

        val ok = clickCandidate(hit)
        if (ok) {
            lastSkipPkg = pkg
            lastSkipAt = now
            diagEvent(
                "点击「${hit.label}」score=${hit.score} tier=${hit.tier} " +
                        "rect=[${hit.rect.left},${hit.rect.top},${hit.rect.right},${hit.rect.bottom}]"
            )
            hitOnce = true
            lastHitSig = sig
            lastHitAt = now
            lastLabel = hit.label
            pendingVerifyAt = now + 900L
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
            if (Prefs.toast(this)) showSkipBubble()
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
                diagEvent("复查 1.2s：按钮仍在（点击可能没生效）")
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
        if (!Prefs.aggressive(this) || hitOnce) return
        // 冷却期内不补发：上一发可能正在把广告关掉，这时候再点会落到新露出来的应用界面。
        if (now < clickCooldownUntil) return
        // 刚跳过这个应用的广告：不许再盲点（跨窗口生效，理由见 maybeSmartBlind）
        if (justSkippedRecently(now)) return
        // 只有这一轮确实出现过广告页/广告容器才盲点，否则就是在正常应用界面上乱点
        if (!sawAdPage && !adContainerNow) return
        val elapsed = now - windowStartAt
        val schedule = longArrayOf(1500L, 2600L, 3800L)
        val anchors = deviceProfile?.anchors() ?: return
        for (i in schedule.indices) {
            if (elapsed >= schedule[i] && !blindFired[i]) {
                blindFired[i] = true
                val a = anchors[i % anchors.size]
                if (gestureTap(a[0], a[1])) {
                    // 打完就进静默期，等「广告是不是真的没了」这个结论出来（见 tick 里的结算）
                    clickCooldownUntil = now + BLIND_SILENCE_MS
                    // 和智能盲点走同一套结算：这样命中后能弹提示、能记学习，
                    // 也才能在确认打中之后立刻收手（以前这里什么都不记，
                    // 于是激进兜底命中了照样没有「成功跳过」的气泡）。
                    smartBlindCount++
                    pendingBlindIdx = i
                    pendingBlindAt = now
                    blindClassAtFire = activeClass
                    blindPkgAtFire = activePkg
                    blindFireIdx = i
                    blindFireX = a[0]
                    blindFireY = a[1]
                    blindFireAt = now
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
     * 此时按实测机型的内容区锚点轻点，是唯一能点到的办法。命中后 hitOnce 会停手。
     */
    private fun maybeSmartBlind(now: Long) {
        if (!Prefs.smartBlind(this)) return
        if (hitOnce) return
        // 冷却期内不补发（见 maybeAggressive 里同样的理由）
        if (now < clickCooldownUntil) return
        // 刚跳完这个应用的广告 → 这一整个窗口都不许盲点。
        //
        // 真机复现（v1.21.4 的 sandwich 靶子）：右上角「跳过」点中后广告壳被移除，
        // 主界面露出来，同时来了一个窗口事件 —— 而 onWindowChanged 会把
        // hitOnce / smartBlindCount / 各广告标志全部重置，于是又从第一发打起，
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
        val blankNow = blankPageNow && coldStartWindow && elapsed in 3000L..6500L && !blankBlindDone
        val classNow = classLooksLikeAd(activeClass)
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
        val shellContentNow = sawAdShellContent && sawAdShellEmpty &&
                elapsed in 3500L..6500L && smartBlindCount < 1
        if (!containerNow && !blankNow && !classNow && !shellContentNow) return
        if (now < smartBlindNextAt) return
        if (elapsed < STABLE_WINDOW_MS) return
        if (smartBlindCount >= 5) return
        val anchors = deviceProfile?.anchors() ?: return
        val pkg = activePkg ?: ""

        // 这个应用上次是哪一下真的起效了：直接照着那个点打，比"第几发"准
        val learned = if (simulateMode) null else BlindMemory.preferredPoint(this, pkg)
        val useLearned = learned != null && learned.hits >= 1 && smartBlindCount == 0

        val idx: Int
        val x: Float
        val y: Float
        if (useLearned && learned != null) {
            idx = learned.index
            x = learned.relX * screenW
            y = learned.relY * screenH
        } else {
            val startIdx = learned?.index ?: 0
            idx = (startIdx + smartBlindCount) % anchors.size
            val a = anchors[idx]
            x = a[0]
            y = a[1]
        }

        smartBlindCount++
        if (blankNow && !containerNow) blankBlindDone = true
        // 第一发 0.9s 后看反应，之后 1.1s 补一发；五发覆盖到约 5.3s
        smartBlindNextAt = now + if (smartBlindCount == 1) 900L else 1100L
        // 打完立刻进静默期：既挡住别处再点，也挡住自己补下一发，
        // 直到 tick 里结算出「这一发到底有没有把广告打掉」。
        clickCooldownUntil = now + BLIND_SILENCE_MS
        pendingBlindIdx = idx
        pendingBlindAt = now
        blindClassAtFire = activeClass
        blindPkgAtFire = activePkg
        blindFireIdx = idx
        blindFireX = x
        blindFireY = y
        blindFireAt = now

        if (gestureTap(x, y)) {
            DebugLog.add(
                "BLIND",
                when {
                    useLearned -> "用记住的点，"
                    blankNow && !containerNow -> "空白启动页，"
                    containerNow -> "广告容器无按钮，"
                    shellContentNow -> "广告壳有内容但读不到跳过键，"
                    else -> "广告 Activity，"
                } + (if (useLearned) "" else "第${smartBlindCount}发 ") +
                        "(${x.toInt()}, ${y.toInt()})" +
                        " [count=$smartBlindCount cool=${clickCooldownUntil - now}ms " +
                        "skip=${justSkippedRecently(now)}]"
            )
            diagEvent("盲点第${smartBlindCount}发 (${x.toInt()}, ${y.toInt()})")
        }
    }


    // ------------------------------------------------------------------ 点击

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
        if (gestureBroken) return false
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

    private fun gestureTap(x: Float, y: Float): Boolean {
        // 第四道闸：坐标点击是最后一条路径，也必须是可信安装才发。
        if (!trusted) return false
        // 兜底路径最后一道保险：抓到什么坐标都先夹进屏幕，
        // 免得某一拍坐标越界直接把点击甩到屏幕外面去。
        val cx = x.coerceIn(1f, maxOf(1f, screenW - 1f))
        val cy = y.coerceIn(1f, maxOf(1f, screenH - 1f))
        if (cx != x || cy != y) {
            DebugLog.add("CLICK", "坐标越界已夹紧 ($x,$y) -> ($cx,$cy)")
        }
        return runCatching {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val caps = serviceInfo?.capabilities ?: 0
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    DebugLog.add("GEST", "手势已送达 ($cx,$cy)")
                }

                override fun onCancelled(g: GestureDescription?) {
                    gestureBroken = true
                    DebugLog.add("GEST", "手势被系统取消（能力位 $caps），坐标兜底停用")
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
                Capture.line("TREE", "════ $pkg 第 ${d}ms 快照（${roots.size} 个窗口） ════")
                roots.forEachIndexed { i, root ->
                    runCatching {
                        Capture.line("TREE", "窗口 ${i + 1}/${roots.size}\n" + DiagDump.describe(root, screenW, screenH))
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
        if (now - lastCaptureAt < 2500L) return
        lastCaptureAt = now
        Capture.line("TREE", "──────── $note ────────")
        roots.forEachIndexed { i, root ->
            val text = runCatching { DiagDump.describe(root, screenW, screenH) }.getOrNull() ?: return@forEachIndexed
            Capture.line("TREE", "窗口 ${i + 1}/${roots.size}\n$text")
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
    private var hintToken = 0

    /** 同一次失败只提示一次；同一应用 6 小时内、全局 24 小时内都有上限。 */
    private fun maybeHintFeedback(pkg: String) {
        if (!Prefs.feedbackHint(this)) return
        val now = System.currentTimeMillis()
        if (pkg == lastHintPkg && now - lastHintAt < HINT_SAME_PKG_MS) return
        if (now - Prefs.lastHintAt(this) < HINT_GLOBAL_MS) return
        if (Prefs.hintCountToday(this) >= HINT_MAX_PER_DAY) return
        if (hintView != null) return          // 已经有一条挂着，别叠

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
            y = maxOf((screenH * 0.10f).toInt(), dp(76))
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

    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 全面模拟时的进度悬浮条（v1.21.12）
    //
    // 模拟的六个靶子是独立 Activity，会把主界面整个盖住，用户既看不到进度，
    // 也点不到「停止」。所以借无障碍服务挂一条 overlay ——
    // TYPE_ACCESSIBILITY_OVERLAY 不需要悬浮窗权限，是这里唯一干净的办法。
    // ------------------------------------------------------------------

    private var simBannerView: android.view.View? = null

    private fun showSimBannerInternal(text: String, onStop: () -> Unit) {
        hideSimBannerInternal()
        val wm = getSystemService(WindowManager::class.java) ?: return
        if (screenW == 0 || screenH == 0) refreshScreenSize()
        // 必须套一层带 Material 主题的 Context：
        // 服务本身的主题不是 Material3，直接 inflate 带 LinearProgressIndicator 的布局
        // 会在构造时抛异常，而且被 runCatching 吞掉，表现就是「悬浮条完全不出现」。
        val themed = android.view.ContextThemeWrapper(this, R.style.Theme_SkipAd)
        val v = runCatching {
            LayoutInflater.from(themed).inflate(R.layout.view_sim_banner, null)
        }.getOrNull()
        if (v == null) {
            DebugLog.add("SIM", "进度条 inflate 失败")
            return
        }
        v.findViewById<android.widget.TextView>(R.id.tvSimBanner)?.text = text
        v.findViewById<android.view.View>(R.id.btnSimStop)?.setOnClickListener {
            hideSimBannerInternal()
            onStop()
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(60)
        }
        if (runCatching { wm.addView(v, lp); true }.getOrDefault(false)) {
            simBannerView = v
        } else {
            DebugLog.add("SIM", "进度条挂载失败")
        }
    }

    private fun updateSimBannerInternal(text: String) {
        simBannerView?.findViewById<android.widget.TextView>(R.id.tvSimBanner)?.text = text
    }

    /** 更新悬浮条里的进度条（已完成 / 总数）。 */
    private fun updateSimProgressInternal(done: Int, total: Int) {
        val pb = simBannerView
            ?.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.pbSim)
            ?: return
        pb.max = total.coerceAtLeast(1)
        pb.setProgressCompat(done, true)
    }

    private fun hideSimBannerInternal() {
        val v = simBannerView ?: return
        simBannerView = null
        runCatching { getSystemService(WindowManager::class.java)?.removeView(v) }
    }

    // ------------------------------------------------------------------

    private fun showSkipBubble() {
        removeBubble()
        val wm = getSystemService(WindowManager::class.java) ?: return
        if (screenW == 0 || screenH == 0) refreshScreenSize()

        val view = runCatching {
            LayoutInflater.from(this).inflate(R.layout.view_skip_toast, null)
        }.getOrNull() ?: return

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // 贴近底部手势栏，留出一指宽度
            y = maxOf((screenH * 0.085f).toInt(), dp(64))
        }

        val added = runCatching {
            wm.addView(view, lp)
            true
        }.getOrDefault(false)
        if (!added) {
            DebugLog.add("BUBBLE", "气泡挂载失败")
            return
        }

        bubbleView = view
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(150L).start()
        // 留个痕：排查「跳过成功了但没看到提示」时，能区分「没调用」和「调了没显示」
        DebugLog.add("BUBBLE", "已弹出「成功跳过」提示")

        val token = ++bubbleToken
        main.postDelayed({
            if (token != bubbleToken) return@postDelayed
            view.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction { removeBubble() }
                .start()
        }, 2000L)
    }

    private fun removeBubble() {
        bubbleToken++
        val v = bubbleView ?: return
        bubbleView = null
        runCatching {
            getSystemService(WindowManager::class.java)?.removeView(v)
        }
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



