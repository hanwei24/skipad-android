package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 反馈包（v1.21.9）。
 *
 * 这个应用**没有网络权限**，所以没法自动上报 —— 这是刻意的，也是它敢说自己
 * 「永远不会上传你的任何东西」的底气。但代价是：用户装了却跳不过广告时，
 * 作者这边两眼一抹黑。
 *
 * 解法是把「上报」拆成两半：
 *   · 本应用只负责**在本机打包**一份诊断文本（不联网）
 *   · 打包好之后走系统分享面板，由用户自己选微信 / QQ / 邮件发出去
 *
 * 这样两边的诉求都满足：数据从来没有在应用内部离开过设备，
 * 而作者又能拿到真机上到底发生了什么。
 *
 * 包里放什么、为什么：
 *   · 机型 + 系统版本 + 屏幕   → 复现坐标问题的前提（dp 锚点要按实际屏幕算）
 *   · 当前所有开关             → 很多「跳不过」其实是激进兜底被关了
 *   · 学到的规则               → 看看是不是记错了点
 *   · 失败记录                 → 作者已经判定过的失败原因
 *   · 运行日志（环形 300 条）  → 时间线：事件、扫描、点击、放弃
 *   · 现场树                   → **最值钱的东西**：那一刻广告页到底长什么样
 */
object Feedback {

    private const val MAX_TREE_LINES = 160
    private const val MAX_TREE_FILES = 2

