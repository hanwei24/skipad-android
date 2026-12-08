package com.littlesauce.skipad

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.littlesauce.skipad.databinding.ActivityMainBinding
import java.text.Collator
import java.util.Locale

class MainActivity : AppCompatActivity(), MainAdapter.Callbacks {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: MainAdapter
    private lateinit var recycler: RecyclerView

    companion object {
        /** 服务里点「生成反馈」拉起本页时带的参数。 */
        const val EXTRA_OPEN_FEEDBACK = "open_feedback"
    }

    /** 模拟清单对话框；重开前要先关掉旧的，否则会一层层叠上去。 */
    private var simDialog: androidx.appcompat.app.AlertDialog? = null
    private var changelogDialog: androidx.appcompat.app.AlertDialog? = null

    /** 下载中标记：防止连点「下载并安装」叠出多个下载线程。 */
    private var updating = false

    private val ui = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            adapter.setLastLog(DebugLog.latest())
            adapter.setServiceState(SkipAdService.state(this@MainActivity))
            ui.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // v1.21.6：液态玻璃整体下掉，主题固定为普通。不再有「界面风格」可切。
        setTheme(R.style.Theme_SkipAd)
        applyTheme()
        super.onCreate(savedInstanceState)

        Prefs.initDefaults(this)
        Prefs.migrateForFlavor(this)
        // 售卖版的试用期从这里起算。放在 Activity 而不是只放在 Service，
        // 是因为用户完全可能装了包、打开看一眼、一直没去开无障碍 ——
        // 那种情况下 Service.onCreate 永远不执行，trial_start 一直是 0，
        // info() 就会一直显示「还剩 7 天」，等于永久白用。幂等，重复调用只更新时间戳。
        License.init(this)

        // 自动化排查入口：adb shell am start -n <包名>/.MainActivity --ez diag true
        // 省得为了打开「记录识别现场」去手点开关（发布版不可 debuggable，adb 改不了 SharedPreferences）。
        intent?.let { i ->
            if (i.hasExtra("diag")) {
                Prefs.setDiag(this, i.getBooleanExtra("diag", false))
                DebugLog.add("CFG", "记录识别现场 = ${Prefs.diag(this)}（adb）")
            }
            if (i.hasExtra("aggressive")) {
                Prefs.setAggressive(this, i.getBooleanExtra("aggressive", false))
                DebugLog.add("CFG", "激进兜底 = ${Prefs.aggressive(this)}（adb）")
            }
            if (i.hasExtra("learn")) {
                Prefs.setLearn(this, i.getBooleanExtra("learn", false))
                DebugLog.add("CFG", "按应用记忆 = ${Prefs.learn(this)}（adb）")
            }
            if (i.getBooleanExtra("clearlearn", false)) {
                Learned.clear(this)
                DebugLog.add("LEARN", "已清空全部记忆规则（adb）")
            }
            if (i.hasExtra("capture")) {
                val on = i.getBooleanExtra("capture", false)
                Prefs.setCapture(this, on)
                if (on) Capture.start(this, "===== 跳跳持续记录（adb 开启）=====\n") else Capture.stop()
                DebugLog.add("CAP", "持续记录 = $on（adb）")
            }
        }

        // 首次打开引导
        if (Prefs.isFirstRun(this)) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recycler = binding.rv
        adapter = MainAdapter(this)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter


