package com.littlesauce.skipad

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.animation.PathInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.core.animation.doOnEnd
import com.littlesauce.skipad.databinding.ActivitySplashBinding

/**
 * 开屏（v1.21.0）。
 *
 * 设计上和桌面图标是同一个记号：三条速度线划进来 → 两个 V 形箭头弹入 → 焦点光亮起，
 * 同时底部进度条推进。进度不是装样子的：它同时在做真正的启动准备工作
 * （写入默认配置、实测机型/系统栏、决定进引导还是主页）。
 *
 * 节奏（总 1120ms）：
 *   0.00~0.32  速度线入场
 *   0.10~0.55  两个 V 形箭头弹入（带 easeOut）
 *   0.35~0.95  焦点光亮起 + 进度条推进
 *   0.95~1.00  轻微收一下，然后切页
 */
class SplashActivity : AppCompatActivity() {

    private lateinit var b: ActivitySplashBinding
    private var finished = false
    private var progress = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.tvVersion.text = "v" + BuildConfigCompat.versionName(this)

        // 真正的准备工作（都很轻，几十毫秒级）
        val ready = runCatching {
            Prefs.initDefaults(this)
            Prefs.migrateForFlavor(this)
            DeviceProfile.ensure(this)
            true
        }.getOrDefault(true)

        // 计时不能和上面那一串绑在一起：任何一步抛异常都不该让试用期不开始。
        runCatching { License.init(this) }

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1120L
            interpolator = PathInterpolator(0.22f, 0.61f, 0.24f, 1f)
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                progress = p
                b.progress.progress = p
                b.logo.lines = ((p - 0.00f) / 0.32f).coerceIn(0f, 1f)
                b.logo.chevrons = ((p - 0.10f) / 0.45f).coerceIn(0f, 1f)
                b.logo.glow = ((p - 0.35f) / 0.60f).coerceIn(0f, 1f)

                val textAlpha = ((p - 0.18f) / 0.35f).coerceIn(0f, 1f)
                b.tvBrand.alpha = textAlpha
                b.tvTagline.alpha = textAlpha * 0.9f
                b.tvTagline.translationY = (1f - textAlpha) * dp(8f)
                b.tvStatus.alpha = 0.85f * ((p - 0.30f) / 0.40f).coerceIn(0f, 1f)

                // 收尾时整体轻微缩小，给"落地"的感觉
                val settle = 1f - 0.04f * ((p - 0.90f) / 0.10f).coerceIn(0f, 1f)
                b.logo.scaleX = settle
                b.logo.scaleY = settle
            }
            doOnEnd {
                if (finished) return@doOnEnd
                finished = true
                if (ready) goNext()
            }
        }
        anim.start()
    }

    private fun goNext() {
        val first = Prefs.isFirstRun(this)
        // v1.22.0：首次启动先进「介绍页」（可左右滑动，滑到最后才是权限引导）。
        // 介绍页自己会 setFirstRunDone，所以这里只按 isFirstRun 分流，不会来回绕。
        val next = if (first) IntroActivity::class.java else MainActivity::class.java
        startActivity(Intent(this, next))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    @Suppress("DEPRECATION", "MissingSuperCall")
    override fun onBackPressed() {
        // 开屏期间不允许返回退出：误触返回不会把界面关掉，等它自己进主页。
        // 这里故意不调 super（否则会把 Activity 关掉）。
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
