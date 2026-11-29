package com.litemusic.ui

import android.graphics.Color
import kotlin.math.roundToInt

/**
 * 首页分类条与「我的」音乐库分类条共用的纯计算。
 * 两个页面原先各有一份完全相同的实现，集中在此避免行为漂移。
 */
internal object TabStrip {

    /**
     * 指示条中心位于 [center] 时，第 [index] 个标签的点亮程度（0..1）。
     * [centers] 为各标签中心坐标，[halfIndicator] 为指示条半宽。
     */
    fun activation(centers: FloatArray, center: Float, index: Int, halfIndicator: Float): Float {
        if (index !in centers.indices) return 0f
        val spacing = if (centers.size > 1) centers[1] - centers[0] else 1f
        val tabCenter = centers[index]
        return if (center <= tabCenter) {
            // 向右接近：指示条前端碰到标签左边界为 0，中心重合为 1
            val start = tabCenter - spacing / 2f - halfIndicator
            if (tabCenter - start <= 0f) 0f
            else ((center - start) / (tabCenter - start)).coerceIn(0f, 1f)
        } else {
            // 向左离开/接近：对称地从标签右边界外开始，中心重合为 1
            val start = tabCenter + spacing / 2f + halfIndicator
            if (start - tabCenter <= 0f) 0f
            else ((start - center) / (start - tabCenter)).coerceIn(0f, 1f)
        }
    }

    /** 按比例 [amount] 线性混合两种颜色 */
    fun blend(from: Int, to: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt(),
        )
    }
}
