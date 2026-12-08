package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.littlesauce.skipad.databinding.ActivityOnlineRuleBinding

/**
 * 在线规则库（只有 online 版编译进来）。
 *
 * 页面结构：当前状态卡 → 订阅源列表（点一下就用那个源同步）→ 进度条 → 同步/清空 →
 * 联网版的优点 / 代价两张卡 → 脚注说明与离线版的区别。
 *
 * 优点和代价是用户明确要求写进界面的，所以不做成弹窗，直接铺在页面上。
 */
class OnlineRuleActivity : AppCompatActivity() {

    private lateinit var b: ActivityOnlineRuleBinding
    private val ui = Handler(Looper.getMainLooper())
    private var syncing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        b = ActivityOnlineRuleBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.rootOnline) { v, bars ->
            val top = bars.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottom = bars.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(18), top + dp(18), dp(18), bottom + dp(28))
            bars
        }

        b.btnOnlineSync.setOnClickListener { startSync(null) }
        b.btnOnlineClear.setOnClickListener {
            OnlineRules.clear(this)
            toast(getString(R.string.online_cleared))
            renderState()
        }

        renderProsCons()
        renderSources()
        renderState()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 状态

    private fun renderState() {
        val n = OnlineRules.textCount
        val m = OnlineRules.idCount
        if (n == 0 && m == 0) {
            b.tvOnlineSource.text = getString(R.string.online_title)
            b.tvOnlineStat.text = getString(R.string.online_state_none)
            b.tvOnlineStat.setTextColor(getColor(R.color.text_secondary))
            return
        }
        b.tvOnlineSource.text = OnlineRules.sourceName(this).ifEmpty { "自定义源" }
        b.tvOnlineStat.text = getString(
            R.string.online_state_fmt,
            n, m,
            OnlineRules.url(this),
            OnlineRules.lastSyncText(this)
        )
        b.tvOnlineStat.setTextColor(getColor(R.color.ok))
    }

    private fun renderSources() {
        b.llOnlineSources.removeAllViews()
        OnlineRules.DEFAULT_SOURCES.forEachIndexed { i, (name, url) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(9), dp(8), dp(9))
                isClickable = true
                isFocusable = true
                setOnClickListener { startSync(url) }
            }
            row.addView(TextView(this).apply {
                text = name
                textSize = 13.5f
                setTextColor(getColor(R.color.text_primary))
            })
            row.addView(TextView(this).apply {
                text = url
                textSize = 10.5f
                setTextColor(getColor(R.color.text_tertiary))
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(TextView(this).apply {
                text = getString(R.string.online_source_tap)
                textSize = 10.5f
                setTextColor(getColor(R.color.brand))
                setPadding(0, dp(3), 0, 0)
            })
            b.llOnlineSources.addView(row)
            if (i < OnlineRules.DEFAULT_SOURCES.size - 1) {
                b.llOnlineSources.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                    )
                    setBackgroundColor(getColor(R.color.card_border))
                })
            }
        }
    }

    private fun renderProsCons() {
        b.llOnlinePros.removeAllViews()
        b.llOnlineCons.removeAllViews()

        listOf(
            "词表会随社区订阅变长" to
                    "安装包里的词表是编译期定死的。社区订阅每天都在更新，同步一次就能把新出现的跳过文案、" +
                    "新的关闭键资源名补进来，不用等下次发版。",
            "不需要改安装包" to
                    "同步下来的内容存在应用私有目录，不写安装包、不改签名，随时可以「清空在线规则」退回原状。",
            "只取公开的文本规则" to
                    "拉的是 GKD 社区公开的订阅文件（纯文本规则库），不发你的截图、不发页面内容、不发任何设备信息。",
            "增量部分权重更低" to
                    "在线词条的判定权重是 50，低于应用专属特征（52）和自定义规则（54）。多出来的词条更容易被" +
                    "「小控件 + 四角 + 非系统流程页」这三道闸拦下。"
        ).forEach { (t, d) -> b.llOnlinePros.addView(row(t, d, R.color.ok)) }

        listOf(
            "多了一个网络权限" to
                    "这个版本的 Manifest 里有 android.permission.INTERNET。虽然代码只往订阅地址发请求，但" +
                    "「它能不能联网」这件事从「物理上不可能」变成了「靠代码自觉」—— 这是实打实的代价。",
            "订阅源可能失效" to
                    "GKD 官方订阅 README 已写明「所有规则均暂时停止维护」，第三方源也可能哪天改路径。源挂了同步就" +
                    "会失败，词表退回安装包里的那一份。",
            "词条没经过本项目的负样本测试" to
                    "社区规则是按它们自己的判定逻辑写的，搬过来只做词表用。所以在线词条一律按弱证据处理，" +
                    "绝不放宽「屏幕正中间的同名词也能点」这条底线。",
            "不是 AI" to
                    "它不会理解页面、不会推理、不会自己学。就是下载一份别人整理好的词表做差集。凡是把这类功能" +
                    "叫成「AI 自动进化」的，说的都不是同一种东西。"
        ).forEach { (t, d) -> b.llOnlineCons.addView(row(t, d, R.color.warn)) }
    }

    private fun row(title: String, detail: String, colorRes: Int): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        box.addView(TextView(this).apply {
            text = "· $title"
            textSize = 13f
            setTextColor(getColor(colorRes))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        box.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        })
        return box
    }

    // ------------------------------------------------------------------ 同步

    private fun startSync(url: String?) {
        if (syncing) {
            toast(getString(R.string.online_syncing))
            return
        }
        syncing = true
        b.btnOnlineSync.isEnabled = false
        b.btnOnlineClear.isEnabled = false
        b.pbOnline.visibility = View.VISIBLE
        b.pbOnline.isIndeterminate = true
        b.tvOnlineHint.visibility = View.VISIBLE
        b.tvOnlineHint.setTextColor(getColor(R.color.text_secondary))
        b.tvOnlineHint.text = getString(R.string.online_syncing)

        Thread {
            var last: OnlineRules.SyncResult? = null
            // 没指定源就按列表依次试，第一个成功的直接用
            val candidates = if (url != null) listOf(url) else OnlineRules.DEFAULT_SOURCES.map { it.second }
            for (u in candidates) {
                val r = runCatching { OnlineRules.sync(applicationContext, u) }
                    .getOrElse { OnlineRules.SyncResult(false, u, 0, 0, 0, 0, it.message ?: "未知错误") }
                last = r
                if (r.ok) break
            }
            val res = last
            ui.post {
                syncing = false
                b.pbOnline.isIndeterminate = false
                b.pbOnline.visibility = View.GONE
                b.btnOnlineSync.isEnabled = true
                b.btnOnlineClear.isEnabled = true
                renderState()
                if (res != null && res.ok) {
                    b.tvOnlineHint.setTextColor(getColor(R.color.ok))
                    b.tvOnlineHint.text = getString(
                        R.string.online_sync_ok,
                        res.newTexts, res.newIds, res.totalTexts, res.totalIds
                    )
                    // 同步完立刻让服务用上新词表，不必等重启
                    if (BuildConfig.ONLINE) OnlineRules.init(applicationContext)
                } else {
                    b.tvOnlineHint.setTextColor(getColor(R.color.danger))
                    b.tvOnlineHint.text = getString(
                        R.string.online_sync_fail,
                        res?.msg ?: "全部源都不可用"
                    )
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------ 杂项

    private fun toast(s: String) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(
            when (Prefs.theme(this)) {
                Prefs.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Prefs.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    companion object {
        fun open(from: Context) {
            from.startActivity(Intent(from, OnlineRuleActivity::class.java))
        }
    }
}
