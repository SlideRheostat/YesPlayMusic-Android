package com.litemusic.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.text.InputType
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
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
    private var albumsFailed = false
    private var albumsError: String? = null
    private var playlistsFailed = false
    private var artistsFailed = false

    // ---- 横屏音乐库状态 ----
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

    // 横屏：五个分类页各自一个 RecyclerView，由 ViewPager2 承载
    private var playlistPage: LibPageAdapter? = null
    private var albumPage: LibPageAdapter? = null
    private var artistPage: LibPageAdapter? = null
    private var historyPage: LibPageAdapter? = null
    private var rankPage: LibPageAdapter? = null
    /** 历史页当前展示的歌曲，点击行时用它整队播放 */
    private var historySongs: List<Song> = emptyList()
    private var heroSongsShown: List<Song> = emptyList()

    /** 分类条交互（指示条跟手、拖拽吸附、折叠后切页），与首页共用同一实现 */
    private var tabStrip: TabStripController? = null
    /** 分类切换期间积压的列表刷新，停稳后统一补做 */
    private var pendingRebuild = false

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

    /** 自建歌单：未收藏、非历史、创建者是自己 */
    private fun isMyPlaylist(p: Playlist): Boolean =
        !p.history && !p.subscribed && p.creatorId > 0 && p.creatorId == Prefs.userId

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

        val pager = view.findViewById<ViewPager2>(R.id.library_pager)?.apply {
            orientation = ViewPager2.ORIENTATION_HORIZONTAL
            isUserInputEnabled = false
            offscreenPageLimit = TAB_COUNT - 1
            adapter = LibraryPagerAdapter()
        } ?: return

        val bar = view.findViewById<View>(R.id.library_tabs)
        val items = view.findViewById<LinearLayout>(R.id.library_tab_items)
        val indicator = view.findViewById<View>(R.id.library_tab_indicator)
        // 分类条交互（指示条/拖拽/折叠后切页）与首页共用同一实现
        tabStrip = TabStripController(pager, bar, items, indicator, appBar, TAB_COUNT).apply {
            // 切换前后按需取数，避免动画末尾才返回造成卡顿
            onBeforeSelect = { loadSectionData(it) }
            onPageSelected = { loadSectionData(it) }
            // 停稳后补做切换期间积压的列表刷新
            onSettled = {
                if (pendingRebuild) {
                    pendingRebuild = false
                    view.postDelayed({
                        if (!isAdded) return@postDelayed
                        if (tabStrip?.transitionActive == true) {
                            pendingRebuild = true
                        } else {
                            rebuildNow()
                        }
                    }, 180)
                }
            }
            // 点击已选中的分类：收起大卡片，并立即补做积压刷新
            onSelectCurrent = {
                cancelTransition()
                appBar?.setExpanded(false, true)
                if (pendingRebuild) {
                    pendingRebuild = false
                    rebuildNow()
                }
            }
        }
        for (i in TAB_IDS.indices) {
            tabStrip?.attachTab(view.findViewById(TAB_IDS[i]), i)
        }
        tabStrip?.bind()
    }

    /** 进入某个分类页时才需要的取数（排行 / 历史） */
    private fun loadSectionData(index: Int) {
        if (index == TAB_RANKING && !rankLoaded) loadRanking()
        if (index == TAB_HISTORY) historyPage?.submit(buildHistoryRows())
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
        // 设置左侧的扫码登录入口（扫描其他设备上显示的登录二维码）
        v.findViewById<ImageButton>(R.id.btn_scan).setOnClickListener {
            startActivity(ScanLoginActivity.launch(requireContext()))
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
        tabStrip?.detach()
        tabStrip = null
        pendingRebuild = false
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        // 自定义主题色变化后重新着色分类条
        tabStrip?.setActiveColor(ThemeAccent.primary(requireContext()))
        refresh()
    }

    private fun refresh() {
        if (isLandscape) rankLoaded = false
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
        // 未登录分支会清空全部列表，这里必须同样重建一次：
        // 否则退出登录后返回本页，界面仍停留在上一个账号的歌单/专辑/艺人
        rebuild()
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
        if (tabStrip?.transitionActive == true) {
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
        h.scanButton.setOnClickListener { startActivity(ScanLoginActivity.launch(requireContext())) }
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
        val scanButton: ImageButton = v.findViewById(R.id.btn_scan)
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
        const val TYPE_ITEM = 2
        const val TYPE_HINT = 3
        const val TYPE_RANK_FILTER = 4
        const val TYPE_RANK = 5
        const val TYPE_DIVIDER = 6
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
