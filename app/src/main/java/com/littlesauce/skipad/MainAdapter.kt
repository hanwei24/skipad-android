package com.littlesauce.skipad

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.littlesauce.skipad.databinding.ItemAppBinding
import com.littlesauce.skipad.databinding.ItemHeaderBinding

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
        fun onLearnChanged(enabled: Boolean)
        fun onDiagChanged(enabled: Boolean)
        fun onThemeChanged(mode: Int)
        fun onStyleChanged(glass: Boolean)
        fun onGlassMotionChanged(motion: Int)
        fun onPickBackground()
        fun onClearBackground()
        fun onBackgroundDimChanged(level: Int)
        fun onScanNow()
        fun onShowLogs()
        fun onShowFails()
        fun onShowLearned()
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

    // ------------------------------------------------------------------ Adapter

    override fun getItemCount(): Int = apps.size + 1

    override fun getItemViewType(position: Int): Int =
        if (position == 0) TYPE_HEADER else TYPE_APP

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            val b = ItemHeaderBinding.inflate(inflater, parent, false)
            headerBinding = b
            decorateGlass(b.root)
            HeaderHolder(b)
        } else {
            val b = ItemAppBinding.inflate(inflater, parent, false)
            decorateGlass(b.root)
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
            // 记忆规则的标题/条数/徽标统一在 bindSettingRows() 里更新，
            // 这里不要再往「标题」上拼数字——那是以前纯文字按钮时代的写法。

            // 现场录制是排查工具，只给调试版露出来
            val isDev = b.root.context.packageName.endsWith(".dev")
            b.rowDiag.visibility = if (isDev) android.view.View.VISIBLE else android.view.View.GONE
            b.btnGestureTest.visibility = if (isDev) android.view.View.VISIBLE else android.view.View.GONE
            b.btnGestureTest.setOnClickListener { callbacks.onGestureTest() }
            if (isDev) bindSwitch(b.swDiag, Prefs.diag(b.root.context)) { callbacks.onDiagChanged(it) }
            b.tvLastLog.text = DebugLog.latest()

            b.tgStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                callbacks.onStyleChanged(checkedId == R.id.btnStyleGlass)
            }

            b.tgMotion.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                val motion = when (checkedId) {
                    R.id.btnMotionOff -> LiquidGlass.MOTION_OFF
                    R.id.btnMotionSoft -> LiquidGlass.MOTION_SOFT
                    else -> LiquidGlass.MOTION_VIVID
                }
                callbacks.onGlassMotionChanged(motion)
            }

            b.btnPickBg.setOnClickListener { callbacks.onPickBackground() }
            b.btnClearBg.setOnClickListener { callbacks.onClearBackground() }
            b.tgBgDim.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                val level = when (checkedId) {
                    R.id.btnDimLow -> 0
                    R.id.btnDimHigh -> 2
                    else -> 1
                }
                callbacks.onBackgroundDimChanged(level)
            }

            b.tgTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                val mode = when (checkedId) {
                    R.id.btnThemeLight -> Prefs.THEME_LIGHT
                    R.id.btnThemeDark -> Prefs.THEME_DARK
                    else -> Prefs.THEME_FOLLOW
                }
                callbacks.onThemeChanged(mode)
            }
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
    private fun bindOfficial(b: ItemHeaderBinding) {
        val ctx = b.root.context
        val verdict = Integrity.check(ctx)

        if (verdict.trusted) {
            b.tvOfficialTitle.setText(R.string.official_ok)
            b.tvOfficialTitle.setTextColor(ctx.getColor(R.color.ok))
            b.vOfficialDot.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.ok))
            b.tvOfficialFp.text = ctx.getString(R.string.official_fp_label, verdict.fingerprint)
            b.tvOfficialHint.setText(R.string.official_hint)
            b.tvOfficialHint.setTextColor(ctx.getColor(R.color.text_secondary))
            b.tvOfficialWarn.visibility = android.view.View.GONE
            // 顶部徽标：低调的一行，官方版不需要刷存在感
            b.tvHeroOfficial.setText(
                ctx.getString(R.string.official_hero_ok, Integrity.OFFICIAL_FINGERPRINT_DISPLAY)
            )
            b.tvHeroOfficial.setTextColor(ctx.getColor(R.color.on_hero_soft))
            b.tvHeroOfficial.setTypeface(null, android.graphics.Typeface.NORMAL)
        } else {
            // 红点 + 红标题 + 红底警告条：一眼就知道出事了
            b.tvOfficialTitle.setText(R.string.official_bad)
            b.tvOfficialTitle.setTextColor(ctx.getColor(R.color.danger))
            b.vOfficialDot.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.danger))
            b.tvOfficialFp.text = ctx.getString(R.string.official_fp_label, verdict.fingerprint)
            b.tvOfficialHint.setText(verdict.reason)
            b.tvOfficialHint.setTextColor(ctx.getColor(R.color.danger))
            b.tvOfficialWarn.visibility = android.view.View.VISIBLE
            // 顶部徽标：蓝底上红字不好读，用白色粗体 + ⚠ 抢注意力
            b.tvHeroOfficial.setText(R.string.official_hero_bad)
            b.tvHeroOfficial.setTextColor(ctx.getColor(R.color.on_hero))
            b.tvHeroOfficial.setTypeface(null, android.graphics.Typeface.BOLD)
        }

        // 更新链接：没有网络权限，所以只提供「复制」和「交给别的应用打开」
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

    /**
     * 四个设置行（v1.21.5）。
     *
     * 以前是四颗一模一样的纯文字按钮，用户看不出「哪条有内容、哪条是空的」。
     * 现在：左侧色条按用途区分颜色，右侧副标题显示真实状态，
     * 记忆规则有内容时还会多一个徽标——「我学到了东西」这件事必须能被看见。
     */
    private fun bindSettingRows(b: ItemHeaderBinding) {
        val ctx = b.root.context

        // 色条配色：向导=品牌蓝，记忆=绿（有内容时）/灰（空），日志=橙
        b.accentOnboarding.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.brand))
        b.accentCapture.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.warn))

        // 记忆规则：条数 + 徽标 + 色条
        val rules = Learned.all(ctx)
        val pkgs = rules.map { it.pkg }.distinct()
        if (pkgs.isEmpty()) {
            b.tvLearnedSub.setText(R.string.row_learned_empty)
            b.tvLearnedSub.setTextColor(ctx.getColor(R.color.text_tertiary))
            b.tvLearnedBadge.visibility = android.view.View.GONE
            b.accentLearned.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.text_tertiary))
        } else {
            b.tvLearnedSub.text = ctx.getString(R.string.row_learned_count, pkgs.size)
            b.tvLearnedSub.setTextColor(ctx.getColor(R.color.text_secondary))
            b.tvLearnedBadge.text = ctx.getString(R.string.row_learned_badge, rules.size)
            b.tvLearnedBadge.visibility = android.view.View.VISIBLE
            b.accentLearned.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.ok))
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

    private fun bindStatus(b: ItemHeaderBinding) {
        val ctx = b.root.context
        bindOfficial(b)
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

        // 只有真的跳不过过，才打扰用户
        val fails = FailLog.recent(ctx)
        if (fails.isEmpty()) {
            b.tvFailBanner.visibility = android.view.View.GONE        } else {
            b.tvFailBanner.visibility = android.view.View.VISIBLE
            b.tvFailBanner.text = "最近有 ${fails.size} 个应用跳不过，点此查看详情"
            b.tvFailBanner.setOnClickListener { callbacks.onShowFails() }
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

        // 版本号：点一下看更新记录
        b.btnVersion.text = "v${Changelog.currentVersion(ctx)} ›"
        b.btnVersion.setOnClickListener { callbacks.onShowChangelog() }
        bindSwitch(b.swLearn, Prefs.learn(ctx)) { callbacks.onLearnChanged(it) }

        // 主题（注意：这里不能 clearOnButtonCheckedListeners，否则会把
        // onBindViewHolder 里挂的回调一起清掉；重复 check 由 onThemeChanged 幂等挡掉）
        val btnId = when (Prefs.theme(ctx)) {
            Prefs.THEME_LIGHT -> R.id.btnThemeLight
            Prefs.THEME_DARK -> R.id.btnThemeDark
            else -> R.id.btnThemeFollow
        }
        if (b.tgTheme.checkedButtonId != btnId) {
            b.tgTheme.check(btnId)
        }

        val styleId = if (Prefs.glass(ctx)) R.id.btnStyleGlass else R.id.btnStyleNormal
        if (b.tgStyle.checkedButtonId != styleId) {
            b.tgStyle.check(styleId)
        }

        // 动效档位只在液态玻璃下才有意义
        b.tvMotionTitle.visibility = if (Prefs.glass(ctx)) android.view.View.VISIBLE else android.view.View.GONE
        b.tgMotion.visibility = if (Prefs.glass(ctx)) android.view.View.VISIBLE else android.view.View.GONE
        b.tvStyleHint.setText(
            if (Prefs.glass(ctx)) R.string.style_hint_new else R.string.style_hint
        )
        // 个性化：背景图 + 强度
        val hasBg = Prefs.bgUri(ctx) != null
        b.btnClearBg.isEnabled = hasBg
        b.btnClearBg.alpha = if (hasBg) 1f else 0.4f
        b.tvBgState.setText(if (hasBg) R.string.bg_custom_in_use else R.string.bg_preset_in_use)
        val dimId = when (Prefs.bgDim(ctx)) {
            0 -> R.id.btnDimLow
            2 -> R.id.btnDimHigh
            else -> R.id.btnDimMid
        }
        if (b.tgBgDim.checkedButtonId != dimId) b.tgBgDim.check(dimId)

        val motionId = when (LiquidGlass.motion(ctx)) {
            LiquidGlass.MOTION_OFF -> R.id.btnMotionOff
            LiquidGlass.MOTION_SOFT -> R.id.btnMotionSoft
            else -> R.id.btnMotionVivid
        }
        if (b.tgMotion.checkedButtonId != motionId) {
            b.tgMotion.check(motionId)
        }
    }

    /** 液态玻璃：给这棵视图树里的圆角卡片盖上会动的玻璃层。 */
    private fun decorateGlass(root: android.view.View) {
        val ctx = root.context
        if (!Prefs.glass(ctx)) return
        runCatching { GlassSheenView.decorate(root, LiquidGlass.motion(ctx)) }
    }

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
