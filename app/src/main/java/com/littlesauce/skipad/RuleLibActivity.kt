package com.littlesauce.skipad

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.littlesauce.skipad.databinding.ActivityRuleLibBinding
import com.littlesauce.skipad.databinding.ItemRuleRowBinding
import com.littlesauce.skipad.rule.AppTraits
import com.littlesauce.skipad.rule.RuleTables

/**
 * 识别库（v1.21.18）。
 *
 * 把「这个 App 到底认哪些字」摊开给用户看，四个选项卡：
 *   词条 —— 跳过/关闭/动作/泛跳过/词元/危险词，逐条列出
 *   按应用 —— 36 个有专属特征的应用，各自认得哪些 id / 文案，以及装没装
 *   id 证据 —— 确定跳过 / 广告容器 / 关闭类，逐条列出
 *   生效状态 —— 四道闸门当前是开是关，以及它们分别在挡什么
 *
 * 全部只读，数据来自编译期生成的两张表（RuleTables / AppTraits），
 * 页面上没有任何「编辑规则」入口 —— 想加自定义规则去设备自检页。
 */
class RuleLibActivity : AppCompatActivity() {

    private lateinit var b: ActivityRuleLibBinding
    private var adapter = RowAdapter()

    /** 一格。header=true 表示是分组标题。 */
    private data class Row(
        val title: String,
        val sub: String = "",
        val tag: String = "",
        val header: Boolean = false,
        val accent: Int = 0
    )

