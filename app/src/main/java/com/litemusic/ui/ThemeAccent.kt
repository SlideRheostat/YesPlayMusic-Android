package com.litemusic.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.CompoundButtonCompat
import androidx.core.widget.ImageViewCompat
import com.litemusic.Prefs
import com.litemusic.R

/**
 * 自定义主题色：以用户颜色为 seed，按默认 M3 主题的“主色 / 主色容器 / 前景色”关系
 * 生成一套配色，并统一应用到按钮、开关、Chip、底栏、进度条、强调文字等元素。
 * （XML 主题无法在运行时替换，因此采用运行时统一着色。）
 */
object ThemeAccent {

    /** 浅色模式下的默认主题色 */
    private val ACCENT_LIGHT = 0xFFB3261E.toInt()

    /** 深色模式下的默认主题色：不再区分“默认/自定义”，未设置时等同用户填入该色 */
    private val ACCENT_DARK = 0xFFFFB4A8.toInt()

    /** 解析当前主题色；未设置或非法时使用默认色 */
    fun color(context: Context): Int {
        val raw = rawColor()
        // 浅色模式且为默认浅粉时换回品牌红，恢复深浅色模式各自的默认主题色
        return if (raw == ACCENT_DARK && isLightTheme(context)) ACCENT_LIGHT else raw
    }

    private fun rawColor(): Int {
        val hex = Prefs.themeColorHex.trim()
        if (hex.isEmpty()) return ACCENT_DARK
        return try {
            Color.parseColor(if (hex.startsWith("#")) hex else "#$hex")
        } catch (_: Exception) {
            ACCENT_DARK
        }
    }

    private fun isLightTheme(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
            Configuration.UI_MODE_NIGHT_YES

    fun primary(context: Context): Int = color(context)

    /** 当前实际生效的主题色（#RRGGBB）：浅色模式下默认浅粉会显示为品牌红 */
    fun hex(context: Context): String = String.format("#%06X", 0xFFFFFF and color(context))

    /** 主色容器：向 surface 混合，浅色主题变浅、深色主题变暗 */
    fun container(context: Context): Int {
        val surface = themeColor(context, com.google.android.material.R.attr.colorSurface)
        return blend(color(context), surface, 0.72f)
    }

    fun onContainer(context: Context): Int = onAccent(container(context))

    /** 底栏选中图标色：使用主色容器的前景色 */
    fun navActive(context: Context): Int = onContainer(context)

    /** 整树着色（初始页面、对话框等无法逐项注入的场景使用） */
    fun apply(root: View, context: Context) {
        val accent = primary(context)
        val container = container(context)
        walk(root, context, accent, container, onAccent(accent), onAccent(container))
    }

    /**
     * 仅着色当前控件。全局注入器会对每个新建/挂接的 View 调用本方法，
     * 子控件各自处理，避免 attach 时重复遍历整棵子树。
     */
    fun applyView(v: View, context: Context) {
        applyView(v, context, primary(context))
    }

    /** 已持有主题色时避免重复解析 Prefs/十六进制色值 */
    fun applyView(v: View, context: Context, accent: Int) {
        val container = container(context)
        applyView(v, context, accent, container, onAccent(accent), onAccent(container))
    }

    /**
     * 背景着色：API 21+ 走 ViewCompat；API 19/20 没有背景 tint 接口，
     * 直接给背景 Drawable 设置 tint，保证旧设备也能显示自定义主题色。
     */
    fun tintBackground(v: View, color: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ViewCompat.setBackgroundTintList(v, ColorStateList.valueOf(color))
        } else {
            // API 19/20：DrawableCompat.setTint 对普通 Drawable 是空操作，
            // 需先用 DrawableCompat.wrap 包装并回设，否则底栏指示器等仍是默认色
            val bg = v.background?.mutate() ?: return
            val wrapped = DrawableCompat.wrap(bg)
            DrawableCompat.setTint(wrapped, color)
            ViewCompat.setBackground(v, wrapped)
        }
    }

    /**
     * 对话框着色：MaterialAlertDialog 的单选/多选行由系统布局生成，
     * 不会经过页面的运行时着色，需要单独遍历一次。
     */
    fun applyDialog(dialog: Dialog, context: Context) {
        val root = dialog.window?.decorView ?: return
        apply(root, context)
        // 单选列表的行由 ListView 在首次布局时才创建，布局结束后再补一次
        root.post { apply(root, context) }
    }

