package com.littlesauce.skipad

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 持续记录（v1.14.0，手动开关，默认关闭）。
 *
 * 目的：DebugLog 是内存环形缓冲（300 条），进程一重启就没了；DiagDump 只在窗口切换时
 * 写一次现场。要复现「某个应用偶尔跳不过」，需要一份**跨进程、跨重启**的连续日志。
 *
 * 打开后：
 *   - 所有 [DebugLog] 行（含 CLICK / FAIL / BLIND / LEARN / RULE 等）都追加进文件；
 *   - 每个广告页/广告容器窗口额外落 1~2 份完整无障碍树（含所有窗口）；
 *   - 文件放在外部私有目录，`adb pull` 直接取，不用 root：
 *
 *       /sdcard/Android/data/<包名>/files/capture/session-<时间>.log
 *
 * 单文件超过 4MB 自动滚动，最多留 4 个文件，不会写爆存储。
 */
object Capture {

    private const val DIR = "capture"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val MAX_FILES = 4

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    private var out: BufferedWriter? = null
    private var current: File? = null

    @Volatile
    private var active = false

    fun isActive(): Boolean = active

    fun dir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, DIR).apply { mkdirs() }

    // ------------------------------------------------------------------ 开关

    fun start(c: Context, header: String): String {
        synchronized(lock) {
            if (active && out != null) return current?.absolutePath ?: ""
            val d = dir(c)
            rotateIfNeeded(d)
            val f = File(d, "session-${stamp()}.log")
            return runCatching {
                out = BufferedWriter(FileWriter(f, true))
                current = f
                active = true
                write(header)
                f.absolutePath
            }.getOrElse {
                out = null
                current = null
                active = false
                ""
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching { out?.flush(); out?.close() }
            out = null
            active = false
        }
    }

    /** 由 DebugLog 调用；未开启时是空转。 */
    fun line(tag: String, msg: String) {
        if (!active) return
        write("${timeFmt.format(Date())} [$tag] $msg")
    }

    private fun write(text: String) {
        synchronized(lock) {
            val w = out ?: return
            runCatching {
                w.write(text)
                if (!text.endsWith("\n")) w.write("\n")
                w.flush()
            }
        }
    }

    // ------------------------------------------------------------------ 维护

    private fun rotateIfNeeded(d: File) {
        val files = d.listFiles()?.sortedBy { it.lastModified() } ?: return
        files.forEach { if (it.length() > MAX_BYTES) it.renameTo(File(d, it.name + ".old")) }
        val all = d.listFiles()?.sortedBy { it.lastModified() } ?: return
        if (all.size > MAX_FILES) all.take(all.size - MAX_FILES).forEach { it.delete() }
    }

    private fun stamp(): String = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())

    fun info(c: Context): String {
        val d = dir(c)
        val files = d.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) return "还没有记录文件"
        return buildString {
            append("状态：").append(if (active) "记录中" else "未开启").append('\n')
            append("目录：").append(d.absolutePath).append("\n\n")
            files.take(5).forEach {
                append(it.name).append("  ")
                append(it.length() / 1024).append(" KB\n")
            }
            append("\n取日志：\n")
            append("adb pull ").append(d.absolutePath).append("/")
        }
    }

    fun clear(c: Context) {
        stop()
        dir(c).listFiles()?.forEach { it.delete() }
    }
}

/** 版本号读取（各 flavor 都没有 BuildConfig.VERSION_NAME 的稳定访问方式，这里走 PackageManager）。 */
object BuildConfigCompat {
    fun versionName(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    }.getOrDefault("")
}
