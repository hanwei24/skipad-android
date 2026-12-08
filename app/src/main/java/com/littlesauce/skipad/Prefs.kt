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
    private const val K_CAPTURE = "capture_log"
    private const val K_FLAVOR_MIGRATED = "flavor_migrated_1_18"
    private const val K_DEVICE = "device_profile"
    private const val K_THEME = "theme_mode"
    private const val K_FIRST_RUN = "first_run_done"
    private const val K_PROTECTED_INIT = "protected_inited"
    /** 无障碍服务是否成功连接过（用来区分「从没开过」和「被系统解绑了」）。 */
    private const val K_EVER_BOUND = "ever_bound"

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

    /** 判定为「跳过按钮」的最低置信分（0-100）。 */
    fun minScore(c: Context): Int = sp(c).getInt(K_MIN_SCORE, 55)

    /** 宽松识别：阈值小幅下探到 45。 */
    fun loose(c: Context): Boolean = sp(c).getBoolean(K_LOOSE, false)
    fun setLoose(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_LOOSE, v).apply()

    /** 激进兜底：识别不到时盲点右上角。 */
    fun aggressive(c: Context): Boolean = sp(c).getBoolean(K_AGGRESSIVE, false)
    fun setAggressive(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_AGGRESSIVE, v).apply()

    /** 按应用记忆：记住每个应用成功跳过的控件，下次直接点。 */
    fun learn(c: Context): Boolean = sp(c).getBoolean(K_LEARN, true)
    fun setLearn(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_LEARN, v).apply()

    /** 实际生效的阈值。宽松模式只小幅下探，不会低到把弱证据放过去。 */
    fun effectiveMinScore(c: Context): Int = if (loose(c)) 45 else minScore(c)

    fun theme(c: Context): Int = sp(c).getInt(K_THEME, THEME_FOLLOW)
    fun setTheme(c: Context, v: Int) = sp(c).edit().putInt(K_THEME, v).apply()

    fun isFirstRun(c: Context): Boolean = !sp(c).getBoolean(K_FIRST_RUN, false)
    fun setFirstRunDone(c: Context) = sp(c).edit().putBoolean(K_FIRST_RUN, true).apply()

    fun deviceProfile(c: Context): String? = sp(c).getString(K_DEVICE, null)
    fun setDeviceProfile(c: Context, v: String) = sp(c).edit().putString(K_DEVICE, v).apply()

    /** 记忆规则的数据版本（口径变更时清一次）。 */
    fun learnedSchema(c: Context): Int = sp(c).getInt(K_LEARN_SCHEMA, 0)
    fun setLearnedSchema(c: Context, v: Int) = sp(c).edit().putInt(K_LEARN_SCHEMA, v).apply()

    /** 记录识别现场：把目标应用开屏时的无障碍树落盘，排查「为什么跳不过」用。 */
    fun diag(c: Context): Boolean = sp(c).getBoolean(K_DIAG, isDevFlavor)
    fun setDiag(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_DIAG, v).apply()

    /**
     * 正式包默认关、调试包默认开：普通用户不该产生任何日志文件。
     *
     * 用 contains 而不是 startsWith：变体现出八个之后，
     * `dev` / `devOnline` 以 dev 开头，但 `sellDev` / `sellDevOnline` 是以 sell 开头的，
     * 用 startsWith 会漏掉售卖版的调试包 —— 表现为「售卖调试版默认不记日志」。
     * （这一条先后踩过两次：先是 `== "dev"` 漏了 devOnline，再是 startsWith 漏了 sellDev。）
     */
    private val isDevFlavor: Boolean
        get() = BuildConfig.FLAVOR.contains("dev", ignoreCase = true)

    /**
     * 一次性迁移：把旧版本可能残留的「持续记录 / 现场录制」清成关闭。
     *
     * v1.21.15 起改了语义：这两个开关在纯净版里不再是「禁用」，而是「默认关、随时可开」。
     * 所以这里只在**从未迁移过**（老版本升级上来）时清一次，之后用户自己开的不再被覆盖。
     * 默认值仍是 false —— 普通用户装完不会平白产生日志文件。
     */
    fun migrateForFlavor(c: Context) {
        val p = sp(c)
        if (p.getBoolean(K_FLAVOR_MIGRATED, false)) return
        // 老版本升级上来时，可能残留调试时打开的开关，清一次。
        // 但**调试包要写回 true**：v1.22.2 起调试版默认开日志，
        // 如果这里无条件写 false，就把默认值盖掉了 —— 实测 dev 包首页那个
        // 「持续记录日志」开关是关着的，就是这个 bug。
        p.edit()
            .putBoolean(K_CAPTURE, isDevFlavor)
            .putBoolean(K_DIAG, isDevFlavor)
            .apply()
        p.edit().putBoolean(K_FLAVOR_MIGRATED, true).apply()
    }

    /** 智能盲点：仅当页面确认是开屏广告容器、且树里没有任何按钮时，按机型锚点点坐标。 */
    fun smartBlind(c: Context): Boolean = sp(c).getBoolean(K_SMART_BLIND, true)
    fun setSmartBlind(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_SMART_BLIND, v).apply()

    /**
     * 无障碍服务是否成功连接过。
     *
     * 「设置里没开」有两种完全不同的处境，界面必须分开讲：
     *   1) 用户从没开过 → 引导他去开；
     *   2) 开过，但被系统解绑了 —— 覆盖安装新版本、或在开发者工具里
     *      `am force-stop` 过这个包，系统会把该包从
     *      `enabled_accessibility_services` 里**删掉**，于是看起来就是「未开启」。
     *      这时用户会以为自己开过、是应用坏了，需要明确告诉他原因和做法。
     */
    fun everBound(c: Context): Boolean = sp(c).getBoolean(K_EVER_BOUND, false)
    fun setEverBound(c: Context) = sp(c).edit().putBoolean(K_EVER_BOUND, true).apply()

    /** 持续记录：把运行日志和广告页完整树持续写到文件，供事后排查。正式包默认关。 */
    fun capture(c: Context): Boolean = sp(c).getBoolean(K_CAPTURE, isDevFlavor)
    fun setCapture(c: Context, v: Boolean) = sp(c).edit().putBoolean(K_CAPTURE, v).apply()

    // ------------------------------------------------------------------
    // v1.21.6：液态玻璃与「个性化背景」整体下掉。
    //   glass / glassMotion / bgUri / bgDim 四个开关及其取值函数已删除 ——
    //   背景图本来是给半透明玻璃卡片做底的，卡片改回实心白之后它就没意义了。
    //   旧版本写进 SharedPreferences 的键会自然失效（没人再读），不需要迁移。
    // ------------------------------------------------------------------


    /** 失败时是否弹「这次好像没跳过去」的轻提示。默认开，一天最多 3 次。 */
    fun feedbackHint(c: Context): Boolean = sp(c).getBoolean("feedback_hint", true)

    fun lastHintAt(c: Context): Long = sp(c).getLong("hint_last_at", 0L)

    /** 记一次提示：更新全局时间戳，并把当天计数 +1（跨天自动清零）。 */
    fun markHint(c: Context) {
        val p = sp(c)
        val day = p.getLong("hint_day", 0L)
        val today = System.currentTimeMillis() / 86_400_000L
        val count = if (day == today) p.getInt("hint_count", 0) else 0
        p.edit()
            .putLong("hint_last_at", System.currentTimeMillis())
            .putLong("hint_day", today)
            .putInt("hint_count", count + 1)
            .apply()
    }

    fun hintCountToday(c: Context): Int {
        val p = sp(c)
        val today = System.currentTimeMillis() / 86_400_000L
        return if (p.getLong("hint_day", 0L) == today) p.getInt("hint_count", 0) else 0
    }

    // ------------------------------------------------------------------ 应用黑名单

    fun disabledPkgs(c: Context): Set<String> =
        sp(c).getStringSet(K_DISABLED, emptySet())?.toHashSet() ?: HashSet()

    fun isPkgEnabled(c: Context, pkg: String): Boolean = pkg !in disabledPkgs(c)

    fun setPkgEnabled(c: Context, pkg: String, enabled: Boolean) {
        val set = disabledPkgs(c).toMutableSet()
        if (enabled) set.remove(pkg) else set.add(pkg)
        sp(c).edit().putStringSet(K_DISABLED, set).apply()
    }

    // ------------------------------------------------------------------ 自更新（联网版）

    /** 用户点过「忽略此版本」的 versionCode，0 表示没忽略过。 */
    fun updateIgnoredCode(c: Context): Int = sp(c).getInt("update_ignored_code", 0)

    fun setUpdateIgnoredCode(c: Context, code: Int) =
        sp(c).edit().putInt("update_ignored_code", code).apply()

    /** 「仅在 WiFi 下下载」：默认开，流量下载 3MB 的包不打招呼不合适。 */
    fun updateWifiOnly(c: Context): Boolean = sp(c).getBoolean("update_wifi_only", true)

    fun setUpdateWifiOnly(c: Context, v: Boolean) =
        sp(c).edit().putBoolean("update_wifi_only", v).apply()

    /** 上次成功查到新版本的时间（毫秒），0 表示没查过。 */
    fun updateLastCheckAt(c: Context): Long = sp(c).getLong("update_last_check", 0L)

    fun setUpdateLastCheckAt(c: Context, at: Long) =
        sp(c).edit().putLong("update_last_check", at).apply()
}


