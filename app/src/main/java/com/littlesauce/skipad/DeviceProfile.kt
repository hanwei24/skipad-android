package com.littlesauce.skipad

import android.content.Context
import android.content.res.Configuration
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
        val isGestureNav: Boolean get() = navigationMode == 2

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
         * 坐标兜底的候选落点（归一化到整块屏幕）。
         *
         * 不是平均分布猜的：第一条落在「状态栏下方一点点」的右上角，这是开屏广告
         * 跳过键最常见的锚点；第二条往下让一个按钮高度；第三条是底部右侧（部分
         * 信息流广告把关闭放在右下）。
         */
        fun anchors(): List<FloatArray> {
            val content = contentRect()
            val top = content.top.toFloat()
            val usableH = content.height().toFloat().coerceAtLeast(1f)
            val x1 = screenW * 0.90f
            val x2 = screenW * 0.93f
            return listOf(
                floatArrayOf(x1, top + usableH * 0.030f),
                floatArrayOf(x2, top + usableH * 0.075f),
                floatArrayOf(x1, content.bottom - usableH * 0.045f)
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

    fun knownName(model: String): String? = KNOWN[model]?.name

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
