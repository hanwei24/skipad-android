package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.card.MaterialCardView
import com.littlesauce.skipad.databinding.ActivityFlavorBinding
import com.littlesauce.skipad.rule.RuleTables

/**
 * 版本说明：离线版 / 联网版各自是什么、优点在哪、代价是什么。
 *
 * 用户的要求原话是「两个版本，一个直接在应用界面就写明优缺点，另一个也把优缺点说明」。
 * 所以这一页在两个版本里都有入口，内容随 BuildConfig.ONLINE 变 —— 离线版的用户也能
 * 看到「另一个版本是什么样」，不用去别处找。
 *
 * 措辞上刻意不用「AI 自动进化」这种说法：online 版做的事是下载社区订阅的词表做差集，
 * 不是端侧推理。把边界写清楚比把功能说大更有用。
 */
class FlavorActivity : AppCompatActivity() {

    private lateinit var b: ActivityFlavorBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        b = ActivityFlavorBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.rootFlavor) { v, bars ->
            val top = bars.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottom = bars.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(18), top + dp(18), dp(18), bottom + dp(28))
            bars
        }

        if (BuildConfig.ONLINE) renderOnline() else renderOffline()
        addLegal()
    }

    // ------------------------------------------------------------------ 合规与许可

    /**
     * 数据来源、权限边界、存储位置，一次说清。
     *
     * 这一节不是「充数」，是应用商店和用户都会问的四件事：
     *   1. 规则数据哪来的（第三方 MIT 数据，要署名）
     *   2. 收集了什么（没有；联网版也只在你点同步时发一次 GET）
     *   3. 无障碍权限到底能碰什么（很多人以为能看聊天记录）
     *   4. 数据存在哪、怎么删
     *
     * 特意没声明 android:isAccessibilityTool —— 那个标记是给「服务残障人士」的应用用的。
     * 跳过广告不是残障辅助，声明了就是骗系统，宁可每次授权多弹一次风险提示。
     */
    /** v1.23.1：从「一整页说明书」压成四句话，用户只想知道边界，不想读长文。 */
    private fun addLegal() {
        section(getString(R.string.flavor_legal), R.color.text_secondary, listOf(
            "词表从哪来" to
                    "整理自 GKD 社区订阅（MIT 许可），编译期做成静态表，运行时不读外部文件。",
            "没有收集任何东西" to
                    "没有统计、没有崩溃上报、没有设备指纹。离线版没有网络权限；" +
                    "联网版只在你点「立即同步」时取一次公开词表。",
            "无障碍能碰什么" to
                    "只读当前这一屏的控件文字和位置，用来判断是不是开屏广告、哪个是跳过键。" +
                    "不读输入框、不截屏、不点支付。",
            "数据存在哪" to
                    "规则与记忆都在应用私有目录，卸载即删；「日志文件位置 / 清理」可一键清空。"
        ))
    }

    // ------------------------------------------------------------------ 离线版

    private fun renderOffline() {
        badge(getString(R.string.flavor_badge_offline), R.color.ok)
        b.tvFlavorTitle.text = getString(R.string.flavor_offline_title)
        b.tvFlavorSub.text = getString(R.string.flavor_offline_sub)

        section(getString(R.string.flavor_pros), R.color.ok, listOf(
            "不用联网也能用" to
                    "Manifest 里没有网络权限，${RuleTables.STAT_WORDS} 条文案随安装包走，服务器挂了也不影响。",
            "误报控制得严" to
                    "每条文案都过负样本，宁可这一屏不跳，也不乱点。"
        ))

        section(getString(R.string.flavor_cons), R.color.warn, listOf(
            "词表随发版更新" to
                    "新出现的广告形态要等下一版；没覆盖的应用可以自己加一条规则。"
        ))

        section(getString(R.string.flavor_other), R.color.brand, listOf(
            "同项目还有联网版" to
                    "多一个网络权限，能同步社区词表；包名不同，两个可以同时装。"
        ))

        b.tvFlavorFoot.text = getString(R.string.flavor_foot_offline)
    }

    // ------------------------------------------------------------------ 联网版

    private fun renderOnline() {
        badge(getString(R.string.flavor_badge_online), R.color.warn)
        b.tvFlavorTitle.text = getString(R.string.flavor_online_title)
        b.tvFlavorSub.text = getString(R.string.flavor_online_sub)

        section(getString(R.string.flavor_pros), R.color.ok, listOf(
            "词表跟着社区更新" to
                    "点一次「立即同步」就能补进新文案，不用等发版。",
            "随时可以退回" to
                    "同步内容存在私有目录，清空即回到安装包内的词表。"
        ))

        section(getString(R.string.flavor_cons), R.color.warn, listOf(
            "多了一个网络权限" to
                    "只在你自己点同步时，向白名单地址发一次请求，不做回传。",
            "在线词条只算弱证据" to
                    "权重低于应用专属特征，还要过小控件、四角等闸门。"
        ))

        section(getString(R.string.flavor_other), R.color.brand, listOf(
            "同项目还有纯离线版" to
                    "没有网络权限，词表随包走，可信度更高；两个可以同时装。"
        ))

        b.tvFlavorFoot.text = getString(R.string.flavor_foot_online)
    }

    // ------------------------------------------------------------------ 构件

    private fun badge(text: String, colorRes: Int) {
        b.tvFlavorBadge.text = text
        b.tvFlavorBadge.setTextColor(getColor(colorRes))
        b.tvFlavorBadge.setBackgroundColor(
            androidx.core.graphics.ColorUtils.setAlphaComponent(getColor(colorRes), 0x1F)
        )
    }

    private fun section(title: String, colorRes: Int, items: List<Pair<String, String>>) {
        val head = TextView(this).apply {
            text = title
            textSize = 13f
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@FlavorActivity, R.color.text_tertiary))
            setPadding(0, dp(18), 0, dp(6))
        }
        b.llFlavorBody.addView(head)

        val card = MaterialCardView(this).apply {
            setCardBackgroundColor(getColor(R.color.card_bg))
            radius = dp(20).toFloat()
            strokeWidth = dp(1)
            strokeColor = getColor(R.color.card_border)
            cardElevation = 0f
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        items.forEachIndexed { i, (t, d) ->
            if (i > 0) inner.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                ).also { it.topMargin = dp(10); it.bottomMargin = dp(10) }
                setBackgroundColor(getColor(R.color.card_border))
            })
            inner.addView(TextView(this).apply {
                text = t
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(getColor(colorRes))
            })
            inner.addView(TextView(this).apply {
                text = d
                textSize = 12.2f
                setTextColor(getColor(R.color.text_secondary))
                setLineSpacing(dp(4).toFloat(), 1f)
                setPadding(0, dp(4), 0, 0)
            })
        }
        card.addView(inner)
        b.llFlavorBody.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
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
            from.startActivity(Intent(from, FlavorActivity::class.java))
        }
    }
}
