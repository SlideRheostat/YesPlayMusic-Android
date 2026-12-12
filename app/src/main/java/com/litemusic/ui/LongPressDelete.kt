package com.litemusic.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * 长按删除：长按后在整张卡片背景上从左到右填充主题色，并在卡片上方弹出小字提示；
 * 进度走满即执行删除，中途抬手取消。
 */
object LongPressDelete {

    private const val DURATION = 900L

    /** [hint] 为长按期间显示在卡片上方的提示文字；[overlayHost] 为进度填充的目标卡片（默认同触发控件） */
    fun attach(
        view: View,
        hint: CharSequence? = null,
        overlayHost: View = view,
        onComplete: () -> Unit,
    ) {
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> ProgressOverlay.cancel()
            }
            false
        }
        view.setOnLongClickListener {
            // 长按识别成功即震动一次，提示用户保持按住直到进度走满
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ProgressOverlay.start(overlayHost, hint, DURATION, onComplete)
            true
        }
    }

    /** 抬手/滚动等场景下主动取消当前长按进度 */
    fun cancel() {
        ProgressOverlay.cancel()
    }

    /** 覆盖在卡片内容上方、自左向右生长的主题色填充层 */
    private class FillDrawable(context: Context, private val cornerRadius: Float) : Drawable() {
        private val accent = ThemeAccent.primary(context)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // 半透明主题色，保证卡片文字仍可读
            color = (0x40 shl 24) or (accent and 0x00FFFFFF)
        }
        private val rect = RectF()

        var progress = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidateSelf()
            }

        override fun draw(canvas: Canvas) {
            if (progress <= 0f || bounds.isEmpty) return
            val right = bounds.left + bounds.width() * progress
            canvas.save()
            canvas.clipRect(bounds.left.toFloat(), bounds.top.toFloat(), right, bounds.bottom.toFloat())
            rect.set(bounds)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private object ProgressOverlay {
        private var host: View? = null
        private var fill: FillDrawable? = null
        private var hintPopup: PopupWindow? = null
        private var animator: ValueAnimator? = null
        private var cancelled = false

        fun start(anchor: View, hint: CharSequence?, duration: Long, onComplete: () -> Unit) {
            cancel()
            cancelled = false
            val density = anchor.resources.displayMetrics.density
            val radius = if (anchor is MaterialCardView) 12f * density else 0f
            val drawable = FillDrawable(anchor.context, radius)
            host = anchor
            fill = drawable
            anchor.overlay.add(drawable)
            // ViewOverlay 不会主动同步尺寸，跟随卡片设置一次边界
            anchor.post {
                if (host === anchor && fill === drawable) {
                    drawable.setBounds(0, 0, anchor.width, anchor.height)
                }
            }
            if (!hint.isNullOrEmpty()) hintPopup = showHint(anchor, hint)

            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = duration
                addUpdateListener { drawable.progress = it.animatedValue as Float }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (cancelled) return
                        cancelled = true
                        clear()
                        onComplete()
                    }
                })
                start()
            }
        }

        fun cancel() {
            if (animator == null && fill == null && hintPopup == null) return
            cancelled = true
            clear()
        }

        private fun clear() {
            animator?.cancel()
            animator = null
            fill?.let { d -> host?.let { h -> runCatching { h.overlay.remove(d) } } }
            fill = null
            host = null
            hintPopup?.dismiss()
            hintPopup = null
        }

        /** 卡片上方的小字提示；顶部空间不足时改为显示在卡片内侧上方 */
        private fun showHint(anchor: View, text: CharSequence): PopupWindow? {
            val ctx = anchor.context
            val density = ctx.resources.displayMetrics.density
            val fg = MaterialColors.getColor(
                anchor, com.google.android.material.R.attr.colorOnSurface, Color.WHITE
            )
            val bg = MaterialColors.getColor(
                anchor, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.DKGRAY
            )
            val tv = TextView(ctx).apply {
                setText(text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(fg)
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(bg)
                }
                setPadding(
                    (10 * density).toInt(), (6 * density).toInt(),
                    (10 * density).toInt(), (6 * density).toInt(),
                )
            }
            tv.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val pw = PopupWindow(
                tv,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false,
            ).apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                isOutsideTouchable = false
                isFocusable = false
                if (Build.VERSION.SDK_INT >= 21) elevation = 6f * density
            }
            val loc = IntArray(2)
            anchor.getLocationOnScreen(loc)
            val gap = (6 * density).toInt()
            val h = tv.measuredHeight
            val y = if (loc[1] - h - gap >= 0) loc[1] - h - gap else loc[1] + gap
            return try {
                pw.showAtLocation(anchor.rootView, Gravity.TOP or Gravity.START, loc[0] + gap, y)
                pw
            } catch (_: Exception) {
                null
            }
        }
    }
}
