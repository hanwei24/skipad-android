package com.littlesauce.skipad

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.Debug
import java.security.MessageDigest
import java.util.Locale

/**
 * 防二次打包 / 防篡改 / 防调试。
 *
 * 先说清楚能防到什么程度，免得造成错觉：
 *
 *   **没有任何本地校验是「不可破解」的。** 装了 root、会改 smali 的人，理论上能
 *   把所有校验逐个 patch 掉。这里的目标是**把成本抬高 + 把后果摆明**：
 *
 *   1. 二次打包必然要重签 → 签名指纹对不上 → 服务直接拒绝对屏幕做任何操作。
 *      攻击者想让它继续工作，就必须改代码；改了就要重签；重签指纹又变。
 *      这是一个必须被打破的环。
 *   2. 校验分布在**四个地方**（界面 / 服务连接 / 每一拍的空闲抽查 / 点击闸门），
 *      只 patch 一处不够用。
 *   3. 校验结果是**功能开关**，不是提示：非官方版本不会点任何东西。
 *   4. 界面上把签名指纹**展示给用户**，让用户自己也能核对 —— 这比任何代码都可靠。
 *
 * 能防住的：改包加广告/加弹窗/加扣费代码后重新分发（最常见的那种）。
 * 防不住的：拿到你的 keystore 的人（所以 keystore 必须单独备份、绝不外传）。
 */
object Integrity {

    /** 官方证书 SHA-256（构建时由 build.gradle.kts 注入，取自 keystore/skipad-release.jks）。 */
    private val OFFICIAL_SHA256 = BuildConfig.OFFICIAL_CERT_SHA256.lowercase(Locale.ROOT)
    private val OFFICIAL_SHA1 = BuildConfig.OFFICIAL_CERT_SHA1.lowercase(Locale.ROOT)

    /** 校验结果的缓存：签名不会中途变，算一次就够；但「调试/注入」这类会变，单独复查。 */
    @Volatile
    private var cachedSignatureOk: Boolean? = null

    data class Verdict(
        /** 签名是不是官方的。 */
        val official: Boolean,
        /** 给用户看的短指纹（前 8 位大写）。 */
        val fingerprint: String,
        /** 不通过的原因，通过了就是空串。 */
        val reason: String,
        /** 当前进程疑似被调试 / 注入。 */
        val suspicious: Boolean,
        /** 本次安装的完整 SHA-256（64 位小写）；读不到签名时是空串。 */
        val sha256: String = ""
    ) {
        /** 最终裁决：只有官方签名才允许真正干活。 */
        val trusted: Boolean get() = official
    }

    // ------------------------------------------------------------------ 签名校验

