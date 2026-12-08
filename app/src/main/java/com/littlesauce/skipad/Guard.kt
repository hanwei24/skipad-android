package com.littlesauce.skipad

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * 安全体检与运行期巡检（v1.22.1）。
 *
 * 这里回答一个问题：**这台机器上，我正在用的这个东西还是不是我以为的那个东西。**
 *
 * 拆分原则：
 *  - [fullCheck] 在首启自检里跑一遍，做得细（查包、查路径、查注入），慢一点没关系；
 *  - [quickCheck] 在运行期随机跑，只做「一次读文件 / 一次 socket」级别的检查，
 *    绝不做包名枚举这类可能卡住主线程或触发系统限制的操作；
 *  - 两者都只**记录 + 提示**，不阻止使用。误伤正常用户（比如自己开了 LSPosed 玩别的模块）
 *    比漏报更难接受 —— 定位是「告诉他这环境有注入，跳跳只读控件树，不会读别的」。
 *
 * 所有检查都是本机只读判断：不联网、不上传、不写任何用户数据。
 */
object Guard {

    data class Item(val title: String, val detail: String, val ok: Boolean)

    private const val NAME = "skipad_guard"
    private const val K_LAST = "last_issue"
    private const val K_LAST_AT = "last_issue_at"
    private const val K_WATCHED = "watched"

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ 单项检查

