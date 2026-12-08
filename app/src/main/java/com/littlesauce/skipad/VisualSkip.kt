package com.littlesauce.skipad

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 视觉定位「跳过」键（v1.24.0）。
 *
 * ## 为什么要做这个
 *
 * 迅雷、部分穿山甲开屏的「跳过」是**自绘**的：无障碍树里一个节点都没有，连「广告」
 * 两个字都读不到。以前只有两条路——
 *
 *   ① 固定锚点（`DeviceProfile.anchors()`，5 个按 dp 算的候选点）；
 *   ② 按应用记住上次点中的相对位置（`BlindMemory`）。
 *
 * 两条都是「猜位置」。用户实测的两种翻车都出在这上面：
 *
 *   · 同一个应用**换素材**时，跳过键的位置会变（这次右上角、下次往下挪 40dp），
 *     固定锚点第一发就偏；
 *   · 猜偏的那一发要等 900ms 看反应，再补第二发 —— 而用户这时候已经上滑回桌面了，
 *     补发的那一下正好落在桌面图标 / 广告位原来的位置上。
 *
 * 现在改成**先看一眼屏幕**：抓一帧截图，在右上角把「跳过」这类按钮找出来，
 * 点到它真实的中心。位置是量出来的，不是猜的，所以：
 *
 *   · 换素材不用重新学习，第 1 发就准；
 *   · 点中的概率高，补发次数自然少，「跳完又点了一下」的机会跟着少。
 *
 * ## 怎么找
 *
 * 只分析右上角一条带（x ≥ 50%W，y ∈ [状态栏, 16%H]），像素量很小（约 65 万），
 * 一轮 5~10ms。两条互补的线索：
 *
 *   A. **文字簇**：把「跳过 / 跳过 5 / 5s」这些字形按连通域取出来，
 *      再按「字间距小、同一行」合并成一簇。深底白字、浅底黑字都覆盖
 *      （按整块区域的平均亮度自动选极性：亮底找暗字，暗底找亮字）。
 *   B. **胶囊块**：白底黑字的圆角按钮整体是一块高填充率的亮块，
 *      深底白胶囊是亮块、浅底深胶囊是暗块 —— 两种极性都找。
 *
 * 只认「落在右侧 40% 宽度以内、且在状态栏以下」的候选，按「离右上角多近」打分，
 * 最多返回 3 个。**不做 OCR**：不读文字内容，不联网，不留图，分析完立刻回收。
 */
object VisualSkip {

    /** 一个候选落点（屏幕坐标）。 */
    data class Spot(
        val x: Float,
        val y: Float,
        val conf: Float,
        /** "text" 文字簇 / "pill" 胶囊块，只用于日志。 */
        val kind: String,
        /** 簇里几个字（胶囊恒为 1）。 */
        val members: Int,
        val w: Float,
        val h: Float
    )

    /** 一帧分析结果的缓存：同一帧只算一次。 */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VisualSkip").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ 抓图

