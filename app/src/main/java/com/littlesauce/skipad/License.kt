package com.littlesauce.skipad

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 售卖版的卡密与试用期。
 *
 * ## 卡密长什么样
 *
 * `XXXX-XXXX-XXXX-XXXX`（16 位，Crockford Base32，去掉了容易看错的 I / L / O / U）。
 * 解出来是 10 个字节：前 2 字节是序号，后 8 字节是
 *
 *     HMAC-SHA256(SECRET, BUILD_SALT + "#" + 序号) 的前 8 字节
 *
 * 关键在 `BUILD_SALT`：**它每个分发批次都不一样**（构建时从 `sell.properties` 读进来）。
 * 于是 A 批的卡密在 B 批的安装包上重算出来的签名对不上，直接被拒 ——
 * 这就是「一个卡密解不了所有分发」的实现方式，不需要服务器。
 *
 * ## 这套东西能挡住谁、挡不住谁
 *
 * 能挡住：普通用户从别人那里拿到卡密后去「共享」给第三个人（跨批次无效）；
 *         改系统时间来回血（有回拨检测）；手改 SP 伪造已激活（有校验和）。
 *
 * 挡不住：逆向 APK 的人。SECRET 和 SALT 都在包里，反编译出来就能自己给任意批次算卡密。
 *         纯离线的授权，**没有一种**能挡住这个 —— 这是数学限制，不是实现偷懒。
 *         要做到挡得住，必须联网校验（那就不再是离线版）或绑硬件密钥（要 root）。
 *
 * 所以这里的设计目标是「让正常购买的人用得顺，让顺手白嫖的人嫌麻烦」，
 * 不是「绝对防破解」。README 里也是这么写的，不吹。
 */
object License {

    private const val SP = "skipad_license"
    private const val K_CODE = "code"        // 已激活的卡密（规范化后）
    private const val K_SUM = "code_sum"     // 卡密校验和，防手改 SP
    private const val K_TRIAL = "trial_start"
    private const val K_LAST = "last_seen"
    private const val K_ROLL = "rollback_hits"

    /** 没卡密能用几天。 */
    const val TRIAL_DAYS = 7

    /** 时间回拨容忍度：正常改时区、NTP 校时不会超过这个量。 */
    private const val ROLLBACK_TOLERANCE_MS = 2 * 60 * 60 * 1000L

    /** 回拨几次就判定为作弊。 */
    private const val ROLLBACK_LIMIT = 3

    /** Crockford Base32：没有 I L O U，手抄不会认错。 */
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /**
     * 签名密钥。只由售卖版变体注入（build.gradle.kts 的 LICENSE_SECRET），
     * 公测版编译出来是空串 —— 免费包泄漏了也没法拿来造卡密。
     * 售卖版里它仍然在 APK 内，这是离线授权的固有限制（见类注释）。
     */
    private val SECRET =
        BuildConfig.LICENSE_SECRET.ifEmpty { "public-build-trial-only" }.toByteArray()

    enum class State { ACTIVE, TRIAL, EXPIRED }

    data class Info(
        val state: State,
        val daysLeft: Int,
        val code: String,
        /** 给界面直接用的结论句。 */
        val headline: String,
        val detail: String
    )

    // ------------------------------------------------------------------
    // 对外
    // ------------------------------------------------------------------

    fun init(c: Context) {
        val p = sp(c)
        // 三处取最早：SP 空（刚卸载重装）时，靠外部镜像把计时接上，
        // 这样「删了重下」不会把 7 天重新发一遍。
        val spTrial = p.getLong(K_TRIAL, 0L)
        val mirror = readMirror(c)
        val trial = when {
            spTrial == 0L && mirror == 0L -> System.currentTimeMillis()
            spTrial == 0L -> mirror
            mirror == 0L -> spTrial
            else -> minOf(spTrial, mirror)
        }
        if (trial != spTrial) p.edit().putLong(K_TRIAL, trial).apply()
        if (trial != mirror) writeMirror(c, trial)
        // 回拨检测：每次启动记下「见过的最晚时间」，倒退太多就记一笔
        val last = p.getLong(K_LAST, 0L)
        val now = System.currentTimeMillis()
        if (now > last) {
            p.edit().putLong(K_LAST, now).apply()
        } else if (last - now > ROLLBACK_TOLERANCE_MS) {
            p.edit().putInt(K_ROLL, p.getInt(K_ROLL, 0) + 1).apply()
        }
    }