    /** 本机是不是 rooted。命中只说明「有 root 能力」，不代表被篡改。 */
    private fun rootHints(): String? {
        val paths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/data/local/su", "/data/local/bin/su", "/data/local/xbin/su",
            "/system/sd/xbin/su", "/system/bin/failsafe/su"
        )
        for (p in paths) {
            if (runCatching { File(p).exists() }.getOrDefault(false)) return p
        }
        // Magisk / KernelSU 的常见痕迹
        val dirs = listOf("/sbin/.magisk", "/data/adb/modules", "/data/adb/ksu")
        for (d in dirs) {
            if (runCatching { File(d).exists() }.getOrDefault(false)) return d
        }
        return null
    }

    /** 调试器附着 / ptrace / hook 模块。返回具体线索，命中即视为可疑。 */
    private fun hookHints(): String? {
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) return "调试器已附着"

        runCatching {
            File("/proc/self/status").readLines().forEach { line ->
                if (line.startsWith("TracerPid:")) {
                    val pid = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    if (pid != 0) return "有进程在跟踪本应用（TracerPid=$pid）"
                }
            }
        }
        runCatching {
            File("/proc/self/maps").readLines().forEach { line ->
                val low = line.lowercase(Locale.ROOT)
                for (k in listOf("frida", "xposed", "lsposed", "substrate", "libepic", "riru")) {
                    if (low.contains(k)) return "内存里加载了 hook 框架（$k）"
                }
            }
        }
        runCatching {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", 27042), 120)
                return "本地 27042 端口开着（frida-server 默认端口）"
            }
        }
        return null
    }

    /** 常用的 hook 框架是否装着。Android 11+ 查不到就是查不到，不当作异常。 */
    private fun hookPkgs(ctx: Context): String? {
        val pkgs = listOf(
            "de.robv.android.xposed.installer",
            "org.lsposed.manager",
            "org.meowcat.edxposed.manager",
            "com.saurik.substrate"
        )
        for (p in pkgs) {
            val found = runCatching {
                ctx.packageManager.getPackageInfo(p, 0)
                true
            }.getOrDefault(false)
            if (found) return p.substringAfterLast('.').ifEmpty { p }
        }
        return null
    }

    private fun emulatorHint(): String? {
        val f = Build.FINGERPRINT.lowercase(Locale.ROOT)
        val m = Build.MODEL.lowercase(Locale.ROOT)
        val p = Build.PRODUCT.lowercase(Locale.ROOT)
        return when {
            f.startsWith("generic") || f.contains("vbox") || f.contains("emulator") -> "指纹像模拟器"
            m.contains("sdk") || m.contains("emulator") || p.contains("sdk") -> "机型像模拟器"
            Build.HARDWARE.lowercase(Locale.ROOT).let { it == "goldfish" || it == "ranchu" } -> "硬件名是模拟器"
            else -> null
        }
    }

    /**
     * 无障碍劫持检查：除了我们，还有谁开着无障碍。
     *
     * 无障碍服务能读整个界面树、能代点。如果一个来路不明的应用也开着，
     * 它既能读到跳跳正在读的东西，也能把点击导到别处。
     * 这里不列黑名单（黑名单永远列不全），只老实报「还有几个、都是谁」。
     */
    private fun otherA11y(ctx: Context): String? {
        val am = runCatching {
            ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
        }.getOrNull() ?: return null
        val list = runCatching {
            am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
        }.getOrNull() ?: return null
        val others = list.mapNotNull { it.resolveInfo?.serviceInfo?.packageName }
            .filter { it != ctx.packageName }
            .distinct()
        if (others.isEmpty()) return null
        return "还有 ${others.size} 个应用开着无障碍（${others.joinToString("、")}），它们也能读屏、也能代点"
    }

    /**
     * 可疑的可执行映射段。
     *
     * 判据只用三条硬事实：
     *  1. 有 rwxp（可读可写可执行）的段 —— 代码注入最典型的形态；
     *  2. 有代码从 `/data/local/tmp` 加载 —— 那是任何人都能写的目录；
     *  3. 有代码从存储卡目录加载 —— 同理。
     * 不做「关键字像 frida」这种猜测，避免把正常 so 误报成注入。
     */
    private fun suspiciousMaps(): String? {
        val f = File("/proc/self/maps")
        if (!f.canRead()) return null
        var tmp = 0
        var sd = 0
        var rwx = 0
        runCatching {
            f.forEachLine { line ->
                if (line.contains("/data/local/tmp/")) tmp++
                if (line.contains("/sdcard/") || line.contains("/storage/emulated/")) sd++
                val perms = line.substringAfter(' ', "").substringBefore(' ')
                if (perms.length >= 4 && perms[0] == 'r' && perms[1] == 'w' && perms[2] == 'x') rwx++
            }
        }
        return when {
            rwx > 0 -> "有 $rwx 段内存可写又可执行，这是代码注入最常见的样子"
            tmp > 0 -> "有 $tmp 段代码从 /data/local/tmp 加载（那个目录谁都能写）"
            sd > 0 -> "有 $sd 段代码从存储卡目录加载"
            else -> null
        }
    }

    /** SELinux 被关掉（enforce=0）意味着内核那一层强制访问控制已经不作数了。 */
    private fun selinuxOff(): Boolean =
        runCatching { File("/sys/fs/selinux/enforce").readText().trim() == "0" }.getOrDefault(false)

    private val DEBUG_PORTS = intArrayOf(27042, 27043, 23946, 5037)

    /**
     * 本机调试端口是否有人监听。
     * 27042/27043=Frida，23946=IDA，5037=adb —— 都不是普通用户会开的东西。
     */
    private fun debugPortOpen(): String? {
        for (p in DEBUG_PORTS) {
            val open = runCatching {
                Socket().use { s -> s.connect(InetSocketAddress("127.0.0.1", p), 120); true }
            }.getOrDefault(false)
            if (open) {
                val who = when (p) {
                    27042, 27043 -> "Frida"
                    23946 -> "IDA 调试器"
                    5037 -> "adb 转发"
                    else -> "调试器"
                }
                return "$who 在本机 $p 端口上监听着"
            }
        }
        return null
    }

    /**
     * 是不是被装进了「多开 / 虚拟容器」（VirtualApp、双开助手这类）。
     * 判据：安装包不在 /data/app 下。容器里的应用经常带着被改写的路径跑。
     */
    private fun clonedContainer(ctx: Context): String? {
        val src = runCatching { ctx.applicationInfo.sourceDir }.getOrNull() ?: return null
        if (!src.startsWith("/data/app/")) return "安装包路径不在系统应用目录下：$src"
        return null
    }

    // ------------------------------------------------------------ 对外：一次性体检
    /**
     * 首启自检用的完整版。每一项都给出「是什么 + 意味着什么」，
     * 而不是只给一个红叉让用户猜。
     */
    fun fullCheck(ctx: Context): List<Item> {
        val out = ArrayList<Item>(8)

        // 1. 签名
        val official = runCatching { Integrity.isOfficialSignature(ctx) }.getOrDefault(false)
        out.add(
            if (official) Item("安装包签名", "与官方指纹一致，未被二次打包", true)
            else Item("安装包签名", "与官方指纹不一致：这个 APK 不是官方发布的，别在这上面授权无障碍", false)
        )

        // 2. 调试 / 注入
        val hook = hookHints()
        out.add(
            if (hook == null) Item("调试与注入", "没有调试器、没有 hook 框架在动这个进程", true)
            else Item("调试与注入", "$hook —— 你的操作可能被第三方看到，建议关掉后重开", false)
        )

        // 3. hook 框架包
        val hp = hookPkgs(ctx)
        out.add(
            if (hp == null) Item("Hook 框架", "没有装常见的 Xposed / LSPosed 管理器", true)
            else Item("Hook 框架", "装了 $hp —— 它有能力改写任何应用的行为，包括这个", false)
        )

        // 4. root
        val root = rootHints()
        out.add(
            if (root == null) Item("Root 痕迹", "没找到 su 或 Magisk 痕迹", true)
            else Item("Root 痕迹", "发现 $root —— 有 root 就有能力改这个应用，只是提示，不影响使用", false)
        )

        // 5. 模拟器
        val emu = emulatorHint()
        out.add(
            if (emu == null) Item("真机校验", "真机环境", true)
            else Item("真机校验", "$emu —— 模拟器上无障碍行为不可靠，跳不过属正常", false)
        )

        // 6. 无障碍是否真在跑
        val running = SkipAdService.state(ctx) == SkipAdService.State.RUNNING
        out.add(
            if (running) Item("无障碍服务", "运行中", true)
            else Item("无障碍服务", "未开启：不开它，识别和点击都不会发生", false)
        )

        // 7. 网络权限（离线版必须没有）
        val hasNet = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.any { it == android.Manifest.permission.INTERNET } ?: false
        }.getOrDefault(false)
        out.add(
            if (BuildConfig.ONLINE) {
                if (hasNet) Item("网络权限", "联网版：有网络权限，只在你点「同步」时用", true)
                else Item("网络权限", "联网版却没有网络权限，这个包不对", false)
            } else {
                if (!hasNet) Item("网络权限", "离线版：APK 里没有联网权限，系统层面就出不去", true)
                else Item("网络权限", "离线版却有网络权限，这个包不对", false)
            }
        )

        // 8. 内存可执行段（注入形态）
        val maps = suspiciousMaps()
        out.add(
            if (maps == null) Item("内存注入", "没有可写可执行的匿名段，没有从临时目录加载代码", true)
            else Item("内存注入", "$maps —— 建议重装官方包并关掉可疑模块后复查", false)
        )

        // 9. 调试端口
        val port = debugPortOpen()
        out.add(
            if (port == null) Item("调试端口", "27042 / 23946 / 5037 都没人监听", true)
            else Item("调试端口", "$port —— 有工具能直接在运行时改这个进程", false)
        )

        // 10. SELinux
        out.add(
            if (!selinuxOff()) Item("SELinux", "开着（内核强制访问控制生效）", true)
            else Item("SELinux", "被关了（enforce=0）—— 内核那层保护已经不作数", false)
        )

        // 11. 无障碍劫持
        val a11y = otherA11y(ctx)
        out.add(
            if (a11y == null) Item("无障碍独占", "只有本应用开着无障碍服务", true)
            else Item("无障碍独占", a11y, false)
        )

        // 12. 多开 / 虚拟容器
        val clone = clonedContainer(ctx)
        out.add(
            if (clone == null) Item("安装来源", "安装在系统应用目录下，不是被装进多开容器", true)
            else Item("安装来源", "$clone —— 可能被装进了多开/双开容器", false)
        )

        return out
    }

    /**
     * 完整报告的纯文本版，给「安全检查报告」和自查用。
     *
     * 刻意不含任何用户数据：没有已安装应用列表、没有屏幕内容、没有账号信息。
     * 只有「环境事实 + 判定结论」，复制出去给谁看都不泄露隐私。
     */
    fun fullReport(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("跳跳 · 安全自检报告\n")
        sb.append("版本 ").append(BuildConfig.VERSION_NAME)
            .append(" (").append(BuildConfig.VERSION_CODE).append(")")
            .append(" · ").append(if (BuildConfig.ONLINE) "联网版" else "离线版")
            .append(" · 调试日志").append(if (Prefs.diag(ctx)) "开" else "关")
            .append('\n')
        sb.append("机型 ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("生成 ").append(
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(java.util.Date())
        ).append('\n')
        sb.append("--------\n")
        var bad = 0
        for (it in fullCheck(ctx)) {
            sb.append(if (it.ok) "[通过] " else "[注意] ")
                .append(it.title).append("：").append(it.detail).append('\n')
            if (!it.ok) bad++
        }
        sb.append("--------\n")
        sb.append(if (bad == 0) "结论：没有发现异常。\n" else "结论：$bad 项需要注意（见上）。\n")
        sb.append("以上全部是本机只读检查：不联网、不上传、不读页面内容。\n")
        sb.append("诚实说明：同进程内的注入（Frida / 内联 hook）理论上可以连这段检查一起改写，\n")
        sb.append("所以这份报告能证明「发现了什么」，不能证明「一定没被动过手」。\n")
        return sb.toString()
    }

    // ------------------------------------------------------------ 对外：运行期巡检

    /**
     * 运行期的轻量检查。只做「读一个文件 / 连一次本地端口」，不做包查询。
     * 返回第一条命中的问题描述，全干净返回 null。
     */
    fun quickCheck(ctx: Context): String? {
        hookHints()?.let { return it }
        suspiciousMaps()?.let { return it }
        debugPortOpen()?.let { return it }
        if (selinuxOff()) return "SELinux 被关掉了（enforce=0）"
        rootHints()?.let { if (Prefs.diag(ctx)) return "root 痕迹：$it" }
        if (!runCatching { Integrity.isOfficialSignature(ctx) }.getOrDefault(true)) {
            return "安装包签名与官方不一致"
        }
        return null
    }

    /**
     * 起一个随机巡检：首次 3 分钟后，之后每次间隔 3~7 分钟随机。
     *
     * 为什么要随机：固定周期容易被针对（知道每 60 秒查一次，就在两次之间动手）。
     * 为什么不做重活：无障碍服务是常驻的，任何卡顿都会被用户感知成「跳广告变慢了」。
     */
    fun watch(service: SkipAdService) {
        if (sp(service).getBoolean(K_WATCHED, false)) return
        if (!Prefs.diag(service) && !Prefs.enabled(service)) return
        sp(service).edit().putBoolean(K_WATCHED, true).apply()

        val handler = Handler(Looper.getMainLooper())
        val task = object : Runnable {
            override fun run() {
                val issue = runCatching { quickCheck(service) }.getOrNull()
                if (issue != null) {
                    record(service, issue)
                    DebugLog.add("GUARD", "巡检发现异常：$issue")
                }
                handler.postDelayed(this, (180_000L..420_000L).random())
            }
        }
        handler.postDelayed(task, 180_000L)
    }

    private fun record(ctx: Context, issue: String) {
        sp(ctx).edit()
            .putString(K_LAST, issue)
            .putLong(K_LAST_AT, System.currentTimeMillis())
            .apply()
    }

    /** 首页警示卡用：上次巡检发现的问题（30 分钟内有意义）。 */
    fun lastIssue(ctx: Context): String? {
        val s = sp(ctx).getString(K_LAST, null) ?: return null
        val at = sp(ctx).getLong(K_LAST_AT, 0L)
        if (System.currentTimeMillis() - at > 30 * 60 * 1000L) return null
        return s
    }

    fun clearIssue(ctx: Context) {
        sp(ctx).edit().remove(K_LAST).remove(K_LAST_AT).apply()
    }
}