    /**
     * 读当前安装包的签名证书摘要，和构建时注入的期望值逐字比对。
     *
     * 为什么用证书摘要而不是 APK 文件哈希：证书在「重签」时必然改变，
     * 而 APK 文件哈希每次发版都变，没法硬编码。
     */
    private fun signatureDigests(ctx: Context): Pair<String, String>? = runCatching {
        val pm = ctx.packageManager
        val pkg = ctx.packageName
        val sigs: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo
                ?: return@runCatching null
            // 有多条签名历史（比如换过 key）时，当前生效的是 apkContentsSigners；
            // 这里只认「这一版 APK 实际用于签名的证书」。
            if (signing.hasMultipleSigners()) signing.apkContentsSigners
            else signing.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures ?: return@runCatching null
        }
        if (sigs.isEmpty()) return@runCatching null
        // 多签名的情况全部要匹配（正常只有一个）
        var sha256 = ""
        var sha1 = ""
        for (s in sigs) {
            val md256 = MessageDigest.getInstance("SHA-256")
            val d256 = md256.digest(s.toByteArray()).toHex()
            val md1 = MessageDigest.getInstance("SHA-1")
            val d1 = md1.digest(s.toByteArray()).toHex()
            if (sha256.isEmpty()) {
                sha256 = d256
                sha1 = d1
            } else if (d256 != sha256) {
                // 出现第二个不同证书 → 直接判不通过
                return@runCatching "multiple" to "multiple"
            }
        }
        sha256 to sha1
    }.getOrNull()

    /** 只用签名判断「是不是官方包」。结果缓存，签名不会中途变。 */
    fun isOfficialSignature(ctx: Context): Boolean {
        cachedSignatureOk?.let { return it }
        val digests = signatureDigests(ctx)
        val ok = digests != null &&
                digests.first == OFFICIAL_SHA256 &&
                digests.second == OFFICIAL_SHA1
        cachedSignatureOk = ok
        return ok
    }

    /** 本次安装的完整 SHA-256（64 位小写）；读不到返回空串。对话框里给用户逐字核对用。 */
    fun sha256Full(ctx: Context): String = signatureDigests(ctx)?.first ?: ""

    /** 展示用的短指纹：取实际签名摘要前 8 位，方便用户和官方值对照。 */
    fun fingerprint(ctx: Context): String {
        val d = signatureDigests(ctx)?.first ?: return "未知"
        return d.take(8).uppercase(Locale.ROOT)
    }

    // ------------------------------------------------------------------ 环境检查

    /** 被调试 / 被注入的迹象。只用于「提示 + 降级」，不单独决定是否工作。 */
    private fun envSuspicious(): Boolean {
        // 1) 被调试器附着
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) return true

        // 2) TracerPid 非 0 = 有进程在 ptrace 本进程（frida / gdb 的常见形态）
        runCatching {
            java.io.File("/proc/self/status").readLines().forEach { line ->
                if (line.startsWith("TracerPid:")) {
                    val pid = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    if (pid != 0) return true
                }
            }
        }

        // 3) 进程内存里出现 hook 框架的模块名
        runCatching {
            java.io.File("/proc/self/maps").readLines().forEach { line ->
                val lower = line.lowercase(Locale.ROOT)
                if (lower.contains("frida") || lower.contains("xposed") ||
                    lower.contains("lsposed") || lower.contains("substrate") ||
                    lower.contains("libepic") || lower.contains("riru")
                ) {
                    return true
                }
            }
        }

        // 4) frida-server 的默认端口开着（连得上就说明大概率被挂了）
        runCatching {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", 27042), 120)
                return true
            }
        }

        return false
    }

    // ------------------------------------------------------------------ 对外

    /**
     * 完整裁决。界面和服务都调它。
     *
     * @param deep true 时额外做环境检查（会被 adb 调试影响，只在服务首连和点名前做）
     */
    fun check(ctx: Context, deep: Boolean = false): Verdict {
        // debug 构建允许一切：否则自己用 Android Studio / adb 跑都没法调
        if (BuildConfig.DEBUG) return Verdict(true, fingerprint(ctx), "", false, sha256Full(ctx))
        val official = isOfficialSignature(ctx)
        val reason = if (official) "" else "安装包签名与官方版本不一致，这不是官方发布的 APK。"
        val suspicious = deep && official && envSuspicious()
        return Verdict(official, fingerprint(ctx), reason, suspicious, sha256Full(ctx))
    }

    /** 官方下载 / 更新地址（应用不联网，所以只做展示与复制，不自动检查）。 */
    const val OFFICIAL_CHANNEL = "百度网盘"
    const val OFFICIAL_LINK = "https://pan.baidu.com/s/5RzgMDzvJR_Lbo6vcKj0U6g"
    const val OFFICIAL_EXTRACT = ""

    /** 官方指纹的可读形式，写死在界面上给用户核对。 */
    val OFFICIAL_FINGERPRINT_DISPLAY: String
        get() = OFFICIAL_SHA256.take(8).uppercase(Locale.ROOT)

    /** 官方完整 SHA-256，对照用。 */
    val OFFICIAL_FINGERPRINT_FULL: String
        get() = OFFICIAL_SHA256

    private fun ByteArray.toHex(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }
}
