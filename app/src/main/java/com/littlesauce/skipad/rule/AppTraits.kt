package com.littlesauce.skipad.rule

/**
 * 每个应用自己的「跳过键长什么样」（**由 tools_compile/traits_build.py 生成，不要手改**）
 *
 * 数据来源：GKD 的 610 个应用规则里有 36 个写了开屏跳过/广告关闭的选择器，
 * 那些选择器都是维护者对着真机快照写的，里面的 id 和文案就是那个应用的事实。
 *
 * 用途：Detector 把「通用 id 证据」升级为「该应用专属证据」——
 * 通用证据还要求整页被判成广告页，专属证据可以脱离整页判定（位置/体量门槛不变）。
 * 这条路径专门救「开屏广告页上没有「广告」两个字」的那类应用。
 */
object AppTraits {

    /** 应用数：37 */
    const val APP_COUNT = 37

    /** 包名 → 该应用开屏跳过键的 id 尾巴（小写，不含 `包名:id/` 前缀） */
    private val IDS: Map<String, Set<String>> = mapOf(
        // 百度网盘：开屏走穿山甲，跳过键 id 是 tt_splash_skip_btn；
        // 部分版本换成快手联盟的圆环跳过。两者都实测出现过。
        "com.baidu.netdisk" to setOf("tt_splash_skip_btn", "ksad_splash_circle_skip_view"),
        "cn.lezhi.speedtest" to setOf("tt_splash_skip_btn"),
        "cn.soulapp.android" to setOf("c_ad_skip_view_btn"),
        "com.UCMobile" to setOf("tt_splash_skip_btn"),
        "com.baidu.tieba" to setOf("tt_splash_skip_btn"),
        "com.byfen.market" to setOf("tt_splash_skip_btn"),
        "com.coolapk.market" to setOf("tt_splash_skip_btn"),
        "com.diershoubing.erbing" to setOf("tt_splash_skip_btn"),
        "com.dongqiudi.news" to setOf("tt_splash_skip_btn", "ad_skip_time"),
        "com.google.android.youtube" to setOf("skip_ad_button_text", "modern_skip_ad_text"),
        "com.huawei.browser" to setOf("/hiad_skip_text"),
        "com.huawei.health" to setOf("hiad_skip_text"),
        "com.huawei.himovie" to setOf("hiad_skip_text"),
        "com.huawei.music" to setOf("hiad_skip_text"),
        "com.ksf.yyx" to setOf("ksad_splash_circle_skip_view"),
        "com.lptiyu.tanke" to setOf("ksad_splash_circle_skip_left_view", "skip_parent_view"),
        "com.mfcloudcalculate.networkdisk" to setOf("tt_splash_skip_btn"),
        "com.miui.player" to setOf("tme_ad_skip_button"),
        "com.netease.cloudmusic" to setOf("skipbannerad"),
        "com.netease.mail" to setOf("tt_splash_skip_btn"),
        "com.netease.mobimail" to setOf("tt_splash_skip_btn", "ad_skip"),
        "com.realtech.xiaocan" to setOf("tt_splash_skip_btn"),
        "com.waimaiii.waimaiii" to setOf("tt_splash_skip_btn"),
        "com.xunlei.downloadprovider" to setOf("ad_ima_skip"),
        "info.muge.appshare" to setOf("tt_splash_skip_btn"),
        "moc.nauxuoyoaixoaix.www" to setOf("tt_splash_skip_btn"),
        "net.csdn.csdnplus" to setOf("tt_splash_skip_btn"),
    )

