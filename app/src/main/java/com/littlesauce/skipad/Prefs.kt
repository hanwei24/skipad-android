package com.littlesauce.skipad

import android.content.Context
import android.content.SharedPreferences

/**
 * 全部配置都放在一个 SharedPreferences 里。
 * 无障碍服务与 UI 同进程，因此不需要跨进程同步。
 */
object Prefs {

    private const val NAME = "skipad_prefs"

    private const val K_ENABLED = "enabled"
    private const val K_GESTURE = "gesture"
    private const val K_TOAST = "toast"
    private const val K_WINDOW_MS = "window_ms"
    private const val K_DISABLED = "disabled_pkgs"
    private const val K_MIN_SCORE = "min_score"
    private const val K_LOOSE = "loose"
    private const val K_AGGRESSIVE = "aggressive"
    private const val K_LEARN = "learn"
    private const val K_DIAG = "diag_dump"
    private const val K_SMART_BLIND = "smart_blind"
    private const val K_LEARN_SCHEMA = "learn_schema"
    private const val K_REPORT = "report_failures"
    private const val K_REPORT_TREE = "report_tree"
    private const val K_REPORT_URL = "report_url"
    private const val K_REPORT_TOKEN = "report_token"
    private const val K_CAPTURE = "capture_log"
    private const val K_DEVICE = "device_profile"
    private const val K_THEME = "theme_mode"
    private const val K_FIRST_RUN = "first_run_done"
    private const val K_PROTECTED_INIT = "protected_inited"

    const val THEME_FOLLOW = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2

    /**
     * 看广告换奖励的应用：跳过开屏广告等于断了用户的奖励，
     * 所以默认不处理。用户可以在应用列表里重新打开。
     */
    val DEFAULT_PROTECTED = setOf(
        "com.njh.biubiu",      // biubiu 加速器
        "cn.ccspeed",          // CC 加速器
        "com.taobao.idlefish"  // 闲鱼（开屏常带「签到领奖励」）
    )

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 首次运行把默认保护名单写进黑名单，只做一次。 */
    fun initDefaults(c: Context) {
        val p = sp(c)
        if (p.getBoolean(K_PROTECTED_INIT, false)) return
        val disabled = p.getStringSet(K_DISABLED, emptySet())?.toMutableSet() ?: mutableSetOf()
        disabled.addAll(DEFAULT_PROTECTED)
        p.edit()
            .putStringSet(K_DISABLED, disabled)
            .putBoolean(K_PROTECTED_INIT, true)
            .apply()
    }

    fun isDefaultProtected(pkg: String): Boolean = pkg in DEFAULT_PROTECTED

