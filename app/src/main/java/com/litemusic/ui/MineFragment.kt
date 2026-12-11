package com.litemusic.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litemusic.Api
import com.litemusic.HistoryStore
import com.litemusic.ImageLoader
import com.litemusic.PlayRecordItem
import com.litemusic.Playlist
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import com.litemusic.player.PlayerWidget
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 我的页。
 *
 * 竖屏：登录卡 + 我喜欢的音乐 + 可折叠的歌单/专辑/艺人分区（保持原样）。
 * 横屏：音乐库布局——顶部账号栏与我喜欢的音乐卡片整体可折叠，
 * 下方分类切换条（歌单/专辑/艺人/听歌排行）吸顶，点击分类自动收起大卡片。
 */
class MineFragment : Fragment() {

    private lateinit var recycler: RecyclerView
    private var playlists: List<Playlist> = emptyList()
    private var albums: List<Playlist> = emptyList()
    private var artists: List<Playlist> = emptyList()
    private var likedSongs: List<Song> = emptyList()
    private var likedId = 0L
    private var likedLoading = false
    private var playlistsExpanded = true
    private var albumsExpanded = true
    private var artistsExpanded = true
    private var albumsFailed = false
    private var albumsError: String? = null
    private var playlistsFailed = false
    private var artistsFailed = false

    // ---- 横屏音乐库状态 ----
    private var currentTab = TAB_PLAYLISTS
    /** 竖屏当前展示的音乐库分类（歌单/专辑/艺人/排行） */
    private var portraitSection = SECTION_PLAYLIST
    private var rankMode = RANK_WEEK
    private var weekRanks: List<PlayRecordItem> = emptyList()
    private var allRanks: List<PlayRecordItem> = emptyList()
    private var rankLoading = false
    private var rankLoaded = false
    private var rankError: String? = null

    private var appBar: AppBarLayout? = null
    private var likedCard: View? = null
    private var likedCover: ImageView? = null
    private var likedCount: TextView? = null
    private var likedPlay: ImageButton? = null
    private var heroSongs: RecyclerView? = null
    private var tabItems: LinearLayout? = null
    private var tabIndicator: View? = null
    private var tabCenters = FloatArray(0)
    private var tabActiveColor = 0
    private var tabInactiveColor = 0
    /** 已写入的标签颜色，避免滚动时每帧重复 setTextColor 触发重绘 */
    private val tabColorCache = HashMap<Int, Int>()

    // 横屏：五个分类页各自一个 RecyclerView，由 ViewPager2 承载
    private var pager: ViewPager2? = null
    private var playlistPage: LibPageAdapter? = null
    private var albumPage: LibPageAdapter? = null
    private var artistPage: LibPageAdapter? = null
    private var historyPage: LibPageAdapter? = null
    private var rankPage: LibPageAdapter? = null
    /** 历史页当前展示的歌曲，点击行时用它整队播放 */
    private var historySongs: List<Song> = emptyList()
    private var fakeDragging = false
    private var dragProgress = 0f
    private var heroSongsShown: List<Song> = emptyList()