    /**
     * 对话框着色（指定强调色）：用于播放页等用封面取色替代主题色的场景。
     * 配色关系与全局主题一致，只是把 seed 换成传入颜色。
     */
    fun applyDialog(dialog: Dialog, context: Context, accent: Int) {
        val root = dialog.window?.decorView ?: return
        val surface = themeColor(context, com.google.android.material.R.attr.colorSurface)
        val container = blend(accent, surface, 0.72f)
        val onAccentColor = onAccent(accent)
        val onContainerColor = onAccent(container)
        val applyAccent = {
            walk(root, context, accent, container, onAccentColor, onContainerColor)
        }
        applyAccent()
        // 单选列表的行由 ListView 在首次布局时才创建，布局结束后再补一次
        root.post { applyAccent() }
    }

    /**
     * 输入框光标着色：主题里的 colorControlActivated 无法在运行时替换，
     * 因此直接换成自绘的光标 Drawable（API 29+ 提供公开接口）。
     */
    fun tintCursor(edit: EditText, color: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val fm = edit.paint.fontMetricsInt
        val width = (2 * edit.resources.displayMetrics.density).toInt().coerceAtLeast(2)
        edit.textCursorDrawable = AccentCursor(color, width, fm.bottom - fm.top)
    }

    /** 输入框选区与拖拽手柄（系统放大镜没有公开配色接口，只能跟随系统主题） */
    private fun tintSelection(edit: EditText, color: Int) {
        edit.highlightColor = withAlpha(color, 0x66)
        if (Build.VERSION.SDK_INT >= 29) {
            edit.setTextSelectHandle(handleDot(edit, color))
            edit.setTextSelectHandleLeft(handleDot(edit, color))
            edit.setTextSelectHandleRight(handleDot(edit, color))
        }
    }

