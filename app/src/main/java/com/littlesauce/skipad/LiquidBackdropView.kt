package com.littlesauce.skipad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * 液态玻璃的底光（v1.19.0 重做）。
 *
 * 旧版是 `bg_app_glass.xml`：一张静态渐变 + 两个固定位置的光斑，画完就再也不动，
 * 所以切到液态玻璃只是「变模糊、变淡」，一点也不像液体。
 *
 * 现在改成一个真正的动画层：
 *   1. **三团会呼吸的光**：各自沿不同轨道、不同角速度绕圈，半径还带轻微脉动，
 *      颜色取品牌蓝 / 粉 / 紫，透明度和色相都不重样 —— 这是「液体在流动」的主体；
 *   2. **一道扫光**：一层很淡的斜向光带，几十秒横穿一次，给静止画面一点偶发变化；
 *   3. **滚动视差**：列表滚动时光斑整体反向位移，让「玻璃背后的东西是活的」；
 *   4. 帧率跟随 [LiquidGlass] 的档位：60fps / 30fps / 完全静止（省电、也照顾晕动症）。
 *
 * 绘制成本：每帧 3 个径向渐变 + 1 条光带，全屏尺寸。之所以还扛得住，是因为
 * 全部是纯色/渐变填充，没有实时模糊、没有 RenderEffect、也不读背景像素。
 * 真正的背景模糊（把壁纸糊成毛玻璃）在 Android 12+ 才有 API，且每帧要采样整屏，
 * 这里刻意不用 —— 详见 README 里「性能」那一段。
 */
class LiquidBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), LiquidGlass.Frame {

    private class Blob(
        val color: Int,
        /** 半径（占视图宽度的比例）。 */
        val radius: Float,
        /** 轨道半径（占视图宽/高的比例）。 */
        val orbitX: Float,
        val orbitY: Float,
        /** 角速度（弧度/毫秒），正负决定转向。 */
        val speed: Float,
        val phase: Float,
        /** 半径脉动幅度。 */
        val breathe: Float
    )

    private val blobs = arrayOf(
        Blob(colorOf(R.color.glass_blob_a, 0x593D6BFF), 0.62f, 0.30f, 0.16f, 0.00013f, 0.5f, 0.07f),
        Blob(colorOf(R.color.glass_blob_b, 0x40FF7BD5), 0.52f, 0.34f, 0.22f, -0.00010f, 2.4f, 0.05f),
        Blob(colorOf(R.color.brand_soft, 0x332C4A8F), 0.46f, 0.20f, 0.28f, 0.00007f, 4.1f, 0.09f)
    )

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var baseShader: LinearGradient? = null
    private val blobShaders = arrayOfNulls<RadialGradient>(3)
    /** 每团光的渐变半径：绘制圆必须用这个半径，否则渐变会在圆边上被硬切一刀。 */
    private val blobRadii = FloatArray(3)
    private var sweepShader: LinearGradient? = null

    /** 自定义背景图（已按屏幕降采样 + 模糊好）；null = 用自带彩光。 */
    private var photo: android.graphics.Bitmap? = null
    private val photoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 背景强度：0 淡 / 1 中 / 2 浓（对应压暗程度）。 */
    var dimLevel: Int = 1
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 换上用户选的背景图。
     *
     * 模糊策略：调用方只解码到「屏宽的四分之一」左右，这里再拉伸铺满整屏 ——
     * 双线性放大本身就是最便宜的高斯近似，视觉上够糊，而且**没有任何每帧开销**
     * （不像 RenderEffect 那样要在 GPU 上多做一遍离屏模糊）。
     * 玻璃卡片另有自己的半透明层，照片只要够"虚"就够了。
     */
    fun setBackgroundImage(bmp: android.graphics.Bitmap?) {
        photo = bmp
        photoPaint.reset()
        photoPaint.isAntiAlias = true
        photoPaint.isFilterBitmap = true
        invalidate()
    }

    /** 动效档位，由界面在 resume / 切风格时设置。 */
    var motionLevel: Int = LiquidGlass.MOTION_VIVID
        set(value) {
            if (field == value) return
            field = value
            syncClock()
            invalidate()
        }