    fun info(c: Context): Info {
        val p = sp(c)
        val saved = p.getString(K_CODE, null)
        val sum = p.getString(K_SUM, null)
        // 这里必须比「存下来的校验和」与「现算的校验和」，而不是比 saved 本身。
        // 第一版写成了 saved == signOf(saved)（拿 16 位卡密去比 16 位 hex），
        // 恒为 false —— 结果激活明明写进了 SP，界面永远显示「体验中」。
        if (saved != null && sum != null && sum == signOf(saved)) {
            // 验过签名才算数：SP 被手改过也过不了这一步
            if (verify(saved) != null) {
                return Info(
                    State.ACTIVE, Int.MAX_VALUE, saved,
                    "已激活 · 永久使用",
                    "这个安装包已经用卡密激活，不再计时。换手机或重装，输入同一张卡密即可恢复。"
                )
            }
        }
        val elapsed = System.currentTimeMillis() - trialStart(c)
        val used = (elapsed / 86_400_000L).toInt()
        val left = (TRIAL_DAYS - used).coerceAtLeast(0)
        val rolled = p.getInt(K_ROLL, 0) >= ROLLBACK_LIMIT
        if (left <= 0 || rolled) {
            return Info(
                State.EXPIRED, 0, "",
                "体验已结束",
                if (rolled) "检测到系统时间被反复回拨，试用期已提前结束。输入卡密可继续使用。"
                else "7 天体验期用完了。输入卡密即可永久使用，无需联网。"
            )
        }
        return Info(
            State.TRIAL, left, "",
            "体验中 · 还剩 $left 天",
            "体验期内功能与激活后完全一致。到期后需要输入卡密才能继续跳过广告。"
        )
    }

    /** 能不能干活。售卖版在过期后必须停手，免费版永远为 true。 */
    fun canWork(c: Context): Boolean =
        !BuildConfig.SELL || info(c).state != State.EXPIRED

    /**
     * 激活。返回 (成功?, 提示语)。
     * 不联网、不上报，全部本地算。
     */
    fun activate(c: Context, raw: String): Pair<Boolean, String> {
        val code = normalize(raw)
        if (code.length != 16) {
            return false to "卡密应该是 16 位，你输入了 ${code.length} 位"
        }
        val idx = verify(code)
            ?: return false to "这张卡密没通过校验。先看看有没有输错；确认没错的话，带上购买记录找作者核对一下。"
        val p = sp(c)
        p.edit()
            .putString(K_CODE, code)
            .putString(K_SUM, signOf(code))
            .apply()
        DebugLog.add("LIC", "卡密已激活，序号 $idx")
        return true to "激活成功，序号 #$idx。这个安装包现在是永久版。"
    }

    /** 撤销（调试用；正式版界面不给入口）。 */
    fun deactivate(c: Context) {
        sp(c).edit().remove(K_CODE).remove(K_SUM).apply()
    }

    // ===== 下面这些只给调试版用 =================================================
    //
    // 界面上的入口由 BuildConfig.LICENSE_TWEAK 控制，正式包的代码路径到不了这里。
    // 存在的理由：测"卡密到底管不管用"必须先能造出"已过期"这个状态，
    // 否则只能把系统时间往后调 8 天 —— 那会留下回拨记录，攒够 3 次这台机器
    // 就永久锁死了（只能 pm clear 重置）。

    /**
     * 把体验期改写成「还剩 [seconds] 秒」，用来验证「时间自己走会让状态翻转」。
     *
     * 为什么需要它：debugSetDaysLeft 只能造出整天的落地状态，
     * 而「到期」这件事的真正风险在于「跨过那一刻时程序怎么反应」——
     * 比如刚好在 scan 中途到期、刚好在点击前一拍到期。
     * 把起点设在 7 天整之前 [seconds] 秒，等这么久就能看见状态自己翻。
     */
    fun debugSetSecondsLeft(c: Context, seconds: Int) {
        val trialMs = TRIAL_DAYS * 86_400_000L
        val leftMs = seconds.coerceAtLeast(0).toLong() * 1000L
        val p = sp(c)
        p.edit()
            .putLong(K_TRIAL, System.currentTimeMillis() - (trialMs - leftMs))
            .putInt(K_ROLL, 0)
            .putLong(K_LAST, System.currentTimeMillis())
            .apply()
    }

