package com.littlesauce.skipad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import com.google.android.material.card.MaterialCardView
import kotlin.math.sin

/**
 * 液态玻璃卡片层（v1.20.2，对齐 iOS 26 Liquid Glass 的观感）。
 *
 * 只靠"半透明白块"是做不出玻璃的。iOS 那套材质真正让人眼认出来的是四件事：
 *
 *   1. **边缘镜面高光**：圆角轮廓上有一圈 1~1.5dp 的亮边，且**上亮下暗**
 *      ——光从上方来，顶边几乎纯白，底边只留一点点反光；
 *   2. **厚度 / 折射带**：紧贴高光内侧还有一圈很淡的明暗过渡（玻璃的"体"），
 *      让边缘看起来是有厚度的实体，而不是一张贴纸；
 *   3. **顶部受光**：面儿上靠近上沿有一道柔和的提亮，越往下越透；
 *   4. **按压反馈**：按下时整块轻微缩小 + 提亮，松手回弹（不是系统 ripple）。
 *
 * 这四层全部是纯色 / 线性渐变填充，不采样背景像素、不做实时模糊，
 * 所以每张卡片每帧只是几次带圆角裁剪的填充 —— 比真正的 backdrop blur 便宜一个数量级。
 */
class GlassSheenView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), LiquidGlass.Frame {

    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bevelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rect = RectF()
    private val clip = Path()

    private var radiusPx = dp(24f)
    private var sheenSpan = 1f

    private var specularShader: LinearGradient? = null
    private var innerRimShader: LinearGradient? = null
    private var bevelShader: LinearGradient? = null
    private var topGlowShader: LinearGradient? = null
    private var sheenShader: LinearGradient? = null

    var motionLevel: Int = LiquidGlass.MOTION_VIVID
        set(value) {
            if (field == value) return
            field = value
            syncClock()
            invalidate()
        }

    private var timeMs = 0L
    private var press = 0f
    private var registered = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun cornerRadiusPx(v: Float) {
        if (radiusPx == v) return
        radiusPx = v
        rebuild()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
    }