    /**
     * 真·半透模式（v1.20.0）：系统窗口模糊可用时置 true。
     *
     * 此时窗口本身是透明的、后面由系统做磨砂，底光只画一层薄雾 + 光团，
     * 不再铺满不透明底色 —— 这才是「能看到后面、但糊掉」的通透感。
     */
    var seeThrough: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 列表滚动进度（0~1），用来做视差。 */
    var scrollFraction: Float = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (field == v) return
            field = v
            if (motionLevel == LiquidGlass.MOTION_OFF) invalidate()
        }

    private var timeMs = 0L
    private var registered = false

    /** 当前是否夜间（决定半透模式下压多厚的雾）。 */
    private val isNightMode: Boolean
        get() = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

    init {
        setWillNotDraw(false)
        // 只画不交互
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        baseShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            colorOf(R.color.glass_base_top, 0xFF171A46.toInt()),
            colorOf(R.color.glass_base_bottom, 0xFF2A1436.toInt()),
            Shader.TileMode.CLAMP
        )
        basePaint.shader = baseShader

        val base = w * 0.55f
        blobRadii[0] = base * 1.85f
        blobRadii[1] = base * 1.65f
        blobRadii[2] = base * 1.45f
        blobShaders[0] = radial(blobRadii[0], blobs[0].color)
        blobShaders[1] = radial(blobRadii[1], blobs[1].color)
        blobShaders[2] = radial(blobRadii[2], blobs[2].color)

        val sheen = colorOf(R.color.glass_sweep, 0x14FFFFFF)
        sweepShader = LinearGradient(
            -w * 0.4f, 0f, w * 0.4f, 0f,
            intArrayOf(Color.TRANSPARENT, sheen, Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        sweepPaint.shader = sweepShader
    }

    private fun radial(radius: Float, color: Int): RadialGradient = RadialGradient(
        0f, 0f, radius,
        intArrayOf(color, color and 0x00FFFFFF),
        floatArrayOf(0f, 1f),
        Shader.TileMode.CLAMP
    )

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 有自定义背景图时：铺图 → 按档位压暗/提亮 → 光团减弱（别把照片染成紫色）
        val ph = photo
        if (ph != null) {
            val scale = maxOf(w / ph.width, h / ph.height)
            val dw = ph.width * scale
            val dh = ph.height * scale
            val left = (w - dw) / 2f
            val top = (h - dh) / 2f
            canvas.drawBitmap(
                ph,
                android.graphics.Rect(0, 0, ph.width, ph.height),
                android.graphics.RectF(left, top, left + dw, top + dh),
                photoPaint
            )
            // 照片比自带彩光"亮"得多，卡片是半透的，压不暗就没法读字。
            // 三档都做了压暗（不是提亮）：淡只留照片轮廓，浓几乎只剩明暗。
            dimPaint.color = when (dimLevel) {
                0 -> 0x66000814          // 淡
                2 -> 0xD9000A18.toInt()  // 浓
                else -> 0x99000814.toInt() // 中
            }
            canvas.drawRect(0f, 0f, w, h, dimPaint)
        }

        // 半透模式下只压一层很薄的雾。
        //
        // 这一层浓度是「通透感」和「可读性」的唯一平衡点：
        //   · 夜间用的 bg_top 本身是深蓝（#0B0D12），之前固定 84 的浓度等于把
        //     系统磨砂后的壁纸整体压暗成深蓝 —— 看起来就是「一块深色贴纸」，
        //     完全看不出后面有东西（真机截图已确认）。
        //   · 现在按明暗分开：夜间几乎不加雾（40/255≈16%），白天才需要压亮
        //     （96/255≈38%），两端都能保住卡片里的文字对比度。
        // 系统窗口模糊能透出壁纸时（少数 ROM 真的会），留出一点；透不出来时
        // 这层底色本身就是「玻璃后面的彩光」，所以不追求全透，只保留层次。
        if (photo == null) {
            basePaint.alpha = when {
                !seeThrough -> 255
                isNightMode -> 214
                else -> 226
            }
            canvas.drawRect(0f, 0f, w, h, basePaint)
            basePaint.alpha = 255
        }

        val moving = motionLevel != LiquidGlass.MOTION_OFF
        val t = if (moving) timeMs.toFloat() else 4200f
        // 视差：列表往下滚，光斑整体往上走一点点
        val parallax = -scrollFraction * h * 0.18f

        for (i in blobs.indices) {
            val b = blobs[i]
            val r = blobShaders[i] ?: continue
            val angle = t * b.speed + b.phase
            val cx = w * (0.5f + cos(angle) * b.orbitX)
            val cy = h * (0.42f + sin(angle * 0.9f + 0.7f) * b.orbitY) + parallax
            val scale = 1f + if (moving) sin(t * 0.00021f + b.phase) * b.breathe else 0f
            blobPaint.shader = r
            // 有照片时把光团压到 55%，只当"环境光"，别把照片染成一整片紫
            blobPaint.alpha = if (photo != null) 140 else 255
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(scale, scale)
            // 用渐变自身的半径画圆：渐变正好在圆周处收到全透明，不会出现硬边
            canvas.drawCircle(0f, 0f, blobRadii[i], blobPaint)
            canvas.restore()
        }

        // 偶发扫光：9 秒一趟，斜着掠过去
        if (moving && motionLevel == LiquidGlass.MOTION_VIVID) {
            val p = ((t % 9000f) / 9000f)
            if (p > 0.05f && p < 0.6f) {
                val e = (p - 0.05f) / 0.55f
                val alpha = (sin(e * Math.PI).toFloat()).coerceIn(0f, 1f) * 0.55f
                canvas.save()
                sweepPaint.alpha = (alpha * 255f).toInt()
                canvas.rotate(-14f, w / 2f, h / 2f)
                canvas.translate(-w * 0.9f + e * w * 2.4f, 0f)
                canvas.drawRect(-w * 0.4f, 0f, w * 0.4f, h * 1.6f, sweepPaint)
                canvas.restore()
            }
        }
    }

    // ------------------------------------------------------------------ 时钟挂钩

    override fun onLiquidFrame(t: Long, dt: Long) {
        timeMs += dt
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncClock()
    }

    override fun onDetachedFromWindow() {
        unregisterClock()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncClock()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncClock()
    }

    private fun syncClock() {
        val want = motionLevel != LiquidGlass.MOTION_OFF &&
                isAttachedToWindow &&
                visibility == VISIBLE &&
                windowVisibility == VISIBLE
        if (want && !registered) {
            registered = true
            LiquidGlass.register(this)
        } else if (!want && registered) {
            unregisterClock()
        }
    }

    private fun unregisterClock() {
        if (!registered) return
        registered = false
        LiquidGlass.unregister(this)
    }

    private fun colorOf(id: Int, fallback: Int): Int =
        runCatching { context.getColor(id) }.getOrDefault(fallback)
}