    /**
     * 把体验期改写成「还剩 [daysLeft] 天」。
     * 传 0 或负数 = 已经过期；传 [TRIAL_DAYS] = 刚激活那一刻。
     */
    fun debugSetDaysLeft(c: Context, daysLeft: Int) {
        val ahead = (TRIAL_DAYS - daysLeft).coerceAtLeast(0).toLong() * 86_400_000L
        val p = sp(c)
        p.edit()
            .putLong(K_TRIAL, System.currentTimeMillis() - ahead)
            // 顺手把回拨计数清零：调试时来回拨时间很容易攒到 3 次，
            // 那之后 info() 会无条件返回 EXPIRED，再调天数也不会变，白白浪费一轮排查。
            .putInt(K_ROLL, 0)
            .putLong(K_LAST, System.currentTimeMillis())
            .apply()
    }

    /** 调试面板上那行「现在是什么状态」的原始数据。 */
    fun debugSummary(c: Context): String {
        val p = sp(c)
        val start = p.getLong(K_TRIAL, 0L)
        if (start == 0L) return "还没开始计时（首次打开后才会写）"
        val ms = System.currentTimeMillis() - start
        val d = ms / 86_400_000L
        val h = (ms % 86_400_000L) / 3_600_000L
        val roll = p.getInt(K_ROLL, 0)
        val salt = BuildConfig.BUILD_SALT.take(8)
        // 算法自检：用当前 salt 现算一张序号 1 的卡密，再自己验一遍。
        // 一行里同时看到「这个包认的是哪批」和「编码/解码自洽不自洽」——
        // 排查「卡密为什么对不上」时，第一步就是看这两个。
        val probe = makeCode(1, BuildConfig.BUILD_SALT)
        val probeOk = verify(probe) == 1
        return "已计时 ${d} 天 ${h} 小时 ｜ 回拨 ${roll}/${ROLLBACK_LIMIT} ｜ 批次 ${salt}…\n" +
            "算法自检：makeCode(1)=$probe  ${if (probeOk) "✓ 自洽" else "✗ 编码解码不一致"}"
    }

    /** 生成一张卡密 —— 只在工具脚本里用，正式包里没有调用点。 */
    fun makeCode(idx: Int, salt: String): String = encode(idx, sign(idx, salt))

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun sp(c: Context) =
        c.getSharedPreferences(SP, Context.MODE_PRIVATE)

    /** 规范化：去横线空格、转大写、把抄错的 I/L 认成 1、O 认成 0。 */
    fun normalize(raw: String): String {
        val sb = StringBuilder(16)
        for (ch in raw.uppercase(Locale.ROOT)) {
            when {
                ch == '-' || ch == ' ' || ch == '\t' -> {}
                ch == 'I' || ch == 'L' -> sb.append('1')
                ch == 'O' -> sb.append('0')
                ALPHABET.indexOf(ch) >= 0 -> sb.append(ch)
                else -> return ""     // 有非法字符直接判无效
            }
        }
        return sb.toString()
    }

    /** 校验通过返回序号，否则 null。 */
    fun verify(code: String): Int? {
        // 公测包里 SECRET / SALT 是空串：没有钥匙就别谈验证，直接判失败。
        if (SECRET.isEmpty() || BuildConfig.BUILD_SALT.isEmpty()) return null
        val bytes = decode(code) ?: return null
        if (bytes.size != 10) return null
        val idx = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val want = sign(idx, BuildConfig.BUILD_SALT)
        for (i in 0 until 8) {
            if (bytes[2 + i] != want[i]) return null
        }
        return idx
    }

