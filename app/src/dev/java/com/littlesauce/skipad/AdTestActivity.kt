package com.littlesauce.skipad

import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 自测靶子。两种形态：
 *
 * 1) 模拟开屏广告（默认）
 *    adb shell am start -n com.littlesauce.skipad/.AdTestActivity \
 *        --es corner br --es label "跳过"
 *
 * 2) 模拟普通应用界面（四个角都有数字/按钮，但**不应该**被点）
 *    adb shell am start -n com.littlesauce.skipad/.AdTestActivity --ez plain true
 *
 * 普通界面里任何一个角落控件被点中，都会记为「误点」。
 */
class AdTestActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent.getBooleanExtra("plain", false)) {
            setupPlainPage()
            return
        }

        setupAdPage()
    }

    /**
     * 全屏触摸探针：不管点在哪都记一行。
     * 用来验证「手势点击到底有没有真的落到屏幕上」——视频层广告只能靠它。
     *
     *   adb shell am start -n <包名>/.AdTestActivity --ez anytap true
     */
    private fun installAnyTapProbe() {
        val root = findViewById<android.view.View>(android.R.id.content) ?: return
        root.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                DebugLog.add("ANYTAP", "收到触摸 x=${e.rawX.toInt()} y=${e.rawY.toInt()}（手势链路可达）")
            }
            false
        }
    }

    // ------------------------------------------------------------------ 普通应用界面

    private fun setupPlainPage() {
        setContentView(R.layout.activity_plain)
        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        bindMisclick(R.id.tvTopLeft, "左上角数字 7")
        bindMisclick(R.id.tvTopRight, "右上角数字 5")
        bindMisclick(R.id.tvBottomLeft, "左下角「设置」")
        bindMisclick(R.id.tvBottomRight, "右下角「×」")

        findViewById<FrameLayout>(R.id.plainRoot).postDelayed({
            if (!isFinishing) finish()
        }, 8000L)
    }

    private fun bindMisclick(id: Int, name: String) {
        val v = findViewById<TextView>(id) ?: return
        v.setOnClickListener {
            DebugLog.add("MISCLICK", "误点！普通页面$name 被点中")
            Toast.makeText(this, "误点：$name", Toast.LENGTH_SHORT).show()
        }
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                DebugLog.add("MISCLICK", "误点！普通页面$name 被点中（手势）")
            }
            false
        }
    }

    // ------------------------------------------------------------------ 模拟广告页

    private fun setupAdPage() {
        setContentView(R.layout.activity_adtest)

        val corner = intent.getStringExtra("corner") ?: "tr"
        val label = intent.getStringExtra("label") ?: "跳过 5s"
        val bare = intent.getBooleanExtra("bare", false)

        findViewById<TextView>(R.id.tvInfo).text =
            if (bare) "位置=$corner   文案=$label\n（页面无任何类目标记，弱证据应被拒绝）"
            else "位置=$corner   文案=$label"

        val root = findViewById<FrameLayout>(R.id.adRoot)
        val skip = findViewById<TextView>(R.id.tvSkip)
        skip.text = label

        if (intent.getBooleanExtra("anytap", false)) installAnyTapProbe()

        if (bare) {
            // 去掉页面上的「广告」字样，模拟「只有裸倒计时、页面没有任何类目标记」的场景。
            // 这种情况下服务必须拒绝点击（弱证据缺少页面佐证）。
            findViewById<TextView>(R.id.tvAdMark).text = "通知"
        }

        val lp = skip.layoutParams as FrameLayout.LayoutParams
        lp.gravity = when (corner) {
            "tl" -> Gravity.TOP or Gravity.START
            "bl" -> Gravity.BOTTOM or Gravity.START
            "br" -> Gravity.BOTTOM or Gravity.END
            else -> Gravity.TOP or Gravity.END
        }
        lp.topMargin = 64
        lp.bottomMargin = 140
        lp.leftMargin = 16
        lp.rightMargin = 16
        skip.layoutParams = lp

        skip.setOnClickListener {
            DebugLog.add("TEST", "靶子被点击 corner=$corner label=$label")
            Toast.makeText(this, "命中：$label", Toast.LENGTH_SHORT).show()
            finish()
        }

        if (intent.getBooleanExtra("nc", false)) {
            skip.isClickable = false
            skip.isFocusable = false
            skip.setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_UP) {
                    DebugLog.add("TEST", "靶子被手势点中 corner=$corner label=$label")
                    runCatching { finish() }
                }
                true
            }
        }

        root.postDelayed({ if (!isFinishing) finish() }, 8000L)
    }
}
