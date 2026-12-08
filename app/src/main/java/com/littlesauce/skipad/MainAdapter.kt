package com.littlesauce.skipad

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.littlesauce.skipad.databinding.ItemAppBinding
import com.littlesauce.skipad.databinding.ItemHeaderBinding
import com.littlesauce.skipad.rule.AppTraits
import com.littlesauce.skipad.rule.RuleTables

data class AppEntry(
    val pkg: String,
    val label: String,
    val icon: Drawable?,
    val protected: Boolean
)

class MainAdapter(
    private val callbacks: Callbacks
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Callbacks {
        fun onOpenA11y()
        fun onCloseA11y()
        fun onMasterChanged(enabled: Boolean)
        fun onGestureChanged(enabled: Boolean)
        fun onToastChanged(enabled: Boolean)
        fun onLooseChanged(enabled: Boolean)
        fun onAggressiveChanged(enabled: Boolean)
        fun onSmartBlindChanged(enabled: Boolean)
        fun onCaptureChanged(enabled: Boolean)
        fun onCaptureInfo()
        fun onShowChangelog()
        fun onShowOfficial()
        fun onFeedback()
        fun onLearnChanged(enabled: Boolean)
        fun onDiagChanged(enabled: Boolean)
        fun onThemeChanged(mode: Int)
        fun onScanNow()
        fun onShowLogs()
        fun onShowFails()
        fun onShowLearned()
        fun onShowRuleLib()

        /** v1.22.1：重画首页（清掉安全巡检提示后用来刷新）。 */
        fun onRefresh()

        /** v1.22.2：安全自检报告（反注入 / Hook / root / SELinux / 无障碍劫持等 12 项）。 */
        fun onShowSafetyReport()

        /** v1.23.0：授权与卡密（只有售卖版会给入口）。 */
        fun onShowLicense()

        /** v1.21.18：自定义规则页（用户自己补的匹配规则）。 */
        fun onShowCustomRules()

        /** v1.24.3：失败冷静（防失控踩的刹车）—— 查看并解除。 */
        fun onShowCalm()

        /** v1.21.18：版本说明（离线 / 联网两个版本的优缺点）。 */
        fun onShowFlavor()

        /** v1.21.18：在线规则库（只有 online 版会给入口）。 */
        fun onShowOnlineRules()

        /** v1.24.14：检查更新（只有 HAS_UPDATE 的联网变体会给入口）。 */
        fun onCheckUpdate()
        fun onSelfTest()
        fun onDeviceCheck()
        fun onOnboarding()
        fun onGestureTest()
        fun onAppToggled(pkg: String, enabled: Boolean)
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_APP = 1
    }

    private val apps = ArrayList<AppEntry>()
    private var headerBinding: ItemHeaderBinding? = null
    private var serviceState = SkipAdService.State.OFF

    // ------------------------------------------------------------------ 对外 API

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<AppEntry>) {
        apps.clear()
        apps.addAll(list)
        notifyDataSetChanged()
    }

    fun setServiceState(state: SkipAdService.State) {
        serviceState = state
        headerBinding?.let { bindStatus(it) }
    }

    fun setLastLog(text: String) {
        headerBinding?.tvLastLog?.text = text
    }

    /**
     * 更新入口的副标题与版本徽标（v1.24.14）。
     *
     * badge 传 null 表示「没有新版」，徽标隐藏；传版本号则显示成小胶囊。
     * 只在 HAS_UPDATE 变体里会被调用，其余变体这里永远不执行。
     */
    fun setUpdateHint(sub: String?, badge: String?) {
        val b = headerBinding ?: return
        if (!BuildConfig.HAS_UPDATE) return
        sub?.let { b.tvUpdateSub.text = it }
        if (badge.isNullOrBlank()) {
            b.tvUpdateBadge.visibility = android.view.View.GONE
        } else {
            b.tvUpdateBadge.text = badge
            b.tvUpdateBadge.visibility = android.view.View.VISIBLE
        }
    }

    // ------------------------------------------------------------------ Adapter

    override fun getItemCount(): Int = apps.size + 1

    override fun getItemViewType(position: Int): Int =
        if (position == 0) TYPE_HEADER else TYPE_APP

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            val b = ItemHeaderBinding.inflate(inflater, parent, false)
            headerBinding = b
            HeaderHolder(b)
        } else {
            val b = ItemAppBinding.inflate(inflater, parent, false)
            AppHolder(b)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is HeaderHolder) {
            bindStatus(holder.b)
            val b = holder.b
            b.btnOpenA11y.setOnClickListener { callbacks.onOpenA11y() }
            b.btnCloseA11y.setOnClickListener { callbacks.onCloseA11y() }
            b.btnScanNow.setOnClickListener { callbacks.onScanNow() }
            b.btnShowLogs.setOnClickListener { callbacks.onShowLogs() }
            b.btnSelfTest.setOnClickListener { callbacks.onSelfTest() }
            b.btnDeviceCheck.setOnClickListener { callbacks.onDeviceCheck() }
            b.btnOnboarding.setOnClickListener { callbacks.onOnboarding() }
            b.btnLearned.setOnClickListener { callbacks.onShowLearned() }
            b.btnRuleLib.setOnClickListener { callbacks.onShowRuleLib() }
            b.btnCustomRule.setOnClickListener { callbacks.onShowCustomRules() }
            b.btnCalm.setOnClickListener { callbacks.onShowCalm() }
            b.btnFlavor.setOnClickListener { callbacks.onShowFlavor() }
            b.btnSafetyReport.setOnClickListener { callbacks.onShowSafetyReport() }
            // v1.23.1：授权入口挪到首屏的授权卡，设置区这一行不再重复出现。
            b.btnLicense.visibility = android.view.View.GONE
            // 在线规则库只有 online 版有：离线版连入口都不显示
            if (BuildConfig.ONLINE) {
                b.btnOnline.visibility = android.view.View.VISIBLE
                b.btnOnline.setOnClickListener { callbacks.onShowOnlineRules() }
            } else {
                b.btnOnline.visibility = android.view.View.GONE
            }

            // 自更新同理：HAS_UPDATE 为 false 的变体（全部离线包 + 售卖联网包）
            // 连按钮都不摆出来 —— 它们要么没有 INTERNET 权限，要么产品上不提供更新入口。
            if (BuildConfig.HAS_UPDATE) {
                b.btnUpdate.visibility = android.view.View.VISIBLE
                b.btnUpdate.setOnClickListener { callbacks.onCheckUpdate() }
            } else {
                b.btnUpdate.visibility = android.view.View.GONE
            }
            // 记忆规则的标题/条数/徽标统一在 bindSettingRows() 里更新，
            // 这里不要再往「标题」上拼数字——那是以前纯文字按钮时代的写法。

            // 排查工具组（v1.21.15）：两个版本都露出来，但默认都是关的。
            // 以前纯净版直接把整组藏掉，结果用户遇到跳不过时连个能开的开关都没有；
            // 现在按需求改成「可以开，但先摆一条红色警示」——
            // 它们会往本机写日志、会打开模拟页，日常不该碰。
            b.rowDiag.visibility = android.view.View.VISIBLE
            b.btnGestureTest.visibility = android.view.View.VISIBLE
            b.btnGestureTest.setOnClickListener { callbacks.onGestureTest() }
            bindSwitch(b.swDiag, Prefs.diag(b.root.context)) { callbacks.onDiagChanged(it) }
            b.tvLastLog.text = DebugLog.latest()

            // 外观三段：自己挂点击，选中态由 syncThemeSegments 统一画（不再依赖
            // MaterialButtonToggleGroup 的 checked 状态，那个会给首末段切角）
            b.btnThemeFollow.setOnClickListener { callbacks.onThemeChanged(Prefs.THEME_FOLLOW) }
            b.btnThemeLight.setOnClickListener { callbacks.onThemeChanged(Prefs.THEME_LIGHT) }
            b.btnThemeDark.setOnClickListener { callbacks.onThemeChanged(Prefs.THEME_DARK) }
        } else if (holder is AppHolder) {
            val ctx = holder.itemView.context
            val entry = apps[position - 1]
            holder.b.tvName.text = entry.label
            holder.b.tvPkg.text =
                if (entry.protected) "${entry.pkg} · ${ctx.getString(R.string.protected_tag)}"
                else entry.pkg
            holder.b.tvPkg.setTextColor(
                ctx.getColor(if (entry.protected) R.color.warn else R.color.text_tertiary)
            )
            holder.b.ivIcon.setImageDrawable(entry.icon)

            holder.b.swItem.setOnCheckedChangeListener(null)
            holder.b.swItem.isChecked = Prefs.isPkgEnabled(ctx, entry.pkg)
            holder.b.swItem.setOnCheckedChangeListener { _, checked ->
                callbacks.onAppToggled(entry.pkg, checked)
            }
        }
    }

    // ------------------------------------------------------------------ 绑定

    /**
     * 官方版本校验 + 更新方式的界面绑定。
     *
     * 这里只做「展示」和「引导」，真正的拦截在 SkipAdService：
     * 非官方签名的包连一次点击都不会执行。界面必须把这件事说清楚，
     * 因为用户看到「不工作了」时第一反应会以为是应用坏了。
     */
    /**
     * 顶部「官方原版 · 指纹」胶囊（v1.23.1）。
     *
     * 底部那张「官方原版」卡片已经删掉 —— 和顶部这颗胶囊说的是同一件事，
     * 一页里出现两次只会让人以为哪里不一致。点胶囊仍可核对完整指纹。
     */
    private fun bindOfficial(b: ItemHeaderBinding) {
        val ctx = b.root.context
        val verdict = Integrity.check(ctx)

        if (verdict.trusted) {
            b.tvHeroOfficial.text = ctx.getString(
                R.string.official_hero_ok, Integrity.OFFICIAL_FINGERPRINT_DISPLAY
            ) + " ›"
            b.tvHeroOfficial.setTextColor(ctx.getColor(R.color.on_hero_soft))
            b.tvHeroOfficial.setTypeface(null, android.graphics.Typeface.NORMAL)
        } else {
            // 徽标：蓝底上红字不好读，用白色粗体 + ⚠ 抢注意力
            b.tvHeroOfficial.setText(R.string.official_hero_bad)
            b.tvHeroOfficial.setTextColor(ctx.getColor(R.color.on_hero))
            b.tvHeroOfficial.setTypeface(null, android.graphics.Typeface.BOLD)
        }

        // 顶部胶囊：和版本号一样是可点入口
        b.tvHeroOfficial.setOnClickListener { callbacks.onShowOfficial() }

        // 更新链接：没有网络权限，所以只提供「复制」和「交给别的应用打开」
        //
        // v1.23.0：售卖版整块隐掉 —— 不是把文案改成空的，是连控件都不显示。
        // 售卖版如果还挂一条公测版的网盘地址，用户会顺手去下那个包，
        // 然后拿正式版卡密去激活公测包，失败之后来找你报 bug。
        if (BuildConfig.SELL) {
            b.tvUpdateLink.visibility = android.view.View.GONE
            b.btnCopyLink.visibility = android.view.View.GONE
            b.btnOpenLink.visibility = android.view.View.GONE
        } else {
            b.tvUpdateLink.text = Integrity.OFFICIAL_LINK.removePrefix("https://")
            b.btnCopyLink.setOnClickListener {
                runCatching {
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("跳跳更新地址", Integrity.OFFICIAL_LINK)
                    )
                }
                android.widget.Toast.makeText(ctx, R.string.update_copied, android.widget.Toast.LENGTH_SHORT).show()
            }
            b.btnOpenLink.setOnClickListener {
                val ok = runCatching {
                    ctx.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(Integrity.OFFICIAL_LINK)
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    true
                }.getOrDefault(false)
                if (!ok) {
                    android.widget.Toast.makeText(ctx, R.string.update_open_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * 四个设置行（v1.21.5）。
     *
     * 以前是四颗一模一样的纯文字按钮，用户看不出「哪条有内容、哪条是空的」。
     * 现在：左侧色条按用途区分颜色，右侧副标题显示真实状态，
     * 记忆规则有内容时还会多一个徽标——「我学到了东西」这件事必须能被看见。
     */
    /** 设置行左侧色条：统一宽度与透明度，只让色相表达语义。 */
    private fun accent(v: android.view.View, colorRes: Int) {
        val ctx = v.context
        v.backgroundTintList = ColorStateList.valueOf(
            androidx.core.graphics.ColorUtils.setAlphaComponent(ctx.getColor(colorRes), 0xD8)
        )
    }

    private fun bindSettingRows(b: ItemHeaderBinding) {
        val ctx = b.root.context

        // 色条配色：向导=品牌蓝，记忆=绿（有内容时）/灰（空），日志=橙。
        // 统一走 accent() 上淡一档的透明度，三种颜色并排时才不会互相打架。
        accent(b.accentOnboarding, R.color.brand)
        accent(b.accentCapture, R.color.warn)

        // 记忆规则：条数 + 徽标 + 色条
        val rules = Learned.all(ctx)
        val pkgs = rules.map { it.pkg }.distinct()
        if (pkgs.isEmpty()) {
            b.tvLearnedSub.setText(R.string.row_learned_empty)
            b.tvLearnedSub.setTextColor(ctx.getColor(R.color.text_tertiary))
            b.tvLearnedBadge.visibility = android.view.View.GONE
            accent(b.accentLearned, R.color.text_tertiary)
        } else {
            b.tvLearnedSub.text = ctx.getString(R.string.row_learned_count, pkgs.size)
            b.tvLearnedSub.setTextColor(ctx.getColor(R.color.text_secondary))
            b.tvLearnedBadge.text = ctx.getString(R.string.row_learned_badge, rules.size)
            b.tvLearnedBadge.visibility = android.view.View.VISIBLE
            accent(b.accentLearned, R.color.ok)
        }

        // 识别库：词条总量 + 专属特征应用数，是「这个版本到底认多少字」的一眼交代
        b.tvRuleLibBadge.text = ctx.getString(R.string.row_learned_badge, RuleTables.STAT_WORDS)
        b.tvRuleLibSub.text =
            ctx.getString(R.string.rule_lib_sub, AppTraits.APP_COUNT, RuleTables.STAT_WORDS)
        b.tvRuleLibSub.setTextColor(ctx.getColor(R.color.text_secondary))
        accent(b.accentRuleLib, R.color.brand)

        // 自定义规则（v1.21.18）：0 条时说清楚它是干什么的，有规则时给条数
        val customN = CustomRules.count(ctx)
        b.tvCustomBadge.text = ctx.getString(R.string.row_learned_badge, customN)
        b.tvCustomSub.text = if (customN == 0) {
            ctx.getString(R.string.custom_sub_short_empty)
        } else {
            ctx.getString(R.string.custom_sub_short, customN)
        }
        b.tvCustomSub.setTextColor(ctx.getColor(R.color.text_secondary))
        accent(b.accentCustomRule, if (customN == 0) R.color.text_tertiary else R.color.ok)

        // 失败冷静（v1.24.3）：常驻一行，0 个在冷静时也要出现 —— 用户要能一眼看到
        // 「有这个机制」以及「现在有没有被它拦着」。
        val calmRows = RunawayGuard.blocked(ctx, android.os.SystemClock.uptimeMillis())
        if (calmRows.isEmpty()) {
            b.tvCalmSub.setText(R.string.calm_sub_none)
            b.tvCalmSub.setTextColor(ctx.getColor(R.color.text_tertiary))
            b.tvCalmBadge.visibility = android.view.View.GONE
            accent(b.accentCalm, R.color.text_tertiary)
        } else {
            b.tvCalmSub.text = ctx.getString(R.string.calm_sub_active, calmRows.size)
            b.tvCalmSub.setTextColor(ctx.getColor(R.color.text_secondary))
            b.tvCalmBadge.text = ctx.getString(R.string.calm_badge, calmRows.size)
            b.tvCalmBadge.visibility = android.view.View.VISIBLE
            accent(b.accentCalm, R.color.warn)
        }

        // 安全检查报告（v1.22.2）
        // 副标题刻意用静态文案：fullCheck 里有「连本地端口」这类会阻塞的检查（最坏 0.5 秒），
        // 放在 bindSettingRows（主线程）里跑会让首页卡一下。真正的检查放到点开后的后台线程。
        b.tvSafetySub.text = ctx.getString(R.string.safety_sub_idle)
        b.tvSafetySub.setTextColor(ctx.getColor(R.color.text_secondary))
        accent(b.accentSafety, R.color.brand)

        // 授权与卡密（v1.23.0）：只有售卖版有这一行
        if (BuildConfig.SELL) {
            val lic = License.info(ctx)
            b.tvLicenseSub.text = when (lic.state) {
                License.State.ACTIVE -> ctx.getString(R.string.lic_row_sub_active)
                License.State.TRIAL -> ctx.getString(R.string.lic_row_sub_trial, lic.daysLeft)
                License.State.EXPIRED -> ctx.getString(R.string.lic_row_sub_expired)
            }
            b.tvLicenseSub.setTextColor(
                ctx.getColor(
                    when (lic.state) {
                        License.State.ACTIVE -> R.color.text_secondary
                        License.State.TRIAL -> R.color.text_secondary
                        License.State.EXPIRED -> R.color.danger
                    }
                )
            )
            accent(
                b.accentLicense,
                when (lic.state) {
                    License.State.ACTIVE -> R.color.ok
                    License.State.TRIAL -> R.color.brand
                    License.State.EXPIRED -> R.color.danger
                }
            )
        }

        // 版本说明行：两个版本都显示，副标题按当前构建的版本变
        b.tvFlavorSub.text = ctx.getString(
            if (BuildConfig.ONLINE) R.string.flavor_entry_sub_online else R.string.flavor_entry_sub_offline
        )
        accent(b.accentFlavor, if (BuildConfig.ONLINE) R.color.warn else R.color.ok)

        // 在线规则库行：只有 online 版有意义
        if (BuildConfig.ONLINE) {            val t = OnlineRules.textCount
            val d = OnlineRules.idCount
            b.tvOnlineBadge.text = ctx.getString(R.string.row_learned_badge, t + d)
            b.tvOnlineSub.text = if (t + d == 0) {
                ctx.getString(R.string.online_entry_sub)
            } else {
                ctx.getString(R.string.online_state_short, t, d)
            }
            b.tvOnlineSub.setTextColor(ctx.getColor(R.color.text_secondary))
            accent(b.accentOnline, if (t + d == 0) R.color.text_tertiary else R.color.ok)
        }

        // 日志占用：只有开着持续记录、真的有文件时才显示大小
        val dir = Capture.dir(ctx)
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        if (files.isEmpty()) {
            b.tvCaptureSub.setText(R.string.row_capture_sub)
            b.tvCaptureSub.setTextColor(ctx.getColor(R.color.text_tertiary))
        } else {
            val kb = files.sumOf { it.length() } / 1024
            val text = if (kb >= 1024) {
                String.format(java.util.Locale.US, "占用 %.1f MB · %d 个文件 · 点开可清理", kb / 1024f, files.size)
            } else {
                "占用 $kb KB · ${files.size} 个文件 · 点开可清理"
            }
            b.tvCaptureSub.text = text
            b.tvCaptureSub.setTextColor(ctx.getColor(R.color.text_secondary))
        }
    }

    /**
     * 首屏授权卡（v1.23.1）。只有售卖版显示；公测版整张卡隐藏。
     *
     * 三种状态：体验中（还剩 N 天）、已激活（永久）、已过期（红字催一下）。
     * 点卡片或「输入卡密」都进授权页；旁边一个按钮直接把作者 QQ 复制走。
     */
    private fun bindLicense(b: ItemHeaderBinding) {
        if (!BuildConfig.SELL) {
            b.cardLicense.visibility = android.view.View.GONE
            return
        }
        val ctx = b.root.context
        val info = License.info(ctx)
        b.cardLicense.visibility = android.view.View.VISIBLE

        when (info.state) {
            License.State.ACTIVE -> {
                b.tvLicState.text = "已激活 · 永久使用"
                b.tvLicState.setTextColor(ctx.getColor(R.color.ok))
                b.tvLicSub.text = "换手机或重装，输入同一张卡密即可恢复；卡密丢了可在授权页联系作者。"
                b.btnLicEnter.text = "查看授权"
            }

            License.State.EXPIRED -> {
                b.tvLicState.text = "体验已结束"
                b.tvLicState.setTextColor(ctx.getColor(R.color.danger))
                b.tvLicSub.text = "输入卡密即可永久使用；没有卡密可在授权页联系作者。"
                b.btnLicEnter.text = "输入卡密"
            }

            else -> {
                b.tvLicState.text = "体验中 · 还剩 ${info.daysLeft} 天"
                b.tvLicState.setTextColor(ctx.getColor(R.color.brand))
                b.tvLicSub.text = "体验期功能不删减；输入卡密后永久使用，联系方式见授权页。"
                b.btnLicEnter.text = "输入卡密"
            }
        }

        // 整张卡不可点：入口只有下面那颗按钮，和其他卡片行为一致
        b.btnLicEnter.setOnClickListener { callbacks.onShowLicense() }
    }

    private fun bindStatus(b: ItemHeaderBinding) {
        val ctx = b.root.context
        bindOfficial(b)
        bindLicense(b)
        val color: Int
        val textId: Int
        val hintId: Int

        when (serviceState) {
            SkipAdService.State.RUNNING -> {
                color = ctx.getColor(R.color.ok)
                textId = R.string.status_running
                hintId = R.string.open_settings_hint
            }

            SkipAdService.State.ENABLED_NOT_RUNNING -> {
                color = ctx.getColor(R.color.warn)
                textId = R.string.status_stale
                hintId = R.string.status_stale_hint
            }

            else -> {
                color = ctx.getColor(R.color.danger)
                // 「从没开过」和「开过但被系统解绑了」要分开说。
                // 覆盖安装新版本时系统会把本包从 enabled_accessibility_services 里删掉，
                // 界面原来显示「未开启」，用户会以为自己明明开过、是应用坏了。
                if (Prefs.everBound(ctx)) {
                    textId = R.string.status_revoked
                    hintId = R.string.status_revoked_hint
                } else {
                    textId = R.string.status_off
                    hintId = R.string.open_settings_hint
                }
            }
        }

        b.tvStatus.setText(textId)
        b.tvStatus.setTextColor(color)
        b.vDot.backgroundTintList = ColorStateList.valueOf(color)
        b.tvHint.setText(hintId)
        b.tvHint.setTextColor(
            if (serviceState == SkipAdService.State.ENABLED_NOT_RUNNING ||
                (serviceState == SkipAdService.State.OFF && Prefs.everBound(ctx))
            ) color
            else ctx.getColor(R.color.text_secondary)
        )

        // 非运行态的长篇说明交给顶部警示区，状态卡只留一句结论 + 两个按钮。
        // 同一件事在屏幕上说两遍，用户反而不知道该看哪一条。
        b.tvHint.visibility =
            if (serviceState == SkipAdService.State.RUNNING && hintId != 0)
                android.view.View.VISIBLE
            else android.view.View.GONE

        // 失败横幅已统一收进顶部警示区（bindWarnings），这里保持隐藏，
        // 不走两处重复提示的老路。
        b.tvFailBanner.visibility = android.view.View.GONE

        // 看门狗横幅（v1.23.3）
        //
        // 状态卡只写「未运行 / 未开启」，问题是用户分不清是自己关的、还是系统偷偷关的，
        // 也不知道该干嘛。这里在状态卡下面补一条**可点**的红字，直接说明原因和动作。
        val health = SkipAdService.health(ctx)
        when (health) {
            SkipAdService.Health.DEAD -> {
                b.tvHealthBanner.visibility = android.view.View.VISIBLE
                b.tvHealthBanner.text = ctx.getString(R.string.health_dead)
                b.tvHealthBanner.setOnClickListener {
                    SkipAdService.openAccessibilitySettings(it.context)
                }
            }

            SkipAdService.Health.STALE -> {
                b.tvHealthBanner.visibility = android.view.View.VISIBLE
                b.tvHealthBanner.text = ctx.getString(R.string.health_stale)
                b.tvHealthBanner.setOnClickListener {
                    SkipAdService.openAccessibilitySettings(it.context)
                }
            }

            // 设置里已经被删掉了，但用户以前开过 —— 这就是「装完新包/清完后台上哪去了」，
            // 也是绝大多数「突然不跳了」的真实原因，必须给一句能照做的话。
            SkipAdService.Health.OFF -> {
                if (Prefs.everBound(ctx)) {
                    b.tvHealthBanner.visibility = android.view.View.VISIBLE
                    b.tvHealthBanner.text = ctx.getString(R.string.health_revoked)
                    b.tvHealthBanner.setOnClickListener {
                        SkipAdService.openAccessibilitySettings(it.context)
                    }
                } else {
                    b.tvHealthBanner.visibility = android.view.View.GONE
                    b.tvHealthBanner.setOnClickListener(null)
                }
            }

            else -> {
                b.tvHealthBanner.visibility = android.view.View.GONE
                b.tvHealthBanner.setOnClickListener(null)
            }
        }

        b.btnOpenA11y.isEnabled = serviceState != SkipAdService.State.RUNNING
        b.btnCloseA11y.isEnabled = serviceState != SkipAdService.State.OFF

        bindSettingRows(b)

        // 开关
        bindSwitch(b.swEnable, Prefs.enabled(ctx)) { callbacks.onMasterChanged(it) }
        bindSwitch(b.swToast, Prefs.toast(ctx)) { callbacks.onToastChanged(it) }
        bindSwitch(b.swGesture, Prefs.gesture(ctx)) { callbacks.onGestureChanged(it) }
        bindSwitch(b.swLoose, Prefs.loose(ctx)) { callbacks.onLooseChanged(it) }
        bindSwitch(b.swAggressive, Prefs.aggressive(ctx)) { callbacks.onAggressiveChanged(it) }
        bindSwitch(b.swSmartBlind, Prefs.smartBlind(ctx)) { callbacks.onSmartBlindChanged(it) }
        bindSwitch(b.swCapture, Prefs.capture(ctx)) { callbacks.onCaptureChanged(it) }
        b.btnCaptureInfo.setOnClickListener { callbacks.onCaptureInfo() }
        b.btnFeedback.setOnClickListener { callbacks.onFeedback() }

        // 版本号：点一下看更新记录
        b.btnVersion.text = "v${Changelog.currentVersion(ctx)} ›"
        b.btnVersion.setOnClickListener { callbacks.onShowChangelog() }
        bindSwitch(b.swLearn, Prefs.learn(ctx)) { callbacks.onLearnChanged(it) }

        // 主题选中态：三段各自独立圆角，选中那块是主色淡底 + 主色字
        syncThemeSegments(b, ctx)

        // 所有「需要你处理」的条目最后统一排一遍优先级
        bindWarnings(b, ctx, serviceState)
    }

    /**
     * 外观三段控件的选中态。
     *
     * 选中：主色淡底（segment_thumb）+ 主色文字，视觉上「浮」在轨道里；
     * 未选：全透明 + 次级文字，退到背景里去。
     * 三段等宽 40dp 高，圆角 13dp，轨道 4dp 内边距 —— 这是现在 Material 3
     * 分段控件的标准比例，块与轨道之间留一点缝才看得出层次。
     */
    private fun syncThemeSegments(b: ItemHeaderBinding, ctx: android.content.Context) {
        val mode = Prefs.theme(ctx)
        val brand = ctx.getColor(R.color.brand)
        val dim = ctx.getColor(R.color.text_secondary)
        val thumb = ctx.getColor(R.color.segment_thumb)
        arrayOf(
            b.btnThemeFollow to Prefs.THEME_FOLLOW,
            b.btnThemeLight to Prefs.THEME_LIGHT,
            b.btnThemeDark to Prefs.THEME_DARK
        ).forEach { (btn, m) ->
            val on = m == mode
            btn.backgroundTintList = ColorStateList.valueOf(
                if (on) thumb else android.graphics.Color.TRANSPARENT
            )
            btn.setTextColor(if (on) brand else dim)
        }
    }

    // ------------------------------------------------------------- 警示区

    /**
     * 警示区：全页唯一一处「哪里不对」的汇总，按优先级从上到下排。
     *
     * P0 阻断：不修就完全不工作（服务没跑、总开关关）。
     * P1 风险：能用，但可能出错或者已经被拦（被改包、宽松、激进）。
     * P2 提醒：有副作用（诊断日志、行为采样、跳不过的应用）。
     * P3 提示：中性信息（学到的规则条数）。
     *
     * 以前这些字散在状态卡、诊断组、官方卡、更新卡四处，用户得滑完整个页面
     * 才知道到底哪里不对，也看不出轻重。集中之后，第一条永远是最该处理的那条。
     */
    private fun bindWarnings(
        b: ItemHeaderBinding,
        ctx: android.content.Context,
        state: SkipAdService.State
    ) {
        // 三级：优先级、圆点/文字颜色、文案、是否可点
        class Warn(val level: Int, val colorRes: Int, val text: String, val action: (() -> Unit)? = null)
        val rows = ArrayList<Warn>()

        // v1.23.0：售卖版试用到期 —— 这条比「服务没开」还靠前，因为它是
        // 「开关全对也不会动」的唯一原因，不说清楚用户会以为是 bug。
        if (BuildConfig.SELL && License.info(ctx).state == License.State.EXPIRED) {
            rows.add(
                Warn(0, R.color.danger, ctx.getString(R.string.warn_p0_license)) {
                    LicenseActivity.open(ctx)
                }
            )
        }
        // ---- P0：不修就完全不工作
        if (state != SkipAdService.State.RUNNING) {
            rows.add(Warn(0, R.color.danger, ctx.getString(R.string.warn_p0_a11y)))
        }
        if (!Prefs.enabled(ctx)) {
            rows.add(Warn(0, R.color.danger, ctx.getString(R.string.warn_p0_master)))
        }
        // v1.22.1：运行期随机巡检发现的环境异常（调试器 / ptrace / hook / 签名变了）。
        // 只在 30 分钟内有效，点一下可以清掉 —— 它不是「你必须修」，是「你该知道」。
        Guard.lastIssue(ctx)?.let { issue ->
            rows.add(
                Warn(0, R.color.danger, ctx.getString(R.string.warn_p0_guard, issue)) {
                    Guard.clearIssue(ctx)
                    callbacks.onRefresh()
                }
            )
        }

        // ---- P1：能用，但会出事 / 已经被拦
        // 机型兼容性（v1.21.18）：BLOCK 提到 P0 一起标红，RISK 归 P1 标橙。
        // 放在这里而不是新开一段，是为了让「最高优先级决定卡片颜色」这条规则继续成立。
        Compat.check(ctx).forEach { f ->
            if (f.level == Compat.BLOCK) {
                rows.add(Warn(0, R.color.danger, f.text))
            } else {
                rows.add(Warn(1, R.color.warn, f.text))
            }
        }
        if (!Integrity.check(ctx).trusted) {
            rows.add(Warn(1, R.color.danger, ctx.getString(R.string.warn_p1_tamper)))
        }
        if (Prefs.loose(ctx)) {
            rows.add(Warn(1, R.color.warn, ctx.getString(R.string.warn_p1_loose)))
        }
        if (Prefs.aggressive(ctx)) {
            rows.add(Warn(1, R.color.warn, ctx.getString(R.string.warn_p1_aggressive)))
        }

        // ---- P2：有副作用
        if (Prefs.diag(ctx)) {
            rows.add(Warn(2, R.color.brand, ctx.getString(R.string.warn_p2_diag)))
        }
        if (Prefs.capture(ctx)) {
            rows.add(Warn(2, R.color.brand, ctx.getString(R.string.warn_p2_capture)))
        }
        val fails = FailLog.recent(ctx)
        if (fails.isNotEmpty()) {
            rows.add(
                Warn(
                    2, R.color.brand,
                    ctx.getString(R.string.warn_p2_fails, fails.size)
                ) { callbacks.onShowFails() }
            )
        }

        b.cardWarn.visibility =
            if (rows.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        b.llWarn.removeAllViews()
        if (rows.isEmpty()) return

        // 卡片底色跟着最高优先级那条走：红 → 橙 → 蓝。
        // 用户扫一眼颜色就知道「是出事了」还是「只是提醒」。
        val night = (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val topColor = ctx.getColor(rows.first().colorRes)
        b.cardWarn.setCardBackgroundColor(
            androidx.core.graphics.ColorUtils.setAlphaComponent(topColor, if (night) 0x24 else 0x12)
        )
        // 标题跟着级别走颜色，不然灰标题压在彩色底上，一眼看着像没做完
        b.tvWarnTitle.setTextColor(
            androidx.core.graphics.ColorUtils.setAlphaComponent(topColor, if (night) 0xD0 else 0xC0)
        )

        val color = ctx.getColor(rows.first().colorRes)
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        b.llWarn.addView(
            buildWarnRow(ctx, color, rows.first().text, 0, rows.first().action), lp
        )
        rows.drop(1).forEach { w ->
            b.llWarn.addView(
                buildWarnRow(ctx, ctx.getColor(w.colorRes), w.text, 9, w.action)
            )
        }
    }

    /** 一行警示：左侧 5dp 圆点定级别，右侧一行正文；有动作的整行可点。 */
    private fun buildWarnRow(
        ctx: android.content.Context,
        color: Int,
        text: String,
        topDp: Int,
        action: (() -> Unit)?
    ): android.widget.LinearLayout {
        val row = android.widget.LinearLayout(ctx)
        row.orientation = android.widget.LinearLayout.HORIZONTAL
        row.setPadding(0, dp(ctx, topDp), 0, 0)
        if (action != null) {
            row.isClickable = true
            row.setOnClickListener { action() }
        }

        val dot = android.view.View(ctx)
        val size = dp(ctx, 5)
        val dotLp = android.widget.LinearLayout.LayoutParams(size, size)
        dotLp.topMargin = dp(ctx, 6)
        dotLp.marginEnd = dp(ctx, 8)
        dot.layoutParams = dotLp
        dot.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(color)
        }
        row.addView(dot)

        val tv = android.widget.TextView(ctx)
        val tvLp = android.widget.LinearLayout.LayoutParams(
            0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        )
        tv.layoutParams = tvLp
        tv.text = text
        tv.setTextColor(color)
        tv.textSize = 12.5f
        tv.setLineSpacing(dp(ctx, 2).toFloat(), 1f)
        row.addView(tv)
        return row
    }

    private fun dp(ctx: android.content.Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    private inline fun bindSwitch(
        sw: androidx.appcompat.widget.SwitchCompat,
        checked: Boolean,
        crossinline onChange: (Boolean) -> Unit
    ) {
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = checked
        sw.setOnCheckedChangeListener { _, c -> onChange(c) }
    }

    class HeaderHolder(val b: ItemHeaderBinding) : RecyclerView.ViewHolder(b.root)

    class AppHolder(val b: ItemAppBinding) : RecyclerView.ViewHolder(b.root)
}
