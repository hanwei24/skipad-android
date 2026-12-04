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

    @Synchronized
    fun add(tag: String, message: String) {
        if (buffer.size >= MAX) buffer.removeFirst()
        buffer.addLast("${format.format(Date())} [$tag] $message")
        Log.d("SkipAd", "[$tag] $message")
        // 开了「持续记录」就同时落盘，进程重启也不丢
        Capture.line(tag, message)
    }

    @Synchronized
    fun dump(): List<String> = buffer.toList()

    @Synchronized
    fun latest(): String = buffer.lastOrNull() ?: "（暂无记录）"

    @Synchronized
    fun clear() {
        buffer.clear()
    }
}
