package com.littlesauce.skipad

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 联网版专属的「从 GitHub 更新」。
 *
 * 边界（重要，别扩）：
 *  - 只在 `BuildConfig.HAS_UPDATE == true` 的变体里干活。目前是 online / devOnline 两个公测联网版。
 *    离线版（clean / dev / sell / sellDev / quiet）APK 里没有 INTERNET 权限，这个类就算被编译进去，
 *    连接也会在系统层直接失败；入口按钮按 HAS_UPDATE 隐藏，压根点不到。
 *  - 售卖联网版（sellOnline / sellDevOnline）故意不开：售卖版的产品定义里「更新入口整段隐藏」，
 *    要开的话把 build.gradle.kts 里那两行的 HAS_UPDATE 改成 true 即可，代码不用动。
 *
 * 为什么不用 GitHub Releases API：
 *  - 未认证 60 次/小时/IP，公共 Wi-Fi 下容易被别人用光；
 *  - raw 清单文件没有这个限制，还能挂 jsDelivr 镜像（国内更稳）。
 * APK 本体仍然走 Release 直链（`releases/download/...`），清单里给 URL + sha256。
 *
 * 校验两层：
 *  1) 下载完比对 sha256（防半包、防中间人替换内容）；
 *  2) 安装时 Android 强制签名一致（A08A35DC…），签名不对系统直接拒绝覆盖安装。
 */
object UpdateChecker {

    /** 解析后的版本清单。 */
    data class Info(
        val code: Int,
        val name: String,
        val url: String,
        val sha256: String,
        val notes: String
    )

    private val io: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "update-check").apply { isDaemon = true }
        }
    private val ui = Handler(Looper.getMainLooper())

    /** 当前变体是否具备自更新能力。UI 用它决定入口显示与否。 */
    val enabled: Boolean
        get() = BuildConfig.HAS_UPDATE && BuildConfig.UPDATE_MANIFEST.isNotBlank()

    /**
     * 查一次清单。
     *
     * 回调在主线程。`ok=false` 是「没连上 / 清单坏了」，`ok=true && info==null` 是
     * 「连上了，但没有比当前新的版本（或被用户忽略）」。两者要分开，否则用户点一次
     * 检查更新，分不清是「已是最新」还是「网断了」。
     */
    /**
     * 清单的候选地址，按顺序试。
     *
     * 国内直连 raw.githubusercontent.com 经常被墙，所以除主地址外还有
     * 一条反代（ghproxy.net）和一条 CDN（jsDelivr）。三个都拿不到才算「连不上」。
     * 顺序有讲究：raw 最快且不经过第三方；反代其次；CDN 可能有一段时间的缓存延迟，放最后。
     */
    private val candidates: List<String>
        get() = listOf(
            BuildConfig.UPDATE_MANIFEST,
            BuildConfig.UPDATE_MANIFEST_PROXY,
            BuildConfig.UPDATE_MANIFEST_CDN
        ).filter { it.isNotBlank() }.distinct()

    fun check(ctx: Context, cb: (ok: Boolean, info: Info?) -> Unit) {
        if (!enabled) { cb(true, null); return }
        val app = ctx.applicationContext
        io.execute {
            var info: Info? = null
            for (url in candidates) {
                info = runCatching { fetchManifest(url) }.getOrNull()
                if (info != null) break
            }
            val cur = BuildConfig.VERSION_CODE
            val ignored = Prefs.updateIgnoredCode(app)
            val out = info?.takeIf { it.code > cur && it.code != ignored }
            if (info != null) Prefs.setUpdateLastCheckAt(app, System.currentTimeMillis())
            ui.post { cb(info != null, out) }
        }
    }

    private fun fetchManifest(url: String): Info {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
            requestMethod = "GET"
            // raw.githubusercontent 会按 UA 做缓存分层，给个明确 UA 免得拿到空响应
            setRequestProperty("User-Agent", "TiaoTiao/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(text)
            return Info(
                code = o.getInt("versionCode"),
                name = o.getString("versionName"),
                url = o.getString("url"),
                sha256 = o.getString("sha256").lowercase(),
                notes = o.optString("notes", "")
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 下载到 `getExternalFilesDir("updates")`。
     *
     * 不用 cacheDir：系统清缓存可能把下到一半的包删掉，安装时会报「解析包出错」。
     * 下载完做 sha256 校验，对不上就当失败（返回 null），让用户重试而不是装个坏包。
     */
    fun download(ctx: Context, info: Info, cb: (File?) -> Unit) {
        val app = ctx.applicationContext
        if (Prefs.updateWifiOnly(app) && !onWifi(app)) {
            ui.post {
                Toast.makeText(app, "已设置仅在 WiFi 下下载更新", Toast.LENGTH_SHORT).show()
                cb(null)
            }
            return
        }
        io.execute {
            val dir = File(app.getExternalFilesDir(null), "updates").apply { mkdirs() }
            val target = File(dir, "tiaotiao-${info.name}.apk")
            val part = File(dir, "tiaotiao-${info.name}.apk.part")
            val ok = runCatching {
                part.delete()
                // Release 资产同样可能被墙：直链拿不到就过一次反代（只换下载地址，sha256 仍按清单核对，
                // 所以镜像作弊也换不掉内容）。
                var done = false
                for (u in listOf(info.url, "https://ghproxy.net/${info.url}").distinct()) {
                    val one = runCatching {
                        (URL(u).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 10000
                            readTimeout = 20000
                            setRequestProperty("User-Agent", "TiaoTiao/${BuildConfig.VERSION_NAME}")
                            instanceFollowRedirects = true
                        }.let { c ->
                            try {
                                if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
                                c.inputStream.use { i -> part.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
                            } finally {
                                c.disconnect()
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (one && part.length() > 0) { done = true; break }
                    part.delete()
                }
                done && sha256(part) == info.sha256
            }.getOrDefault(false)

            if (ok) {
                target.delete()
                part.renameTo(target)
                ui.post { cb(target) }
            } else {
                part.delete()
                ui.post {
                    Toast.makeText(app, "更新包校验失败，请稍后重试", Toast.LENGTH_SHORT).show()
                    cb(null)
                }
            }
        }
    }

    /**
     * 拉起系统安装器。
     *
     * 两件事必须先做：
     *  1) `canRequestPackageInstalls()` 为 false 时跳「未知来源」授权页（Android 8+ 必须）；
     *  2) 用 FileProvider 把 file:// 换成 content://（targetSdk 24+ 直接给 file:// 会抛
     *     FileUriExposedException，很多人卡在这一步）。
     * MIUI 上即使这两步都做了，安装器仍会弹「继续安装」——那是 ROM 的确认，代码绕不过。
     */
    fun install(ctx: Context, apk: File) {
        val app = ctx.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            runCatching {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            Toast.makeText(app, "请先允许「安装未知应用」，再回来点更新", Toast.LENGTH_LONG).show()
            return
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            Toast.makeText(app, "打不开安装器：${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun onWifi(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
        @Suppress("DEPRECATION")
        return cm.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI
    }
}
