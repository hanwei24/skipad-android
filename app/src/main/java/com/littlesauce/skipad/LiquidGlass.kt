package com.littlesauce.skipad

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Choreographer

/**
 * 液态玻璃的「液态时钟」（v1.19.0）。
 *
 * 之前那套玻璃是死的：底光是一次性绘制上去的静态渐变，卡片就是一块半透明矩形，
 * 所以看起来「像磨砂塑料」而不是「液态玻璃」。真正让它动起来需要一个统一的帧时钟：
 *
 *   · 所有参与动效的 View 都注册到这里，**只跑一条 Choreographer 回调**
 *     （每个 View 各自 postOnAnimation 会在 120Hz 屏上把主线程塞满）；
 *   · 帧率由动效档位决定（灵动 60fps / 柔和 30fps / 关闭 不动），
 *     并且尊重系统的「移除动画」开关和低电量模式；
 *   · 界面不可见（切后台、锁屏、recreate 中间态）立即停帧，不留后台耗电。
 *
 * 这里只管节拍，具体画什么由 [LiquidBackdropView] 和 [GlassSheenView] 决定。
 */
object LiquidGlass {

    const val MOTION_OFF = 0
    const val MOTION_SOFT = 1
    const val MOTION_VIVID = 2

    /** 动画帧间隔（毫秒）。0 表示不定帧。 */
    private var intervalMs = 16L

    /** 界面是否在前台。false 时整条时钟停掉（只给本文件用，对外走 [setActive]）。 */
    @Volatile
    private var active: Boolean = false

    fun isActive(): Boolean = active

    /**
     * 当前应当使用的动效档位。
     *
     * 系统层面有两个「别动」的信号必须尊重，否则用户会觉得这应用在偷电：
     *   · 开发者选项 / 无障碍里把动画时长缩放调成 0（"移除动画"）
     *   · 省电模式
     * 命中任一条就降级到「柔和」，再命中「移除动画」就直接静止。
     */
    fun motion(ctx: Context): Int {
        val wanted = Prefs.glassMotion(ctx)
        if (wanted == MOTION_OFF) return MOTION_OFF
        if (animationsDisabled(ctx)) return MOTION_OFF
        if (isPowerSave(ctx)) return MOTION_SOFT
        return wanted
    }

    fun frameIntervalMs(ctx: Context): Long = when (motion(ctx)) {
        MOTION_VIVID -> 16L
        MOTION_SOFT -> 34L
        else -> 0L
    }

    private fun animationsDisabled(ctx: Context): Boolean = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private fun isPowerSave(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(PowerManager::class.java)
        pm != null && pm.isPowerSaveMode
    }.getOrDefault(false)

    /** 从 Activity 调：进入/离开前台时整体启停。 */
    fun setActive(on: Boolean) {
        active = on
        LiquidClock.reschedule()
    }

    // ------------------------------------------------------------------ 时钟

    interface Frame {
        /** [t] 是单调毫秒；[dt] 是本帧间隔，用来做与帧率无关的插值。 */
        fun onLiquidFrame(t: Long, dt: Long)
    }

    private object LiquidClock {

        private val frames = LinkedHashSet<Frame>()
        private var posted = false
        private var lastEmitAt = 0L
        private var lastFrameAt = 0L

        private val callback = Choreographer.FrameCallback { frameTimeNanos ->
            posted = false
            if (!active || frames.isEmpty()) return@FrameCallback
            val now = frameTimeNanos / 1_000_000L
            val since = if (lastEmitAt == 0L) Long.MAX_VALUE else now - lastEmitAt
            if (since >= intervalMs) {
                val dt = if (lastFrameAt == 0L) 16L else (now - lastFrameAt).coerceIn(1L, 48L)
                lastEmitAt = now
                lastFrameAt = now
                // 复制一份再遍历：回调里可能会注册/注销（滚动引起的懒加载）
                for (f in frames.toList()) {
                    runCatching { f.onLiquidFrame(now, dt) }
                }
            }
            reschedule()
        }

        fun add(f: Frame) {
            frames.add(f)
            reschedule()
        }

        fun remove(f: Frame) {
            frames.remove(f)
            if (frames.isEmpty()) lastEmitAt = 0L
        }

        fun reschedule() {
            if (posted) return
            if (!active || frames.isEmpty() || intervalMs <= 0L) return
            posted = true
            lastEmitAt = 0L
            Choreographer.getInstance().postFrameCallback(callback)
        }
    }

    /** 由界面在 onResume 时按当前档位刷新节拍。 */
    fun refreshPacing(ctx: Context) {
        intervalMs = frameIntervalMs(ctx)
        LiquidClock.reschedule()
    }

    internal fun register(f: Frame) = LiquidClock.add(f)

    internal fun unregister(f: Frame) = LiquidClock.remove(f)

    /** 设备是否 12+（真实背景模糊 RenderEffect 可用）。目前只在说明里用到。 */
    fun canBlurBackdrop(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
}