    private fun rebuild() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        rect.set(0f, 0f, w, h)
        clip.reset()
        clip.addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW)

        // 1) 外圈镜面高光：左上亮 → 右下几乎无（光从上方来）
        specularShader = LinearGradient(
            -w * 0.15f, -h * 0.15f, w * 1.05f, h * 1.15f,
            intArrayOf(0xE6FFFFFF.toInt(), 0x66FFFFFF, 0x0DFFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.18f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        // 2) 内圈折射：右下侧补一点亮，形成"厚玻璃"包边
        innerRimShader = LinearGradient(
            w, h, 0f, 0f,
            intArrayOf(0x59FFFFFF, 0x12FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        // 3) 厚度带：贴边一圈非常淡的白，向内衰减
        bevelShader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0x1FFFFFFF, 0x0AFFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP
        )
        // 4) 顶部受光
        topGlowShader = LinearGradient(
            0f, 0f, 0f, h * 0.42f,
            intArrayOf(0x1FFFFFFF, 0x0AFFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        // 5) 流动高光
        sheenSpan = w * 0.5f
        sheenShader = LinearGradient(
            -sheenSpan, 0f, sheenSpan, h * 0.3f,
            intArrayOf(Color.TRANSPARENT, 0x1FFFFFFF, Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val moving = motionLevel != LiquidGlass.MOTION_OFF
        val t = if (moving) timeMs.toFloat() else 3000f
        val w = width.toFloat()
        val h = height.toFloat()

        canvas.save()
        canvas.clipPath(clip)

        // 顶部受光（面儿上的柔和提亮）
        topGlowShader?.let {
            topGlowPaint.shader = it
            canvas.drawRect(rect, topGlowPaint)
        }

        // 厚度带：贴边一圈淡白 + 圆角裁剪，读起来像玻璃有体
        bevelShader?.let {
            bevelPaint.shader = it
            bevelPaint.alpha = 190
            canvas.drawRoundRect(
                rect.left + dp(1.4f), rect.top + dp(1.4f),
                rect.right - dp(1.4f), rect.bottom - dp(1.4f),
                radiusPx, radiusPx, bevelPaint
            )
        }

        // 流动高光（很淡，7 秒一趟）
        if (moving) {
            sheenShader?.let { sh ->
                val period = 7000f
                val p = (t % period) / period
                val e = (if (p < 0.5f) p else 1f - p) * 2f
                val x = -sheenSpan * 1.2f + e * (w + sheenSpan * 2.4f)
                sheenPaint.shader = sh
                sheenPaint.alpha = (26 + 54 * e).toInt().coerceIn(0, 255)
                canvas.save()
                canvas.translate(x, 0f)
                canvas.rotate(-12f, sheenSpan, h / 2f)
                canvas.drawRect(-sheenSpan, 0f, sheenSpan, h, sheenPaint)
                canvas.restore()
            }
        }

        // 按压提亮
        if (press > 0.01f) {
            pressPaint.shader = null
            pressPaint.color = Color.WHITE
            pressPaint.alpha = (press * 24).toInt().coerceIn(0, 255)
            canvas.drawRect(rect, pressPaint)
        }

        // 内圈折射（右下补光）：先画在内侧，再被外圈高光压住边缘
        innerRimShader?.let {
            innerRimPaint.shader = it
            innerRimPaint.strokeWidth = dp(2.6f)
            innerRimPaint.alpha = 170
            canvas.drawRoundRect(
                rect.left + dp(2.4f), rect.top + dp(2.4f),
                rect.right - dp(2.4f), rect.bottom - dp(2.4f),
                radiusPx - dp(1.4f), radiusPx - dp(1.4f), innerRimPaint
            )
        }

        // 外圈镜面高光：1.2dp 的亮边，呼吸一点点（玻璃在动）
        specularShader?.let {
            val breathe = if (moving) 0.82f + 0.18f * sin(t * 0.00075f) else 0.9f
            specularPaint.shader = it
            specularPaint.strokeWidth = dp(1.2f)
            specularPaint.alpha = (255 * breathe).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(
                rect.left + dp(0.7f), rect.top + dp(0.7f),
                rect.right - dp(0.7f), rect.bottom - dp(0.7f),
                radiusPx, radiusPx, specularPaint
            )
        }

        canvas.restore()
    }

    /** 由卡片的触摸状态驱动（按下去像玻璃被压了一下）。 */
    fun setPressedAmount(v: Float) {
        if (press == v) return
        press = v.coerceIn(0f, 1f)
        invalidate()
    }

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
            registered = false
            LiquidGlass.unregister(this)
        }
    }

    private fun unregisterClock() {
        if (!registered) return
        registered = false
        LiquidGlass.unregister(this)
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        private const val TAG_GLASS = "skipad_glass_sheen"

        /**
         * 给一棵已经 inflate 好的视图树里所有圆角卡片盖上玻璃层。
         *
         * 只在液态玻璃模式下调用；同一个卡片重复调用不会叠加（靠 tag 判重）。
         */
        @android.annotation.SuppressLint("ClickableViewAccessibility") // 只读触摸状态，不抢点击
        fun decorate(root: View, motionLevel: Int) {
            if (root is MaterialCardView) {
                if (root.getTag(R.id.glass_sheen_tag) == TAG_GLASS) {
                    syncAll(root, motionLevel)
                } else if (root.radius > 0f) {
                    val sheen = GlassSheenView(root.context).apply {
                        this.motionLevel = motionLevel
                        cornerRadiusPx(root.radius)
                    }
                    root.addView(
                        sheen,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    root.setTag(R.id.glass_sheen_tag, TAG_GLASS)
                    // iOS 那种"按下去玻璃被压扁一下"的反馈：轻微缩放 + 提亮
                    root.setOnTouchListener { v, e ->
                        when (e.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                sheen.setPressedAmount(1f)
                                v.animate().scaleX(0.985f).scaleY(0.985f)
                                    .setDuration(120L).start()
                            }

                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_CANCEL -> {
                                sheen.setPressedAmount(0f)
                                v.animate().scaleX(1f).scaleY(1f)
                                    .setDuration(220L).start()
                            }
                        }
                        false
                    }
                }
            }
            if (root is ViewGroup) {
                for (i in 0 until root.childCount) decorate(root.getChildAt(i), motionLevel)
            }
        }

        private fun syncAll(card: MaterialCardView, motionLevel: Int) {
            for (i in 0 until card.childCount) {
                (card.getChildAt(i) as? GlassSheenView)?.motionLevel = motionLevel
            }
        }
    }
}
