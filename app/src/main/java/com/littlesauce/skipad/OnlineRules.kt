package com.littlesauce.skipad

import android.content.Context
import android.content.SharedPreferences
import com.littlesauce.skipad.rule.RuleTables
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 在线规则同步（只有 online 版会用；离线版 BuildConfig.ONLINE = false，整段不生效）。
 *
 * 它到底是什么，说清楚：
 *
 *  这不是端侧 AI 推理，也不是「模型自己学会跳广告」。它是把 GKD 社区订阅
 *  （一份公开的、人工维护的规则库，纯文本 JSON5）下载下来，抽出里面的
 *  「跳过 / 关闭」文案与关闭键资源名，与安装包里编译好的词表做差集，
 *  把多出来的那部分作为**额外的弱证据层**参与判定。
 *
 *  换句话说：联网带来的增量是「别人整理好的词条」，不是「智能」。
 *  界面上的措辞也照这个写，不做成「AI 自动进化」那种说法。
 *
 * 为什么是弱证据层（权重 50）：
 *
 *  订阅里的词条没有经过本项目的负样本测试，直接当强证据用会拉高误点率。
 *  所以它必须同时满足「小控件 + 屏幕四角 + 当前页面不是系统流程页」，
 *  并且权重低于应用专属特征（52）和用户自定义规则（54）。
 */
object OnlineRules {

    private const val SP = "online_rules"
    private const val K_TEXT = "texts"
    private const val K_ID = "ids"
    private const val K_AT = "synced_at"
    private const val K_URL = "url"
    private const val K_SRC = "source"

    /** 单次下载上限：订阅 dist 一般 1~2MB，4MB 足够，避免被超大响应拖死。 */
    private const val MAX_BYTES = 4 * 1024 * 1024

    private const val TIMEOUT_MS = 15_000

    /** 默认订阅源：GKD 官方 + 两个常见第三方。任一成功即可。 */
    val DEFAULT_SOURCES: List<Pair<String, String>> = listOf(
        "GKD 官方订阅" to
                "https://raw.githubusercontent.com/gkd-kit/subscription/main/dist/gkd.json5",
        "Lin-arm 订阅" to
                "https://raw.githubusercontent.com/Lin-arm/GKD_subscription/main/dist/gkd.json5",
        "362115815 订阅" to
                "https://raw.githubusercontent.com/362115815/GKD_subscription/main/dist/gkd.json5"
    )

    /**
     * 允许访问的域名白名单（v1.22.1 加固）。
     *
     * 只列「公开规则仓库」的静态文件域名。加一个域名等于加一条潜在外传通道，
     * 所以这张表要能一眼看完、并且每个都说得清为什么在。
     * - raw.githubusercontent.com：GKD 系订阅的唯一官方 raw 域名
     * - cdn.jsdelivr.net：GitHub raw 在国内经常连不上时的通用镜像
     */
    private val ALLOWED_HOSTS = setOf(
        "raw.githubusercontent.com",
        "cdn.jsdelivr.net"
    )

    @Volatile private var texts: Set<String> = emptySet()

    @Volatile private var ids: Set<String> = emptySet()

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(SP, Context.MODE_PRIVATE)

    fun init(c: Context) {
        val p = sp(c)
        texts = (p.getString(K_TEXT, "") ?: "").split('\n').filter { it.isNotBlank() }.toSet()
        ids = (p.getString(K_ID, "") ?: "").split('\n').filter { it.isNotBlank() }.toSet()
    }

    val textCount: Int get() = texts.size

    val idCount: Int get() = ids.size

    fun sourceName(c: Context): String = sp(c).getString(K_SRC, "") ?: ""

    fun url(c: Context): String = sp(c).getString(K_URL, "") ?: ""

    fun lastSync(c: Context): Long = sp(c).getLong(K_AT, 0L)