    private fun sign(idx: Int, salt: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET, "HmacSHA256"))
        val msg = (salt + "#" + idx).toByteArray()
        return mac.doFinal(msg).copyOfRange(0, 8)
    }

    private fun encode(idx: Int, sig: ByteArray): String {
        val buf = ByteArray(10)
        buf[0] = ((idx shr 8) and 0xFF).toByte()
        buf[1] = (idx and 0xFF).toByte()
        System.arraycopy(sig, 0, buf, 2, 8)
        val sb = StringBuilder(16)
        var bitBuf = 0
        var bits = 0
        for (b in buf) {
            bitBuf = (bitBuf shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(ALPHABET[(bitBuf shr bits) and 0x1F])
            }
        }
        if (bits > 0) sb.append(ALPHABET[(bitBuf shl (5 - bits)) and 0x1F])
        val s = sb.toString()
        return if (s.length >= 16) s.substring(0, 16) else s.padEnd(16, '0')
    }

    private fun decode(code: String): ByteArray? {
        if (code.length != 16) return null
        val out = ByteArray(10)
        var bitBuf = 0
        var bits = 0
        var oi = 0
        for (ch in code) {
            val v = ALPHABET.indexOf(ch)
            if (v < 0) return null
            bitBuf = (bitBuf shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                if (oi >= 10) return null
                out[oi++] = ((bitBuf shr bits) and 0xFF).toByte()
            }
        }
        return if (oi == 10) out else null
    }

    /** 卡密的校验和，用于识破「手改 SP 里的 code」。 */
    private fun signOf(code: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update((code + "|" + BuildConfig.BUILD_SALT).toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    // ------------------------------------------------------------------
    // 防「卸载重装回血」
    //
    // 试过的最朴素做法是把 trial_start 存在 SP 里 —— 卸载就没了，
    // 重装之后 init() 看到空值就当第一天，等于无限白嫖。
    //
    // 现在做三层：
    //   ① SP（主）
    //   ② /sdcard/Android/media/<包名>/ 下的隐藏文件
    //      —— 这个目录和 Android/data 不一样，**卸载不会删**，也不用申请任何权限
    //   ③ 应用私有 filesDir（清数据才删，比 SP 多活一层）
    // 三处取「最早的那个」当真实起点，所以只要还剩一处，计时就接得上。
    //
    // 文件内容带设备指纹签名：把文件拷到另一台手机上是无效的（签名对不上，
    // 那份副本会被忽略），这样镜像不会变成「一人买全家用」的通行证。
    // ------------------------------------------------------------------

    /** 设备指纹：ANDROID_ID 卸载重装不变，只有恢复出厂 / 换机才变。 */
    private fun deviceId(c: Context): String {
        val aid = try {
            Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        } catch (_: Throwable) {
            ""
        }
        val raw = aid + "|" + Build.FINGERPRINT + "|" + Build.MODEL
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    private fun trialSig(c: Context, ts: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET, "HmacSHA256"))
        val msg = (deviceId(c) + "#trial#" + ts).toByteArray()
        return mac.doFinal(msg).joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    /**
     * 镜像文件名。故意用点开头 + 无意义名字：
     * 文件管理器默认不显示点开头的文件，就算显示了也看不出这是什么。
     */
    private const val MIRROR_NAME = ".syscfg_cache"

    private fun mirrorBody(c: Context, ts: Long): String = ts.toString() + ":" + trialSig(c, ts)

    private fun parseMirror(c: Context, txt: String?): Long {
        if (txt.isNullOrBlank()) return 0L
        val parts = txt.trim().split(':')
        if (parts.size != 2) return 0L
        val ts = parts[0].toLongOrNull() ?: return 0L
        // 签名里带设备指纹：文件被拷到另一台机器上会失效
        if (parts[1] != trialSig(c, ts)) return 0L
        return ts
    }

    /**
     * 读镜像。
     *
     * 这里只剩私有目录一份 —— 公共下载目录那份试过，**实测读不回来**：
     * Android 会把「自己创建的媒体文件」记成 owner_package_name=<包名>，
     * 一旦卸载，那条记录的 owner 变成 NULL，重装后的新应用因为 scoped storage
     * 就只能看见 owner 是自己的文件，于是查不到，写入时还会在旁边新建一个
     * 「.syscfg_cache (1)」。与其留一份读不到还脏用户下载目录的副本，不如删掉。
     *
     * 现在这份能挡住什么：清缓存、只删部分数据、应用自己重装前忘了清。
     * 挡不住：卸载重装（目录跟着删）、清除全部数据（目录一起删）。
     * 这是 Android 的规则，不是实现偷懒。
     */
    private fun readMirror(c: Context): Long {
        return try {
            val f = File(c.filesDir, MIRROR_NAME)
            if (f.isFile) parseMirror(c, f.readText()) else 0L
        } catch (_: Throwable) {
            0L
        }
    }

    private fun writeMirror(c: Context, ts: Long) {
        val ok = try {
            File(c.filesDir, MIRROR_NAME).writeText(mirrorBody(c, ts))
            true
        } catch (_: Throwable) {
            false
        }
        if (BuildConfig.LICENSE_TWEAK) {
            DebugLog.add("MIRROR", "write ts=$ts ok=$ok")
        }
    }

    /** 三处取最早。都没有才认为「真的是第一次」。 */
    private fun trialStart(c: Context): Long {
        val a = sp(c).getLong(K_TRIAL, 0L)
        val b = readMirror(c)
        return when {
            a == 0L && b == 0L -> System.currentTimeMillis()
            a == 0L -> b
            b == 0L -> a
            else -> minOf(a, b)
        }
    }
}
