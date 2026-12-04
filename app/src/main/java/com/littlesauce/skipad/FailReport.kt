package com.littlesauce.skipad

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 失败上报与规则同步（v1.13.0，默认关闭）。
 *
 * 设计前提：**不联网是默认状态**。只有用户自己在设置里填了服务器地址、并打开
 * 「失败自动上报」，这个模块才会碰网络；否则所有代码路径都是空转。
 *
 * 流程：
 *   1. 识别失败时（广告页没认出 / 点了没反应 / 盲点 3 发都没消失），
 *      把「机型 + 目标应用 + 失败类型 + 最佳候选 + 当时的无障碍树」打成一条 JSON，
 *      落到 filesDir/reports/ 队列里（最多 50 条，超了丢最旧的）。
 *   2. 后台单个线程 POST 到用户配置的地址，成功即删除队列文件；失败保留，下次再传。
 *   3. 顺带 GET 一份 rules.json（规则包）：按包名补充「可信 id / 文案 / 锚点」，
 *      让下一次遇到同样形态能直接命中——这就是「自动优化」里能自动的那一半。
 *
 * 另一半自动优化在本地：智能盲点会记住每个应用第几发锚点有效（BlindMemory），
 * 下次从这个锚点开始试，不需要联网。
 */
object FailReport {

    private const val DIR = "reports"
    private const val MAX_QUEUE = 50

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "skipad-report").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    // ------------------------------------------------------------------ 入队

    /**
     * 记录一次失败。`tree` 传空表示只上报规则信息，不带页面结构。
     */
    fun enqueue(
        c: Context,
        pkg: String,
        type: String,
        reason: String,
        scanNote: String,
        bestLabel: String,
        bestId: String,
        bestScore: Int,
        bestTier: String,
        tree: String?,
        profile: DeviceProfile.Profile?
    ) {
        if (!Prefs.report(c)) return
        runCatching {
            val dir = File(c.filesDir, DIR).apply { mkdirs() }
            prune(dir)

            val o = JSONObject()
            o.put("schema", 2)
            o.put("app", BuildConfigCompat.versionName(c))
            o.put("at", System.currentTimeMillis())
            o.put("atText", timeFmt.format(Date()))

            o.put("device", JSONObject().apply {
                put("brand", profile?.brand ?: Build.BRAND)
                put("model", profile?.model ?: Build.MODEL)
                put("sdk", profile?.sdk ?: Build.VERSION.SDK_INT)
                put("w", profile?.screenW ?: 0)
                put("h", profile?.screenH ?: 0)
                put("dpi", profile?.densityDpi ?: 0)
                put("topInset", profile?.topInset ?: 0)
                put("navInset", profile?.bottomInset ?: 0)
                put("navMode", profile?.navigationMode ?: -1)
                put("known", profile?.knownName ?: "")
            })

            o.put("target", JSONObject().apply {
                put("pkg", pkg)
            })

            o.put("failure", JSONObject().apply {
                put("type", type)
                put("reason", reason)
                put("scan", scanNote)
                put("bestLabel", bestLabel)
                put("bestId", bestId)
                put("bestScore", bestScore)
                put("bestTier", bestTier)
            })

            if (!tree.isNullOrEmpty()) o.put("tree", tree.take(80_000))

            val name = "${System.currentTimeMillis()}_${pkg.replace('/', '_')}.json"
            File(dir, name).writeText(o.toString())
            DebugLog.add("RPT", "失败已留证 $type → $name")
//? 上传触发由调用方决定，避免频繁建连
        }
    }

    /** 队列里有几条。 */
    fun pending(c: Context): Int = runCatching {
        File(c.filesDir, DIR).listFiles()?.size ?: 0
    }.getOrDefault(0)

    // ------------------------------------------------------------------ 上传

    /** 把队列里的报告全部 POST 出去；返回 "成功/总数"。没有配置地址时直接返回。 */
    fun flush(c: Context): String {
        if (!Prefs.report(c)) return "未开启失败上报"
        val base = Prefs.reportUrl(c).trim()
        if (base.isEmpty()) return "没有配置服务器地址"

        val dir = File(c.filesDir, DIR)
        val files = dir.listFiles()?.sortedBy { it.name } ?: return "队列为空"
        if (files.isEmpty()) return "队列为空"

        var ok = 0
        for (f in files) {
            val body = runCatching { f.readText() }.getOrNull() ?: continue
            if (post("$base/report", body, Prefs.reportToken(c))) {
                f.delete()
                ok++
            } else {
                break     // 连不上就别硬刷，留到下次
            }
        }
        DebugLog.add("RPT", "上传完成 $ok/${files.size}")
        return "上传完成 $ok/${files.size}"
    }

    private fun post(url: String, body: String, token: String): Boolean = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (token.isNotEmpty()) setRequestProperty("X-Token", token)
        }
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) DebugLog.add("RPT", "POST $url -> HTTP $code")
        code in 200..299
    }.onFailure { DebugLog.add("RPT", "POST 失败 $url：${it.javaClass.simpleName} ${it.message}") }
        .getOrDefault(false)

    // ------------------------------------------------------------------ 规则包

    /**
     * 拉取并应用规则包。返回可读结果。
     * 规则包格式：
     * {
     *   "version": 3,
     *   "packages": {
     *     "com.xunlei.downloadprovider": {
     *       "ids": ["xunlei_splash_skip"],
     *       "labels": ["跳过 5"],
     *       "anchors": [[0.9, 0.08], [0.92, 0.13]]
     *     }
     *   }
     * }
     */
    fun syncRules(c: Context): String {
        if (!Prefs.report(c)) return "未开启失败上报"
        val base = Prefs.reportUrl(c).trim()
        if (base.isEmpty()) return "没有配置服务器地址"

        val body = get("$base/rules", Prefs.reportToken(c)) ?: return "拉取规则失败"
        val applied = runCatching { RuleBook.apply(c, body) }.getOrElse { -1 }
        return if (applied >= 0) "规则已更新：$applied 个应用" else "规则解析失败"
    }

    private fun get(url: String, token: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 8000
            if (token.isNotEmpty()) setRequestProperty("X-Token", token)
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        text
    }.onFailure { DebugLog.add("RULE", "GET $url 失败：${it.javaClass.simpleName} ${it.message}") }
        .getOrNull()

    // ------------------------------------------------------------------ 工具

    private fun prune(dir: File) {
        val files = dir.listFiles()?.sortedBy { it.name } ?: return
        if (files.size < MAX_QUEUE) return
        files.take(files.size - MAX_QUEUE + 1).forEach { it.delete() }
    }

    /** 供 UI 显示队列概要。 */
    fun summary(c: Context): String {
        val n = pending(c)
        val rules = RuleBook.count(c)
        return buildString {
            append("待上传失败报告：").append(n).append(" 条\n")
            append("已应用规则：").append(rules).append(" 个应用\n")
            append("服务器：").append(Prefs.reportUrl(c).ifEmpty { "未配置" })
        }
    }

    /** 清空队列。 */
    fun clear(c: Context) {
        File(c.filesDir, DIR).listFiles()?.forEach { it.delete() }
    }
}

