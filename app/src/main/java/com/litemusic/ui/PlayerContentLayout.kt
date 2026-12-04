package com.litemusic.ui

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup

/**
 * 竖屏播放页内容容器：第 0 个子 View 是封面，第 1 个是底部信息/控制区。
 *
 * 封面按可用空间取正方形，并让「封面 + 控制区」作为一整块在容器内垂直居中，
 * 控制区因此紧贴封面；歌词模式下封面为 GONE，控制区自动回到底部，
 * 与原有「歌词占上方、控制贴底」的行为保持一致。
 */
class PlayerContentLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val cover = getChildAt(0)
        val bottom = getChildAt(1)

        if (bottom != null) {
            // 控制区始终占满整宽，高度由自身内容决定
            bottom.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
        }
        val bottomHeight = bottom?.measuredHeight ?: 0
        val available = (height - paddingTop - paddingBottom - bottomHeight).coerceAtLeast(0)
        val coverSize = if (cover != null && cover.visibility != GONE) {
            minOf(width - paddingLeft - paddingRight, available).coerceAtLeast(0)
        } else {
            0
        }
        cover?.measure(
            MeasureSpec.makeMeasureSpec(coverSize, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(coverSize, MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val height = b - t
        val cover = getChildAt(0)
        val bottom = getChildAt(1)
        val bottomHeight = bottom?.measuredHeight ?: 0
        val coverSize = cover?.takeIf { it.visibility != GONE }?.measuredWidth ?: 0

        // 封面可见时整块垂直居中；歌词模式（封面 GONE）控制区回到底部
        val top = if (coverSize == 0) {
            (height - paddingBottom - bottomHeight).coerceAtLeast(paddingTop)
        } else {
            paddingTop + ((height - paddingTop - paddingBottom - bottomHeight - coverSize) / 2)
                .coerceAtLeast(0)
        }

        if (cover != null && coverSize > 0) {
            val contentWidth = width - paddingLeft - paddingRight
            val left = paddingLeft + (contentWidth - coverSize) / 2
            cover.layout(left, top, left + coverSize, top + coverSize)
        }
        bottom?.layout(0, top + coverSize, width, top + coverSize + bottomHeight)
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
}
