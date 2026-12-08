package com.littlesauce.skipad

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager
import java.util.Locale

/**
 * 本机显示配置（v1.11.0）。
 *
 * 之前「角落判定」和「盲点坐标」都是拿屏幕宽高的固定百分比硬算的，等于假设所有手机
 * 的状态栏、挖孔、导航栏都一样高。实际上一台 Xiaomi 14 Pro（1440×3200 / 560dpi /
 * 状态栏+挖孔 168px）和一台平板能差出一整条状态栏的高度，盲点的 y 直接偏出按钮。
 *
 * 现在的做法：首次使用时实测，不猜——
 *
 *   1. 机型和系统版本：Build.MODEL / MANUFACTURER / DEVICE / SDK / ROM；
 *   2. 真实显示尺寸：`WindowManager.maximumWindowMetrics`（含状态栏与导航栏的整块区域）；
 *   3. 系统栏与挖孔：`WindowInsets` 的 statusBars / navigationBars / displayCutout 实际 inset，
 *      取不到时退回 `status_bar_height` 资源；
 *   4. 导航方式：`Settings.Secure.navigation_mode`（0 三键 / 1 双键 / 2 手势）。
 *
 * 有了这几项就能算出「真正属于应用内容的矩形」，角落判定和坐标兜底都只在这个矩形里算，
 * 而不是拿整块屏幕硬套。
 *
 * 机型表只用来做人工可读的标注和兜底值；判定永远优先用实测 insets。
 */
object DeviceProfile {