        ViewCompat.setOnApplyWindowInsetsListener(binding.rv) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom + dp(24))
            insets
        }

        loadApps()
    }

    override fun onResume() {
        super.onResume()
        consumeFeedbackIntent()
        adapter.setServiceState(SkipAdService.state(this))
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        ui.postDelayed({ checkHealthOnce() }, 500L)
        // v1.24.14：静默查一次更新（6 小时内不重复查，不弹窗，只改副标题）
        ui.postDelayed({ silentUpdateCheck() }, 1200L)
    }

    /**
     * 看门狗（v1.23.3）。
     *
     * 用户最容易卡在「莫名其妙突然不跳了」：无障碍在设置里明明开着，实际服务早被系统
     * 掐了。状态卡那行字太轻，这里补一次强度更高的对话框，但**只提示一次**——
     * 12 小时内不重复弹，否则每次回首页都被拦，反而烦。
     */
    private fun checkHealthOnce() {
        if (isFinishing) return
        val h = SkipAdService.health(this)
        val revoked = h == SkipAdService.Health.OFF && Prefs.everBound(this)
        if (h != SkipAdService.Health.DEAD && h != SkipAdService.Health.STALE && !revoked) return
        val sp = getSharedPreferences("health", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - sp.getLong("lastPromptAt", 0L) < 12 * 3600_000L) return
        sp.edit().putLong("lastPromptAt", now).apply()
        val body = if (h == SkipAdService.Health.STALE) R.string.health_stale
        else R.string.health_dead_body
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.health_dead_title)
            .setMessage(body)
            .setPositiveButton(R.string.health_go) { _, _ ->
                SkipAdService.openAccessibilitySettings(this)
            }
            .setNegativeButton("知道了", null)
            .show()
    }

    /** 服务里点「生成反馈」拉起来时，直接打开反馈对话框（只处理一次）。 */
    private fun consumeFeedbackIntent() {
        if (intent?.getBooleanExtra(EXTRA_OPEN_FEEDBACK, false) != true) return
        intent?.removeExtra(EXTRA_OPEN_FEEDBACK)
        ui.postDelayed({ onFeedback() }, 320L)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
    }

    // ------------------------------------------------------------------ 回调

    override fun onOpenA11y() {
        SkipAdService.openAccessibilitySettings(this)
        toast("在列表里找到「跳跳」并打开开关")
    }

    override fun onCloseA11y() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("关闭无障碍服务")
            .setMessage("关闭后跳跳将停止工作。请到「无障碍 → 已下载的服务 → 跳跳」把开关关掉。\n\nAndroid 不允许应用自己关闭无障碍服务，必须由你手动操作。")
            .setPositiveButton("前往") { _, _ -> SkipAdService.openAccessibilitySettings(this) }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onMasterChanged(enabled: Boolean) = Prefs.setEnabled(this, enabled)

    override fun onGestureChanged(enabled: Boolean) = Prefs.setGesture(this, enabled)

    override fun onToastChanged(enabled: Boolean) = Prefs.setToast(this, enabled)

    override fun onLooseChanged(enabled: Boolean) {
        Prefs.setLoose(this, enabled)
        DebugLog.add("CFG", "宽松识别 = $enabled")
    }

    override fun onAggressiveChanged(enabled: Boolean) {
        Prefs.setAggressive(this, enabled)
        DebugLog.add("CFG", "激进兜底 = $enabled")
    }

    override fun onSmartBlindChanged(enabled: Boolean) {
        Prefs.setSmartBlind(this, enabled)
        DebugLog.add("CFG", "广告容器智能盲点 = $enabled")
    }

    override fun onCaptureChanged(enabled: Boolean) {
        Prefs.setCapture(this, enabled)
        DebugLog.add("CAP", "持续记录 = $enabled")
        if (enabled) {
            val path = Capture.start(this, "===== 跳跳持续记录（手动开启）=====\n")
            toast(if (path.isEmpty()) "日志目录不可写" else "记录中，文件在 Android/data/$packageName/files/capture/")
        } else {
            Capture.stop()
        }
        loadApps()
    }

    /**
     * 日志文件：查看 + 清理（v1.21.6）。
     *
     * 以前只是把 `Capture.info()` 的纯文本塞进一个系统 AlertDialog ——
     * 既没有清理入口（用户反馈「看了半天没找到怎么删」），
     * 又是老式直角大白框，和整体圆角卡片完全不搭。
     * 现在换成 Material3 对话框，占用/文件数一眼可见，并且直接给「清理」动作。
     */
    override fun onCaptureInfo() {
        val dir = Capture.dir(this)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
        val total = files.sumOf { it.length() }

        fun fmt(bytes: Long): String = when {
            bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576f)
            bytes >= 1024 -> "${bytes / 1024} KB"
            else -> "$bytes B"
        }

        val body = buildString {
            if (files.isEmpty()) {
                append("现在没有日志文件。\n\n「持续记录日志」关着的时候不会写任何东西。")
            } else {
                append("共 ${files.size} 个文件，占用 ${fmt(total)}")
                append(if (Capture.isActive()) "（正在记录中）" else "")
                append("\n\n")
                files.take(5).forEach { append("· ${it.name}   ${fmt(it.length())}\n") }
                if (files.size > 5) append("… 还有 ${files.size - 5} 个\n")
            }
            append("\n位置\n")
            append(dir.absolutePath)
            append("\n\n清理只删日志，不动已记住的规则和你的设置。")
        }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("日志文件")
            .setMessage(body)
            .setPositiveButton("清理") { _, _ ->
                if (files.isEmpty()) {
                    toast("没有需要清理的文件")
                } else {
                    Capture.clear(this)
                    DebugLog.add("CFG", "已清理日志文件（${fmt(total)}）")
                    adapter.notifyItemChanged(0)
                    toast("已清理 ${fmt(total)}")
                }
            }
            .setNeutralButton("复制路径") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("path", dir.absolutePath))
                toast("路径已复制")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 「官方原版」详情（v1.21.6）。
     *
     * 首页那个胶囊按钮点开。用户在这里能做两件事：
     *   · 核对完整签名指纹（和发布页/别人发来的那串对一遍）
     *   · 拿到下载地址（可复制、可跳网盘），以及一张能直接发出去的二维码
     * 都是 Material3 圆角对话框，和卡片同一套样式。
     */
    /**
     * 反馈包（v1.21.9）。
     *
     * 应用没有网络权限，所以没有「自动上报」这回事。这里的做法是：
     * 先在本机把诊断数据打成一个 txt，再弹系统分享面板，让用户自己选发给谁
     * （微信 / QQ / 邮件都行）。全程本应用不发任何网络请求。
     *
     * 弹之前先给一句说明，避免用户以为「点一下就偷偷上传了」。
     */
    override fun onFeedback() {
        val explains = "会把下面这些打包成一个文本文件：\n\n" +
                "· 机型、系统版本、屏幕尺寸\n" +
                "· 当前所有开关状态、记住的规则\n" +
                "· 最近的运行日志和失败记录\n" +
                "· 最近两次识别现场（广告页长什么样）\n\n" +
                "然后弹出分享面板，**由你决定发给谁**——发给我、发到群里、或者不发都行。" +
                "这个应用本身没有网络权限，不会自己传任何东西。"
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("生成反馈包")
            .setMessage(explains)
            .setPositiveButton("生成并分享") { _, _ ->
                val f = runCatching { Feedback.write(this) }.getOrNull()
                if (f == null || !f.exists() || f.length() == 0L) {
                    toast("生成失败，请先打开「记录识别现场」再重现一次")
                    return@setPositiveButton
                }
                DebugLog.add("CFG", "已生成反馈包 ${f.length() / 1024}KB")
                Feedback.share(this, f)
            }
            .setNeutralButton("只看内容") { _, _ ->
                val body = runCatching { Feedback.build(this) }.getOrDefault("生成失败")
                showTextDialog("反馈包内容（可复制）", body)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onShowOfficial() {
        val view = layoutInflater.inflate(R.layout.dialog_official, null)
        val v = Integrity.check(this, deep = true)

        // 完整 64 位 SHA-256：用户要逐字对的就是这串。给「本机实际值」，
        // 并在下面标出官方值，非官方包时一眼能看出两串不一样。
        val mine = v.sha256.ifEmpty { "（读不到签名）" }
        val official = Integrity.OFFICIAL_FINGERPRINT_FULL
        view.findViewById<android.widget.TextView>(R.id.tvFpFull).text =
            if (mine == official || v.official) {
                official
            } else {
                "本机：$mine\n官方：$official"
            }
        // v1.23.0：售卖版不露任何下载地址（连这一行的网盘地址也不给）。
        // 指纹仍然显示 —— 那是「验明正身」，不是「去哪下载」，两件事。
        // 注意要藏的是整个 blkGet 区块：只藏链接的话二维码还在，照样能扫去下公测包。
        val showLink = !BuildConfig.SELL
        if (showLink) {
            view.findViewById<android.widget.TextView>(R.id.tvPanLink).text = Integrity.OFFICIAL_LINK
        } else {
            view.findViewById<android.view.View>(R.id.blkGet).visibility = android.view.View.GONE
            view.findViewById<android.view.View>(R.id.divGet).visibility = android.view.View.GONE
        }

        val builder = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(if (v.official) "官方原版 · ${Integrity.OFFICIAL_FINGERPRINT_DISPLAY}" else "⚠ 非官方版本")
            .setView(view)
        if (showLink) {
            builder.setPositiveButton("复制链接") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("跳跳更新地址", Integrity.OFFICIAL_LINK)
                )
                toast(getString(R.string.update_copied))
            }
        }
        builder
            .setNeutralButton("复制指纹") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("跳跳官方指纹", v.fingerprint)
                )
                toast("指纹已复制")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 更新记录里的 **强调** 在 TextView 上原样显示了星号，这里转成粗体并去掉标记。 */
    private fun richText(raw: String): CharSequence {
        val out = android.text.SpannableStringBuilder()
        raw.split("**").forEachIndexed { i, part ->
            val start = out.length
            out.append(part)
            if (i % 2 == 1 && out.length > start) {
                out.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    start, out.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return out
    }

    /** 版本号点开的更新记录：渐变头 + 时间轴卡片。 */
    override fun onShowChangelog() {
        // v1.23.1：连点版本号会叠出一堆弹窗，而且每点一次都要把几十条记录重新 inflate 一遍，
        // 卡顿就是这么来的。这里只允许一个实例，正在显示时直接吞掉后续点击。
        if (changelogDialog?.isShowing == true) return

        val view = layoutInflater.inflate(R.layout.dialog_changelog, null)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setView(view).create()
        changelogDialog = dialog

        view.findViewById<android.widget.TextView>(R.id.tvChangelogCurrent).text =
            "当前版本 v${Changelog.currentVersion(this)}"

        val list = view.findViewById<android.widget.LinearLayout>(R.id.llChangelog)
        val now = Changelog.current(this)
        val shown = Changelog.display(BuildConfig.SELL)

        shown.forEachIndexed { index, entry ->
            val item = layoutInflater.inflate(R.layout.item_changelog, list, false)
            val isCurrent = entry.version == now.version

            item.findViewById<android.widget.TextView>(R.id.tvVersion).apply {
                text = "v${entry.version}"
                if (isCurrent) setTextColor(getColor(R.color.ok))
            }
            item.findViewById<android.widget.TextView>(R.id.tvDate).text = entry.date
            item.findViewById<android.widget.TextView>(R.id.tvBadge).visibility =
                if (isCurrent) android.view.View.VISIBLE else android.view.View.GONE
            item.findViewById<android.widget.TextView>(R.id.tvItems).text =
                richText(entry.highlights.joinToString("\n") { "·  $it" })

            if (index == shown.lastIndex) {
                item.findViewById<android.view.View>(R.id.vLine).visibility = android.view.View.INVISIBLE
            }
            list.addView(item)
        }

        view.findViewById<android.view.View>(R.id.btnChangelogClose)
            .setOnClickListener { dialog.dismiss() }

        dialog.setOnShowListener {
            val metrics = resources.displayMetrics
            dialog.window?.setLayout(
                (metrics.widthPixels * 0.92f).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            dialog.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            // 列表最多占屏幕 55%，超出内部滚动
            view.findViewById<android.widget.ScrollView>(R.id.svChangelog).layoutParams.height =
                (metrics.heightPixels * 0.55f).toInt()
        }
        dialog.setOnDismissListener { if (changelogDialog === dialog) changelogDialog = null }
        dialog.show()
    }

    override fun onLearnChanged(enabled: Boolean) {
        Prefs.setLearn(this, enabled)
        DebugLog.add("CFG", "按应用记忆 = $enabled")
    }

    override fun onDiagChanged(enabled: Boolean) {
        Prefs.setDiag(this, enabled)
        DebugLog.add("CFG", "记录识别现场 = $enabled")
        if (enabled) {
            toast("已开启：打开目标应用后，现场会存到 Android/data/${packageName}/files/diag/")
        } else {
            toast("已关闭现场录制")
        }
    }

    override fun onShowLearned() {
        val rules = Learned.all(this)
        if (rules.isEmpty()) {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("记忆规则")
                .setMessage(
                    "还没有记住任何应用。\n\n" +
                            "成功跳过开屏广告后，跳跳会把这个按钮的 id / 文案记下来（点击后 1.2 秒复查，" +
                            "按钮确实消失了才记）。下次进同一个应用，第一拍就能直接点。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
        val byPkg = rules.groupBy { it.pkg }
        val body = byPkg.entries.sortedByDescending { e -> e.value.maxOf { it.hits } }
            .joinToString("\n\n") { (pkg, list) ->
                val label = runCatching {
                    val pm = packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                val lines = list.sortedByDescending { it.hits }.joinToString("\n") {
                    "  ${it.title()}   ${it.statText()} · ${fmt.format(java.util.Date(it.at))}"
                }
                "$label  ($pkg)\n$lines"
            }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("记忆规则（${byPkg.size} 个应用）")
            .setMessage(
                "$body\n\n只保存控件指纹（id / 文案 / 相对位置），不含任何页面内容。" +
                        "发现某个应用被误点，可以在这里清空后重新学习。"
            )
            .setPositiveButton("清空全部") { _, _ ->
                Learned.clear(this)
                DebugLog.add("LEARN", "已清空全部记忆规则")
                loadApps()
                toast("已清空")
            }
            .setNegativeButton("关闭", null)
            .show()
    }
    override fun onShowRuleLib() {
        // v1.21.18：从「弹窗把数字念一遍」改成独立页面 + 四个选项卡，能逐条看规则。
        RuleLibActivity.open(this)
    }

    override fun onShowCustomRules() {
        // v1.21.18：自定义规则页，给编译时没覆盖到的应用补一条匹配规则。
        CustomRuleActivity.open(this)
    }

    override fun onRefresh() {
        // v1.22.1：清掉安全巡检提示后重画首页（警示卡是按状态现算的）
        recreate()
    }

    /**
     * v1.22.2：安全自检报告。
     *
     * 为什么放在后台线程跑：fullCheck 里有「连本地 4 个调试端口」（最坏各 120ms 超时）
     * 和读 /proc/self/maps，放主线程会让点开的一瞬间卡住。
     * 为什么要给「复制」：用户说要拿它当靶子做攻防，报告得能整篇带走。
     */
    override fun onShowSafetyReport() {
        val dlg = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.safety_dialog_title))
            .setMessage("检查中…")
            .setPositiveButton(getString(R.string.safety_copy), null)
            .setNeutralButton(getString(R.string.safety_share), null)
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()

        val report = java.util.concurrent.atomic.AtomicReference("")
        Thread {
            report.set(runCatching { Guard.fullReport(this) }
                .getOrElse { "生成失败：" + (it.message ?: it.javaClass.simpleName) })
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dlg.setMessage(report.get())
                dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("跳跳安全报告", report.get()))
                    android.widget.Toast.makeText(this, R.string.safety_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
                dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_SUBJECT, "跳跳安全自检报告")
                        putExtra(android.content.Intent.EXTRA_TEXT, report.get())
                    }
                    runCatching { startActivity(android.content.Intent.createChooser(send, "分享报告")) }
                }
            }
        }.start()
    }

    override fun onShowLicense() {
        LicenseActivity.open(this)
    }

    override fun onShowFlavor() {
        // v1.21.18：版本说明。离线版看「为什么这个版本永远不联网」，
        // 联网版看「多了网络权限换来什么、代价是什么」。
        FlavorActivity.open(this)
    }

    override fun onShowOnlineRules() {
        // 只有 online 版有入口；离线版这里是死分支
        if (BuildConfig.ONLINE) OnlineRuleActivity.open(this)
    }

    // ------------------------------------------------------------------ 自更新（v1.24.14）

    /**
     * 手动「检查更新」。
     *
     * 三种结局要分清楚，用户点一下得知道到底怎么了：
     *  - 连不上 → 副标题写「连不上，稍后再试」，不弹窗；
     *  - 已是最新 → 副标题写版本号，弹个 toast 就够；
     *  - 有新版本 → 弹窗给「下载并安装 / 忽略此版本 / 以后再说」。
     */
    override fun onCheckUpdate() {
        if (!UpdateChecker.enabled) return
        if (updating) return
        adapter.setUpdateHint(getString(R.string.update_sub_checking), null)
        UpdateChecker.check(this) { ok, info ->
            if (isFinishing) return@check
            if (!ok) {
                adapter.setUpdateHint(getString(R.string.update_sub_offline), null)
                toast("连不上更新服务，稍后再试")
                return@check
            }
            if (info == null) {
                adapter.setUpdateHint(getString(R.string.update_sub_latest, BuildConfig.VERSION_NAME), null)
                toast("已经是最新版本 v${BuildConfig.VERSION_NAME}")
                return@check
            }
            adapter.setUpdateHint(getString(R.string.update_sub_found, info.name), info.name)
            showUpdateDialog(info)
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.Info) {
        val body = buildString {
            append("当前 v${BuildConfig.VERSION_NAME} → 新版本 v${info.name}")
            if (info.notes.isNotBlank()) {
                append("\n\n")
                append(info.notes.trim().take(600))
            }
            append("\n\n下载完会拉起系统安装器；装的时候系统还会问一次「继续安装」，点它就好。")
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(body)
            .setPositiveButton(R.string.update_now) { _, _ -> startUpdateDownload(info) }
            .setNeutralButton(R.string.update_ignore) { _, _ ->
                Prefs.setUpdateIgnoredCode(this, info.code)
                adapter.setUpdateHint(getString(R.string.update_sub), null)
                toast("已忽略 v${info.name}，下个版本会再提醒")
            }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    private fun startUpdateDownload(info: UpdateChecker.Info) {
        updating = true
        adapter.setUpdateHint(getString(R.string.update_downloading), info.name)
        UpdateChecker.download(this, info) { file ->
            updating = false
            if (file == null) {
                adapter.setUpdateHint(getString(R.string.update_sub_found, info.name), info.name)
                return@download
            }
            adapter.setUpdateHint(getString(R.string.update_sub_found, info.name), info.name)
            UpdateChecker.install(this, file)
        }
    }

    /**
     * 启动时静默查一次：只更新副标题/徽标，不弹窗。
     *
     * 6 小时内查过就跳过 —— 用户一天开十次应用，没必要查十次；
     * 这个间隔也顺便把 raw.githubusercontent 的请求量压到「可忽略」。
     */
    private fun silentUpdateCheck() {
        if (!UpdateChecker.enabled) return
        val last = Prefs.updateLastCheckAt(this)
        if (System.currentTimeMillis() - last < 6 * 3600_000L) return
        UpdateChecker.check(this) { ok, info ->
            if (isFinishing) return@check
            when {
                !ok -> Unit
                info == null -> adapter.setUpdateHint(
                    getString(R.string.update_sub_latest, BuildConfig.VERSION_NAME), null
                )
                else -> adapter.setUpdateHint(getString(R.string.update_sub_found, info.name), info.name)
            }
        }
    }

    override fun onThemeChanged(mode: Int) {
        if (Prefs.theme(this) == mode) return
        Prefs.setTheme(this, mode)
        applyTheme()
        recreate()
    }

    override fun onScanNow() = showTextDialog("当前屏幕诊断", SkipAdService.reportNow())

    override fun onShowFails() {
        val fails = FailLog.recent(this)
        if (fails.isEmpty()) {
            toast("暂时没有失败记录")
            return
        }
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
        val body = fails.joinToString("\n\n") { e ->
            val label = runCatching {
                val pm = packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(e.pkg, 0)).toString()
            }.getOrDefault(e.pkg)
            "$label\n${e.pkg}\n${fmt.format(java.util.Date(e.at))}  ·  ${e.reason}"
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("最近跳不过的应用（${fails.size}）")
            .setMessage(
                "$body\n\n如果某个应用经常失败，可以在下面的应用列表里把它关掉，" +
                        "或者打开「激进兜底」再试。"
            )
            .setPositiveButton("清除记录") { _, _ ->
                FailLog.clear(this)
                loadApps()
                toast("已清除")
            }
            .setNeutralButton("解除冷静") { _, _ ->
                // v1.24.1：失败冷静期是自动踩的刹车，用户想立刻恢复手点一下就放行。
                RunawayGuard.clearAll(this)
                toast("已解除全部应用的冷静期")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 失败冷静（v1.24.3）。
     *
     * 以前只能从「风险提示」卡片里点进来看，那条卡片要有失败记录才出现，
     * 于是「解除冷静」在真机上等于找不到。现在首页固定一行，点开就是这个面板：
     * 谁在冷静、还剩多久、一键全解除。
     */
    override fun onShowCalm() {
        val rows = RunawayGuard.active(this, android.os.SystemClock.uptimeMillis())
        if (rows.isEmpty()) {
            toast(getString(R.string.calm_none))
            return
        }
        val body = rows.joinToString("\n\n") { (pkg, fails, remain) ->
            val label = runCatching {
                val pm = packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            getString(R.string.calm_row, label, pkg, fails, (remain / 1000L).toInt())
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.calm_dialog_title, rows.size))
            .setMessage("$body\n\n${getString(R.string.calm_dialog_hint)}")
            .setPositiveButton(R.string.calm_release_all) { _, _ ->
                RunawayGuard.clearAll(this)
                loadApps()
                toast(getString(R.string.calm_released))
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onShowLogs() {        val logs = DebugLog.dump()
        val text = if (logs.isEmpty()) getString(R.string.no_log_yet) else logs.joinToString("\n")
        showTextDialog("运行日志（最近 ${logs.size} 条）", text)
    }


    /**
     * 模拟跳广告：清单式逐项测试（v1.21.14 重写）。
     *
     * 上一版是「自动串行跑六个靶子」，怎么都跑不稳 —— 靶子都是同一个 Activity，
     * 类名一样，服务那边会判成「同一个窗口」而不重置扫描状态，栈里再堆上几个
     * 没关闭的实例，第五项之后就直接卡住。
     *
     * 现在改成一件事一次做：弹一个清单，点哪行就跑哪个靶子，回来时这行打勾。
     * 每次都是全新的启动，不存在堆积，也不会「跑到一半断掉」。
     */
    override fun onSelfTest() {
        val cls = runCatching { Class.forName("com.littlesauce.skipad.AdTestActivity") }.getOrNull()
        if (cls == null) {
            toast("这个安装包不含模拟页，请用完整版")
            return
        }
        if (SkipAdService.state(this) != SkipAdService.State.RUNNING) {
            toast("先把无障碍服务打开再模拟")
            return
        }
        // 纯净版里这是排查工具，先摆明「什么时候才该用」，别让人顺手点进来玩。
        // 标题和正文都用红色：整组排查工具的视觉语言要一致（首页那条警示也是红的）。
        val danger = getColor(R.color.danger)
        val warnTitle = android.text.SpannableString("⚠ " + getString(R.string.sim_warn_title))
        warnTitle.setSpan(
            android.text.style.ForegroundColorSpan(danger),
            0, warnTitle.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        val warnBody = android.text.SpannableString(getString(R.string.sim_warn_body))
        warnBody.setSpan(
            android.text.style.ForegroundColorSpan(danger),
            0, warnBody.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(warnTitle)
            .setMessage(warnBody)
            // v1.21.18：从「弹清单一项一项点」改成「进压测页自动串行跑 + 进度条」。
            .setPositiveButton("开始压测") { _, _ -> StressActivity.open(this) }
            .setNegativeButton("不用了", null)
            .show()
    }

    /** 六个测试项的清单，带每项的状态。 */
    private fun showSimList() {
        runCatching { simDialog?.dismiss() }
        val view = layoutInflater.inflate(R.layout.dialog_sim_list, null)
        val headline = view.findViewById<android.widget.TextView>(R.id.tvSimHeadline)
        val list = view.findViewById<android.widget.LinearLayout>(R.id.llSimCases)

        fun refreshHeadline() {
            val done = SimRunner.doneCount()
            val fail = SimRunner.failCount()
            headline.text = when {
                done == 0 -> "共 ${SimRunner.cases.size} 项，点一行就跑那一项"
                fail == 0 -> "已测 $done/${SimRunner.cases.size} · 全部通过"
                else -> "已测 $done/${SimRunner.cases.size} · 有 $fail 项没过"
            }
            headline.setTextColor(
                getColor(if (fail == 0) R.color.text_secondary else R.color.warn)
            )
        }
        refreshHeadline()

        SimRunner.cases.forEach { c ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                isClickable = true
                setOnClickListener {
                    runOneSim(c.key)
                }
            }

            val head = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val r = SimRunner.resultOf(c.key)
            val mark = android.widget.TextView(this).apply {
                text = when {
                    r == null -> "○"
                    r.ok -> "✓"
                    else -> "✗"
                }
                setTextColor(
                    getColor(
                        when {
                            r == null -> R.color.text_tertiary
                            r.ok -> R.color.ok
                            else -> R.color.danger
                        }
                    )
                )
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                width = dp(22)
            }
            val title = android.widget.TextView(this).apply {
                text = c.name
                setTextColor(getColor(R.color.text_primary))
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            head.addView(mark)
            head.addView(title)
            row.addView(head)

            row.addView(android.widget.TextView(this).apply {
                text = r?.note ?: c.desc
                setTextColor(getColor(if (r == null) R.color.text_tertiary else R.color.text_secondary))
                textSize = 11.5f
                setPadding(dp(22), dp(2), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            list.addView(row)
        }

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("模拟跳广告")
            .setView(view)
            .setPositiveButton("关闭") { d, _ -> d.dismiss() }
            .setNegativeButton("清空结果") { _, _ ->
                SimRunner.reset()
                showSimList()
            }
            .create()

        if (SimRunner.doneCount() > 0) {
            dialog.setOnShowListener {
                dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.let { b ->
                    b.setOnClickListener {
                        SimRunner.reset()
                        dialog.dismiss()
                        showSimList()
                    }
                }
                if (SimRunner.failCount() > 0) {
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.let { b ->
                        b.text = "发给作者"
                        b.setOnClickListener {
                            val f = runCatching { Feedback.write(this) }.getOrNull()
                            if (f == null) {
                                toast("生成失败")
                            } else {
                                runCatching { f.appendText("\n\n" + SimRunner.asText()) }
                                Feedback.share(this, f)
                            }
                        }
                    }
                }
            }
        }
        simDialog = dialog
        dialog.show()
    }

    /** 跑单项：拉起靶子 → 5 秒后回来 → 重开清单看结果。 */
    private fun runOneSim(key: String) {
        val name = SimRunner.cases.firstOrNull { it.key == key }?.name ?: key
        toast("正在模拟：$name，5 秒后回来")

        SimRunner.runOne(this, key) { result ->
            if (isFinishing || isDestroyed) return@runOne
            // 靶子已经把前台抢走了，先把本页拉回来，再弹清单
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    }
                )
            }
            ui.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    showSimList()
                    if (!result.ok) toast("这一项没过")
                }
            }, 420L)
        }
    }


    override fun onOnboarding() {
        startActivity(Intent(this, OnboardingActivity::class.java))
    }

    override fun onGestureTest() {
        val cls = runCatching { Class.forName("com.littlesauce.skipad.GestureProbeActivity") }.getOrNull()
        if (cls == null) {
            toast("纯净版不含手势自测页，请用调试版")
            return
        }
        if (SkipAdService.state(this) != SkipAdService.State.RUNNING) {
            toast("先打开无障碍服务再自测")
            return
        }
        startActivity(Intent(this, cls))
        toast("探针页会在 4 秒内自动关闭，结果看运行日志")
    }

    /**
     * 全面自检（v1.21.11）。
     *
     * 换设备跳不过时，原因可能有一堆：无障碍没真开、系统限权、动画缩放慢、
     * 阈值调太高、智能盲点被关、锚点算歪、记忆规则记错了点……
     * 这里一次性全过一遍，每项给出「实测值」和「怎么办」，
     * 底部还能直接复制或打成反馈包发给作者。
     */
    override fun onDeviceCheck() {
        // 先弹一个带进度条的加载态：自检要读系统服务、遍历数据，
        // 直接卡在那里会让人以为点坏了。每查完一项更新进度和当前项名字。
        val loading = layoutInflater.inflate(R.layout.dialog_diagnose_loading, null)
        val pb = loading.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.pbDiagnose)
        val tvStep = loading.findViewById<android.widget.TextView>(R.id.tvDiagnoseStep)

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("全面自检")
            .setView(loading)
            .setNegativeButton("取消", null)
            .setCancelable(false)
            .create()
        dialog.show()
        val shownAt = android.os.SystemClock.uptimeMillis()

        Thread {
            val report = runCatching {
                Diagnose.run(this) { done, total, label ->
                    runOnUiThread {
                        pb.max = total.coerceAtLeast(1)
                        pb.setProgressCompat(done, true)
                        tvStep.text = if (done >= total) {
                            "检查完成，正在整理结果…（$done/$total）"
                        } else {
                            "正在检查 $label…（$done/$total）"
                        }
                    }
                }
            }.getOrNull()

            // 自检大多是在内存和 SharedPreferences 里读，跑得很快（几十毫秒）。
            // 直接关掉会让人看到「闪了一下」，反而像出错。这里补到至少 450ms，
            // 让进度条完整走一遍再看结果。
            val spent = android.os.SystemClock.uptimeMillis() - shownAt
            if (spent < 450L) Thread.sleep(450L - spent)

            runOnUiThread {
                runCatching { dialog.dismiss() }
                if (report == null) {
                    toast("自检执行失败")
                } else {
                    showDiagnoseResult(report)
                }
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** 自检结果：逐项列出结论、实测值和「怎么办」，底部可复制或打包发给作者。 */
    private fun showDiagnoseResult(report: Diagnose.Report) {
        val view = layoutInflater.inflate(R.layout.dialog_diagnose, null)

        view.findViewById<android.widget.TextView>(R.id.tvDiagnoseHeadline).apply {
            text = report.headline()
            setTextColor(
                getColor(
                    when {
                        report.fails > 0 -> R.color.danger
                        report.warns > 0 -> R.color.warn
                        else -> R.color.ok
                    }
                )
            )
        }

        val list = view.findViewById<android.widget.LinearLayout>(R.id.llDiagnose)
        report.items.forEach { item ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }

            val head = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
            }
            val mark = android.widget.TextView(this).apply {
                text = when (item.level) {
                    Diagnose.FAIL -> "✗"
                    Diagnose.WARN -> "!"
                    else -> "✓"
                }
                setTextColor(
                    getColor(
                        when (item.level) {
                            Diagnose.FAIL -> R.color.danger
                            Diagnose.WARN -> R.color.warn
                            else -> R.color.ok
                        }
                    )
                )
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                width = dp(22)
            }
            val title = android.widget.TextView(this).apply {
                text = item.title
                setTextColor(getColor(R.color.text_primary))
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            head.addView(mark)
            head.addView(title)
            row.addView(head)

            row.addView(android.widget.TextView(this).apply {
                text = item.detail
                setTextColor(getColor(R.color.text_secondary))
                textSize = 12f
                setPadding(dp(22), dp(2), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })

            item.fix?.let { fix ->
                row.addView(android.widget.TextView(this).apply {
                    text = "→ $fix"
                    setTextColor(getColor(R.color.brand))
                    textSize = 11.5f
                    setPadding(dp(22), dp(4), 0, 0)
                    setLineSpacing(dp(2).toFloat(), 1f)
                })
            }
            list.addView(row)
        }

        val text = Diagnose.asText(this, report)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("全面自检")
            .setView(view)
            .setPositiveButton("发给作者") { _, _ ->
                val f = runCatching { Feedback.write(this) }.getOrNull()
                if (f == null) {
                    toast("生成失败")
                } else {
                    runCatching { f.appendText("\n\n" + text) }
                    Feedback.share(this, f)
                }
            }
            .setNeutralButton("复制全部") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("跳跳自检", text))
                toast("已复制，粘到邮件里发给我即可")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onAppToggled(pkg: String, enabled: Boolean) {
        Prefs.setPkgEnabled(this, pkg, enabled)
        loadApps()
    }

    // ------------------------------------------------------------------ 工具

    private fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(
            when (Prefs.theme(this)) {
                Prefs.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Prefs.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private fun showTextDialog(title: String, body: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("关闭") { d, _ -> d.dismiss() }
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText(title, body))
                toast("已复制")
            }
            .show()
    }

    private fun loadApps() {
        Thread {
            val pm = packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val collator = Collator.getInstance(Locale.CHINA)

            val list = runCatching {
                pm.queryIntentActivities(main, 0)
                    .mapNotNull { it.activityInfo?.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != packageName }
                    .map {
                        AppEntry(
                            pkg = it.packageName,
                            label = runCatching {
                                pm.getApplicationLabel(it).toString()
                            }.getOrDefault(it.packageName),
                            icon = runCatching { it.loadIcon(pm) }.getOrNull(),
                            protected = Prefs.isDefaultProtected(it.packageName)
                        )
                    }
                    .sortedWith { a, b ->
                        // 被保护的应用排在最前面，方便用户第一时间看到
                        if (a.protected != b.protected) {
                            if (a.protected) -1 else 1
                        } else {
                            collator.compare(a.label, b.label)
                        }
                    }
            }.getOrDefault(emptyList())

            runOnUiThread {
                if (!isFinishing) adapter.submit(list)
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