    /** 点击分类时的缩放状态；指示条位置完全由页面滚动驱动，与底栏一致 */
    private var tapAnimating = false
    private var tapFrom = 0f
    private var tapTo = 0f
    /** 点击切页期间抑制途经页的标签点亮，目标标签在动画结束时与指示条同步切换 */
    private var suppressTabColors = false
    /** 等待大卡片收起后再触发的目标页；-1 表示没有待处理切页 */
    private var pendingScrollIndex = -1
    private var appBarOffset = 0
    private var appBarRange = 1
    private var appBarOffsetListener: AppBarLayout.OnOffsetChangedListener? = null
    /** 分类切换期间（收起卡片 + 页面滚动）暂缓列表刷新，避免动画末尾掉帧 */
    private var transitionActive = false
    private var pendingRebuild = false
    /** 点击切页动画令牌：新的切页或手指拖拽都会使旧动画失效 */
    private var pageScrollToken = 0
    private val pageScrollInterpolator =
        androidx.core.view.animation.PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)

    /** 横屏卡片网格列数：与首页使用同一套按宽度计算的规则，不再写死 */
    private var landColumns = 2

    private val isLandscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, s: Bundle?): View {
        return inflater.inflate(R.layout.fragment_mine, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        if (isLandscape) {
            // 与首页推荐歌单相同的列数算法：按屏幕宽度约 180dp 一张卡片
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
            landColumns = (widthDp / 180).toInt().coerceAtLeast(2)
            setupLibrary(view)
        } else {
            recycler = view.findViewById(R.id.recycler)
            recycler.layoutManager = LinearLayoutManager(requireContext())
            recycler.adapter = MineAdapter()
        }
    }

    /** 横屏歌单网格：自建与收藏之间的竖向分割线位置（收藏首项下标，-1 表示不画） */
    private var playlistDividerPos = -1

    private inner class PlaylistGroupDivider(context: android.content.Context) : RecyclerView.ItemDecoration() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            val tv = android.util.TypedValue()
            context.theme.resolveAttribute(
                com.google.android.material.R.attr.colorOutlineVariant, tv, true
            )
            color = tv.data
            strokeWidth = 1.5f * context.resources.displayMetrics.density
        }

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val pos = playlistDividerPos
            if (pos <= 0) return
            val vh = parent.findViewHolderForAdapterPosition(pos) ?: return
            val child = vh.itemView
            // 放在左右两个卡片缝隙的正中间
            val prev = parent.findViewHolderForAdapterPosition(pos - 1)?.itemView
            val x = if (prev != null && Math.abs(prev.top - child.top) < 2) {
                (prev.right + child.left) / 2f
            } else {
                child.left - 4f * parent.resources.displayMetrics.density
            }
            c.drawLine(x, child.top.toFloat(), x, child.bottom.toFloat(), paint)
        }
    }

    /** 竖屏：自建歌单左滑删除，露出红色垃圾桶 */
    private fun attachPortraitSwipe() {
        // 已移除滑动删除，保留长按删除
    }

    /** 自建歌单：未收藏、非历史、创建者是自己 */
    private fun isMyPlaylist(p: Playlist): Boolean =
        !p.history && !p.subscribed && p.creatorId > 0 && p.creatorId == Prefs.userId

    private fun confirmDeletePlaylist(p: Playlist, onCancel: () -> Unit = {}) {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete_playlist)
            .setMessage(getString(R.string.delete_playlist_confirm, p.name))
            .setPositiveButton(R.string.delete) { _, _ -> deletePlaylistDirect(p) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
        // 对话框是独立窗口，需单独注入自定义主题色，否则按钮残留默认红
        ThemeAccent.applyDialog(dialog, requireContext())
    }

    /** 长按进度走满后直接删除自建歌单 */
    private fun deletePlaylistDirect(p: Playlist) {
        Api.deletePlaylist(p.id) { r ->
            if (!isAdded) return@deletePlaylist
            if (r.isSuccess) {
                playlists = playlists.filterNot { it.id == p.id }
                Toast.makeText(requireContext(), R.string.deleted, Toast.LENGTH_SHORT).show()
                rebuild()
            } else {
                Toast.makeText(
                    requireContext(),
                    r.exceptionOrNull()?.message ?: getString(R.string.delete_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // ---------- 横屏音乐库骨架 ----------

    private fun setupLibrary(view: View) {
        appBar = view.findViewById(R.id.app_bar)
        // 跟踪大卡片折叠进度：完全收起后再开始页面平滑滚动
        appBarOffsetListener = AppBarLayout.OnOffsetChangedListener { layout, offset ->
            appBarOffset = offset
            appBarRange = layout.totalScrollRange
            if (pendingScrollIndex >= 0 && layout.totalScrollRange > 0 &&
                -offset >= layout.totalScrollRange
            ) {
                startPendingPageScroll()
            }
        }.also { appBar?.addOnOffsetChangedListener(it) }
        likedCard = view.findViewById(R.id.liked_card)
        likedCover = view.findViewById(R.id.liked_cover)
        likedCount = view.findViewById(R.id.liked_count)
        likedPlay = view.findViewById(R.id.liked_play)
        heroSongs = view.findViewById<RecyclerView>(R.id.hero_songs)?.apply {
            layoutManager = GridLayoutManager(requireContext(), HERO_COLUMNS)
            isNestedScrollingEnabled = false
            itemAnimator = null
        }

        likedCard?.setOnClickListener {
            if (Prefs.loggedIn) openLiked()
            else startActivity(Intent(requireContext(), LoginActivity::class.java))
        }
        likedPlay?.setOnClickListener {
            when {
                !Prefs.loggedIn -> startActivity(Intent(requireContext(), LoginActivity::class.java))
                likedSongs.isNotEmpty() -> PlayerService.play(requireContext(), likedSongs, 0)
            }
        }

        // 五个分类页：各自持有独立数据，由 ViewPager2 承载并跟手滚动
        playlistPage = LibPageAdapter(SECTION_PLAYLIST)
        albumPage = LibPageAdapter(SECTION_ALBUM)
        artistPage = LibPageAdapter(SECTION_ARTIST)
        historyPage = LibPageAdapter(SECTION_HISTORY)
        rankPage = LibPageAdapter(SECTION_RANKING)

        pager = view.findViewById<ViewPager2>(R.id.library_pager)?.apply {
            orientation = ViewPager2.ORIENTATION_HORIZONTAL
            isUserInputEnabled = false
            offscreenPageLimit = TAB_COUNT - 1
            adapter = LibraryPagerAdapter()
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageScrolled(
                    position: Int,
                    positionOffset: Float,
                    positionOffsetPixels: Int,
                ) {
                    dragProgress = position + positionOffset
                    // 指示条与页面滚动完全同步，和底栏一致
                    moveIndicatorByPage(position, positionOffset)
                    applyTabColorsProgress(position, positionOffset)
                    // 点按切页：前半程放大、后半程恢复
                    if (tapAnimating && !fakeDragging) {
                        val span = tapTo - tapFrom
                        if (span != 0f) {
                            val progress = ((position + positionOffset) - tapFrom) / span
                            val p = progress.coerceIn(0f, 1f)
                            val scale = 1f + 0.12f * sin(PI * p).toFloat()
                            tabIndicator?.scaleX = scale
                            tabIndicator?.scaleY = scale
                        }
                    }
                }

                override fun onPageSelected(position: Int) {
                    // 点击切页动画进行中：途经页不点亮，等动画结束时统一设置目标标签
                    if (suppressTabColors) return
                    if (currentTab != position) {
                        currentTab = position
                        // 滑动过程由 onPageScrolled 做渐变，停稳后再精确落色
                        if (!transitionActive) updateTabColors()
                        if (position == TAB_RANKING && !rankLoaded) loadRanking()
                        if (position == TAB_HISTORY) historyPage?.submit(buildHistoryRows())
                    }
                }

                override fun onPageScrollStateChanged(state: Int) {
                    if (state == ViewPager2.SCROLL_STATE_IDLE) finishTransition()
                }
            })
        }

        val bar = view.findViewById<View>(R.id.library_tabs)
        tabItems = view.findViewById(R.id.library_tab_items)
        tabIndicator = view.findViewById(R.id.library_tab_indicator)
        tabActiveColor = ThemeAccent.primary(requireContext())
        tabIndicator?.let { ThemeAccent.tintBackground(it, tabActiveColor) }
        tabInactiveColor = MaterialColors.getColor(
            bar, com.google.android.material.R.attr.colorOnSurfaceVariant, 0
        )
        for (i in TAB_IDS.indices) {
            val item = view.findViewById<TextView>(TAB_IDS[i])
            item.setOnClickListener { selectLibraryTab(i, animate = true) }
            item.setOnTouchListener(tabTouchListener(bar))
        }
        updateTabColors()
        bar.post {
            refreshTabCenters()
            moveIndicatorByPage(pager?.currentItem ?: 0, 0f)
        }
        bar.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            // 仅在宽度变化（旋转/尺寸调整）时重新定位
            if (right - left != oldRight - oldLeft) {
                refreshTabCenters()
                moveIndicatorByPage(pager?.currentItem ?: 0, 0f)
            }
        }
    }

    /** 点击分类：先收起上方大卡片，收好后再让页面平滑滚动，指示条完全跟随页面滚动 */
    private fun selectLibraryTab(index: Int, animate: Boolean) {
        if (!isAdded) return
        // 上一次分类条拖拽若未正常收尾，先退出 fakeDrag，否则后续点击会被吞掉（表现为分类条卡死）
        pager?.let {
            if (it.isFakeDragging) {
                it.endFakeDrag()
                fakeDragging = false
            }
        }
        val p = pager
        val target = p?.currentItem ?: currentTab
        // 已经在等待/切换同一目标，不重复触发
        if (p != null && pendingScrollIndex == index) return
        if (p != null && tapAnimating && tapTo.toInt() == index) return
        if (p != null && target != index && animate) {
            // 切换期间暂缓异步数据刷新，避免排行等内容在动画末尾重建导致卡顿
            transitionActive = true
            suppressTabColors = true
            if (index == TAB_RANKING && !rankLoaded) loadRanking()
            if (index == TAB_HISTORY) historyPage?.submit(buildHistoryRows())
            collapseThenScroll(index, p)
        } else {
            if (index == TAB_RANKING && !rankLoaded) loadRanking()
            if (index == TAB_HISTORY) historyPage?.submit(buildHistoryRows())
            suppressTabColors = false
            currentTab = index
            updateTabColors()
            pendingScrollIndex = -1
            transitionActive = false
            tapAnimating = false
            tabIndicator?.animate()?.cancel()
            tabIndicator?.scaleX = 1f
            tabIndicator?.scaleY = 1f
            if (p != null && target != index) p.setCurrentItem(index, false)
            moveIndicatorToCenter(index)
            appBar?.setExpanded(false, true)
            if (pendingRebuild) {
                pendingRebuild = false
                rebuildNow()
            }
        }
    }

    /** 先收起大卡片，等折叠完成后再触发页面平滑滚动 */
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

    /**
     * 大卡片已收起，用固定时长的位移动画切页（比 ViewPager2 自带的远距离滚动更快）。
     * 只驱动分类页自身的滚动，不进入 fakeDrag，也不影响其他界面的动画。
     */
    private fun startPageScroll(index: Int, p: ViewPager2) {
        if (!isAdded || !p.isAttachedToWindow) {
            suppressTabColors = false
            return
        }
        val rv = p.getChildAt(0) as? RecyclerView ?: run {
            p.setCurrentItem(index, false)
            currentTab = index
            suppressTabColors = false
            updateTabColors()
            moveIndicatorToCenter(index)
            finishTransition()
            return
        }
        if (p.isFakeDragging) p.endFakeDrag()
        tapFrom = dragProgress
        tapTo = index.toFloat()
        tapAnimating = true
        transitionActive = true
        val token = ++pageScrollToken
        val width = rv.width.coerceAtLeast(1)
        val fromOffset = rv.computeHorizontalScrollOffset()
        val toOffset = index * width
        val pages = abs(toOffset - fromOffset).toFloat() / width
        val duration = (260f + 70f * pages).toLong().coerceIn(300L, 640L)
        val startTime = SystemClock.uptimeMillis()
        val runner = object : Runnable {
            override fun run() {
                if (token != pageScrollToken || !isAdded || pager !== p ||
                    !p.isAttachedToWindow
                ) {
                    return
                }
                val t = ((SystemClock.uptimeMillis() - startTime).toFloat() / duration)
                    .coerceIn(0f, 1f)
                val target = fromOffset + (toOffset - fromOffset) *
                    pageScrollInterpolator.getInterpolation(t)
                rv.scrollBy((target - rv.computeHorizontalScrollOffset()).toInt(), 0)
                if (t < 1f) {
                    p.postOnAnimation(this)
                } else {
                    // 位移已到位，同步 ViewPager2 当前页，并让目标标签与指示条同帧落定
                    p.setCurrentItem(index, false)
                    currentTab = index
                    suppressTabColors = false
                    updateTabColors()
                    moveIndicatorToCenter(index)
                    finishTransition()
                }
            }
        }
        p.postOnAnimation(runner)
    }

    /** 切换收尾：复位指示条缩放，并补做切换期间积压的列表刷新 */
    private fun finishTransition() {
        val wasTapAnimating = tapAnimating
        transitionActive = false
        if (wasTapAnimating) {
            tapAnimating = false
            tabIndicator?.animate()?.cancel()
            tabIndicator?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(150)?.start()
        } else {
            // 拖拽停稳后精确落色，避免停在渐变中间
            currentTab = pager?.currentItem ?: currentTab
            updateTabColors()
        }
        if (pendingRebuild) {
            pendingRebuild = false
            view?.postDelayed({
                if (!isAdded) return@postDelayed
                // 若延迟期间又开始了新的分类切换，继续积压到下一次停稳
                if (transitionActive) pendingRebuild = true else rebuildNow()
            }, 180)
        }
    }

    private fun updateTabColors() {
        applyTabColors(currentTab)
    }

    private fun applyTabColors(selected: Int) {
        val v = view ?: return
        tabColorCache.clear()
        for (i in TAB_IDS.indices) {
            val color = if (i == selected) tabActiveColor else tabInactiveColor
            tabColorCache[i] = color
            v.findViewById<TextView>(TAB_IDS[i]).setTextColor(color)
        }
    }

    /**
     * 滑动过程中的标签渐变：指示条前端碰到标签边界时开始，
     * 中心到达标签中心时完全点亮；点击动画只处理起点与终点。
     */
    private fun applyTabColorsProgress(position: Int, offset: Float) {
        val items = tabItems ?: return
        val indicator = tabIndicator ?: return
        if (items.childCount < TAB_COUNT || tabCenters.size < TAB_COUNT || indicator.width == 0) return
        val from = position.coerceIn(0, TAB_COUNT - 1)
        val to = (from + 1).coerceAtMost(TAB_COUNT - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        val half = indicator.width / 2f

        val first: Int
        val second: Int
        if (tapAnimating) {
            first = tapFrom.roundToInt().coerceIn(0, TAB_COUNT - 1)
            second = tapTo.roundToInt().coerceIn(0, TAB_COUNT - 1)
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
        if (items.childCount < TAB_COUNT) return
        val centers = FloatArray(TAB_COUNT)
        for (i in 0 until TAB_COUNT) {
            val child = items.getChildAt(i)
            centers[i] = child.left + child.width / 2f
        }
        tabCenters = centers
    }

    /** 根据 ViewPager2 的滚动进度移动指示条，点击与拖拽共用 */
    private fun moveIndicatorByPage(position: Int, offset: Float) {
        val indicator = tabIndicator ?: return
        if (tabCenters.size < TAB_COUNT || indicator.width == 0) return
        val from = position.coerceIn(0, TAB_COUNT - 1)
        val to = (from + 1).coerceAtMost(TAB_COUNT - 1)
        val center = tabCenters[from] + (tabCenters[to] - tabCenters[from]) * offset
        indicator.translationX = center - indicator.width / 2f
    }

    /** 指示条直接对齐某个分类（无动画） */
    private fun moveIndicatorToCenter(index: Int) {
        val indicator = tabIndicator ?: return
        if (tabCenters.size < TAB_COUNT || indicator.width == 0) return
        indicator.animate().cancel()
        indicator.translationX = tabCenters[index] - indicator.width / 2f
        indicator.scaleX = 1f
        indicator.scaleY = 1f
    }

    /**
     * 分类条拖拽：通过 ViewPager2 的 fakeDrag 让整个内容页跟手滚动，
     * 指示条由 onPageScrolled 同步移动；未超过 touchSlop 时交给 TextView 处理点击。
     */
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
                        // 手指接管：让进行中的点击切页动画立即失效
                        pageScrollToken++
                        if (p != null && p.beginFakeDrag()) {
                            dragging = true
                            fakeDragging = true
                            // 拖拽接管：取消待处理的点击切页，动画期间暂缓列表刷新
                            tapAnimating = false
                            suppressTabColors = false
                            pendingScrollIndex = -1
                            transitionActive = true
                            dragProgress = p.currentItem.toFloat()
                            lastX = e.rawX
                            tabIndicator?.animate()?.cancel()
                            tabIndicator?.scaleX = 1.15f
                            tabIndicator?.scaleY = 1.15f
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
                            } else 1f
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
                        endTabDrag(snap = true)
                        true
                    } else {
                        false
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        bar.parent?.requestDisallowInterceptTouchEvent(false)
                        endTabDrag(snap = false)
                        true
                    } else {
                        false
                    }
                }

                else -> false
            }
        }
    }

    /** 结束分类条拖拽：归零速度后吸附到最近页，取消时回到当前页 */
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
            return
        }
        val nearest = dragProgress.roundToInt().coerceIn(0, TAB_COUNT - 1)
        // 先保持约 120ms 零位移，使 FakeDrag 记录的滑动速度归零，避免松手后甩到更远页
        val start = SystemClock.uptimeMillis()
        val freeze = object : Runnable {
            override fun run() {
                if (!isAdded || pager !== p || !p.isAttachedToWindow) {
                    // 兜底退出 fakeDrag，避免停在拖拽状态导致分类条卡死
                    if (p.isFakeDragging) p.endFakeDrag()
                    return
                }
                if (SystemClock.uptimeMillis() - start < 120) {
                    p.fakeDragBy(0f)
                    p.postDelayed(this, 20)
                } else {
                    p.endFakeDrag()
                    p.post {
                        if (p.currentItem != nearest) p.setCurrentItem(nearest, true)
                    }
                }
            }
        }
        freeze.run()
    }

    private fun pageAdapterFor(tab: Int): LibPageAdapter? = when (tab) {
        TAB_PLAYLISTS -> playlistPage
        TAB_ALBUMS -> albumPage
        TAB_ARTISTS -> artistPage
        TAB_HISTORY -> historyPage
        else -> rankPage
    }

    private fun bindLandscapeHeader() {
        val v = view ?: return
        val loggedIn = Prefs.loggedIn
        val nickname = v.findViewById<TextView>(R.id.nickname)
        val sub = v.findViewById<TextView>(R.id.sub)
        val settings = v.findViewById<ImageButton>(R.id.btn_settings)
        // 横屏不显示问候主标题，仅保留“用户名 的音乐库”
        nickname.visibility = View.GONE
        if (loggedIn) {
            val name = Prefs.nickname.ifEmpty { getString(R.string.user_default) }
            sub.text = "$name 的音乐库"
        } else {
            sub.text = getString(R.string.login_tip)
        }
        v.findViewById<View>(R.id.header_root).setOnClickListener {
            startActivity(
                Intent(
                    requireContext(),
                    if (loggedIn) SettingsActivity::class.java else LoginActivity::class.java
                )
            )
        }
        settings.setOnClickListener {
            startActivity(Intent(requireContext(), SettingsActivity::class.java))
        }
    }

    private fun bindLandscapeHero() {
        val songs = likedSongs.take(HERO_SONG_COUNT)
        likedCount?.text = getString(
            R.string.track_count,
            if (Prefs.loggedIn) likedSongs.size else 0
        )
        // 数据未变化时复用现有适配器，避免每次刷新都重建英雄区列表
        if (songs != heroSongsShown) {
            heroSongsShown = songs
            likedCover?.let { ImageLoader.load(it, likedSongs.firstOrNull()?.cover, 600) }
            heroSongs?.visibility = if (songs.isEmpty()) View.INVISIBLE else View.VISIBLE
            heroSongs?.adapter = HeroSongAdapter(songs)
        }
        val canPlay = Prefs.loggedIn && likedSongs.isNotEmpty()
        likedPlay?.isEnabled = canPlay
        likedPlay?.alpha = if (canPlay) 1f else 0.45f
    }

    // ---------- 数据刷新 ----------

    override fun onDestroyView() {
        appBarOffsetListener?.let { appBar?.removeOnOffsetChangedListener(it) }
        appBarOffsetListener = null
        pendingScrollIndex = -1
        tapAnimating = false
        suppressTabColors = false
        transitionActive = false
        pendingRebuild = false
        pageScrollToken++
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        // 自定义主题色变化后重新着色分类条
        if (tabItems != null) {
            tabActiveColor = ThemeAccent.primary(requireContext())
            tabIndicator?.let { ThemeAccent.tintBackground(it, tabActiveColor) }
            updateTabColors()
        }
        refresh()
    }

    private fun refresh() {
        if (isLandscape) rankLoaded = false
        rebuild()
        if (Prefs.loggedIn) {
            val load = {
                if (isLandscape) {
                    loadLikedLibrary()
                } else {
                    LikedStore.refresh { rebuild() }
                }
                Api.userPlaylist(Prefs.userId) { r ->
                    if (!isAdded) return@userPlaylist
                    r.onSuccess { (id, list) ->
                        val changed = id != likedId
                        likedId = id
                        playlists = list
                        playlistsFailed = false
                        rebuild()
                        // 喜欢歌曲详情与完整列表的排序来源保持一致（同一个歌单详情）
                        if (id > 0 && (changed || likedSongs.isEmpty())) {
                            if (isLandscape) loadLikedLibrary() else loadLikedFirst(id)
                        }
                    }.onFailure {
                        playlistsFailed = true
                        rebuild()
                        if (likedSongs.isEmpty()) {
                            if (isLandscape) loadLikedFallback() else loadLikedCover()
                        }
                    }
                }
                Api.albumSublist { r ->
                    if (!isAdded) return@albumSublist
                    r.onSuccess {
                        albums = it
                        albumsFailed = false
                        albumsError = null
                        rebuild()
                    }.onFailure {
                        albumsFailed = true
                        albumsError = it.message
                        rebuild()
                    }
                }
                Api.followedArtists(100, 0) { r ->
                    if (!isAdded) return@followedArtists
                    r.onSuccess {
                        artists = it
                        artistsFailed = false
                        rebuild()
                    }.onFailure {
                        artistsFailed = true
                        rebuild()
                    }
                }
                // 横屏提前预载排行，避免首次点「排行」时数据在切页动画末尾返回造成卡顿
                if (isLandscape) loadRanking()
            }
            // userId 缺失（老版本遗留）时先拉账号信息自愈，否则歌单/红心接口拿不到数据
            if (Prefs.userId == 0L) Api.account { load() } else load()
        } else {
            LikedStore.clear()
            playlists = emptyList()
            albums = emptyList()
            artists = emptyList()
            likedSongs = emptyList()
            likedId = 0
            weekRanks = emptyList()
            allRanks = emptyList()
            rankLoaded = false
            rankError = null
            albumsFailed = false
            playlistsFailed = false
            artistsFailed = false
        }
    }

    /**
     * 竖屏首曲封面：与点进「我喜欢的音乐」时使用同一份歌单详情，
     * 只保留第一首，确保封面与该歌单第一首歌完全一致。
     */
    private fun loadLikedFirst(playlistId: Long) {
        if (!isAdded || likedLoading) return
        likedLoading = true
        Api.playlistDetail(playlistId) { r ->
            likedLoading = false
            if (!isAdded) return@playlistDetail
            val first = r.getOrNull()?.second?.firstOrNull()
            if (first != null) {
                likedSongs = listOf(first)
                rebuild()
            } else {
                loadLikedCover()
            }
        }
    }

    /**
     * 竖屏喜欢歌曲详情拉取失败时的兜底：取 likelist 第一首详情。
     */
    private fun loadLikedCover() {
        if (!isAdded || likedLoading) return
        likedLoading = true
        Api.likelist { r ->
            likedLoading = false
            if (!isAdded) return@likelist
            val first = r.getOrNull()?.firstOrNull()
            if (first == null) {
                if (likedSongs.isNotEmpty()) {
                    likedSongs = emptyList()
                    rebuild()
                }
                return@likelist
            }
            if (likedSongs.firstOrNull()?.id == first && likedSongs.firstOrNull()?.cover != null) return@likelist
            Api.songDetail(listOf(first)) { r2 ->
                if (!isAdded) return@songDetail
                val song = r2.getOrNull()?.firstOrNull() ?: return@songDetail
                likedSongs = listOf(song)
                rebuild()
            }
        }
    }

    /**
     * 横屏喜欢歌曲：直接取「我喜欢的音乐」歌单详情，保证与点进去后的列表顺序完全一致。
     * 歌单 id 未知时等 userPlaylist 返回后再加载；详情失败则退化为 likelist + songDetail。
     */
    private fun loadLikedLibrary() {
        if (!isAdded) return
        if (!isLandscape) {
            LikedStore.refresh { rebuild() }
            return
        }
        if (likedId <= 0) return
        if (likedLoading) return
        likedLoading = true
        Api.playlistDetail(likedId) { r ->
            likedLoading = false
            if (!isAdded) return@playlistDetail
            val songs = r.getOrNull()?.second
            if (songs == null) {
                loadLikedFallback()
            } else {
                likedSongs = songs
                LikedStore.replace(songs.map { it.id })
                rebuild()
            }
        }
    }

    private fun loadLikedFallback() {
        if (likedLoading) return
        likedLoading = true
        Api.likelist { r ->
            if (!isAdded) {
                likedLoading = false
                return@likelist
            }
            val ids = r.getOrNull()
            if (ids == null) {
                likedLoading = false
                rebuild()
                return@likelist
            }
            LikedStore.replace(ids)
            if (ids.isEmpty()) {
                likedLoading = false
                likedSongs = emptyList()
                rebuild()
                return@likelist
            }
            Api.songDetail(ids.take(300)) { r2 ->
                likedLoading = false
                if (!isAdded) return@songDetail
                likedSongs = r2.getOrNull().orEmpty()
                rebuild()
            }
        }
    }

    /** 听歌排行：分别拉最近一周与所有时间，切换时不再请求 */
    private fun loadRanking() {
        if (!isAdded || rankLoading || !Prefs.loggedIn) return
        rankLoading = true
        rankError = null
        rebuild()
        Api.playRecord(1) week@{ week ->
            if (!isAdded) return@week
            weekRanks = week.getOrNull().orEmpty()
            if (week.isFailure) rankError = week.exceptionOrNull()?.message
            Api.playRecord(0) all@{ all ->
                if (!isAdded) return@all
                allRanks = all.getOrNull().orEmpty()
                if (all.isFailure && rankError == null) rankError = all.exceptionOrNull()?.message
                rankLoading = false
                rankLoaded = true
                rebuild()
            }
        }
    }

    private fun rebuild() {
        // 异步回调可能在 Fragment 已 detach 后到达，此时 getString 会抛 IllegalStateException
        if (!isAdded) return
        // 分类切换动画期间先积压，等页面停稳后再刷新，避免动画末尾掉帧
        if (transitionActive) {
            pendingRebuild = true
            return
        }
        rebuildNow()
    }

    private fun rebuildNow() {
        if (!isAdded) return
        if (isLandscape) {
            bindLandscapeHeader()
            bindLandscapeHero()
            playlistPage?.submit(buildPlaylistRows())
            albumPage?.submit(buildAlbumRows())
            artistPage?.submit(buildArtistRows())
            historyPage?.submit(buildHistoryRows())
            rankPage?.submit(buildRankRows())
        } else {
            rows = buildRows()
            recycler.adapter?.notifyDataSetChanged()
        }
    }

    // 行模型：type 0=头部 1=分区标题 2=条目 3=提示 4=排行筛选 5=排行行
    private var rows: List<Row> = emptyList()

    /** 竖屏：头部 + 当前选择的音乐库分类内容 */
    private fun buildRows(): List<Row> {
        val rows = ArrayList<Row>()
        rows.add(Row(TYPE_HEADER))
        when (portraitSection) {
            SECTION_PLAYLIST -> {
                val created = playlists.filter { isMyPlaylist(it) }
                val subscribed = playlists.filterNot { isMyPlaylist(it) }
                for (p in created) rows.add(Row(TYPE_ITEM, item = p, section = SECTION_PLAYLIST))
                if (created.isNotEmpty() && subscribed.isNotEmpty()) rows.add(Row(TYPE_DIVIDER))
                for (p in subscribed) rows.add(Row(TYPE_ITEM, item = p, section = SECTION_PLAYLIST))
                if (playlists.isEmpty()) {
                    rows.add(Row(TYPE_HINT, title = if (playlistsFailed) getString(R.string.load_failed) else getString(R.string.no_playlists)))
                }
                rows.add(Row(TYPE_NEW_PLAYLIST))
            }
            SECTION_ALBUM -> {
                for (a in albums) rows.add(Row(TYPE_ITEM, item = a, section = SECTION_ALBUM))
                if (albums.isEmpty()) {
                    rows.add(Row(TYPE_HINT, title = if (albumsFailed) (albumsError ?: getString(R.string.load_failed)) else getString(R.string.no_albums)))
                }
            }
            SECTION_ARTIST -> {
                for (a in artists) rows.add(Row(TYPE_ITEM, item = a, section = SECTION_ARTIST))
                if (artists.isEmpty()) {
                    rows.add(Row(TYPE_HINT, title = if (artistsFailed) getString(R.string.load_failed) else getString(R.string.no_followed_artists)))
                }
            }
            SECTION_HISTORY -> rows.addAll(buildHistoryRows())
            else -> rows.addAll(buildRankRows())
        }
        return rows
    }

    private fun buildPlaylistRows(): List<Row> {
        val rows = ArrayList<Row>(playlists.size + 3)
        val created = playlists.filter { isMyPlaylist(it) }
        val subscribed = playlists.filterNot { isMyPlaylist(it) }
        playlistDividerPos =
            if (created.isNotEmpty() && subscribed.isNotEmpty()) created.size else -1
        for (p in created) rows.add(Row(TYPE_ITEM, item = p, section = SECTION_PLAYLIST))
        for (p in subscribed) rows.add(Row(TYPE_ITEM, item = p, section = SECTION_PLAYLIST))
        if (playlists.isEmpty()) {
            rows.add(Row(TYPE_HINT, title = if (playlistsFailed) getString(R.string.load_failed) else getString(R.string.no_playlists)))
        }
        rows.add(Row(TYPE_NEW_PLAYLIST))
        return rows
    }

    /** 历史页：本地最近 50 首不重复歌曲，按最近播放倒序 */
    private fun buildHistoryRows(): List<Row> {
        historySongs = HistoryStore.songs()
        val rows = ArrayList<Row>(historySongs.size)
        if (historySongs.isEmpty()) {
            rows.add(Row(TYPE_HINT, title = getString(R.string.history_empty)))
        } else {
            for ((i, s) in historySongs.withIndex()) {
                rows.add(Row(TYPE_HISTORY_SONG, song = s, rankIndex = i))
            }
        }
        return rows
    }

    private fun buildAlbumRows(): List<Row> {
        val rows = ArrayList<Row>(albums.size + 1)
        for (a in albums) rows.add(Row(TYPE_ITEM, item = a, section = SECTION_ALBUM))
        if (rows.isEmpty()) {
            rows.add(Row(TYPE_HINT, title = if (albumsFailed) (albumsError ?: getString(R.string.load_failed)) else getString(R.string.no_albums)))
        }
        return rows
    }

    private fun buildArtistRows(): List<Row> {
        val rows = ArrayList<Row>(artists.size + 1)
        for (a in artists) rows.add(Row(TYPE_ITEM, item = a, section = SECTION_ARTIST))
        if (rows.isEmpty()) {
            rows.add(Row(TYPE_HINT, title = if (artistsFailed) getString(R.string.load_failed) else getString(R.string.no_followed_artists)))
        }
        return rows
    }

    private fun buildRankRows(): List<Row> {
        val rows = ArrayList<Row>()
        if (!Prefs.loggedIn) {
            rows.add(Row(TYPE_HINT, title = getString(R.string.not_logged_in)))
            return rows
        }
        rows.add(Row(TYPE_RANK_FILTER))
        when {
            rankLoading -> rows.add(Row(TYPE_HINT, title = getString(R.string.loading)))
            else -> {
                val list = rankList()
                if (list.isEmpty()) {
                    rows.add(Row(TYPE_HINT, title = rankError ?: getString(R.string.no_play_record)))
                } else {
                    for ((i, item) in list.withIndex()) {
                        rows.add(Row(TYPE_RANK, rankItem = item, rankIndex = i))
                    }
                }
            }
        }
        return rows
    }

    private fun rankList(): List<PlayRecordItem> =
        if (rankMode == RANK_WEEK) weekRanks else allRanks

    // ---------- 适配器 ----------

    /** ViewPager2 的 5 个页面，每页一个独立 RecyclerView */
    private inner class LibraryPagerAdapter :
        RecyclerView.Adapter<LibraryPagerAdapter.PageVH>() {

        inner class PageVH(val recycler: RecyclerView) : RecyclerView.ViewHolder(recycler)

        override fun getItemCount(): Int = TAB_COUNT
        override fun getItemViewType(position: Int): Int = position

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val rv = RecyclerView(parent.context)
            rv.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            rv.clipToPadding = false
            // 固定尺寸 + 关闭条目动画，降低跨页滚动时的布局开销
            rv.setHasFixedSize(true)
            rv.itemAnimator = null
            rv.setItemViewCacheSize(16)
            val density = parent.resources.displayMetrics.density
            rv.setPadding(0, (8 * density).toInt(), 0, (96 * density).toInt())
            val page = pageAdapterFor(viewType)
            if (viewType == TAB_RANKING || viewType == TAB_HISTORY) {
                rv.layoutManager = LinearLayoutManager(parent.context)
            } else {
                rv.layoutManager = GridLayoutManager(parent.context, landColumns).apply {
                    spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                        override fun getSpanSize(position: Int): Int =
                            if (page?.rows?.getOrNull(position)?.type == TYPE_ITEM) 1 else landColumns
                    }
                }
                if (viewType == TAB_PLAYLISTS) rv.addItemDecoration(PlaylistGroupDivider(parent.context))
            }
            rv.adapter = page
            return PageVH(rv)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) = Unit
    }

    /** 单个分类页的列表适配器：卡片网格与排行列表共用 */
    private inner class LibPageAdapter(private val section: Int) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var rows: List<Row> = emptyList()
            private set

        fun submit(list: List<Row>) {
            if (rows == list) return
            rows = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size
        override fun getItemViewType(position: Int): Int = rows[position].type

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_HINT -> HintVH(inf.inflate(R.layout.item_hint, parent, false) as TextView)
                TYPE_RANK_FILTER -> RankFilterVH(inf.inflate(R.layout.item_rank_filter, parent, false))
                TYPE_RANK -> RankVH(inf.inflate(R.layout.item_rank, parent, false))
                TYPE_DIVIDER -> DividerVH(inf.inflate(R.layout.item_divider, parent, false))
                TYPE_DIVIDER_VERTICAL -> DividerVH(inf.inflate(R.layout.item_divider_vertical, parent, false))
                TYPE_NEW_PLAYLIST -> NewPlaylistVH(inf.inflate(R.layout.item_new_playlist, parent, false))
                TYPE_HISTORY_SONG -> RowVH(inf.inflate(R.layout.item_song, parent, false))
                else -> CollectionCardVH(inf.inflate(R.layout.item_playlist, parent, false))
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val row = rows[pos]
            when (h) {
                is HintVH -> {
                    h.text.text = row.title
                    h.text.setOnClickListener {
                        if (section == SECTION_RANKING) {
                            rankLoaded = false
                            loadRanking()
                        } else {
                            refresh()
                        }
                    }
                }
                is RankFilterVH -> bindRankFilter(h)
                is RankVH -> bindRankRow(h, row)
                is NewPlaylistVH -> bindNewPlaylist(h)
                is RowVH -> bindHistorySong(h, row)
                is CollectionCardVH -> bindCollectionCard(h, row)
            }
        }
    }

    private inner class MineAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size
        override fun getItemViewType(position: Int): Int = rows[position].type

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_HEADER -> HeaderVH(inf.inflate(R.layout.item_mine_header, parent, false))
                TYPE_SECTION -> SectionVH(inf.inflate(R.layout.item_section_header, parent, false))
                TYPE_HINT -> HintVH(inf.inflate(R.layout.item_hint, parent, false) as TextView)
                TYPE_RANK_FILTER -> RankFilterVH(inf.inflate(R.layout.item_rank_filter, parent, false))
                TYPE_RANK -> RankVH(inf.inflate(R.layout.item_rank, parent, false))
                TYPE_DIVIDER -> DividerVH(inf.inflate(R.layout.item_divider, parent, false))
                TYPE_NEW_PLAYLIST -> NewPlaylistVH(inf.inflate(R.layout.item_new_playlist, parent, false))
                else -> RowVH(inf.inflate(R.layout.item_song, parent, false))
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val row = rows[pos]
            when (h) {
                is HeaderVH -> bindHeader(h)
                is SectionVH -> bindSection(h, row)
                is HintVH -> {
                    h.text.text = row.title
                    h.text.setOnClickListener { refresh() }
                }
                is RankFilterVH -> bindRankFilter(h)
                is RankVH -> bindRankRow(h, row)
                is NewPlaylistVH -> bindNewPlaylist(h)
                is RowVH -> if (row.type == TYPE_HISTORY_SONG) bindHistorySong(h, row) else bindItem(h, row)
            }
        }
    }

    private class HintVH(val text: android.widget.TextView) : RecyclerView.ViewHolder(text)
    private class DividerVH(v: View) : RecyclerView.ViewHolder(v)
    private class NewPlaylistVH(v: View) : RecyclerView.ViewHolder(v) {
        val button: com.google.android.material.button.MaterialButton =
            v.findViewById(R.id.btn_new_playlist)
    }

    // ---------- 竖屏头部 ----------

    private fun bindHeader(h: HeaderVH) {
        val loggedIn = Prefs.loggedIn
        // 登录后账号信息与退出登录已移至设置页顶部，“我的”页不再重复展示
        h.cardUser.visibility = if (loggedIn) View.GONE else View.VISIBLE
        if (!loggedIn) {
            h.nickname.text = getString(R.string.login)
            h.sub.text = getString(R.string.login_tip)
            h.action.text = getString(R.string.login)
            h.action.setOnClickListener { startActivity(Intent(requireContext(), LoginActivity::class.java)) }
            h.avatar.setImageResource(R.drawable.ic_person)
        }
        h.favoritesRow.visibility = if (loggedIn) View.VISIBLE else View.GONE
        h.favCount.text = if (loggedIn) getString(R.string.track_count, LikedStore.size()) else ""
        // 用第一首喜欢歌曲的封面替代原来的心形符号
        val favCover = if (loggedIn) likedSongs.firstOrNull()?.cover else null
        if (favCover != null) ImageLoader.load(h.favCover, favCover, 600)
        else h.favCover.setImageDrawable(null)
        h.favoritesRow.setOnClickListener {
            if (loggedIn) openLiked() else startActivity(Intent(requireContext(), LoginActivity::class.java))
        }
        h.favPlay.setOnClickListener {
            if (loggedIn) openLiked() else startActivity(Intent(requireContext(), LoginActivity::class.java))
        }
        h.settingsButton.setOnClickListener { startActivity(Intent(requireContext(), SettingsActivity::class.java)) }
        h.sectionButton.text = sectionLabel(portraitSection)
        h.sectionButton.setOnClickListener { showSectionDialog() }
    }

    /** 竖屏音乐库分类名称，与横屏分类条保持一致 */
    private fun sectionLabel(section: Int): String = when (section) {
        SECTION_ALBUM -> getString(R.string.tab_albums)
        SECTION_ARTIST -> getString(R.string.tab_artists)
        SECTION_HISTORY -> getString(R.string.tab_history)
        SECTION_RANKING -> getString(R.string.listen_ranking)
        else -> getString(R.string.tab_playlists)
    }

    /** 竖屏：弹窗选择当前展示的音乐库内容 */
    private fun showSectionDialog() {
        val labels = arrayOf(
            getString(R.string.tab_playlists),
            getString(R.string.tab_albums),
            getString(R.string.tab_artists),
            getString(R.string.tab_history),
            getString(R.string.listen_ranking),
        )
        val checked = when (portraitSection) {
            SECTION_ALBUM -> 1
            SECTION_ARTIST -> 2
            SECTION_HISTORY -> 3
            SECTION_RANKING -> 4
            else -> 0
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.my_library)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                portraitSection = when (which) {
                    1 -> SECTION_ALBUM
                    2 -> SECTION_ARTIST
                    3 -> SECTION_HISTORY
                    4 -> SECTION_RANKING
                    else -> SECTION_PLAYLIST
                }
                if (portraitSection == SECTION_RANKING && !rankLoaded) loadRanking()
                rebuild()
            }
            .show()
        ThemeAccent.applyDialog(dialog, requireContext())
    }

    /** 我的音乐库 → 歌单页底部：新建歌单 */
    private fun showCreatePlaylist() {
        if (!Prefs.loggedIn) {
            Toast.makeText(requireContext(), R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.playlist_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val container = android.widget.FrameLayout(requireContext()).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.playlist_create_new)
            .setView(container)
            .setPositiveButton(R.string.playlist_create) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(
                        requireContext(), R.string.playlist_name_empty, Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }
                Api.createPlaylist(name) { r ->
                    if (!isAdded) return@createPlaylist
                    r.onSuccess {
                        Toast.makeText(
                            requireContext(), R.string.playlist_created, Toast.LENGTH_SHORT
                        ).show()
                        refresh()
                    }.onFailure {
                        Toast.makeText(
                            requireContext(),
                            it.message ?: getString(R.string.playlist_create_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, requireContext())
    }

    private fun openLiked() {
        // 始终按「我喜欢的音乐」类型打开，右侧才会显示歌曲时长而不是红心
        startActivity(PlaylistActivity.liked(requireContext(), likedId))
    }

    // ---------- 分区 ----------

    private fun bindSection(h: SectionVH, row: Row) {
        h.title.text = row.title
        val expanded = when (row.section) {
            SECTION_PLAYLIST -> playlistsExpanded
            SECTION_ALBUM -> albumsExpanded
            else -> artistsExpanded
        }
        val count = when (row.section) {
            SECTION_PLAYLIST -> playlists.size
            SECTION_ALBUM -> albums.size
            else -> artists.size
        }
        h.count.text = if (count > 0) "$count" else ""
        h.chevron.animate().cancel()
        h.chevron.animate()
            .rotation(if (expanded) 0f else -90f)
            .setDuration(250)
            .setInterpolator(androidx.core.view.animation.PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f))
            .start()
        h.root.setOnClickListener {
            when (row.section) {
                SECTION_PLAYLIST -> playlistsExpanded = !playlistsExpanded
                SECTION_ALBUM -> albumsExpanded = !albumsExpanded
                else -> artistsExpanded = !artistsExpanded
            }
            rebuild()
        }
    }

    // ---------- 竖屏条目 ----------

    private fun bindItem(h: RowVH, row: Row) {
        val p = row.item!!
        h.name.text = p.name
        if (p.history) {
            h.artist.text = getString(R.string.track_count, p.trackCount)
        } else if (row.section == SECTION_ARTIST) {
            h.artist.text = if (p.albumCount > 0) getString(R.string.album_count, p.albumCount)
            else getString(R.string.artist)
        } else if (p.subtitle != null) {
            h.artist.text = "${p.subtitle} · ${getString(R.string.track_count, p.trackCount)}"
        } else {
            h.artist.text = getString(R.string.playlist_meta, p.trackCount, HomeFragment.formatCount(p.playCount))
        }
        loadPlaylistCover(h.cover, p, 120)
        h.like.visibility = View.GONE
        h.itemView.setOnClickListener {
            val ctx = requireContext()
            if (p.history) {
                startActivity(HistoryActivity.launch(ctx))
                return@setOnClickListener
            }
            when (row.section) {
                SECTION_ARTIST -> startActivity(ArtistActivity.launch(ctx, p.id, p.name))
                else -> startActivity(if (p.subtitle != null) PlaylistActivity.album(ctx, p.id, p.name)
                else PlaylistActivity.launch(ctx, p.id, p.name))
            }
        }
        // 竖屏：长按自建歌单，进度条走满删除
        if (row.section == SECTION_PLAYLIST && isMyPlaylist(p)) {
            LongPressDelete.attach(
                h.itemView,
                getString(R.string.long_press_remove_playlist, p.name),
            ) { deletePlaylistDirect(p) }
        } else {
            h.itemView.setOnTouchListener(null)
            h.itemView.setOnLongClickListener(null)
        }
    }

    /** 历史页行：与其他歌单的歌曲条目一致，横屏带专辑列，横竖屏都带收藏爱心 */
    private fun bindHistorySong(h: RowVH, row: Row) {
        val song = row.song ?: return
        h.itemView.tag = song.id
        h.name.text = song.name
        h.artist.text = song.artists
        ImageLoader.load(h.cover, song.cover, 120)
        // 横屏专辑列与歌单歌曲行保持同一套列宽与样式
        h.albumColumn?.let { col ->
            if (song.album.isEmpty()) {
                col.visibility = View.GONE
            } else {
                col.visibility = View.VISIBLE
                col.text = song.album
            }
        }
        h.itemView.setOnTouchListener(null)
        h.itemView.setOnLongClickListener(null)
        attachSongRowClicks(h.itemView, h.albumColumn, song) {
            val idx = historySongs.indexOfFirst { it.id == song.id }
            if (idx >= 0) PlayerService.play(h.itemView.context, historySongs, idx)
        }
        bindLike(h, song)
    }

    /**
     * 歌曲行统一手势（历史/排行）：单击播放；双击专辑列打开专辑，双击其余区域打开歌手。
     * 与 [SongAdapter] 的整行手势保持一致，避免重复实现。
     */
    private fun attachSongRowClicks(
        v: View,
        albumColumn: TextView?,
        song: Song,
        onSingleTap: () -> Unit,
    ) {
        val detector = GestureDetector(v.context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val ctx = v.context
                val onAlbum = albumColumn != null &&
                    albumColumn.visibility == View.VISIBLE && e.x >= albumColumn.left
                if (onAlbum) {
                    if (song.albumId > 0) {
                        ctx.startActivity(PlaylistActivity.album(ctx, song.albumId, song.album))
                    }
                } else {
                    ArtistActivity.openFromSong(ctx, song)
                }
                return true
            }
        })
        v.setOnClickListener { }
        v.setOnLongClickListener(null)
        v.setOnTouchListener { _, e ->
            detector.onTouchEvent(e)
            false
        }
    }

    /** 收藏爱心：空心/实心切换与主题色与歌单歌曲条目保持一致 */
    private fun bindLike(h: RowVH, song: Song) {
        h.like.visibility = View.VISIBLE
        h.like.setImageResource(
            if (LikedStore.contains(song.id)) R.drawable.ic_heart_filled else R.drawable.ic_heart
        )
        val tint = ColorStateList.valueOf(
            MaterialColors.getColor(h.like, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        ImageViewCompat.setImageTintList(h.like, tint)
        h.like.setOnClickListener {
            if (!Prefs.loggedIn) {
                Toast.makeText(requireContext(), R.string.not_logged_in, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 以最新收藏状态取反，避免连续点击沿用绑定时的旧快照
            val now = !LikedStore.contains(song.id)
            Api.like(song.id, now) { r ->
                if (!isAdded) return@like
                if (r.isSuccess) {
                    LikedStore.setLiked(song.id, now)
                    // 同步桌面小组件的红心状态
                    PlayerWidget.update(requireContext())
                    // 行可能已被复用，仅当仍绑定这首歌时才更新图标
                    if (h.itemView.tag == song.id) {
                        h.like.setImageResource(
                            if (now) R.drawable.ic_heart_filled else R.drawable.ic_heart
                        )
                        ImageViewCompat.setImageTintList(h.like, tint)
                    }
                    Toast.makeText(
                        requireContext(),
                        if (now) R.string.favorited else R.string.unfavorited,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(requireContext(), r.exceptionOrNull()?.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** 本地封面（历史记录）直接显示资源，网络封面走图片缓存 */
    private fun loadPlaylistCover(iv: ImageView, p: Playlist, size: Int) {
        if (p.localCover != 0) {
            iv.setImageResource(p.localCover)
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
        } else {
            ImageLoader.load(iv, p.cover, size)
        }
    }

    // ---------- 横屏卡片网格 ----------

    private fun bindCollectionCard(h: CollectionCardVH, row: Row) {
        val p = row.item ?: return
        h.name.text = p.name
        val badge = when {
            p.history -> getString(R.string.track_count, p.trackCount)
            row.section == SECTION_ARTIST -> if (p.albumCount > 0) getString(R.string.album_count, p.albumCount) else ""
            row.section == SECTION_ALBUM -> if (p.trackCount > 0) getString(R.string.track_count, p.trackCount) else ""
            else -> if (p.playCount > 0) HomeFragment.formatCount(p.playCount) else ""
        }
        h.count.text = badge
        h.count.visibility = if (badge.isEmpty()) View.GONE else View.VISIBLE
        loadPlaylistCover(h.cover, p, 300)
        h.itemView.setOnClickListener {
            val ctx = requireContext()
            if (p.history) {
                startActivity(HistoryActivity.launch(ctx))
                return@setOnClickListener
            }
            when (row.section) {
                SECTION_ARTIST -> startActivity(ArtistActivity.launch(ctx, p.id, p.name))
                SECTION_ALBUM -> startActivity(PlaylistActivity.album(ctx, p.id, p.name))
                else -> startActivity(PlaylistActivity.launch(ctx, p.id, p.name))
            }
        }
        // 横屏：长按自建歌单，进度条走满删除
        if (row.section == SECTION_PLAYLIST && isMyPlaylist(p)) {
            LongPressDelete.attach(
                h.itemView,
                getString(R.string.long_press_remove_playlist, p.name),
            ) { deletePlaylistDirect(p) }
        } else {
            h.itemView.setOnTouchListener(null)
            h.itemView.setOnLongClickListener(null)
        }
    }

    // ---------- 听歌排行 ----------

    private fun bindNewPlaylist(h: NewPlaylistVH) {
        h.button.setOnClickListener { showCreatePlaylist() }
    }

    private fun bindRankFilter(h: RankFilterVH) {
        h.group.check(if (rankMode == RANK_WEEK) R.id.btn_week else R.id.btn_all)
        h.week.setOnClickListener {
            if (rankMode != RANK_WEEK) {
                rankMode = RANK_WEEK
                rebuild()
            }
        }
        h.all.setOnClickListener {
            if (rankMode != RANK_ALL) {
                rankMode = RANK_ALL
                rebuild()
            }
        }
    }

    private fun bindRankRow(h: RankVH, row: Row) {
        val item = row.rankItem ?: return
        h.rank.text = "${row.rankIndex + 1}"
        h.name.text = item.song.name
        h.artist.text = item.song.artists
        h.count.text = getString(R.string.play_count_times, item.playCount)
        ImageLoader.load(h.cover, item.song.cover, 120)
        // 横屏排行行带独立专辑列，竖屏布局没有该控件
        h.albumColumn?.let { col ->
            if (item.song.album.isEmpty()) {
                col.visibility = View.GONE
            } else {
                col.visibility = View.VISIBLE
                col.text = item.song.album
            }
        }
        h.itemView.setOnClickListener(null)
        attachSongRowClicks(h.itemView, h.albumColumn, item.song) {
            val list = rankList().map { it.song }
            if (row.rankIndex in list.indices) {
                PlayerService.play(h.itemView.context, list, row.rankIndex)
            }
        }
    }

    // ---------- ViewHolder ----------

    private class HeaderVH(v: View) : RecyclerView.ViewHolder(v) {
        val cardUser: View = v.findViewById(R.id.card_user)
        val avatar: ImageView = v.findViewById(R.id.avatar)
        val nickname: TextView = v.findViewById(R.id.nickname)
        val sub: TextView = v.findViewById(R.id.sub)
        val action: MaterialButton = v.findViewById(R.id.btn_action)
        val favoritesRow: View = v.findViewById(R.id.row_favorites)
        val favCover: ImageView = v.findViewById(R.id.fav_cover)
        val favCount: TextView = v.findViewById(R.id.fav_count)
        val favPlay: ImageButton = v.findViewById(R.id.fav_play)
        val settingsButton: ImageButton = v.findViewById(R.id.btn_settings)
        val sectionButton: MaterialButton = v.findViewById(R.id.btn_library_section)
    }

    private class CollectionCardVH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
    }

    private class RankFilterVH(v: View) : RecyclerView.ViewHolder(v) {
        val group: MaterialButtonToggleGroup = v.findViewById(R.id.rank_filter)
        val week: MaterialButton = v.findViewById(R.id.btn_week)
        val all: MaterialButton = v.findViewById(R.id.btn_all)
    }

    private class RankVH(v: View) : RecyclerView.ViewHolder(v) {
        val rank: TextView = v.findViewById(R.id.rank)
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val artist: TextView = v.findViewById(R.id.artist)
        val count: TextView = v.findViewById(R.id.play_count)
        /** 横屏排行行独有的专辑列；竖屏布局没有该控件时为 null */
        val albumColumn: TextView? = v.findViewById(R.id.album_column)
    }

    private class SectionVH(v: View) : RecyclerView.ViewHolder(v) {
        val root: LinearLayout = v.findViewById(R.id.section_root)
        val title: TextView = v.findViewById(R.id.section_title)
        val count: TextView = v.findViewById(R.id.section_count)
        val chevron: ImageView = v.findViewById(R.id.section_chevron)
    }

    private class RowVH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val artist: TextView = v.findViewById(R.id.artist)
        val like: ImageView = v.findViewById(R.id.btn_like)
        /** 横屏歌曲行独有的专辑列；竖屏布局没有该控件时为 null */
        val albumColumn: TextView? = v.findViewById(R.id.album_column)
    }

    private class HeroSongVH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val artist: TextView = v.findViewById(R.id.artist)
    }

    private inner class HeroSongAdapter(private val items: List<Song>) :
        RecyclerView.Adapter<HeroSongVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HeroSongVH =
            HeroSongVH(LayoutInflater.from(parent.context).inflate(R.layout.item_song_compact, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: HeroSongVH, position: Int) {
            val song = items[position]
            h.name.text = song.name
            h.artist.text = song.artists
            ImageLoader.load(h.cover, song.cover, 120)
            h.itemView.setOnClickListener {
                val idx = likedSongs.indexOfFirst { it.id == song.id }
                if (idx >= 0) PlayerService.play(it.context, likedSongs, idx)
            }
        }
    }

    private companion object {
        /** 分类条五个文字项，顺序与内容页签一致 */
        val TAB_IDS = intArrayOf(
            R.id.tab_item_playlists,
            R.id.tab_item_albums,
            R.id.tab_item_artists,
            R.id.tab_item_history,
            R.id.tab_item_ranking,
        )
        const val TAB_COUNT = 5

        /** 英雄区右侧歌曲网格列数 */
        const val HERO_COLUMNS = 2

        /** 英雄区最多展示的歌曲数（4 行 × 2 列） */
        const val HERO_SONG_COUNT = 8

        const val TYPE_HEADER = 0
        const val TYPE_SECTION = 1
        const val TYPE_ITEM = 2
        const val TYPE_HINT = 3
        const val TYPE_RANK_FILTER = 4
        const val TYPE_RANK = 5
        const val TYPE_DIVIDER = 6
        const val TYPE_DIVIDER_VERTICAL = 7
        const val TYPE_NEW_PLAYLIST = 8
        const val TYPE_HISTORY_SONG = 9

        const val SECTION_PLAYLIST = 1
        const val SECTION_ALBUM = 2
        const val SECTION_ARTIST = 3
        const val SECTION_RANKING = 4
        const val SECTION_HISTORY = 5

        const val TAB_PLAYLISTS = 0
        const val TAB_ALBUMS = 1
        const val TAB_ARTISTS = 2
        const val TAB_HISTORY = 3
        const val TAB_RANKING = 4

        const val RANK_WEEK = 0
        const val RANK_ALL = 1
    }
}

/** 页面行模型：type 0=头部 1=分区标题 2=条目 3=提示 4=排行筛选 5=排行行 */
private data class Row(
    val type: Int,
    val title: String = "",
    val item: Playlist? = null,
    val section: Int = 0,
    val rankItem: PlayRecordItem? = null,
    val rankIndex: Int = 0,
    val song: Song? = null,
)