/** 版本号读取（BuildConfig 在各 flavor 下都存在）。 */
object BuildConfigCompat {
    fun versionName(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    }.getOrDefault("")
}

/**
 * 规则包（服务端下发 + 本地缓存）。
 *
 * 只做两件事：给某个包补充「可信 viewId / 可信文案」，以及覆盖盲点锚点顺序。
 * 解析失败就当作没有，不影响本地规则。
 */
object RuleBook {

    private const val FILE = "rules.json"

    data class Pack(
        val ids: List<String> = emptyList(),
        val labels: List<String> = emptyList(),
        val anchors: List<FloatArray> = emptyList()
    )

    @Volatile
    private var loaded = false
    private val packs = HashMap<String, Pack>()
    private var version = 0

    fun apply(c: Context, json: String): Int {
        val root = JSONObject(json)
        version = root.optInt("version", 0)
        val pkgs = root.optJSONObject("packages") ?: JSONObject()
        packs.clear()
        var count = 0
        for (key in pkgs.keys()) {
            val o = pkgs.optJSONObject(key) ?: continue
            val ids = o.optJSONArray("ids").toStringList()
            val labels = o.optJSONArray("labels").toStringList()
            val anchors = ArrayList<FloatArray>()
            o.optJSONArray("anchors")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: continue
                    if (pair.length() >= 2) {
                        anchors.add(floatArrayOf(pair.optDouble(0).toFloat(), pair.optDouble(1).toFloat()))
                    }
                }
            }
            packs[key] = Pack(ids, labels, anchors)
            count++
        }
        File(c.filesDir, FILE).writeText(json)
        loaded = true
        DebugLog.add("RULE", "规则包 v$version 已应用，$count 个应用")
        return count
    }

    fun count(c: Context): Int {
        ensureLoaded(c)
        return packs.size
    }

    fun forPkg(c: Context, pkg: String): Pack? {
        ensureLoaded(c)
        return packs[pkg]
    }

    private fun ensureLoaded(c: Context) {
        if (loaded) return
        loaded = true
        val f = File(c.filesDir, FILE)
        if (!f.exists()) return
        runCatching {
            val root = JSONObject(f.readText())
            version = root.optInt("version", 0)
            val pkgs = root.optJSONObject("packages") ?: return
            for (key in pkgs.keys()) {
                val o = pkgs.optJSONObject(key) ?: continue
                packs[key] = Pack(
                    o.optJSONArray("ids").toStringList(),
                    o.optJSONArray("labels").toStringList(),
                    emptyList()
                )
            }
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) optString(i).takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out
    }
}
