package com.littlesauce.skipad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.max

/**
 * 底部提示气泡（v1.24.4 从 [SkipAdService] 抽出来的第一种「自带状态」的 UI）。
 *
 * 抽出来的理由不是行数，是**状态**：气泡有「当前有没有挂着 / 现在是第几代 / 上一句是什么」
 * 三份状态，以前它们和扫描相关的 60 多个字段挤在同一个类里，谁都能改、改错没人发现。
 * 现在这三份状态归它自己管，外面只能 [show] / [hide]。
 *
 * 行为与 v1.24.3 逐字一致（位置、动画、去重、复用都在）：
 * - 位置：`Gravity.BOTTOM or CENTER_HORIZONTAL`，`y = max(screenH*0.085, 64dp)`，
 *   紧贴底部手势栏上方，四种状态同一个位置。
 * - 复用：屏幕上已有气泡时**只改文字和图标并重新计时**，不 remove + add（会闪），
 *   也不会并排出现两条。「没跳过 → 冷静 → 让开」连着来时后一条直接替换前一条。
 * - 去重：同一句话 [SkipTuning.BUBBLE_DEDUPE_MS] 内重复触发直接丢掉。
 */
class BubbleUi(
    private val ctx: Context,
    private val main: Handler,
    /** 屏幕尺寸（px）。由服务提供，因为它要跟着旋转/折叠屏重新量。 */
    private val screenSize: () -> Pair<Int, Int>
) {

    private var view: View? = null

    /** 代号：每换一次内容 +1，到点的隐藏回调发现代号变了就闭嘴。 */
    private var token = 0

    private var lastText = ""
    private var lastAt = 0L

    /** 现在屏幕底部是不是正挂着一条气泡。反馈提示条用它来避让，免得两条叠在一起。 */
    val isShowing: Boolean get() = view != null

    /**
     * 显示（或就地替换）一条气泡。
     *
     * @param text 文案
     * @param iconRes 左侧图标，默认绿色对勾
     * @param holdMs 停留时长，到点淡出
     */
    fun show(text: String, iconRes: Int = R.drawable.ic_check, holdMs: Long = SkipTuning.BUBBLE_MS_SKIP) {
        val now = System.currentTimeMillis()
        if (text == lastText && now - lastAt < SkipTuning.BUBBLE_DEDUPE_MS) return
        lastText = text
        lastAt = now

        val live = view
        if (live != null) {
            runCatching {
                live.findViewById<TextView>(R.id.tvToastText)?.text = text
                live.findViewById<ImageView>(R.id.imgToastIcon)?.setImageResource(iconRes)
            }
            hideAfter(live, holdMs)
            DebugLog.add("BUBBLE", "气泡复用：$text")
            return
        }
        mount(text, iconRes, holdMs)
    }

    /** 立刻收掉（服务断开、校验不通过、销毁时调用）。 */
    fun hide() {
        token++
        val v = view ?: return
        view = null
        runCatching { ctx.getSystemService(WindowManager::class.java)?.removeView(v) }
    }

    @SuppressLint("InflateParams")
    private fun mount(text: String, iconRes: Int, holdMs: Long) {
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return

        val v = runCatching {
            LayoutInflater.from(ctx).inflate(R.layout.view_skip_toast, null)
        }.getOrNull() ?: return

        runCatching {
            v.findViewById<TextView>(R.id.tvToastText)?.text = text
            v.findViewById<ImageView>(R.id.imgToastIcon)?.setImageResource(iconRes)
        }

        val (w, h) = screenSize()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // 贴近底部手势栏，留出一指宽度
            y = max((h * 0.085f).toInt(), dp(ctx, 64))
        }

        val added = runCatching {
            wm.addView(v, lp)
            true
        }.getOrDefault(false)
        if (!added) {
            DebugLog.add("BUBBLE", "气泡挂载失败")
            return
        }

        view = v
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(150L).start()
        // 留个痕：排查「跳过成功了但没看到提示」时，能区分「没调用」和「调了没显示」
        DebugLog.add("BUBBLE", "已弹出气泡：$text")
        hideAfter(v, holdMs)
    }

    /**
     * 到点淡出。
     *
     * 每次调用都 +1 代号：后一次覆盖前一次的定时器，避免「复用之后被上一条的旧定时器提前收掉」
     * 这种只有连点才会出现的诡异闪烁。
     */
    private fun hideAfter(target: View, holdMs: Long) {
        val myToken = ++token
        main.postDelayed({
            if (myToken != token) return@postDelayed
            target.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    if (myToken == token) hide()
                }
                .start()
        }, holdMs)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
