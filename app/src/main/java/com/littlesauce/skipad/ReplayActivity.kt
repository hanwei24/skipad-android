package com.littlesauce.skipad

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * 真实广告回放靶子（v1.24.9）。
 *
 * 压测里那七个靶子是「按我们想象的样子」画的。真机上广告的树长什么样，光靠想象
 * 补不出来：迅雷的跳过键没有 id、网易云的 id 是 skipBtn、百度网盘只有一个
 * ms_skipView_container 容器、抖音整棵树全是混淆 id 且没有跳过字样。这些结构差异
 * 才是漏判和误判的来源，而它们在真机上每次只出现 3~5 秒，抓一次少一次。
 *
 * 所以这个 Activity 把 capture 日志里抓到的**真实树**原样摆出来：
 * 每个节点还原成真实的控件（类名、文字、描述、id、坐标、是否可点全都照抄），
 * 服务那边看到的树和真机那一刻几乎一样。于是同一份真实样本可以无限次回归，
 * 不用联网、不用反复冷启动别人的 App。
 *
 * 用法：
 *   adb shell am start -n <包名>/.ReplayActivity --es case xunlei-5s
 *   adb shell am start -n <包名>/.ReplayActivity            # 不传则按清单顺序跑第一个
 *
 * 判定（都写进调试日志，压测/取证脚本按这个读）：
 *   [TEST] 回放命中   — 应该被点的夹具被点了（hasSkip=true 时算通过）
 *   [MISCLICK] 回放误点 — 不该点的夹具被点了（hasSkip=false 时算失败）
 *
 * 夹具来源：`build_replay_fixtures.ps1` 从 capture 的 [TREE] 段转换而来，
 * 放在 assets/replay 目录下的 json。别手改坐标，改了就失去「真实」的意义。
 */
class ReplayActivity : AppCompatActivity() {

    private var caseName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        caseName = intent.getStringExtra("case") ?: listCases().firstOrNull() ?: ""
        if (caseName.isEmpty()) {
            finish()
            return
        }

        val json = runCatching {
            assets.open("replay/$caseName.json").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (json == null) {
            DebugLog.add("TEST", "回放夹具不存在：$caseName")
            finish()
            return
        }

        val obj = runCatching { JSONObject(json) }.getOrNull()
        if (obj == null) {
            DebugLog.add("TEST", "回放夹具解析失败：$caseName")
            finish()
            return
        }

        val screen = obj.optJSONArray("screen")
        val capW = screen?.optInt(0) ?: 1440
        val capH = screen?.optInt(1) ?: 3200
        val hasSkip = obj.optBoolean("hasSkip", false)
        val nodes = obj.optJSONArray("nodes")

        DebugLog.add(
            "TEST",
            "回放开始 case=$caseName 真实来源=${obj.optString("pkg")} " +
                    "原屏=${capW}x$capH 节点=${nodes?.length() ?: 0} 样本有跳过键=$hasSkip"
        )

        val dm = resources.displayMetrics
        val scaleX = dm.widthPixels.toFloat() / capW
        val scaleY = dm.heightPixels.toFloat() / capH

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.WHITE)

        // 按深度还原父子关系：dump 是 DFS 顺序，缩进就是深度，拿一个栈就能拼回去。
        val stack = ArrayList<View>(24)
        val count = nodes?.length() ?: 0

