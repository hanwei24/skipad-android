package com.littlesauce.skipad

import android.content.Context

/**
 * 「是不是我们自己的包」。
 *
 * 跳跳自带的模拟靶子也在自己的包名下，它们看起来和真实开屏广告一模一样，
 * 于是会被记进记忆规则 / 盲点记忆 / 失败记录里 —— 这些数据对真实场景毫无用处，
 * 还会反过来污染判定（盲点从靶子记下的位置开始打）。
 * 所以凡是「记录」的地方都先把自身包名排掉。
 */
internal fun isSelfPackage(c: Context, pkg: String): Boolean {
    val self = c.packageName
    if (pkg == self) return true
    // clean 与 dev 是同一个应用的两个包，互相也算「自己」
    val base = self.removeSuffix(".dev")
    return pkg == base || pkg == "$base.dev"
}