    data class Profile(
        val brand: String,
        val model: String,
        val device: String,
        val sdk: Int,
        val release: String,
        val rom: String,
        val screenW: Int,
        val screenH: Int,
        val densityDpi: Int,
        val density: Float,
        /** 状态栏（含挖孔）实际高度 px。 */
        val topInset: Int,
        /** 导航栏 / 手势条实际高度 px。 */
        val bottomInset: Int,
        val navigationMode: Int,
        /** 机型表命中的可读名称，没命中就是 null。 */
        val knownName: String?,
        val measured: Boolean
    ) {
        val navText: String
            get() = when (navigationMode) {
                0 -> "三键导航"
                1 -> "双键导航"
                2 -> "手势导航"
                else -> "未知"
            }

        /** 应用内容区（去掉状态栏和导航栏）。 */
        fun contentRect(): Rect {
            val bottom = (screenH - bottomInset).coerceAtLeast(1)
            val top = topInset.coerceIn(0, bottom - 1)
            return Rect(0, top, screenW, bottom)
        }

        fun displayName(): String = knownName ?: model

        fun summary(): String = buildString {
            append(displayName()).append("（").append(brand).append(' ').append(model).append("）\n")
            append("系统    Android ").append(release).append("（API ").append(sdk).append("）")
            if (rom.isNotEmpty()) append(" · ").append(rom)
            append('\n')
            append("屏幕    ").append(screenW).append(" × ").append(screenH)
            append("，").append(densityDpi).append(" dpi（")
            append(String.format(Locale.US, "%.2f", density)).append("x）\n")
            append("系统栏  状态栏/挖孔 ").append(topInset)
            append("px，导航 ").append(bottomInset).append("px，").append(navText).append('\n')
            val c = contentRect()
            append("内容区  ").append(c.width()).append(" × ").append(c.height())
            append("（y ").append(c.top).append(" → ").append(c.bottom).append("）\n")
            append("来源    ").append(if (measured) "实测 insets" else "资源兜底值")
            if (knownName != null) append("，机型表命中")
        }

        /**
         * 坐标兜底的候选落点。
         *
         * v1.21.4：改成**「距内容区右上角的 dp 偏移」**，不再用屏高百分比。
         *
         * 为什么必须用 dp：广告 SDK 的「跳过」是按 dp 定边距的常量，不随机型变。
         * 用百分比时，只要屏幕高矮或比例一变，整组点就会整体漂走：
         *   模拟平板 2560×1600（168px 状态栏占 10.5%）→ 旧算法 y=209，而跳过键在 98~157，5 发全空；
         *   本机横屏 3200×1440 也一样偏。
         *
         * 真机实测的两个样本（Xiaomi 14 Pro / 3.5x）：
         *   网盘  跳过键 [1150,182 → 1374,280]  → 距右边 19dp、距状态栏 4dp、高 28dp
         *   迅雷  跳过键 [1139,196 → 1398,315]  → 距右边 12dp、距状态栏 8dp、高 34dp
         *
         * 两者**共同覆盖区**是「距右边 19~83dp、距状态栏 8~32dp」。
         * 第一发取这个共同区的中心 (40dp, 15dp)，两种 SDK 都能命中；
         * 其余四发围绕它散开，覆盖自绘广告往里缩 / 偏下的情形，最后一发扫底部右侧。
         *
         * 顶部偏移仍要夹在 [4.5%, 6%] 屏高：横屏时 insets 会变成 0，
         * 小屏/平板上又会沿用竖屏那个值，都不靠谱。
         */
        fun anchors(): List<FloatArray> {
            val content = contentRect()
            val d = density.coerceAtLeast(1f)
            val top = content.top.toFloat().coerceIn(screenH * 0.045f, screenH * 0.060f)
            val bottomLimit = (screenH - bottomInset).coerceAtLeast(1).toFloat()
            val right = screenW.toFloat()

            fun dp(v: Float) = v * d
            // 夹进屏幕，避免极小的屏 + 大 dp 算出负坐标
            fun at(x: Float, y: Float) = floatArrayOf(
                x.coerceIn(1f, right - 1f),
                y.coerceIn(1f, bottomLimit - 1f)
            )

            return listOf(
                // ① 距状态栏 32dp：百度网盘这一档（实测跳过键在 y≈266~329），
                //    以前第一发打 15dp，正好落在它上面那条「广告」标签上，白打。
                //    x 从 40dp 收到 52dp：实测滴滴那版跳过键右边缘就在 x=1300，
                //    打 (right-40dp) 正好压在边界外一像素，点空。
                at(right - dp(52f), top + dp(32f)),
                // ② 距状态栏 9dp：迅雷这类把跳过键贴到状态栏下沿的
                at(right - dp(40f), top + dp(9f)),
                // ③ 更贴右上角（素材自绘、往外画的）
                at(right - dp(22f), top + dp(15f)),
                // ④ 往左缩（素材居中、跳过键跟着素材内缩的）
                at(right - dp(60f), top + dp(22f)),
                // ⑤ 底部右侧（部分信息流/插屏把关闭放右下）
                at(right - dp(40f), bottomLimit - dp(60f))
            )
        }

        fun encode(): String = listOf(
            brand, model, device, sdk.toString(), release, rom,
            screenW.toString(), screenH.toString(), densityDpi.toString(),
            density.toString(), topInset.toString(), bottomInset.toString(),
            navigationMode.toString(), knownName ?: "", if (measured) "1" else "0"
        ).joinToString("|") { it.replace('|', '/') }

        companion object {
            fun decode(s: String?): Profile? {
                val p = s?.split('|') ?: return null
                if (p.size < 15) return null
                return runCatching {
                    Profile(
                        brand = p[0], model = p[1], device = p[2],
                        sdk = p[3].toInt(), release = p[4], rom = p[5],
                        screenW = p[6].toInt(), screenH = p[7].toInt(),
                        densityDpi = p[8].toInt(), density = p[9].toFloat(),
                        topInset = p[10].toInt(), bottomInset = p[11].toInt(),
                        navigationMode = p[12].toInt(),
                        knownName = p[13].ifEmpty { null },
                        measured = p[14] == "1"
                    )
                }.getOrNull()
            }
        }
    }