    private val tabs = listOf("词条", "按应用", "id 证据", "生效状态")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityRuleLibBinding.inflate(layoutInflater)
        setContentView(b.root)

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.rootRuleLib) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, bars.top + dp(18), v.paddingRight, bars.bottom)
            insets
        }

        b.rvRuleLib.layoutManager = LinearLayoutManager(this)
        b.rvRuleLib.adapter = adapter

        tabs.forEach { b.tabsRuleLib.addTab(b.tabsRuleLib.newTab().setText(it)) }
        b.tabsRuleLib.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                show(tab.position)
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
        })

        show(0)
    }

    private fun show(which: Int) {
        val data = when (which) {
            0 -> wordRows()
            1 -> appRows()
            2 -> idRows()
            else -> stateRows()
        }
        adapter.submit(data)
        b.rvRuleLib.scrollToPosition(0)
    }

    // ------------------------------------------------------------------ 数据

    private fun wordRows(): List<Row> = buildList {
        fun group(name: String, hint: String, arr: Array<String>) {
            add(Row(name, hint, arr.size.toString(), header = true))
            arr.forEach { add(Row(it)) }
        }
        group(
            "跳过（精确 · 命中即点）",
            "整句完全等于这些词才算数，不看位置",
            RuleTables.SKIP_STRONG
        )
        group(
            "关闭 / 拒绝（精确 · 需广告壳）",
            "要先认出页面是广告，才允许点这些词",
            RuleTables.SOFT_CLOSE_WORDS
        )
        group(
            "广告内动作（精确 · 需广告壳）",
            "不感兴趣 / 屏蔽此广告这类，同样要先确认广告页",
            RuleTables.ACTION_WORDS
        )
        group(
            "泛跳过（只在广告页里认）",
            "跳过引导、跳过登录这类日常按钮，普通页面上绝不点",
            RuleTables.SKIP_GENERIC
        )
        group(
            "包含匹配词元",
            "短句里出现这些片段就算，要求长度 ≤ 12",
            RuleTables.SKIP_TOKENS
        )
        group(
            "危险词（出现即放弃）",
            "整页只要出现一个，这一屏就不再考虑点击",
            RuleTables.DANGER_SUBSTR
        )
    }

    private fun appRows(): List<Row> = buildList {
        add(
            Row(
                "有专属特征的应用",
                "这些应用认得自己特有的跳过键，命中权重最高",
                AppTraits.APPS.size.toString(),
                header = true
            )
        )
        val pm = packageManager
        AppTraits.APPS.forEach { (pkg, n) ->
            val installed = runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            // 学习统计：这个应用在你自己机器上学到了什么、成不成功
            val (lCnt, lHits, lFails) = runCatching { Learned.stats(this@RuleLibActivity, pkg) }
                .getOrDefault(Triple(0, 0, 0))
            add(
                Row(
                    if (installed) label else pkg,
                    buildString {
                        append(pkg)
                        append(" · ")
                        append(if (installed) "已装" else "未装")
                        if (lCnt > 0) {
                            append(" · 已学 ")
                            append(lCnt)
                            append(" 条（成功 ")
                            append(lHits)
                            if (lFails > 0) {
                                append(" / 失败 ")
                                append(lFails)
                            }
                            append("）")
                        }
                    },
                    "$n 项"
                )
            )
            AppTraits.idsOf(pkg).forEach { add(Row("  id  $it", tag = "跳过键")) }
            AppTraits.textsOf(pkg).forEach { add(Row("  文案  $it", tag = "跳过文案")) }
            Learned.forPkg(this@RuleLibActivity, pkg).forEach {
                add(Row("  记忆  ${it.title()}", it.statText(), tag = "本机学过"))
            }
        }
    }

    private fun idRows(): List<Row> = buildList {
        fun group(name: String, hint: String, arr: Array<String>) {
            add(Row(name, hint, arr.size.toString(), header = true))
            arr.forEach { add(Row(it)) }
        }
        group(
            "确定跳过 id",
            "撞上就直接当成跳过键，不看文案",
            RuleTables.CERTAIN_IDS
        )
        group(
            "广告容器 id",
            "祖先链里出现这些，说明这一屏是广告",
            RuleTables.AD_CONTAINER_IDS
        )
        group(
            "关闭类 id",
            "只作辅助证据，还要过位置和体量两道闸",
            RuleTables.CLOSE_IDS
        )
    }

    private fun stateRows(): List<Row> {
        val ctx = this
        val running = SkipAdService.state(ctx) == SkipAdService.State.RUNNING
        val enabled = Prefs.enabled(ctx)
        val loose = Prefs.loose(ctx)
        val minScore = Prefs.effectiveMinScore(ctx)
        val gesture = Prefs.gesture(ctx)
        val blind = Prefs.smartBlind(ctx)
        val learn = Prefs.learn(ctx)
        val diag = Prefs.diag(ctx)
        val capture = Prefs.capture(ctx)
        val aggressive = Prefs.aggressive(ctx)
        return buildList {
            add(Row("本机当前状态", "这一栏会随设置变化", "", header = true))
            add(Row("无障碍服务", if (running) "运行中" else "未开启，识别不会生效", if (running) "✓" else "✗"))
            add(Row("总开关", if (enabled) "已开" else "已关", if (enabled) "✓" else "✗"))
            add(Row("识别阈值", "$minScore 分" + if (loose) "（宽松）" else "（标准）", if (loose) "宽松" else "标准"))
            add(Row("激进兜底", if (aggressive) "开（冒烟式盲点，可能误触）" else "关", if (aggressive) "开" else "关"))

            add(Row("四道闸门", "每一道都通过才会点击", "", header = true))
            add(Row("① 危险词闸", "整页出现支付/会员/升级这类词就直接放弃", "常开"))
            add(Row("② 广告壳闸", "软关闭词必须先认出页面是广告", "常开"))
            add(Row("③ 位置体量闸", "小控件 + 在屏幕四角，或已经确认是广告页", "常开"))
            add(Row("④ 文字密度闸", "一屏文字超过 14 条就不是开屏广告页", "常开"))
            add(Row("应用专属特征闸", "${AppTraits.APPS.size} 个应用的已知跳过键，权重 52", "常开"))

            add(Row("兜底能力", "认不出来时的后手", "", header = true))
            add(Row("手势点击兜底", if (gesture) "开" else "关", if (gesture) "开" else "关"))
            add(Row("广告容器盲点", if (blind) "开（只对 splash/ad_container 生效）" else "关", if (blind) "开" else "关"))
            add(Row("按应用记忆", if (learn) "开（记住成功跳过的那个按钮）" else "关", if (learn) "开" else "关"))
            add(
                Row(
                    "记忆 · 版本校验",
                    "记下的是「哪个版本的应用里的按钮」。应用一升级，旧记录自动不再采信，" +
                            "避免拿上一版的 id 去点新版界面",
                    "常开"
                )
            )
            add(
                Row(
                    "记忆 · 失败扣分",
                    "记住的按钮点了没消失，就扣一次分（同时扣命中数）；累计 3 次直接删除这条记忆",
                    "常开"
                )
            )
            add(Row("记录识别现场", if (capture) "开（会往本机写控件树）" else "关", if (capture) "开" else "关"))
            add(Row("排查日志", if (diag) "开（会往本机写日志）" else "关", if (diag) "开" else "关"))

            add(Row("这份数据是什么", "", "", header = true))
            add(Row("来源", RuleTables.SOURCE, ""))
            add(Row("编译日期", RuleTables.BUILD_STAMP, ""))
            add(Row("覆盖应用", "${RuleTables.STAT_APPS} 个应用的规则文件参与编译", ""))
            add(Row("词条合计", "${RuleTables.STAT_WORDS} 条文案 + ${AppTraits.idAppCount} 个应用的 id 特征", ""))
        }
    }

    // ------------------------------------------------------------------ 渲染

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.H>() {

        private var items: List<Row> = emptyList()

        fun submit(list: List<Row>) {
            items = list
            notifyDataSetChanged()
        }

        inner class H(val vb: ItemRuleRowBinding) : RecyclerView.ViewHolder(vb.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): H =
            H(ItemRuleRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: H, position: Int) {
            val r = items[position]
            val vb = holder.vb
            vb.tvRuleTitle.text = r.title
            vb.tvRuleTag.text = r.tag
            if (r.sub.isEmpty()) {
                vb.tvRuleSub.visibility = View.GONE
            } else {
                vb.tvRuleSub.visibility = View.VISIBLE
                vb.tvRuleSub.text = r.sub
            }
            if (r.header) {
                vb.tvRuleTitle.setTextColor(getColor(R.color.brand))
                vb.tvRuleTitle.textSize = 14.5f
                vb.tvRuleTitle.setTypeface(null, android.graphics.Typeface.BOLD)
                vb.tvRuleTag.setTextColor(getColor(R.color.brand))
                vb.tvRuleSub.setTextColor(getColor(R.color.text_tertiary))
            } else {
                vb.tvRuleTitle.setTextColor(getColor(R.color.text_primary))
                vb.tvRuleTitle.textSize = 14f
                vb.tvRuleTitle.setTypeface(null, android.graphics.Typeface.NORMAL)
                vb.tvRuleTag.setTextColor(getColor(R.color.text_tertiary))
                vb.tvRuleSub.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        fun open(from: android.content.Context) {
            from.startActivity(android.content.Intent(from, RuleLibActivity::class.java))
        }
    }
}
