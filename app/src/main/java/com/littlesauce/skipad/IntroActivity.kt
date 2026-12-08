package com.littlesauce.skipad

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.littlesauce.skipad.databinding.ActivityIntroBinding
import com.littlesauce.skipad.databinding.ItemIntroBinding
import com.littlesauce.skipad.rule.AppTraits
import com.littlesauce.skipad.rule.RuleTables

/**
 * 首次启动的介绍页（v1.22.0）。
 *
 * 用户的要求是「可左右滑动，滑到最后就结束」。所以：
 *   - 一页只说一件事，配一张矢量插画（都用 VectorDrawable 手写，跟着主题走，不占体积）；
 *   - 左右滑是 RecyclerView + PagerSnapHelper 做的（不引入 ViewPager2 依赖）；
 *   - 底部指示点跟着滑；最后一页按钮从「下一步」变成「开始使用」，点了才结束；
 *   - 任何一页都能「跳过介绍」，直接去权限引导。
 *
 * 介绍页只说产品是什么、边界在哪，不放营销话术 —— 后面那句「四道闸门，宁可不点也不点错」
 * 才是它真正的卖点。
 */
class IntroActivity : AppCompatActivity() {

    private lateinit var b: ActivityIntroBinding
    private val pages = ArrayList<Page>()
    private var index = 0

    private data class Page(val icon: Int, val title: String, val body: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        b = ActivityIntroBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.rootIntro) { v, bars ->
            val top = bars.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottom = bars.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(0, top, 0, bottom)
            bars
        }

        pages.clear()
        pages.add(
            Page(
                R.drawable.ic_intro_skip,
                getString(R.string.intro_1_title),
                getString(R.string.intro_1_body)
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_lib,
                // 数字全部从编译产物里读，不要写死在字符串里：
                // 词表一改（这次从 402 条变 410 条）写死的数字就成了错的。
                getString(
                    R.string.intro_2_title,
                    RuleTables.STAT_WORDS,
                    AppTraits.APPS.size
                ),
                getString(
                    R.string.intro_2_body,
                    RuleTables.STAT_APPS,
                    RuleTables.STAT_STRONG,
                    RuleTables.STAT_SOFT,
                    RuleTables.STAT_ACTION,
                    RuleTables.STAT_GENERIC,
                    RuleTables.STAT_TOKENS,
                    RuleTables.STAT_CLOSE,
                    AppTraits.APPS.size
                )
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_custom,
                getString(R.string.intro_7_title),
                getString(R.string.intro_7_body)
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_shield,
                getString(R.string.intro_3_title),
                getString(R.string.intro_3_body)
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_dual,
                getString(R.string.intro_4_title),
                getString(R.string.intro_4_body)
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_stress,
                getString(R.string.intro_5_title),
                getString(R.string.intro_5_body)
            )
        )
        pages.add(
            Page(
                R.drawable.ic_intro_check,
                getString(R.string.intro_6_title),
                getString(R.string.intro_6_body)
            )
        )

        b.rvIntro.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        b.rvIntro.adapter = PagerAdapter()
        PagerSnapHelper().attachToRecyclerView(b.rvIntro)
        b.rvIntro.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as LinearLayoutManager
                val pos = lm.findFirstCompletelyVisibleItemPosition()
                if (pos >= 0 && pos != index) {
                    index = pos
                    render()
                }
            }
        })

        buildDots()
        render()

        b.btnIntroNext.setOnClickListener {
            if (index >= pages.size - 1) {
                finishIntro()
            } else {
                b.rvIntro.smoothScrollToPosition(index + 1)
            }
        }
        b.btnIntroSkip.setOnClickListener { finishIntro() }
    }

    private fun finishIntro() {
        Prefs.setFirstRunDone(this)
        startActivity(Intent(this, OnboardingActivity::class.java))
        finish()
    }

    private fun buildDots() {
        b.llDots.removeAllViews()
        pages.indices.forEach { _ ->
            val dot = View(this)
            val lp = LinearLayout.LayoutParams(dp(6), dp(6))
            lp.marginStart = dp(4)
            lp.marginEnd = dp(4)
            b.llDots.addView(dot, lp)
        }
    }

    private fun render() {
        for (i in 0 until b.llDots.childCount) {
            val dot = b.llDots.getChildAt(i)
            val on = i == index
            val lp = dot.layoutParams as LinearLayout.LayoutParams
            lp.width = dp(if (on) 18 else 6)
            lp.height = dp(6)
            dot.layoutParams = lp
            dot.setBackgroundColor(getColor(if (on) R.color.brand else R.color.segment_track))
        }
        val last = index >= pages.size - 1
        b.btnIntroNext.setText(if (last) R.string.intro_start else R.string.intro_next)
        b.btnIntroSkip.visibility = if (last) View.INVISIBLE else View.VISIBLE
    }

    private inner class PagerAdapter : RecyclerView.Adapter<PagerAdapter.H>() {

        inner class H(val v: ItemIntroBinding) : RecyclerView.ViewHolder(v.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): H =
            H(ItemIntroBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = pages.size

        override fun onBindViewHolder(holder: H, position: Int) {
            val p = pages[position]
            holder.v.ivIntro.setImageResource(p.icon)
            holder.v.tvIntroTitle.text = p.title
            holder.v.tvIntroBody.text = p.body
        }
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
}
