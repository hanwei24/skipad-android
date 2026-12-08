package com.littlesauce.skipad

import android.content.Context

/**
 * 本机成功率统计（v1.24.6）。
 *
 * 以前没人能回答「这东西到底跳掉了多少」—— 压测只证明七种人造形态能过，
 * 真机上一个数字都没有。这里只存三个整数：真正送达的点击次数、判定成功的次数、
 * 最近一次成功的时间。全部在本机 SharedPreferences 里，不上报、不联网
 * （离线包连 INTERNET 权限都没有）。
 */
object Stats {

    private const val FILE = "stats"
    private const val KEY_ATTEMPTS = "attempts"
    private const val KEY_HITS = "hits"
    private const val KEY_LAST_HIT = "lastHitAt"

    fun attempts(ctx: Context): Int = prefs(ctx).getInt(KEY_ATTEMPTS, 0)

    fun hits(ctx: Context): Int = prefs(ctx).getInt(KEY_HITS, 0)

    fun lastHitAt(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_HIT, 0L)

    /** 手势真的送达系统时记一次（被取消的不算，那不是我们的点击）。 */
    fun noteAttempt(ctx: Context) {
        val p = prefs(ctx)
        p.edit().putInt(KEY_ATTEMPTS, p.getInt(KEY_ATTEMPTS, 0) + 1).apply()
    }

    /** 判定为跳过成功时记一次。 */
    fun noteHit(ctx: Context, at: Long) {
        val p = prefs(ctx)
        p.edit()
            .putInt(KEY_HITS, p.getInt(KEY_HITS, 0) + 1)
            .putLong(KEY_LAST_HIT, at)
            .apply()
    }

    /** 一行摘要，给「当前屏幕诊断」用。没有任何记录时如实说还没有。 */
    fun summary(ctx: Context): String {
        val a = attempts(ctx)
        val h = hits(ctx)
        if (a == 0 && h == 0) return "跳过统计：还没有点击记录"
        val rate = if (a > 0) (h * 100f / a).toInt().coerceIn(0, 100) else 0
        return "跳过统计：已跳过 $h 次｜送达点击 $a 次｜成功率 $rate%"
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
