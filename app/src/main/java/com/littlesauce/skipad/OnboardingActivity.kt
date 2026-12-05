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
import com.littlesauce.skipad.databinding.ActivityGuideBinding

/**
 * 首次使用引导（v1.21.0 重写）。
 *
 * 三件事说清楚，用户才敢把无障碍交给它：
 *   1. 它是**怎么**跳过广告的（监听 → 读取 → 判断 → 点击，全程本地）；
 *   2. 需要开**哪些**权限（只有无障碍是必需的），以及各品牌的设置路径；
 *   3. 开发者模式怎么进（可选，只为看日志/排查）。
 *
 * 顶部 logo 用和图标同一套几何，入场动画也复用开屏那套（速度线 → 双 V）。
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var b: ActivityGuideBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (Prefs.glass(this)) R.style.Theme_SkipAd_Glass else R.style.Theme_SkipAd)
        applyTheme()
        super.onCreate(savedInstanceState)
        b = ActivityGuideBinding.inflate(layoutInflater)
        setContentView(b.root)
        // 玻璃主题的窗口是透明的（主页有自己的底光层），引导页没有底光层，
        // 这里补一张渐变背景，否则在液态玻璃模式下就是纯黑一片。
        if (Prefs.glass(this)) {
            window.setBackgroundDrawableResource(R.drawable.bg_splash)
        }

        // logo 入场（和开屏同一套节奏，只是快一点）
        b.logo.lines = 0f
        b.logo.chevrons = 0f
        b.logo.glow = 0.55f
        b.logo.post {
            b.logo.animateLines(1f, 380L)
            b.logo.animateChevrons(1f, 460L, 90L)
        }

        val profile = DeviceProfile.ensure(this)
        b.tvDevice.text = "${profile.displayName()} · Android ${profile.release} · ${profile.navText}"

        b.btnA11y.setOnClickListener { SkipAdService.openAccessibilitySettings(this) }
        b.btnAutostart.setOnClickListener { openAutoStartSettings() }
        b.btnDone.setOnClickListener {
            Prefs.setFirstRunDone(this)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }

        // 把官方指纹显示出来：用户没法看代码，但能核对这一串字符。
        // 这是整套防篡改里最实在的一环 —— 代码能 patch，用户的肉眼没法被 patch。
        b.tvSafetyFp.text = getString(
            R.string.ob_safety_fp,
            Integrity.OFFICIAL_FINGERPRINT_DISPLAY
        )

        showChecks()
    }

    override fun onResume() {
        super.onResume()
        val ok = SkipAdService.state(this) == SkipAdService.State.RUNNING
        b.tvA11yState.setText(if (ok) R.string.guide_a11y_ok else R.string.guide_a11y_todo)
        b.tvA11yState.setTextColor(getColor(if (ok) R.color.ok else R.color.warn))
        b.btnA11y.setText(if (ok) R.string.close_a11y else R.string.guide_open_a11y)
        b.tvBrandHint.text = brandHint()
    }

    /** 「已识别你的机型，请按第一条操作」——按厂商给出对应提示。 */
    private fun brandHint(): String {
        val brand = (android.os.Build.BRAND ?: "").lowercase()
        val model = android.os.Build.MODEL ?: ""
        val rom = DeviceProfile.ensure(this).rom
        val who = when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米 / Redmi（${rom.ifEmpty { "MIUI / HyperOS" }}）"
            brand.contains("huawei") -> "华为（EMUI）"
            brand.contains("honor") -> "荣耀（MagicOS）"
            brand.contains("vivo") || brand.contains("iqoo") -> "vivo / iQOO（OriginOS）"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "OPPO / 一加 / realme（ColorOS）"
            brand.contains("samsung") -> "三星（One UI）"
            else -> ""
        }
        return if (who.isEmpty()) {
            "已识别机型：$model —— 在下面的列表里找你的品牌"
        } else {
            "已识别你的机型：$model（$who），请看列表里的第一条"
        }
    }

    /** 自检结果（不再做逐条动画，直接给结论 + 关键项）。 */
    private fun showChecks() {
        val report = runCatching { SelfCheck.run(this) }.getOrNull() ?: return
        b.llChecks.removeAllViews()
        report.steps.forEach { s ->
            val tv = TextView(this).apply {
                text = "${if (s.ok) "✓" else "○"}  ${s.title}　${s.detail}"
                textSize = 11f
                setTextColor(getColor(if (s.ok) R.color.ok else R.color.warn))
                setPadding(0, dp(4), 0, 0)
            }
            b.llChecks.addView(tv)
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
}