    /** 机型表：只用于标注和读取不到 insets 时的兜底，不参与主判定。 */
    private data class Known(val name: String, val topInset: Int, val bottomInset: Int, val navMode: Int)

    private val KNOWN: Map<String, Known> = mapOf(
        // Xiaomi 14 Pro（当前测试机）：1440×3200 / 560dpi / 挖孔+状态栏 168px / 手势导航
        "23116PN5BC" to Known("Xiaomi 14 Pro", 168, 0, 2),
        "23127PN0CC" to Known("Xiaomi 14", 126, 0, 2),
        "23113RKC6C" to Known("Redmi K70 Pro", 126, 0, 2),
        "23013RK75C" to Known("Redmi K60", 126, 0, 2),
        "22081212C" to Known("Xiaomi 12S Ultra", 132, 0, 2)
    )


    /** 实测本机配置。任何一项读不到都退回资源/机型表，并在 `measured=false` 里标出来。 */
    fun detect(c: Context): Profile {
        val wm = c.getSystemService(WindowManager::class.java)
        val dm: DisplayMetrics = c.resources.displayMetrics

        var w = dm.widthPixels
        var h = dm.heightPixels
        var topInset = 0
        var bottomInset = 0
        var measured = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            runCatching {
                val metrics = wm.maximumWindowMetrics
                val b = metrics.bounds
                if (b.width() > 0 && b.height() > 0) {
                    w = b.width()
                    h = b.height()
                }
                val insets = metrics.windowInsets
                val bars = insets.getInsets(
                    WindowInsets.Type.statusBars() or
                            WindowInsets.Type.navigationBars() or
                            WindowInsets.Type.displayCutout()
                )
                topInset = maxOf(bars.top, insets.getInsets(WindowInsets.Type.displayCutout()).top)
                bottomInset = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                measured = true
            }
        }

        val known = KNOWN[Build.MODEL]

        if (topInset <= 0) {
            topInset = known?.topInset ?: resDimen(c, "status_bar_height").takeIf { it > 0 } ?: (h * 0.05f).toInt()
        }
        if (bottomInset <= 0) {
            bottomInset = known?.bottomInset ?: resDimen(c, "navigation_bar_height").takeIf { it > 0 } ?: 0
        }

        val navMode = known?.navMode ?: runCatching {
            Settings.Secure.getInt(c.contentResolver, "navigation_mode", -1)
        }.getOrDefault(-1)

        return Profile(
            brand = Build.BRAND ?: "",
            model = Build.MODEL ?: "",
            device = Build.DEVICE ?: "",
            sdk = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE ?: "",
            rom = romName(),
            screenW = w,
            screenH = h,
            densityDpi = dm.densityDpi,
            density = dm.density,
            topInset = topInset,
            bottomInset = bottomInset,
            navigationMode = navMode,
            knownName = known?.name,
            measured = measured
        )
    }

    /** 首次使用时检测一次并落盘；屏幕/导航方式变化时重测。 */
    fun ensure(c: Context): Profile {
        val stored = Profile.decode(Prefs.deviceProfile(c))
        val now = detect(c)
        val stale = stored == null ||
                stored.screenW != now.screenW ||
                stored.screenH != now.screenH ||
                stored.navigationMode != now.navigationMode ||
                stored.topInset != now.topInset
        if (stale) Prefs.setDeviceProfile(c, now.encode())
        return if (stale) now else stored!!
    }

    private fun resDimen(c: Context, name: String): Int {
        val id = c.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) c.resources.getDimensionPixelSize(id) else 0
    }

    private fun romName(): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java)
        val mi = get.invoke(null, "ro.mi.os.version.name") as? String
        val miui = get.invoke(null, "ro.miui.ui.version.name") as? String
        when {
            !mi.isNullOrEmpty() -> "HyperOS $mi"
            !miui.isNullOrEmpty() -> "MIUI $miui"
            else -> ""
        }
    }.getOrDefault("")
}
