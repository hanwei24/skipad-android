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

    /**
     * v1.23.2：改成异步落盘。
     *
     * 以前每写一行就 `flush()` 一次，而且是在无障碍服务的主线程上 —— 开着「持续记录」
     * 时一拍能写 4~5 行，等于每 110ms 就同步刷 4~5 次磁盘。真机表现就是开屏那两秒
     * 明显卡顿、跳过提示要等一会儿才出来。
     *
     * 现在：主线程只往队列里塞字符串（几乎零成本），单独的 writer 线程每 250ms
     * 批量 flush 一次。退出时 [stop] 会把队列排空。
     */
    private val queue = java.util.concurrent.LinkedBlockingQueue<String>(4096)
    private var writer: Thread? = null

    /**
     * v1.24.13 R10：可以扔到 writer 线程上干的活。
     *
     * 起因是 DiagDump.describe(root)：一趟几百个节点的 text / id / bounds 取用 + 拼串，
     * 单份十几毫秒，而它原来就跑在无障碍回调那条主线程上 —— 和一拍扫描抢同一根线程。
     * 现在主线程只交一个闭包（顺手把 roots 的引用带走），拼串与落盘都在 writer 线程做。
     *
     * 容量 64：只是诊断用的树 dump（4 秒最多一份），真塞满说明磁盘已经跟不上，丢掉即可。
     */
    private val tasks = java.util.concurrent.LinkedBlockingQueue<() -> Unit>(64)

    /** 主线程只做「入队」，不做任何字符串拼接。 */
    fun task(block: () -> Unit) {
        if (!active) return
        tasks.offer(block)
    }

    @Volatile
    private var stopping = false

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
                startWriter(f)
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
        stopping = true
        runCatching { writer?.join(600) }
        writer = null
        runCatching { out?.flush(); out?.close() }
        out = null
        active = false
    }

    /** 由 DebugLog 调用；未开启时是空转。 */
    fun line(tag: String, msg: String) {
        if (!active) return
        write("${timeFmt.format(Date())} [$tag] $msg")
    }

    private fun write(text: String) {
        // 主线程只入队；满了就丢（宁可少一行日志，也不卡住服务）
        if (!active) return
        queue.offer(text)
    }

    private fun startWriter(f: File) {
        stopping = false
        writer = Thread({
            val sb = StringBuilder(8192)
            while (!stopping || queue.isNotEmpty() || tasks.isNotEmpty()) {
                // 先把排队的重活干完（树 dump）：干完它会往 queue 里塞若干行。
                while (true) {
                    val job = tasks.poll() ?: break
                    runCatching { job() }
                }
                val line = runCatching {
                    if (tasks.isNotEmpty()) null
                    else queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                }.getOrNull()
                if (line != null) {
                    sb.append(line)
                    if (!line.endsWith("\n")) sb.append('\n')
                }
                // 攒到一批或队列空了再刷
                if (sb.isNotEmpty() && (queue.isEmpty() || sb.length > 4096)) {
                    runCatching {
                        java.io.FileWriter(f, true).use { w ->
                            w.write(sb.toString())
                        }
                    }
                    sb.setLength(0)
                }
            }
        }, "skipad-capture").apply {
            isDaemon = true
            start()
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
