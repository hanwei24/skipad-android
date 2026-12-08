package com.littlesauce.skipad

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.littlesauce.skipad.databinding.ActivityStressBinding

/**
 * 广告场景压测（v1.21.18）。
 *
 * 为什么单独开一个页面，而不是像以前那样在首页弹个清单让用户一项一项点：
 *   1. 用户要的是「自动化 + 进度条说明走到哪一步」，弹窗做不到「被靶子盖住再回来还在」；
 *   2. 靶子是同一个 AdTestActivity，每项跑完它会自关，回到本页 —— 窗口类名变了，
 *      服务的「同一窗口不重扫」判断自然重置（这是历史上前一版串行跑不稳的根子）；
 *   3. 本页是宿主，进度状态放在这里，靶子盖一层再回来进度还在。
 *
 * 调度只用一个 Handler，不引第三方调度器：串行、可中断、可重跑。
 */
class StressActivity : AppCompatActivity() {

    private lateinit var b: ActivityStressBinding

    private val ui = Handler(Looper.getMainLooper())

    /** 已经跑完的项数 == 下一项的下标。 */
    private var index = 0
    private var running = false
    private val rows = ArrayList<Pair<TextView, TextView>>()

    /**
     * 每项之间的喘息时间。
     *
     * 以前 900ms —— 靶子 3.6 秒自关之后再干等 0.9 秒，七项下来平白多出六秒多。
     * 现在判完就换下一项，只留 200ms 让页面栈稳一下（靶子是 NEW_TASK，新项会盖上来）。
     */
    private val gapMs = 250L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityStressBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 顶部标题原来会被状态栏盖住（真机截图确认）。这里按系统栏 insets 补 padding，
        // 不改主题，免得和首页那套 insets 处理打架。
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.rootStress) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, bars.top + dp(18), v.paddingRight, bars.bottom + dp(28))
            insets
        }

        b.pbStress.max = SimRunner.cases.size

        b.btnStressRestart.setOnClickListener {
            if (running) return@setOnClickListener
            startRun()
        }
        b.btnStressExport.setOnClickListener {
            val f = runCatching { Feedback.write(this) }.getOrNull()
            if (f == null) {
                toast("生成失败")
            } else {
                runCatching { f.appendText("\n\n" + SimRunner.asText()) }
                Feedback.share(this, f)
            }
        }

        buildRows()

        // 进页面自动开跑：用户点「全面模拟跳广告」就是来跑的，不该再让点一次。
        ui.postDelayed({ if (!running) startRun() }, 700)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        SkipAdService.simulateMode = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 调度

    private fun startRun() {
        SimRunner.reset()
        index = 0
        running = true
        b.btnStressRestart.isEnabled = false
        // 重跑时先把上报块收起来，免得上一次的红框挂在新一轮上
        b.cardStressReport.visibility = View.GONE
        renderRows()
        b.pbStress.setProgressCompat(0, true)
        tally()
        runNext()
    }

    private fun runNext() {
        if (!running) return
        if (index >= SimRunner.cases.size) {
            finishRun()
            return
        }
        val c = SimRunner.cases[index]
        b.tvStressStep.text = getString(R.string.stress_step_fmt, index + 1, SimRunner.cases.size, c.name)
        b.tvStressDesc.text = c.desc
        b.pbStress.setProgressCompat(index, true)
        tally()

        SimRunner.runOne(this, c.key) { result ->
            if (isFinishing || isDestroyed) return@runOne
            index++
            renderRows()
            b.pbStress.setProgressCompat(index, true)
            tally()
            // 间隙里把文案推进到「刚跑完这一项」，而不是继续挂着上一项的标题 ——
            // 否则会出现「进度条 2/7、标题还写第 2 项」的错位（真机截图见过）。
            b.tvStressStep.text = if (result.ok) {
                getString(R.string.stress_step_ok, index, SimRunner.cases.size, c.name)
            } else {
                getString(R.string.stress_step_bad, index, SimRunner.cases.size, c.name)
            }
            b.tvStressStep.setTextColor(getColor(if (result.ok) R.color.ok else R.color.danger))
            b.tvStressDesc.text = result.note
            ui.postDelayed({ runNext() }, gapMs)
        }
    }

    private fun finishRun() {
        running = false
        SkipAdService.simulateMode = false
        b.btnStressRestart.isEnabled = true
        val fail = SimRunner.failCount()
        b.pbStress.setProgressCompat(SimRunner.cases.size, true)
        b.tvStressStep.text = if (fail == 0) {
            getString(R.string.stress_done_ok, SimRunner.cases.size)
        } else {
            getString(R.string.stress_done_bad, fail)
        }
        b.tvStressStep.setTextColor(getColor(if (fail == 0) R.color.ok else R.color.danger))
        b.tvStressDesc.text = getString(R.string.stress_done_desc)
        // v1.22.1：有项没过就把「发给作者」摆出来。以前只有底部「导出结果」这一个
        // 入口，用户看到红叉往往直接退了，日志也就没了。
        b.cardStressReport.visibility = if (fail == 0) View.GONE else View.VISIBLE
        b.btnStressReport.setOnClickListener {
            val f = runCatching { Feedback.write(this) }.getOrNull()
            if (f == null) {
                toast(getString(R.string.stress_report_fail))
            } else {
                runCatching { f.appendText("\n\n【广告场景压测结果】\n" + SimRunner.asText()) }
                Feedback.share(this, f)
            }
        }
        tally()
    }

    // ------------------------------------------------------------------ 渲染

    /** 先把七行一次性建出来（未跑的显示「待跑」），跑完一项只改这一行的状态。 */
    private fun buildRows() {
        b.llStressRows.removeAllViews()
        rows.clear()
        SimRunner.cases.forEach { c ->
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(10), dp(18), dp(10))
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val mark = TextView(this).apply {
                text = "–"
                textSize = 13f
                setTextColor(getColor(R.color.text_tertiary))
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                width = dp(22)
            }
            val name = TextView(this).apply {
                text = c.name
                textSize = 14f
                setTextColor(getColor(R.color.text_primary))
            }
            head.addView(mark)
            head.addView(name)

            val note = TextView(this).apply {
                text = getString(R.string.stress_pending)
                textSize = 11.5f
                setTextColor(getColor(R.color.text_tertiary))
                setPadding(dp(22), dp(3), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            wrap.addView(head)
            wrap.addView(note)
            b.llStressRows.addView(wrap)
            rows.add(mark to note)
        }
    }

    private fun renderRows() {
        SimRunner.cases.forEachIndexed { i, c ->
            val r = SimRunner.resultOf(c.key) ?: return@forEachIndexed
            val (mark, note) = rows[i]
            mark.text = if (r.ok) "✓" else "✗"
            mark.setTextColor(getColor(if (r.ok) R.color.ok else R.color.danger))
            note.text = r.note
            note.setTextColor(getColor(if (r.ok) R.color.text_secondary else R.color.danger))
        }
    }

    private fun tally() {
        val done = SimRunner.doneCount()
        val ok = SimRunner.cases.count { SimRunner.resultOf(it.key)?.ok == true }
        val bad = SimRunner.cases.count { SimRunner.resultOf(it.key)?.ok == false }
        b.tvStressTally.text = getString(R.string.stress_tally_fmt, done, SimRunner.cases.size, ok, bad)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    }

    companion object {
        fun open(from: android.content.Context) {
            from.startActivity(Intent(from, StressActivity::class.java))
        }
    }
}
