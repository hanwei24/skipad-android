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

    private val ui = Handler(Looper.getMainLooper())

    /** 选背景图（会拿持久读权限，重启后还能用）。 */
    private val pickBg = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        Prefs.setBgUri(this, uri.toString())
        DebugLog.add("CFG", "背景图已更换")
        loadBackdropImage()
    }
    private val ticker = object : Runnable {
        override fun run() {
            adapter.setLastLog(DebugLog.latest())
            adapter.setServiceState(SkipAdService.state(this@MainActivity))
            ui.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 自动化 / 排查入口：先把外观写进 Prefs，再决定主题（下次冷启动生效）
        //   adb shell am start -n <包名>/.MainActivity --ez glass true --ei motion 2
        //   motion: 0 静止 / 1 柔和 / 2 灵动
        intent?.let { i ->
            if (i.hasExtra("glass")) Prefs.setGlass(this, i.getBooleanExtra("glass", false))
            if (i.hasExtra("motion")) {
                Prefs.setGlassMotion(this, i.getIntExtra("motion", LiquidGlass.MOTION_VIVID))
            }
        }

        // 界面风格要在 super.onCreate 之前定下来，否则 inflate 出来的卡片还是旧样式
        setTheme(if (Prefs.glass(this)) R.style.Theme_SkipAd_Glass else R.style.Theme_SkipAd)
        applyTheme()
        super.onCreate(savedInstanceState)

        Prefs.initDefaults(this)
        Prefs.migrateForFlavor(this)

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
        loadBackdropImage()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        setupLiquidGlass()

        ViewCompat.setOnApplyWindowInsetsListener(binding.rv) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom + dp(24))
            insets
        }

        loadApps()
    }

    override fun onResume() {
        super.onResume()
        adapter.setServiceState(SkipAdService.state(this))
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        // 液态动效只在界面前台时跑帧；档位每次回到前台重新判定（省电模式可能刚被打开）
        if (Prefs.glass(this)) {
            LiquidGlass.refreshPacing(this)
            LiquidGlass.setActive(true)
            binding.backdrop.motionLevel = LiquidGlass.motion(this)
        }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        LiquidGlass.setActive(false)
    }

    /**
     * 液态玻璃的运行时接线：
     *   · 底光层按档位决定动不动（[LiquidGlass] 统一节拍，只有一条 Choreographer 回调）；
     *   · 列表滚动 → 底光做反向视差，玻璃背后才是「活的」；
     *   · 卡片高光由 [GlassSheenView] 在 adapter 里盖上，这里只管总开关。
     */
    private fun setupLiquidGlass() {
        val glass = Prefs.glass(this)
        binding.backdrop.visibility = if (glass) android.view.View.VISIBLE else android.view.View.GONE
        if (!glass) {
            LiquidGlass.setActive(false)
            return
        }
        applyWindowBlur()
        LiquidGlass.refreshPacing(this)
        binding.backdrop.motionLevel = LiquidGlass.motion(this)
        binding.backdrop.scrollFraction = 0f

        binding.rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val range = (rv.computeVerticalScrollRange() - rv.height).coerceAtLeast(1)
                binding.backdrop.scrollFraction =
                    (rv.computeVerticalScrollOffset().toFloat() / range).coerceIn(0f, 1f)
            }
        })
    }

    /**
     * 真实背景模糊（v1.20.0）。
     *
     * Android 12+ 才有 `setBackgroundBlurRadius`：窗口变半透后，系统把后面
     * （壁纸/上一个界面）糊成磨砂，这才是澎湃 OS 那种「玻璃」的观感，
     * 也是它比「半透明白卡片」通透的根本原因。
     *
     * 代价与注意事项：
     *   · 这一步是 **SurfaceFlinger 做的额外一层模糊**，只在窗口后面的内容
     *     变化时才重算，静止时几乎零成本；但滚动/播放视频时每帧都要重算；
     *   · 低端机 / 系统关了窗口模糊（`DISABLE_WINDOW_BLUR`）时不会生效，
     *     这时底光层会退回不透明模式，绝不能把文字直接压在壁纸上。
     */
    private fun applyWindowBlur() {
        val radius = dp(56)
        // 版本判断要写成 SDK_INT 直判，别先存进局部变量：
        // lint 只认 Build.VERSION.SDK_INT 的字面比较，存变量会判成「可能在 29 上调用 31 的 API」。
        val applied = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching { applyBlurBehind(radius) }.getOrDefault(false)
        } else {
            false
        }
        binding.backdrop.seeThrough = applied
        DebugLog.add(
            "CFG",
            "液态玻璃：系统背景模糊=${if (applied) "开（${radius}px）" else "不可用，用底光兜底"}"
        )
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
    private fun applyBlurBehind(radius: Int): Boolean {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        val lp = window.attributes
        lp.blurBehindRadius = radius
        window.attributes = lp
        return true
    }

    override fun onPickBackground() {
        pickBg.launch(arrayOf("image/*"))
    }

    override fun onClearBackground() {
        Prefs.setBgUri(this, null)
        binding.backdrop.setBackgroundImage(null)
        DebugLog.add("CFG", "背景图已恢复默认")
        adapter.notifyItemChanged(0)
    }

    override fun onBackgroundDimChanged(level: Int) {
        Prefs.setBgDim(this, level)
        binding.backdrop.dimLevel = level
    }

    /**
     * 读背景图并交给底光层。
     *
     * 刻意在后台线程降采样（约屏宽 1/2）后再模糊：
     *   · 手机相机原图动辄 4000×3000，直接解码就是几十 MB，一张壁纸能把内存打爆；
     *   · 底光本来就要糊，降采样只会让模糊更自然，不会更糊。
     */
    private fun loadBackdropImage() {
        val uriStr = Prefs.bgUri(this) ?: run {
            binding.backdrop.setBackgroundImage(null)
            binding.backdrop.dimLevel = Prefs.bgDim(this)
            return
        }
        val target = maxOf(binding.backdrop.width, binding.backdrop.height)
            .takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        Thread {
            val bmp = runCatching {
                val uri = android.net.Uri.parse(uriStr)
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it, null, opts)
                }
                var sample = 1
                val longSide = maxOf(opts.outWidth, opts.outHeight)
                // 解码到「屏宽 1/4」左右：既省内存，又天然带一点模糊
                while (longSide / sample > target / 4 && sample < 32) sample *= 2
                val dec = android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                }
                contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it, null, dec)
                }
            }.getOrNull()

            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                binding.backdrop.dimLevel = Prefs.bgDim(this)
                binding.backdrop.setBackgroundImage(bmp)
                if (bmp == null && uriStr.isNotEmpty()) {
                    toast("这张图读不出来，已回退到默认背景")
                    Prefs.setBgUri(this, null)
                }
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** 动效档位切换：不重建界面，只换节拍并刷新已经盖上去的玻璃层。 */
    override fun onGlassMotionChanged(motion: Int) {
        if (Prefs.glassMotion(this) == motion) return
        Prefs.setGlassMotion(this, motion)
        DebugLog.add("CFG", "液态动效 = ${when (motion) {
            LiquidGlass.MOTION_OFF -> "静止"
            LiquidGlass.MOTION_SOFT -> "柔和 30fps"
            else -> "灵动 60fps"
        }}")
        LiquidGlass.refreshPacing(this)
        LiquidGlass.setActive(true)
        val effective = LiquidGlass.motion(this)
        binding.backdrop.motionLevel = effective
        GlassSheenView.decorate(binding.rv, effective)
    }

    // ------------------------------------------------------------------ 回调

    override fun onOpenA11y() {
        SkipAdService.openAccessibilitySettings(this)
        toast("在列表里找到「跳跳」并打开开关")
    }

    override fun onCloseA11y() {
        AlertDialog.Builder(this)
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

    override fun onCaptureInfo() {
        showTextDialog("持续记录日志", Capture.info(this))
    }

    /** 版本号点开的更新记录：渐变头 + 时间轴卡片。 */
    override fun onShowChangelog() {
        val view = layoutInflater.inflate(R.layout.dialog_changelog, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()

        view.findViewById<android.widget.TextView>(R.id.tvChangelogCurrent).text =
            "当前版本 v${Changelog.currentVersion(this)}"

        val list = view.findViewById<android.widget.LinearLayout>(R.id.llChangelog)
        val now = Changelog.current(this)

        Changelog.entries.forEachIndexed { index, entry ->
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
                entry.highlights.joinToString("\n") { "·  $it" }

            if (index == Changelog.entries.lastIndex) {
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
            AlertDialog.Builder(this)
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
                    "  ${it.title()}   ${it.hits} 次 · ${fmt.format(java.util.Date(it.at))}"
                }
                "$label  ($pkg)\n$lines"
            }

        AlertDialog.Builder(this)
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

    override fun onStyleChanged(glass: Boolean) {
        if (Prefs.glass(this) == glass) return
        Prefs.setGlass(this, glass)
        DebugLog.add("CFG", "界面风格 = ${if (glass) "液态玻璃" else "普通"}")
        recreate()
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
        AlertDialog.Builder(this)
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
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onShowLogs() {
        val logs = DebugLog.dump()
        val text = if (logs.isEmpty()) getString(R.string.no_log_yet) else logs.joinToString("\n")
        showTextDialog("运行日志（最近 ${logs.size} 条）", text)
    }

    override fun onSelfTest() {
        // 纯净版（clean）不包含测试页，用反射探测，避免硬引用导致编译期依赖
        val cls = runCatching { Class.forName("com.littlesauce.skipad.AdTestActivity") }.getOrNull()
        if (cls == null) {
            toast("当前是纯净版，不含自测页。请安装调试版体验")
            return
        }
        if (SkipAdService.state(this) != SkipAdService.State.RUNNING) {
            toast("先把无障碍服务打开再自测")
            return
        }
        val intent = Intent(this, cls)
        intent.putExtra("corner", "br")
        intent.putExtra("label", "跳过 3s")
        startActivity(intent)
        toast("模拟广告已打开，正常的话 1 秒内自动消失")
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

    override fun onDeviceCheck() {
        val sc = SelfCheck.run(this)
        val sb = StringBuilder()
        sb.append(sc.summary()).append("\n\n")
        sc.steps.forEach {
            sb.append(if (it.ok) "✓ " else "○ ").append(it.title).append("  ").append(it.detail).append("\n")
        }
        sb.append("\n——— 运行时诊断 ———\n")
        sb.append(SkipAdService.deviceReport())
        showTextDialog("设备自检与适配", sb.toString())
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
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("关闭", null)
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
