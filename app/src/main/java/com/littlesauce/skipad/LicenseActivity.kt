package com.littlesauce.skipad

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.littlesauce.skipad.databinding.ActivityLicenseBinding

/**
 * 售卖版的卡密页。
 *
 * 只做三件事：把当前状态讲清楚、让用户把卡密敲进来、敲完立刻生效。
 * 不做「联网验证」—— 那样就失去离线版的意义了。
 */
class LicenseActivity : AppCompatActivity() {

    private lateinit var b: ActivityLicenseBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLicenseBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.rootLicense) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, bars.top + dp(18), v.paddingRight, bars.bottom + dp(28))
            insets
        }
        b.btnActivate.setOnClickListener { doActivate() }
        b.btnPaste.setOnClickListener { pasteFromClipboard() }
        // 只拿到安装包的人不知道去哪要卡密，这里给一键复制，省得手抄 10 位数字
        b.btnCopyQQ.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("QQ", QQ_NUMBER))
            android.widget.Toast.makeText(this, R.string.lic_contact_copied, android.widget.Toast.LENGTH_SHORT).show()
        }
        // 同上：进来就把计时起点补上，免得这一页显示「还没开始计时」
        License.init(this)
        setupDebugPanel()
        render()
    }

    /**
     * 调试面板。只有售卖版调试包（BuildConfig.LICENSE_TWEAK）才把它显示出来 ——
     * 正式包里这段代码被常量折叠成 `if (false)`，R8 会连布局引用一起裁掉。
     */
    private fun setupDebugPanel() {
        if (!BuildConfig.LICENSE_TWEAK) return
        b.cardDebug.visibility = View.VISIBLE
        b.btnDbgFresh.setOnClickListener { tweak(License.TRIAL_DAYS, "已重置为刚开卡：剩 7 天") }
        b.btnDbg3.setOnClickListener { tweak(3, "已改成剩 3 天") }
        b.btnDbg1.setOnClickListener { tweak(1, "已改成剩 1 天") }
        b.btnDbgExpired.setOnClickListener { tweak(-1, "已改成过期。回首页应该看到红字提示") }
        // 这一颗不直接造出过期状态，而是把起点挪到「7 天前差 40 秒」。
        // 40 秒之后状态会自己翻成过期 —— 用来验证「时间流逝」这条路径，
        // 而不只是「按钮把状态写死」。
        b.btnDbgSoon.setOnClickListener {
            DebugLog.add("DBG", "btnDbgSoon clicked")
            License.debugSetSecondsLeft(this, 40)
            render()
            showMsg("40 秒后自动到期。现在先别动，到点再回来看", true)
            b.tvDebugSummary.text = License.debugSummary(this)
        }
        b.btnDbgClear.setOnClickListener {
            License.deactivate(this)
            b.etCode.setText("")
            b.tvLicMsg.visibility = View.GONE
            render()
            showMsg("已清空卡密，状态回到体验期（体验期天数没动）", true)
        }
    }

    private fun tweak(daysLeft: Int, msg: String) {
        License.debugSetDaysLeft(this, daysLeft)
        render()
        showMsg(msg, true)
    }

    private fun render() {
        val info = License.info(this)
        b.tvLicHead.text = info.headline
        b.tvLicDetail.text = info.detail
        val color = when (info.state) {
            License.State.ACTIVE -> getColor(R.color.ok)
            License.State.TRIAL -> getColor(R.color.brand)
            License.State.EXPIRED -> getColor(R.color.danger)
        }
        b.tvLicHead.setTextColor(color)
        b.vLicDot.background?.mutate()?.setTint(color)
        // 已激活就把输入区整块收掉 —— 留着灰输入框，用户会以为还要再输一次
        val active = info.state == License.State.ACTIVE
        b.cardCode.visibility = if (active) View.GONE else View.VISIBLE
        b.tilCode.isEnabled = !active
        b.btnActivate.isEnabled = !active
        // 调试面板上那行原始数据：已计时多久、回拨记了几次、这个包是哪一批的。
        // 「批次」尤其重要 —— 卡密对不上号时，第一个要看的就是它跟发卡批次是不是同一个。
        if (BuildConfig.LICENSE_TWEAK) {
            b.tvDebugSummary.text = License.debugSummary(this)
        }
    }

    private fun doActivate() {
        val raw = b.etCode.text?.toString().orEmpty()
        if (raw.isBlank()) {
            showMsg("先把卡密填进来", false)
            return
        }
        val (ok, msg) = License.activate(this, raw)
        showMsg(msg, ok)
        if (ok) {
            b.etCode.setText("")
            render()
        }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
        if (text.isEmpty()) {
            showMsg("剪贴板里没有内容", false)
            return
        }
        b.etCode.setText(text)
        b.etCode.setSelection(b.etCode.text?.length ?: 0)
        showMsg("已粘贴，点「激活」确认", true)
    }

    private fun showMsg(text: String, ok: Boolean) {
        b.tvLicMsg.visibility = View.VISIBLE
        b.tvLicMsg.text = text
        b.tvLicMsg.setTextColor(getColor(if (ok) R.color.ok else R.color.danger))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val QQ_NUMBER = "2163629788"

        fun open(from: Context) {
            from.startActivity(
                Intent(from, LicenseActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
