package com.littlesauce.skipad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * 品牌记号（v1.21.0）。
 *
 * 图标、开屏动画、引导页头部用的是**同一套几何**：
 *   三条速度线 → 两个圆头 V 形箭头 → 一个焦点光点。
 * 这样启动时看到的东西和桌面上那个图标是同一个东西，不是"另画一个 logo"。
 *
 * 坐标基于 108×108 的设计框（和 `ic_launcher_foreground.xml` 一致）。
 */
object LogoMark {

    const val BOX = 108f

    /** 把「速度线」的进度 [lines] 和「箭头」的进度 [chevrons] 分开，才能做出先后节奏。 */
    fun draw(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        lines: Float = 1f,
        chevrons: Float = 1f,
        glow: Float = 1f
    ) {
        val k = size / BOX
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        fun tx(x: Float) = cx + (x - BOX / 2f) * k
        fun ty(y: Float) = cy + (y - BOX / 2f) * k

        // ---- 速度线：从左侧划进来（lines 0→1）
        val lineAlpha = (lines.coerceIn(0f, 1f) * 255).toInt()
        val shift = (1f - lines.coerceIn(0f, 1f)) * -14f
        val rows = arrayOf(
            Triple(40f, 4.5f, 0.7f), Triple(54f, 5f, 1f), Triple(68f, 4.5f, 0.7f)
        )
        rows.forEachIndexed { i, row ->
            val y = row.first
            val w = row.second
            p.color = if (i == 1) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt()
            p.alpha = (lineAlpha * row.third).toInt().coerceIn(0, 255)
            p.strokeWidth = w * k
            val startX = 26f + shift
            val endX = 38f + shift * 1.4f
            canvas.drawLine(tx(startX), ty(y), tx(endX), ty(y), p)
        }

        // ---- 焦点光：箭头之间的一点高光
        if (glow > 0.01f) {
            val r = 12f * k
            val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = android.graphics.RadialGradient(
                    tx(58f), ty(54f), r,
                    intArrayOf(0xFFFFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
                alpha = (glow.coerceIn(0f, 1f) * 255).toInt()
            }
            canvas.drawCircle(tx(58f), ty(54f), r, gp)
        }

        // ---- 两个 V：带一点弹性缩放，先后入场（chevrons 0→1）
        val c = chevrons.coerceIn(0f, 1f)
        val ease = 1f - (1f - c) * (1f - c)          // easeOutQuad
        val pop = 0.82f + 0.18f * ease
        val slide = (1f - ease) * 10f

        fun chevron(x0: Float, x1: Float, alpha: Int) {
            p.color = Color.WHITE
            p.alpha = (alpha * ease).toInt().coerceIn(0, 255)
            p.strokeWidth = 9f * k
            canvas.save()
            canvas.scale(pop, pop, cx, cy)
            canvas.drawPath(
                android.graphics.Path().apply {
                    moveTo(tx(x0 + slide), ty(38f))
                    lineTo(tx(x1 + slide), ty(54f))
                    lineTo(tx(x0 + slide), ty(70f))
                },
                p
            )
            canvas.restore()
        }

        chevron(50f, 64f, 0xD9)
        chevron(66f, 80f, 0xFF)
    }
}

/** 开屏里的 logo：自己驱动动画，进度由外部推进到 1。 */
class LogoMarkView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 0..1 = 三道速度线入场；0..1 = 两个 V 入场。 */
    var lines: Float = 0f
        set(v) {
            field = v
            invalidate()
        }

    var chevrons: Float = 0f
        set(v) {
            field = v
            invalidate()
        }

    var glow: Float = 0f
        set(v) {
            field = v
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat() * 0.72f
        LogoMark.draw(canvas, width / 2f, height / 2f, s, lines, chevrons, glow)
    }

    /** 引导页这类"非开屏"场景自己驱动一下入场（开屏是统一时间轴驱动的）。 */
    fun animateLines(to: Float, duration: Long, startDelay: Long = 0L) {
        android.animation.ValueAnimator.ofFloat(lines, to).apply {
            this.duration = duration
            this.startDelay = startDelay
            addUpdateListener { lines = it.animatedValue as Float }
            start()
        }
    }

    fun animateChevrons(to: Float, duration: Long, startDelay: Long = 0L) {
        android.animation.ValueAnimator.ofFloat(chevrons, to).apply {
            this.duration = duration
            this.startDelay = startDelay
            addUpdateListener { chevrons = it.animatedValue as Float }
            start()
        }
    }
}

/**
 * 开屏进度条：圆角细轨 + 渐变填充 + 一道跟着走的亮头。
 * 不用系统 ProgressBar，是为了和图标/整页视觉同一套语言。
 */
class SplashProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var progress: Float = 0f
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val head = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shader: LinearGradient? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(0xFF6E93FF.toInt(), 0xFF9B5BFF.toInt(), 0xFFFF7BD5.toInt()),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2f
        track.color = 0x33FFFFFF
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, track)

        val w = width * progress
        if (w > 0.5f) {
            fill.shader = shader
            canvas.drawRoundRect(0f, 0f, w, h, r, r, fill)
            // 亮头：跟着进度走的一团高光
            head.color = 0x99FFFFFF.toInt()
            canvas.drawCircle(w - r, h / 2f, r * 0.85f, head)
        }
    }
}
