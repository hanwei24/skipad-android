package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.littlesauce.skipad.databinding.DialogPickAppBinding
import com.littlesauce.skipad.databinding.ItemPickAppBinding

/**
 * 选应用（v1.23.0）。
 *
 * 存在的理由：自定义规则最早让人**手打包名**，而且「留空」时自动填「最近一次窗口事件的包名」。
 * 那个包名经常是系统组件（智能副屏 com.miui.personalassistant、系统界面 com.android.systemui…），
 * 用户看到框里已经有一串东西，就以为系统帮他选好了，结果规则挂在一个根本没有开屏广告的包上。
 *
 * 所以这里改成：只能从「桌面上有图标的应用」里点选。系统组件天然没有启动图标，
 * 大多数干脆不出现在列表里；真要也能手动打开「显示系统应用」，但那是显式动作，不会默认替你选。
 */
object AppPicker {

    data class Entry(
        val label: String,
        val pkg: String,
        val icon: Drawable?,
        val isRecent: Boolean,
        val isSelf: Boolean = false
    )

    /**
     * 收集候选应用。
     *
     * @param includeSystem 是否连系统应用一起列（默认否）
     * @param recentPkg 最近一次前台应用包名，排在最上面并打「最近」标签
     */
    fun collect(ctx: Context, includeSystem: Boolean, recentPkg: String?): List<Entry> {
        val pm = ctx.packageManager
        val seen = LinkedHashMap<String, Entry>()

        // 只取「有启动图标」的：这是「用户自己装的应用」最靠谱的近似。
        // 系统服务、后台组件、输入法内核都拿不到 LAUNCHER 入口。
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())

        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            // 正式包里不列自己：跳跳自己没有开屏广告，给自己加规则没有意义。
            // 调试包里列出来，因为 AdTestActivity 就是自家靶子，
            // 验证「自定义规则到底生不生效」只能用这个靶子。
            if (pkg == ctx.packageName && !BuildConfig.FLAVOR.contains("dev", ignoreCase = true)) continue
            if (seen.containsKey(pkg)) continue

            val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            val system = ai != null &&
                (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            if (system && !includeSystem) continue

            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
            val self = pkg == ctx.packageName
            // 自己（仅调试包会走到这里）标注一下，并且排在最前面：
            // 它的用途是「用 AdTestActivity 靶子验证自定义规则到底生效没有」，
            // 埋在几百个应用里没人找得到。
            val shown = if (self) label + "（本应用）" else label
            seen[pkg] = Entry(shown, pkg, icon, pkg == recentPkg, self)
        }

        // 自己排第一，然后最近打开，然后按名字排。
        // 用户八成就是想给「刚刚跳不过的那个应用」加规则，别让他在一百多个条目里翻。
        return seen.values.sortedWith(
            compareByDescending<Entry> { it.isSelf }
                .thenByDescending { it.isRecent }
                .thenBy { it.label.lowercase() }
        )
    }

    /** 弹选择框，选中回调 (label, pkg)；取消不回调。 */
    fun show(ctx: Context, recentPkg: String?, onPick: (label: String, pkg: String) -> Unit) {
        val b = DialogPickAppBinding.inflate(LayoutInflater.from(ctx))
        var includeSystem = false
        lateinit var dlg: androidx.appcompat.app.AlertDialog

        val recentLabel = recentPkg?.let { p ->
            runCatching {
                val ai = ctx.packageManager.getApplicationInfo(p, 0)
                ctx.packageManager.getApplicationLabel(ai).toString()
            }.getOrNull()
        }
        b.tvPickerSub.text = if (recentLabel != null) {
            ctx.getString(R.string.custom_recent) + "：" + recentLabel
        } else {
            ctx.getString(R.string.custom_pick_app_title)
        }

        val adapter = Adapter(ctx) { _, pkg, label ->
            onPick(label, pkg)
            dlg.dismiss()
        }
        b.rvApps.layoutManager = LinearLayoutManager(ctx)
        b.rvApps.adapter = adapter

        fun reload() {
            val list = collect(ctx, includeSystem, recentPkg)
            adapter.submit(list)
            // 空列表时别只留一片白：告诉用户为什么空、下一步该点什么按钮
            b.rvApps.visibility = if (list.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            b.tvEmpty.visibility = if (list.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
            b.btnToggleSystem.text = if (includeSystem) {
                ctx.getString(R.string.custom_only_user)
            } else {
                ctx.getString(R.string.custom_show_system)
            }
        }
        reload()

        dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.custom_pick_app_title)
            .setView(b.root)
            .setNegativeButton(R.string.custom_cancel, null)
            .create()

        b.btnToggleSystem.setOnClickListener {
            includeSystem = !includeSystem
            reload()
        }
        dlg.show()
    }

    private class Adapter(
        private val ctx: Context,
        private val onPick: (label: String, pkg: String, display: String) -> Unit
    ) : RecyclerView.Adapter<Adapter.H>() {

        private val items = ArrayList<Entry>()

        fun submit(list: List<Entry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): H =
            H(ItemPickAppBinding.inflate(LayoutInflater.from(ctx), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: H, position: Int) {
            val e = items[position]
            val b = holder.b
            b.ivAppIcon.setImageDrawable(e.icon)
            b.tvAppLabel.text = e.label
            b.tvAppPkg.text = e.pkg
            b.tvAppTag.visibility = if (e.isRecent) View.VISIBLE else View.GONE
            b.tvAppTag.text = ctx.getString(R.string.custom_recent)
            b.root.setOnClickListener { onPick(e.label, e.pkg, e.label) }
        }

        class H(val b: ItemPickAppBinding) : RecyclerView.ViewHolder(b.root)
    }
}