    /**
     * 抓一帧整屏。回调在主线程，失败给 null（能力位缺失 / 系统拒绝 / 熄屏）。
     *
     * `takeScreenshot` 是 API 30 起的能力位（`android:canTakeScreenshot`），
     * 走的是无障碍服务的截图通道，**不需要**「屏幕录制」授权，也不会弹系统提示。
     */
    fun grab(svc: AccessibilityService, onDone: (Bitmap?) -> Unit) {
        if (!supported) {
            onDone(null)
            return
        }
        val scheduled = runCatching {
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                worker,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val soft = runCatching {
                            val hw = result.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(hw, result.colorSpace)
                            val copy = shrink(wrapped?.copy(Bitmap.Config.ARGB_8888, false))
                            runCatching { wrapped?.recycle() }
                            runCatching { hw.close() }
                            copy
                        }.getOrNull()
                        main.post { onDone(soft) }
                    }

                    override fun onFailure(errorCode: Int) {
                        DebugLog.add("VIS", "抓图失败 code=$errorCode")
                        main.post { onDone(null) }
                    }
                }
            )
            // takeScreenshot 本身返回 void：包成 Boolean 才知道调用有没有被系统接住。
            true
        }.getOrDefault(false)
        if (!scheduled) {
            DebugLog.add("VIS", "takeScreenshot 直接返回 false（能力位未声明？）")
            onDone(null)
        }
    }

    // ------------------------------------------------------------------ 分析

    /**
     * 截图降采样（v1.24.6）。
     *
     * 1440×3200 的 ARGB_8888 是 18.4 MB，而 locate() 只关心右上角那一小块、
     * 「跳过」也就几个字，半分辨率完全够认。降到一半 = 内存和逐像素循环都省 4 倍，
     * 一个窗口最多抓 4 张，省下来的就是真机上的掉帧和 GC。
     *
     * locate() 里所有阈值都乘了 `d = density / sy`、坐标都乘了 `sx/sy`，
     * 因此对图片分辨率不敏感 —— 换成半分辨率后判定阈值在屏幕坐标系里完全等价。
     */
    private fun shrink(bmp: Bitmap?): Bitmap? {
        if (bmp == null || bmp.width <= 900) return bmp
        val w = bmp.width / 2
        val h = bmp.height / 2
        val scaled = runCatching { Bitmap.createScaledBitmap(bmp, w, h, false) }.getOrNull()
        return if (scaled != null && scaled !== bmp) {
            runCatching { bmp.recycle() }
            scaled
        } else {
            bmp
        }
    }

    /**
     * 在截图里找「跳过」类按钮。
     *
     * @param bmp      截图（software bitmap，坐标以 bmp 为准）
     * @param screenW  逻辑屏宽（`resources.displayMetrics` / realMetrics）
     * @param screenH  逻辑屏高
     * @param topInset 状态栏（含挖孔）高度 px，用来避开状态栏图标
     * @param density  屏幕 density（如 3.5），用来把 dp 阈值换成像素
     */
    fun locate(
        bmp: Bitmap,
        screenW: Int,
        screenH: Int,
        topInset: Int,
        density: Float
    ): List<Spot> {
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 80 || bh < 80 || screenW <= 0 || screenH <= 0) return emptyList()

        // 截图分辨率未必等于逻辑分辨率（部分 ROM 会缩），坐标最后按比例换回去。
        val sx = screenW.toFloat() / bw
        val sy = screenH.toFloat() / bh
        // 阈值统一按 dp 算，这里换成「截图里的像素」。
        val d = (density / sy).coerceAtLeast(1f)

        val y0 = max(0, ((topInset - screenH * 0.02f) / sy).toInt())
        val y1 = min(bh, (screenH * 0.16f / sy).toInt())
        val x0 = (bw * 0.50f).toInt().coerceAtLeast(0)
        val rw = bw - x0
        val rh = y1 - y0
        if (rw < 40 || rh < 30) return emptyList()

        val px = IntArray(rw * rh)
        runCatching { bmp.getPixels(px, 0, rw, x0, y0, rw, rh) }
            .onFailure { return emptyList() }

        val n = px.size
        val lum = IntArray(n)
        var sum = 0L
        for (i in 0 until n) {
            val c = px[i]
            val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
            lum[i] = l
            sum += l
        }
        val mean = (sum / n).toInt()
        // 亮底找暗字，暗底找亮字。
        val lightBg = mean > 150
        val mask = ByteArray(n)
        if (lightBg) {
            for (i in 0 until n) if (lum[i] < 105) mask[i] = 1
        } else {
            for (i in 0 until n) if (lum[i] > 190) mask[i] = 1
        }

        val comps = components(mask, rw, rh)

        // ---- A. 字形 → 文字簇 ----
        val glyphs = ArrayList<Comp>(16)
        for (c in comps) {
            val cw = c.w
            val ch = c.h
            if (ch < 5f * d || ch > 46f * d) continue
            if (cw < 2f * d || cw > 40f * d) continue
            if (c.area < (1.0f * d * d) || c.area > (130f * d * d)) continue
            if (c.area.toFloat() / (cw * ch) < 0.06f) continue
            glyphs.add(c)
        }

        val spots = ArrayList<Spot>(4)
        if (glyphs.size >= 2) {
            val parent = IntArray(glyphs.size) { it }
            fun find(a0: Int): Int {
                var a = a0
                while (parent[a] != a) {
                    parent[a] = parent[parent[a]]
                    a = parent[a]
                }
                return a
            }
            val gx = 6f * d
            val gy = 3f * d
            for (i in glyphs.indices) {
                val a = glyphs[i]
                for (j in i + 1 until glyphs.size) {
                    val b = glyphs[j]
                    if (a.x1 + gx >= b.x0 && b.x1 + gx >= a.x0 &&
                        a.y1 + gy >= b.y0 && b.y1 + gy >= a.y0
                    ) {
                        val ra = find(i)
                        val rb = find(j)
                        if (ra != rb) parent[ra] = rb
                    }
                }
            }
            val groups = HashMap<Int, MutableList<Comp>>()
            for (i in glyphs.indices) {
                groups.getOrPut(find(i)) { ArrayList(4) }.add(glyphs[i])
            }
            for (g in groups.values) {
                if (g.size < 2) continue
                var ax0 = Int.MAX_VALUE
                var ax1 = Int.MIN_VALUE
                var ay0 = Int.MAX_VALUE
                var ay1 = Int.MIN_VALUE
                for (c in g) {
                    ax0 = min(ax0, c.x0); ax1 = max(ax1, c.x1)
                    ay0 = min(ay0, c.y0); ay1 = max(ay1, c.y1)
                }
                val gw = (ax1 - ax0 + 1).toFloat()
                val gh = (ay1 - ay0 + 1).toFloat()
                if (gw < 12f * d || gw > 130f * d) continue
                if (gh < 7f * d || gh > 28f * d) continue
                val asp = gw / gh
                // v1.24.0 收紧：真机日志里「超级小爱」浮层右上角一块近方形的图标
                // （76x75，长宽比 1.0）被当成了跳过键。跳过类文案至少是两个字横排，
                // 长宽比不会低于 1.5；同时把高度上限压到 28dp，避免大标题入榜。
                if (asp < 1.5f || asp > 12f) continue
                val cx = (ax0 + ax1) / 2f + x0
                val cy = (ay0 + ay1) / 2f + y0
                spots.add(
                    Spot(cx * sx, cy * sy, 0f, "text", g.size, gw * sx, gh * sy)
                )
            }
        }

        // ---- B. 胶囊块（两种极性都找） ----
        for (c in comps) {
            val cw = c.w
            val ch = c.h
            if (cw < 16f * d || cw > 160f * d) continue
            if (ch < 9f * d || ch > 60f * d) continue
            val fill = c.area.toFloat() / (cw * ch)
            if (fill < 0.55f) continue
            val asp = cw / ch
            if (asp < 1.4f || asp > 8f) continue
            val cx = (c.x0 + c.x1) / 2f + x0
            val cy = (c.y0 + c.y1) / 2f + y0
            spots.add(Spot(cx * sx, cy * sy, 0f, "pill", 1, cw * sx, ch * sy))
        }
        if (spots.isEmpty()) return emptyList()

        // ---- 打分：越靠右上角越可信；文字簇比胶囊块更精准 ----
        val ranked = spots.map { s ->
            val nx = s.x / screenW
            val ny = s.y / screenH
            val dist = hypot((1f - nx).toDouble(), (ny * 3.2f).toDouble()).toFloat()
            var conf = 1f - dist
            if (s.kind == "text") conf += 0.05f + 0.02f * min(s.members, 4)
            s.copy(conf = conf)
        }.sortedByDescending { it.conf }

        // 右侧 40% 以内、状态栏以下才认
        val minX = screenW * 0.60f
        val minY = topInset * 0.85f
        val out = ArrayList<Spot>(3)
        for (s in ranked) {
            if (s.x < minX) continue
            if (s.y < minY) continue
            if (out.any { abs(it.x - s.x) < 8f * d * sx && abs(it.y - s.y) < 8f * d * sy }) continue
            out.add(s)
            if (out.size >= 3) break
        }
        return out
    }

    // ------------------------------------------------------------------ 连通域

    private class Comp(
        val x0: Int, val y0: Int, val x1: Int, val y1: Int, val area: Int
    ) {
        val w: Float get() = (x1 - x0 + 1).toFloat()
        val h: Float get() = (y1 - y0 + 1).toFloat()
    }

    /** 4 邻接连通域。栈用 IntArray（容量按像素数），不递归、不装箱。 */
    private fun components(mask: ByteArray, w: Int, h: Int): List<Comp> {
        val n = mask.size
        val seen = ByteArray(n)
        val stack = IntArray(n)
        val out = ArrayList<Comp>(32)
        for (start in 0 until n) {
            if (mask[start].toInt() == 0 || seen[start].toInt() != 0) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = 1
            var minX = start % w
            var maxX = minX
            var minY = start / w
            var maxY = minY
            var area = 0
            while (sp > 0) {
                val idx = stack[--sp]
                area++
                val x = idx % w
                val y = idx / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (y > 0) {
                    val t = idx - w
                    if (mask[t].toInt() != 0 && seen[t].toInt() == 0) {
                        seen[t] = 1; stack[sp++] = t
                    }
                }
                if (y < h - 1) {
                    val t = idx + w
                    if (mask[t].toInt() != 0 && seen[t].toInt() == 0) {
                        seen[t] = 1; stack[sp++] = t
                    }
                }
                if (x > 0) {
                    val t = idx - 1
                    if (mask[t].toInt() != 0 && seen[t].toInt() == 0) {
                        seen[t] = 1; stack[sp++] = t
                    }
                }
                if (x < w - 1) {
                    val t = idx + 1
                    if (mask[t].toInt() != 0 && seen[t].toInt() == 0) {
                        seen[t] = 1; stack[sp++] = t
                    }
                }
            }
            // 太小的噪点直接丢：1 像素级的高光在截图里满地都是
            if (area >= 4) out.add(Comp(minX, minY, maxX, maxY, area))
        }
        return out
    }
}