    fun enabled(c: Context): Boolean = sp(c).getBoolean(K_ENABLED, true)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_ENABLED, v).apply()

    fun gesture(c: Context): Boolean = sp(c).getBoolean(K_GESTURE, true)
    fun setGesture(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_GESTURE, v).apply()

    fun toast(c: Context): Boolean = sp(c).getBoolean(K_TOAST, true)
    fun setToast(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_TOAST, v).apply()

    /** 应用切到前台后，持续扫描的时长（毫秒）。 */
    fun windowMs(c: Context): Long = sp(c).getLong(K_WINDOW_MS, 10_000L)
    fun setWindowMs(c: Context, v: Long) = sp(c).edit().putLong(K_WINDOW_MS, v).apply()

    /** 判定为「跳过按钮」的最低置信分（0-100）。 */
    fun minScore(c: Context): Int = sp(c).getInt(K_MIN_SCORE, 55)
    fun setMinScore(c: Context, v: Int) = sp(c).edit().putInt(K_MIN_SCORE, v).apply()

    /** 宽松识别：阈值小幅下探到 45。 */
    fun loose(c: Context): Boolean = sp(c).getBoolean(K_LOOSE, false)
    fun setLoose(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_LOOSE, v).apply()

    /** 激进兜底：识别不到时盲点右上角。 */
    fun aggressive(c: Context): Boolean = sp(c).getBoolean(K_AGGRESSIVE, false)
    fun setAggressive(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_AGGRESSIVE, v).apply()

    /** 按应用记忆：记住每个应用成功跳过的控件，下次直接点。 */
    fun learn(c: Context): Boolean = sp(c).getBoolean(K_LEARN, true)
    fun setLearn(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_LEARN, v).apply()

    /** 记录识别现场：把目标应用开屏时的无障碍树落盘，排查「为什么跳不过」用。 */
    fun diag(c: Context): Boolean = sp(c).getBoolean(K_DIAG, false)
    fun setDiag(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_DIAG, v).apply()

    /** 智能盲点：仅当页面确认是开屏广告容器、且树里没有任何按钮时，按机型锚点点坐标。 */
    fun smartBlind(c: Context): Boolean = sp(c).getBoolean(K_SMART_BLIND, true)
    fun setSmartBlind(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_SMART_BLIND, v).apply()

    // ------------------------------------------------------------------ 失败上报（默认关闭）

    /** 失败自动上报：只有打开并且配了地址才会联网。 */
    fun report(c: Context): Boolean = sp(c).getBoolean(K_REPORT, false)
    fun setReport(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_REPORT, v).apply()

    /** 上报时是否带无障碍树（不带就只发规则信息）。 */
    fun reportTree(c: Context): Boolean = sp(c).getBoolean(K_REPORT_TREE, true)
    fun setReportTree(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_REPORT_TREE, v).apply()

    /** 自建服务器地址，例如 http://192.168.31.10:8787 。 */
    fun reportUrl(c: Context): String = sp(c).getString(K_REPORT_URL, "") ?: ""
    fun setReportUrl(c: Context, v: String) = sp(c).edit().putString(K_REPORT_URL, v.trim()).apply()

    fun reportToken(c: Context): String = sp(c).getString(K_REPORT_TOKEN, "") ?: ""
    fun setReportToken(c: Context, v: String) = sp(c).edit().putString(K_REPORT_TOKEN, v.trim()).apply()

    /** 持续记录：把运行日志和广告页完整树持续写到文件，供事后排查。 */
    fun capture(c: Context): Boolean = sp(c).getBoolean(K_CAPTURE, false)
    fun setCapture(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_CAPTURE, v).apply()

    /** 本机显示配置（首启实测，屏幕/导航变化时重测）。 */
    fun deviceProfile(c: Context): String? = sp(c).getString(K_DEVICE, null)
    fun setDeviceProfile(c: Context, v: String) = sp(c).edit().putString(K_DEVICE, v).apply()

    /**
     * 记忆规则的数据版本。老版本把「只有 viewId、没有文案」的候选也学了进去，
     * 会反复点错（银行类应用的 tv_skip），升级时清一次。
     */
    fun learnedSchema(c: Context): Int = sp(c).getInt(K_LEARN_SCHEMA, 0)
    fun setLearnedSchema(c: Context, v: Int) = sp(c).edit().putInt(K_LEARN_SCHEMA, v).apply()

    /** 实际生效的阈值。宽松模式只小幅下探，不会低到把弱证据放过去。 */
    fun effectiveMinScore(c: Context): Int = if (loose(c)) 45 else minScore(c)

    // ------------------------------------------------------------------ 外观

    fun theme(c: Context): Int = sp(c).getInt(K_THEME, THEME_FOLLOW)
    fun setTheme(c: Context, v: Int) = sp(c).edit().putInt(K_THEME, v).apply()

    // ------------------------------------------------------------------ 引导

    fun isFirstRun(c: Context): Boolean = !sp(c).getBoolean(K_FIRST_RUN, false)
    fun setFirstRunDone(c: Context) = sp(c).edit().putBoolean(K_FIRST_RUN, true).apply()

    // ------------------------------------------------------------------ 应用黑名单

    fun disabledPkgs(c: Context): Set<String> =
        sp(c).getStringSet(K_DISABLED, emptySet())?.toHashSet() ?: HashSet()

    fun isPkgEnabled(c: Context, pkg: String): Boolean = pkg !in disabledPkgs(c)

    fun setPkgEnabled(c: Context, pkg: String, enabled: Boolean) {
        val set = disabledPkgs(c).toMutableSet()
        if (enabled) set.remove(pkg) else set.add(pkg)
        sp(c).edit().putStringSet(K_DISABLED, set).apply()
    }

    /** 恢复默认保护名单（把内置的奖励型应用重新加回黑名单）。 */
    fun restoreDefaultProtection(c: Context) {
        val set = disabledPkgs(c).toMutableSet()
        set.addAll(DEFAULT_PROTECTED)
        sp(c).edit().putStringSet(K_DISABLED, set).apply()
    }
}