    /** 包名 → 该应用常见的跳过文案（太通用的「关闭」「跳过」已剔除） */
    private val TEXTS: Map<String, Set<String>> = mapOf(
        "cn.wps.moffice_eng" to setOf("关闭当前广告"),
        "com.buyanchuantong.buyanshufa" to setOf("点击跳过"),
        "com.dragon.read" to setOf("关闭此条广告"),
        "com.huawei.music" to setOf("直接关闭"),
        "com.netease.cloudmusic" to setOf("跳过广告"),
        "com.qiyi.video" to setOf("关闭广告"),
        "com.sina.oasis" to setOf("关闭此广告"),
        "com.tencent.mm" to setOf("关闭该广告", "直接关闭", "關閉此廣告", "关闭此广告"),
        "com.tencent.mobileqq" to setOf("关闭此条广告"),
        "com.tencent.qqlive" to setOf("关闭广告", "跳过广告"),
        "com.unionpay" to setOf("关闭广告"),
        "com.ximalaya.ting.android" to setOf("关闭当前广告"),
    )

    /** 这个 id 在**这个应用**里是不是已知的跳过键。 */
    fun idTrusted(pkg: String?, id: String?): Boolean {
        if (pkg.isNullOrEmpty() || id.isNullOrEmpty()) return false
        val set = IDS[pkg] ?: return false
        val tail = if (id.contains(":id/")) id.substringAfter(":id/") else id
        return set.contains(tail.lowercase())
    }

    /** 这句文案在**这个应用**里是不是已知的跳过文案。 */
    fun textTrusted(pkg: String?, text: String?): Boolean {
        if (pkg.isNullOrEmpty() || text.isNullOrEmpty()) return false
        val set = TEXTS[pkg] ?: return false
        return set.contains(text.trim())
    }

    /** 某个应用的全部已知跳过键 id（给识别库页面展示用，不含 inference 逻辑）。 */
    fun idsOf(pkg: String): List<String> = (IDS[pkg] ?: emptySet()).sorted()

    /** 某个应用的全部已知跳过文案。 */
    fun textsOf(pkg: String): List<String> = (TEXTS[pkg] ?: emptySet()).sorted()

    /** 全部有 id 特征的应用数（与 APPS 的条目数口径可能差几条，按真实 map 算）。 */
    val idAppCount: Int get() = IDS.size


    /** 有专属特征的应用清单（包名 → 该应用的条目数），给 UI 展示用。 */
    val APPS: List<Pair<String, Int>> = listOf(
        "cn.lezhi.speedtest" to 1,
        "cn.soulapp.android" to 1,
        "cn.wps.moffice_eng" to 1,
        "com.UCMobile" to 1,
        "com.baidu.tieba" to 1,
        "com.buyanchuantong.buyanshufa" to 1,
        "com.byfen.market" to 1,
        "com.coolapk.market" to 1,
        "com.diershoubing.erbing" to 1,
        "com.dongqiudi.news" to 2,
        "com.dragon.read" to 1,
        "com.google.android.youtube" to 2,
        "com.huawei.browser" to 1,
        "com.huawei.health" to 1,
        "com.huawei.himovie" to 1,
        "com.huawei.music" to 2,
        "com.ksf.yyx" to 1,
        "com.lptiyu.tanke" to 2,
        "com.mfcloudcalculate.networkdisk" to 1,
        "com.miui.player" to 1,
        "com.netease.cloudmusic" to 2,
        "com.netease.mail" to 1,
        "com.netease.mobimail" to 2,
        "com.qiyi.video" to 1,
        "com.realtech.xiaocan" to 1,
        "com.sina.oasis" to 1,
        "com.tencent.mm" to 4,
        "com.tencent.mobileqq" to 1,
        "com.tencent.qqlive" to 2,
        "com.unionpay" to 1,
        "com.waimaiii.waimaiii" to 1,
        "com.ximalaya.ting.android" to 1,
        "com.xunlei.downloadprovider" to 1,
        "info.muge.appshare" to 1,
        "moc.nauxuoyoaixoaix.www" to 1,
        "net.csdn.csdnplus" to 1,
    )

    /** 这个应用有没有专属特征（没有就走通用词表）。 */
    fun has(pkg: String?): Boolean =
        !pkg.isNullOrEmpty() && (IDS.containsKey(pkg) || TEXTS.containsKey(pkg))
}
