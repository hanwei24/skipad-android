package com.littlesauce.skipad

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 自测靶子。两种形态：
 *
 * 1) 模拟开屏广告（默认）
 *    adb shell am start -n com.littlesauce.skipad/.AdTestActivity \
 *        --es corner br --es label "跳过"
 *
 * 2) 模拟普通应用界面（四个角都有数字/按钮，但**不应该**被点）
 *    adb shell am start -n com.littlesauce.skipad/.AdTestActivity --ez plain true
 *
 * 普通界面里任何一个角落控件被点中，都会记为「误点」。
 */
class AdTestActivity : AppCompatActivity() {

    /**
     * v1.24.3：压测连跑时会复用同一个实例。
     *
     * 上一项的靶子还没自关（`selfclose` 在预算 +300ms 才触发），下一项又拉同一个
     * Activity，系统把新 intent 投给栈顶旧实例、页面停在上一项的内容上，识别侧看到
     * 的是一屏对不上的界面 —— 压测里表现为「浮层 + 读不到跳过键」偶发假失败
     * （实测内容延迟到 8 秒才重建，早超出 5.4 秒的判定预算）。
     *
     * 收到新 intent 就整页重建，让每个靶子都从干净的页面开始。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.getBooleanExtra("splashblind", false)) {
            setupSplashBlindPage(noTarget = intent.getBooleanExtra("failtest", false))
            return
        }
        if (intent.getBooleanExtra("netdiskblind", false)) {
            setupOverlayBlindPage()
            return
        }
        if (intent.getBooleanExtra("xunlei", false)) {
            setupDrawnSplashPage()
            return
        }
        if (intent.getBooleanExtra("netdisk", false)) {
            setupOverlayAdPage()
            return
        }
        if (intent.getBooleanExtra("plain", false)) {
            setupPlainPage()
            return
        }
        // 点击穿透靶子：广告关掉之后，同一位置露出应用主界面的按钮
        if (intent.getBooleanExtra("sandwich", false)) {
            setupClickThroughPage()
            return
        }

        // 全面模拟串行跑靶子时，需要靶子在自己的等待窗口内关掉自己，
        // 否则栈里会挂着多个未关闭的 AdTestActivity 实例 —— 它们类名相同，
        // 服务会判成「同一个窗口」而不重置扫描状态，后面的项就跑不起来了。
        intent.getLongExtra("selfclose", 0L).takeIf { it > 0L }?.let { ms ->
            window.decorView.postDelayed({ if (!isFinishing) finish() }, ms)
        }

        setupAdPage()
    }

    /**
     * 「点击穿透」靶子（v1.21.4）。
     *
     * 复现用户报的现象：跳过键在右上角，点掉广告之后应用主界面立刻露出来，
     * 而主界面**同一个位置**正好是「我的」按钮。如果服务在广告关闭之后
     * 还补了一发，就会把「我的」点开——用户看到的是「跳过了，但紧接着又点开了个页面」。
     *
     * 结构：
     *   FrameLayout
     *     ├─ 主界面层（一直在），右上角 tvMine 与跳过键位置重合
     *     └─ 广告壳 splash_ad_container（整页、0 个可点节点 → 服务会走盲点连发）
     *          └─ Canvas 画的「跳过 5」（树里读不到）
     *
     * 判定：
     *   · 命中跳过 → 移除广告壳 + 记 [TEST] 广告已关闭
     *   · 「我的」被点 → 记 [MISCLICK] 穿透：主界面按钮被误点
     */
    private fun setupClickThroughPage() {
        val dm = resources.displayMetrics
        val skLeft = (dm.widthPixels * 0.791f).toInt()
        val skTop = (dm.heightPixels * 0.0613f).toInt()
        val skRight = (dm.widthPixels * 0.971f).toInt()
        val skBottom = (dm.heightPixels * 0.0984f).toInt()

        val root = FrameLayout(this).apply { setBackgroundColor(0xFFF4F6FA.toInt()) }

        // ---- 底层：应用主界面（广告关掉之后就是它） ----
        val home = FrameLayout(this).apply { setBackgroundColor(0xFFF4F6FA.toInt()) }
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        val tip = TextView(this).apply {
            text = "模拟应用主界面：右上角「我的」和跳过键位置重合"
            textSize = 15f
            setTextColor(0xFF69718A.toInt())
            gravity = Gravity.CENTER
        }
        home.addView(tip, FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER })

