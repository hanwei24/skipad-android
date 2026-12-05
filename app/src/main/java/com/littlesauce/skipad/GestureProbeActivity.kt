package com.littlesauce.skipad

import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 手势自测探针（仅调试版）。
 *
 * 用途：确认「坐标模拟点击」在这台机器上到底能不能落到应用窗口。
 *
 * 有些 ROM（实测 HyperOS）的 `dispatchGesture` 会返回 true、回调也报 onCompleted，
 * 但触摸根本没注入到应用里；只看返回值会被骗。这个页面全屏铺一层触摸监听，
 * 由服务往屏幕中心派发一次点击：
 *
 *   收到触摸 → 坐标点击可用
 *   没收到   → 这条 ROM 上模拟点击不可用，只能靠 performAction
 */
class GestureProbeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val tv = TextView(this).apply {
            setBackgroundColor(0xFF141414.toInt())
            setTextColor(0xFFEDEDED.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            text = "手势自测中…\n\n服务正在往屏幕中心派发一次点击。\n如果你看到这行字变成了「收到触摸」，\n说明坐标点击在本机可用。"
        }
        setContentView(tv)

        window.decorView.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                DebugLog.add("PROBE", "收到坐标点击 (${e.rawX.toInt()}, ${e.rawY.toInt()}) → 可用")
                tv.text = "收到触摸 (${e.rawX.toInt()}, ${e.rawY.toInt()})\n\n坐标点击在本机可用 ✓"
                tv.postDelayed({ if (!isFinishing) finish() }, 1200L)
            }
            false
        }

        // 自己发起点按：探针页起来 700ms 后，让服务往屏幕中心派一次
        tv.postDelayed({
            val r = SkipAdService.probeGestureTap()
            DebugLog.add("PROBE", r)
        }, 700L)

        // 4 秒没等到就自动关掉，避免把用户困在测试页
        tv.postDelayed({ if (!isFinishing) finish() }, 4000L)
    }
}
