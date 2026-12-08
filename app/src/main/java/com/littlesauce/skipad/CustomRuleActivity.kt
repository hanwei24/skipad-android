package com.littlesauce.skipad

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.littlesauce.skipad.databinding.ActivityCustomRuleBinding

/**
 * 自定义规则（v1.21.18）。
 *
 * 让用户给「编译时没覆盖到的应用」加一条规则：这个应用里的跳过键是哪个文案 / 哪个 id。
 * 入口在首页 → 诊断 → 自定义规则。
 *
 * 三条设计约束（和识别库一样，写在代码里免得以后被改坏）：
 *   1) 规则只增加「认识」，不放松安全边界 —— 仍要过小控件 + 四角 + 非升级弹窗三道闸。
 *   2) 存储在本地 SharedPreferences，不联网、不外发。
 *   3) 逐条可删，删掉立即生效（服务下次热加载时就没了）。
 */
class CustomRuleActivity : AppCompatActivity() {

    private lateinit var b: ActivityCustomRuleBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCustomRuleBinding.inflate(layoutInflater)
        setContentView(b.root)

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.rootCustom) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, bars.top + dp(18), v.paddingRight, bars.bottom + dp(24))
            insets
        }

        b.btnCustomAdd.setOnClickListener { askAdd() }
        render()
    }

    private fun render() {
        b.llCustom.removeAllViews()
        val rules = CustomRules.all(this)
        if (rules.isEmpty()) {
            b.llCustom.addView(TextView(this).apply {
                text = getString(R.string.custom_empty)
                setTextColor(getColor(R.color.text_tertiary))
                textSize = 12.5f
                setPadding(0, dp(10), 0, dp(12))
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            return
        }
        rules.forEach { r ->
            b.llCustom.addView(buildRow(r))
        }
    }

    private fun buildRow(r: CustomRules.Rule): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(11), 0, dp(11))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(this).apply {
            text = r.value
            setTextColor(getColor(R.color.text_primary))
            textSize = 14f
        })
        left.addView(TextView(this).apply {
            text = "${r.kindText} · ${r.pkgText}"
            setTextColor(getColor(R.color.text_tertiary))
            textSize = 11.5f
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(left)

        val del = TextView(this).apply {
            text = getString(R.string.custom_delete)
            setTextColor(getColor(R.color.danger))
            textSize = 12.5f
            setPadding(dp(12), dp(6), 0, dp(6))
            setOnClickListener {
                com.google.android.material.dialog.MaterialAlertDialogBuilder(this@CustomRuleActivity)
                    .setTitle(getString(R.string.custom_delete_title))
                    .setMessage(r.value)
                    .setPositiveButton(getString(R.string.custom_delete)) { _, _ ->
                        CustomRules.remove(this@CustomRuleActivity, r)
                        CustomRules.init(this@CustomRuleActivity)
                        render()
                    }
                    .setNegativeButton(getString(R.string.custom_cancel), null)
                    .show()
            }
        }
        row.addView(del)
        return row
    }

    private fun askAdd() {
        val bd = com.littlesauce.skipad.databinding.DialogCustomRuleBinding.inflate(layoutInflater)
        val etValue = bd.etCustomValue
        val tvHint = bd.tvValueHint

        // 最近前台应用：只用来「置顶 + 打标签」，不再自动填进包名。
        // 以前会自动填，而那个包名常常是系统组件（智能副屏之类），
        // 用户以为系统帮他选好了，规则就挂错地方了。
        val recent = runCatching { SkipAdService.lastOtherPkg }.getOrNull()
            ?.takeIf { it.isNotEmpty() && it != packageName }

        var pickedPkg: String = ""
        var pickedLabel: String = ""

        fun applyPicked(label: String, pkg: String) {
            pickedPkg = pkg
            pickedLabel = label
            bd.tvPickedLabel.text = label
            bd.tvPickedPkg.text = pkg
            bd.tvPickedPkg.visibility = View.VISIBLE
            runCatching {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                val icon = packageManager.getApplicationIcon(ai)
                bd.ivPicked.setImageDrawable(icon)
                bd.ivPicked.visibility = View.VISIBLE
            }
        }

        // 如果最近打开的应用正好在候选列表里，先替用户填上 —— 这是「默认最可能」的那一个，
        // 但它必须来自同一个白名单（桌面上有图标的应用），所以不会出现系统组件。
        recent?.let { p ->
            val inList = AppPicker.collect(this, false, p).any { it.pkg == p }
            if (inList) {
                val label = runCatching {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(p, 0)).toString()
                }.getOrNull() ?: p
                applyPicked(label, p)
            }
        }

        bd.cardPickApp.setOnClickListener {
            AppPicker.show(this, recent) { label, pkg -> applyPicked(label, pkg) }
        }

        bd.rgCustomKind.setOnCheckedChangeListener { _, id ->
            tvHint.setText(
                if (id == R.id.rbCustomId) R.string.custom_kind_id_hint
                else R.string.custom_kind_text_hint
            )
        }

        val dlg = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.custom_add))
            .setView(bd.root)
            .setPositiveButton(getString(R.string.custom_save), null)
            .setNegativeButton(getString(R.string.custom_cancel), null)
            .create()
        dlg.show()

        // 手动接管「保存」：包或值为空就提示，不关窗（默认行为会直接 dismiss）
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (pickedPkg.isEmpty()) {
                toast(getString(R.string.custom_need_app))
                return@setOnClickListener
            }
            val value = etValue.text.toString().trim()
            if (value.isEmpty()) {
                etValue.error = getString(R.string.custom_need_value)
                return@setOnClickListener
            }
            val kind = if (bd.rbCustomId.isChecked) CustomRules.KIND_ID else CustomRules.KIND_TEXT
            val ok = CustomRules.add(this, kind, pickedPkg, value)
            CustomRules.init(this)
            toast(if (ok) getString(R.string.custom_saved) else getString(R.string.custom_dup))
            dlg.dismiss()
            render()
        }
    }

    private fun toast(s: String) =
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        fun open(from: android.content.Context) {
            from.startActivity(android.content.Intent(from, CustomRuleActivity::class.java))
        }
    }
}
