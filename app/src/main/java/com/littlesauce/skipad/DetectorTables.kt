package com.littlesauce.skipad

import java.util.Locale

/**
 * 开屏广告识别用的「打分素材」（R4 从 Detector.kt 原样搬出，一个字符都没改）。
 *
 * 分三类：
 *   1) 阈值常量（MAX_NODES / BUDGET_MS / HINT_PASS / WEAK_PASS）；
 *   2) 文本规则（STRONG_CN / STRONG_EN / 倒计时正则 / 危险词黑名单）；
 *   3) viewId 词表（整屏广告壳、弱佐证、自证 id、SDK 前缀 + 语义词、通用 id）。
 *
 * 这里是**同包顶层 internal 声明**，所以 Detector 里依旧直接按名字引用，
 * 调用点一行都不用改；将来调阈值/加词表也只动这个文件。
 */
    // ------------------------------------------------------------------ 阈值

    internal const val MAX_NODES = 12000
    /**
     * 遍历深度上限（v1.24.13 R10：60 → 22）。
     *
     * 60 是为了「宁可多走，别漏掉藏在深层的跳过键」定下的，但真机实测（知乎 / 淘宝首页）
     * 超过 22 层的全是列表滚动的包装层：每多一层就多一次跨进程 getBounds/getChild，
     * 换来的候选一个也没有。开屏广告的跳过键实测最深在第 14 层（浮层壳 → 内容 → 行 → 按钮）。
     */
    internal const val MAX_DEPTH = 22
    /**
     * 单次扫描的时间预算。
     *
     * 早期定成 130ms 是因为「无障碍节点访问是跨进程调用，别把主线程占太久」。
     * 真机实测（HyperOS / 1440×3200 / 百度网盘首页）一个节点大约 0.5~2ms，
     * 130ms 只够走 60~200 个节点 —— 树一大就一刀切在预算上，日志里表现为
     * 「节点=42 超时=true 最高分=0」，跳过键在树的后面，永远轮不到被看到。
     * 现在放宽到 320ms（仍远低于 ANR 阈值），并且加上「命中 STRONG 立刻停」。
     */
    internal const val BUDGET_MS = 320L

    /** HINT 级的最低分。 */
    internal const val HINT_PASS = 55

    /** WEAK 级的最低分（比 HINT 更高，因为它天然更不可靠）。 */
    internal const val WEAK_PASS = 70

    // ------------------------------------------------------------------ 文本规则

    /** 精确的跳过文案：命中即认，与位置无关。 */
    internal val STRONG_CN = listOf(
        Regex("^跳过$"),
        Regex("^跳过广告$"),
        Regex("^关闭广告$"),
        Regex("^点击跳过$"),
        Regex("^跳过\\s*\\d+\\s*[sS秒]?$"),
        Regex("^跳过\\s*广告\\s*\\d*\\s*[sS秒]?$"),
        Regex("^跳过\\s*[|｜].*$"),
        Regex("^\\d+\\s*[sS秒]?\\s*[|｜]\\s*跳过.*$"),
        // v1.10.0：各家 SDK 的花式写法
        Regex("^\\d+\\s*[sS秒]\\s*后?\\s*跳过.*$"),          // 3秒后跳过 / 3s后跳过
        Regex("^\\d+\\s*[sS秒]?\\s*跳过.*$"),                 // 3 跳过 / 3s跳过
        Regex("^跳过\\s*[·.、]?\\s*\\d+\\s*[sS秒]?.*$"),      // 跳过·3
        Regex("^点击\\s*跳过.*$"),
        Regex("^跳過$"),
        Regex("^跳過廣告$"),
        Regex("^跳過\\s*\\d+\\s*[sS秒]?$"),
        Regex("^\\d+\\s*[sS秒]\\s*後?\\s*跳過.*$")
    )

    internal val STRONG_EN = listOf(
        Regex("^skip$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*ads?\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*advert(isement)?$", RegexOption.IGNORE_CASE),
        Regex("^\\d+\\s*s\\s*skip$", RegexOption.IGNORE_CASE),
        Regex("^skip\\s*in\\s*\\d+\\s*s?$", RegexOption.IGNORE_CASE)
    )

    /** 弱证据：裸倒计时、纯关闭符号。 */
    internal val RE_COUNTDOWN = Regex("^\\d{1,2}\\s*[sS秒]?$")
    internal val RE_COUNTDOWN_UNIT = Regex("^\\d{1,2}\\s*[sS秒]$")

    // ------------------------------------------------------------------ 常量表

    /** 编译期生成的跳过族词表（小写化后精确查表）。 */
    internal val STRONG_LOWER: Set<String> by lazy {
        com.littlesauce.skipad.rule.RuleTables.SKIP_STRONG
            .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    }

    /** 硬黑名单（小写化）：交易 / 升级 / 评价类文案。词元是包含匹配，命中后必须再过这一道。 */
    internal val DANGER_LOWER: Set<String> by lazy {
        com.littlesauce.skipad.rule.RuleTables.DANGER_SUBSTR
            .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    }

    /** 文案里是否含交易 / 升级 / 评价类字眼。true 表示这个节点不许当跳过键。 */
    internal fun hasDangerWord(text: String): Boolean {
        if (DANGER_LOWER.isEmpty()) return false
        val l = text.lowercase(Locale.ROOT)
        return DANGER_LOWER.any { l.contains(it) }
    }

    internal val NEGATIVE_WORDS = arrayOf(
        "设置", "登录", "注册", "权限", "隐私", "同意", "用户协议", "下载", "安装",
        "打开", "了解", "详情", "立即", "领取", "我知道了", "允许", "取消", "以后再说",
        "立即开通", "购买", "支付", "分享", "收藏", "客服",
        "login", "sign in", "sign up", "privacy", "download", "install", "allow", "deny"
    )

    /** 「整屏广告壳」的 id 特征：广告浮层就挂在这种容器里。 */
    internal val SHELL_IDS = arrayOf(
        "ad_container", "adcontainer", "ad_splash", "splash_container",
        "advertise", "ad_root", "splashad", "welcome_ad"
    ) + com.littlesauce.skipad.rule.RuleTables.AD_CONTAINER_IDS

    /** 弱证据的佐证 id。 */
    internal val WEAK_ID_HINTS = arrayOf(
        "skip", "countdown", "count_down", "timer", "splash", "close_ad", "ad_close",
        "iv_close", "btn_close", "img_close", "close_btn", "ad_close_view"
    )

    /**
     * 「自证」id：这些命名本身就说明它是开屏广告的跳过/关闭控件，命中即算语义证据。
     *
     * 词表来自对真机 APK 资源表的挖掘（aapt2 dump resources），带 SDK 前缀的才放进来：
     *   Kuaishou  ksad_skip_view_skip / ksad_skip_icon
     *   Baidu     tobil_splash_skip_ll / sdm_myoffer_splash_skip
     *   Tencent   ms_skipView / nad_skip_view
     *   其他      ptgSkipLayout / welcome_advertise_close / skip_time / view_skip_button
     */
    internal val CERTAIN_ID_HINTS = arrayOf(
        "ksad_skip", "tobil_splash_skip", "sdm_myoffer_splash_skip", "nad_skip", "ms_skip",
        "ptgskip", "splash_skip", "ad_skip", "skip_ad", "ad_skip_view", "tt_splash_skip",
        "view_skip_button", "welcome_advertise_close", "skip_time", "btskip", "msplashbtjump"
    ) + com.littlesauce.skipad.rule.RuleTables.CERTAIN_IDS

    /**
     * 广告 SDK 的 viewId 前缀（v1.21.4）。
     *
     * 补齐最常见的那几家。之所以按「前缀 + 语义」两条一起判、而不是硬编码一长串 id：
     * 各 SDK 每个版本都会改具体命名（`tt_splash_skip_loop` / `tt_splash_ad_skip_btn` …），
     * 但**前缀是稳定的**；而「skip / close / jump」这些语义词也是稳定的。
     * 两个条件同时满足，误判率极低，又不用跟着 SDK 升级改表。
     *
     * 前缀来源：各家 SDK 的资源命名习惯（穿山甲 tt_/csj_、优量汇 gdt_、
     * 快手 ksad_、百度 tobil_/sdm_、小米 miad_/mimo_、Mintegral、AppLovin 等）。
     */
    internal val SDK_ID_PREFIXES = arrayOf(
        "tt_", "csj_", "pangle_",            // 穿山甲 / Pangle
        "gdt_",                              // 优量汇（腾讯）
        "ksad_", "ks_",                      // 快手
        "tobil_", "sdm_", "bd_",             // 百度
        "miad_", "mimo_", "mi_",             // 小米 / 米盟
        "nad_", "ms_", "ptg_", "btskip",     // 其他常见厂牌
        "mintegral_", "mtg_",                // Mintegral
        "applovin_", "al_",                  // AppLovin
        "ironsource_", "is_",                // ironSource
        "unityads_", "unity_",               // Unity Ads
        "vungle_", "bytedance_", "sigmob_", "kwad_"
    )

    /** 和 SDK 前缀搭配使用的语义词：id 里同时出现才算「自证」。 */
    internal val SDK_SKIP_TOKENS = arrayOf(
        "skip", "close", "jump", "pass", "cancel"
    )

    /** 前缀 + 语义双重命中 → 这个 id 本身就说明它是跳过/关闭控件。 */
    internal fun sdkSkipId(id: String): Boolean {
        if (id.isEmpty()) return false
        // viewIdResourceName 永远是 `包名:id/资源名`，前缀要在最后一段上比，
        // 否则 `com.coolapk.market:id/tt_splash_skip_btn` 这种真实 id 一条都对不上。
        val tail = id.substringAfterLast('/')
        if (tail.isEmpty()) return false
        if (SDK_ID_PREFIXES.none { tail.startsWith(it) }) return false
        return SDK_SKIP_TOKENS.any { tail.contains(it) }
    }

    /**
     * 通用跳过 id：`tv_skip` / `btn_skip` / `jump` 这种每家都可能起名的，
     * 只算「佐证」，仍然要有整页广告判定撑腰——不然银行类应用的引导页
     * 右上角一个 tv_skip 也会被当成广告跳过键（真机踩到过）。
     */
    internal val GENERIC_ID_HINTS = arrayOf(
        "skip", "jump"
    )

    /**
     * 整页上下文危险词（v1.22.0）：出现这些词且页面上没有广告标记，
     * 说明这一屏是升级/会员/安装流程，上面的关闭键不是「跳过广告」。
     *
     * 用来挡这一类真实误判：头条 `dialog_close_button`（升级弹窗）、
     * 起点 `upgrade_dialog_close_btn`、迅雷 `close_btn`（会员已过期）。
     */
    /** 一屏文字节点超过这个数，就不是开屏广告（开屏页通常 3~6 条）。 */
    internal const val CROWDED_TEXT_NODES = 14
    internal val PAGE_DANGER_WORDS = arrayOf(
        "升级", "更新版本", "新版本", "发现新版本", "会员", "过期", "续费", "订阅",
        "安装", "下载", "授权", "登录", "注册", "版本号"
    )

    /**
     * 引导语义（v1.24.9）：`跳过` 开头但后面跟这些词的，是「跳过介绍」这类
     * 新手引导按钮，不是开屏广告的跳过键。
     *
     * 真机事故：2026-12-07 10:45:01，无障碍服务把自家引导页底部整条
     * `id=btnIntroSkip text="跳过介绍"` 当跳过键点了，用户被直接弹出介绍。
     * 这类文字在 isStrongText 里算 STRONG（以「跳过」开头），而 STRONG 是
     * 直接给 100 分并绕过 NEGATIVE_WORDS 的，所以只能在打分前单独否决。
     */
    internal val TUTORIAL_WORDS = arrayOf(
        "介绍", "引导", "教程", "新手", "说明", "须知", "指引", "导览", "演示", "步骤"
    )

    /**
     * 是不是「跳过介绍」这类引导按钮。
     *
     * 只在文本以跳过语义词开头时才看后半段，避免误伤正常广告（有些广告文案
     * 里带「了解详情」，但那不是跳过键的文字）。
     */
    internal fun isTutorialSkip(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        val isSkipHead = t.startsWith("跳过") || t.startsWith("跳過") ||
                t.startsWith("skip", ignoreCase = true)
        if (!isSkipHead) return false
        return TUTORIAL_WORDS.any { t.contains(it) }
    }
