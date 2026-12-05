package com.litemusic.ui

import kotlin.math.abs

/**
 * 歌词滚动动画参数（纯计算，便于单元测试）。
 *
 * 官方 lyrics.vue 使用浏览器原生 scrollIntoView({behavior:'smooth'})，
 * 没有显式时长；这里沿用官方内容过渡的 cubic-bezier(0.25,0.46,0.45,0.94)，
 * 并让时长随滚动距离（行数）在 300–640ms 内变化，兼顾单行切换与长段跳转。
 */
internal object LyricMotion {

    const val MIN_DURATION_MS = 300L
    const val MAX_DURATION_MS = 640L

    /**
     * @param deltaPx 本次需要滚动的像素距离（可正可负）
     * @param lineHeightPx 单行歌词高度；为 0 时按 1 处理，避免除零
     */
    fun scrollDuration(deltaPx: Int, lineHeightPx: Int): Long {
        val lines = abs(deltaPx).toFloat() / lineHeightPx.coerceAtLeast(1)
        return (260f + 70f * lines).toLong().coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
    }
}
