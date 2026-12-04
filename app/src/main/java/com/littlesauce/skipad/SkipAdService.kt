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
        private const val MAIN_PAGE_GUARD_MS = 1200L
        /** 刚跳完广告后，紧接着的那个窗口只扫这么久（防止在应用内部误点）。 */
        private const val POST_AD_WINDOW_MS = 1200L
        /** 同一应用内部换页面时只扫这么久（开屏广告只在启动/刻意跳转时出现，没必要扫 10 秒）。 */
        private const val IN_APP_WINDOW_MS = 2500L
        private const val CLICK_COOLDOWN_MS = 1200L
        private const val SAME_TARGET_GUARD_MS = 3000L
        /** 点完之后多久回头确认「按钮真的没了」，确认过了才写进记忆。 */
        private const val LEARN_VERIFY_MS = 1200L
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
    /** 「页面不像广告，跳过点击」只记一次，避免刷日志。 */
    private var clickBlockedLogged = false

    /** 上一次成功跳过的时间与包名：刚跳完紧接着切换的窗口只扫一小会儿，避免在应用内部继续点。 */
    private var lastSkipPkg: String? = null
    private var lastSkipAt = 0L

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

        // 注意：这里刻意不再 setServiceInfo。
        // 之前在这里覆盖 serviceInfo 会把 XML 里声明的 capabilities
        // （CAN_PERFORM_GESTURES 0x10）和事件订阅搞坏，导致服务绑定成功
        // 但收不到任何 accessibilityEvent。全部依赖 accessibility_service_config.xml。

        launchers = resolveLaunchers()
        refreshScreenSize()
        Prefs.initDefaults(this)
        Prefs.migrateForFlavor(this)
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
            // 这时候不能 stopScan，否则靶子页的扫描会被自己打断。
            // 但扫描已经结束（例如退出后又重新进入靶子页）时要清掉窗口缓存，
            // 否则会一直被当成「同一个窗口」而不再重扫。
            if (activePkg == packageName && scanning) return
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

        val windowChanged = pkg != activePkg || (cls != null && cls != activeClass)

        if (windowChanged) {
            // 新的应用或同一应用里换了一个页面 → 重新开一轮扫描窗口。
            // 只按包名判断会漏掉「应用内二次跳转看到的插屏/开屏广告」。
            activePkg = pkg
            activeClass = cls
            // 刚跳过广告后的第一个窗口（通常是广告页 → 应用主页）：只扫 1.2 秒，
            // 否则会在已经进入的应用界面里继续按广告逻辑找「跳过」并误点。
            val justSkipped = pkg == lastSkipPkg && SystemClock.uptimeMillis() - lastSkipAt < 3000L
            // 同一应用内部换页面：只扫 2.5 秒。开屏广告只在「启动」或「刻意跳转」时出现，
            // 应用内翻页扫满 10 秒既费电又容易误点。
            val inApp = pkg == activePkg
            val windowMs = when {
                justSkipped -> POST_AD_WINDOW_MS
                inApp -> IN_APP_WINDOW_MS
                else -> Prefs.windowMs(this)
            }
            windowStartAt = SystemClock.uptimeMillis()
            deadline = windowStartAt + windowMs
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
            autoTier = -1
            pendingVerifyAt = 0L
            lastLabel = null
            forceGesture = false
            verifyTried = false
            sawAdPage = false
            scanning = false
            refreshScreenSize()
            learnedRule = if (Prefs.learn(this)) Learned.get(this, pkg) else null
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
        }
    }

    private fun isPkgEnabledChecked(pkg: String): Boolean = Prefs.isPkgEnabled(this, pkg)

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
        tickCount++
        if (now < clickCooldownUntil) return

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
        if (screenW == 0 || screenH == 0) refreshScreenSize()
        roots.firstOrNull()?.let { calibrateFromRoot(it) }

        val minScore = autoThreshold(now)

        var best: Detector.Candidate? = null
        var bestResult: Detector.ScanResult? = null
        var totalVisited = 0
        var adContainerSeen = false
        var blankSeen = false
        var adLabelSeen = false
        var skipWordSeen = false
        var maxInteractive = 0

        val looseGeo = autoTier >= 2
        val lId = learnedRule?.idName
        val lLabel = learnedRule?.label
        val topInset = deviceProfile?.topInset ?: 0
        val bottomInset = deviceProfile?.bottomInset ?: 0
        for (root in roots) {
            val res = runCatching {
                Detector.scan(
                    root, screenW, screenH, minScore, 90L, pkg, looseGeo, lId, lLabel,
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

        // 「这一拍照样像不像广告页」——注意全部用**本拍**信号，不能用累积的 sawAdPage，
        // 否则广告页关掉、同窗口里换成应用主界面之后，仍然会按广告逻辑点。
        val adPageNow = bestResult?.adPage == true
        val pageAdLike = adPageNow || adContainerNow || blankPageNow || adLabelNow || skipWordNow
        // 应用主界面：一堆可点控件，且没有任何广告特征
        val denseAppUi = maxInteractive >= 10 && !adContainerNow && !adLabelNow

        if (sawAdPage || adContainerNow) {
            captureAdTree(
                roots,
                "pkg=$pkg adPage=$sawAdPage container=$adContainerNow " +
                        "best=${best?.let { "${it.tier} ${it.score}「${it.label}」" } ?: "无"} " +
                        "盲点=$smartBlindCount"
            )
        }

        // 已经确定进的是应用主界面（一堆可点控件、没有任何广告特征）→ 立刻收工，
        // 别再扫、更别再点。几乎所有「已经进应用了还在跳广告」都是这里漏掉的。
        if (!hitOnce && denseAppUi && now - windowStartAt > MAIN_PAGE_GUARD_MS) {
            DebugLog.add("SCAN", "$pkg 已是应用主界面（可交互 $maxInteractive），停止扫描")
            scanning = false
            windowGaveUp = true
            return
        }

        // 盲点后广告真的消失了 → 记住这个应用该用第几发锚点
        // （空白页也算「还在」：否则点完立刻就会误判成有效）
        if (pendingBlindAt > 0 && !adContainerNow && !blankPageNow && now - pendingBlindAt < 2600) {
            val p = activePkg
            if (p != null) {
                BlindMemory.record(this, p, pendingBlindIdx)
                DebugLog.add("BLIND", "$p 第${pendingBlindIdx + 1}发锚点有效，已记住")
                diagEvent("盲点第${pendingBlindIdx + 1}发有效，已记住")
            }
            pendingBlindAt = 0L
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

        // 最后一道闸：只允许在「真的像广告页」的界面上点击。
        //   - 广告页判定 / 广告容器 / 空白启动页 → 放行
        //   - 只有「广告字样 / 跳过字样」时，还要求页面不是那种一堆控件的应用主界面
        val allowClick = adPageNow || adContainerNow || blankPageNow ||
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
            learnedRule = Learned.get(this, pkg)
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
        val elapsed = now - windowStartAt
        // 两种可以盲点的页面：
        //   1) 广告容器（整页 0 可点的空壳）—— 最多 4 发；
        //   2) 刚启动时的空白页（知乎那种纯图片开屏）—— 只点 1 发，保守。
        val containerNow = adContainerNow
        val blankNow = sawBlankPage && elapsed in 3500L..6500L && !blankBlindDone
        if (!containerNow && !blankNow) return
        if (now < smartBlindNextAt) return
        if (elapsed < STABLE_WINDOW_MS) return
        if (smartBlindCount >= 4) return
        val anchors = deviceProfile?.anchors() ?: return

        // 这个应用以前第几发有效就从第几发开始试（本地自学习，不需要联网）
        val startIdx = BlindMemory.preferred(this, activePkg ?: "")
        val idx = (startIdx + smartBlindCount) % anchors.size
        val a = anchors[idx]
        smartBlindCount++
        if (blankNow && !containerNow) blankBlindDone = true
        // 第一发等 1.1s 看反应，后面每次隔 1.4s 再补；总共 4 发覆盖到约 4.5s
        smartBlindNextAt = now + if (smartBlindCount == 1) 1100L else 1400L
        pendingBlindIdx = idx
        pendingBlindAt = now
        if (gestureTap(a[0], a[1])) {
            DebugLog.add(
                "BLIND",
                (if (blankNow && !containerNow) "空白启动页，" else "广告容器无按钮，") +
                        "按机型锚点第${smartBlindCount}发 (${a[0].toInt()}, ${a[1].toInt()})"
            )
            diagEvent("盲点第${smartBlindCount}发 (${a[0].toInt()}, ${a[1].toInt()})")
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
        // 上一次无障碍点击没生效 → 这次直接走坐标手势
        if (forceGesture) {
            return gestureFallback(hit)
        }

        var cur: AccessibilityNodeInfo? = hit.node
        var depth = 0
        // 不再要求 isClickable：不少广告 SDK 的跳过控件用 onTouch 处理，
        // 但 WebView / 自定义 View 覆盖了 performAccessibilityAction，直接试一次往往就成。
        while (cur != null && depth <= 6) {
            val done = runCatching {
                cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (done) return true
            if (depth > 0 && cur.isClickable) break
            cur = cur.parent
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

        // 多源取最大值：分屏/小窗下 currentWindowMetrics 只是窗口大小，
        // maximumWindowMetrics 才是整块显示区域。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val b = wm.maximumWindowMetrics.bounds
                if (b.width() > w) w = b.width()
                if (b.height() > h) h = b.height()
            }
            runCatching {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > w) w = b.width()
                if (b.height() > h) h = b.height()
            }
        }
        if (w == 0 || h == 0) {
            @Suppress("DEPRECATION")
            runCatching {
                val p = Point()
                wm.defaultDisplay.getRealSize(p)
                if (p.x > w) w = p.x
                if (p.y > h) h = p.y
            }
        }

        if (w > 0) screenW = w
        if (h > 0) screenH = h
    }

    /**
     * 跨设备自适应：用当前窗口根节点的实际 bounds 校准屏幕坐标系。
     *
     * 某些 ROM / 分屏 / 折叠屏 / 显示缩放下，WindowMetrics 给出的尺寸和
     * getBoundsInScreen 的坐标系并不一致，会导致「右上角判断偏到屏幕外」，
     * 表现为明明在角上却识别不到。这里以实际窗口尺寸为准修正。
     */
    private fun calibrateFromRoot(root: AccessibilityNodeInfo) {
        val r = Rect()
        runCatching { root.getBoundsInScreen(r) }
        if (r.width() <= 0 || r.height() <= 0) return
        if (r.width() > screenW * 1.08f || r.height() > screenH * 1.08f) {
            DebugLog.add(
                "CALIB",
                "坐标系校准 ${screenW}x$screenH -> ${r.width()}x${r.height()}"
            )
            screenW = r.width()
            screenH = r.height()
        }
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