        // 主界面必须「有点东西」：真实应用首页控件很多，不会被判成「空白启动页」。
        // 如果这里只留一个按钮，整页会命中 blankPage，广告关掉后 adGone 判定就不成立，
        // 结算走不到成功分支——那测出来的就不是真实场景了（气泡也就测不出来）。
        listOf("搜索", "文件", "共享", "工具", "传输", "设置").forEachIndexed { i, label ->
            home.addView(
                TextView(this).apply {
                    text = label
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(0xFF11131A.toInt())
                    setBackgroundColor(0xFFE8EDF7.toInt())
                    isClickable = true
                    setOnClickListener { toast("首页：$label") }
                },
                FrameLayout.LayoutParams(dp(140), dp(60)).apply {
                    leftMargin = dp(24) + (i % 2) * dp(170)
                    topMargin = dp(420) + (i / 2) * dp(84)
                }
            )
        }

        // 陷阱按钮：位置刻意和跳过键完全重合
        val mine = TextView(this).apply {
            id = R.id.tv_mine_trap
            text = "我的"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF3D6BFF.toInt())
            isClickable = true
            setOnClickListener {
                DebugLog.add("MISCLICK", "穿透：广告关掉后「我的」被误点（这就是用户报的问题）")
                toast("穿透了：主界面「我的」被点开")
            }
        }
        home.addView(
            mine,
            FrameLayout.LayoutParams(skRight - skLeft, skBottom - skTop).apply {
                leftMargin = skLeft
                topMargin = skTop
            }
        )

        // ---- 上层：自绘广告壳 ----
        // 刻意「先空、1.2 秒后才有内容」——和百度网盘一样：
        // 壳一直常驻，广告来了才往里面挂东西。服务靠「先空后有内容」判断广告真的在显示。
        val shell = FrameLayout(this).apply {
            id = R.id.splash_ad_container
            setBackgroundColor(0x00000000)
        }
        root.addView(
            shell,
            FrameLayout.LayoutParams(-1, -1).apply { topMargin = 0 }
        )

        val drawn = object : android.view.View(this) {
            private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = 42f
                textAlign = android.graphics.Paint.Align.CENTER
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                canvas.drawColor(0x66000000.toInt())
                val cy = height / 2f - (p.descent() + p.ascent()) / 2f
                canvas.drawText("跳过 5", width / 2f, cy, p)
            }
        }
        val w = skRight - skLeft
        val h = skBottom - skTop

        // 1.2 秒后「广告加载进来」：壳从 0 子节点变成有内容。
        // 注意「跳过 5」也要在这时候才加进来 —— 壳初始必须真的是空的，
        // 否则 sawAdShellEmpty 不成立，服务不会走「壳由空变有内容」那条兜底。
        root.postDelayed({
            if (isFinishing) return@postDelayed
            shell.setBackgroundColor(0xFF14161C.toInt())
            val adBody = android.view.View(this).apply { setBackgroundColor(0x00000000) }
            shell.addView(adBody, 0, FrameLayout.LayoutParams(-1, -1))
            shell.addView(drawn, FrameLayout.LayoutParams(w, h).apply { leftMargin = skLeft; topMargin = skTop })
            DebugLog.add("TEST", "陷阱：广告壳已加载内容（壳从空变有内容）")
        }, 1200L)

        shell.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                val inSkip = e.x >= skLeft && e.x <= skRight && e.y >= skTop && e.y <= skBottom
                if (inSkip) {
                    // 广告关掉：把壳从树里摘掉，主界面立刻露出来
                    (v.parent as? android.view.ViewGroup)?.removeView(v)
                    DebugLog.add("TEST", "陷阱：跳过命中，广告已关闭")
                    toast("陷阱：跳过命中")
                } else {
                    DebugLog.add("MISCLICK", "陷阱：点在广告本体上（未命中跳过）")
                }
            }
            true
        }

        setContentView(root)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()
        root.postDelayed({ if (!isFinishing) finish() }, 15000L)
    }

    /**
     * 模拟「自绘开屏广告」：整页只有一个 splash_ad_container，无障碍树里没有任何
     * 跳过按钮节点（和迅雷那类广告一样）。右上角铺一块透明的命中区，
     * 服务按机型锚点轻点时会落到这里，用来验证坐标兜底的落点对不对。
     */
    private fun setupSplashBlindPage(noTarget: Boolean = false) {
        val root = FrameLayout(this).apply {
            id = R.id.splash_ad_container
            setBackgroundColor(0xFF101010.toInt())
        }

        val tip = TextView(this).apply {
            setTextColor(0xFF9E9E9E.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            text = if (noTarget) {
                "模拟「盲点也点不中」的开屏广告\n用于验证失败留证与上报"
            } else {
                "模拟自绘开屏广告\n无障碍树里没有跳过按钮，只能按机型锚点轻点"
            }
        }
        root.addView(
            tip,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        if (!noTarget) {
            // 右上角「画上去的」跳过键：x 1200~1400，y 168~340（覆盖 anchor1 = 1296,257）
            val hot = android.view.View(this)
            val lp = FrameLayout.LayoutParams(dp(200), dp(172)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(48)
                rightMargin = dp(40)
            }
            hot.setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    DebugLog.add("TEST", "盲点命中跳过区 x=${e.rawX.toInt()} y=${e.rawY.toInt()}")
                    tip.text = "命中 ✓\n(${e.rawX.toInt()}, ${e.rawY.toInt()})"
                    hot.postDelayed({ if (!isFinishing) finish() }, 700L)
                }
                true
            }
            root.addView(hot, lp)
        }

        setContentView(root)

        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        // 「广告自己播完」模拟（v1.21.10）：真实开屏广告只有 3~5 秒，
        // 播完就露出应用主界面。服务正是靠「广告特征消失 + 全程没点中」判断
        // 「这次没跳过去」，所以这里把壳换成主界面样子并摘掉广告 id，
        // 不换 Activity（换了会触发别的分支，测不到）。
        val autoEnd = intent.getLongExtra("autoend", 0L)
        if (autoEnd > 0) {
            root.postDelayed({
                if (isFinishing) return@postDelayed
                root.removeAllViews()
                root.id = android.view.View.NO_ID          // 摘掉 splash_ad_container
                root.setBackgroundColor(0xFFF4F6FA.toInt())
                val home = TextView(this).apply {
                    text = "广告播完了，这里是应用主界面"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTextColor(0xFF69718A.toInt())
                }
                root.addView(home, FrameLayout.LayoutParams(-1, -1))
                listOf("搜索", "文件", "共享", "工具").forEachIndexed { i, label ->
                    root.addView(
                        TextView(this).apply {
                            text = label
                            textSize = 15f
                            gravity = Gravity.CENTER
                            setTextColor(0xFF11131A.toInt())
                            setBackgroundColor(0xFFE8EDF7.toInt())
                            isClickable = true
                        },
                        FrameLayout.LayoutParams(dp(150), dp(62)).apply {
                            leftMargin = dp(24) + (i % 2) * dp(180)
                            topMargin = dp(420) + (i / 2) * dp(90)
                        }
                    )
                }
                DebugLog.add("TEST", "靶子：广告已播完，露出主界面（未跳过）")
            }, autoEnd)
        }

        root.postDelayed({ if (!isFinishing) finish() }, 9000L)
    }


    // ------------------------------------------------------------------ 浮层广告（百度网盘形态）

    /**
     * 复刻百度网盘的开屏形态（v1.19.0 的靶子）：
     *
     *   fl_main_container
     *     ├─ 首页内容（一堆可点控件、十几个文字节点）
     *     └─ fl_ad_container（整屏、可点）← 广告就画在这层壳里
     *          └─ tobil_splash_skip_ll（可点）→ TextView「跳过 5」（自身不可点）
     *
     * 关键点：
     *   1) 首页内容是**一开始就有**的，广告 1.5 秒后才盖上来——和真机一样；
     *   2) 整棵树里始终有十几个可点控件，所以「整页稀疏度」永远判不成广告页；
     *   3) 跳过文字自身不可点，只能点它的父容器；父容器一旦被跳过，就点不动了；
     *   4) fl_ad_container 自身可点，服务如果去点它，就是「打开广告」——记误点。
     */

    // ------------------------------------------------------------------ 自绘开屏（迅雷形态）

    /**
     * 复刻迅雷的开屏（v1.20.0）：
     *
     *   hermes2_ad_container / splash_ad_container 两张整屏壳上下叠着，
     *   里面**一个可点节点都没有**（跳过键是 Canvas 画上去的）。
     *   实测真机上跳过键在 [1139,196] → [1398,315]，也就是右上角往里一点的
     *   一条 260×120 的横条。
     *
     * 这个靶子的价值：验证「三件事」
     *   1) 整页 0 可点时，智能盲点必须被放行（容器判定）；
     *   2) 新加的锚点（0.88w / top+4.2%）是不是真的落在跳过键上；
     *   3) 落空的那一下不能被记成「有效锚点」（旧版就这么把错锚点学进去了）。
     */
    private fun setupDrawnSplashPage() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF14161C.toInt()) }

        // 两层广告壳：和真机一样，外层 hermes2、内层 splash
        val hermes = FrameLayout(this).apply {
            id = R.id.hermes2_ad_container
            setBackgroundColor(0xFF14161C.toInt())
        }
        val shell = FrameLayout(this).apply {
            id = R.id.splash_ad_container
            setBackgroundColor(0xFF14161C.toInt())
        }
        root.addView(hermes, FrameLayout.LayoutParams(-1, -1))
        hermes.addView(shell, FrameLayout.LayoutParams(-1, -1))

        val tip = TextView(this).apply {
            text = "模拟迅雷开屏（自绘跳过键）\n无障碍树里没有任何 可点 节点"
            textSize = 15f
            setTextColor(0xFF9AA3B7.toInt())
            gravity = Gravity.CENTER
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        shell.addView(
            tip,
            FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER }
        )

        // 画上去的「跳过 5」：不可点、不可聚焦，只有像素。
        // 尺寸必须对齐真机实测：Xiaomi 14 Pro 上是 [1139,196] → [1398,315]（259×119px）。
        // 早期版本按 dp 算，算成了 910×420px，比真机大三倍多，锚点 1296 差 3px 打空。
        val dm = resources.displayMetrics
        // v1.24.0：`--ez jitter true` 让跳过键每次启动都换个位置，
        // 模拟「同一个应用换素材、跳过键位置会变」。固定锚点会打空，视觉定位应该照样命中。
        val jitter = intent.getBooleanExtra("jitter", false)
        val jy = if (jitter) dp((System.currentTimeMillis() % 70L).toInt()) else 0
        val jx = if (jitter) dp(((System.currentTimeMillis() / 7) % 30L).toInt()) else 0
        val skLeft = (dm.widthPixels * 0.791f).toInt() - jx
        val skTop = (dm.heightPixels * 0.0613f).toInt() + jy
        val skRight = (dm.widthPixels * 0.971f).toInt() - jx
        val skBottom = (dm.heightPixels * 0.0984f).toInt() + jy
        if (jitter) DebugLog.add("TEST", "自绘开屏：跳过键位置抖动 dx=$jx dy=$jy")
        // 用 Canvas 画字：没有 text 属性、没有任何可读的无障碍节点 —— 这才和真机一致
        val drawn = object : android.view.View(this) {
            private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = 42f
                textAlign = android.graphics.Paint.Align.CENTER
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                canvas.drawColor(0x66000000.toInt())
                val cy = height / 2f - (p.descent() + p.ascent()) / 2f
                canvas.drawText("跳过 5", width / 2f, cy, p)
            }
        }
        drawn.isClickable = false
        drawn.isFocusable = false
        val drawnLp = FrameLayout.LayoutParams(
            skRight - skLeft, skBottom - skTop
        ).apply {
            leftMargin = skLeft
            topMargin = skTop
        }
        shell.addView(drawn, drawnLp)

        // 整块广告壳处理触摸：只有落在「跳过键」那一条里才算命中
        shell.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                val x = e.x
                val y = e.y
                val hit = run {
                    val loc = IntArray(2)
                    drawn.getLocationOnScreen(loc)
                    val r = android.graphics.Rect(
                        loc[0], loc[1],
                        loc[0] + drawn.width, loc[1] + drawn.height
                    )
                    val loc2 = IntArray(2)
                    v.getLocationOnScreen(loc2)
                    r.contains((x + loc2[0]).toInt(), (y + loc2[1]).toInt())
                }
                if (hit) {
                    // `--ez failtest true` 时页面不关：用来模拟「点中了但广告还开着」，
                    // 配合手动上滑回桌面，专门测「补发的那一发会不会落到桌面上」。
                    if (intent.getBooleanExtra("failtest", false)) {
                        DebugLog.add("TEST", "自绘开屏：命中跳过（failtest，保持不关）")
                        return@setOnTouchListener true
                    }
                    DebugLog.add("TEST", "自绘开屏：跳过键命中 ✓")
                    toast("自绘开屏：命中跳过")
                    finish()
                } else {
                    DebugLog.add(
                        "MISCLICK",
                        "自绘开屏：点在广告上（未命中跳过） raw=(${(e.rawX).toInt()}, ${(e.rawY).toInt()})"
                    )
                }
            }
            true
        }

        // 真机树里还有一个不可见的 init_time 文本节点
        shell.addView(
            TextView(this).apply {
                id = R.id.init_time
                text = "0"
                visibility = android.view.View.INVISIBLE
            }
        )

        setContentView(root)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()
        root.postDelayed({ if (!isFinishing) finish() }, 12000L)
    }

    // ------------------------------------------------------------------ 浮层广告·跳过键读不到（网盘真机形态）

    /**
     * 百度网盘那种组合拳（v1.20.3 的靶子）：
     *
     *   · 首页一直在：10 个可点控件 → 整页"很满"，稀疏度判定永远不成立；
     *   · fl_ad_container 常驻，广告来了才往里面塞内容（WebView / 广告 View）；
     *   · 跳过键是**画**上去的：无障碍树里没有任何节点，只能靠坐标盲点。
     *
     * 这三个条件同时成立时，旧版本会：整页判非广告（因为首页可交互太多）→
     * 点击闸门挡住 → 也不盲点（既不是空壳也不是空白页）→ 什么都不做。
     */
    private fun setupOverlayBlindPage() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFFF4F6FA.toInt()) }
        val main = FrameLayout(this).apply { id = R.id.fl_main_container }
        root.addView(main, FrameLayout.LayoutParams(-1, -1))

        val home = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        main.addView(home, FrameLayout.LayoutParams(-1, -1))
        listOf("搜索框", "传输", "上传", "我的文件", "共享", "最近", "收藏", "工具", "相册", "备份")
            .forEach { t ->
                home.addView(TextView(this).apply {
                    text = t
                    textSize = 18f
                    setTextColor(0xFF11131A.toInt())
                    setPadding(dp(16), dp(20), dp(16), dp(20))
                    isClickable = true
                    setOnClickListener { toast("首页：$t") }
                })
            }

        val shell = FrameLayout(this).apply {
            id = R.id.fl_ad_container
            setBackgroundColor(0x00000000)
        }
        main.addView(shell, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        val dm = resources.displayMetrics
        val skLeft = (dm.widthPixels * 0.791f).toInt()
        val skTop = (dm.heightPixels * 0.0613f).toInt()
        val skRight = (dm.widthPixels * 0.971f).toInt()
        val skBottom = (dm.heightPixels * 0.0984f).toInt()

        // 1.2 秒后广告"加载"进壳里（壳从此有内容）
        root.postDelayed({
            if (isFinishing) return@postDelayed
            shell.setBackgroundColor(0xFF1B1F2A.toInt())

            // 广告本体：可点，点了算误点
            val adBody = object : android.view.View(this) {
                private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF7B61FF.toInt()
                }

                override fun onDraw(canvas: android.graphics.Canvas) {
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
                }
            }
            adBody.setOnClickListener {
                DebugLog.add("MISCLICK", "误点！点到广告本体（等于点进广告）")
            }
            shell.addView(adBody, FrameLayout.LayoutParams(-1, -1))

            // 短「广告」标记（可读节点，用来验证 adLabel 信号）
            shell.addView(TextView(this).apply {
                text = "广告"
                textSize = 11f
                setTextColor(0x99FFFFFF.toInt())
            }, FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                leftMargin = dp(16)
                bottomMargin = dp(24)
            })

            // 跳过键：Canvas 画字，树里没有节点
            val drawn = object : android.view.View(this) {
                private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    textSize = 42f
                    textAlign = android.graphics.Paint.Align.CENTER
                }

                override fun onDraw(canvas: android.graphics.Canvas) {
                    canvas.drawColor(0x66000000.toInt())
                    val cy = height / 2f - (p.descent() + p.ascent()) / 2f
                    canvas.drawText("跳过 3", width / 2f, cy, p)
                }
            }
            drawn.isClickable = false
            drawn.isFocusable = false
            // 跳过层自己吃触摸：真机上跳过键就是这样一个「画上去、只响应触摸」的 View。
            // 注意不能靠父容器接事件 —— 广告本体是全屏可点 View，会把触摸抢走。
            drawn.setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    DebugLog.add("TEST", "浮层广告·盲点命中跳过键 ✓")
                    toast("命中：跳过（盲点）")
                    finish()
                }
                true
            }
            shell.addView(drawn, FrameLayout.LayoutParams(skRight - skLeft, skBottom - skTop).apply {
                leftMargin = skLeft
                topMargin = skTop
            })
            DebugLog.add("TEST", "浮层广告（跳过键不可读）已出现")
        }, 1200L)

        root.postDelayed({ if (!isFinishing) finish() }, 12000L)
    }

    private fun setupOverlayAdPage() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFFF4F6FA.toInt()) }
        val main = FrameLayout(this).apply { id = R.id.fl_main_container }
        root.addView(main, FrameLayout.LayoutParams(-1, -1))

        // ---- 首页内容：故意做「很满」，可点控件 ≥ 12 个
        val home = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        main.addView(home, FrameLayout.LayoutParams(-1, -1))
        val titles = listOf("搜索框", "传输", "上传", "我的文件", "共享", "最近", "收藏", "工具", "相册", "备份")
        titles.forEach { t ->
            val row = TextView(this).apply {
                text = t
                textSize = 18f
                setTextColor(0xFF11131A.toInt())
                setPadding(dp(16), dp(20), dp(16), dp(20))
                isClickable = true
                setOnClickListener { toast("首页：$t") }
            }
            home.addView(row)
        }
        val tips = TextView(this).apply {
            text = "模拟百度网盘首页：\n广告浮层会盖在这上面，跳过键在浮层里"
            textSize = 13f
            setTextColor(0xFF69718A.toInt())
        }
        home.addView(tips)

        // ---- 广告壳：一开始就在（真机的 fl_ad_container 常驻，只是空着）
        val shell = FrameLayout(this).apply {
            id = R.id.fl_ad_container
            isClickable = true
            setBackgroundColor(0x00000000)
            setOnClickListener {
                DebugLog.add("MISCLICK", "误点！点到了整屏广告壳 fl_ad_container（等于打开广告）")
                toast("误点：点到了广告壳")
            }
            // 只记坐标、不拦点击：事后能看出这一下落在哪（排查一次性偶发用）
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    DebugLog.add(
                        "TAP",
                        "广告壳收到点击 raw=(" + e.rawX.toInt() + ", " + e.rawY.toInt() + ")"
                    )
                }
                false
            }
        }
        main.addView(shell, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        // ---- 1.5 秒后广告内容盖上来（真机常见 1~3 秒）
        root.postDelayed({
            if (isFinishing) return@postDelayed
            shell.setBackgroundColor(0xFF1B1F2A.toInt())

            val adImage = TextView(this).apply {
                text = "广告大图"
                textSize = 26f
                setTextColor(0xFF6C7488.toInt())
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener {
                    DebugLog.add("MISCLICK", "误点！点到了广告大图（等于点进广告）")
                }
            }
            shell.addView(adImage, FrameLayout.LayoutParams(-1, -1))

            val adMark = TextView(this).apply {
                text = "广告"
                textSize = 11f
                setTextColor(0x80FFFFFF.toInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            shell.addView(
                adMark,
                FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    leftMargin = dp(16)
                    bottomMargin = dp(24)
                }
            )

            // ---- 跳过键：父容器可点，文字自身不可点（和百度 SDK 一样）
            val skipWrap = android.widget.LinearLayout(this).apply {
                id = R.id.tobil_splash_skip_ll
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                setBackgroundColor(0x66000000)
                setOnClickListener {
                    DebugLog.add("TEST", "靶子浮层广告被跳过（点中 tobil_splash_skip_ll）")
                    toast("浮层广告：跳过命中")
                    finish()
                }
            }
            val skipText = TextView(this).apply {
                text = "跳过 5"
                textSize = 15f
                setTextColor(0xFFFFFFFF.toInt())
                isClickable = false
                isFocusable = false
            }
            skipWrap.addView(skipText, android.widget.LinearLayout.LayoutParams(-2, -2))

            val lp = FrameLayout.LayoutParams(dp(260), dp(120)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(56)
                rightMargin = dp(40)
            }
            shell.addView(skipWrap, lp)
            DebugLog.add("TEST", "浮层广告已出现：跳过键在 (${dp(260)})×(120) 右上角")
        }, 1500L)

        root.postDelayed({ if (!isFinishing) finish() }, 12000L)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 全屏触摸探针：不管点在哪都记一行。
     * 用来验证「手势点击到底有没有真的落到屏幕上」——视频层广告只能靠它。
     *
     *   adb shell am start -n <包名>/.AdTestActivity --ez anytap true
     */
    private fun installAnyTapProbe() {
        val root = findViewById<android.view.View>(android.R.id.content) ?: return
        root.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                DebugLog.add("ANYTAP", "收到触摸 x=${e.rawX.toInt()} y=${e.rawY.toInt()}（手势链路可达）")
            }
            false
        }
    }

    // ------------------------------------------------------------------ 普通应用界面

    private fun setupPlainPage() {
        setContentView(R.layout.activity_plain)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        bindMisclick(R.id.tvTopLeft, "左上角数字 7")
        bindMisclick(R.id.tvTopRight, "右上角数字 5")
        bindMisclick(R.id.tvBottomLeft, "左下角「设置」")
        bindMisclick(R.id.tvBottomRight, "右下角「×」")

        findViewById<FrameLayout>(R.id.plainRoot).postDelayed({
            if (!isFinishing) finish()
        }, 8000L)
    }

    private fun bindMisclick(id: Int, name: String) {
        val v = findViewById<TextView>(id) ?: return
        v.setOnClickListener {
            DebugLog.add("MISCLICK", "误点！普通页面$name 被点中")
            Toast.makeText(this, "误点：$name", Toast.LENGTH_SHORT).show()
        }
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                DebugLog.add("MISCLICK", "误点！普通页面$name 被点中（手势）")
            }
            false
        }
    }

    // ------------------------------------------------------------------ 模拟广告页

    private fun setupAdPage() {
        setContentView(R.layout.activity_adtest)

        val corner = intent.getStringExtra("corner") ?: "tr"
        val label = intent.getStringExtra("label") ?: "跳过 5s"
        val bare = intent.getBooleanExtra("bare", false)

        findViewById<TextView>(R.id.tvInfo).text =
            if (bare) "位置=$corner   文案=$label\n（页面无任何类目标记，弱证据应被拒绝）"
            else "位置=$corner   文案=$label"

        val root = findViewById<FrameLayout>(R.id.adRoot)
        val skip = findViewById<TextView>(R.id.tvSkip)
        skip.text = label

        // noid=true 时把靶子的资源 id 抹掉（换成运行时生成的临时 id，没有资源名）。
        // 用途：验证「自定义规则」是否真的生效。
        // 因为 R.id.tvSkip 的资源名是 tvskip，而 tvskip 在 RuleTables.CERTAIN_IDS 里，
        // 是强证据 —— 不抹掉的话，不加任何自定义规则服务也会点，测不出规则到底有没有起作用。
        if (intent.getBooleanExtra("noid", false)) {
            skip.id = View.generateViewId()
            DebugLog.add("TEST", "靶子 id 已抹掉（noid=true），只剩文案「$label」可作证据")
        }

        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        if (bare) {
            // 去掉页面上的「广告」字样，模拟「只有裸倒计时、页面没有任何类目标记」的场景。
            // 这种情况下服务必须拒绝点击（弱证据缺少页面佐证）。
            findViewById<TextView>(R.id.tvAdMark).text = "通知"
        }

        val lp = skip.layoutParams as FrameLayout.LayoutParams
        lp.gravity = when (corner) {
            "tl" -> Gravity.TOP or Gravity.START
            "bl" -> Gravity.BOTTOM or Gravity.START
            "br" -> Gravity.BOTTOM or Gravity.END
            else -> Gravity.TOP or Gravity.END
        }
        lp.topMargin = 64
        lp.bottomMargin = 140
        lp.leftMargin = 16
        lp.rightMargin = 16
        skip.layoutParams = lp

        skip.setOnClickListener {
            DebugLog.add("TEST", "靶子被点击 corner=$corner label=$label")
            Toast.makeText(this, "命中：$label", Toast.LENGTH_SHORT).show()
            finish()
        }

        if (intent.getBooleanExtra("nc", false)) {
            skip.isClickable = false
            skip.isFocusable = false
            skip.setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    DebugLog.add("TEST", "靶子被手势点中 corner=$corner label=$label")
                    runCatching { finish() }
                }
                true
            }
        }

        root.postDelayed({ if (!isFinishing) finish() }, 8000L)
    }
}
