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
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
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

/** 私人FM 两次请求之间的最小间隔：连续切歌时避免连发触发风控 */
private const val FM_FETCH_GAP_MS = 5_000L

/** 私人FM 滑动窗口：当前歌曲之后至少要保留的待播歌曲数，不足时补一批 */
private const val FM_AHEAD = 8

/** 私人FM 滑动窗口：当前歌曲之前保留的已听歌曲数，更早的从队首裁剪 */
private const val FM_PAST_KEEP = 20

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
    /** 分类条交互（指示条跟手、拖拽吸附、折叠后切页），与「我的」共用同一实现 */
    private var tabStrip: TabStripController? = null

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
                // 维持滑动窗口：未来不足 8 首时补一批，再把过早的已听歌曲从队首裁掉。
                // 每首起播补一次，既借用 startplay 让服务端滚动推荐池，又不会无限增长。
                ensureFmAhead()
                trimFmWindow()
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
        tabStrip?.setActiveColor(ThemeAccent.primary(requireContext()))
    }

    override fun onDestroyView() {
        PlayerService.removeListener(playerListener)
        // 转屏重建时旧视图先销毁、新视图随后注册，不能把新回调清掉
        if (activity?.isChangingConfigurations != true) PlayerService.fmNeedMore = null
        tabStrip?.detach()
        tabStrip = null
        fmColorAnimator?.cancel()
        fmColorAnimator = null
        fmColorValue = 0
        header = null
        recycler = null
        pager = null
        pageAdapters.clear()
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
        val appBar = view.findViewById<AppBarLayout>(R.id.home_app_bar)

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

        val bar = view.findViewById<View>(R.id.home_tabs)
        val items = view.findViewById<LinearLayout>(R.id.home_tab_items)
        val indicator = view.findViewById<View>(R.id.home_tab_indicator)
        tabStrip = TabStripController(p, bar, items, indicator, appBar, catCount).apply {
            // 页面停稳后再加载当前页，并延迟预取下相邻页
            onSettled = { index ->
                pageAdapters[index]?.ensureLoaded()
                p.postDelayed({
                    if (!isAdded || pager !== p) return@postDelayed
                    val cur = p.currentItem
                    pageAdapters[cur - 1]?.ensureLoaded()
                    pageAdapters[cur + 1]?.ensureLoaded()
                }, 250)
            }
        }
        buildTabs(items)
        tabStrip?.bind()
        updateCategoryButton()
    }

    /** 分类标签：等宽铺满，点击/横向拖动切换，与「我的」分类条同款 */
    private fun buildTabs(items: LinearLayout) {
        items.removeAllViews()
        for (i in categories.indices) {
            val tv = TextView(requireContext()).apply {
                text = getString(categories[i].label)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                TextViewCompat.setTextAppearance(
                    this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            }
            // 点击与横向拖拽统一交给分类条控制器
            tabStrip?.attachTab(tv, i)
            items.addView(tv)
        }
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
            if (tabStrip?.transitionActive != true && abs(position - (pager?.currentItem ?: 0)) <= 1) {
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
     * 维持私人FM 滑动窗口：当前歌曲之后不足 [FM_AHEAD] 首时补一批。
     *
     * radio/get 无分页且有状态（服务端按播放行为滚动推荐池），所以每首起播后
     * 只补一次并保留最小间隔：连续切歌不会连发把推荐池刷成同一批。
     */
    private fun ensureFmAhead() {
        if (!Prefs.loggedIn || fmLoading || fmSongs.isEmpty()) return
        if (upcomingCount() >= FM_AHEAD) return
        if (System.currentTimeMillis() - lastFmFetchAt < FM_FETCH_GAP_MS) return
        fetchAndAppendFm()
    }

    /**
     * 拉一批私人FM 追加到服务正在播放的同一列表实例，然后裁剪窗口。
     * 队尾等歌（[onFmQueueEnd]）也走这里；失败时通知服务回绕兜底。
     */
    private fun fetchAndAppendFm() {
        if (fmLoading || !Prefs.loggedIn) {
            PlayerService.instance?.onFmNeedMoreFailed()
            return
        }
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
            if (svc != null && svc.queue === fmSongs) {
                svc.onQueueAppended(before)
                trimFmWindow()
            } else {
                svc?.onFmNeedMoreFailed()
            }
        }
    }

    /** 当前歌曲之后还剩多少首待播 */
    private fun upcomingCount(): Int {
        val svc = PlayerService.instance
        val cur = if (svc != null && svc.queue === fmSongs) svc.index else fmIndex
        return fmSongs.size - 1 - cur.coerceIn(0, (fmSongs.size - 1).coerceAtLeast(0))
    }

    /**
     * 私人FM 滑动窗口：只保留当前歌曲之前的 [FM_PAST_KEEP] 首已听歌曲，
     * 更早的从队首裁剪（队列与会话快照因此保持固定长度，不会无限增长）。
     * 裁剪后必须通知服务同步下标，否则 index / order 会整体错位。
     */
    private fun trimFmWindow() {
        if (fmSongs.isEmpty()) return
        val svc = PlayerService.instance
        val playingThis = svc != null && svc.queue === fmSongs
        val cur = if (svc != null && playingThis) svc.index else fmIndex
        val safeCur = cur.coerceIn(0, fmSongs.size - 1)
        val drop = safeCur - FM_PAST_KEEP
        if (drop <= 0) return
        fmSongs.subList(0, drop).clear()
        fmIndex = safeCur - drop
        if (playingThis) svc?.onQueueTrimmed(drop)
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
        fetchAndAppendFm()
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
