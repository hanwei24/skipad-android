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
            HeaderHolder(b)
        } else {
            AppHolder(ItemAppBinding.inflate(inflater, parent, false))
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
            b.btnLearned.text = b.root.context.getString(
                R.string.learned_rules
            ) + " · ${Learned.all(b.root.context).size} 个应用"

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

    private fun bindStatus(b: ItemHeaderBinding) {
        val ctx = b.root.context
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
                textId = R.string.status_off
                hintId = R.string.open_settings_hint
            }
        }

        b.tvStatus.setText(textId)
        b.tvStatus.setTextColor(color)
        b.vDot.backgroundTintList = ColorStateList.valueOf(color)
        b.tvHint.setText(hintId)
        b.tvHint.setTextColor(
            if (serviceState == SkipAdService.State.ENABLED_NOT_RUNNING) color
            else ctx.getColor(R.color.text_secondary)
        )

        // 只有真的跳不过过，才打扰用户
        val fails = FailLog.recent(ctx)
        if (fails.isEmpty()) {
            b.tvFailBanner.visibility = android.view.View.GONE
        } else {
            b.tvFailBanner.visibility = android.view.View.VISIBLE
            b.tvFailBanner.text = "最近有 ${fails.size} 个应用跳不过，点此查看详情"
            b.tvFailBanner.setOnClickListener { callbacks.onShowFails() }
        }

        b.btnOpenA11y.isEnabled = serviceState != SkipAdService.State.RUNNING
        b.btnCloseA11y.isEnabled = serviceState != SkipAdService.State.OFF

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