    fun lastSyncText(c: Context): String {
        val at = lastSync(c)
        if (at <= 0L) return "还没有同步过"
        return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(at))
    }

    /**
     * 在线规则命中判定。
     *
     * @return 命中说明（给日志/诊断看），没命中返回 null
     */
    fun hit(text: String, id: String): String? {
        if (texts.isEmpty() && ids.isEmpty()) return null
        val t = text.trim()
        if (t.isNotEmpty() && t.length <= 24 && texts.contains(t)) return "在线文案「$t」"
        if (id.isNotEmpty()) {
            val tail = id.substringAfterLast('/').lowercase(Locale.ROOT)
            if (tail.length >= 5 && ids.any { tail.endsWith(it) }) return "在线 id $tail"
        }
        return null
    }

    fun clear(c: Context) {
        sp(c).edit().clear().apply()
        texts = emptySet()
        ids = emptySet()
    }

    // ------------------------------------------------------------------ 同步

    data class SyncResult(
        val ok: Boolean,
        val source: String,
        val newTexts: Int,
        val newIds: Int,
        val totalTexts: Int,
        val totalIds: Int,
        val msg: String
    )

    /**
     * 同步一个订阅源。**阻塞调用**，必须放在工作线程里。
     *
     * 解析口径与 tools_compile/diff_subs.py 完全一致：GKD 订阅的节点文案不在
     * JSON 的 text 键上，而是包在 matches 选择器字符串里（`TextView[text="跳过"]`）。
     */
    fun sync(c: Context, url: String): SyncResult {
        if (url.isBlank()) return SyncResult(false, "", 0, 0, 0, 0, "订阅地址是空的")
        // v1.22.1 加固：只允许 HTTPS，且只能打到白名单域名。
        // 联网版最容易被做手脚的地方就是「订阅地址被换掉」——
        // 一旦能指向任意主机，就等于给了这个应用一个上传通道。
        // 这里在发请求**之前**就拦掉，非法地址连连接都不会建立。
        val host = runCatching { java.net.URL(url).let { it.protocol to it.host } }.getOrNull()
            ?: return SyncResult(false, url, 0, 0, 0, 0, "订阅地址格式不对")
        if (host.first != "https") {
            return SyncResult(false, url, 0, 0, 0, 0, "只接受 HTTPS 地址（当前是 ${host.first}）")
        }
        if (host.second !in ALLOWED_HOSTS) {
            return SyncResult(false, url, 0, 0, 0, 0, "这个域名不在白名单里：${host.second}")
        }
        val body = runCatching { httpGet(url) }.getOrElse {
            return SyncResult(false, url, 0, 0, 0, 0, "下载失败：${it.message ?: "网络不可用"}")
        }
        if (body.isBlank()) return SyncResult(false, url, 0, 0, 0, 0, "订阅内容为空")

        val newTexts = LinkedHashSet<String>()
        val newIds = LinkedHashSet<String>()

        TEXT_RE.findAll(body).forEach { m ->
            val v = m.groupValues[1].trim()
            if (v.length in 1..24 && looksLikeSkipWord(v)) newTexts.add(v)
        }
        ID_RE.findAll(body).forEach { m ->
            val v = m.groupValues[1].trim().lowercase(Locale.ROOT)
            // 只收「看得出用途」的资源名，短通用词一律不要（会和主界面的关闭钮撞）
            if (v.length >= 5 && ID_KEEP.containsMatchIn(v)) newIds.add(v)
        }

        if (newTexts.isEmpty() && newIds.isEmpty()) {
            return SyncResult(false, url, 0, 0, 0, 0, "这个源里没抽到可用的跳过词条")
        }

        // 与安装包里已经编译好的词表做差集：只留新增的，界面才说得清「同步多了什么」
        val knownTexts = HashSet<String>(512)
        knownTexts.addAll(RuleTables.SKIP_STRONG)
        knownTexts.addAll(RuleTables.SOFT_CLOSE_WORDS)
        knownTexts.addAll(RuleTables.ACTION_WORDS)
        knownTexts.addAll(RuleTables.SKIP_GENERIC)
        knownTexts.addAll(RuleTables.SKIP_TOKENS)
        val danger = RuleTables.DANGER_SUBSTR

        val freshTexts = newTexts.filter { t ->
            knownTexts.none { it.equals(t, ignoreCase = true) } &&
                    danger.none { t.contains(it) }
        }.toSet()

        val freshIds = newIds.filter { id ->
            RuleTables.CLOSE_IDS.none { id.endsWith(it) }
        }.toSet()

        sp(c).edit()
            .putString(K_TEXT, freshTexts.joinToString("\n"))
            .putString(K_ID, freshIds.joinToString("\n"))
            .putLong(K_AT, System.currentTimeMillis())
            .putString(K_URL, url)
            .putString(K_SRC, DEFAULT_SOURCES.firstOrNull { it.second == url }?.first ?: "自定义源")
            .apply()

        texts = freshTexts
        ids = freshIds

        return SyncResult(
            ok = true,
            source = sourceName(c),
            newTexts = freshTexts.size,
            newIds = freshIds.size,
            totalTexts = newTexts.size,
            totalIds = newIds.size,
            msg = "同步完成"
        )
    }

    // ------------------------------------------------------------------ 解析

    /** `text="跳过"` / `text^="跳过"` / `text$="广告"` / `text*="跳过"` / `text!="×"` */
    private val TEXT_RE = Regex("""text\s*(?:\^=|\$=|\*=|!=|=)\s*["'`]([^"'`]{1,24})["'`]""")

    /** `id="xx:xx/skip_btn"` 之类的完整值。 */
    private val ID_RE = Regex("""id\s*(?:\^=|\$=|\*=|!=|=)\s*["'`]([^"'`]{1,80})["'`]""")

    /** 关闭类资源名必须含这些词根之一。 */
    private val ID_KEEP = Regex("skip|close|jump|pass|cancel|dismiss", RegexOption.IGNORE_CASE)

    /** 只认「跳过 / 关闭」相关的文案，避免把整本设置文案拖进来。 */
    private val SKIP_HINT = Regex("跳过|跳過|关闭|關閉|skip|close", RegexOption.IGNORE_CASE)

    /** 明显不是按钮的东西：带疑问句、系统开关、权限名称。 */
    private val TEXT_BLOCK = Regex(
        "？|\\?|设置|权限|授权|登录|注册|系统|DNS|蓝牙|定位|电池|通知|升级|更新|安装|下载|版本|会员|支付|购买|开通|续费",
        RegexOption.IGNORE_CASE
    )

    private fun looksLikeSkipWord(v: String): Boolean {
        if (v.isEmpty()) return false
        if (!SKIP_HINT.containsMatchIn(v)) return false
        if (TEXT_BLOCK.containsMatchIn(v)) return false
        // 组名常见写法：「点击关闭-点击不感兴趣」「自动关闭广告」——不是按钮文案
        if (v.contains("点击") || v.contains("自动") || v.contains("-") && v.length > 10) return false
        return true
    }

    private fun httpGet(u: String): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(u).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SkipAd-Android/online-rules")
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val input = conn.inputStream
            val out = ByteArrayOutputStream(64 * 1024)
            val buf = ByteArray(16 * 1024)
            var total = 0
            input.use {
                while (true) {
                    val n = it.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) throw IllegalStateException("订阅文件超过 4MB")
                    out.write(buf, 0, n)
                }
            }
            return out.toString("UTF-8")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