    /** 组装反馈文本。纯内存/本地读取，不产生任何网络行为。 */
    fun build(ctx: Context): String {
        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        sb.appendLine("=== 跳跳 SkipAd 反馈包 ===")
        sb.appendLine("生成时间：$now")
        sb.appendLine("提示：把这份文件发给作者（2163629788@qq.com），并补一句")
        sb.appendLine("     「哪个应用跳不过、当时大概是什么广告」，定位会快很多。")
        sb.appendLine()

        // ---------- 设备 ----------
        sb.appendLine("--- 设备 ---")
        sb.appendLine("品牌型号：${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        sb.appendLine("ROM：${Build.DISPLAY}")
        val dp = DeviceProfile.detect(ctx)
        sb.appendLine(
            "屏幕：${dp.screenW}×${dp.screenH}  ${dp.densityDpi}dpi(x${dp.density})  " +
                    "上边距 ${dp.topInset}px  下边距 ${dp.bottomInset}px  导航=${dp.navText}"
        )
        if (dp.knownName != null) sb.appendLine("识别机型：${dp.knownName}（已实测校准=${dp.measured}）")
        sb.appendLine()

        // ---------- 应用 ----------
        sb.appendLine("--- 应用 ---")
        sb.appendLine("包名：${ctx.packageName}")
        sb.appendLine("版本：${BuildConfigCompat.versionName(ctx)}")
        val v = Integrity.check(ctx, deep = false)
        sb.appendLine("签名：${if (v.official) "官方原版" else "⚠ 非官方（${v.fingerprint}）"}")
        sb.appendLine("服务状态：${SkipAdService.state(ctx)}")
        sb.appendLine()

        // ---------- 开关 ----------
        sb.appendLine("--- 当前开关 ---")
        sb.appendLine("总开关 enabled      = ${Prefs.enabled(ctx)}")
        sb.appendLine("跳过提示 toast      = ${Prefs.toast(ctx)}")
        sb.appendLine("手势兜底 gesture    = ${Prefs.gesture(ctx)}")
        sb.appendLine("宽松识别 loose      = ${Prefs.loose(ctx)}")
        sb.appendLine("激进兜底 aggressive = ${Prefs.aggressive(ctx)}")
        sb.appendLine("容器智能盲点        = ${Prefs.smartBlind(ctx)}")
        sb.appendLine("按应用记忆 learn    = ${Prefs.learn(ctx)}")
        sb.appendLine("记录现场 diag       = ${Prefs.diag(ctx)}")
        sb.appendLine("持续记录 capture    = ${Prefs.capture(ctx)}")
        sb.appendLine("识别阈值 minScore   = ${Prefs.effectiveMinScore(ctx)}")
        sb.appendLine()

        // ---------- 学到的规则 ----------
        val rules = runCatching { Learned.all(ctx) }.getOrDefault(emptyList())
        sb.appendLine("--- 记忆规则（${rules.size} 条 / ${rules.map { it.pkg }.distinct().size} 个应用）---")
        if (rules.isEmpty()) {
            sb.appendLine("（还没有记住任何应用）")
        } else {
            rules.forEach { r ->
                sb.appendLine(
                    "${r.pkg}  命中 ${r.hits} 次  id=${r.idName.ifEmpty { "—" }}  " +
                            "文案=${r.label.ifEmpty { "—" }}  相对位置=${"%.3f".format(r.relX)},${"%.3f".format(r.relY)}"
                )
            }
        }
        sb.appendLine()

        // ---------- 失败记录 ----------
        val fails = runCatching { FailLog.recent(ctx) }.getOrDefault(emptyList())
        sb.appendLine("--- 失败记录（${fails.size} 条）---")
        if (fails.isEmpty()) {
            sb.appendLine("（没有失败记录）")
        } else {
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            fails.forEach { sb.appendLine("${fmt.format(Date(it.at))}  ${it.pkg}  ${it.reason}") }
        }
        sb.appendLine()

        // ---------- 运行日志 ----------
        val logs = DebugLog.dump()
        sb.appendLine("--- 运行日志（最近 ${logs.size} 条）---")
        if (logs.isEmpty()) sb.appendLine("（空）") else logs.forEach { sb.appendLine(it) }
        sb.appendLine()

        // ---------- 现场树 ----------
        sb.appendLine("--- 识别现场（最近 $MAX_TREE_FILES 份，过长已截断）---")
        val treeDir = runCatching { DiagDump.dir(ctx) }.getOrNull()
        val trees = treeDir?.listFiles()?.sortedByDescending { it.lastModified() }?.take(MAX_TREE_FILES).orEmpty()
        if (trees.isEmpty()) {
            sb.appendLine("（没有现场快照。复现问题时，先把「记录识别现场」打开，再重现一次）")
        } else {
            trees.forEach { f ->
                sb.appendLine()
                sb.appendLine("### ${f.name}  (${f.length() / 1024} KB)")
                runCatching {
                    f.readLines().take(MAX_TREE_LINES).forEach { sb.appendLine(it) }
                    val total = f.readLines().size
                    if (total > MAX_TREE_LINES) sb.appendLine("……（还有 ${total - MAX_TREE_LINES} 行未包含）")
                }.onFailure { sb.appendLine("（读取失败：${it.message}）") }
            }
        }

        return sb.toString()
    }

    /** 把反馈文本写进 cache/feedback/，返回文件。 */
    fun write(ctx: Context): File {
        val dir = File(ctx.cacheDir, "feedback").apply { mkdirs() }
        // 只留最新一份，避免越攒越多
        dir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
        val f = File(dir, "跳跳反馈-$stamp.txt")
        f.writeText(build(ctx), Charsets.UTF_8)
        return f
    }

    fun uriFor(ctx: Context, file: File): Uri =
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)

    /** 直接弹系统分享面板：由用户决定发给谁（微信 / QQ / 邮件 / 任意）。 */
    fun share(ctx: Context, file: File) {
        val uri = uriFor(ctx, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(
                Intent.EXTRA_SUBJECT,
                "跳跳反馈 ${Build.MANUFACTURER} ${Build.MODEL}"
            )
            putExtra(
                Intent.EXTRA_TEXT,
                "某个应用跳不过广告。反馈文件在附件里，另外补充：\n" +
                        "· 应用名：\n · 什么广告（开屏 / 插屏 / 视频层）：\n · 有没有弹「成功跳过」：" +
                        "\n\n直接发到 2163629788@qq.com 也行。"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "把反馈发给作者").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { ctx.startActivity(chooser) }
    }
}
