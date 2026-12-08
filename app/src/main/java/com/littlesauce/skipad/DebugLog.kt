package com.littlesauce.skipad

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 极简内存环形日志。服务于无障碍进程与 UI 同进程，不需要跨进程传输。
 * 只在内存里留最近 300 条，不做任何持久化。
 */
object DebugLog {

    private const val MAX = 300

    private val buffer = ArrayDeque<String>()
    private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /**
     * 单调递增的序号。给「只看我这次操作之后的日志」用。
     *
     * v1.23.1 修：以前用 `dump().drop(markSize)`，缓冲只有 300 条，压测或长时间
     * 使用后标号早就饱和/回绕，drop 之后剩空列表 → 模拟跳广告每一项都判成
     * 「服务完全没有动作」，这就是「跑过一次压测，之后所有模拟全部报错」的真正原因。
     * 现在按序号切片，跟缓冲是否回绕无关。
     */
    @Volatile
    private var seq = 0L

    // v1.23.2：时间戳按秒缓存。以前每行都 new Date() + SimpleDateFormat.format，
    // 而且 format 是 synchronized 的 —— 一拍 4~5 行日志全挤在主线程上抢同一把锁。
    private var stampSec = 0L
    private var stampText = ""

    @Synchronized
    private fun stamp(): String {
        val sec = System.currentTimeMillis() / 1000
        if (sec != stampSec) {
            stampSec = sec
            stampText = format.format(Date(sec * 1000))
        }
        return stampText
    }

    @Synchronized
    fun add(tag: String, message: String) {
        if (buffer.size >= MAX) buffer.removeFirst()
        seq++
        buffer.addLast("${stamp()} [$tag] $message")
        Log.d("SkipAd", "[$tag] $message")
        // 开了「持续记录」就同时落盘，进程重启也不丢
        Capture.line(tag, message)
    }

    /** 取当前序号：之后用 [since] 就能拿到这之后新写进来的行。 */
    @Synchronized
    fun mark(): Long = seq

    /** 序号 [from] 之后写入的行；缓冲被挤掉的旧行自然拿不到。 */
    @Synchronized
    fun since(from: Long): List<String> {
        val behind = (seq - from).toInt().coerceAtLeast(0)
        if (behind == 0) return emptyList()
        val n = behind.coerceAtMost(buffer.size)
        return buffer.toList().takeLast(n)
    }

    @Synchronized
    fun dump(): List<String> = buffer.toList()

    @Synchronized
    fun latest(): String = buffer.lastOrNull() ?: "（暂无记录）"

}