        for (i in 0 until count) {
            val n = nodes!!.optJSONObject(i) ?: continue
            val depth = n.optInt("d", 0)
            val rect = n.optJSONArray("r")
            val l = ((rect?.optInt(0) ?: 0) * scaleX).toInt()
            val t = ((rect?.optInt(1) ?: 0) * scaleY).toInt()
            val r = ((rect?.optInt(2) ?: 0) * scaleX).toInt()
            val b = ((rect?.optInt(3) ?: 0) * scaleY).toInt()

            val text = n.optString("t", "")
            val desc = n.optString("s", "")
            val idName = n.optString("i", "")
            val cls = n.optString("c", "View")

            // 真实类名要照抄：Detector 会拿 class 判断是不是广告壳（splash / ad_container），
            // 也会判断是不是容器（childCount）。这里的 getAccessibilityClassName 就是干这个的。
            val v: View = if (text.isNotEmpty()) ReplayTextView(this, cls) else ReplayBoxView(this, cls)
            if (text.isNotEmpty()) (v as TextView).text = text
            if (desc.isNotEmpty()) v.contentDescription = desc

            if (idName.isNotEmpty()) {
                val rid = resources.getIdentifier(idName, "id", packageName)
                if (rid != 0) v.id = rid
            }

            // 这一节点本身算不算「跳过键」：文字或 id 带跳过语义。
            // 夹具级别的 hasSkip 只用于日志说明，判定按节点来 —— 同一个真实页面里
            // 既有跳过键也有「查看详情」，点错哪个要看具体落点。
            val nodeIsSkip = text.contains("跳过") || text.contains("跳過") ||
                    text.contains("skip", ignoreCase = true) ||
                    idName.contains("skip", ignoreCase = true) ||
                    idName.contains("jump", ignoreCase = true)

            // 真实树里「可点」才是可点。全设成可点会骗到服务：它按可交互控件数判断
            // 「这屏是应用主界面」，真广告页可点数远没有树节点数多（百度网盘那屏 219 个节点
            // 里只有一部分可点）。照抄真实标志位，回放才有意义。
            val clickable = n.optBoolean("k", false)
            if (clickable) {
                v.isClickable = true
                v.setOnClickListener { onNodeClicked(caseName, text, desc, idName, nodeIsSkip) }
            }

            // 深度收敛：把栈剪到父节点那一层
            while (stack.size > depth) stack.removeAt(stack.size - 1)
            val parent: ViewGroup = if (stack.isEmpty()) root else stack.last() as? ViewGroup ?: root

            val pw = (r - l).coerceAtLeast(1)
            val ph = (b - t).coerceAtLeast(1)
            val lp = FrameLayout.LayoutParams(pw, ph)
            if (parent === root) {
                lp.leftMargin = l
                lp.topMargin = t
            } else {
                // 子节点用相对父节点的偏移（parent.left/top 是父控件在屏幕上的绝对位置）
                lp.leftMargin = l - parent.left
                lp.topMargin = t - parent.top
            }
            root.clipChildren = false
            parent.clipChildren = false
            // R7：真实开屏里「首页先铺开、浮层和跳过键晚一到数秒才进树」是常态
            // （百度网盘 1.7 秒壳有内容、约 3 秒才把「跳过 5」渲染进树）。
            // 夹具一次铺完会让服务第一拍就看到跳过键，复现不了「提前停扫」。
            // at=毫秒 表示这个节点到点才挂上（父节点已建好，父子关系不变；
            // 父未 attach 时它的子树不进无障碍树，正好等价于「还没渲染」）。
            val delayAt = n.optInt("at", 0).toLong()
            if (delayAt > 0L) {
                DebugLog.add("TEST", "延迟节点 id=$idName at=${delayAt}ms 父=${parent.javaClass.simpleName}")
                root.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        val ok = runCatching { parent.addView(v, lp) }.isSuccess
                        DebugLog.add("TEST", "延迟挂载 id=$idName ok=$ok 已挂=${v.parent != null}")
                    }
                }, delayAt)
            } else {
                parent.addView(v, lp)
                if (idName == "tv_skip" || idName == "fl_float_layer") {
                    DebugLog.add("TEST", "立即挂载 id=$idName 父=${parent.javaClass.simpleName} 父内子数=${parent.childCount} 栈=${stack.size}/d=$depth")
                }
            }

            while (stack.size <= depth) stack.add(v)
            stack[depth] = v
        }

        setContentView(root)
        DebugLog.add("TEST", "回放已铺好 case=$caseName 视图数=${root.childCount}")

        // R7：开屏浮层晚到。主树先铺开，4000ms 后才把 <case>.part2.json 的跳过键
        // 直接挂到 root（绝对坐标），复现「首页已亮、跳过键迟到」的真实时序。
        val part2 = runCatching {
            assets.open("replay/$caseName.part2.json").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (part2 != null) {
            root.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    runCatching {
                        val arr = org.json.JSONArray(part2)
                        for (i in 0 until arr.length()) {
                            val n = arr.getJSONObject(i)
                            val rr = n.getJSONArray("r")
                            val l = rr.getInt(0); val t = rr.getInt(1)
                            val rgt = rr.getInt(2); val btm = rr.getInt(3)
                            val v = TextView(this)
                            v.text = n.optString("t", "")
                            v.isClickable = n.optBoolean("k", false)
                            if (v.isClickable) {
                                v.setOnClickListener {
                                    onNodeClicked(caseName, v.text.toString(), "", n.optString("i", ""), true)
                                }
                            }
                            val lp = FrameLayout.LayoutParams((rgt - l).coerceAtLeast(1), (btm - t).coerceAtLeast(1))
                            lp.leftMargin = l
                            lp.topMargin = t
                            root.addView(v, lp)
                        }
                        DebugLog.add("TEST", "浮层已挂 case=$caseName 节点=${arr.length()}")
                    }
                }
            }, 4000L)
        }

        root.postDelayed({ if (!isFinishing) finish() }, 12000L)
    }

    private fun onNodeClicked(
        case: String,
        text: String,
        desc: String,
        idName: String,
        expectedSkip: Boolean
    ) {
        val label = text.ifEmpty { desc.ifEmpty { idName } }
        if (expectedSkip) {
            DebugLog.add("TEST", "回放命中 case=$case 控件=「$label」id=$idName")
        } else {
            DebugLog.add("MISCLICK", "回放误点 case=$case 控件=「$label」id=$idName —— 这屏本来没有跳过键")
        }
        Toast.makeText(this, if (expectedSkip) "命中：$label" else "误点：$label", Toast.LENGTH_SHORT).show()
        runCatching { finish() }
    }

    private fun listCases(): List<String> = runCatching {
        (assets.list("replay") ?: emptyArray())
            .filter { it.endsWith(".json") }
            .map { it.removeSuffix(".json") }
            .sorted()
    }.getOrDefault(emptyList())

    /** 文字节点：类名照抄真实树（很多广告把跳过键写成自定义 TextView 子类）。 */
    private class ReplayTextView(c: android.content.Context, private val real: String) : TextView(c) {
        override fun getAccessibilityClassName(): CharSequence = real
    }

    /** 非文字节点：容器 / 图片 / 自定义 View。 */
    private class ReplayBoxView(c: android.content.Context, private val real: String) : View(c) {
        init {
            background = ColorDrawable(Color.TRANSPARENT)
        }

        override fun getAccessibilityClassName(): CharSequence = real
    }
}
