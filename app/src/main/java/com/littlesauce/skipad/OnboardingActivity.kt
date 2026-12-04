package com.littlesauce.skipad

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.littlesauce.skipad.databinding.ActivityOnboardingBinding

/**
 * 首次启动的三步设置向导。
 *
 * 顶部先跑一遍「自动适配本机」：量屏幕、读密度、查无障碍、算判定区域，
 * 用进度条把过程可视化出来——换设备时用户能直观看到它针对这台机器调过了。
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var b: ActivityOnboardingBinding
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var adaptReport: SelfCheck.Report
    private var adaptIndex = 0
    private var adaptStarted = false

    private val adaptRunnable = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val steps = adaptReport.steps
            if (adaptIndex >= steps.size) {
                b.pbAdapt.setProgress(100, true)
                b.tvAdaptPercent.text = "100%"
                b.tvAdaptStep.text = adaptReport.summary()
                b.tvAdaptStep.setTextColor(getColor(if (adaptReport.pass) R.color.ok else R.color.warn))
                return
            }
            val s = steps[adaptIndex]
            b.tvAdaptStep.text = "正在${s.title}…"
            val pct = adaptIndex * 100 / steps.size
            b.pbAdapt.setProgress(pct, true)
            b.tvAdaptPercent.text = "$pct%"
            addStepRow(s)
            adaptIndex++
            ui.postDelayed(this, 300L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (Prefs.glass(this)) R.style.Theme_SkipAd_Glass else R.style.Theme_SkipAd)
        applyTheme()
        super.onCreate(savedInstanceState)
        b = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnStep1.setOnClickListener { SkipAdService.openAccessibilitySettings(this) }
        b.btnStep2.setOnClickListener { openAutoStartSettings() }
        b.btnStep3.setOnClickListener { openRecents() }
        b.btnDone.setOnClickListener {
            Prefs.setFirstRunDone(this)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }

        if (!adaptStarted) {
            adaptStarted = true
            adaptReport = SelfCheck.run(this)
            ui.postDelayed(adaptRunnable, 350L)
        }
    }

    override fun onResume() {
        super.onResume()
        val running = SkipAdService.state(this) == SkipAdService.State.RUNNING
        mark(b.tvState1, running)
        b.btnStep1.text = getString(
            if (running) R.string.close_a11y else R.string.ob_step1_btn
        )
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 自动适配

    private fun addStepRow(s: SelfCheck.Step) {
        val tv = TextView(this).apply {
            text = "${if (s.ok) "✓" else "○"}  ${s.title}　${s.detail}"
            textSize = 12f
            setTextColor(getColor(if (s.ok) R.color.ok else R.color.warn))
            setPadding(0, dp(5), 0, 0)
        }
        b.llAdaptSteps.addView(tv)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ 步骤

    private fun mark(tv: TextView, done: Boolean) {
        tv.text = getString(if (done) R.string.ob_status_done else R.string.ob_status_todo)
        tv.setTextColor(getColor(if (done) R.color.ok else R.color.warn))
    }

    private fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(
            when (Prefs.theme(this)) {
                Prefs.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Prefs.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    /** 尽量跳到厂商的自启动管理页，跳不过去就退回到应用详情。 */
    private fun openAutoStartSettings() {
        val candidates = listOf(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            ),
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            ComponentName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            ),
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
            ),
            ComponentName(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
            )
        )
        for (cn in candidates) {
            if (runCatching { startActivity(Intent().setComponent(cn)) }.isSuccess) return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        Toast.makeText(this, "没找到自启动页面，请在应用详情里手动允许", Toast.LENGTH_LONG).show()
    }

    private fun openRecents() {
        Toast.makeText(
            this,
            "请从屏幕底部上滑并停住打开最近任务，把「跳跳」的卡片下拉或长按加锁，防止被系统清理。",
            Toast.LENGTH_LONG
        ).show()
        moveTaskToBack(true)
    }
}
