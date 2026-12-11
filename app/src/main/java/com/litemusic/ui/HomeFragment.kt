package com.litemusic.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.litemusic.Api
import com.litemusic.CoverPalette
import com.litemusic.ImageLoader
import com.litemusic.Playlist
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import kotlin.math.abs
import kotlin.math.roundToInt

/** 私人FM 两次请求之间的最小间隔：连续切歌时避免连发触发风控 */
private const val FM_FETCH_GAP_MS = 5_000L

/**
 * 首页。
 *
 * 头部：每日推荐 + 私人FM（横屏等宽并排，竖屏上下堆叠）。
 * 横屏：下方分类条 + ViewPager2 内容页，切换动画与「我的」分类条保持一致；
 * 竖屏：一个分类按钮，点击弹出选择框（与「我的音乐库」一致）。
 */
class HomeFragment : Fragment() {

    /** 分类取数方式 */
    private enum class CatKind { ALL, RECOMMEND, TOPLISTS, TAG }

    /** [tag] 为歌单广场的 cat 参数，仅 ALL / TAG 使用 */
    private data class Category(val label: Int, val kind: CatKind, val tag: String = "")

    private val categories = listOf(
        Category(R.string.cat_all, CatKind.ALL, "全部"),
        Category(R.string.cat_recommend, CatKind.RECOMMEND),
        Category(R.string.cat_official, CatKind.TAG, "官方"),
        Category(R.string.cat_toplists, CatKind.TOPLISTS),
        Category(R.string.cat_western, CatKind.TAG, "欧美"),
        Category(R.string.cat_pop, CatKind.TAG, "流行"),
        Category(R.string.cat_rock, CatKind.TAG, "摇滚"),
        Category(R.string.cat_electronic, CatKind.TAG, "电子"),
        Category(R.string.cat_rap, CatKind.TAG, "说唱"),
        Category(R.string.cat_acg, CatKind.TAG, "ACG"),
    )

    private val catCount: Int get() = categories.size

    // ---- 竖屏列表状态 ----
    private var activeCat = 0
    private var playlists: List<Playlist> = emptyList()
    private var squareOffset = 0
    private var squareMore = true
    private var loadingMore = false
    private var recycler: RecyclerView? = null

    private var spanCount = 2

