package com.litemusic.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.animation.PathInterpolatorCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 分类条 + ViewPager2 的交互控制器。
 *
 * 首页（发现分类）与「我的」（音乐库分类）原来各有一份几乎逐行相同的实现：
 * 指示条跟手与渐变点亮、点按缩放反馈、fakeDrag 拖拽吸附、"先收起大卡片再切页"。
 * 这里收敛成一份，两页只保留各自的取数与刷新策略（通过回调注入）：
 *
 * - [onBeforeSelect]：点击页签、开始切换前（可提前发起取数）
 * - [onPageSelected]：用户拖拽/滚动真正切换页时
 * - [onSettled]：切换停稳后（加载当前页、补做积压刷新）
 * - [onSelectCurrent]：点击已选中的页签（「我的」用它收起头部大卡片）
 */
internal class TabStripController(
    private val pager: ViewPager2,
    private val bar: View,
    private val items: LinearLayout,
    private val indicator: View,
    private val appBar: AppBarLayout?,
    private val tabCount: Int,
) {

    private companion object {
        /** 点按切页时指示条的放大比例（前半程放大、后半程复原） */
        const val TAP_SCALE = 0.12f
        /** 拖拽接管时指示条的放大比例 */
        const val DRAG_SCALE = 1.15f
        const val SCALE_RESET_MS = 150L
        const val DRAG_RESET_MS = 120L
        /** 松手后保持零位移的时间，用于把 FakeDrag 记录的滑动速度归零 */
        const val FREEZE_MS = 120L
        /** AppBar 折叠完成的最长等待（折叠回调丢失时兜底） */
        const val COLLAPSE_TIMEOUT_MS = 500L
    }

    /** 当前主题色（选中标签/指示条） */
    private var activeColor = 0
    private var inactiveColor = 0

    /** 点按/拖拽切页期间为 true：宿主据此暂缓列表刷新与预取 */
    var transitionActive = false
        private set

    /** 当前页下标（与 ViewPager2 保持一致） */
    var currentTab = 0
        private set

    var onBeforeSelect: ((Int) -> Unit)? = null
    var onPageSelected: ((Int) -> Unit)? = null
    var onSettled: ((Int) -> Unit)? = null
    var onSelectCurrent: (() -> Unit)? = null

    private val slop = ViewConfiguration.get(bar.context).scaledTouchSlop
    private val scrollInterpolator = PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)

    private var tabCenters = FloatArray(0)
    /** 已写入的标签颜色，避免滚动时每帧重复 setTextColor 触发重绘 */
    private val colorCache = HashMap<Int, Int>()

    private var dragProgress = 0f
    private var fakeDragging = false
    private var tapAnimating = false
    private var tapFrom = 0f
    private var tapTo = 0f
    /** 点击切页期间抑制途经页的标签点亮，目标标签在动画结束时与指示条同步落定 */
    private var suppressTabColors = false
    /** 等待大卡片收起后要切换到的页；-1 表示没有待处理切页 */
    private var pendingScrollIndex = -1
    /** 点击切页动画令牌：新的切页或手指拖拽都会使旧动画失效 */
    private var pageScrollToken = 0
    private var appBarOffset = 0
    private var appBarRange = 1

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var dragging = false

    private val appBarListener = AppBarLayout.OnOffsetChangedListener { layout, offset ->
        appBarOffset = offset
        appBarRange = layout.totalScrollRange
        // 大卡片完全收起后再开始页面平滑滚动，避免两段动画互相抢帧
        if (pendingScrollIndex >= 0 && layout.totalScrollRange > 0 &&
            -offset >= layout.totalScrollRange
        ) {
            startPendingPageScroll()
        }
    }

    private val pageCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(
            position: Int,
            positionOffset: Float,
            positionOffsetPixels: Int,
        ) {
            dragProgress = position + positionOffset
            // 指示条与页面滚动完全同步
            moveIndicatorByPage(position, positionOffset)
            applyColorsProgress(position, positionOffset)
            // 点按切页：前半程放大、后半程复原，缩放速率对称
            if (tapAnimating && !fakeDragging) {
                val span = tapTo - tapFrom
                if (span != 0f) {
                    val progress = ((position + positionOffset) - tapFrom) / span
                    val p = progress.coerceIn(0f, 1f)
                    val scale = 1f + TAP_SCALE * sin(PI * p).toFloat()
                    indicator.scaleX = scale
                    indicator.scaleY = scale
                }
            }
        }

        override fun onPageSelected(position: Int) {
            // 点击切页动画进行中：途经页不点亮，等动画结束时统一设置目标标签
            if (suppressTabColors) return
            if (currentTab != position) {
                currentTab = position
                if (!transitionActive) applyColors(position)
                onPageSelected?.invoke(position)
            }
        }

        override fun onPageScrollStateChanged(state: Int) {
            if (state == ViewPager2.SCROLL_STATE_IDLE) finishTransition()
        }
    }

    /** 挂接监听并完成首次定位（调用时分类条的子项必须已经创建） */
    fun bind() {
        activeColor = ThemeAccent.primary(bar.context)
        inactiveColor = MaterialColors.getColor(
            bar, com.google.android.material.R.attr.colorOnSurfaceVariant, 0
        )
        ThemeAccent.tintBackground(indicator, activeColor)
        currentTab = pager.currentItem
        // 标签此时已创建：先同步落色，避免首帧闪默认文字色
        applyColors(currentTab)
        pager.registerOnPageChangeCallback(pageCallback)
        appBar?.addOnOffsetChangedListener(appBarListener)
        bar.post {
            refreshTabCenters()
            moveIndicatorByPage(pager.currentItem, 0f)
            applyColors(pager.currentItem)
        }
        bar.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            // 仅在宽度变化（旋转/尺寸调整）时重新定位
            if (right - left != oldRight - oldLeft) {
                refreshTabCenters()
                moveIndicatorByPage(pager.currentItem, 0f)
            }
        }
    }

    /** 视图销毁前解绑，避免监听持有已销毁的页面 */
    fun detach() {
        pager.unregisterOnPageChangeCallback(pageCallback)
        appBar?.removeOnOffsetChangedListener(appBarListener)
        pageScrollToken++
        pendingScrollIndex = -1
        if (pager.isFakeDragging) {
            try {
                pager.endFakeDrag()
            } catch (_: Exception) {
            }
        }
        fakeDragging = false
    }

    /** 自定义主题色变更后（onResume）刷新选中色与指示条 */
    fun setActiveColor(accent: Int) {
        activeColor = accent
        ThemeAccent.tintBackground(indicator, accent)
        applyColors(currentTab)
    }

    /** 按当前页重新落色（宿主刷新列表后调用） */
    fun syncColors() = applyColors(currentTab)

    /** 把页签的点击/拖拽接到控制器上（首页分类是动态创建的） */
    fun attachTab(view: View, index: Int) {
        view.setOnClickListener { select(index) }
        view.setOnTouchListener(touchListener)
    }

    /**
     * 点击分类：先收起大卡片，收好后再让页面平滑滚动，指示条完全跟随页面滚动。
     */
    fun select(index: Int) {
        if (index !in 0 until tabCount) return
        // 上一次拖拽若未正常收尾，先退出 fakeDrag，否则后续点击会被吞掉
        if (pager.isFakeDragging) {
            pager.endFakeDrag()
            fakeDragging = false
        }
        // 已经在等待/切换同一目标，不重复触发
        if (pendingScrollIndex == index) return
        if (tapAnimating && tapTo.toInt() == index) return
        if (pager.currentItem == index) {
            onSelectCurrent?.invoke()
            return
        }
        // 切换期间暂缓宿主的异步刷新，避免动画末尾重建列表掉帧
        transitionActive = true
        suppressTabColors = true
        tapFrom = dragProgress
        tapTo = index.toFloat()
        tapAnimating = true
        onBeforeSelect?.invoke(index)
        collapseThenScroll(index)
    }

    /** 取消进行中的切页状态，并把指示条对齐当前页（宿主处理"点击已选中页签"时使用） */
    fun cancelTransition() {
        suppressTabColors = false
        pendingScrollIndex = -1
        transitionActive = false
        tapAnimating = false
        pageScrollToken++
        indicator.animate().cancel()
        indicator.scaleX = 1f
        indicator.scaleY = 1f
        currentTab = pager.currentItem
        // 取消切页后把标签恢复到"当前页"的精确配色，避免停在渐变中间
        applyColors(currentTab)
        moveIndicatorToCenter(currentTab)
    }

    private fun collapseThenScroll(index: Int) {
        val ab = appBar
        if (ab == null || appBarRange <= 0 || -appBarOffset >= appBarRange) {
            startPageScroll(index)
            return
        }
        pendingScrollIndex = index
        ab.setExpanded(false, true)
        // 兜底：折叠回调未到达完全收起时也能继续切页
        ab.postDelayed({
            if (pendingScrollIndex == index) startPendingPageScroll()
        }, COLLAPSE_TIMEOUT_MS)
    }

    private fun startPendingPageScroll() {
        val index = pendingScrollIndex
        if (index < 0) return
        pendingScrollIndex = -1
        startPageScroll(index)
    }

    /**
     * 大卡片已收起，用固定时长的位移动画切页（比 ViewPager2 自带的远距离滚动更快）。
     * 只驱动分页容器内部的 RecyclerView 位移，不进入 fakeDrag，也不影响其他界面动画。
     */
    private fun startPageScroll(index: Int) {
        if (!pager.isAttachedToWindow) {
            suppressTabColors = false
            return
        }
        val rv = pager.getChildAt(0) as? RecyclerView ?: run {
            pager.setCurrentItem(index, false)
            currentTab = index
            suppressTabColors = false
            applyColors(index)
            moveIndicatorToCenter(index)
            finishTransition()
            return
        }
        if (pager.isFakeDragging) pager.endFakeDrag()
        val token = ++pageScrollToken
        val width = rv.width.coerceAtLeast(1)
        val fromOffset = rv.computeHorizontalScrollOffset()
        val toOffset = index * width
        val pages = abs(toOffset - fromOffset).toFloat() / width
        val duration = (260f + 70f * pages).toLong().coerceIn(300L, 640L)
        val startTime = SystemClock.uptimeMillis()
        val runner = object : Runnable {
            override fun run() {
                if (token != pageScrollToken || pager.getChildAt(0) !== rv ||
                    !pager.isAttachedToWindow
                ) {
                    return
                }
                val t = ((SystemClock.uptimeMillis() - startTime).toFloat() / duration)
                    .coerceIn(0f, 1f)
                val target = fromOffset + (toOffset - fromOffset) *
                    scrollInterpolator.getInterpolation(t)
                rv.scrollBy((target - rv.computeHorizontalScrollOffset()).toInt(), 0)
                if (t < 1f) {
                    pager.postOnAnimation(this)
                } else {
                    // 位移已到位，同步 ViewPager2 当前页，并让目标标签与指示条同帧落定
                    pager.setCurrentItem(index, false)
                    currentTab = index
                    suppressTabColors = false
                    applyColors(index)
                    moveIndicatorToCenter(index)
                    finishTransition()
                }
            }
        }
        pager.postOnAnimation(runner)
    }

    /** 切换收尾：复位指示条缩放、精确落色，并通知宿主加载当前页 */
    private fun finishTransition() {
        val wasTapAnimating = tapAnimating
        transitionActive = false
        suppressTabColors = false
        if (wasTapAnimating) {
            tapAnimating = false
            indicator.animate().cancel()
            indicator.animate().scaleX(1f).scaleY(1f).setDuration(SCALE_RESET_MS).start()
        }
        currentTab = pager.currentItem
        applyColors(currentTab)
        onSettled?.invoke(currentTab)
    }

    private fun applyColors(selected: Int) {
        if (items.childCount < tabCount) return
        colorCache.clear()
        for (i in 0 until items.childCount) {
            val color = if (i == selected) activeColor else inactiveColor
            colorCache[i] = color
            (items.getChildAt(i) as? TextView)?.setTextColor(color)
        }
    }

    /**
     * 滑动过程中的标签渐变：
     * - 指示条前端碰到标签边界时开始着色
     * - 指示条中心到达标签中心时完全点亮
     * - 点击动画只处理起点与终点，途经标签保持未点亮
     */
    private fun applyColorsProgress(position: Int, offset: Float) {
        if (items.childCount < tabCount || tabCenters.size < tabCount ||
            indicator.width == 0
        ) {
            return
        }
        val from = position.coerceIn(0, tabCount - 1)
        val to = (from + 1).coerceAtMost(tabCount - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        val half = indicator.width / 2f
        val first: Int
        val second: Int
        if (tapAnimating) {
            first = tapFrom.roundToInt().coerceIn(0, tabCount - 1)
            second = tapTo.roundToInt().coerceIn(0, tabCount - 1)
        } else {
            first = from
            second = to
        }
        for (i in 0 until items.childCount) {
            val tv = items.getChildAt(i) as? TextView ?: continue
            val amount = if (i == first || i == second) {
                TabStrip.activation(tabCenters, center, i, half)
            } else {
                0f
            }
            val eased = amount * amount * (3f - 2f * amount)
            val color = TabStrip.blend(inactiveColor, activeColor, eased)
            // 颜色未变化时不重复设置，降低滑动期间的重绘压力
            if (colorCache[i] != color) {
                colorCache[i] = color
                tv.setTextColor(color)
            }
        }
    }

    private fun refreshTabCenters() {
        if (items.childCount < tabCount) return
        tabCenters = FloatArray(tabCount) {
            val child = items.getChildAt(it)
            child.left + child.width / 2f
        }
    }

    /** 根据 ViewPager2 的滚动进度移动指示条，点击与拖拽共用 */
    private fun moveIndicatorByPage(position: Int, offset: Float) {
        if (tabCenters.size < tabCount || indicator.width == 0) return
        val from = position.coerceIn(0, tabCount - 1)
        val to = (from + 1).coerceAtMost(tabCount - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        indicator.translationX = center - indicator.width / 2f
    }

    /** 指示条直接对齐某个分类（无动画） */
    private fun moveIndicatorToCenter(index: Int) {
        if (tabCenters.size < tabCount || indicator.width == 0) return
        indicator.animate().cancel()
        indicator.translationX = tabCenters[index] - indicator.width / 2f
        indicator.scaleX = 1f
        indicator.scaleY = 1f
    }

    /**
     * 分类条拖拽：通过 ViewPager2 的 fakeDrag 让整个内容页跟手滚动，
     * 指示条由 onPageScrolled 同步移动；未超过 touchSlop 时交给 TextView 处理点击。
     */
    private val touchListener = View.OnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
                lastX = e.rawX
                dragging = false
                false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!dragging && abs(dx) > slop && abs(dx) > abs(dy)) {
                    // 手指接管：让进行中的点击切页动画立即失效
                    pageScrollToken++
                    if (pager.beginFakeDrag()) {
                        dragging = true
                        fakeDragging = true
                        tapAnimating = false
                        suppressTabColors = false
                        pendingScrollIndex = -1
                        transitionActive = true
                        dragProgress = pager.currentItem.toFloat()
                        lastX = e.rawX
                        indicator.animate().cancel()
                        indicator.scaleX = DRAG_SCALE
                        indicator.scaleY = DRAG_SCALE
                        // 避免 AppBarLayout 在横向拖拽时抢走触摸事件
                        bar.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    val delta = e.rawX - lastX
                    lastX = e.rawX
                    if (delta != 0f) {
                        val spacing = if (tabCenters.size > 1) {
                            tabCenters[1] - tabCenters[0]
                        } else {
                            1f
                        }
                        val scale = if (spacing > 0f) bar.width / spacing else 1f
                        pager.fakeDragBy(-delta * scale)
                    }
                    true
                } else {
                    false
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    bar.parent?.requestDisallowInterceptTouchEvent(false)
                    endDrag(snap = true)
                    true
                } else {
                    false
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    bar.parent?.requestDisallowInterceptTouchEvent(false)
                    endDrag(snap = false)
                    true
                } else {
                    false
                }
            }

            else -> false
        }
    }

    /** 结束拖拽：速度归零后吸附到最近页，取消时回到当前页 */
    private fun endDrag(snap: Boolean) {
        if (!fakeDragging) return
        fakeDragging = false
        indicator.animate().cancel()
        indicator.animate().scaleX(1f).scaleY(1f).setDuration(DRAG_RESET_MS).start()
        if (!pager.isAttachedToWindow) return
        if (!snap) {
            pager.endFakeDrag()
            pager.setCurrentItem(currentTab, true)
            return
        }
        val nearest = dragProgress.roundToInt().coerceIn(0, tabCount - 1)
        // 先保持约 120ms 零位移，使 FakeDrag 记录的滑动速度归零，避免松手后甩到更远页
        val start = SystemClock.uptimeMillis()
        val freeze = object : Runnable {
            override fun run() {
                if (!pager.isAttachedToWindow) {
                    // 兜底退出 fakeDrag，避免停在拖拽状态导致分类条卡死
                    if (pager.isFakeDragging) pager.endFakeDrag()
                    return
                }
                if (SystemClock.uptimeMillis() - start < FREEZE_MS) {
                    pager.fakeDragBy(0f)
                    pager.postDelayed(this, 20)
                } else {
                    pager.endFakeDrag()
                    pager.post {
                        if (pager.currentItem != nearest) pager.setCurrentItem(nearest, true)
                    }
                }
            }
        }
        freeze.run()
    }
}