    private fun handleDot(edit: EditText, color: Int): Drawable {
        val size = (16 * edit.resources.displayMetrics.density).toInt()
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setSize(size, size)
        }
    }

    /** 单选圆圈：选中为主题色实心圈，未选中为灰色空心圈 */
    private class AccentRadio(
        private val accent: Int,
        private val idle: Int,
        density: Float,
    ) : android.graphics.drawable.Drawable() {
        private val stroke = 2f * density
        private val size = (20 * density).toInt()
        private var checked = false
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

        override fun isStateful(): Boolean = true

        override fun onStateChange(state: IntArray): Boolean {
            val now = state.contains(android.R.attr.state_checked)
            if (now == checked) return false
            checked = now
            invalidateSelf()
            return true
        }

        override fun getIntrinsicWidth(): Int = size

        override fun getIntrinsicHeight(): Int = size

        override fun draw(canvas: android.graphics.Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val radius = (minOf(bounds.width(), bounds.height()) - stroke) / 2f
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = if (checked) accent else idle
            canvas.drawCircle(cx, cy, radius, paint)
            if (checked) {
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = accent
                canvas.drawCircle(cx, cy, radius * 0.5f, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** 纯色光标：尺寸与文字行高一致，颜色随自定义主题色 */    private class AccentCursor(
        cursorColor: Int,
        private val widthPx: Int,
        private val heightPx: Int,
    ) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint().apply {
            color = cursorColor
            isAntiAlias = true
        }

        override fun draw(canvas: android.graphics.Canvas) {
            canvas.drawRect(bounds, paint)
        }

        override fun getIntrinsicWidth(): Int = widthPx

        override fun getIntrinsicHeight(): Int = heightPx

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun walk(
        v: View,
        ctx: Context,
        accent: Int,
        container: Int,
        onAccentColor: Int,
        onContainerColor: Int,
    ) {
        applyView(v, ctx, accent, container, onAccentColor, onContainerColor)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                walk(v.getChildAt(i), ctx, accent, container, onAccentColor, onContainerColor)
            }
        }
    }

    private fun applyView(
        v: View,
        ctx: Context,
        accent: Int,
        container: Int,
        onAccentColor: Int,
        onContainerColor: Int,
    ) {
        when (v) {
            is MaterialSwitch -> {
                v.thumbTintList = ColorStateList.valueOf(accent)
                v.trackTintList = ColorStateList.valueOf(withAlpha(container, 0xB3))
            }
            // 业务指定过颜色的进度条（播放页用封面取色）优先，其余仍跟随主题色
            is LinearProgressIndicator -> v.setIndicatorColor(
                (v.getTag(R.id.tag_custom_indicator) as? Int) ?: accent
            )
            is LoadingBar -> v.setAccent(accent)
            is MiniProgressRing -> v.setAccent(accent)
            is Chip -> {
                val bgStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                v.chipBackgroundColor = ColorStateList(
                    bgStates, intArrayOf(container, Color.TRANSPARENT)
                )
                v.setTextColor(
                    ColorStateList(
                        bgStates,
                        intArrayOf(onContainerColor, themeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant)),
                    )
                )
                v.chipStrokeColor = ColorStateList.valueOf(withAlpha(accent, 0x99))
                // 勾选图标与描边保持一致的主题色
                v.checkedIconTint = ColorStateList.valueOf(accent)
            }
            // 单选列表行（MaterialAlertDialog 的 setSingleChoiceItems）
            is CheckedTextView -> {
                // 选项卡左侧的圆圈（drawableStart）：平台图标在部分 ROM 上忽略着色，改为自绘
                if (v.compoundDrawablesRelative[0] != null) {
                    v.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        AccentRadio(
                            accent,
                            themeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant),
                            v.resources.displayMetrics.density,
                        ),
                        null, null, null,
                    )
                }
            }
            // 开关、单选框等可勾选控件
            is CompoundButton -> CompoundButtonCompat.setButtonTintList(v, ColorStateList.valueOf(accent))
            is MaterialButton -> {
                val bgTint = ViewCompat.getBackgroundTintList(v)
                if (v.strokeWidth > 0) {
                    // 描边按钮：文字、图标与“选中”底色使用主题色，外框也用主题色
                    // （歌词字号快捷键不可选中，仅文字变色；排行筛选选中时填充容器色）
                    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                    v.strokeColor = ColorStateList.valueOf(accent)
                    ViewCompat.setBackgroundTintList(
                        v, ColorStateList(states, intArrayOf(container, Color.TRANSPARENT))
                    )
                    v.setTextColor(
                        ColorStateList(states, intArrayOf(onContainerColor, accent))
                    )
                    v.iconTint = ColorStateList(states, intArrayOf(onContainerColor, accent))
                } else if (bgTint != null && Color.alpha(bgTint.defaultColor) != 0) {
                    // 填充 / Tonal 按钮：文字可能是绑定后才设置（如“我的”页登录按钮），
                    // 因此不再以 text 是否为空作为着色条件
                    ViewCompat.setBackgroundTintList(v, ColorStateList.valueOf(accent))
                    v.setTextColor(onAccentColor)
                    v.iconTint = ColorStateList.valueOf(onAccentColor)
                } else if (v.text.isNotEmpty()) {
                    // 文本按钮（对话框的“取消/确定”）：只改文字色，保持透明底
                    v.setTextColor(ColorStateList.valueOf(accent))
                    v.iconTint = ColorStateList.valueOf(accent)
                }
            }
            // 手机号/验证码等输入框：聚焦描边与浮动标签跟随自定义主题色
            is TextInputLayout -> {
                val outline = themeColor(ctx, com.google.android.material.R.attr.colorOutlineVariant)
                val states = arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf())
                v.setBoxStrokeColorStateList(ColorStateList(states, intArrayOf(accent, outline)))
                v.setHintTextColor(ColorStateList(states, intArrayOf(accent, outline)))
            }
            // 对话框输入框：下划线、光标、选区与拖拽手柄跟随主题色
            is EditText -> {
                if (v.background != null) tintBackground(v, accent)
                tintCursor(v, accent)
                tintSelection(v, accent)
            }
            is TextView -> {
                val themePrimary = themeColor(ctx, com.google.android.material.R.attr.colorPrimary)
                val themeOnContainer = themeColor(
                    ctx, com.google.android.material.R.attr.colorOnPrimaryContainer
                )
                if (v.currentTextColor == themePrimary) {
                    v.setTextColor(accent)
                } else if (v.currentTextColor == themeOnContainer) {
                    v.setTextColor(onContainerColor)
                }
            }
            // 以主色容器为底色的卡片（如私人FM）跟随自定义色，避免残留默认色
            is MaterialCardView -> {
                val themeContainer = themeColor(
                    ctx, com.google.android.material.R.attr.colorPrimaryContainer
                )
                if (v.cardBackgroundColor.defaultColor == themeContainer) {
                    v.setCardBackgroundColor(container(ctx))
                }
            }
            is ImageView -> {
                val themeOnContainer = themeColor(
                    ctx, com.google.android.material.R.attr.colorOnPrimaryContainer
                )
                val tint = ImageViewCompat.getImageTintList(v)
                if (tint != null && tint.defaultColor == themeOnContainer) {
                    ImageViewCompat.setImageTintList(v, ColorStateList.valueOf(onContainerColor))
                }
            }
        }
        if (v.id == R.id.tab_indicator || v.id == R.id.tab_indicator_hint) {
            tintBackground(v, container)
        }
        // 横屏分类条的下划线指示条
        if (v.id == R.id.home_tab_indicator || v.id == R.id.library_tab_indicator) {
            tintBackground(v, accent)
        }
    }

    fun onAccent(accent: Int): Int {
        val luma = 0.299 * Color.red(accent) + 0.587 * Color.green(accent) + 0.114 * Color.blue(accent)
        return if (luma > 160) Color.BLACK else Color.WHITE
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * k).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * k).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * k).toInt(),
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun themeColor(ctx: Context, attr: Int): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }
}