    // ---- 横屏分类条状态 ----
    private var pager: ViewPager2? = null
    private val pageAdapters = HashMap<Int, CatPageAdapter>()
    private var tabItems: LinearLayout? = null
    private var tabIndicator: View? = null
    private var tabCenters = FloatArray(0)
    private var tabActiveColor = 0
    private var tabInactiveColor = 0
    /** 已写入的标签颜色，避免滚动时每帧重复 setTextColor 触发重绘 */
    private val tabColorCache = HashMap<Int, Int>()
    private var currentTab = 0
    private var dragProgress = 0f
    private var fakeDragging = false
    private var tapAnimating = false
    private var tapFrom = 0f
    private var tapTo = 0f
    private var transitionActive = false
    private var pageScrollToken = 0
    private var appBar: AppBarLayout? = null
    private var appBarOffset = 0
    private var appBarRange = 1
    private var appBarOffsetListener: AppBarLayout.OnOffsetChangedListener? = null
    /** 等待头部折叠完成后再切页 */
    private var pendingScrollIndex = -1
    private val pageScrollInterpolator =
        androidx.core.view.animation.PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)

    /** 每日推荐首曲封面与整份列表 */
    private var dailyCoverUrl: String? = null
    private var dailySongs: List<Song> = emptyList()

    // ---- 私人FM ----
    private var fmSongs: MutableList<Song> = mutableListOf()
    private var fmIndex = 0
    private var fmLoading = false
    /** 上一次向服务端请求推荐的时间，用于节流（接口无分页，只能靠播放行为滚动推荐池） */
    private var lastFmFetchAt = 0L
    private var header: HeaderVH? = null

    // 私人FM 卡片背景：从封面智能取色（按 URL 缓存，避免暂停/切页重复计算）
    private val fmColorCache = HashMap<String, Int>()
    private var fmColorValue = 0
    private var fmColorAnimator: ValueAnimator? = null

    private val isLandscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private val playerListener = object : PlayerService.Listener {
        override fun onSongChanged(song: Song?) {
            val svc = PlayerService.instance ?: return
            if (fmSongs.isEmpty() || svc.queue !== fmSongs) return
            val i = fmSongs.indexOfFirst { it.id == song?.id }
            if (i >= 0) {
                fmIndex = i
                refreshFm()
                // 每首起播后预取下一批：与官方一致，借播放上报（startplay）让服务端换一批
                appendFm()
            }
        }

        override fun onPlayStateChanged(playing: Boolean) = refreshFm()

        override fun onProgress(positionMs: Int, durationMs: Int) = Unit
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        return inflater.inflate(R.layout.fragment_home, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        spanCount = (widthDp / 180).toInt().coerceAtLeast(2)
        if (isLandscape) setupLandscape(view) else setupPortrait(view)
        PlayerService.addListener(playerListener)
        loadDaily()
        // 页面重建（转屏/切 Tab）时沿用服务里正在播放的 FM 队列，避免卡片与播放状态脱节
        val svc = PlayerService.instance
        if (svc != null && svc.fmQueue && svc.queue.isNotEmpty()) {
            adoptFmQueue(svc)
        } else if (Prefs.loggedIn) {
            loadFm()
        }
        // FM 队尾补歌：服务播完一批时请求新歌，失败/超时由服务侧回绕兜底
        PlayerService.fmNeedMore = { onFmQueueEnd() }
    }

    override fun onResume() {
        super.onResume()
        // 自定义主题色变化后重新着色分类条
        if (tabItems != null) {
            tabActiveColor = ThemeAccent.primary(requireContext())
            tabIndicator?.let { ThemeAccent.tintBackground(it, tabActiveColor) }
            applyTabColors(currentTab)
        }
    }

    override fun onDestroyView() {        PlayerService.removeListener(playerListener)
        // 转屏重建时旧视图先销毁、新视图随后注册，不能把新回调清掉
        if (activity?.isChangingConfigurations != true) PlayerService.fmNeedMore = null
        appBarOffsetListener?.let { appBar?.removeOnOffsetChangedListener(it) }
        appBarOffsetListener = null
        fmColorAnimator?.cancel()
        fmColorAnimator = null
        fmColorValue = 0
        pendingScrollIndex = -1
        header = null
        recycler = null
        pager = null
        tabItems = null
        tabIndicator = null
        pageAdapters.clear()
        pageScrollToken++
        super.onDestroyView()
    }

    // ---------- 竖屏 ----------

    private fun setupPortrait(view: View) {
        val rv = view.findViewById<RecyclerView>(R.id.recycler)
        recycler = rv
        val lm = GridLayoutManager(requireContext(), spanCount)
        lm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            // 头部与底部"加载更多"独占整行
            override fun getSpanSize(position: Int): Int =
                if (position == 0 || position == (rv.adapter?.itemCount ?: 0) - 1) spanCount else 1
        }
        rv.layoutManager = lm
        rv.adapter = HomeAdapter()
        loadPortrait()
    }

    private val portraitPaginated: Boolean
        get() = categories[activeCat].kind.let { it == CatKind.ALL || it == CatKind.TAG }

    private fun loadPortrait() {
        val cat = categories[activeCat]
        when (cat.kind) {
            CatKind.RECOMMEND -> Api.personalized(24) { r ->
                if (!isAdded) return@personalized
                r.onSuccess { list ->
                    playlists = list
                    squareMore = false
                    recycler?.adapter?.notifyDataSetChanged()
                }.onFailure { showError(it) }
            }

            CatKind.TOPLISTS -> Api.toplists { r ->
                if (!isAdded) return@toplists
                r.onSuccess { list ->
                    playlists = list
                    squareMore = false
                    recycler?.adapter?.notifyDataSetChanged()
                }.onFailure { showError(it) }
            }

            CatKind.ALL, CatKind.TAG -> Api.playlistByCat(cat.tag, 24, 0) { r ->
                if (!isAdded) return@playlistByCat
                r.onSuccess { (list, more) ->
                    squareOffset = list.size
                    squareMore = more
                    playlists = list
                    recycler?.adapter?.notifyDataSetChanged()
                }.onFailure { showError(it) }
            }
        }
    }

    /** 竖屏：分类按钮弹出单选框 */
    private fun showCategoryDialog() {
        val labels = categories.map { getString(it.label) }.toTypedArray()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.discover)
            .setSingleChoiceItems(labels, activeCat) { dialog, which ->
                dialog.dismiss()
                if (which == activeCat) return@setSingleChoiceItems
                activeCat = which
                playlists = emptyList()
                squareOffset = 0
                squareMore = true
                updateCategoryButton()
                recycler?.adapter?.notifyDataSetChanged()
                loadPortrait()
            }
            .show()
        ThemeAccent.applyDialog(dialog, requireContext())
    }

    private fun updateCategoryButton() {
        val b = header?.categoryButton ?: return
        b.visibility = if (isLandscape) View.GONE else View.VISIBLE
        b.text = getString(categories[activeCat].label)
    }

    private fun loadMorePortrait() {
        if (loadingMore || !squareMore || !portraitPaginated) return
        loadingMore = true
        refreshFooter()
        Api.playlistByCat(categories[activeCat].tag, 24, squareOffset) { r ->
            if (!isAdded) return@playlistByCat
            loadingMore = false
            r.onSuccess { (list, more) ->
                squareOffset += list.size
                squareMore = more
                val existing = playlists.mapTo(HashSet()) { it.id }
                val fresh = list.filterNot { existing.contains(it.id) }
                if (fresh.isNotEmpty()) {
                    val start = playlists.size + 1
                    playlists = playlists + fresh
                    recycler?.adapter?.notifyItemRangeInserted(start, fresh.size)
                }
                refreshFooter()
            }.onFailure {
                refreshFooter()
                showError(it)
            }
        }
    }

    private fun refreshFooter() {
        val a = recycler?.adapter ?: return
        if (a.itemCount > 0) a.notifyItemChanged(a.itemCount - 1)
    }

    // ---------- 横屏 ----------

    private fun setupLandscape(view: View) {
        val ab = view.findViewById<AppBarLayout>(R.id.home_app_bar)
        appBar = ab
        // 头部折叠完成后才触发切页：先让分类条滑到顶部，再滚动页面
        appBarOffsetListener = AppBarLayout.OnOffsetChangedListener { layout, offset ->
            appBarOffset = offset
            appBarRange = layout.totalScrollRange
            if (pendingScrollIndex >= 0 && layout.totalScrollRange > 0 &&
                -offset >= layout.totalScrollRange
            ) {
                startPendingPageScroll()
            }
        }.also { ab.addOnOffsetChangedListener(it) }

        val h = HeaderVH(view)
        header = h
        bindHeader(h)

        val p = view.findViewById<ViewPager2>(R.id.home_pager)
        pager = p
        p.orientation = ViewPager2.ORIENTATION_HORIZONTAL
        p.isUserInputEnabled = false
        // 预建左右相邻页，跨页切换时减少即时创建开销
        p.offscreenPageLimit = 1
        p.adapter = CatPagerAdapter()
        p.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                dragProgress = position + positionOffset
                moveIndicatorByPage(position, positionOffset)
                applyTabColorsProgress(position, positionOffset)
                if (tapAnimating) {
                    val span = tapTo - tapFrom
                    if (span != 0f) {
                        val progress = ((position + positionOffset) - tapFrom) / span
                        val v = progress.coerceIn(0f, 1f)
                        val scale = 1f + 0.12f * kotlin.math.sin(Math.PI * v).toFloat()
                        tabIndicator?.scaleX = scale
                        tabIndicator?.scaleY = scale
                    }
                }
            }

            override fun onPageSelected(position: Int) {
                currentTab = position
                // 切换动画期间不取数，避免途经页触发网络请求与列表重建
                if (!transitionActive) applyTabColors(position)
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_IDLE) finishTransition()
            }
        })

        val bar = view.findViewById<View>(R.id.home_tabs)
        tabItems = view.findViewById(R.id.home_tab_items)
        tabIndicator = view.findViewById(R.id.home_tab_indicator)
        tabActiveColor = ThemeAccent.primary(requireContext())
        // 分类条下划线跟随自定义主题色（XML 中为默认主色）
        tabIndicator?.let { ThemeAccent.tintBackground(it, tabActiveColor) }
        tabInactiveColor =
            MaterialColors.getColor(bar, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)
        buildTabs()
        updateCategoryButton()
        bar.post {
            refreshTabCenters()
            moveIndicatorByPage(p.currentItem, 0f)
            applyTabColors(p.currentItem)
        }
        bar.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                refreshTabCenters()
                moveIndicatorByPage(p.currentItem, 0f)
            }
        }
    }

    /** 分类标签：等宽铺满，点击/横向拖动切换，与「我的」分类条同款 */
    private fun buildTabs() {
        val items = tabItems ?: return
        items.removeAllViews()
        val bar = items.parent as? View ?: return
        for (i in categories.indices) {
            val tv = TextView(requireContext()).apply {
                text = getString(categories[i].label)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setTextColor(tabInactiveColor)
                TextViewCompat.setTextAppearance(
                    this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener { selectTab(i) }
                setOnTouchListener(tabTouchListener(bar))
            }
            items.addView(tv)
        }
    }

    private fun applyTabColors(selected: Int) {
        val items = tabItems ?: return
        tabColorCache.clear()
        for (i in 0 until items.childCount) {
            val color = if (i == selected) tabActiveColor else tabInactiveColor
            tabColorCache[i] = color
            (items.getChildAt(i) as? TextView)?.setTextColor(color)
        }
    }

    /**
     * 滑动过程中的标签渐变：
     * - 指示条前端碰到标签边界时开始着色
     * - 指示条中心到达标签中心时完全点亮
     * - 点击动画只处理起点与终点，途经标签保持未点亮
     */
    private fun applyTabColorsProgress(position: Int, offset: Float) {
        val items = tabItems ?: return
        val indicator = tabIndicator ?: return
        if (items.childCount < catCount || tabCenters.size < catCount || indicator.width == 0) return
        val from = position.coerceIn(0, catCount - 1)
        val to = (from + 1).coerceAtMost(catCount - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        val half = indicator.width / 2f

        val first: Int
        val second: Int
        if (tapAnimating) {
            first = tapFrom.roundToInt().coerceIn(0, catCount - 1)
            second = tapTo.roundToInt().coerceIn(0, catCount - 1)
        } else {
            first = from
            second = to
        }

        for (i in 0 until items.childCount) {
            val tv = items.getChildAt(i) as? TextView ?: continue
            val amount = if (i == first || i == second) TabStrip.activation(tabCenters, center, i, half) else 0f
            val eased = amount * amount * (3f - 2f * amount)
            val color = TabStrip.blend(tabInactiveColor, tabActiveColor, eased)
            // 颜色未变化时不重复设置，降低滑动期间的重绘压力
            if (tabColorCache[i] != color) {
                tabColorCache[i] = color
                tv.setTextColor(color)
            }
        }
    }

    private fun refreshTabCenters() {
        val items = tabItems ?: return
        if (items.childCount < catCount) return
        val centers = FloatArray(catCount)
        for (i in 0 until catCount) {
            val child = items.getChildAt(i)
            centers[i] = child.left + child.width / 2f
        }
        tabCenters = centers
    }

    private fun moveIndicatorByPage(position: Int, offset: Float) {
        val indicator = tabIndicator ?: return
        if (tabCenters.size < catCount || indicator.width == 0) return
        val from = position.coerceIn(0, catCount - 1)
        val to = (from + 1).coerceAtMost(catCount - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        indicator.translationX = center - indicator.width / 2f
    }

    private fun selectTab(index: Int) {
        val p = pager ?: return
        if (p.isFakeDragging) {
            p.endFakeDrag()
            fakeDragging = false
        }
        if (index == p.currentItem) return
        transitionActive = true
        tapFrom = dragProgress
        tapTo = index.toFloat()
        tapAnimating = true
        collapseThenScroll(index, p)
    }

    /** 先折叠头部（分类条吸顶），再让页面平滑滚动 */
    private fun collapseThenScroll(index: Int, p: ViewPager2) {
        val bar = appBar
        if (bar == null || appBarRange <= 0 || -appBarOffset >= appBarRange) {
            startPageScroll(index, p)
            return
        }
        pendingScrollIndex = index
        bar.setExpanded(false, true)
        // 兜底：折叠回调未到达完全收起时也能继续切页
        bar.postDelayed({
            if (pendingScrollIndex == index) startPendingPageScroll()
        }, 500)
    }

    private fun startPendingPageScroll() {
        val index = pendingScrollIndex
        if (index < 0) return
        pendingScrollIndex = -1
        val p = pager ?: return
        startPageScroll(index, p)
    }

    /** 固定时长的位移动画切页，与「我的」一致 */
    private fun startPageScroll(index: Int, p: ViewPager2) {
        if (!isAdded || !p.isAttachedToWindow) return
        val rv = p.getChildAt(0) as? RecyclerView ?: run {
            p.setCurrentItem(index, false)
            return
        }
        val token = ++pageScrollToken
        val width = rv.width.coerceAtLeast(1)
        val fromOffset = rv.computeHorizontalScrollOffset()
        val toOffset = index * width
        val pages = abs(toOffset - fromOffset).toFloat() / width
        val duration = (260f + 70f * pages).toLong().coerceIn(300L, 640L)
        val startTime = SystemClock.uptimeMillis()
        val runner = object : Runnable {
            override fun run() {
                if (token != pageScrollToken || !isAdded || pager !== p || !p.isAttachedToWindow) return
                val t = ((SystemClock.uptimeMillis() - startTime).toFloat() / duration).coerceIn(0f, 1f)
                val target = fromOffset + (toOffset - fromOffset) *
                    pageScrollInterpolator.getInterpolation(t)
                rv.scrollBy((target - rv.computeHorizontalScrollOffset()).toInt(), 0)
                if (t < 1f) {
                    p.postOnAnimation(this)
                } else {
                    p.setCurrentItem(index, false)
                    finishTransition()
                }
            }
        }
        p.postOnAnimation(runner)
    }

    private fun finishTransition() {
        if (!transitionActive && !tapAnimating) return
        transitionActive = false
        if (tapAnimating) {
            tapAnimating = false
            tabIndicator?.animate()?.cancel()
            tabIndicator?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(150)?.start()
        }
        currentTab = pager?.currentItem ?: currentTab
        applyTabColors(currentTab)
        // 动画停稳后再加载当前页，并延迟预取下相邻页
        val p = pager
        pageAdapters[currentTab]?.ensureLoaded()
        p?.postDelayed({
            if (!isAdded || pager !== p) return@postDelayed
            val cur = p.currentItem
            pageAdapters[cur - 1]?.ensureLoaded()
            pageAdapters[cur + 1]?.ensureLoaded()
        }, 250)
    }

    /** 分类条横向拖动：fakeDrag 让内容页跟手滚动 */
    private fun tabTouchListener(bar: View): View.OnTouchListener {
        val slop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var dragging = false
        return View.OnTouchListener { _, e ->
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
                        val p = pager
                        pageScrollToken++
                        if (p != null && p.beginFakeDrag()) {
                            dragging = true
                            fakeDragging = true
                            tapAnimating = false
                            transitionActive = true
                            dragProgress = p.currentItem.toFloat()
                            lastX = e.rawX
                            tabIndicator?.animate()?.cancel()
                            tabIndicator?.scaleX = 1.15f
                            tabIndicator?.scaleY = 1.15f
                            bar.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    if (dragging) {
                        val delta = e.rawX - lastX
                        lastX = e.rawX
                        if (delta != 0f) {
                            val spacing = if (tabCenters.size > 1) tabCenters[1] - tabCenters[0] else 1f
                            val scale = if (spacing > 0f) bar.width / spacing else 1f
                            pager?.fakeDragBy(-delta * scale)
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
                        endTabDrag(true)
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        bar.parent?.requestDisallowInterceptTouchEvent(false)
                        endTabDrag(false)
                        true
                    } else {
                        false
                    }
                }

                else -> false
            }
        }
    }

    private fun endTabDrag(snap: Boolean) {
        if (!fakeDragging) return
        fakeDragging = false
        tabIndicator?.animate()?.cancel()
        tabIndicator?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(120)?.start()
        val p = pager ?: return
        if (!p.isAttachedToWindow) return
        if (!snap) {
            p.endFakeDrag()
            p.setCurrentItem(currentTab, true)
            finishTransition()
            return
        }
        val nearest = dragProgress.roundToInt().coerceIn(0, catCount - 1)
        val start = SystemClock.uptimeMillis()
        val freeze = object : Runnable {
            override fun run() {
                if (!isAdded || pager !== p || !p.isAttachedToWindow) {
                    if (p.isFakeDragging) p.endFakeDrag()
                    finishTransition()
                    return
                }
                if (SystemClock.uptimeMillis() - start < 120) {
                    p.fakeDragBy(0f)
                    p.postDelayed(this, 20)
                } else {
                    p.endFakeDrag()
                    p.post {
                        if (p.currentItem != nearest) p.setCurrentItem(nearest, true)
                        finishTransition()
                    }
                }
            }
        }
        freeze.run()
    }

    /** 横屏内容页：每个分类一个 RecyclerView，独立取数与分页 */
    private inner class CatPagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = catCount

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val rv = RecyclerView(requireContext()).apply {
                layoutManager = GridLayoutManager(requireContext(), spanCount)
                clipToPadding = false
                setPadding(0, dp(8), 0, dp(96))
                // 固定尺寸 + 关闭条目动画，降低跨页滚动时的布局开销
                setHasFixedSize(true)
                itemAnimator = null
                setItemViewCacheSize(16)
                // ViewPager2 要求页面铺满整页
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            return object : RecyclerView.ViewHolder(rv) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val rv = holder.itemView as RecyclerView
            val adapter = pageAdapters.getOrPut(position) { CatPageAdapter(position) }
            if (rv.adapter !== adapter) rv.adapter = adapter
            // 静止状态下预取当前页与相邻页；跨多页动画的途经页保持空白，停稳后再加载
            if (!transitionActive && abs(position - (pager?.currentItem ?: 0)) <= 1) {
                adapter.ensureLoaded()
            }
        }
    }

    private inner class CatPageAdapter(private val catIndex: Int) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<Playlist> = emptyList()
        private var offset = 0
        private var more = true
        private var loading = false
        private var loaded = false

        private val paginated: Boolean
            get() = categories[catIndex].kind.let { it == CatKind.ALL || it == CatKind.TAG }

        private val showFooter: Boolean
            get() = paginated && (more || loading || items.isEmpty())

        fun ensureLoaded() {
            if (loaded || loading) return
            loading = true
            notifyDataSetChanged()
            val cat = categories[catIndex]
            when (cat.kind) {
                CatKind.RECOMMEND -> Api.personalized(24) { r ->
                    apply(r.map { list -> list to false })
                }

                CatKind.TOPLISTS -> Api.toplists { r ->
                    apply(r.map { list -> list to false })
                }

                CatKind.ALL, CatKind.TAG -> Api.playlistByCat(cat.tag, 24, 0) { r ->
                    apply(r)
                }
            }
        }

        private fun apply(r: Result<Pair<List<Playlist>, Boolean>>) {
            loading = false
            if (!isAdded) return
            r.onSuccess { (list, moreFlag) ->
                loaded = true
                items = list
                offset = list.size
                more = moreFlag
                notifyDataSetChanged()
            }.onFailure {
                notifyDataSetChanged()
                showError(it)
            }
        }

        private fun loadMore() {
            if (loading || !more) return
            loading = true
            notifyItemChanged(items.size)
            Api.playlistByCat(categories[catIndex].tag, 24, offset) { r ->
                loading = false
                if (!isAdded) return@playlistByCat
                r.onSuccess { (list, moreFlag) ->
                    offset += list.size
                    more = moreFlag
                    val existing = items.mapTo(HashSet()) { it.id }
                    items = items + list.filterNot { existing.contains(it.id) }
                    notifyDataSetChanged()
                }.onFailure {
                    notifyDataSetChanged()
                    showError(it)
                }
            }
        }

        override fun getItemCount(): Int = items.size + if (showFooter) 1 else 0

        override fun getItemViewType(position: Int): Int =
            if (showFooter && position == items.size) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 1) {
                LoadMoreVH(inf.inflate(R.layout.item_load_more, parent, false))
            } else {
                PlaylistVH(inf.inflate(R.layout.item_playlist, parent, false))
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            if (h is LoadMoreVH) {
                val b = h.button
                when {
                    loading -> { b.text = getString(R.string.loading); b.isEnabled = false }
                    !more -> { b.text = getString(R.string.no_more); b.isEnabled = false }
                    else -> { b.text = getString(R.string.load_more); b.isEnabled = true }
                }
                b.setOnClickListener { loadMore() }
            } else if (h is PlaylistVH) {
                val p = items[pos]
                h.name.text = p.name
                h.count.text = formatCount(p.playCount)
                ImageLoader.load(h.cover, p.cover, 300)
                h.itemView.setOnClickListener {
                    startActivity(PlaylistActivity.launch(requireContext(), p.id, p.name))
                }
            }
        }
    }

    // ---------- 竖屏适配器 ----------

    private inner class HomeAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = 1 + playlists.size + 1

        override fun getItemViewType(position: Int): Int = when (position) {
            0 -> 0
            itemCount - 1 -> 2
            else -> 1
        }

        override fun onCreateViewHolder(group: ViewGroup, type: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(group.context)
            return when (type) {
                0 -> HeaderVH(inf.inflate(R.layout.item_home_header, group, false))
                2 -> LoadMoreVH(inf.inflate(R.layout.item_load_more, group, false))
                else -> PlaylistVH(inf.inflate(R.layout.item_playlist, group, false))
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            if (h is HeaderVH) {
                header = h
                bindHeader(h)
            } else if (h is LoadMoreVH) {
                val b = h.button
                if (!portraitPaginated) {
                    b.visibility = View.GONE
                    return
                }
                b.visibility = View.VISIBLE
                when {
                    loadingMore -> { b.text = getString(R.string.loading); b.isEnabled = false }
                    !squareMore -> { b.text = getString(R.string.no_more); b.isEnabled = false }
                    else -> { b.text = getString(R.string.load_more); b.isEnabled = true }
                }
                b.setOnClickListener { loadMorePortrait() }
            } else if (h is PlaylistVH) {
                val p = playlists[pos - 1]
                h.name.text = p.name
                h.count.text = formatCount(p.playCount)
                ImageLoader.load(h.cover, p.cover, 300)
                h.itemView.setOnClickListener {
                    startActivity(PlaylistActivity.launch(requireContext(), p.id, p.name))
                }
            }
        }
    }

    // ---------- 头部 ----------

    private fun bindHeader(h: HeaderVH) {
        // 横屏等宽并排；竖屏上下堆叠
        val lpDaily = h.cardDaily.layoutParams as LinearLayout.LayoutParams
        val lpFm = h.cardFm.layoutParams as LinearLayout.LayoutParams
        if (isLandscape) {
            h.cardsRow.orientation = LinearLayout.HORIZONTAL
            lpDaily.width = 0
            lpDaily.weight = 1f
            lpDaily.height = dp(156)
            lpFm.width = 0
            lpFm.weight = 1f
            lpFm.height = dp(156)
            lpFm.marginStart = dp(12)
            lpFm.topMargin = 0
        } else {
            h.cardsRow.orientation = LinearLayout.VERTICAL
            lpDaily.width = LinearLayout.LayoutParams.MATCH_PARENT
            lpDaily.weight = 0f
            lpDaily.height = dp(128)
            lpFm.width = LinearLayout.LayoutParams.MATCH_PARENT
            lpFm.weight = 0f
            lpFm.height = dp(128)
            lpFm.marginStart = 0
            lpFm.topMargin = dp(12)
        }
        h.cardDaily.layoutParams = lpDaily
        h.cardFm.layoutParams = lpFm

        // 封面保持正方形：横屏 132dp，竖屏 104dp
        val coverSize = dp(if (isLandscape) 132 else 104)
        h.fmCover.layoutParams = (h.fmCover.layoutParams as LinearLayout.LayoutParams).apply {
            width = coverSize
            height = coverSize
        }

        // 首次绑定初始化兜底色；重复绑定（如每日推荐封面刷新）不打断取色动画
        if (fmColorValue == 0) fmColorValue = fallbackFmBg(h)
        applyFmGradient(h, fmColorValue)
        if (h.fmCover.tag == null) h.fmCover.tag = ""

        ImageLoader.load(h.dailyCover, dailyCoverUrl, 600)
        h.cardDaily.setOnClickListener {
            if (!Prefs.loggedIn) needLogin() else startActivity(PlaylistActivity.daily(requireContext()))
        }
        h.dailyPlay.setOnClickListener { playDaily() }

        h.cardFm.setOnClickListener { toggleFm() }
        h.fmPlay.setOnClickListener { toggleFm() }
        h.fmNext.setOnClickListener { nextFm(dislike = false) }
        h.fmDislike.setOnClickListener { nextFm(dislike = true) }

        h.categoryButton.setOnClickListener { showCategoryDialog() }
        updateCategoryButton()
        refreshFm()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private class HeaderVH(v: View) : RecyclerView.ViewHolder(v) {
        val cardsRow: LinearLayout = v.findViewById(R.id.cards_row)
        val cardDaily: MaterialCardView = v.findViewById(R.id.card_daily)
        val dailyCover: ImageView = v.findViewById(R.id.daily_cover)
        val dailyPlay: ImageButton = v.findViewById(R.id.daily_play)
        val cardFm: MaterialCardView = v.findViewById(R.id.card_fm)
        val fmGradient: View = v.findViewById(R.id.fm_gradient)
        val fmCover: ImageView = v.findViewById(R.id.fm_cover)
        val fmTitle: TextView = v.findViewById(R.id.fm_title)
        val fmArtist: TextView = v.findViewById(R.id.fm_artist)
        val fmPlay: ImageButton = v.findViewById(R.id.fm_play)
        val fmNext: ImageButton = v.findViewById(R.id.fm_next)
        val fmDislike: ImageButton = v.findViewById(R.id.fm_dislike)
        val fmLabel: TextView = v.findViewById(R.id.fm_label)
        val categoryButton: MaterialButton = v.findViewById(R.id.category_button)
    }

    private class LoadMoreVH(v: View) : RecyclerView.ViewHolder(v) {
        val button: MaterialButton = v.findViewById(R.id.btn_load_more)
    }

    private class PlaylistVH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
    }

    // ---------- 每日推荐 ----------

    private fun loadDaily() {
        Api.recommendSongs { r ->
            if (!isAdded) return@recommendSongs
            val list = r.getOrNull() ?: return@recommendSongs
            if (list.isEmpty()) return@recommendSongs
            dailySongs = list
            dailyCoverUrl = list.first().cover
            refreshDaily()
        }
    }

    private fun refreshDaily() {
        val h = header ?: return
        ImageLoader.load(h.dailyCover, dailyCoverUrl, 600)
        if (recycler?.adapter != null) recycler?.adapter?.notifyItemChanged(0)
    }

    private fun playDaily() {
        if (!Prefs.loggedIn) {
            needLogin()
            return
        }
        if (dailySongs.isNotEmpty()) {
            PlayerService.play(requireContext(), dailySongs, 0)
        } else {
            Api.recommendSongs { r ->
                if (!isAdded) return@recommendSongs
                val list = r.getOrNull() ?: return@recommendSongs
                if (list.isEmpty()) return@recommendSongs
                dailySongs = list
                PlayerService.play(requireContext(), list, 0)
            }
        }
    }

    // ---------- 私人FM ----------

    /** 拉取首批私人FM；[then] 参数表示是否真的拿到了新歌（没有新歌时不做任何播放动作） */
    private fun loadFm(then: ((Boolean) -> Unit)? = null) {
        if (fmLoading) return
        fmLoading = true
        fetchFmSongs { list ->
            fmLoading = false
            if (!isAdded) return@fetchFmSongs
            if (list.isEmpty()) {
                then?.invoke(false)
                return@fetchFmSongs
            }
            fmSongs = list.toMutableList()
            fmIndex = 0
            refreshFm()
            then?.invoke(true)
        }
    }

    /**
     * 拉取一批私人FM。
     *
     * radio/get 是无参数、无分页的有状态接口：每次只返回一小批（通常 3 首），
     * 返回内容由服务端按本账号近期行为决定。所以这里一次只请求一批，
     * 绝不为了凑够固定数量在没有任何播放行为时连发多次——那样服务端只会回同一批，
     * 客户端只能越去重越少，最后回退到重复的旧歌。
     *
     * 当前不加任何本地去重，直接使用服务端返回的批次（观察服务端推荐池的滚动效果）。
     */
    private fun fetchFmSongs(cb: (List<Song>) -> Unit) {
        lastFmFetchAt = System.currentTimeMillis()

        fun step(attempt: Int) {
            Api.personalFm { r ->
                if (!isAdded) return@personalFm
                if (r.isFailure && attempt < 1) {
                    // 网络异常：1 秒后重试一次，避免瞬间连击触发风控
                    val v = view
                    if (v != null) v.postDelayed({ if (isAdded) step(attempt + 1) }, 1000L)
                    else cb(emptyList())
                    return@personalFm
                }
                cb(r.getOrNull().orEmpty())
            }
        }
        step(0)
    }

    /**
     * 预取下一批私人FM：每首歌起播后（服务端已收到 startplay）再请求一次，
     * 与官方客户端"逐首预取"一致；请求带最小时隔，避免用户连续切歌时连发。
     */
    private fun appendFm() {
        if (fmLoading || !Prefs.loggedIn) return
        if (System.currentTimeMillis() - lastFmFetchAt < FM_FETCH_GAP_MS) return
        fmLoading = true
        fetchFmSongs { list ->
            fmLoading = false
            if (!isAdded) {
                PlayerService.instance?.onFmNeedMoreFailed()
                return@fetchFmSongs
            }
            if (list.isEmpty()) {
                // 队尾等歌时若这次请求没拿到歌，服务需要回绕兜底，不能一直等
                PlayerService.instance?.onFmNeedMoreFailed()
                return@fetchFmSongs
            }
            val before = fmSongs.size
            fmSongs.addAll(list)
            // 播放服务持有的正是这个列表实例：通知它把新增下标并入播放顺序，
            // 否则顺序模式仍按旧 order 播到队尾后回绕，听起来像只在几首歌里循环。
            val svc = PlayerService.instance
            if (svc != null && svc.queue === fmSongs) svc.onQueueAppended(before)
        }
    }

    private val fmNow: Song?
        get() {
            val svc = PlayerService.instance
            if (svc != null && fmSongs.isNotEmpty() && svc.queue === fmSongs) return svc.currentSong
            return fmSongs.getOrNull(fmIndex)
        }

    private val fmPlaying: Boolean
        get() {
            val svc = PlayerService.instance ?: return false
            return fmSongs.isNotEmpty() && svc.queue === fmSongs && svc.playing
        }

    private fun toggleFm() {
        if (!Prefs.loggedIn) {
            needLogin()
            return
        }
        val svc = PlayerService.instance
        if (svc != null && fmSongs.isNotEmpty() && svc.queue === fmSongs) {
            svc.togglePlay()
            return
        }
        if (fmSongs.isEmpty()) loadFm { ok -> if (ok) startFm() } else startFm()
    }

    private fun startFm() {
        if (fmSongs.isEmpty()) return
        PlayerService.playFm(requireContext(), fmSongs, fmIndex.coerceIn(0, fmSongs.size - 1))
    }

    /** 沿用服务中正在播放的 FM 队列（页面重建后恢复卡片与播放状态） */
    @Suppress("UNCHECKED_CAST")
    private fun adoptFmQueue(svc: PlayerService) {
        val q = svc.queue
        fmSongs = if (q is MutableList<*>) {
            q as MutableList<Song>
        } else {
            q.toMutableList()
        }
        fmIndex = svc.index.coerceIn(0, fmSongs.size - 1)
        refreshFm()
    }

    /**
     * FM 队尾补歌：成功时把新歌追加到服务正在播放的同一列表实例，服务随后自动续播；
     * 失败、未登录或队列已切换时通知服务回绕兜底，避免停在队尾无声。
     */
    private fun onFmQueueEnd() {
        val svc = PlayerService.instance
        if (svc == null || !svc.fmQueue || svc.queue !== fmSongs || !Prefs.loggedIn) {
            PlayerService.instance?.onFmNeedMoreFailed()
            return
        }
        // 已有请求在途：它完成后会走 onQueueAppended 继续播放
        if (fmLoading) return
        fmLoading = true
        fetchFmSongs { list ->
            fmLoading = false
            if (!isAdded || list.isEmpty()) {
                PlayerService.instance?.onFmNeedMoreFailed()
                return@fetchFmSongs
            }
            val before = fmSongs.size
            fmSongs.addAll(list)
            val s = PlayerService.instance
            if (s != null && s.queue === fmSongs) s.onQueueAppended(before)
            else s?.onFmNeedMoreFailed()
        }
    }

    private fun nextFm(dislike: Boolean) {
        if (!Prefs.loggedIn) {
            needLogin()
            return
        }
        if (fmSongs.isEmpty()) {
            loadFm { ok -> if (ok) nextFm(dislike) }
            return
        }
        if (dislike) {
            val cur = fmSongs.getOrNull(fmIndex.coerceIn(0, fmSongs.size - 1))
            val rest = fmSongs.toMutableList()
            rest.removeAt(fmIndex.coerceIn(0, rest.size - 1))
            fmSongs = rest
            // 上报垃圾桶：服务端据此减少同类推荐；只本地删歌的话下一批还会推同样的歌
            cur?.let { Api.fmTrash(it) }
            if (fmSongs.isEmpty()) {
                fmIndex = 0
                loadFm { ok -> if (ok) startFm() }
                return
            }
            if (fmIndex > fmSongs.size - 1) fmIndex = 0
            startFm()
            return
        }
        if (fmIndex + 1 >= fmSongs.size) {
            loadFm { ok -> if (ok) startFm() }
        } else {
            fmIndex++
            startFm()
        }
    }

    private fun refreshFm() {
        val h = header ?: return
        val song = fmNow
        h.fmTitle.text = song?.name ?: getString(R.string.personal_fm)
        h.fmArtist.text = song?.artists ?: ""
        h.fmPlay.setImageResource(if (fmPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        bindFmCover(h, song?.cover)
    }

    /** 同一张封面只加载一次；加载完成后同时设置图片与卡片背景色 */
    private fun bindFmCover(h: HeaderVH, url: String?) {
        val key = url ?: ""
        if (h.fmCover.tag == key) return
        h.fmCover.tag = key
        h.fmCover.setImageDrawable(null)
        if (url.isNullOrEmpty()) {
            applyFmColors(h, fallbackFmBg(h), whiteText = false)
            return
        }
        ImageLoader.bitmap(url, 240) { bmp ->
            if (!isAdded || header !== h || h.fmCover.tag != key) return@bitmap
            if (bmp != null) h.fmCover.setImageBitmap(bmp)
            applyFmPalette(h, key, bmp)
        }
    }

    private fun applyFmPalette(h: HeaderVH, url: String, bmp: Bitmap?) {
        fmColorCache[url]?.let {
            applyFmColors(h, it, whiteText = true)
            return
        }
        val color = bmp?.let { extractFmColor(it) }
        if (color == null) {
            applyFmColors(h, fallbackFmBg(h), whiteText = false)
            return
        }
        if (fmColorCache.size > 64) fmColorCache.clear()
        fmColorCache[url] = color
        applyFmColors(h, color, whiteText = true)
    }

    private fun applyFmColors(h: HeaderVH, background: Int, whiteText: Boolean) {
        val fg = if (whiteText) Color.WHITE else fallbackFmFg(h)
        h.fmTitle.setTextColor(fg)
        h.fmArtist.setTextColor(fg)
        h.fmArtist.alpha = if (whiteText) 0.85f else 0.7f
        h.fmLabel.setTextColor(fg)
        val tint = ColorStateList.valueOf(fg)
        ImageViewCompat.setImageTintList(h.fmDislike, tint)
        ImageViewCompat.setImageTintList(h.fmPlay, tint)
        ImageViewCompat.setImageTintList(h.fmNext, tint)
        animateFmBackground(h, background)
    }

    private fun animateFmBackground(h: HeaderVH, target: Int) {
        fmColorAnimator?.cancel()
        val from = fmColorValue
        if (from == 0 || from == target) {
            fmColorValue = target
            applyFmGradient(h, target)
            return
        }
        val anim = ValueAnimator.ofObject(ArgbEvaluator(), from, target)
        anim.duration = 280L
        anim.addUpdateListener {
            val c = it.animatedValue as Int
            fmColorValue = c
            applyFmGradient(h, c)
        }
        fmColorAnimator = anim
        anim.start()
    }

    /** 左上偏亮、右下偏暗的轻微渐变，圆角与卡片一致 */
    private fun applyFmGradient(h: HeaderVH, base: Int) {
        val gd = h.fmGradient.background as? GradientDrawable ?: GradientDrawable()
        gd.orientation = GradientDrawable.Orientation.TL_BR
        gd.cornerRadius = dp(16).toFloat()
        gd.colors = CoverPalette.gradientColors(base)
        h.fmGradient.background = gd
    }

    /** 从封面提取主色：与桌面小组件共用 CoverPalette，保证两端取色完全一致 */
    private fun extractFmColor(src: Bitmap): Int? {
        if (src.width <= 0 || src.height <= 0) return null
        val scaled = Bitmap.createScaledBitmap(src, 32, 32, false)
        val pixels = IntArray(32 * 32)
        scaled.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        if (scaled !== src) scaled.recycle()
        return CoverPalette.extract(pixels, 32, 32)
    }

    private fun fallbackFmBg(h: HeaderVH): Int = MaterialColors.getColor(
        h.cardFm, com.google.android.material.R.attr.colorSecondaryContainer, 0xFFF3DED7.toInt()
    )

    private fun fallbackFmFg(h: HeaderVH): Int = MaterialColors.getColor(
        h.cardFm, com.google.android.material.R.attr.colorOnSecondaryContainer, 0xFF2C1512.toInt()
    )

    private fun needLogin() {
        if (!isAdded) return
        Toast.makeText(requireContext(), R.string.not_logged_in, Toast.LENGTH_SHORT).show()
        startActivity(Intent(requireContext(), LoginActivity::class.java))
    }

    private fun showError(t: Throwable) {
        if (!isAdded) return
        Snackbar.make(requireView(), t.message ?: getString(R.string.error_network), Snackbar.LENGTH_SHORT).show()
    }

    companion object {
        fun formatCount(n: Long): String = when {
            n >= 100_000_000 -> String.format("%.1f亿", n / 100_000_000.0)
            n >= 10_000 -> "${n / 10_000}万"
            else -> n.toString()
        }
    }
}
