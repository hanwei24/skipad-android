package com.littlesauce.skipad

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.littlesauce.skipad.databinding.ActivityOnboardingBinding

/**
 * 首次启动的三步设置向导。
 * 顶部同时展示作者署名与安全声明（应用无网络权限，全部识别在本地完成）。
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var b: ActivityOnboardingBinding

    override fun onCreate(savedInstanceState: Bundle?) {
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
    }

    override fun onResume() {
        super.onResume()
        val running = SkipAdService.state(this) == SkipAdService.State.RUNNING
        mark(b.tvState1, running)
        b.btnStep1.text = getString(
            if (running) R.string.close_a11y else R.string.ob_step1_btn
        )
    }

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
        // 把自己切到后台，用户就能在最近任务里直接看到并加锁
        moveTaskToBack(true)
    }
}
