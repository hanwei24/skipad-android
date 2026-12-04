package com.littlesauce.skipad

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 识别现场录制（排查用，默认关闭）。
 *
 * 开屏广告只出现 3~5 秒，用户报「XX 应用跳不过」时，事后根本看不到那一刻的树。
 * 这个模块在窗口扫描期间连续采样几帧完整的无障碍树（文字 / id / 描述 / 坐标 /
 * 是否可点），窗口结束时落盘到应用外部私有目录：
 *
 *   /sdcard/Android/data/<包名>/files/diag/<时间>_<包名>.txt
 *
 * `adb pull` 直接能取，不用 root。只在开关打开时写，且只写当前目标应用的树，
 * 不联网、不外发。
 */
object DiagDump {

    private const val MAX_NODES = 400
    private const val MAX_DEPTH = 40
    private const val MAX_LINES_PER_SAMPLE = 220

    fun dir(c: Context): File {
        val base = c.getExternalFilesDir(null) ?: c.filesDir
        return File(base, "diag").apply { mkdirs() }
    }

    /** 把一棵无障碍树渲染成可读文本。 */
    fun describe(root: AccessibilityNodeInfo, screenW: Int, screenH: Int): String {
        val sb = StringBuilder(4096)
        sb.append("屏幕 ").append(screenW).append('x').append(screenH)
        sb.append("  根窗口 pkg=").append(runCatching { root.packageName?.toString() }.getOrNull())
        sb.append('\n')

        val r = Rect()
        var count = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH || count >= MAX_NODES) return
            count++
            val text = runCatching { node.text?.toString() }.getOrNull().orEmpty().replace('\n', ' ')
            val desc = runCatching { node.contentDescription?.toString() }.getOrNull().orEmpty().replace('\n', ' ')
            val fullId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
            val id = if (fullId.contains(":id/")) fullId.substringAfter(":id/") else fullId
            val cls = runCatching { node.className?.toString() }.getOrNull().orEmpty().substringAfterLast('.')
            val clickable = runCatching { node.isClickable }.getOrDefault(false)
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            runCatching { node.getBoundsInScreen(r) }

            if (text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() || clickable) {
                sb.append("  ".repeat(minOf(depth, 12)))
                sb.append(cls.ifEmpty { "?" })
                sb.append(" [").append(r.left).append(',').append(r.top)
                    .append(" → ").append(r.right).append(',').append(r.bottom).append(']')
                if (clickable) sb.append(" 可点")
                if (!visible) sb.append(" 不可见")
                if (id.isNotEmpty()) sb.append("  id=").append(id)
                if (text.isNotEmpty()) sb.append("  text=\"").append(text.take(60)).append('"')
                if (desc.isNotEmpty()) sb.append("  desc=\"").append(desc.take(60)).append('"')
                sb.append('\n')
            }

            val n = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until n) {
                if (count >= MAX_NODES) break
                walk(runCatching { node.getChild(i) }.getOrNull(), depth + 1)
            }
        }

        runCatching { walk(root, 0) }
        if (sb.lines().size > MAX_LINES_PER_SAMPLE) {
            return sb.lines().take(MAX_LINES_PER_SAMPLE).joinToString("\n") + "\n…（已截断）\n"
        }
        return sb.toString()
    }

    /** 落盘一份现场，返回写入的文件名（失败返回 null）。 */
    fun save(c: Context, pkg: String, samples: List<String>, note: String): String? {
        if (samples.isEmpty()) return null
        val time = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val safePkg = pkg.replace('/', '_')
        val file = File(dir(c), "${time}_${safePkg}.txt")
        return runCatching {
            val sb = StringBuilder()
            sb.append("# 目标 ").append(pkg).append('\n')
            sb.append("# 时间 ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())).append('\n')
            sb.append("# 结论 ").append(note).append('\n')
            samples.forEachIndexed { i, s ->
                sb.append("\n===== 采样 #").append(i + 1).append(" =====\n").append(s)
            }
            file.writeText(sb.toString())
            file.name
        }.getOrNull()
    }

    fun clear(c: Context) {
        runCatching { dir(c).listFiles()?.forEach { it.delete() } }
    }
}
